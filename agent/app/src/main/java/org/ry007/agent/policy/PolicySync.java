package org.ry007.agent.policy;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.EnforcementPlan;
import org.ry007.agent.core.PolicyEnvelope;
import org.ry007.agent.core.PolicyVerifier;
import org.ry007.agent.core.SafeModeGuard;
import org.ry007.agent.dpc.OwnerBaseline;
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
            agent.eventThrottled("policy_fetch_failed", r.reason(), 3_600_000);
            return Outcome.NETWORK_ERROR;
        }
        PolicyVerifier.Result v = PolicyVerifier.verify(r.body, cr.publicKeyB64u, cr.keyId, cr.deviceId,
                agent.state.getLong("last_policy_server_ms", 0));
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
        agent.anchorClock(env.serverTimeMs);   // время сервера — только из проверенной политики
        agent.state.putLong("last_policy_server_ms", env.serverTimeMs);
        agent.state.putLong("last_policy_at_ms", env.serverTimeMs);
        agent.state.put("last_policy_version", env.version);
        OwnerBaselineReport.report(agent, OwnerBaseline.apply(agent));
        return apply(env, v.envelopeJson);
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
            if (rep.deferred > 0) agent.eventThrottled("measure_deferred", "needs_vpn_module", 6 * 3_600_000L);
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
        agent.markRevoked();
        try {
            enforcer.reconcile(EnforcementPlan.empty());
        } catch (Exception e) {
            AgentLog.e("lift on revoke failed", e);
        }
    }

    static String reasonOf(Exception e) {
        String n = e.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        return n.length() > 40 ? n.substring(0, 40) : n;
    }
}
