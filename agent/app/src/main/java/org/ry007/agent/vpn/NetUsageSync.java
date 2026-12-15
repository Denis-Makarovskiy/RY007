package org.ry007.agent.vpn;

import org.json.JSONObject;
import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.CollectPolicy;
import org.ry007.agent.core.NetUsageEvents;

/**
 * Сеть по приложениям (ADR-017 п. 3), один проход после опроса состояния приложения VPN:
 * 1) флаг {@code collect_domains} приложения VPN приводится к политике {@code device.collect.domains} (приложение само
 *    сообщает свой флаг в {@code status}, поэтому переустановка приложения не оставит расхождения);
 * 2) при включённом сборе итоги закрытых часов забираются и ставятся в очередь событием {@code net_usage};
 * 3) рост счётчика переполнения приложения VPN ({@code stats.net_overflow}) — событие {@code vpn_net_overflow}.
 * Сбои: {@code vpn_stats_unavailable} с причиной. Нет данных — «неизвестно», нулевых событий не выдумываем.
 * Блокирующий вызов: только из рабочего потока (как {@link VpnSync}).
 */
final class NetUsageSync {
    static final String K_OVERFLOW_SEEN = "vpn_net_overflow_seen";
    private static final long THROTTLE_MS = 3_600_000L;

    private NetUsageSync() {}

    /** @param statusRaw сырой JSON {@code status} приложения VPN или null, если связи нет. */
    static void run(Agent agent, String statusRaw) {
        try {
            runLocked(agent, statusRaw);
        } catch (RuntimeException e) {
            AgentLog.e("net usage sync", e);
            agent.eventThrottled("vpn_stats_unavailable", "exception", THROTTLE_MS);
        }
    }

    private static void runLocked(Agent agent, String statusRaw) {
        if (statusRaw == null) return;   // связи нет: ничего не знаем, не выдумываем
        JSONObject st;
        try {
            st = new JSONObject(statusRaw);
        } catch (org.json.JSONException e) {
            return;
        }
        boolean want = CollectPolicy.current(agent.state).domains;
        if (st.optBoolean("collect_domains", false) != want) {
            VpnLink.Result r = VpnLink.setCollectDomains(agent.context, want);
            if (!r.ok() || !"ok".equals(r.value)) {
                agent.eventThrottled("vpn_stats_unavailable", "set_flag_" + (r.ok() ? r.value : r.failure), THROTTLE_MS);
                return;
            }
        }
        if (!want) return;
        reportOverflow(agent, st);
        VpnLink.Result r = VpnLink.takeNetUsage(agent.context);
        if (!r.ok()) {
            agent.eventThrottled("vpn_stats_unavailable", r.failure, THROTTLE_MS);
            return;
        }
        NetUsageEvents.Result res = NetUsageEvents.build(r.value);
        if (res.unparsable) {   // код сбоя приложения VPN (core_unavailable, stats_failed) или чужой формат
            agent.eventThrottled("vpn_stats_unavailable", r.value == null ? "empty" : r.value, THROTTLE_MS);
            return;
        }
        for (JSONObject ev : res.events) agent.queue.enqueue(ev);
        if (res.rejected > 0) agent.event("vpn_stats_unavailable", "bad_record", res.rejected);
    }

    private static void reportOverflow(Agent agent, JSONObject st) {
        JSONObject stats = st.optJSONObject("stats");
        if (stats == null || !stats.has("net_overflow")) return;
        long cur = stats.optLong("net_overflow", 0);
        long delta = NetUsageEvents.overflowDelta(agent.state.getLong(K_OVERFLOW_SEEN, 0), cur);
        agent.state.putLong(K_OVERFLOW_SEEN, cur);
        if (delta > 0) agent.event("vpn_net_overflow", "limits", (int) Math.min(delta, 100000));
    }
}
