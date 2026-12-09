package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class KeyPinTest {
    private static final String A = "ab".repeat(32);
    private static final String B = "cd".repeat(32);

    @Test
    public void releaseBuildRequiresPin() {
        assertEquals(KeyPin.Verdict.PIN_REQUIRED, KeyPin.check(false, null, A));
        assertEquals(KeyPin.Verdict.PIN_REQUIRED, KeyPin.check(false, "", A));
    }

    @Test
    public void debugBuildMayOmitPin() {
        assertEquals(KeyPin.Verdict.OK, KeyPin.check(true, null, A));
    }

    @Test
    public void pinMustMatchInBothBuilds() {
        assertEquals(KeyPin.Verdict.OK, KeyPin.check(false, A, A));
        assertEquals(KeyPin.Verdict.OK, KeyPin.check(false, A.toUpperCase(), A));
        assertEquals(KeyPin.Verdict.PIN_MISMATCH, KeyPin.check(false, B, A));
        assertEquals(KeyPin.Verdict.PIN_MISMATCH, KeyPin.check(true, B, A));   // отладочной сборке отпечаток можно не давать, но неверный — отказ
    }
}
