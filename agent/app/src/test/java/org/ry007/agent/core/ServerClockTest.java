package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class ServerClockTest {
    // якорь: сервер 1_000_000, монотонные 5_000, стенные 9_000_000, загрузка "boot-1"
    private final ServerClock clock = new ServerClock(1_000_000, 5_000, 9_000_000, "boot-1");

    @Test
    public void sameBootUsesMonotonicClockAndIgnoresWallClock() {
        assertEquals(1_000_000 + 60_000, clock.now(65_000, 123, "boot-1"));              // стенные часы подделаны — не влияют
        assertEquals(ServerClock.Quality.PRECISE, clock.quality(65_000, "boot-1"));
    }

    @Test
    public void afterRebootEstimatesFromWallClockAndNeverGoesBack() {
        assertEquals(1_000_000 + 600_000, clock.now(1_000, 9_600_000, "boot-2"));
        assertEquals(1_000_000, clock.now(1_000, 1_000_000, "boot-2"));                   // стенные часы отмотали назад: не раньше якоря
        assertEquals(ServerClock.Quality.ESTIMATED, clock.quality(1_000, "boot-2"));
    }

    @Test
    public void noAnchorMeansUnknownAndZero() {
        assertEquals(0, ServerClock.NONE.now(1, 2, "x"));
        assertEquals(ServerClock.Quality.UNKNOWN, ServerClock.NONE.quality(1, "x"));
    }

    @Test
    public void monotonicGoingBackwardsIsTreatedAsReboot() {
        assertEquals(ServerClock.Quality.ESTIMATED, clock.quality(100, "boot-1"));
    }
}
