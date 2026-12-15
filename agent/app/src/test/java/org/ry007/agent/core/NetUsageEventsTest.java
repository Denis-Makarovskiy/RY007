package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** Все имена и пакеты выдуманные. */
public class NetUsageEventsTest {
    private static final long H = 1_800_000_000_000L;   // кратно часу

    private static JSONObject hour(String pkg, int domains) throws Exception {
        JSONArray ds = new JSONArray();
        for (int i = 0; i < domains; i++) ds.put(new JSONObject().put("domain", "site" + i + ".example").put("bytes", 10 + i).put("connections", 1));
        return new JSONObject().put("hour_start_ms", H).put("package", pkg).put("bytes_up", 100).put("bytes_down", 900)
                .put("connections", 4).put("domains", ds);
    }

    @Test
    public void buildsEventPerSchema() throws Exception {
        NetUsageEvents.Result r = NetUsageEvents.build(new JSONArray().put(hour("org.example.a", 2)).toString());
        assertEquals(1, r.events.size());
        assertEquals(0, r.rejected);
        JSONObject e = r.events.get(0);
        assertEquals("net_usage", e.getString("type"));
        assertEquals(Iso.format(H), e.getString("hour_start"));
        assertEquals(Iso.format(H + 3_600_000L), e.getString("occurred_at"));   // конец часа
        assertEquals("org.example.a", e.getString("untrusted_package"));
        assertEquals(100, e.getLong("bytes_up"));
        assertEquals(900, e.getLong("bytes_down"));
        assertEquals(4, e.getLong("connections"));
        assertEquals(2, e.getJSONArray("domains").length());
        JSONObject d = e.getJSONArray("domains").getJSONObject(0);
        assertEquals("site0.example", d.getString("untrusted_domain"));
        assertEquals(10, d.getLong("bytes"));
        assertTrue(e.getString("event_id").matches("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$"));
        // ровно поля схемы сервера (extra=forbid)
        assertEquals(9, e.length());
    }

    @Test
    public void atMost20DomainsAndTrimmedLengths() throws Exception {
        StringBuilder longPkg = new StringBuilder();
        for (int i = 0; i < 400; i++) longPkg.append('a');
        JSONObject h = hour(longPkg.toString(), 30);
        h.getJSONArray("domains").put(new JSONObject().put("domain", "").put("bytes", 1));
        JSONObject e = NetUsageEvents.build(new JSONArray().put(h).toString()).events.get(0);
        assertEquals(NetUsageEvents.MAX_DOMAINS, e.getJSONArray("domains").length());
        assertEquals(255, e.getString("untrusted_package").length());
        StringBuilder longDom = new StringBuilder();
        for (int i = 0; i < 300; i++) longDom.append('b');
        JSONObject h2 = hour("org.example.a", 0);
        h2.getJSONArray("domains").put(new JSONObject().put("domain", longDom.toString()).put("bytes", 1).put("connections", 1));
        JSONObject e2 = NetUsageEvents.build(new JSONArray().put(h2).toString()).events.get(0);
        assertEquals(253, e2.getJSONArray("domains").getJSONObject(0).getString("untrusted_domain").length());
    }

    @Test
    public void clampsNumbersAndCleansControlChars() throws Exception {
        JSONObject h = hour("org.example\u0001.a", 1);
        h.put("bytes_up", -5).put("bytes_down", Long.MAX_VALUE).put("connections", 5_000_000_000L);
        JSONObject e = NetUsageEvents.build(new JSONArray().put(h).toString()).events.get(0);
        assertEquals(0, e.getLong("bytes_up"));
        assertEquals(NetUsageEvents.BYTES_MAX, e.getLong("bytes_down"));
        assertEquals(NetUsageEvents.CONNECTIONS_MAX, e.getLong("connections"));
        assertFalse(e.getString("untrusted_package").contains("\u0001"));
    }

    @Test
    public void rejectsBadRecordsKeepsOthers() throws Exception {
        JSONArray a = new JSONArray().put(hour("org.example.a", 1)).put(hour("", 1))
                .put(new JSONObject(hour("org.example.b", 1).toString()).put("hour_start_ms", H + 5))
                .put(new JSONObject(hour("org.example.c", 1).toString()).put("hour_start_ms", 0)).put("мусор")
                .put(hour("org.example.d", 0));
        NetUsageEvents.Result r = NetUsageEvents.build(a.toString());
        assertEquals(2, r.events.size());
        assertEquals(4, r.rejected);
        assertEquals(0, r.events.get(1).getJSONArray("domains").length());
    }

    @Test
    public void notAnArrayIsUnparsable() {
        assertTrue(NetUsageEvents.build("core_unavailable").unparsable);
        assertTrue(NetUsageEvents.build(null).unparsable);
        assertTrue(NetUsageEvents.build("{}").unparsable);
        NetUsageEvents.Result empty = NetUsageEvents.build("[]");
        assertFalse(empty.unparsable);
        assertEquals(0, empty.events.size());
    }

    @Test
    public void eventIdsDiffer() throws Exception {
        NetUsageEvents.Result r = NetUsageEvents.build(new JSONArray().put(hour("org.example.a", 0)).put(hour("org.example.b", 0)).toString());
        assertTrue(!r.events.get(0).getString("event_id").equals(r.events.get(1).getString("event_id")));
    }

    @Test
    public void overflowDelta() {
        assertEquals(0, NetUsageEvents.overflowDelta(0, 0));
        assertEquals(3, NetUsageEvents.overflowDelta(0, 3));
        assertEquals(2, NetUsageEvents.overflowDelta(3, 5));
        assertEquals(1, NetUsageEvents.overflowDelta(10, 1));   // процесс VPN перезапущен
        assertEquals(0, NetUsageEvents.overflowDelta(5, 5));
    }
}
