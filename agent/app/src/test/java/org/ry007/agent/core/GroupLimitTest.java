package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class GroupLimitTest {
    static JSONObject json() throws Exception {
        return new JSONObject().put("id", "11111111-1111-1111-1111-111111111111").put("rev", "abcdef0123456789").put("minutes", 30)
                .put("redirect_package", "com.duolingo").put("auto_categories", new JSONArray().put("game").put("video"))
                .put("packages", new JSONArray().put("org.example.chat").put("org.example.short"))
                .put("exclude", new JSONArray().put("org.example.chess"))
                .put("expires_at", "2027-01-25T10:00:00Z").put("reason", "причина")
                .put("days", new JSONArray()
                        .put(new JSONObject().put("day", "2026-12-26").put("start", "2026-12-25T23:00:00Z").put("end", "2026-12-26T23:00:00Z"))
                        .put(new JSONObject().put("day", "2026-12-27").put("start", "2026-12-26T23:00:00Z").put("end", "2026-12-27T23:00:00Z")));
    }

    private static PolicyEnvelope envelope(JSONObject device) throws Exception {
        return PolicyEnvelope.parse(new JSONObject().put("device_id", "d1").put("version", "v1").put("server_time", "2026-12-26T10:00:00Z")
                .put("show_reasons", true).put("measures", new JSONArray()).put("device", device).toString().getBytes(StandardCharsets.UTF_8));
    }

    private static long t(String iso) { return Iso.parseMs(iso); }

    @Test
    public void parsesAndPicksDayByServerTime() throws Exception {
        GroupLimit g = GroupLimit.parse(json());
        assertNotNull(g);
        assertEquals(1800, g.limitSeconds());
        assertEquals("причина", g.reason);
        assertEquals("2026-12-26", g.currentDay(t("2026-12-26T10:00:00Z")).day);
        assertEquals("2026-12-27", g.currentDay(t("2026-12-26T23:00:00Z")).day);
        assertNull(g.currentDay(t("2026-12-27T23:00:00Z")));   // отрезки кончились
        assertNull(g.currentDay(0));
        assertTrue(g.activeAt(t("2026-12-26T10:00:00Z")));
        assertFalse(g.activeAt(t("2027-01-25T10:00:00Z")));
        assertFalse(g.activeAt(t("2026-12-28T10:00:00Z")));
    }

    @Test
    public void expiredWithinDaysIsInactive() throws Exception {
        GroupLimit g = GroupLimit.parse(json().put("expires_at", "2026-12-26T09:00:00Z"));
        assertFalse(g.activeAt(t("2026-12-26T09:00:00Z")));
        assertTrue(g.activeAt(t("2026-12-26T08:59:59Z")));
    }

    @Test
    public void strictParse() throws Exception {
        String[] required = {"id", "rev", "minutes", "redirect_package", "auto_categories", "packages", "exclude", "expires_at", "days"};
        for (String k : required) {
            JSONObject o = json();
            o.remove(k);
            assertNull(k, GroupLimit.parse(o));
        }
        assertNull(GroupLimit.parse(json().put("minutes", 0)));
        assertNull(GroupLimit.parse(json().put("minutes", 601)));
        assertNull(GroupLimit.parse(json().put("minutes", "30")));
        assertNull(GroupLimit.parse(json().put("redirect_package", "bad pkg")));
        assertNull(GroupLimit.parse(json().put("auto_categories", new JSONArray().put("social"))));
        assertNull(GroupLimit.parse(json().put("packages", new JSONArray().put(1))));
        assertNull(GroupLimit.parse(json().put("expires_at", "вчера")));
        assertNull(GroupLimit.parse(json().put("days", new JSONArray())));
        assertNull(GroupLimit.parse(null));
        JSONObject noReason = json();
        noReason.remove("reason");
        assertNull(GroupLimit.parse(noReason).reason);
    }

    @Test
    public void envelopeKeepsValidSectionAndCountsInvalid() throws Exception {
        PolicyEnvelope ok = envelope(new JSONObject().put("group_limit", json()));
        assertFalse(ok.groupLimitInvalid);
        assertNotNull(GroupLimit.parse(new JSONObject(ok.groupLimitJson)));
        PolicyEnvelope bad = envelope(new JSONObject().put("group_limit", json().put("minutes", 0)));
        assertNull(bad.groupLimitJson);
        assertTrue(bad.groupLimitInvalid);
        PolicyEnvelope none = envelope(new JSONObject());
        assertNull(none.groupLimitJson);
        assertFalse(none.groupLimitInvalid);
    }

    @Test
    public void membershipPrecedence() throws Exception {
        GroupLimit g = GroupLimit.parse(json()
                .put("packages", new JSONArray().put("org.example.chat").put("org.example.chess").put("com.duolingo")
                        .put("com.android.vending").put("com.android.dialer").put("org.example.launcher")));
        MeasureEngine engine = new MeasureEngine("org.ry007.agent");
        Set<String> system = new HashSet<>(Arrays.asList("org.example.launcher"));
        assertTrue(g.isMember("org.example.chat", null, engine::isProtected, system));
        assertTrue(g.isMember("org.example.newgame", "game", engine::isProtected, system));
        assertTrue(g.isMember("org.example.player", "video", engine::isProtected, system));
        assertFalse(g.isMember("org.example.other", null, engine::isProtected, system));
        assertFalse(g.isMember("org.example.chess", "game", engine::isProtected, system));   // exclude сильнее
        for (String never : new String[]{"com.duolingo", "com.android.vending", "com.android.dialer", "org.example.launcher",
                "org.ry007.agent", "org.ry007.vpn"}) {
            assertFalse(never, g.isMember(never, "game", engine::isProtected, system));
        }
    }

    @Test
    public void dayStateKeepsMaxAndResetsOnNewKey() {
        Map<String, String> m = new LinkedHashMap<>();
        KeyValueStore s = new KeyValueStore() {
            public String get(String k) { return m.get(k); }
            public void put(String k, String v) { m.put(k, v); }
            public void remove(String k) { m.remove(k); }
        };
        GroupDayState d = GroupDayState.forDay(s, "a", "2026-12-26");
        assertEquals(100, d.recordUsed(100));
        assertEquals(100, d.recordUsed(40));
        d.countRedirect();
        d.markWarned();
        assertEquals(1, GroupDayState.forDay(s, "a", "2026-12-26").redirects());
        assertTrue(GroupDayState.forDay(s, "a", "2026-12-26").warned());
        GroupDayState next = GroupDayState.forDay(s, "a", "2026-12-27");
        assertEquals(0, next.usedSeconds());
        assertEquals(0, next.redirects());
        assertFalse(next.warned());
    }

    @Test
    public void events() throws Exception {
        Map<String, Long> apps = new LinkedHashMap<>();
        for (int i = 1; i <= 12; i++) apps.put("org.example.a" + i, (long) i * 10);
        JSONObject p = SignalEvents.groupLimitProgress(t("2026-12-26T10:00:00Z"), "m1", "2026-12-26", 1800, 780, 2, apps);
        assertEquals("group_limit_progress", p.getString("type"));
        assertEquals("ok", p.getString("access"));
        assertEquals(780, p.getInt("used_s"));
        assertEquals(10, p.getJSONArray("apps").length());
        assertEquals("org.example.a12", p.getJSONArray("apps").getJSONObject(0).getString("untrusted_package"));
        JSONObject u = SignalEvents.groupLimitProgress(1000, "m1", "2026-12-26", 1800, -1, 0, null);
        assertTrue(u.has("used_s") && u.isNull("used_s"));
        assertEquals("no_usage_access", u.getString("access"));
        JSONObject r = SignalEvents.groupLimitRedirect(1000, "m1", "2026-12-26", 1801, "org.example.chat", "opened");
        assertEquals("group_limit_redirect", r.getString("type"));
        assertEquals("opened", r.getString("outcome"));
        assertEquals("org.example.chat", r.getString("untrusted_package"));
    }
}
