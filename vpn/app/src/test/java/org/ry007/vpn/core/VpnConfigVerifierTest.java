package org.ry007.vpn.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.BeforeClass;
import org.junit.Test;
import org.ry007.agent.core.Iso;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Векторы сгенерированы настоящим кодом сервера (vpn/tools/gen_vpn_config_vectors.py). Данные выдуманные. */
public class VpnConfigVerifierTest {
    static JSONObject v;
    static String pub, keyId, device;
    static long serverMs, newerMs;

    @BeforeClass
    public static void load() throws Exception {
        try (InputStream in = VpnConfigVerifierTest.class.getResourceAsStream("/vpn_config_vectors.json")) {
            v = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        pub = v.getString("public_key");
        keyId = v.getString("key_id");
        device = v.getString("device_id");
        serverMs = Iso.parseMs(v.getString("server_time"));
        newerMs = Iso.parseMs(v.getString("newer_server_time"));
    }

    static String c(String name) throws Exception {
        return v.getJSONObject("cases").getJSONObject(name).toString();
    }

    static VpnConfigVerifier.Result verify(String name, long last) throws Exception {
        return VpnConfigVerifier.verify(c(name), pub, keyId, device, last);
    }

    @Test public void validConfigIsAccepted() throws Exception {
        VpnConfigVerifier.Result r = verify("valid", 0);
        assertEquals(VpnConfigVerifier.Status.OK, r.status);
        assertTrue(r.config.hasTunnel());
        assertEquals(2, r.config.endpoints.size());
        assertEquals("10.0.113.10", r.config.endpoints.get(0).address);
        assertEquals(java.util.Arrays.asList("10.0.2.53"), r.config.dns);
        assertEquals(serverMs, r.config.serverTimeMs);
    }

    @Test public void controlsOnlyHasNoTunnel() throws Exception {
        VpnConfigVerifier.Result r = verify("controls_only", 0);
        assertTrue(r.ok());
        assertFalse(r.config.hasTunnel());
        assertNull(r.config.clientId);
        assertEquals("{\"mtu\":1400}", r.config.goParamsJson(0));   // пустой адрес: режим «только меры»
    }

    @Test public void badSignaturesAreRejected() throws Exception {
        assertEquals(VpnConfigVerifier.Status.BAD_SIGNATURE, verify("tampered_envelope", 0).status);
        assertEquals(VpnConfigVerifier.Status.BAD_SIGNATURE, verify("signed_with_policy_prefix", 0).status);   // чужой домен подписи
        assertEquals(VpnConfigVerifier.Status.BAD_SIGNATURE, verify("signature_without_prefix", 0).status);
        assertEquals(VpnConfigVerifier.Status.BAD_SIGNATURE, verify("signed_by_other_key", 0).status);
        assertEquals(VpnConfigVerifier.Status.KEY_MISMATCH, verify("wrong_key_id", 0).status);
    }

    @Test public void otherDeviceIsRejected() throws Exception {
        VpnConfigVerifier.Result r = VpnConfigVerifier.verify(c("valid"), pub, keyId, "another-device", 0);
        assertEquals(VpnConfigVerifier.Status.DEVICE_MISMATCH, r.status);
    }

    @Test public void rollbackToOlderConfigIsRejected() throws Exception {
        assertTrue(verify("newer", serverMs).ok());
        assertEquals(VpnConfigVerifier.Status.STALE, verify("valid", newerMs).status);
        assertTrue(verify("valid", serverMs).ok());   // то же время — не откат
    }

    @Test public void garbageIsBadFormat() {
        assertEquals(VpnConfigVerifier.Status.BAD_FORMAT, VpnConfigVerifier.verify("{", pub, keyId, device, 0).status);
        assertEquals(VpnConfigVerifier.Status.BAD_FORMAT, VpnConfigVerifier.verify("{\"key_id\":\"" + keyId + "\"}", pub, keyId, device, 0).status);
    }

    @Test public void goParamsAndControlsFollowTheContract() throws Exception {
        VpnConfig cfg = verify("valid", 0).config;
        JSONObject p = new JSONObject(cfg.goParamsJson(1));   // вторая точка входа (ротация)
        assertEquals("10.0.113.11", p.getString("address"));
        assertEquals(cfg.clientId, p.getString("user_id"));
        assertEquals(p.getString("address"), new JSONObject(cfg.goParamsJson(3)).getString("address"));   // индекс по кругу

        JSONObject ctl = new JSONObject(cfg.goControlsJson());
        assertEquals("list", ctl.getJSONObject("split").getString("mode"));
        assertEquals(1, ctl.getJSONObject("controls").getJSONArray("block_sites").length());
        JSONObject site = ctl.getJSONObject("controls").getJSONArray("block_sites").getJSONObject(0);
        assertEquals("example.org", site.getString("suffix"));
        assertTrue(site.getLong("expires_ms") > serverMs);
        boolean sawWindows = false;
        org.json.JSONArray sl = ctl.getJSONObject("controls").getJSONArray("slowdowns");
        for (int i = 0; i < sl.length(); i++) {
            JSONObject m = sl.getJSONObject(i);
            if (m.getString("mode").equals("windows")) {
                sawWindows = true;
                assertEquals(30_000L, m.getLong("window_ms"));
                assertEquals(300_000L, m.getLong("period_ms"));
            }
        }
        assertTrue(sawWindows);
    }

    /** ADR-020: у точки может быть свой client_id; у остальных действует общий client_id туннеля. */
    @Test public void endpointOwnClientIdOverridesTunnelClientId() throws Exception {
        VpnConfig cfg = verify("endpoint_client", 0).config;
        assertNull(cfg.endpoints.get(0).clientId);
        assertEquals("6f1c2a9e-3b7d-4e58-9a41-0c5d8e7b2f13", cfg.endpoints.get(1).clientId);
        assertEquals(cfg.clientId, new JSONObject(cfg.goParamsJson(0)).getString("user_id"));   // нет своего — общий
        JSONObject own = new JSONObject(cfg.goParamsJson(1));
        assertEquals("10.0.113.11", own.getString("address"));
        assertEquals("6f1c2a9e-3b7d-4e58-9a41-0c5d8e7b2f13", own.getString("user_id"));
        assertFalse(cfg.clientId.equals(own.getString("user_id")));
        // старая конфигурация без client_id у точек: все точки на общем UUID
        VpnConfig old = verify("valid", 0).config;
        assertNull(old.endpoints.get(1).clientId);
        assertEquals(old.clientId, new JSONObject(old.goParamsJson(1)).getString("user_id"));
    }

    /** Золотой файл: Go (ctl.ParseConfig) принимает тот же JSON — тест TestJavaGolden. */
    @Test public void goControlsMatchGoldenFile() throws Exception {
        VpnConfig cfg = verify("valid", 0).config;
        try (InputStream in = getClass().getResourceAsStream("/controls_from_java.json")) {
            JSONObject golden = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            assertEquals(canon(golden), canon(new JSONObject(cfg.goControlsJson())));   // id мер случайные: сравниваем без них
        }
    }

    /** ADR-021: device_slowdowns уходят в ядро парами в мс по серверному времени; без меры ключа нет (прежние конфигурации). */
    @Test public void deviceSlowdownIsPassedToCoreInMilliseconds() throws Exception {
        VpnConfig cfg = verify("device_slowdown", 0).config;
        JSONObject ctl = new JSONObject(cfg.goControlsJson()).getJSONObject("controls");
        org.json.JSONArray dev = ctl.getJSONArray("device_slowdowns");
        assertEquals(1, dev.length());
        JSONObject m = dev.getJSONObject(0);
        assertEquals(256, m.getInt("kbps"));
        assertTrue(m.getLong("expires_ms") > serverMs);
        org.json.JSONArray ivs = m.getJSONArray("intervals_ms");
        assertEquals(5, ivs.length());
        assertEquals(12 * 3_600_000L, ivs.getJSONArray(0).getLong(1) - ivs.getJSONArray(0).getLong(0));   // ночь 20:00-08:00
        assertEquals(Iso.parseMs("2026-12-09T20:00:00Z"), ivs.getJSONArray(0).getLong(0));
        assertFalse(new JSONObject(verify("valid", 0).config.goControlsJson()).getJSONObject("controls").has("device_slowdowns"));
    }

    @Test public void deviceSlowdownControlsMatchGoldenFile() throws Exception {
        VpnConfig cfg = verify("device_slowdown", 0).config;
        try (InputStream in = getClass().getResourceAsStream("/controls_device_slowdown_from_java.json")) {
            JSONObject golden = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            assertEquals(canon(golden), canon(new JSONObject(cfg.goControlsJson())));
        }
    }

    private static String canon(JSONObject o) throws Exception {
        return sortedString(o);
    }

    private static String sortedString(Object o) throws Exception {
        if (o instanceof JSONObject) {
            JSONObject j = (JSONObject) o;
            java.util.TreeSet<String> keys = new java.util.TreeSet<>();
            for (java.util.Iterator<String> it = j.keys(); it.hasNext(); ) keys.add(it.next());   // keySet() нет в android.jar
            StringBuilder b = new StringBuilder("{");
            for (String k : keys) if (!k.equals("id")) b.append(k).append('=').append(sortedString(j.get(k))).append(',');
            return b.append('}').toString();
        }
        if (o instanceof org.json.JSONArray) {
            org.json.JSONArray a = (org.json.JSONArray) o;
            StringBuilder b = new StringBuilder("[");
            java.util.List<String> parts = new java.util.ArrayList<>();
            for (int i = 0; i < a.length(); i++) parts.add(sortedString(a.get(i)));
            java.util.Collections.sort(parts);   // порядок мер на сервере не гарантирован
            for (String x : parts) b.append(x).append(',');
            return b.append(']').toString();
        }
        return String.valueOf(o);
    }
}
