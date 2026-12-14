package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/** ADR-013: раздел device.red_flags подписанной политики и мелкая склейка (чек-лист, события). */
public class RedFlagsPolicyTest {
    @Test
    public void realServerVectorsParse() throws Exception {
        Vectors v = new Vectors();
        PolicyVerifier.Result def = v.verify("valid");
        assertTrue(def.ok());
        RedFlagsPolicy p = def.envelope.redFlags;
        assertTrue(p.enabled);
        assertTrue(p.watches("org.telegram.messenger") && p.watches("com.whatsapp") && p.watches("com.vkontakte.android"));
        assertFalse(p.watches("com.example.game"));
        assertNull(p.helplinePhone);   // номера по умолчанию нет
        assertEquals(5, p.unknownDailyCap);

        PolicyVerifier.Result custom = v.verify("with_red_flags");
        assertTrue(custom.ok());
        RedFlagsPolicy c = custom.envelope.redFlags;
        assertTrue(c.watches("org.example.chat") && c.watches("com.example.messenger"));
        assertFalse(c.watches("org.telegram.messenger"));
        assertEquals("000-00-00", c.helplinePhone);
        assertEquals("Тестовая линия доверия", c.helplineLabel);

        PolicyVerifier.Result off = v.verify("red_flags_off");
        assertTrue(off.ok());
        assertFalse(off.envelope.redFlags.enabled);
        assertFalse(off.envelope.redFlags.watches("org.telegram.messenger"));
    }

    @Test
    public void noSectionOrBadSectionMeansOff() throws Exception {
        assertFalse(RedFlagsPolicy.parse(null).enabled);
        assertFalse(RedFlagsPolicy.parse(new JSONObject("{}")).enabled);
        assertFalse(RedFlagsPolicy.parse(new JSONObject("{\"enabled\":\"yes\"}")).enabled);
        assertFalse(RedFlagsPolicy.parse(new JSONObject("{\"enabled\":1}")).enabled);
        assertFalse(RedFlagsPolicy.parse(new JSONObject("{\"enabled\":false}")).enabled);
        // старый сервер: раздела device.red_flags в envelope нет, пустая политика тоже «выключено»
        assertFalse(PolicyEnvelope.EMPTY.redFlags.enabled);
    }

    @Test
    public void envelopeFromOldServerHasRedFlagsOff() throws Exception {
        String old = "{\"device_id\":\"d\",\"version\":\"v\",\"server_time\":\"2026-12-09T10:00:00Z\",\"show_reasons\":true,\"measures\":[]}";
        assertFalse(PolicyEnvelope.parse(old.getBytes(java.nio.charset.StandardCharsets.UTF_8)).redFlags.enabled);
        String badSection = "{\"device_id\":\"d\",\"version\":\"v\",\"server_time\":\"2026-12-09T10:00:00Z\",\"show_reasons\":true,\"measures\":[],"
                + "\"device\":{\"red_flags\":\"on\"}}";
        assertFalse(PolicyEnvelope.parse(badSection.getBytes(java.nio.charset.StandardCharsets.UTF_8)).redFlags.enabled);
    }

    @Test
    public void enabledWithBadPackagesFallsBackToDefaultsNotToOff() throws Exception {
        RedFlagsPolicy p = RedFlagsPolicy.parse(new JSONObject("{\"enabled\":true,\"packages\":[\"bad pkg!\",5,\"\"]}"));
        assertTrue(p.enabled);
        assertTrue(p.watches("org.telegram.messenger"));
    }

    @Test
    public void capAndHelplineAreValidated() throws Exception {
        RedFlagsPolicy p = RedFlagsPolicy.parse(new JSONObject("{\"enabled\":true,\"unknown_daily_cap\":9999,\"helpline\":{\"label\":\"x\",\"phone\":\"<script>\"}}"));
        assertEquals(RedFlagsPolicy.DEFAULT_UNKNOWN_CAP, p.unknownDailyCap);
        assertNull(p.helplinePhone);
        RedFlagsPolicy q = RedFlagsPolicy.parse(new JSONObject("{\"enabled\":true,\"unknown_daily_cap\":2,\"helpline\":{\"phone\":\"+000 11-22\"}}"));
        assertEquals(2, q.unknownDailyCap);
        assertEquals("+000 11-22", q.helplinePhone);
        assertNull(q.helplineLabel);
    }

    @Test
    public void packageListIsCapped() throws Exception {
        StringBuilder b = new StringBuilder("{\"enabled\":true,\"packages\":[");
        for (int i = 0; i < 200; i++) b.append(i == 0 ? "" : ",").append("\"org.example.app").append(i).append('"');
        RedFlagsPolicy p = RedFlagsPolicy.parse(new JSONObject(b.append("]}").toString()));
        assertEquals(RedFlagsPolicy.MAX_PACKAGES, p.packages.size());
    }

    // --- чек-лист «Нужно включить» ----------------------------------------------------------------------------------
    @Test
    public void setupItemsAppearOnlyWhenRedFlagsEnabled() {
        SetupChecklist.Facts f = new SetupChecklist.Facts();
        f.usageAccess = true;
        f.batteryUnrestricted = true;
        f.notifications = true;
        f.location = true;
        java.util.List<SetupChecklist.Item> off = SetupChecklist.build(f, VendorProfile.forDevice("Google", "google"));
        assertEquals("", SetupChecklist.missingCode(off));
        f.redFlagsEnabled = true;
        java.util.List<SetupChecklist.Item> on = SetupChecklist.build(f, VendorProfile.forDevice("Google", "google"));
        assertEquals("nacc_a11y_cont", SetupChecklist.missingCode(on));
        assertTrue(SetupChecklist.requiredDone(on));   // без них телефон работает: пункты не обязательные
        f.notificationAccess = true;
        f.contacts = true;
        assertEquals("a11y", SetupChecklist.missingCode(SetupChecklist.build(f, VendorProfile.forDevice("Google", "google"))));
        f.usageAccess = false;
        f.batteryUnrestricted = false;
        f.notifications = false;
        f.location = false;
        f.accessibility = false;
        f.notificationAccess = false;
        f.contacts = false;
        String all = SetupChecklist.missingCode(SetupChecklist.build(f, VendorProfile.forDevice("Google", "google")));
        assertEquals("usage_battery_notif_loc_nacc_a11y_cont", all);
        assertTrue(all.length() <= 40);
    }

    // --- события ---------------------------------------------------------------------------------------------------
    @Test
    public void redFlagEventMatchesServerSchema() throws Exception {
        JSONObject e = SignalEvents.redFlag(1_800_000_000_000L, "adult_stranger", 5, "org.telegram.messenger",
                "не говори родителям\u0007", "0123456789abcdef");
        assertEquals("red_flag", e.getString("type"));
        assertEquals(3, e.getInt("severity"));
        assertEquals("0123456789abcdef", e.getString("conversation_ref"));
        assertFalse(e.getString("untrusted_fragment").contains("\u0007"));
        assertFalse(SignalEvents.redFlag(1, "bullying", 1, "a.b", "x", "НЕ-ХЕШ").has("conversation_ref"));
        String long200 = new String(new char[400]).replace('\0', 'я');
        assertTrue(SignalEvents.redFlag(1, "bullying", 1, "a.b", long200, null).getString("untrusted_fragment").length() <= 162);
    }

    @Test
    public void deviceStateBlockHasOnlyFlagsAndNumbers() throws Exception {
        JSONObject ds = SignalEvents.deviceState(1_800_000_000_000L, 50, false, "wifi", 0, "v1", "1.0", false);
        SignalEvents.withRedFlags(ds, true, true, false, true, 1, 1_800_000_000_000L - 3600_000L);
        JSONObject b = ds.getJSONObject("red_flags");
        assertTrue(b.getBoolean("enabled") && b.getBoolean("notification_access") && !b.getBoolean("accessibility") && b.getBoolean("contacts"));
        assertEquals(1, b.getInt("dict_version"));
        assertTrue(b.has("last_text_at"));
        assertFalse(b.getBoolean("a11y_notifications") && !b.getBoolean("accessibility"));   // без службы уведомления через неё не читаются
        assertTrue(SignalEvents.withRedFlags(SignalEvents.deviceState(1, 50, false, "wifi", 0, "v1", "1.0", false), true, false, true, true, 1, 0)
                .getJSONObject("red_flags").getBoolean("a11y_notifications"));
        JSONObject none = SignalEvents.withRedFlags(SignalEvents.deviceState(1, 50, false, "wifi", 0, "v1", "1.0", false), false, false, false, false, 1, 0)
                .getJSONObject("red_flags");
        assertFalse(none.has("last_text_at"));   // не видел текста: поля нет («неизвестно»), а не «только что»
    }
}
