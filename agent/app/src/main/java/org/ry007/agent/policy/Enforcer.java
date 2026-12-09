package org.ry007.agent.policy;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;
import android.telecom.TelecomManager;

import org.json.JSONException;
import org.json.JSONObject;
import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.EnforcementPlan;
import org.ry007.agent.core.Measure;
import org.ry007.agent.dpc.AgentAdminReceiver;
import org.ry007.agent.sched.ExpiryReceiver;
import org.ry007.agent.ui.BlockedDeviceActivity;
import org.ry007.agent.vpn.VpnController;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Выполняет план мер на телефоне без сети: block_app (setPackagesSuspended), block_device (lock task + экран блокировки).
 * Предупреждения и паузы показывает {@code watch.WatchService} по плану. block_site и app_slowdown выполняет
 * {@code vpn.VpnController} (локальный VPN, ADR-006); {@code Report.deferred} — сколько из них принято, но не применяется.
 * Всё идемпотентно: повторный вызов с тем же планом ничего не меняет.
 */
public final class Enforcer {
    public static final class Report {
        public boolean notOwner;
        public int suspendedNow;
        public int unsuspendedNow;
        public final List<String> failedPackages = new ArrayList<>();
        public int deferred;
        public boolean lockActive;
    }

    private static final String K_SUSPENDED = "suspended_pkgs";
    private static final String K_BLOCK_INFO = "block_info";
    private static final String K_LOCK = "lock_measure";

    private static final Object LOCK = new Object();   // экземпляры создаются на каждый вызов: замок общий
    private final Agent agent;

    public Enforcer(Agent agent) {
        this.agent = agent;
    }

    /** Пересчитать и применить меры по последней рабочей политике и серверному времени. Для таймера, загрузки, будильника. */
    public Report tick() {
        return reconcile(agent.currentPlan());
    }

    public Report reconcile(EnforcementPlan plan) {
        synchronized (LOCK) {
            return reconcileLocked(plan);
        }
    }

    private Report reconcileLocked(EnforcementPlan plan) {
        Context c = agent.context;
        Report rep = new Report();
        DevicePolicyManager dpm = (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
        ComponentName admin = new ComponentName(c, AgentAdminReceiver.class);
        scheduleExpiry(plan);
        if (dpm == null || !dpm.isDeviceOwnerApp(c.getPackageName())) {
            rep.notOwner = true;
            return rep;   // не владелец: применять нечем; это «деградация», а не сбой политики
        }
        Set<String> ours = readSet(K_SUSPENDED);
        // 1. вернуть то, что пора вернуть
        Set<String> toUn = plan.toUnsuspend(ours);
        if (!toUn.isEmpty()) {
            String[] failed = dpm.setPackagesSuspended(admin, toUn.toArray(new String[0]), false);
            Set<String> failedSet = new LinkedHashSet<>(java.util.Arrays.asList(failed));
            for (String p : toUn) {
                if (!failedSet.contains(p) || !isInstalled(c, p)) {   // удалённое приложение из списка убираем
                    ours.remove(p);
                    rep.unsuspendedNow++;
                }
            }
        }
        // 2. приостановить новое (причины для экрана «приложение приостановлено» сохраняем до самой приостановки)
        Set<String> toSus = plan.toSuspend(ours);
        writeBlockInfo(plan);
        if (!toSus.isEmpty()) {
            String[] failed = dpm.setPackagesSuspended(admin, toSus.toArray(new String[0]), true);
            Set<String> failedSet = new LinkedHashSet<>(java.util.Arrays.asList(failed));
            for (String p : toSus) {
                if (failedSet.contains(p)) rep.failedPackages.add(p);
                else {
                    ours.add(p);
                    rep.suspendedNow++;
                }
            }
        }
        writeSet(K_SUSPENDED, ours);
        // 3. блокировка телефона
        reconcileLock(c, dpm, admin, plan, rep);
        // 4. локальный VPN: блок сайтов и окна связи (сбой VPN не должен ронять остальные меры)
        try {
            rep.deferred = VpnController.reconcile(agent, dpm, admin, plan);
        } catch (RuntimeException e) {
            AgentLog.e("vpn reconcile", e);
            agent.eventThrottled("enforcement_degraded", "vpn_reconcile_exception", 3_600_000);
        }
        return rep;
    }

    private void reconcileLock(Context c, DevicePolicyManager dpm, ComponentName admin, EnforcementPlan plan, Report rep) {
        Measure block = plan.blockDevice;
        String active = agent.state.get(K_LOCK);
        if (block == null) {
            if (active != null) {
                agent.state.remove(K_LOCK);
                dpm.setLockTaskPackages(admin, new String[0]);
                BlockedDeviceActivity.requestRefresh();   // экран сам снимет lock task и закроется
            }
            return;
        }
        List<String> allowed = new ArrayList<>();
        allowed.add(c.getPackageName());
        TelecomManager tm = (TelecomManager) c.getSystemService(Context.TELECOM_SERVICE);
        String dialer = tm == null ? null : tm.getDefaultDialerPackage();
        if (dialer != null) allowed.add(dialer);   // экстренный вызов и входящие звонки. RY007-ASSUMPTION: на HyperOS проверить
        dpm.setLockTaskPackages(admin, allowed.toArray(new String[0]));
        if (Build.VERSION.SDK_INT >= 28) dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE);
        agent.state.put(K_LOCK, block.id);
        rep.lockActive = true;
        Intent i = new Intent(c, BlockedDeviceActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            c.startActivity(i);   // Device Owner вправе запускать экран из фона. RY007-ASSUMPTION: проверить на Android 15 / HyperOS
        } catch (RuntimeException e) {
            AgentLog.e("start blocked screen", e);
        }
    }

    public boolean blockActive() {
        return agent.currentPlan().blockDevice != null;
    }

    /** Причина и идентификатор меры для приостановленного приложения (экран «приложение приостановлено»). */
    public JSONObject blockInfo(String pkg) {
        String s = agent.state.get(K_BLOCK_INFO);
        if (s == null) return null;
        try {
            return new JSONObject(s).optJSONObject(pkg);
        } catch (JSONException e) {
            return null;
        }
    }

    private void writeBlockInfo(EnforcementPlan plan) {
        try {
            JSONObject o = new JSONObject();
            for (java.util.Map.Entry<String, Measure> e : plan.suspend.entrySet()) {
                JSONObject m = new JSONObject().put("id", e.getValue().id).put("until", e.getValue().expiresAtMs);
                if (e.getValue().reason != null) m.put("reason", e.getValue().reason);
                o.put(e.getKey(), m);
            }
            agent.state.put(K_BLOCK_INFO, o.toString());
        } catch (JSONException e) {
            AgentLog.e("block info", e);
        }
    }

    private void scheduleExpiry(EnforcementPlan plan) {
        Context c = agent.context;
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = PendingIntent.getBroadcast(c, 1, new Intent(c, ExpiryReceiver.class).setPackage(c.getPackageName()),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        if (plan.nextExpiryMs < 0) {
            am.cancel(pi);
            return;
        }
        long inMs = Math.max(1000, plan.nextExpiryMs - agent.serverNow() + 1000);   // секунда запаса: мера истекла по серверному времени
        long at = SystemClock.elapsedRealtime() + inMs;
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
        } catch (SecurityException e) {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);   // точный будильник не выдан: минутный тик подстрахует
        }
    }

    private static boolean isInstalled(Context c, String pkg) {
        try {
            c.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private Set<String> readSet(String key) {
        String s = agent.state.get(key);
        Set<String> r = new LinkedHashSet<>();
        if (s != null && !s.isEmpty()) Collections.addAll(r, s.split(","));
        return r;
    }

    private void writeSet(String key, Set<String> set) {
        agent.state.put(key, String.join(",", set));
    }

    /** Приостановленные нами приложения (для экрана состояния). */
    public Set<String> suspendedByUs() {
        return readSet(K_SUSPENDED);
    }
}
