package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class GroupUsageTest {
    private static final long DAY = 1_000_000_000L;
    private static final String A = "org.example.a", B = "org.example.b";
    private static final int R = SessionsFromEvents.RESUMED, P = SessionsFromEvents.PAUSED,
            OFF = SessionsFromEvents.SCREEN_NON_INTERACTIVE;

    private static long sec(long s) { return DAY + s * 1000; }

    private static long of(GroupUsage u, String pkg) {
        Long v = u.millis().get(pkg);
        return v == null ? 0 : v / 1000;
    }

    @Test
    public void closedAndOpenSessions() {
        GroupUsage u = new GroupUsage(DAY);
        u.add(R, A, sec(10));
        u.add(P, A, sec(70));
        u.add(R, B, sec(70));
        u.add(P, B, sec(100));
        u.add(R, A, sec(200));
        u.finish(sec(260));
        assertEquals(120, of(u, A));
        assertEquals(30, of(u, B));
        assertEquals(A, u.foreground());
    }

    @Test
    public void sessionAcrossMidnightIsClipped() {
        GroupUsage u = new GroupUsage(DAY);
        u.add(R, A, sec(-600));
        u.add(P, A, sec(120));
        u.add(R, B, sec(-300));
        u.add(P, B, sec(-100));
        u.finish(sec(500));
        assertEquals(120, of(u, A));
        assertEquals(0, of(u, B));
    }

    @Test
    public void openAcrossMidnight() {
        GroupUsage u = new GroupUsage(DAY);
        u.add(R, A, sec(-600));
        u.finish(sec(90));
        assertEquals(90, of(u, A));
    }

    @Test
    public void screenOffClosesAndJustPausedIsNotForeground() {
        GroupUsage u = new GroupUsage(DAY);
        u.add(R, A, sec(0));
        u.add(OFF, null, sec(50));
        u.finish(sec(5000));
        assertEquals(50, of(u, A));
        assertEquals("", u.foreground());
        GroupUsage v = new GroupUsage(DAY);
        v.add(R, A, sec(0));
        v.add(P, A, sec(40));
        v.finish(sec(41));   // сеанс ещё держится, но приложения на экране уже нет
        assertEquals(40, of(v, A));
        assertEquals("", v.foreground());
    }
}
