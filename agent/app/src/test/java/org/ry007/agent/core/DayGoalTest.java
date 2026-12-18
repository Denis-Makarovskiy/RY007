package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;

/** ADR-019: раздел device.day_goal и прогрессия числа частей. Данные выдуманные. */
public class DayGoalTest {
    static JSONObject goalJson() throws Exception {
        return new JSONObject()
                .put("id", "11111111-1111-1111-1111-111111111111").put("rev", "abcdef0123456789").put("day", "2026-12-18")
                .put("day_start", "2026-12-17T23:00:00Z").put("day_end", "2026-12-18T23:00:00Z")
                .put("title", "Английский").put("grace_minutes", 5)
                .put("items", new JSONArray()
                        .put(new JSONObject().put("id", "i1").put("kind", "app_minutes").put("title", "Урок").put("package", "org.example.lang").put("minutes", 30))
                        .put(new JSONObject().put("id", "i2").put("kind", "manual").put("title", "Уроки").put("done", false)))
                .put("allowed", new JSONArray().put("org.example.maps"))
                .put("puzzle", new JSONObject().put("progression", "arithmetic").put("start", 4).put("step", 2).put("ratio", 1.5).put("max", 64))
                .put("server_done", false);
    }

    static byte[] envelope(JSONObject device) throws Exception {
        return new JSONObject().put("device_id", "d1").put("version", "v1").put("server_time", "2026-12-18T10:00:00Z")
                .put("show_reasons", true).put("measures", new JSONArray()).put("device", device).toString().getBytes(StandardCharsets.UTF_8);
    }

    @Test
    public void parsesValidGoal() throws Exception {
        DayGoal g = DayGoal.parse(goalJson());
        assertNotNull(g);
        assertEquals("Английский", g.title);
        assertEquals(2, g.items.size());
        assertTrue(g.items.get(0).isApp());
        assertEquals(30, g.items.get(0).minutes);
        assertFalse(g.items.get(1).isApp());
        assertTrue(g.allowed.contains("org.example.maps"));
        assertEquals(5, g.graceMinutes);
        assertEquals(1, g.goalPackages().size());
        assertTrue(g.activeAt(Iso.parseMs("2026-12-18T10:00:00Z")));
        assertFalse(g.activeAt(Iso.parseMs("2026-12-18T23:00:00Z")));   // конец суток не входит
        assertFalse(g.activeAt(0));
    }

    @Test
    public void invalidSectionIsAbsentButCounted() throws Exception {
        JSONObject bad = goalJson();
        bad.getJSONArray("items").getJSONObject(0).put("package", "not a package!");
        PolicyEnvelope e = PolicyEnvelope.parse(envelope(new JSONObject().put("day_goal", bad)));
        assertNull(e.dayGoal);
        assertTrue(e.dayGoalInvalid);
        PolicyEnvelope none = PolicyEnvelope.parse(envelope(new JSONObject()));
        assertNull(none.dayGoal);
        assertFalse(none.dayGoalInvalid);
        PolicyEnvelope ok = PolicyEnvelope.parse(envelope(new JSONObject().put("day_goal", goalJson())));
        assertNotNull(ok.dayGoal);
        assertFalse(ok.dayGoalInvalid);
    }

    @Test
    public void rejectsBrokenShapes() throws Exception {
        JSONObject a = goalJson();
        a.put("items", new JSONArray());
        assertNull(DayGoal.parse(a));
        JSONObject b = goalJson();
        b.put("day_end", "2026-12-17T00:00:00Z");
        assertNull(DayGoal.parse(b));
        JSONObject c = goalJson();
        c.getJSONArray("items").getJSONObject(1).put("kind", "other");
        assertNull(DayGoal.parse(c));
        JSONObject d = goalJson();
        d.getJSONObject("puzzle").put("progression", "quadratic");
        assertNull(DayGoal.parse(d));
        assertNull(DayGoal.parse(null));
    }

    @Test
    public void clampsLimits() throws Exception {
        JSONObject o = goalJson();
        o.put("grace_minutes", 500);
        o.getJSONArray("items").getJSONObject(0).put("minutes", 99999);
        o.put("puzzle", new JSONObject().put("progression", "geometric").put("start", 1).put("step", 99).put("ratio", 9.0).put("max", 5000));
        DayGoal g = DayGoal.parse(o);
        assertEquals(30, g.graceMinutes);
        assertEquals(600, g.items.get(0).minutes);
        assertEquals(4, g.puzzle.start);
        assertEquals(20, g.puzzle.step);
        assertEquals(3.0, g.puzzle.ratio, 1e-9);
        assertEquals(100, g.puzzle.max);
        o.put("grace_minutes", 0);
        assertEquals(1, DayGoal.parse(o).graceMinutes);
    }

    @Test
    public void badAllowedPackagesAreSkippedAndPuzzleDefaults() throws Exception {
        JSONObject o = goalJson();
        o.put("allowed", new JSONArray().put("org.example.ok").put("???").put(5));
        o.remove("puzzle");
        DayGoal g = DayGoal.parse(o);
        assertEquals(1, g.allowed.size());
        assertEquals("arithmetic", g.puzzle.progression);
    }

    @Test
    public void tooManyItemsIsInvalid() throws Exception {
        JSONObject o = goalJson();
        JSONArray many = new JSONArray();
        for (int i = 0; i < 11; i++) many.put(new JSONObject().put("id", "m" + i).put("kind", "manual").put("title", "x"));
        o.put("items", many);
        assertNull(DayGoal.parse(o));
    }

    @Test
    public void arithmeticProgression() throws Exception {
        DayGoal.Puzzle p = new DayGoal.Puzzle("arithmetic", 4, 2, 1.5, 10);
        assertEquals(0, PuzzleProgression.pieces(p, 1));
        assertEquals(4, PuzzleProgression.pieces(p, 2));
        assertEquals(6, PuzzleProgression.pieces(p, 3));
        assertEquals(8, PuzzleProgression.pieces(p, 4));
        assertEquals(10, PuzzleProgression.pieces(p, 5));
        assertEquals(10, PuzzleProgression.pieces(p, 50));   // потолок max
    }

    @Test
    public void geometricProgression() throws Exception {
        DayGoal.Puzzle p = new DayGoal.Puzzle("geometric", 4, 2, 1.5, 64);
        assertEquals(4, PuzzleProgression.pieces(p, 2));
        assertEquals(6, PuzzleProgression.pieces(p, 3));    // 6.0
        assertEquals(9, PuzzleProgression.pieces(p, 4));    // 9.0
        assertEquals(14, PuzzleProgression.pieces(p, 5));   // 13.5 -> 14
        assertEquals(64, PuzzleProgression.pieces(p, 1000));
    }

    @Test
    public void gridCoversPieces() {
        assertEquals(2, PuzzleProgression.cols(4));
        assertEquals(2, PuzzleProgression.rows(4));
        assertEquals(3, PuzzleProgression.cols(6));
        assertEquals(2, PuzzleProgression.rows(6));
        assertEquals(9, PuzzleProgression.actual(7));    // cols 3, rows 3
        assertEquals(12, PuzzleProgression.actual(10));  // cols 4, rows 3
        for (int n = 4; n <= 100; n++) assertTrue(PuzzleProgression.actual(n) >= n);
        assertEquals(0, PuzzleProgression.actual(0));
    }
}
