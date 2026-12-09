package org.ry007.agent.signals;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.SignalQueue;
import org.ry007.agent.net.ApiClient;
import org.ry007.agent.pairing.Credentials;

/**
 * Отправка очереди пачками. Пачка заморожена вместе с Idempotency-Key, повтор безопасен. Успехи и сбои считаются в
 * счётчиках (SignalCollector превращает их в события раз в час), чтобы отправка не порождала события о самой себе.
 */
public final class SignalSender {
    private static final int MAX_BATCHES_PER_RUN = 5;
    private static final Object LOCK = new Object();
    private final Agent agent;

    public SignalSender(Agent agent) {
        this.agent = agent;
    }

    /** @return сколько событий отправлено в этом проходе */
    public int flush() {
        synchronized (LOCK) {
            return flushLocked();
        }
    }

    private int flushLocked() {
        Credentials cr = agent.credentials();
        if (cr == null || agent.revoked()) return 0;
        ApiClient api = new ApiClient(cr.serverUrl, agent.versionName());
        int sent = 0;
        for (int i = 0; i < MAX_BATCHES_PER_RUN; i++) {
            SignalQueue.Batch b = agent.queue.nextBatch(System.currentTimeMillis());
            if (b == null) break;
            ApiClient.Response r = api.post("/v1/device/signals", cr.token, b.key, b.body());
            if (r.ok()) {
                agent.queue.ack(b);
                agent.bump("stat_sent", b.size());
                sent += b.size();
                continue;
            }
            if (r.code == 401 && r.body.contains("device_revoked")) {
                agent.markRevoked();
                break;
            }
            failed(r.reason(), b.size());
            if (SignalQueue.isPermanentRejection(r.code)) {
                AgentLog.w("signals batch rejected: " + r.code);
                agent.queue.discard(b);   // иначе очередь встанет навсегда
                continue;
            }
            agent.queue.fail(System.currentTimeMillis(), Math.random());
            break;
        }
        return sent;
    }

    private void failed(String reason, int n) {
        agent.bump("stat_failed", n);
        agent.state.put("stat_failed_reason", reason);
    }
}
