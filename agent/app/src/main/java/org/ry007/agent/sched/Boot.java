package org.ry007.agent.sched;

import android.content.Context;
import android.os.SystemClock;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.SetupChecklist;
import org.ry007.agent.core.TimeDriftDetector;
import org.ry007.agent.dpc.OwnerBaseline;
import org.ry007.agent.policy.Enforcer;
import org.ry007.agent.setup.SetupFacts;
import org.ry007.agent.signals.SignalCollector;
import org.ry007.agent.watch.WatchService;

/** Точки входа «система запустила агента» и минутный тик. Всё без сети: меры по последней рабочей политике и серверному времени. */
public final class Boot {
    private static final long SYNC_STALE_MS = 25 * 60_000L;

    private Boot() {}

    /** Загрузка, обновление пакета, привязка, назначение владельцем. Синхронно: вызывать не из главного потока. */
    public static void start(Context context, String reason) {
        Agent agent = Agent.get(context);
        try {
            OwnerBaseline.apply(agent);
            new Enforcer(agent).tick();
            SyncScheduler.schedule(context);
            if (agent.credentials() != null) {
                WatchService.start(context);
                SyncScheduler.runNow(context);
            }
        } catch (RuntimeException e) {
            AgentLog.e("boot start (" + reason + ")", e);
            agent.eventThrottled("policy_apply_failed", "boot_" + e.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT), 3_600_000);
        }
    }

    /** Минутный тик: истечение мер, смена часов, доступ к статистике, пора ли синхронизироваться. */
    public static void tick(Context context) {
        Agent agent = Agent.get(context);
        try {
            checkClockJump(agent);
            checkUsageAccess(agent);
            new Enforcer(agent).tick();
            long last = agent.state.getLong("last_sync_wall_ms", 0);
            long now = System.currentTimeMillis();
            if (agent.credentials() != null && !agent.revoked() && (now - last > SYNC_STALE_MS || now < last)) SyncScheduler.runNow(context);
        } catch (RuntimeException e) {
            AgentLog.e("tick", e);
            agent.eventThrottled("policy_apply_failed", "tick_" + e.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT), 3_600_000);
        }
    }

    private static void checkClockJump(Agent agent) {
        long wall = System.currentTimeMillis();
        long elapsed = SystemClock.elapsedRealtime();
        String boot = Agent.bootId(agent.context);
        boolean same = boot.equals(agent.state.get("drift_boot"));
        long drift = TimeDriftDetector.drift(agent.state.getLong("drift_wall", 0), agent.state.getLong("drift_elapsed", 0), wall, elapsed, same);
        if (drift != 0) agent.tamper("time_changed", "drift_s=" + drift / 1000);
        agent.state.putLong("drift_wall", wall);
        agent.state.putLong("drift_elapsed", elapsed);
        agent.state.put("drift_boot", boot);
    }

    private static void checkUsageAccess(Agent agent) {
        boolean ok = SignalCollector.usageAccessGranted(agent.context);
        boolean was = "1".equals(agent.state.get("usage_access_was_granted"));
        if (was && !ok) {
            agent.tamper("usage_access_revoked", "");
            agent.event("enforcement_degraded", "usage_access_missing", 1);
        }
        if (ok != was) agent.state.put("usage_access_was_granted", ok ? "1" : "0");
        if (!ok && agent.credentials() != null) {
            agent.eventThrottled("setup_incomplete", SetupChecklist.missingCode(SetupChecklist.build(SetupFacts.read(agent), agent.vendor)),
                    24 * 3_600_000L);
        }
    }
}
