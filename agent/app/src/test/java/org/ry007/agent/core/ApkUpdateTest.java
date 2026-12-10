package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;
import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Предложения APK из подписанной конфигурации и решения установки (S3-RELEASE). Все значения выдуманные. */
public class ApkUpdateTest {
    static final String SHA = "ab".repeat(32);
    static final String CERT = "cd".repeat(32);
    static final String DEV = "dev-1";

    static final class MemStore implements KeyValueStore {
        final Map<String, String> m = new HashMap<>();
        public String get(String k) { return m.get(k); }
        public void put(String k, String v) { m.put(k, v); }
        public void remove(String k) { m.remove(k); }
    }

    static ApkOffer offer(long code) throws Exception {
        return ApkOffer.parse(new JSONObject().put("version_code", code).put("url", "https://example.invalid/a.apk").put("sha256", SHA));
    }

    // --- подписанная конфигурация ---------------------------------------------------------------------------------------
    static final Ed25519PrivateKeyParameters SK = new Ed25519PrivateKeyParameters(new byte[32]);   // тестовый ключ: нули

    static String signed(String envelopeJson, byte[] prefix, String keyId) {
        byte[] env = envelopeJson.getBytes(StandardCharsets.UTF_8);
        byte[] msg = new byte[prefix.length + env.length];
        System.arraycopy(prefix, 0, msg, 0, prefix.length);
        System.arraycopy(env, 0, msg, prefix.length, env.length);
        Ed25519Signer s = new Ed25519Signer();
        s.init(true, SK);
        s.update(msg, 0, msg.length);
        return "{\"key_id\":\"" + keyId + "\",\"envelope\":\"" + Base64Url.encode(env) + "\",\"signature\":\"" + Base64Url.encode(s.generateSignature()) + "\"}";
    }

    static final String PUB = Base64Url.encode(SK.generatePublicKey().getEncoded());

    static String env(String apkJson) {
        // форма, которую отдаёт сервер (ry007/vpn.py build_config): остальные поля агент не читает
        return "{\"v\":1,\"device_id\":\"" + DEV + "\",\"server_time\":\"2026-12-10T10:00:00Z\",\"tunnel\":null"
                + (apkJson == null ? "" : ",\"apk\":" + apkJson) + "}";
    }

    static final String OK_APK = "{\"vpn\":{\"version_code\":7,\"version_name\":\"0.2.1\",\"url\":\"https://example.invalid/v.apk\",\"sha256\":\"" + SHA + "\"},"
            + "\"agent\":{\"version_code\":9,\"url\":\"https://example.invalid/a.apk\",\"sha256\":\"" + SHA + "\"}}";

    @Test public void offersFromSignedConfig() {
        ApkOffers.Result r = ApkOffers.verify(signed(env(OK_APK), ApkOffers.PREFIX, "k1"), PUB, "k1", DEV, 0);
        assertTrue(r.reason(), r.ok());
        assertEquals(7, r.vpn.versionCode);
        assertEquals("0.2.1", r.vpn.versionName);
        assertEquals(9, r.agent.versionCode);
        assertEquals("", r.agent.versionName);
        assertFalse(r.vpnMalformed || r.agentMalformed);
    }

    @Test public void noApkSectionMeansNoOffer() {
        ApkOffers.Result r = ApkOffers.verify(signed(env(null), ApkOffers.PREFIX, "k1"), PUB, "k1", DEV, 0);
        assertTrue(r.ok());
        assertNull(r.vpn);
        assertNull(r.agent);
        assertFalse(r.vpnMalformed);
    }

    @Test public void signatureKeyDeviceAndReplayChecks() {
        String good = signed(env(OK_APK), ApkOffers.PREFIX, "k1");
        assertEquals(ApkOffers.Status.KEY_MISMATCH, ApkOffers.verify(good, PUB, "other", DEV, 0).status);
        assertEquals(ApkOffers.Status.DEVICE_MISMATCH, ApkOffers.verify(good, PUB, "k1", "dev-2", 0).status);
        long future = Iso.parseMs("2026-12-10T10:00:01Z");
        assertEquals(ApkOffers.Status.STALE, ApkOffers.verify(good, PUB, "k1", DEV, future).status);   // воспроизведение старого ответа
        // подпись с префиксом политики не годится
        assertEquals(ApkOffers.Status.BAD_SIGNATURE, ApkOffers.verify(signed(env(OK_APK), PolicyVerifier.PREFIX, "k1"), PUB, "k1", DEV, 0).status);
        // подмена содержимого после подписи
        String tampered = good.replace(Base64Url.encode(env(OK_APK).getBytes(StandardCharsets.UTF_8)),
                Base64Url.encode(env(OK_APK.replace("\"version_code\":7", "\"version_code\":8")).getBytes(StandardCharsets.UTF_8)));
        assertEquals(ApkOffers.Status.BAD_SIGNATURE, ApkOffers.verify(tampered, PUB, "k1", DEV, 0).status);
        assertEquals(ApkOffers.Status.BAD_FORMAT, ApkOffers.verify("not json", PUB, "k1", DEV, 0).status);
    }

    @Test public void malformedOfferIsRejectedNotTrusted() {
        // Android org.json приводит типы молча, поэтому разбор строгий: строка вместо числа, null, http, плохой хеш
        String[] bad = {
                "{\"vpn\":{\"version_code\":\"7\",\"url\":\"https://example.invalid/v.apk\",\"sha256\":\"" + SHA + "\"}}",
                "{\"vpn\":{\"version_code\":7.5,\"url\":\"https://example.invalid/v.apk\",\"sha256\":\"" + SHA + "\"}}",
                "{\"vpn\":{\"version_code\":0,\"url\":\"https://example.invalid/v.apk\",\"sha256\":\"" + SHA + "\"}}",
                "{\"vpn\":{\"version_code\":7,\"url\":null,\"sha256\":\"" + SHA + "\"}}",
                "{\"vpn\":{\"version_code\":7,\"url\":\"http://example.invalid/v.apk\",\"sha256\":\"" + SHA + "\"}}",
                "{\"vpn\":{\"version_code\":7,\"url\":\"https://example.invalid/v.apk\",\"sha256\":\"zz\"}}",
                "{\"vpn\":{\"version_code\":7,\"url\":\"https://example.invalid/v.apk\"}}",
                "{\"vpn\":{\"version_code\":7,\"version_name\":null,\"url\":\"https://example.invalid/v.apk\",\"sha256\":\"" + SHA + "\"}}",
                "{\"vpn\":\"x\"}",
                "{\"vpn\":null}",
        };
        for (String b : bad) {
            ApkOffers.Result r = ApkOffers.verify(signed(env(b), ApkOffers.PREFIX, "k1"), PUB, "k1", DEV, 0);
            assertTrue(b, r.ok());
            assertNull(b, r.vpn);
            assertTrue(b, r.vpnMalformed);
            assertFalse(b, r.agentMalformed);
        }
    }

    // --- решения -----------------------------------------------------------------------------------------------------
    @Test public void decideInstallUpdateOrNothing() throws Exception {
        MemStore st = new MemStore();
        assertEquals(ApkUpdate.Verdict.NOTHING, ApkUpdate.decide(null, -1, st, "vpn", 1000));
        assertEquals(ApkUpdate.Verdict.INSTALL, ApkUpdate.decide(offer(7), -1, st, "vpn", 1000));   // не установлен
        assertEquals(ApkUpdate.Verdict.INSTALL, ApkUpdate.decide(offer(7), 6, st, "vpn", 1000));    // обновление
        assertEquals(ApkUpdate.Verdict.NOTHING, ApkUpdate.decide(offer(7), 7, st, "vpn", 1000));    // уже стоит
        assertEquals(ApkUpdate.Verdict.NOTHING, ApkUpdate.decide(offer(7), 9, st, "vpn", 1000));    // понижать нельзя
    }

    @Test public void failureBackoffGrowsAndResetsForNewVersion() throws Exception {
        MemStore st = new MemStore();
        long t = 10_000_000L;
        ApkUpdate.recordFailure(st, "vpn", 7, t);
        assertEquals(ApkUpdate.Verdict.WAIT, ApkUpdate.decide(offer(7), -1, st, "vpn", t + 29 * 60_000L));
        assertEquals(ApkUpdate.Verdict.INSTALL, ApkUpdate.decide(offer(7), -1, st, "vpn", t + 30 * 60_000L));
        ApkUpdate.recordFailure(st, "vpn", 7, t);   // второй сбой подряд: час
        assertEquals(ApkUpdate.Verdict.WAIT, ApkUpdate.decide(offer(7), -1, st, "vpn", t + 59 * 60_000L));
        assertEquals(ApkUpdate.Verdict.INSTALL, ApkUpdate.decide(offer(7), -1, st, "vpn", t + 60 * 60_000L));
        assertEquals(ApkUpdate.Verdict.INSTALL, ApkUpdate.decide(offer(8), -1, st, "vpn", t + 1));   // новая версия: сразу
        assertEquals(ApkUpdate.Verdict.INSTALL, ApkUpdate.decide(offer(7), -1, st, "vpn", t - 5));   // часы ушли назад: не застреваем
        assertEquals(ApkUpdate.Verdict.INSTALL, ApkUpdate.decide(offer(7), -1, st, "agent", t));      // другая цель не затронута
        assertEquals(30 * 60_000L, ApkUpdate.backoffMs(1));
        assertEquals(24 * 3_600_000L, ApkUpdate.backoffMs(50));
        ApkUpdate.decide(offer(7), 7, st, "vpn", t);   // установилось: сбои забыты
        assertNull(st.get("apk_vpn_fail_code"));
    }

    // --- проверка файла ---------------------------------------------------------------------------------------------
    @Test public void verifyFile() throws Exception {
        ApkOffer o = offer(7);
        List<String> pins = Collections.singletonList(CERT.toUpperCase());
        List<String> certs = Collections.singletonList(CERT);
        List<String> none = Collections.emptyList();
        assertNull(ApkUpdate.verifyFile("org.ry007.vpn", o, SHA, "org.ry007.vpn", 7, certs, pins, none));
        assertEquals("digest_mismatch", ApkUpdate.verifyFile("org.ry007.vpn", o, "00".repeat(32), "org.ry007.vpn", 7, certs, pins, none));
        assertEquals("digest_mismatch", ApkUpdate.verifyFile("org.ry007.vpn", o, null, "org.ry007.vpn", 7, certs, pins, none));
        assertEquals("package_mismatch", ApkUpdate.verifyFile("org.ry007.vpn", o, SHA, "org.evil", 7, certs, pins, none));
        assertEquals("version_mismatch", ApkUpdate.verifyFile("org.ry007.vpn", o, SHA, "org.ry007.vpn", 6, certs, pins, none));
        assertEquals("no_cert", ApkUpdate.verifyFile("org.ry007.vpn", o, SHA, "org.ry007.vpn", 7, none, pins, none));
        assertEquals("cert_mismatch", ApkUpdate.verifyFile("org.ry007.vpn", o, SHA, "org.ry007.vpn", 7, Collections.singletonList("ee".repeat(32)), pins, none));
        // два подписанта, один чужой
        assertEquals("cert_mismatch", ApkUpdate.verifyFile("org.ry007.vpn", o, SHA, "org.ry007.vpn", 7, Arrays.asList(CERT, "ee".repeat(32)), pins, none));
        // отладка: пинов нет, подпись должна совпасть с подписью агента
        assertNull(ApkUpdate.verifyFile("org.ry007.vpn", o, SHA, "org.ry007.vpn", 7, certs, none, Collections.singletonList(CERT)));
        assertEquals("cert_mismatch", ApkUpdate.verifyFile("org.ry007.vpn", o, SHA, "org.ry007.vpn", 7, certs, none, Collections.singletonList("ee".repeat(32))));
        assertEquals("cert_unpinned", ApkUpdate.verifyFile("org.ry007.vpn", o, SHA, "org.ry007.vpn", 7, certs, none, none));
    }

    @Test public void redirectsOnlyHttps() {
        String cur = "https://github.example/o/r/releases/download/v1/a.apk";
        assertEquals("https://objects.example/x?sig=a%20b&e=1", ApkUpdate.redirectTarget(cur, "https://objects.example/x?sig=a%20b&e=1"));
        assertEquals("https://github.example/other/path", ApkUpdate.redirectTarget(cur, "/other/path"));
        assertNull(ApkUpdate.redirectTarget(cur, "http://objects.example/x"));
        assertNull(ApkUpdate.redirectTarget(cur, "//objects.example/x"));
        assertNull(ApkUpdate.redirectTarget(cur, "ftp://objects.example/x"));
        assertNull(ApkUpdate.redirectTarget(cur, "https://objects.example/a b"));
        assertNull(ApkUpdate.redirectTarget(cur, null));
        assertNull(ApkUpdate.redirectTarget(cur, ""));
        assertNotNull(ApkUpdate.redirectTarget(cur, "https://objects.example/" + "a".repeat(1500)));   // длинная подписанная ссылка хранилища
    }

    @Test public void installStatusReasons() {
        assertEquals("ok", ApkUpdate.installReason(0));
        assertEquals("needs_user_action", ApkUpdate.installReason(-1));
        assertEquals("install_blocked", ApkUpdate.installReason(2));
        assertEquals("install_incompatible", ApkUpdate.installReason(7));
        assertTrue(ApkUpdate.installReason(1234).matches("[a-z0-9_]{1,40}"));
        assertTrue(ApkUpdate.installReason(-77).matches("[a-z0-9_]{1,40}"));
    }

    @Test public void hexIsLowercaseSha() throws Exception {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                ApkUpdate.hex(java.security.MessageDigest.getInstance("SHA-256").digest(new byte[0])));
    }
}
