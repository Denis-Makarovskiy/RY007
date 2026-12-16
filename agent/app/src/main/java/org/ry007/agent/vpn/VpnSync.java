package org.ry007.agent.vpn;

import android.content.Context;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.EnforcementPlan;
import org.ry007.agent.core.VpnHealthTracker;
import org.ry007.agent.core.VpnPlan;
import org.ry007.agent.core.VpnRoute;
import org.ry007.agent.core.VpnStatus;
import org.ry007.agent.dpc.ApkUpdater;
import org.ry007.agent.dpc.OwnerBaseline;
import org.ry007.agent.net.ApiClient;
import org.ry007.agent.pairing.Credentials;
import org.ry007.agent.policy.Enforcer;
import org.ry007.agent.sched.SyncScheduler;

/**
 * Один проход связи с приложением VPN {@code org.ry007.vpn} (ADR-008 п. 5), после синхронизации политики:
 * 1) забрать {@code GET /v1/device/vpn-config} и передать приложению {@code applyConfig} (ответ не разбирается и не хранится);
 * 2) прочитать {@code status}; 3) решить, каким VPN пользоваться ({@link VpnRoute}); 4) применить решение ({@link Enforcer},
 * {@link VpnController}); 5) события и наблюдение за здоровьем. Блокирующий: только из рабочего потока (SyncWorker).
 * Сбой любого шага — событие с причиной, а не исключение; телефон остаётся открытым (запасной локальный VPN или никакого).
 */
public final class VpnSync {
    public static final String K_STATUS_JSON = "vpn_status_json";
    public static final String K_INSTALLED = "vpn_app_installed";
    static final String K_TUNNEL = "vpn_tunnel";
    static final String K_LAST_REASON = "vpn_last_state_reason";
    static final String K_CFG_REPORTED = "vpn_cfg_reported";
    private static final long THROTTLE_FAIL_MS = 3_600_000L;
    private static final int RECHECK_MIN = 2;

    private VpnSync() {}

    public static void run(Agent agent, Enforcer enforcer) {
        try {
            runLocked(agent, enforcer);
        } catch (RuntimeException e) {
            AgentLog.e("vpn sync", e);
            agent.eventThrottled("vpn_config_failed", "exception", THROTTLE_FAIL_MS);
        }
    }

    private static void runLocked(Agent agent, Enforcer enforcer) {
        Credentials cr = agent.credentials();
        if (cr == null || agent.revoked()) return;
        Context c = agent.context;
        VpnLink.Peer peer = VpnLink.inspect(c);
        if (peer.installed && !"1".equals(agent.state.get(K_INSTALLED))) OwnerBaseline.apply(agent);   // только что появилось: запрет удаления и остановки сразу
        agent.state.put(K_INSTALLED, peer.installed ? "1" : "0");
        EnforcementPlan plan = agent.currentPlan();
        boolean measures = !plan.sites.isEmpty() || !plan.slowdowns.isEmpty();
        VpnStatus st = VpnStatus.unknown();
        if (peer.installed && !peer.trusted) agent.eventThrottled("enforcement_degraded", "vpn_app_untrusted", 24 * THROTTLE_FAIL_MS);
        // Конфигурацию забираем всегда: в ней подписанное предложение APK (установка и обновление приложения VPN и агента, S3-RELEASE),
        // а приложению VPN, когда оно есть и наше, она передаётся как раньше.
        String cfgBody = fetchConfig(agent, cr);
        if (peer.installed && peer.trusted) {
            if (cfgBody != null) applyConfig(agent, cr, cfgBody);
            String[] raw = new String[1];
            st = VpnLink.status(c, raw);
            if (raw[0] != null) agent.state.put(K_STATUS_JSON, raw[0].length() > 4000 ? raw[0].substring(0, 4000) : raw[0]);
            else agent.state.remove(K_STATUS_JSON);   // связи нет: «неизвестно», а не прошлое «работает»
            reportState(agent, st, raw[0] != null);
            reportConfigVersion(agent, st);
            NetUsageSync.run(agent, raw[0]);   // сеть по приложениям: флаг сбора, итоги закрытых часов (ADR-017 п. 3)
        } else {
            agent.state.remove(K_STATUS_JSON);
        }
        boolean tunnel = Boolean.TRUE.equals(st.tunnel);
        agent.state.put(K_TUNNEL, tunnel ? "1" : "0");
        boolean appOk = peer.installed && peer.trusted;
        boolean needAny = measures || (appOk && tunnel);

        VpnRoute.Input in = new VpnRoute.Input();
        in.needAny = needAny;
        in.needLocal = VpnPlan.of(plan).needed();
        in.installed = peer.installed;
        in.trusted = peer.trusted;
        in.configApplied = !st.configVersion.isEmpty();
        in.status = st;
        VpnRoute.Route before = VpnRoute.stored(agent.state);
        VpnRoute.Route now = VpnRoute.update(agent.state, in, System.currentTimeMillis());
        if (now != before) agent.event("vpn_route", now.name().toLowerCase(java.util.Locale.ROOT), 1);

        new VpnHealthTracker(agent.state).observe(appOk && needAny && !st.healthy(), agent.serverNow());

        if (now != before || !now.name().equals(agent.state.get("vpn_applied_route"))) enforcer.tick();
        if (appOk && !needAny && st.running) VpnLink.stop(c);   // VPN не нужен: always-on уже снят, службу гасим
        if (now == VpnRoute.Route.APP && !st.healthy()) SyncScheduler.runSoon(c, RECHECK_MIN);   // проверить, поднялся ли, не дожидаясь 15 минут
        ApkUpdater.run(agent, cr, cfgBody);   // в самом конце: скачивание долгое, меры уже применены
    }

    /** Тело ответа {@code /v1/device/vpn-config} или null (сбой уже записан событием). */
    private static String fetchConfig(Agent agent, Credentials cr) {
        ApiClient.Response r = new ApiClient(cr.serverUrl, agent.versionName()).get("/v1/device/vpn-config", cr.token);
        if (!r.ok()) {
            agent.eventThrottled("vpn_config_failed", r.reason(), THROTTLE_FAIL_MS);
            return null;
        }
        return r.body;
    }

    private static void applyConfig(Agent agent, Credentials cr, String body) {
        VpnLink.Result a = VpnLink.applyConfig(agent.context, body, cr.keyId, cr.publicKeyB64u, cr.deviceId);
        if (!a.ok()) {
            agent.eventThrottled("vpn_config_failed", a.failure, THROTTLE_FAIL_MS);
        } else if (!"ok".equals(a.value)) {
            agent.eventThrottled("vpn_config_failed", "apply_" + a.value, THROTTLE_FAIL_MS);   // pin_mismatch, caller_refused, bad_signature...
        }
    }

    /** Переход состояния приложения VPN — событие {@code vpn_state} с кодом «состояние_причина». Повторы не шлём. */
    private static void reportState(Agent agent, VpnStatus st, boolean linkOk) {
        String code = linkOk ? st.eventReason() : "unknown_no_link";
        if (code.equals(agent.state.get(K_LAST_REASON))) return;
        agent.state.put(K_LAST_REASON, code);
        agent.event("vpn_state", code, 1);
        // Переход в open по недоступному серверу: отдельно причина последней пробы (timeout, refused, tls...), если она известна
        if (linkOk && VpnStatus.OPEN_UNREACHABLE.equals(code) && !st.probeError.isEmpty()) agent.event("vpn_probe_error", st.probeError, 1);
    }

    /** Новая принятая версия конфигурации — событие успеха {@code vpn_config_applied}. */
    private static void reportConfigVersion(Agent agent, VpnStatus st) {
        if (st.configVersion.isEmpty() || st.configVersion.equals(agent.state.get(K_CFG_REPORTED))) return;
        agent.state.put(K_CFG_REPORTED, st.configVersion);
        agent.event("vpn_config_applied", Boolean.TRUE.equals(st.tunnel) ? "tunnel" : "controls_only", 1);
    }
}
