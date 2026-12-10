package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;

import java.nio.charset.StandardCharsets;

import org.json.JSONObject;
import org.junit.Test;

/** Интервал геолокации из подписанной политики: device.location_interval_min (0..1440, 0 — выключено, нет поля — не трогать). */
public class LocationPolicyTest {
    private static PolicyEnvelope env(String device) throws Exception {
        String json = "{\"device_id\":\"d\",\"version\":\"v\",\"server_time\":\"2026-12-10T21:00:00Z\",\"show_reasons\":true,\"measures\":[]"
                + (device == null ? "" : ",\"device\":" + device) + "}";
        return PolicyEnvelope.parse(json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    public void parsesInterval() throws Exception {
        assertEquals(15, env("{\"location_interval_min\":15}").locationIntervalMin);
        assertEquals(0, env("{\"location_interval_min\":0}").locationIntervalMin);
        assertEquals(1440, env("{\"location_interval_min\":1440}").locationIntervalMin);
    }

    @Test
    public void missingOrBadKeepsPrevious() throws Exception {
        assertEquals(-1, env(null).locationIntervalMin);
        assertEquals(-1, env("{}").locationIntervalMin);
        assertEquals(-1, env("{\"location_interval_min\":\"15\"}").locationIntervalMin);
        assertEquals(-1, env("{\"location_interval_min\":-5}").locationIntervalMin);
        assertEquals(-1, env("{\"location_interval_min\":99999}").locationIntervalMin);
        assertEquals(-1, env("{\"location_interval_min\":1.5}").locationIntervalMin);
        assertEquals(-1, PolicyEnvelope.locationInterval(new JSONObject("{\"location_interval_min\":true}")));
        assertEquals(-1, PolicyEnvelope.EMPTY.locationIntervalMin);
    }
}
