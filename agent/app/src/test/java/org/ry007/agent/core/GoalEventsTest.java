package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;

public class GoalEventsTest {
    static final long AT = Iso.parseMs("2026-12-18T10:00:00Z");

    @Test
    public void progress() throws Exception {
        JSONObject o = SignalEvents.goalProgress(AT, "g1", "2026-12-18", Arrays.asList(new GoalProgress.Item("i1", 600, 900, 300)), "checked", 2, false);
        assertEquals("goal_progress", o.getString("type"));
        assertEquals("g1", o.getString("goal_id"));
        assertEquals("2026-12-18", o.getString("day"));
        JSONObject it = o.getJSONArray("items").getJSONObject(0);
        assertEquals("i1", it.getString("id"));
        assertEquals(600, it.getInt("counted_s"));
        assertEquals(900, it.getInt("open_s"));
        assertEquals(300, it.getInt("idle_s"));
        assertEquals("checked", o.getString("activity"));
        assertEquals(2, o.getInt("unlocks"));
        assertEquals(false, o.getBoolean("completed"));
        assertTrue(o.has("occurred_at"));
    }

    @Test
    public void unlockGateClaimCompleted() throws Exception {
        JSONObject u = SignalEvents.goalUnlock(AT, "g1", "2026-12-18", 3, "puzzle", 9, 42, "org.example.game");
        assertEquals("goal_unlock", u.getString("type"));
        assertEquals(3, u.getInt("n"));
        assertEquals("puzzle", u.getString("kind"));
        assertEquals(9, u.getInt("pieces"));
        assertEquals(42, u.getInt("solve_s"));
        assertEquals("org.example.game", u.getString("package"));
        JSONObject gt = SignalEvents.goalGate(AT, "g1", "2026-12-18", "left", "org.example.game");
        assertEquals("goal_gate", gt.getString("type"));
        assertEquals("left", gt.getString("outcome"));
        JSONObject c = SignalEvents.goalClaim(AT, "g1", "2026-12-18", "i2");
        assertEquals("goal_claim", c.getString("type"));
        assertEquals("i2", c.getString("item_id"));
        JSONObject d = SignalEvents.goalCompleted(AT, "g1", "2026-12-18");
        assertEquals("goal_completed", d.getString("type"));
        assertEquals("2026-12-18T10:00:00Z", d.getString("at_server").replaceAll("\\.000", ""));
    }
}
