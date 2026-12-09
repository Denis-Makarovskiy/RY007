package org.ry007.agent.core;

/**
 * Каким VPN пользуется телефон: приложением {@code org.ry007.vpn} или запасным локальным VPN агента (ADR-006, ADR-008 п. 1, 5).
 * Android даёт один активный VPN, поэтому путь один. Решение принимается один раз за проход синхронизации по свежему
 * наблюдению ({@link #update}); между проходами {@link #effective} только применяет его к тому, что нужно сейчас
 * (мера истекла, приложение удалили). Переключение с гистерезисом: на приложение — когда оно установлено, подпись сошлась,
 * конфигурация принята и ядро есть; обратно на локальный — после {@link #BAD_LIMIT} подряд неисправных наблюдений, а новая
 * попытка не раньше чем через {@link #RETRY_MS}. Так нет «мигания» между двумя VPN.
 * Времена здесь — только для темпа повторов, на меры они не влияют.
 */
public final class VpnRoute {
    public enum Route { NONE, LOCAL, APP }

    public static final int BAD_LIMIT = 2;
    public static final long RETRY_MS = 30 * 60_000L;
    static final String K_ROUTE = "vpn_route";
    static final String K_BAD = "vpn_bad_streak";
    static final String K_RETRY_AT = "vpn_retry_at_ms";

    private VpnRoute() {}

    /** Что известно в момент решения. */
    public static final class Input {
        /** Нужен ли вообще какой-либо VPN: есть меры сайтов/замедления или у конфигурации есть туннель. */
        public boolean needAny;
        /** Умеет ли запасной локальный VPN выполнить хоть одну из мер (блок сайта, окна). */
        public boolean needLocal;
        public boolean installed;
        /** Подпись пакета VPN сошлась с закреплённой в сборке. */
        public boolean trusted;
        /** Последняя передача конфигурации приложению VPN прошла ({@code applyConfig == ok}). */
        public boolean configApplied;
        public VpnStatus status = VpnStatus.unknown();
    }

    /** Сохранённое решение; нет записи — прежнее поведение (локальный VPN). */
    public static Route stored(KeyValueStore s) {
        String v = s.get(K_ROUTE);
        if ("APP".equals(v)) return Route.APP;
        if ("NONE".equals(v)) return Route.NONE;
        return Route.LOCAL;
    }

    /** Применить сохранённое решение к тому, что нужно в данный момент. Идемпотентно, ничего не пишет. */
    public static Route effective(KeyValueStore s, boolean needAny, boolean needLocal, boolean appInstalledAndTrusted) {
        if (!needAny) return Route.NONE;
        if (appInstalledAndTrusted && stored(s) == Route.APP) return Route.APP;
        return needLocal ? Route.LOCAL : Route.NONE;
    }

    /** Новое наблюдение. Возвращает решение и сохраняет его. */
    public static Route update(KeyValueStore s, Input in, long nowMs) {
        Route fallback = in.needLocal ? Route.LOCAL : Route.NONE;
        if (!in.needAny) return save(s, Route.NONE, 0);
        if (!in.installed || !in.trusted) return save(s, fallback, 0);
        Route prev = stored(s);
        boolean usable = in.configApplied && !in.status.broken();
        if (prev == Route.APP) {
            if (usable && in.status.healthy()) return save(s, Route.APP, 0);
            long bad = s.getLong(K_BAD, 0) + 1;
            if (usable && bad < BAD_LIMIT) return save(s, Route.APP, bad);
            s.putLong(K_RETRY_AT, nowMs + RETRY_MS);
            return save(s, fallback, 0);
        }
        long retryAt = s.getLong(K_RETRY_AT, 0);
        boolean waiting = retryAt > 0 && nowMs < retryAt && nowMs > retryAt - 2 * RETRY_MS;   // часы ушли назад — не ждём вечно
        if (usable && !waiting) {
            s.remove(K_RETRY_AT);
            return save(s, Route.APP, 0);
        }
        return save(s, fallback, 0);
    }

    private static Route save(KeyValueStore s, Route r, long bad) {
        if (!r.name().equals(s.get(K_ROUTE))) s.put(K_ROUTE, r.name());
        if (bad == 0) {
            if (s.get(K_BAD) != null) s.remove(K_BAD);
        } else {
            s.putLong(K_BAD, bad);
        }
        return r;
    }
}
