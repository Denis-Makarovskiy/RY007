package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class RedirectFlowTest {
    private static final String M = "org.example.game", T = "com.duolingo";

    private static void is(RedirectFlow.Step s, RedirectFlow.Action a, String outcome) {
        assertEquals(a, s.action);
        assertEquals(outcome, s.outcome);
    }

    @Test
    public void confirmedThenEveryNewForegroundRedirectsAgain() {
        RedirectFlow f = new RedirectFlow();
        is(f.start(M, T, true, 1000), RedirectFlow.Action.LAUNCH, null);
        is(f.start(M, T, true, 1100), RedirectFlow.Action.NONE, null);   // пока идёт — ничего нового
        is(f.onForeground(M), RedirectFlow.Action.NONE, null);
        RedirectFlow.Step done = f.onForeground(T);
        is(done, RedirectFlow.Action.NONE, "opened");
        assertEquals(M, done.member);
        assertFalse(f.pending());
        is(f.start(M, T, true, 1500), RedirectFlow.Action.LAUNCH, null);
    }

    @Test
    public void retryThenStoreThenHome() {
        RedirectFlow f = new RedirectFlow();
        f.start(M, T, true, 0);
        is(f.onTimeout(4999), RedirectFlow.Action.NONE, null);
        is(f.onTimeout(5000), RedirectFlow.Action.LAUNCH, null);
        is(f.onTimeout(10_000), RedirectFlow.Action.OPEN_STORE, null);
        assertEquals(GroupLimit.PLAY_PACKAGE, f.expected());
        is(f.onTimeout(15_000), RedirectFlow.Action.GO_HOME, "home");
        assertFalse(f.pending());
        is(f.onTimeout(20_000), RedirectFlow.Action.NONE, null);
    }

    @Test
    public void notInstalledGoesToStore() {
        RedirectFlow f = new RedirectFlow();
        is(f.start(M, T, false, 0), RedirectFlow.Action.OPEN_STORE, null);
        is(f.onForeground(GroupLimit.PLAY_PACKAGE), RedirectFlow.Action.NONE, "store");
        is(f.start(M, T, false, 100), RedirectFlow.Action.OPEN_STORE, null);   // пока открыта страница, игры подменяются
    }

    @Test
    public void launchFailureSkipsWaiting() {
        RedirectFlow f = new RedirectFlow();
        f.start(M, T, true, 0);
        is(f.onLaunchFailed(1), RedirectFlow.Action.LAUNCH, null);
        is(f.onLaunchFailed(2), RedirectFlow.Action.OPEN_STORE, null);
        is(f.onLaunchFailed(3), RedirectFlow.Action.GO_HOME, "home");
    }

    @Test
    public void resetCancels() {
        RedirectFlow f = new RedirectFlow();
        f.start(M, T, true, 0);
        assertTrue(f.pending());
        f.reset();
        assertFalse(f.pending());
        assertEquals("", f.expected());
        assertNull(f.onTimeout(10_000).outcome);
    }
}
