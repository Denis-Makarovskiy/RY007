package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

public class GoalGateTest {
    static final String OWN = "org.ry007.agent";
    static final long NOW = Iso.parseMs("2026-12-18T10:00:00Z");

    static class Mem implements KeyValueStore {
        final Map<String, String> m = new HashMap<>();
        public String get(String k) { return m.get(k); }
        public void put(String k, String v) { m.put(k, v); }
        public void remove(String k) { m.remove(k); }
    }

    private DayGoal goal() throws Exception { return DayGoal.parse(DayGoalTest.goalJson()); }

    private GoalGate.Decision decide(GoalGate g, DayGoal goal, GoalDayState d, String pkg, long mono) {
        Set<String> launchers = Collections.singleton("org.example.home");
        return g.decide(NOW, goal, d, pkg, true, Collections.<String>emptySet(), launchers, mono);
    }

    @Test
    public void firstReminderThenPuzzles() throws Exception {
        DayGoal goal = goal();
        Mem kv = new Mem();
        GoalDayState d = GoalDayState.forGoal(kv, goal);
        GoalGate g = new GoalGate(OWN);
        GoalGate.Decision a = decide(g, goal, d, "org.example.game", 0);
        assertEquals(GoalGate.Kind.REMINDER, a.kind);
        assertEquals(1, a.unlockNumber);
        d.recordUnlock();
        GoalGate.Decision b = decide(g, goal, d, "org.example.game", 0);
        assertEquals(GoalGate.Kind.PUZZLE, b.kind);
        assertEquals(2, b.unlockNumber);
        assertEquals(4, b.pieces);
        d.recordUnlock();
        assertEquals(6, decide(g, goal, d, "org.example.game", 0).pieces);
    }

    @Test
    public void grantOpensAllCoveredAppsThenGatesAgain() throws Exception {
        DayGoal goal = goal();
        GoalDayState d = GoalDayState.forGoal(new Mem(), goal);
        GoalGate g = new GoalGate(OWN);
        g.grant(1_000, 5);
        assertEquals(GoalGate.Kind.NONE, decide(g, goal, d, "org.example.game", 1_000 + 299_999).kind);
        assertEquals(GoalGate.Kind.NONE, decide(g, goal, d, "org.example.video", 1_000 + 10).kind);   // другое прикрытое приложение тоже открыто
        assertTrue(g.grantRemainingMs(1_000 + 60_000) > 0);
        assertEquals(GoalGate.Kind.REMINDER, decide(g, goal, d, "org.example.game", 1_000 + 300_000).kind);
        assertEquals(0, g.grantRemainingMs(1_000 + 300_000));
    }

    @Test
    public void neverGatedApps() throws Exception {
        DayGoal goal = goal();
        GoalDayState d = GoalDayState.forGoal(new Mem(), goal);
        GoalGate g = new GoalGate(OWN);
        for (String p : new String[]{"org.example.lang", "org.example.maps", OWN, "com.android.dialer", "org.example.home", "com.android.settings"}) {
            assertEquals(p, GoalGate.Kind.NONE, decide(g, goal, d, p, 0).kind);
        }
        assertEquals(GoalGate.Kind.NONE, decide(g, goal, d, "", 0).kind);
        // нет значка запуска (служебное): не прикрывается
        assertEquals(GoalGate.Kind.NONE, g.decide(NOW, goal, d, "org.example.svc", false, Collections.<String>emptySet(), Collections.<String>emptySet(), 0).kind);
        // защищённый набор вызывающего
        assertEquals(GoalGate.Kind.NONE, g.decide(NOW, goal, d, "org.example.game", true, Collections.singleton("org.example.game"), Collections.<String>emptySet(), 0).kind);
    }

    @Test
    public void completionAndOutsideDayRemoveGate() throws Exception {
        DayGoal goal = goal();
        GoalDayState d = GoalDayState.forGoal(new Mem(), goal);
        GoalGate g = new GoalGate(OWN);
        d.markCompleted();
        assertEquals(GoalGate.Kind.NONE, decide(g, goal, d, "org.example.game", 0).kind);

        GoalDayState d2 = GoalDayState.forGoal(new Mem(), goal);
        assertEquals(GoalGate.Kind.NONE, g.decide(NOW + 20 * 3600_000L, goal, d2, "org.example.game", true, Collections.<String>emptySet(), Collections.<String>emptySet(), 0).kind);
        assertEquals(GoalGate.Kind.NONE, g.decide(0, goal, d2, "org.example.game", true, Collections.<String>emptySet(), Collections.<String>emptySet(), 0).kind);   // часов нет
        assertEquals(GoalGate.Kind.NONE, g.decide(NOW, null, d2, "org.example.game", true, Collections.<String>emptySet(), Collections.<String>emptySet(), 0).kind);

        JSONObject o = DayGoalTest.goalJson().put("server_done", true);
        DayGoal done = DayGoal.parse(o);
        assertEquals(GoalGate.Kind.NONE, decide(g, done, GoalDayState.forGoal(new Mem(), done), "org.example.game", 0).kind);
    }

    @Test
    public void dayStateSurvivesRestartAndResetsOnNewDay() throws Exception {
        DayGoal goal = goal();
        Mem kv = new Mem();
        GoalDayState d = GoalDayState.forGoal(kv, goal);
        d.recordUnlock();
        d.recordUnlock();
        d.claim("i2");
        // «перезагрузка»: новый объект над тем же хранилищем
        GoalDayState again = GoalDayState.forGoal(kv, goal);
        assertEquals(2, again.unlocks());
        assertEquals(3, again.nextUnlockNumber());
        assertTrue(again.claimed("i2"));
        assertFalse(again.claimed("i1"));
        // новый день: счётчик с нуля
        DayGoal next = DayGoal.parse(DayGoalTest.goalJson().put("day", "2026-12-19").put("day_start", "2026-12-18T23:00:00Z").put("day_end", "2026-12-19T23:00:00Z"));
        GoalDayState fresh = GoalDayState.forGoal(kv, next);
        assertEquals(0, fresh.unlocks());
        assertFalse(fresh.completed());
        assertFalse(fresh.claimed("i2"));
    }

    @Test
    public void completedSentOncePerDay() throws Exception {
        DayGoal goal = goal();
        Mem kv = new Mem();
        GoalDayState d = GoalDayState.forGoal(kv, goal);
        assertFalse(d.completedSent());
        d.markCompletedSent();
        assertTrue(GoalDayState.forGoal(kv, goal).completedSent());
    }
}
