package org.ry007.agent.signals;

import org.ry007.agent.Agent;
import org.ry007.agent.core.SignalEvents;
import org.ry007.agent.sched.SyncScheduler;

/** Оспаривание меры подростком: сигнал appeal. Не чаще раза в 10 минут на одну меру (защита от потока одинаковых). */
public final class Appeals {
    private static final long MIN_GAP_MS = 10 * 60_000L;

    private Appeals() {}

    /** @return true, если возражение поставлено в очередь; false, если недавно уже было */
    public static boolean send(Agent agent, String measureId, String text) {
        String key = "appeal_" + measureId.replaceAll("[^A-Za-z0-9-]", "");
        long now = System.currentTimeMillis();
        long last = agent.state.getLong(key, 0);
        if (last > 0 && now >= last && now - last < MIN_GAP_MS) return false;
        agent.state.putLong(key, now);
        agent.queue.enqueue(SignalEvents.appeal(agent.eventTime(), measureId, text));
        SyncScheduler.runNow(agent.context);
        return true;
    }
}
