package org.ry007.agent.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Выдача разрешения только когда нужна (чтобы не перепоказывать системное уведомление). */
public class GrantDecisionTest {
    @Test
    public void alreadyGrantedAndHeld_notNeeded() {
        assertFalse(GrantDecision.needed(GrantDecision.STATE_GRANTED, true));
    }

    @Test
    public void defaultState_needed() {
        assertTrue(GrantDecision.needed(0, true));
        assertTrue(GrantDecision.needed(0, false));
    }

    @Test
    public void deniedState_needed() {
        assertTrue(GrantDecision.needed(2, false));
    }

    @Test
    public void grantedByPolicyButRevokedSelf_needed() {
        assertTrue(GrantDecision.needed(GrantDecision.STATE_GRANTED, false));
    }
}
