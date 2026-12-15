package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/** ADR-017: новые поля device_state, app_session, screen, lifecycle, event_id; решения о системных приложениях и lifecycle. */
public class DeviceStateV2Test {
    @Test
    public void timezoneFollowsServerPattern() {
        assertEquals("Europe/Moscow", DeviceExtras.timezone("Europe/Moscow"));
        assertEquals("America/Argentina/Buenos_Aires", DeviceExtras.timezone("America/Argentina/Buenos_Aires"));
        assertEquals("UTC", DeviceExtras.timezone("UTC"));
        assertNull(DeviceExtras.timezone("GMT+03:00"));
        assertNull(DeviceExtras.timezone(""));
        assertNull(DeviceExtras.timezone(null));
        assertNull(DeviceExtras.timezone("A/B/C/D"));
    }

    @Test
    public void chargingSource() {
        assertNull(DeviceExtras.chargingSource(-1));
        assertEquals("none", DeviceExtras.chargingSource(0));
        assertEquals("ac", DeviceExtras.chargingSource(1));
        assertEquals("usb", DeviceExtras.chargingSource(2));
        assertEquals("wireless", DeviceExtras.chargingSource(4));
        assertEquals("ac", DeviceExtras.chargingSource(8));
    }

    @Test
    public void headphones() {
        assertEquals("unknown", DeviceExtras.headphones(null));
        assertEquals("none", DeviceExtras.headphones(new int[]{2, 1}));            // динамик, трубка
        assertEquals("bluetooth", DeviceExtras.headphones(new int[]{2, 8}));
        assertEquals("bluetooth", DeviceExtras.headphones(new int[]{7}));
        assertEquals("wired", DeviceExtras.headphones(new int[]{3}));
        assertEquals("wired", DeviceExtras.headphones(new int[]{22}));
        assertEquals("wired", DeviceExtras.headphones(new int[]{8, 4}));            // проводные важнее
    }

    @Test
    public void deviceStateBlocksMatchServerSchema() throws Exception {
        JSONObject ds = SignalEvents.deviceState(1_700_000_000_000L, 50, false, "wifi", 0, null, "0.1", false);
        SignalEvents.withDeviceExtras(ds, "Asia/Almaty", "usb", "bluetooth", CollectPolicy.of(true, false));
        assertEquals("Asia/Almaty", ds.getString("timezone"));
        assertEquals("usb", ds.getString("charging_source"));
        assertEquals("bluetooth", ds.getString("headphones"));
        assertTrue(ds.getJSONObject("collect").getBoolean("domains"));
        assertFalse(ds.getJSONObject("collect").getBoolean("comms"));
        assertFalse(ds.has("comms"));   // права на звонки и SMS — не здесь
        JSONObject empty = SignalEvents.withDeviceExtras(SignalEvents.deviceState(1_700_000_000_000L, 50, false, "wifi", 0, null, "0.1", false),
                "GMT+03:00", null, "bogus", null);
        assertFalse(empty.has("timezone") || empty.has("charging_source") || empty.has("headphones") || empty.has("collect"));
    }

    @Test
    public void appSessionScreenLifecycleShape() throws Exception {
        long s = 1_700_000_000_000L, e = s + 125_000;
        JSONObject a = SignalEvents.appSession("com.example.app", "App", s, e, true);
        assertEquals("app_session", a.getString("type"));
        assertEquals(125, a.getInt("seconds"));
        assertEquals(a.getString("ended_at"), a.getString("occurred_at"));
        assertEquals(Iso.format(s), a.getString("started_at"));
        assertTrue(a.getBoolean("system"));
        assertEquals("unlock", SignalEvents.screen(s, "unlock").getString("kind"));
        JSONObject b = SignalEvents.lifecycle(s, "boot", 77, null, 0);
        assertEquals(77, b.getLong("uptime_s"));
        assertFalse(b.has("reason") || b.has("last_alive_at"));
        JSONObject st = SignalEvents.lifecycle(s, "agent_start", -1, "restart", s - 60_000);
        assertEquals("restart", st.getString("reason"));
        assertEquals(Iso.format(s - 60_000), st.getString("last_alive_at"));
        assertFalse(st.has("uptime_s"));
        assertFalse(SignalEvents.lifecycle(s, "agent_start", -1, "weird", 0).has("reason"));
    }

    @Test
    public void systemAppDecision() {
        String self = "org.ry007.agent";
        assertTrue(SystemApps.isSystem(self, self, false, true, false));
        assertTrue(SystemApps.isSystem("org.ry007.vpn", self, false, true, false));
        assertTrue(SystemApps.isSystem("com.miui.home", self, true, true, true));          // лаунчер по умолчанию
        assertTrue(SystemApps.isSystem("com.android.permissioncontroller", self, true, false, false));
        assertFalse(SystemApps.isSystem("com.android.camera", self, true, true, false));   // системное, но со значком: обычное
        assertFalse(SystemApps.isSystem("org.example.game", self, false, true, false));
        assertFalse(SystemApps.isSystem("org.example.hidden", self, false, false, false)); // не системное, значка нет: обычное
        assertFalse(SystemApps.isSystem("", self, true, false, false));
    }

    @Test
    public void startReasons() {
        assertNull(Lifecycle.startReason(null, "5", 0, 3));                   // первый запуск
        assertEquals("boot", Lifecycle.startReason("4", "5", 3, 3));
        assertEquals("boot", Lifecycle.startReason("4", "5", 3, 4));          // загрузка важнее обновления
        assertEquals("update", Lifecycle.startReason("5", "5", 3, 4));
        assertEquals("restart", Lifecycle.startReason("5", "5", 3, 3));
        assertEquals("restart", Lifecycle.startReason("", "", 3, 3));
    }

    @Test
    public void throttleAndBatteryLow() {
        assertTrue(Lifecycle.allow(0, 1000, 300_000));
        assertFalse(Lifecycle.allow(1000, 100_000, 300_000));
        assertTrue(Lifecycle.allow(1000, 301_000, 300_000));
        assertTrue(Lifecycle.allow(5000, 1000, 300_000));                      // часы откатились
        assertTrue(Lifecycle.batteryLowNow(10, false, false));
        assertFalse(Lifecycle.batteryLowNow(10, true, false));
        assertFalse(Lifecycle.batteryLowNow(10, false, true));
        assertFalse(Lifecycle.batteryLowNow(40, false, false));
        assertFalse(Lifecycle.batteryLowNow(-1, false, false));
        assertTrue(Lifecycle.batteryLowRearm(30, false));
        assertTrue(Lifecycle.batteryLowRearm(5, true));
        assertFalse(Lifecycle.batteryLowRearm(16, false));
    }
}
