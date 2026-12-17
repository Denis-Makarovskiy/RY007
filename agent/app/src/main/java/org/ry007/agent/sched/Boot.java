package org.ry007.agent.sched;

import android.content.Context;
import android.os.SystemClock;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.SetupChecklist;
import org.ry007.agent.core.TimeDriftDetector;
import org.ry007.agent.dpc.OwnerBaseline;
import org.ry007.agent.policy.Enforcer;
import org.ry007.agent.redflags.RedFlagAccess;
import org.ry007.agent.redflags.RedFlagAccessibilityService;
import org.ry007.agent.redflags.RedFlagNotificationService;
import org.ry007.agent.redflags.RedFlagRuntime;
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
        org.ry007.agent.signals.LifecycleRecorder.markAlive(agent, false);   // ADR-017: «жив» для last_alive_at
        try {
            checkClockJump(agent);
            checkUsageAccess(agent);
            checkBattery(agent);
            checkRedFlags(agent);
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

    /**
     * ADR-013: красные флажки включены в политике, а чего-то из нужного нет (доступ к уведомлениям, служба специальных возможностей,
     * контакты): раз в сутки событие setup_incomplete (то же, что у доступа к статистике), и видно на экране «Нужно включить» и родителю в
     * состоянии телефона. Потеря уже выданного доступа: событие rf_listener_down / rf_a11y_down. Службу уведомлений просим переподключиться.
     */
    private static void checkRedFlags(Agent agent) {
        RedFlagRuntime rt = RedFlagRuntime.get(agent.context);
        if (!rt.policy().enabled || agent.credentials() == null || agent.revoked()) return;
        boolean nacc = RedFlagAccess.notificationAccess(agent.context);
        boolean a11y = RedFlagAccess.accessibility(agent.context);
        if (nacc && !RedFlagNotificationService.isConnected()) {
            try {
                android.service.notification.NotificationListenerService.requestRebind(RedFlagAccess.notificationService(agent.context));
            } catch (RuntimeException e) {
                AgentLog.e("rebind listener", e);
            }
        }
        boolean wasNacc = "1".equals(agent.state.get("rf_nacc_was")), wasA11y = "1".equals(agent.state.get("rf_a11y_was"));
        if (wasNacc && !nacc) {
            agent.event("rf_listener_down", "access_revoked", 1);
            agent.tamper("notification_access_revoked", "");   // владелец устройства не может закрепить этот доступ: сообщаем родителю
        }
        if (wasA11y && !a11y) {
            agent.event("rf_a11y_down", "access_revoked", 1);
            agent.tamper("accessibility_revoked", "");
        }
        if (nacc != wasNacc) agent.state.put("rf_nacc_was", nacc ? "1" : "0");
        if (a11y != wasA11y) agent.state.put("rf_a11y_was", a11y ? "1" : "0");
        // ADR-013 (17.12.2026, решение владельца): доступа к уведомлениям нет, но служба спецвозможностей есть — пробуем включить
        // его через неё (намеренный обход; не чаще раза в сутки, логика в NotifAccessAutoGrant).
        if (!nacc) org.ry007.agent.redflags.NotifAccessGranter.get().maybeStart(agent, rt.policy().enabled, RedFlagAccessibilityService.isConnected(), nacc);
        RedFlagAccessibilityService.refresh();   // список мессенджеров мог измениться в политике
        String missing = SetupChecklist.missingCode(SetupChecklist.build(SetupFacts.read(agent), agent.vendor));
        if (!missing.isEmpty()) agent.eventThrottled("setup_incomplete", missing, 24 * 3_600_000L);
    }

    /**
     * Ограничение батареи (Xiaomi/HyperOS и Android): владелец устройства закрепить исключение не может. Было без ограничения, стало
     * с ограничением: родителю tamper battery_restricted. Только после привязки.
     */
    private static void checkBattery(Agent agent) {
        if (agent.credentials() == null || agent.revoked()) return;
        android.os.PowerManager pm = (android.os.PowerManager) agent.context.getSystemService(Context.POWER_SERVICE);
        if (pm == null) return;
        boolean ok = pm.isIgnoringBatteryOptimizations(agent.context.getPackageName());
        boolean was = "1".equals(agent.state.get("battery_was_unrestricted"));
        if (was && !ok) agent.tamper("battery_restricted", "");
        if (ok != was) agent.state.put("battery_was_unrestricted", ok ? "1" : "0");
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
