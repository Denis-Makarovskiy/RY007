package org.ry007.agent.core;

import java.util.Map;
import java.util.TreeMap;

/**
 * Счётчики приложения VPN растут с запуска ядра. Для событий нужны приращения с прошлой отправки; если счётчик стал меньше
 * (ядро перезапускалось), приращение — его текущее значение. Только числа, никаких имён.
 */
public final class VpnStatsDelta {
    /** ключ счётчика VPN -> имя события агента (закрытый список сервера). */
    public static final Map<String, String> EVENTS;
    static {
        Map<String, String> m = new TreeMap<>();
        m.put("closed_site", "vpn_closed_site");
        m.put("closed_window", "vpn_closed_window");
        m.put("shaped", "vpn_shaped");
        m.put("device_shaped", "vpn_device_shaped");   // ADR-021: замедление всего интернета; сервер по нему подтверждает «применено»
        m.put("dns_blocked", "vpn_dns_blocked");
        m.put("name_unknown", "vpn_name_unknown");
        m.put("uid_unknown", "vpn_uid_unknown");
        m.put("internal_errors", "vpn_internal_errors");
        EVENTS = java.util.Collections.unmodifiableMap(m);
    }

    private VpnStatsDelta() {}

    /** Приращения (ключ счётчика VPN -> число > 0) и обновление запомненных значений. */
    public static Map<String, Long> take(KeyValueStore s, VpnStatus st) {
        Map<String, Long> out = new TreeMap<>();
        for (String k : EVENTS.keySet()) {
            Long cur = st.stats.get(k);
            if (cur == null) continue;
            long last = s.getLong("vpn_stat_" + k, 0);
            long d = cur >= last ? cur - last : cur;
            s.putLong("vpn_stat_" + k, cur);
            if (d > 0) out.put(k, d);
        }
        return out;
    }
}
