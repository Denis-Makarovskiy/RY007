package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;

import org.junit.Test;

public class MeasureEngineTest {
    private static final long H = 3600_000L;
    private final MeasureEngine engine = new MeasureEngine("org.ry007.agent");

    private PolicyEnvelope policy() throws Exception {
        return new Vectors().verify("valid").envelope;
    }

    @Test
    public void planAtPolicyTimeAppliesWhatNeedsNoVpn() throws Exception {
        PolicyEnvelope e = policy();
        EnforcementPlan p = engine.plan(e.measures, e.serverTimeMs);
        assertEquals(new TreeSet<>(Collections.singleton("com.example.game")), p.suspend.keySet());
        assertNotNull(p.blockDevice);
        assertEquals("Ночь, телефон спит", p.blockDevice.reason);
        assertEquals(15, p.gates.get("com.example.social").waitSeconds);
        assertTrue(p.gates.get("com.example.social").pause);
        assertEquals(0, p.gates.get("com.example.video").waitSeconds);
        assertEquals(new TreeSet<>(Collections.singleton("example.com")), new TreeSet<>(p.sites.keySet()));   // block_site и app_slowdown выполняет VPN-модуль
        assertEquals(new TreeSet<>(Collections.singleton("com.example.chat")), new TreeSet<>(p.slowdowns.keySet()));
        assertEquals(Measure.MODE_WINDOWS, p.slowdowns.get("com.example.chat").slowMode);
        assertEquals(30, p.slowdowns.get("com.example.chat").windowSeconds);
        assertEquals(5, p.slowdowns.get("com.example.chat").periodMinutes);
        assertEquals(e.serverTimeMs + H, p.nextExpiryMs);
    }

    @Test
    public void measuresExpireByServerTimeOnly() throws Exception {
        PolicyEnvelope e = policy();
        long t0 = e.serverTimeMs;
        EnforcementPlan afterHour = engine.plan(e.measures, t0 + H);   // block_device истёк ровно в этот момент: уже не действует
        assertNull(afterHour.blockDevice);
        assertEquals(1, afterHour.suspend.size());
        EnforcementPlan afterBlock = engine.plan(e.measures, t0 + 3 * H);
        assertTrue(afterBlock.suspend.isEmpty());
        assertEquals(2, afterBlock.gates.size());   // video (6 ч) и pause (24 ч) ещё действуют
        EnforcementPlan nothing = engine.plan(e.measures, t0 + 3 * 24 * H);
        assertTrue(nothing.isEmpty());
        assertEquals(-1, nothing.nextExpiryMs);
    }

    @Test
    public void unsuspendWhenMeasureExpires() throws Exception {
        PolicyEnvelope e = policy();
        EnforcementPlan now = engine.plan(e.measures, e.serverTimeMs);
        EnforcementPlan later = engine.plan(e.measures, e.serverTimeMs + 4 * H);
        assertEquals(new TreeSet<>(Collections.singleton("com.example.game")), now.toSuspend(Collections.<String>emptySet()));
        assertEquals(new TreeSet<>(Collections.singleton("com.example.game")), later.toUnsuspend(now.suspend.keySet()));
        assertTrue(now.toSuspend(now.suspend.keySet()).isEmpty());   // уже приостановлено: повторять не надо
    }

    @Test
    public void protectedPackagesAreNeverSuspendedOrGated() {
        long now = 1_000_000;
        List<Measure> ms = Arrays.asList(
                new Measure("1", Measure.BLOCK_APP, "app", "org.ry007.agent", 0, null, "parent", now + H),
                new Measure("2", Measure.BLOCK_APP, "app", "com.android.dialer", 0, null, "parent", now + H),
                new Measure("3", Measure.PAUSE, "app", "com.android.settings", 10, null, "parent", now + H));
        EnforcementPlan p = engine.plan(ms, now);
        assertTrue(p.suspend.isEmpty() && p.gates.isEmpty());
        assertEquals(3, p.refusedProtected.size());
    }

    @Test
    public void strictestGateWinsAndBlockBeatsGate() {
        long now = 1_000_000;
        List<Measure> ms = Arrays.asList(
                new Measure("1", Measure.WARN, "app", "com.example.a", 0, "w", "ai", now + H),
                new Measure("2", Measure.PAUSE, "app", "com.example.a", 30, "p", "parent", now + H),
                new Measure("3", Measure.PAUSE, "app", "com.example.a", 10, "p2", "parent", now + H),
                new Measure("4", Measure.PAUSE, "app", "com.example.b", 10, "p", "parent", now + H),
                new Measure("5", Measure.BLOCK_APP, "app", "com.example.b", 0, "b", "parent", now + H));
        EnforcementPlan p = engine.plan(ms, now);
        assertEquals(30, p.gates.get("com.example.a").waitSeconds);
        assertNull(p.gates.get("com.example.b"));
        assertTrue(p.suspend.containsKey("com.example.b"));
    }

    @Test
    public void unknownKindFromServerIsSkippedNotCrash() throws Exception {
        String env = "{\"device_id\":\"d\",\"version\":\"v\",\"server_time\":\"2026-12-09T10:00:00Z\",\"show_reasons\":true,\"measures\":["
                + "{\"id\":\"1\",\"kind\":\"teleport\",\"target_kind\":\"app\",\"target\":\"com.example.a\",\"params\":{},\"created_by\":\"ai\",\"created_at\":\"2026-12-09T10:00:00Z\",\"expires_at\":\"2026-12-10T10:00:00Z\"},"
                + "{\"id\":\"2\",\"kind\":\"block_app\",\"target_kind\":\"app\",\"target\":\"not a package\",\"params\":{},\"created_by\":\"ai\",\"created_at\":\"2026-12-09T10:00:00Z\",\"expires_at\":\"2026-12-10T10:00:00Z\"}]}";
        PolicyEnvelope e = PolicyEnvelope.parse(env.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(2, e.skipped);
        assertTrue(e.measures.isEmpty());
    }
}
