package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class ActivityMeterTest {
    static final String PKG = "org.example.lang";
    static final long T0 = 1_800_000_000_000L / 60_000L * 60_000L;   // начало минуты

    @Test
    public void minuteCountsOnlyWithSignOfActivity() {
        ActivityMeter m = new ActivityMeter();
        m.setForeground(PKG, T0);
        m.onInteraction(PKG, T0 + 10_000);                // минута 0: действие
        m.onScreen(PKG, T0 + 70_000, ActivityMeter.Screen.CHANGED);     // минута 1: экран живой
        m.onScreen(PKG, T0 + 130_000, ActivityMeter.Screen.UNCHANGED);  // минута 2: ничего
        m.accrue(T0 + 60_000);
        m.accrue(T0 + 120_000);
        ActivityMeter.Totals t = m.totals(PKG, T0 + 180_000);
        assertEquals(180, t.openS);
        assertEquals(120, t.countedS);
        assertEquals(60, t.idleS);
        assertEquals(ActivityMeter.Mode.CHECKED, m.mode());
    }

    @Test
    public void touchOnlyWhenScreenshotsUnavailable() {
        ActivityMeter m = new ActivityMeter();
        m.setForeground(PKG, T0);
        m.onScreen(PKG, T0 + 5_000, ActivityMeter.Screen.UNAVAILABLE);
        m.onInteraction(PKG, T0 + 6_000);
        assertEquals(ActivityMeter.Mode.TOUCH_ONLY, m.mode());
        assertTrue(m.screenshotsUnavailable());
        assertEquals(60, m.totals(PKG, T0 + 60_000).countedS);
    }

    @Test
    public void accessibilityOffCountsForegroundTimeAndIsUnknown() {
        ActivityMeter m = new ActivityMeter();
        m.setAccessibility(false);
        m.setForeground(PKG, T0);
        ActivityMeter.Totals t = m.totals(PKG, T0 + 120_000);
        assertEquals(120, t.countedS);
        assertEquals(0, t.idleS);
        assertEquals(ActivityMeter.Mode.UNKNOWN, m.mode());
    }

    @Test
    public void foregroundSwitchStopsAccrual() {
        ActivityMeter m = new ActivityMeter();
        m.setForeground(PKG, T0);
        m.onInteraction(PKG, T0 + 1000);
        m.setForeground("", T0 + 30_000);
        assertEquals(30, m.totals(PKG, T0 + 600_000).openS);
        m.setForeground("org.example.other", T0 + 600_000);
        assertEquals(0, m.totals("org.example.other", T0 + 600_000).openS);
    }

    @Test
    public void staleOpenIntervalIsCapped() {
        ActivityMeter m = new ActivityMeter();
        m.setForeground(PKG, T0);
        m.onInteraction(PKG, T0);
        assertEquals(150, m.totals(PKG, T0 + 3_600_000).openS);   // хвост после потерянного «ушёл» не засчитывается
    }

    @Test
    public void idleStreakWarning() {
        ActivityMeter m = new ActivityMeter();
        m.setForeground(PKG, T0);
        for (int i = 0; i < 6; i++) {
            m.onScreen(PKG, T0 + i * 60_000L + 1000, ActivityMeter.Screen.UNCHANGED);
            m.accrue(T0 + (i + 1) * 60_000L);
        }
        assertTrue(m.idleWarning(PKG, T0 + 6 * 60_000L + 30_000));
        m.onInteraction(PKG, T0 + 6 * 60_000L + 31_000);
        assertFalse(m.idleWarning(PKG, T0 + 6 * 60_000L + 32_000));
    }

    @Test
    public void persistRoundTrip() {
        ActivityMeter m = new ActivityMeter();
        m.setForeground(PKG, T0);
        m.onInteraction(PKG, T0 + 1000);
        m.onScreen(PKG, T0 + 2000, ActivityMeter.Screen.CHANGED);
        String json = m.toJson(T0 + 60_000);
        ActivityMeter r = ActivityMeter.fromJson(json);
        assertEquals(60, r.totals(PKG, T0 + 60_000).countedS);
        assertEquals(ActivityMeter.Mode.CHECKED, r.mode());
        assertEquals(0, ActivityMeter.fromJson("{broken").totals(PKG, T0).openS);
        assertEquals(0, ActivityMeter.fromJson(null).totals(PKG, T0).openS);
    }

    private static byte[] frame(int v) {
        byte[] b = new byte[FrameDiff.SIZE];
        Arrays.fill(b, (byte) v);
        return b;
    }

    @Test
    public void frameDiff() {
        assertEquals(ActivityMeter.Screen.UNCHANGED, FrameDiff.compare(frame(100), frame(102)));
        assertEquals(ActivityMeter.Screen.CHANGED, FrameDiff.compare(frame(100), frame(140)));
        assertEquals(ActivityMeter.Screen.UNAVAILABLE, FrameDiff.compare(frame(100), frame(0)));   // чёрный снимок: окно защищено
        assertEquals(ActivityMeter.Screen.UNAVAILABLE, FrameDiff.compare(null, frame(100)));
        assertEquals(ActivityMeter.Screen.UNAVAILABLE, FrameDiff.compare(frame(100), new byte[10]));
        assertEquals(-1.0, FrameDiff.meanAbsDiff(frame(1), new byte[3]), 0);
        byte[] a = frame(0), b = frame(0);
        for (int i = 0; i < 512; i++) b[i] = (byte) 200;   // байты выше 127: без знаковых ошибок
        assertEquals(100.0, FrameDiff.meanAbsDiff(a, b), 1e-9);
    }

    @Test
    public void progressAndCompletion() throws Exception {
        DayGoal g = DayGoal.parse(DayGoalTest.goalJson());
        ActivityMeter m = new ActivityMeter();
        m.setAccessibility(false);   // всё время считается
        m.setForeground("org.example.lang", T0);
        long end = T0 + 30 * 60_000L;
        List<GoalProgress.Item> items = GoalProgress.items(g, m, end - 1);
        assertEquals(1, items.size());
        assertEquals("i1", items.get(0).id);
        assertFalse(GoalProgress.complete(g, m, end));   // ручной пункт не отмечен родителем
        DayGoal withDone = DayGoal.parse(DayGoalTest.goalJson());
        JSONObject o = DayGoalTest.goalJson();
        o.getJSONArray("items").getJSONObject(1).put("done", true);
        DayGoal parentDone = DayGoal.parse(o);
        // 30 минут по 150-секундному потолку не набрать одним отрезком: закрываем отрезки тиками раз в минуту
        ActivityMeter m2 = new ActivityMeter();
        m2.setAccessibility(false);
        m2.setForeground("org.example.lang", T0);
        for (int i = 1; i <= 30; i++) m2.accrue(T0 + i * 60_000L);
        assertTrue(GoalProgress.complete(parentDone, m2, end));
        assertFalse(GoalProgress.complete(withDone, m2, end));
    }
}
