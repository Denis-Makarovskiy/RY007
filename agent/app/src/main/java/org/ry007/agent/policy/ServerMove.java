package org.ry007.agent.policy;

import org.json.JSONException;
import org.json.JSONObject;
import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.KeyRotation;
import org.ry007.agent.core.ServerFailover;
import org.ry007.agent.net.ApiClient;
import org.ry007.agent.pairing.Credentials;

/**
 * Переключение на другой адрес сервера из подписанного списка (ADR-009). Решение принимает {@link ServerFailover}; здесь сеть и
 * сохранение привязки. Кандидат должен отдать на {@code GET /v1/public-key} тот же публичный ключ, что закреплён (или запомненный
 * преемник). Любая неудача — событие server_move_failed с причиной (не чаще раза в час) и прежний адрес.
 */
final class ServerMove {
    private static final long THROTTLE_MS = 3_600_000;

    private ServerMove() {}

    static void tryMove(Agent agent, Credentials cr) {
        try {
            move(agent, cr);
        } catch (RuntimeException e) {
            AgentLog.e("server move", e);
            agent.eventThrottled("server_move_failed", "exception", THROTTLE_MS);
        }
    }

    private static void move(Agent agent, Credentials cr) {
        if (agent.revoked()) return;
        long now = System.currentTimeMillis();   // только для интервалов проверки; время мер берётся у сервера
        ServerFailover.Plan plan = ServerFailover.next(agent.state, cr.serverUrl, now);
        if (plan == null) return;
        ServerFailover.markProbe(agent.state, now);
        ApiClient.Response pk = new ApiClient(plan.url, agent.versionName()).get("/v1/public-key", null);
        if (!pk.ok()) {
            agent.eventThrottled("server_move_failed", "probe_" + pk.reason(), THROTTLE_MS);
            return;
        }
        String candidateKey;
        try {
            JSONObject o = new JSONObject(pk.body);
            candidateKey = "Ed25519".equals(o.optString("algorithm")) ? o.getString("public_key") : null;
        } catch (JSONException e) {
            candidateKey = null;
        }
        KeyRotation.Key succ = KeyRotation.successor(agent.state);
        if (candidateKey == null || !ServerFailover.keyMatches(candidateKey, cr.publicKeyB64u, succ == null ? null : succ.publicKeyB64u)) {
            agent.eventThrottled("server_move_failed", "key_mismatch", THROTTLE_MS);
            return;
        }
        try {
            agent.saveCredentials(cr.withServer(plan.url));
        } catch (Exception e) {
            AgentLog.e("server move: save failed", e);
            agent.eventThrottled("server_move_failed", "storage", THROTTLE_MS);
            return;
        }
        agent.state.put("server_url", plan.url);
        ServerFailover.switched(agent.state, cr.serverUrl, plan.url);
        agent.event("server_moved", plan.eventReason(), 1);
        AgentLog.i("server moved: " + plan.eventReason());
    }
}
