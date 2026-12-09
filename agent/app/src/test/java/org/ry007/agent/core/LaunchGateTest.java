package org.ry007.agent.core;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.util.Collections;
import java.util.Map;

import org.junit.Test;

public class LaunchGateTest {
    private static final String OWN = "org.ry007.agent";
    private final Map<String, EnforcementPlan.Gate> gates = new MeasureEngine(OWN).plan(
            Collections.singletonList(new Measure("m", Measure.PAUSE, "app", "com.example.social", 5, "r", "parent", 10_000_000)), 1000).gates;

    @Test
    public void gateShownOnLaunchThenSkippedAfterPass() {
        LaunchGate g = new LaunchGate(OWN);
        assertNotNull(g.onForeground("com.example.social", 1000, gates));
        g.markPassed("com.example.social", 7000);
        assertNull(g.onForeground("com.example.social", 7100, gates));   // то же приложение, пока открыто
    }

    @Test
    public void returningAfterGraceShowsGateAgainButQuickSwitchDoesNot() {
        LaunchGate g = new LaunchGate(OWN);
        g.markPassed("com.example.social", 0);
        g.onBackground("com.example.social", 10_000);
        assertNull(g.onForeground("com.example.maps", 11_000, gates));
        assertNull(g.onForeground("com.example.social", 20_000, gates));   // 10 с после ухода: быстрый возврат
        g.onBackground("com.example.social", 25_000);
        assertNull(g.onForeground("com.example.maps", 26_000, gates));
        assertNotNull(g.onForeground("com.example.social", 25_000 + LaunchGate.GRACE_MS + 1, gates));
    }

    @Test
    public void ownScreenIsNotALaunchAndGateReappearsIfNotPassed() {
        LaunchGate g = new LaunchGate(OWN);
        assertNotNull(g.onForeground("com.example.social", 1000, gates));
        assertNull(g.onForeground(OWN, 1100, gates));                      // наш экран поверх
        g.onBackground("com.example.social", 1100);                        // приложение ушло под наш экран
        assertNull(g.onForeground("com.android.launcher3", 2000, gates));  // подросток нажал «домой», не пройдя паузу
        assertNotNull(g.onForeground("com.example.social", 3000, gates));  // снова экран
    }

    @Test
    public void appWithoutMeasureIsNeverGated() {
        LaunchGate g = new LaunchGate(OWN);
        assertNull(g.onForeground("com.example.maps", 1000, gates));
    }
}
