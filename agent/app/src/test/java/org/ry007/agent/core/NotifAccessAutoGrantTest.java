package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** ADR-013 (17.12.2026): решение «пора ли авто-включать доступ к уведомлениям» и статус по исходу. */
public class NotifAccessAutoGrantTest {

    private static final long NOW = 1_000_000_000_000L;

    @Test
    public void attemptsWhenAllConditionsMetAndNeverTried() {
        assertTrue(NotifAccessAutoGrant.shouldAttempt(true, true, false, true, false, 0, NOW));
    }

    @Test
    public void doesNotAttemptWhenAccessAlreadyGranted() {
        assertFalse(NotifAccessAutoGrant.shouldAttempt(true, true, false, true, true, 0, NOW));
    }

    @Test
    public void doesNotAttemptWithoutAccessibilityService() {
        // служба спецвозможностей — единственный механизм обхода; без неё пытаться нечем
        assertFalse(NotifAccessAutoGrant.shouldAttempt(true, true, false, false, false, 0, NOW));
    }

    @Test
    public void doesNotAttemptWhenDisabledUnboundOrRevoked() {
        assertFalse(NotifAccessAutoGrant.shouldAttempt(false, true, false, true, false, 0, NOW));
        assertFalse(NotifAccessAutoGrant.shouldAttempt(true, false, false, true, false, 0, NOW));
        assertFalse(NotifAccessAutoGrant.shouldAttempt(true, true, true, true, false, 0, NOW));
    }

    @Test
    public void respectsDailyCooldown() {
        long lastTry = NOW - (NotifAccessAutoGrant.COOLDOWN_MS - 60_000L);   // пытались час назад (меньше суток)
        assertFalse(NotifAccessAutoGrant.shouldAttempt(true, true, false, true, false, lastTry, NOW));
        long old = NOW - (NotifAccessAutoGrant.COOLDOWN_MS + 60_000L);       // больше суток назad
        assertTrue(NotifAccessAutoGrant.shouldAttempt(true, true, false, true, false, old, NOW));
    }

    @Test
    public void clockMovedBackwardDoesNotBlockAttempt() {
        long futureLast = NOW + 5 * 3_600_000L;   // «прошлая попытка» в будущем: часы перевели назад
        assertTrue(NotifAccessAutoGrant.shouldAttempt(true, true, false, true, false, futureLast, NOW));
    }

    @Test
    public void outcomeOkWhenAccessGranted() {
        assertEquals(NotifAccessAutoGrant.OK, NotifAccessAutoGrant.outcome(true, true, true, true));
        // доступ выдан — остальные флаги не важны
        assertEquals(NotifAccessAutoGrant.OK, NotifAccessAutoGrant.outcome(false, false, false, true));
    }

    @Test
    public void outcomeNoToggleWhenToggleNotFound() {
        assertEquals(NotifAccessAutoGrant.NO_TOGGLE, NotifAccessAutoGrant.outcome(false, false, false, false));
    }

    @Test
    public void outcomeBlockedByCountdown() {
        assertEquals(NotifAccessAutoGrant.BLOCKED_COUNTDOWN, NotifAccessAutoGrant.outcome(true, true, false, false));
    }

    @Test
    public void outcomeNoAllowWhenDialogNeverAppeared() {
        assertEquals(NotifAccessAutoGrant.NO_ALLOW, NotifAccessAutoGrant.outcome(true, false, false, false));
    }
}
