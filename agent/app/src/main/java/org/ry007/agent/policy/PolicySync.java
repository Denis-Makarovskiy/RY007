package org.ry007.agent.policy;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.AccessGuard;
import org.ry007.agent.core.EnforcementPlan;
import org.ry007.agent.core.KeyRotation;
import org.ry007.agent.core.CollectPolicy;
import org.ry007.agent.core.LocationPolicy;
import org.ry007.agent.core.PolicyEnvelope;
import org.ry007.agent.core.PolicyVerifier;
import org.ry007.agent.core.SafeModeGuard;
import org.ry007.agent.core.ServerFailover;
import org.ry007.agent.dpc.FrpPolicy;
import org.ry007.agent.dpc.OwnerBaseline;
import org.ry007.agent.limit.GroupLimitRuntime;
import org.ry007.agent.net.ApiClient;
import org.ry007.agent.pairing.Credentials;

/**
 * Получить политику, проверить подпись закреплённым ключом и применить. Порядок важен: подпись -> якорь времени ->
 * применение с учётом безопасного режима -> «последняя рабочая». Не прошла подпись: ничего не применяется, пишется сигнал
 * tamper_attempt (signature_invalid) и событие policy_rejected.
 */
public final class PolicySync {
    public enum Outcome { NOT_ENROLLED, NETWORK_ERROR, REVOKED, REJECTED, SKIPPED_SAFE_MODE, APPLIED, FAILED }

    private static final Object LOCK = new Object();
    private final Agent agent;
    private final Enforcer enforcer;

    public PolicySync(Agent agent, Enforcer enforcer) {
        this.agent = agent;
        this.enforcer = enforcer;
    }

    public Outcome sync() {
        synchronized (LOCK) {
            return syncLocked();
        }
    }

    private Outcome syncLocked() {
        Credentials cr = agent.credentials();
        if (cr == null) return Outcome.NOT_ENROLLED;
        if (agent.revoked()) return Outcome.REVOKED;
        ApiClient.Response r = new ApiClient(cr.serverUrl, agent.versionName()).get("/v1/device/policy", cr.token);
        if (r.code == 401 && r.body.contains("device_revoked")) {
            onRevoked();
            return Outcome.REVOKED;
        }
        if (!r.ok()) {
            if (ServerFailover.isOutage(r.code)) ServerFailover.recordFailure(agent.state, System.currentTimeMillis());
            agent.eventThrottled("policy_fetch_failed", r.reason(), 3_600_000);
            ServerMove.tryMove(agent, cr);   // адрес не отвечает давно: проверить другой адрес из подписанного списка (ADR-009)
            return Outcome.NETWORK_ERROR;
        }
        ServerFailover.recordSuccess(agent.state);
        // Ответ подписан ключом-преемником, объявленным раньше? Тогда проверяем его ключом и при успехе закрепляем (ADR-009).
        KeyRotation.Key successor = KeyRotation.candidateFor(agent.state, r.body, cr.keyId);
        PolicyVerifier.Result v = successor != null
                ? PolicyVerifier.verify(r.body, successor.publicKeyB64u, successor.keyId, cr.deviceId, agent.state.getLong("last_policy_server_ms", 0))
                : PolicyVerifier.verify(r.body, cr.publicKeyB64u, cr.keyId, cr.deviceId, agent.state.getLong("last_policy_server_ms", 0));
        if (!v.ok()) {
            agent.eventThrottled("policy_rejected", v.reason(), 600_000);
            if (v.status == PolicyVerifier.Status.BAD_SIGNATURE || v.status == PolicyVerifier.Status.KEY_MISMATCH
                    || v.status == PolicyVerifier.Status.DEVICE_MISMATCH) {
                agent.tamper("signature_invalid", v.reason());
            }
            AgentLog.w("policy rejected: " + v.reason());
            return Outcome.REJECTED;
        }
        PolicyEnvelope env = v.envelope;
        if (successor != null) {
            try {
                agent.saveCredentials(cr.withKey(successor.keyId, successor.publicKeyB64u));
            } catch (Exception e) {
                AgentLog.e("key rotation: save failed", e);
                agent.eventThrottled("policy_rejected", "key_save_failed", 600_000);
                return Outcome.REJECTED;   // закрепить не смогли: прежний ключ остаётся, повтор на следующем проходе
            }
            KeyRotation.promoted(agent.state, successor);
            agent.event("key_rotated", null, 1);
            cr = cr.withKey(successor.keyId, successor.publicKeyB64u);
        }
        // Раздел доверия из проверенной политики: ключ-преемник и адреса сервера (запоминаем; переключение — ServerMove)
        KeyRotation.remember(agent.state, env, cr.keyId, cr.publicKeyB64u);
        ServerFailover.remember(agent.state, env, agent.isDebuggableBuild());
        agent.anchorClock(env.serverTimeMs);   // время сервера — только из проверенной политики
        agent.state.putLong("last_policy_server_ms", env.serverTimeMs);
        agent.state.putLong("last_policy_at_ms", env.serverTimeMs);
        agent.state.put("last_policy_version", env.version);
        applyDayGoal(env);   // ADR-019: негодный раздел цели дня считаем и пишем в журнал (цели нет)
        applyCollect(env);   // ADR-017: выключатели сбора (домены, связь); нет раздела — выключено
        applyLocation(env);   // ADR-015: период геолокации; до OwnerBaseline, чтобы службы и запрет настроек шли за новым периодом
        applyGroupLimit(env);   // ADR-023: до OwnerBaseline, чтобы запрет удаления Duolingo шёл за новой мерой
        OwnerBaselineReport.report(agent, OwnerBaseline.apply(agent));
        applyAccessCode(env);   // ADR-012: параметры кода доступа к приложению; раздела нет - код снят
        FrpPolicy.apply(agent, env.frpAccounts);   // ADR-010: защита от сброса; пустой список ничего не снимает
        Outcome out = apply(env, v.envelopeJson);
        GroupLimitRuntime.get(agent.context).onPolicyChanged();   // лимит уже исчерпан, а приложение открыто: подменить сразу
        ServerMove.tryMove(agent, cr);   // плановый переезд: первый адрес подписанного списка не совпадает с текущим
        return out;
    }

    /** Раздел {@code device.day_goal}: негодный не применяется (цели нет), но не молча: счётчик и событие раз в сутки. */
    private void applyDayGoal(PolicyEnvelope env) {
        try {
            if (env.dayGoalInvalid) {
                agent.bump("day_goal_invalid_count", 1);
                agent.eventThrottled("goal_gate_failed", "policy_section_bad", 24 * 3_600_000L);   // имя из списка сервера (schemas.AGENT_EVENT_NAMES)
            }
        } catch (RuntimeException e) {
            AgentLog.e("day goal policy apply failed", e);
        }
    }

    /** Раздел {@code device.group_limit} (на каждом проходе: версия политики от него не зависит). */
    private void applyGroupLimit(PolicyEnvelope env) {
        try {
            GroupLimitRuntime.get(agent.context).storePolicy(env);
        } catch (RuntimeException e) {
            AgentLog.e("group limit policy apply failed", e);
        }
    }

    /** Выключатели сбора из проверенной политики (на каждом проходе). Нет раздела или он негоден — оба выключены. */
    private void applyCollect(PolicyEnvelope env) {
        try {
            if (CollectPolicy.apply(agent.state, env.collect)) agent.event("collect_policy_applied", env.collect.label(), 1);
        } catch (RuntimeException e) {
            AgentLog.e("collect policy apply failed", e);
        }
    }

    /** Период геолокации из проверенной политики. Нет раздела или он негоден: прежнее значение остаётся (QR только начальное). */
    private void applyLocation(PolicyEnvelope env) {
        try {
            if (env.locationIntervalMin == LocationPolicy.INVALID) {
                agent.eventThrottled("location_policy_invalid", "section_missing_or_bad", 24 * 3_600_000L);
                return;
            }
            if (LocationPolicy.apply(agent.state, env.locationIntervalMin)) {
                agent.event("location_policy_applied", String.valueOf(env.locationIntervalMin), 1);
            }
        } catch (RuntimeException e) {
            AgentLog.e("location policy apply failed", e);
        }
    }

    /** Код доступа из проверенной политики (на каждом проходе: версия политики от кода не зависит). Кода и хеша в событиях нет. */
    private void applyAccessCode(PolicyEnvelope env) {
        try {
            switch (AccessGuard.applyPolicy(agent.state, env.accessCodePresent, env.accessCode)) {
                case SET: agent.event("access_code_applied", "set", 1); break;
                case CHANGED: agent.event("access_code_applied", "changed", 1); break;
                case REMOVED: agent.event("access_code_applied", "removed", 1); break;
                case INVALID: agent.eventThrottled("access_code_bad_params", "invalid", 3_600_000); break;
                default: break;
            }
        } catch (RuntimeException e) {
            AgentLog.e("access code apply failed", e);
        }
    }

    private Outcome apply(PolicyEnvelope env, String envelopeJson) {
        SafeModeGuard g = agent.guard;
        PolicyEnvelope current = agent.policies.good();
        if (!g.isSafe() && env.version.equals(agent.state.get("applied_version")) && current != null) {
            // та же версия, что уже применена: только пересчёт (меры могли истечь), без повторных событий
            try {
                enforcer.reconcile(agent.engine.plan(env.measures, env.serverTimeMs));
                return Outcome.APPLIED;
            } catch (Exception e) {
                AgentLog.e("reconcile of unchanged policy failed", e);
                agent.eventThrottled("policy_apply_failed", reasonOf(e), 3_600_000);
                return Outcome.FAILED;
            }
        }
        if (g.beginApply(env.version) == SafeModeGuard.Verdict.SKIP) {
            agent.eventThrottled("policy_apply_failed", "skipped_in_safe_mode", 3_600_000);
            return Outcome.SKIPPED_SAFE_MODE;
        }
        try {
            EnforcementPlan plan = agent.engine.plan(env.measures, env.serverTimeMs);
            Enforcer.Report rep = enforcer.reconcile(plan);
            if (rep.notOwner) agent.eventThrottled("enforcement_degraded", "not_device_owner", 3_600_000);
            if (!rep.failedPackages.isEmpty()) agent.eventThrottled("enforcement_degraded", "package_suspend_refused", 3_600_000);
            agent.policies.promote(envelopeJson, env);
            agent.state.put("applied_version", env.version);
            boolean leftSafe = g.applySucceeded(env.version);
            agent.event("policy_applied", env.skipped > 0 ? "some_measures_unknown" : null, 1);
            if (leftSafe) agent.event("safe_mode_exited", null, 1);
            return Outcome.APPLIED;
        } catch (Exception e) {
            AgentLog.e("policy apply failed", e);
            SafeModeGuard.Verdict verdict = g.applyFailed(env.version, System.currentTimeMillis());
            agent.event("policy_apply_failed", reasonOf(e), 1);
            rollback(current);
            if (verdict == SafeModeGuard.Verdict.ENTER_SAFE) {
                agent.event("safe_mode_entered", reasonOf(e), 1);
                agent.tamper("safe_mode", "policy_apply_failed_" + SafeModeGuard.LIMIT + "_times");
            }
            return Outcome.FAILED;
        }
    }

    /** Откат к последней рабочей политике после сбоя (или вход в безопасный режим). Сам не должен падать наружу. */
    private void rollback(PolicyEnvelope lastGood) {
        try {
            long now = agent.serverNow();
            EnforcementPlan plan = lastGood == null ? EnforcementPlan.empty()
                    : agent.engine.plan(lastGood.measures, now > 0 ? now : lastGood.serverTimeMs);
            enforcer.reconcile(plan);
        } catch (Exception e) {
            AgentLog.e("rollback failed", e);
        }
    }

    private void onRevoked() {
        agent.markRevoked();   // markRevoked забывает и код доступа: отвязанный телефон приложение не запирает
        try {
            enforcer.reconcile(EnforcementPlan.empty());
        } catch (Exception e) {
            AgentLog.e("lift on revoke failed", e);
        }
        try {
            GroupLimitRuntime.get(agent.context).clearPolicy();
            OwnerBaseline.applyGroupLimit(agent);
        } catch (RuntimeException e) {
            AgentLog.e("group limit lift on revoke failed", e);
        }
    }

    static String reasonOf(Exception e) {
        String n = e.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        return n.length() > 40 ? n.substring(0, 40) : n;
    }
}
