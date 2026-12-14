package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;

import org.json.JSONObject;
import org.junit.Test;

public class MiscTest {
    @Test
    public void serverUrlAcceptsHttpsOnlyExceptLocalDebug() {
        assertEquals("https://example.org", ServerUrl.normalize(" https://Example.org/ ", false));
        assertEquals("https://example.org:8443", ServerUrl.normalize("example.org:8443/path?x=1", false));
        assertNull(ServerUrl.normalize("http://example.org", false));
        assertNull(ServerUrl.normalize("http://example.org", true));
        assertEquals("http://10.0.2.2:8000", ServerUrl.normalize("http://10.0.2.2:8000", true));
        assertNull(ServerUrl.normalize("http://10.0.2.2:8000", false));
        assertNull(ServerUrl.normalize("https://user:pw" + "@example.org", false));
        assertNull(ServerUrl.normalize("", false));
        assertNull(ServerUrl.normalize("ftp://example.org", false));
    }

    @Test
    public void timeDriftDetectsJumpsOnlyOnSameBoot() {
        assertEquals(0, TimeDriftDetector.drift(1_000_000, 1000, 1_060_000, 61_000, true));
        assertEquals(3_600_000, TimeDriftDetector.drift(1_000_000, 1000, 4_660_000, 61_000, true));
        assertEquals(-600_000, TimeDriftDetector.drift(1_000_000, 1000, 460_000, 61_000, true));
        assertEquals(0, TimeDriftDetector.drift(1_000_000, 1000, 9_999_999, 5, false));
    }

    @Test
    public void installDiffIgnoresFirstRun() {
        TreeSet<String> known = new TreeSet<>(Arrays.asList("a", "b"));
        TreeSet<String> now = new TreeSet<>(Arrays.asList("a", "b", "c"));
        assertEquals(Collections.singleton("c"), InstallDiff.added(known, now, false));
        assertTrue(InstallDiff.added(new TreeSet<String>(), now, true).isEmpty());
    }

    @Test
    public void usageSelectionDropsTinyOwnAndKeepsTop() {
        List<UsageAggregator.Entry> raw = Arrays.asList(new UsageAggregator.Entry("a", 3000), new UsageAggregator.Entry("org.ry007.agent", 99_000),
                new UsageAggregator.Entry("b", 60_000), new UsageAggregator.Entry("c", 120_000));
        List<UsageAggregator.Entry> r = UsageAggregator.select(raw, "org.ry007.agent");
        assertEquals(2, r.size());
        assertEquals("c", r.get(0).pkg);
    }

    @Test
    public void deviceOwnerAndVpnAppVersionOnlyWhenKnown() throws Exception {
        JSONObject ds = SignalEvents.deviceState(1_700_000_000_000L, 50, false, "wifi", 0, null, "1", false);
        assertFalse(SignalEvents.withDeviceOwner(ds, null).has("device_owner"));   // проверка упала — «неизвестно»
        assertTrue(SignalEvents.withDeviceOwner(ds, true).getBoolean("device_owner"));
        assertFalse(SignalEvents.withDeviceOwner(ds, false).getBoolean("device_owner"));

        VpnStatus st = VpnStatus.unknown();
        assertEquals("0.2.1", SignalEvents.vpnBlock("app", true, st, 0, "0.2.1").getString("app_version"));
        assertFalse(SignalEvents.vpnBlock("app", true, st, 0, null).has("app_version"));
        assertFalse(SignalEvents.vpnBlock("app", true, st, 0, "").has("app_version"));
        assertFalse(SignalEvents.vpnBlock("app", true, st, 0, "bad version!").has("app_version"));
        assertFalse(SignalEvents.vpnBlock("none", false, st, 0, "0.2.1").has("app_version"));   // не установлено
        assertFalse(SignalEvents.vpnBlock("app", true, st, 0).has("app_version"));
        StringBuilder long60 = new StringBuilder();
        for (int i = 0; i < 60; i++) long60.append('1');
        assertEquals(40, SignalEvents.vpnBlock("app", true, st, 0, long60.toString()).getString("app_version").length());
    }

    @Test
    public void signalEventsMatchServerSchemaShape() throws Exception {
        JSONObject s = SignalEvents.deviceState(1_700_000_000_000L, 150, true, "wifi", 0, "bad version!", "0.1.0", false);
        assertEquals(100, s.getInt("battery_percent"));
        assertFalse(s.has("last_policy_at"));      // «неизвестно», а не выдуманное время
        assertFalse(s.has("policy_version"));
        JSONObject e = SignalEvents.agentEvent(1_700_000_000_000L, "policy_rejected", "Bad Signature!", 1);
        assertEquals("bad_signature_", e.getString("reason"));
        JSONObject t = SignalEvents.tamper(1_700_000_000_000L, "signature_invalid", "a\u0000b");
        assertEquals("a b", t.getString("untrusted_detail"));
    }

    @Test
    public void vendorProfileChosenByManufacturer() {
        assertEquals("xiaomi_hyperos", VendorProfile.forDevice("Xiaomi", "Redmi").id);
        assertEquals("xiaomi_hyperos", VendorProfile.forDevice("unknown", "POCO").id);
        assertEquals("default", VendorProfile.forDevice("samsung", "samsung").id);
        assertEquals("default", VendorProfile.forDevice(null, null).id);
    }

    @Test
    public void setupChecklistRequiresUsageAccessAndReportsMissing() {
        SetupChecklist.Facts f = new SetupChecklist.Facts();
        List<SetupChecklist.Item> items = SetupChecklist.build(f, VendorProfile.XIAOMI_HYPEROS);
        assertFalse(SetupChecklist.requiredDone(items));
        assertTrue(SetupChecklist.missingCode(items).startsWith("usage"));
        f.usageAccess = true;
        assertTrue(SetupChecklist.requiredDone(SetupChecklist.build(f, VendorProfile.DEFAULT)));
        assertEquals(5, items.size());   // у Xiaomi есть шаг «Автозапуск»
        assertEquals(4, SetupChecklist.build(f, VendorProfile.DEFAULT).size());
    }

    @Test
    public void ed25519Rfc8032Vector1() {
        byte[] pk = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");
        byte[] sig = hex("e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b");
        assertTrue(Ed25519.verify(pk, new byte[0], sig));
        assertFalse(Ed25519.verify(pk, new byte[]{1}, sig));
        assertFalse(Ed25519.verify(pk, new byte[0], new byte[10]));
    }

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }
}
