package org.ry007.agent.dpc;

import android.content.Context;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.BuildConfig;
import org.ry007.agent.core.ApkOffer;
import org.ry007.agent.core.ApkOffers;
import org.ry007.agent.core.ApkUpdate;
import org.ry007.agent.core.VpnApp;
import org.ry007.agent.pairing.Credentials;

import java.io.File;
import java.util.List;

/**
 * Установка и обновление APK по подписанному предложению сервера (S3-RELEASE): приложение VPN {@code org.ry007.vpn}
 * (S1F-VPN-INSTALL, ADR-008) и сам агент. Вызывается из {@code VpnSync} после основного прохода, чтобы не задерживать меры.
 * Предложение берётся только из подписанной конфигурации ({@link ApkOffers}); ставится только версия выше установленной;
 * после сбоя повтор не чаще, чем разрешает {@link ApkUpdate#backoffMs}. Сбой любого шага — событие с причиной, а не
 * исключение. Блокирующий: только из рабочего потока.
 */
public final class ApkUpdater {
    private static final String K_SERVER_MS = "apk_offer_server_ms";
    private static final long THROTTLE_MS = 24L * 3_600_000;

    private ApkUpdater() {}

    public static void run(Agent agent, Credentials cr, String configResponseBody) {
        try {
            runLocked(agent, cr, configResponseBody);
        } catch (RuntimeException e) {
            AgentLog.e("apk updater", e);
            agent.eventThrottled("vpn_install_failed", "exception", THROTTLE_MS);
        }
    }

    private static void runLocked(Agent agent, Credentials cr, String body) {
        if (body == null || agent.revoked()) return;
        ApkOffers.Result r = ApkOffers.verify(body, cr.publicKeyB64u, cr.keyId, cr.deviceId, agent.state.getLong(K_SERVER_MS, 0));
        if (!r.ok()) {
            if (r.status != ApkOffers.Status.STALE) agent.eventThrottled("vpn_install_failed", "offer_" + r.reason(), THROTTLE_MS);
            return;
        }
        agent.state.putLong(K_SERVER_MS, r.serverTimeMs);
        Context c = agent.context;
        List<String> own = ApkInstaller.installedCerts(c, c.getPackageName());
        step(agent, "vpn", VpnApp.PACKAGE, r.vpn, r.vpnMalformed, VpnApp.parsePins(BuildConfig.VPN_CERT_SHA256), own);
        // Обновление агента: подпись нового файла должна совпасть с подписью работающего агента (закрепляем её же).
        step(agent, "agent", c.getPackageName(), r.agent, r.agentMalformed, own, own);
    }

    private static void step(Agent agent, String target, String pkg, ApkOffer offer, boolean malformed, List<String> pins, List<String> own) {
        String prefix = "vpn".equals(target) ? "vpn_install_" : "agent_update_";
        if (malformed) {
            agent.eventThrottled(prefix + "failed", "offer_malformed", THROTTLE_MS);
            return;
        }
        Context c = agent.context;
        long installed = ApkInstaller.installedVersionCode(c, pkg);
        long now = System.currentTimeMillis();   // только для интервала между повторами; время мер и сроков берётся у сервера
        long pend = agent.state.getLong(ApkUpdate.pendingCodeKey(target), 0);
        if (pend > 0) {
            long at = agent.state.getLong(ApkUpdate.pendingAtKey(target), 0);
            if (installed >= pend) {   // установилось (для агента процесс уже новый: приёмник мог не успеть)
                agent.state.remove(ApkUpdate.pendingCodeKey(target));
                agent.state.remove(ApkUpdate.pendingAtKey(target));
                if ("agent".equals(target)) agent.event("agent_update_ok", "v" + pend, 1);
            } else if (now >= at && now - at < ApkUpdate.PENDING_TIMEOUT_MS) {
                return;   // результат ещё ждём
            } else {
                agent.state.remove(ApkUpdate.pendingCodeKey(target));
                agent.state.remove(ApkUpdate.pendingAtKey(target));
                ApkUpdate.recordFailure(agent.state, target, pend, now);
                agent.event(prefix + "failed", "no_result", 1);
                return;
            }
        }
        if (ApkUpdate.decide(offer, installed, agent.state, target, now) != ApkUpdate.Verdict.INSTALL) return;
        String bad = ApkInstaller.install(c, new File(agent.dir, "apk"), target, pkg, offer, pins, own);
        if (bad != null) {
            ApkUpdate.recordFailure(agent.state, target, offer.versionCode, now);
            agent.event(prefix + "failed", bad, 1);
        } else {
            agent.state.putLong(ApkUpdate.pendingCodeKey(target), offer.versionCode);
            agent.state.putLong(ApkUpdate.pendingAtKey(target), now);
        }
    }
}
