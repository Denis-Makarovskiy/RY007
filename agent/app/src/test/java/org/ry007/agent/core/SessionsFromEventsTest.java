package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

/** ADR-017 п. 1: сеансы и экран из потока UsageEvents. */
public class SessionsFromEventsTest {
    private static final int R = SessionsFromEvents.RESUMED, P = SessionsFromEvents.PAUSED;
    private static final int ON = SessionsFromEvents.SCREEN_INTERACTIVE, OFF = SessionsFromEvents.SCREEN_NON_INTERACTIVE;
    private static final int UNLOCK = SessionsFromEvents.KEYGUARD_HIDDEN, LOCK = SessionsFromEvents.KEYGUARD_SHOWN;
    private static final long T0 = 1_700_000_000_000L;

    private static long t(int sec) { return T0 + sec * 1000L; }

    @Test
    public void switchBetweenAppsMakesTwoSessions() {
        SessionsFromEvents s = new SessionsFromEvents();
        s.add(R, "a.one", t(0));
        s.add(P, "a.one", t(100));
        s.add(R, "b.two", t(101));
        s.add(P, "b.two", t(200));
        s.finish(t(300));
        List<SessionsFromEvents.Session> r = s.takeSessions();
        assertEquals(2, r.size());
        assertEquals("a.one", r.get(0).pkg);
        assertEquals(100, r.get(0).seconds());
        assertEquals(t(101), r.get(1).startMs);
        assertEquals(99, r.get(1).seconds());
        assertNull(s.openPackage());
    }

    @Test
    public void windowSwitchInsideSameAppDoesNotSplit() {
        SessionsFromEvents s = new SessionsFromEvents();
        s.add(R, "a.one", t(0));
        s.add(P, "a.one", t(50));
        s.add(R, "a.one", t(51));    // другое окно того же приложения: пауза 1 с
        s.add(R, "a.one", t(51));    // повтор
        s.add(P, "a.one", t(120));
        s.add(R, "b.two", t(121));
        List<SessionsFromEvents.Session> r = s.takeSessions();
        assertEquals(1, r.size());
        assertEquals(120, r.get(0).seconds());
    }

    @Test
    public void longPauseThenReturnIsNewSession() {
        SessionsFromEvents s = new SessionsFromEvents();
        s.add(R, "a.one", t(0));
        s.add(P, "a.one", t(30));
        s.add(R, "a.one", t(90));
        s.add(P, "a.one", t(150));
        s.finish(t(400));
        List<SessionsFromEvents.Session> r = s.takeSessions();
        assertEquals(2, r.size());
        assertEquals(30, r.get(0).seconds());
        assertEquals(60, r.get(1).seconds());
    }

    @Test
    public void screenOffInTheMiddleClosesSessionAtScreenOff() {
        SessionsFromEvents s = new SessionsFromEvents();
        s.add(ON, null, t(0));
        s.add(UNLOCK, null, t(1));
        s.add(R, "a.one", t(2));
        s.add(OFF, null, t(62));      // PAUSED потерялся
        s.add(ON, null, t(100));
        List<SessionsFromEvents.Session> r = s.takeSessions();
        assertEquals(1, r.size());
        assertEquals(60, r.get(0).seconds());
        assertNull(s.openPackage());
        List<SessionsFromEvents.Screen> sc = s.takeScreens();
        assertEquals(4, sc.size());
        assertEquals("on", sc.get(0).kind);
        assertEquals("unlock", sc.get(1).kind);
        assertEquals("off", sc.get(2).kind);
        assertEquals("on", sc.get(3).kind);
    }

    @Test
    public void pauseBeforeScreenOffEndsAtPause() {
        SessionsFromEvents s = new SessionsFromEvents();
        s.add(R, "a.one", t(0));
        s.add(P, "a.one", t(40));
        s.add(OFF, null, t(45));
        List<SessionsFromEvents.Session> r = s.takeSessions();
        assertEquals(1, r.size());
        assertEquals(40, r.get(0).seconds());
    }

    @Test
    public void shortSessionsAreDropped() {
        SessionsFromEvents s = new SessionsFromEvents();
        s.add(R, "a.one", t(0));
        s.add(P, "a.one", t(2));       // 2 с < 3 с
        s.add(R, "b.two", t(10));
        s.add(P, "b.two", t(13));      // ровно 3 с: идёт
        s.finish(t(100));
        List<SessionsFromEvents.Session> r = s.takeSessions();
        assertEquals(1, r.size());
        assertEquals("b.two", r.get(0).pkg);
    }

    @Test
    public void repeatedScreenKindsCollapseAndRelockReArmsUnlock() {
        SessionsFromEvents s = new SessionsFromEvents();
        s.add(ON, null, t(0));
        s.add(ON, null, t(1));
        s.add(UNLOCK, null, t(2));
        s.add(UNLOCK, null, t(3));
        s.add(LOCK, null, t(100));
        s.add(UNLOCK, null, t(110));
        s.add(OFF, null, t(120));
        s.add(OFF, null, t(121));
        List<SessionsFromEvents.Screen> sc = s.takeScreens();
        StringBuilder kinds = new StringBuilder();
        for (SessionsFromEvents.Screen e : sc) kinds.append(e.kind).append(' ');
        assertEquals("on unlock unlock off ", kinds.toString());
    }

    @Test
    public void openSessionSurvivesPassBoundaryAndIsSentWhenItEnds() {
        SessionsFromEvents s1 = new SessionsFromEvents();
        s1.add(R, "a.one", t(0));
        s1.finish(t(900));            // проход закончился, приложение ещё открыто
        assertTrue(s1.takeSessions().isEmpty());
        assertEquals("a.one", s1.openPackage());
        String saved = s1.save();

        SessionsFromEvents s2 = SessionsFromEvents.restore(saved);
        assertEquals("a.one", s2.openPackage());
        s2.add(P, "a.one", t(1200));
        s2.finish(t(1800));
        List<SessionsFromEvents.Session> r = s2.takeSessions();
        assertEquals(1, r.size());
        assertEquals(t(0), r.get(0).startMs);
        assertEquals(1200, r.get(0).seconds());
    }

    @Test
    public void pauseAtPassBoundaryStaysOpenUntilGapExpires() {
        SessionsFromEvents s1 = new SessionsFromEvents();
        s1.add(R, "a.one", t(0));
        s1.add(P, "a.one", t(60));
        s1.finish(t(61));             // пауза 1 с: вдруг вернётся
        assertTrue(s1.takeSessions().isEmpty());
        SessionsFromEvents s2 = SessionsFromEvents.restore(s1.save());
        s2.add(R, "a.one", t(62));    // вернулся: сеанс продолжается
        s2.add(P, "a.one", t(100));
        s2.finish(t(1000));
        List<SessionsFromEvents.Session> r = s2.takeSessions();
        assertEquals(1, r.size());
        assertEquals(100, r.get(0).seconds());
    }

    @Test
    public void rereadingTheSameWindowDoesNotDuplicate() {
        SessionsFromEvents s = new SessionsFromEvents();
        s.add(R, "a.one", t(0));
        s.add(P, "a.one", t(60));
        s.add(R, "b.two", t(70));
        s.add(P, "b.two", t(130));
        s.finish(t(500));
        assertEquals(2, s.takeSessions().size());
        // тот же интервал прочитан второй раз (вторая стенка гонки): события старше уже разобранных пропускаются
        s.add(R, "a.one", t(0));
        s.add(P, "a.one", t(60));
        s.add(R, "b.two", t(70));
        s.finish(t(600));
        assertTrue(s.takeSessions().isEmpty());
    }

    @Test
    public void shutdownClosesAndStartupClosesAtLastKnown() {
        SessionsFromEvents s = new SessionsFromEvents();
        s.add(R, "a.one", t(0));
        s.add(SessionsFromEvents.SHUTDOWN, null, t(50));
        assertEquals(50, s.takeSessions().get(0).seconds());
        s.add(R, "b.two", t(100));
        s.add(SessionsFromEvents.STARTUP, null, t(10_000));   // выключения не видели: закрываем по последнему событию, не по загрузке
        List<SessionsFromEvents.Session> r = s.takeSessions();
        assertTrue(r.isEmpty());   // последнее событие совпало с началом: 0 с
    }

    @Test
    public void lostPauseDoesNotGiveEndlessSession() {
        SessionsFromEvents s = new SessionsFromEvents();
        s.add(R, "a.one", t(0));
        s.add(R, "b.two", t(20 * 3600));      // «ушло» потерялось на 20 часов
        List<SessionsFromEvents.Session> r = s.takeSessions();
        assertEquals(1, r.size());
        assertEquals(12 * 3600, r.get(0).seconds());
    }

    @Test
    public void badSavedStateMeansClean() {
        assertNull(SessionsFromEvents.restore("{oops").openPackage());
        assertNull(SessionsFromEvents.restore(null).openPackage());
        assertNull(SessionsFromEvents.restore("{\"pkg\":\"x.y\",\"since\":0}").openPackage());
    }
}
