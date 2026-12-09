package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SafeModeGuardTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private KeyValueStore kv() {
        return new FileKeyValueStore(new File(tmp.getRoot(), "state.json"));
    }

    @Test
    public void threeFailuresInARowEnterSafeModeAndBadVersionIsSkipped() {
        SafeModeGuard g = new SafeModeGuard(kv());
        for (int i = 0; i < 2; i++) {
            assertEquals(SafeModeGuard.Verdict.OK, g.beginApply("v2"));
            assertEquals(SafeModeGuard.Verdict.OK, g.applyFailed("v2", 1000));
        }
        assertFalse(g.isSafe());
        assertEquals(SafeModeGuard.Verdict.OK, g.beginApply("v2"));
        assertEquals(SafeModeGuard.Verdict.ENTER_SAFE, g.applyFailed("v2", 2000));
        assertTrue(g.isSafe());
        assertEquals("v2", g.badVersion());
        assertEquals(SafeModeGuard.Verdict.SKIP, g.beginApply("v2"));   // та же версия не применяется
    }

    @Test
    public void successResetsStreak() {
        SafeModeGuard g = new SafeModeGuard(kv());
        g.beginApply("v2");
        g.applyFailed("v2", 1);
        g.beginApply("v2");
        g.applyFailed("v2", 2);
        g.beginApply("v3");
        assertFalse(g.applySucceeded("v3"));
        assertEquals(0, g.streak());
        assertEquals("v3", g.lastGoodVersion());
        g.beginApply("v4");
        assertEquals(SafeModeGuard.Verdict.OK, g.applyFailed("v4", 3));   // счёт заново, до безопасного режима далеко
        assertFalse(g.isSafe());
    }

    @Test
    public void processDeathMidApplyCountsAsFailureAcrossRestart() {
        KeyValueStore store = kv();
        for (int i = 0; i < 3; i++) {   // три запуска подряд умирают посреди применения; каждый следующий узнаёт о смерти предыдущего
            SafeModeGuard g = new SafeModeGuard(store);
            g.recoverAfterCrash(1000);
            g.beginApply("v9");   // процесс умирает здесь: applySucceeded/applyFailed не вызваны
        }
        SafeModeGuard third = new SafeModeGuard(store);
        assertEquals(SafeModeGuard.Verdict.ENTER_SAFE, third.recoverAfterCrash(5000));
        assertTrue(third.isSafe());
        assertEquals(5000, third.safeSinceMs());
    }

    @Test
    public void stateSurvivesRestart() {
        KeyValueStore store = kv();
        SafeModeGuard g = new SafeModeGuard(store, 1);
        g.beginApply("bad");
        assertEquals(SafeModeGuard.Verdict.ENTER_SAFE, g.applyFailed("bad", 7));
        SafeModeGuard reopened = new SafeModeGuard(new FileKeyValueStore(new File(tmp.getRoot(), "state.json")), 1);
        assertTrue(reopened.isSafe());
        assertEquals(SafeModeGuard.Verdict.SKIP, reopened.beginApply("bad"));
    }

    @Test
    public void newVersionIsTriedInSafeModeAndSuccessLeavesIt() {
        SafeModeGuard g = new SafeModeGuard(kv(), 1);
        g.beginApply("bad");
        g.applyFailed("bad", 1);
        assertEquals(SafeModeGuard.Verdict.OK, g.beginApply("fixed"));
        assertTrue(g.applySucceeded("fixed"));
        assertFalse(g.isSafe());
        assertEquals(null, g.badVersion());
    }

    @Test
    public void failedTrialInSafeModeKeepsSafeMode() {
        SafeModeGuard g = new SafeModeGuard(kv(), 1);
        g.beginApply("bad");
        g.applyFailed("bad", 1);
        g.beginApply("also-bad");
        assertEquals(SafeModeGuard.Verdict.SKIP, g.applyFailed("also-bad", 2));
        assertTrue(g.isSafe());
        assertEquals("also-bad", g.badVersion());
    }
}
