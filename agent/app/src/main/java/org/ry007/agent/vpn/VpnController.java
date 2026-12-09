package org.ry007.agent.vpn;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.UserManager;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.EnforcementPlan;
import org.ry007.agent.core.VpnFailGuard;
import org.ry007.agent.core.VpnApp;
import org.ry007.agent.core.VpnPlan;
import org.ry007.agent.core.VpnRoute;
import org.ry007.agent.dpc.AgentAdminReceiver;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * Связь «план мер -> VPN» на стороне владельца устройства (ADR-006). Вызывается из {@code Enforcer} при каждом пересчёте
 * (политика, таймер, будильник), поэтому идемпотентна и дешёва, если ничего не менялось.
 * Делает: always-on для нашего VpnService (подросток не может его выключить; блокировка «без VPN нет сети» НЕ включается,
 * см. ADR-006), запрет настройки VPN пользователем, «Частный DNS» в автоматический режим (чтобы DoT не обходил фильтр),
 * запуск службы. Что не вышло — событие {@code enforcement_degraded} с причиной; что принято, но не применяется —
 * {@code measure_deferred}.
 */
public final class VpnController {
    static final String K_DEFERRED_IDS = "vpn_deferred_ids";
    static final String K_PLAN_SIG = "vpn_plan_sig";
    private static final long THROTTLE_DEGRADED_MS = 3_600_000L;
    private static final long THROTTLE_DEFERRED_MS = 6 * 3_600_000L;

    private VpnController() {}

    /**
     * Выбирает путь ({@link VpnRoute}): приложение VPN {@code org.ry007.vpn} (ADR-008) или запасной локальный VPN агента (ADR-006),
     * и приводит телефон в соответствие. Приложение VPN выполняет все меры (в том числе скорость и задержку), поэтому у него
     * ничего не откладывается.
     * @return число мер, принятых, но не применяемых VPN (для отчёта Enforcer)
     */
    public static int reconcile(Agent agent, DevicePolicyManager dpm, ComponentName admin, EnforcementPlan plan) {
        VpnPlan vp = VpnPlan.of(plan);
        VpnLink.Peer peer = VpnLink.inspect(agent.context);
        boolean appOk = peer.installed && peer.trusted;
        boolean needAny = !plan.sites.isEmpty() || !plan.slowdowns.isEmpty() || (appOk && "1".equals(agent.state.get(VpnSync.K_TUNNEL)));
        VpnRoute.Route route = VpnRoute.effective(agent.state, needAny, vp.needed(), appOk);
        agent.state.put("vpn_applied_route", route.name());   // читает RyVpnService: при APP он гасится
        if (route == VpnRoute.Route.APP) return reconcileApp(agent, dpm, admin);
        if (route == VpnRoute.Route.NONE) {
            recordDeferred(agent, VpnPlan.NONE);
            teardown(agent, dpm, admin);
            return 0;
        }
        return reconcileLocal(agent, dpm, admin, plan, vp);
    }

    /** Путь через приложение VPN: always-on на него (без lockdown), запрет настройки VPN, свой локальный VPN остановлен. */
    private static int reconcileApp(Agent agent, DevicePolicyManager dpm, ComponentName admin) {
        recordDeferred(agent, VpnPlan.NONE);
        RyVpnService.stopIfRunning(agent.context);
        try {
            dpm.setAlwaysOnVpnPackage(admin, VpnApp.PACKAGE, false);   // lockdown=false: ADR-008 п. 5
            if (!VpnApp.PACKAGE.equals(dpm.getAlwaysOnVpnPackage(admin))) degraded(agent, "vpn_app_always_on_refused");
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {   // в т.ч. служба не поддерживает always-on
            AgentLog.e("always-on vpn app", e);
            degraded(agent, "vpn_app_always_on_refused");
        }
        setUserRestriction(agent, dpm, admin, true);
        return 0;
    }

    private static int reconcileLocal(Agent agent, DevicePolicyManager dpm, ComponentName admin, EnforcementPlan plan, VpnPlan vp) {
        recordDeferred(agent, vp);
        VpnFailGuard guard = new VpnFailGuard(agent.state);
        String sig = signature(plan);
        if (!sig.equals(agent.state.get(K_PLAN_SIG))) {   // политика изменилась: после сдачи пробуем снова
            agent.state.put(K_PLAN_SIG, sig);
            guard.reset();
        }
        if (!vp.needed()) {
            teardown(agent, dpm, admin);
            return vp.deferred.size();
        }
        if (guard.giveUp()) {
            teardown(agent, dpm, admin);   // туннель не поднимается: возвращаем телефону сеть, об этом уже ушло vpn_apply_failed
            agent.eventThrottled("enforcement_degraded", "vpn_gave_up", THROTTLE_DEGRADED_MS);
            return vp.deferred.size();
        }
        Context c = agent.context;
        try {
            dpm.setAlwaysOnVpnPackage(admin, c.getPackageName(), false);   // без lockdown: ADR-006
            if (!c.getPackageName().equals(dpm.getAlwaysOnVpnPackage(admin))) degraded(agent, "vpn_always_on_refused");
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            AgentLog.e("always-on vpn", e);
            degraded(agent, "vpn_always_on_refused");
        }
        setUserRestriction(agent, dpm, admin, true);
        if (!vp.blocklist.isEmpty() && Build.VERSION.SDK_INT >= 29) {
            try {
                dpm.setGlobalPrivateDnsModeOpportunistic(admin);   // не «строгий» и не «выключен»: DoT-вызов к нашему адресу получит RST и вернётся к обычному DNS
                if (dpm.getGlobalPrivateDnsMode(admin) != DevicePolicyManager.PRIVATE_DNS_MODE_OPPORTUNISTIC) degraded(agent, "private_dns_not_set");
            } catch (RuntimeException e) {
                AgentLog.e("private dns", e);
                degraded(agent, "private_dns_not_set");
            }
        }
        try {
            RyVpnService.refresh(c);
        } catch (RuntimeException e) {   // фоновый запуск службы запрещён системой
            AgentLog.e("start vpn service", e);
            degraded(agent, "vpn_start_refused");
        }
        return vp.deferred.size();
    }

    /** Снять всё, что поставили (наш always-on или на приложение VPN), запрет настройки VPN; остановить свою службу. Идемпотентно. */
    public static void teardown(Agent agent, DevicePolicyManager dpm, ComponentName admin) {
        try {
            String on = dpm.getAlwaysOnVpnPackage(admin);
            if (agent.context.getPackageName().equals(on) || VpnApp.PACKAGE.equals(on)) dpm.setAlwaysOnVpnPackage(admin, null, false);
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            AgentLog.e("clear always-on vpn", e);
        }
        setUserRestriction(agent, dpm, admin, false);
        RyVpnService.stopIfRunning(agent.context);
    }

    /** Вызывается из службы, когда туннель не поднимается слишком часто: отдать сеть и перестать требовать VPN. */
    public static void giveUp(Agent agent) {
        Context c = agent.context;
        DevicePolicyManager dpm = (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
        if (dpm != null && dpm.isDeviceOwnerApp(c.getPackageName())) teardown(agent, dpm, new ComponentName(c, AgentAdminReceiver.class));
        agent.eventThrottled("enforcement_degraded", "vpn_gave_up", THROTTLE_DEGRADED_MS);
    }

    private static void setUserRestriction(Agent agent, DevicePolicyManager dpm, ComponentName admin, boolean on) {
        try {
            if (on) dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_VPN);
            else dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_VPN);
            UserManager um = (UserManager) agent.context.getSystemService(Context.USER_SERVICE);
            if (on && um != null && !um.hasUserRestriction(UserManager.DISALLOW_CONFIG_VPN)) degraded(agent, "vpn_config_restriction_missing");
        } catch (RuntimeException e) {
            AgentLog.e("restriction config_vpn", e);
            if (on) degraded(agent, "vpn_config_restriction_missing");
        }
    }

    private static void recordDeferred(Agent agent, VpnPlan vp) {
        List<String> ids = new ArrayList<>();
        TreeSet<String> reasons = new TreeSet<>();
        for (VpnPlan.Deferred d : vp.deferred) {
            ids.add(d.measure.id);
            reasons.add(d.reason);
        }
        agent.state.put(K_DEFERRED_IDS, String.join(",", ids));
        for (String r : reasons) agent.eventThrottled("measure_deferred", r, THROTTLE_DEFERRED_MS);
    }

    private static void degraded(Agent agent, String reason) {
        agent.eventThrottled("enforcement_degraded", reason, THROTTLE_DEGRADED_MS);
    }

    /** Отпечаток того, что требуется от VPN: меняется вместе с политикой, тогда счётчик сбоев обнуляется. */
    private static String signature(EnforcementPlan p) {
        StringBuilder sb = new StringBuilder();
        for (String d : p.sites.keySet()) sb.append('s').append(d).append(';');
        for (java.util.Map.Entry<String, org.ry007.agent.core.Measure> e : p.slowdowns.entrySet()) sb.append('w').append(e.getKey()).append('=').append(e.getValue().id).append(';');
        return Integer.toHexString(sb.toString().hashCode());
    }

    static Intent refreshIntent(Context c) {
        return new Intent(c, RyVpnService.class).setAction(RyVpnService.ACTION_REFRESH);
    }
}
