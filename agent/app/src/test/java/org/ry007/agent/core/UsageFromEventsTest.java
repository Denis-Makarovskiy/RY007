package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class UsageFromEventsTest {
    @Test
    public void countsForegroundSegmentsPerPackage() {
        UsageFromEvents u = new UsageFromEvents(null, 0);
        u.add(UsageFromEvents.RESUMED, "a", 1000);
        u.add(UsageFromEvents.PAUSED, "a", 61_000);
        u.add(UsageFromEvents.RESUMED, "b", 61_000);
        u.add(UsageFromEvents.RESUMED, "a", 100_000);   // «ушло» у b потерялось: b закрыт в 100 с
        u.add(UsageFromEvents.SCREEN_NON_INTERACTIVE, null, 130_000);
        UsageFromEvents.Result r = u.finish(200_000);
        assertEquals(90_000L, (long) r.foregroundMs.get("a"));   // 60 с + 30 с
        assertEquals(39_000L, (long) r.foregroundMs.get("b"));
        assertNull(r.openPkg);
    }

    @Test
    public void openSegmentIsCountedToWindowEndAndCarriedOver() {
        UsageFromEvents first = new UsageFromEvents(null, 0);
        first.add(UsageFromEvents.RESUMED, "a", 10_000);
        UsageFromEvents.Result r1 = first.finish(70_000);
        assertEquals(60_000L, (long) r1.foregroundMs.get("a"));
        assertEquals("a", r1.openPkg);
        UsageFromEvents second = new UsageFromEvents(r1.openPkg, r1.openSinceMs);
        second.add(UsageFromEvents.PAUSED, "a", 100_000);
        assertEquals(30_000L, (long) second.finish(200_000).foregroundMs.get("a"));   // без двойного счёта
    }

    @Test
    public void absurdlyLongSegmentIsCapped() {
        UsageFromEvents u = new UsageFromEvents(null, 0);
        u.add(UsageFromEvents.RESUMED, "a", 0);
        assertEquals(12L * 3600_000, (long) u.finish(100L * 3600_000).foregroundMs.get("a"));
    }
}
