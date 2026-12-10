package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public class LocationFallbackTest {
    private static final long MIN_NS = 60_000L * 1_000_000L;

    @Test
    public void planOrderAndTimeouts() {
        List<LocationFallback.Attempt> p = LocationFallback.plan(true, true, true);
        assertEquals(3, p.size());
        assertEquals("fused", p.get(0).provider);
        assertEquals(20, p.get(0).timeoutSeconds);
        assertEquals("network", p.get(1).provider);
        assertEquals(15, p.get(1).timeoutSeconds);
        assertEquals("gps", p.get(2).provider);
        assertEquals(20, p.get(2).timeoutSeconds);
    }

    @Test
    public void planSkipsDisabled() {
        List<LocationFallback.Attempt> p = LocationFallback.plan(false, true, false);
        assertEquals(1, p.size());
        assertEquals("network", p.get(0).provider);
        assertTrue(LocationFallback.plan(false, false, false).isEmpty());
    }

    @Test
    public void lastKnownAgeLimitIsAtLeastFifteenMinutes() {
        assertEquals(15 * 60_000L, LocationFallback.maxLastAgeMs(5));
        assertEquals(60 * 60_000L, LocationFallback.maxLastAgeMs(60));
        long now = 10_000 * MIN_NS;
        assertTrue(LocationFallback.acceptLast(now, now - 15 * MIN_NS, 5));
        assertFalse(LocationFallback.acceptLast(now, now - 16 * MIN_NS, 5));
        assertTrue(LocationFallback.acceptLast(now, now - 59 * MIN_NS, 60));
    }

    @Test
    public void lastKnownRejectsMissingOrFutureTime() {
        long now = 10_000 * MIN_NS;
        assertFalse(LocationFallback.acceptLast(now, 0, 60));
        assertFalse(LocationFallback.acceptLast(now, now + MIN_NS, 60));
    }

    @Test
    public void newestIndex() {
        assertEquals(-1, LocationFallback.newestIndex(new long[0]));
        assertEquals(1, LocationFallback.newestIndex(new long[]{5, 9, 7}));
    }
}
