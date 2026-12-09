package org.ry007.agent.core;

/**
 * Как долго приложение VPN неисправно, пока оно нужно (флажок «VPN лежит больше 15 минут» на сервере). Считает по серверному
 * времени агента (якорь + монотонные часы), не по часам телефона. Нет серверного времени — «неизвестно» (-1), а не ноль.
 */
public final class VpnHealthTracker {
    static final String K_SINCE = "vpn_bad_since_ms";
    private final KeyValueStore store;

    public VpnHealthTracker(KeyValueStore store) {
        this.store = store;
    }

    /** @param down приложение VPN установлено, нужно и не работает; @param serverNowMs серверное «сейчас», 0 — неизвестно */
    public void observe(boolean down, long serverNowMs) {
        if (!down) {
            if (store.get(K_SINCE) != null) store.remove(K_SINCE);
            return;
        }
        if (store.getLong(K_SINCE, 0) == 0) store.put(K_SINCE, serverNowMs > 0 ? Long.toString(serverNowMs) : "0");   // 0 — неисправно, начало неизвестно
    }

    /** Секунд подряд в неисправном состоянии; 0 — не неисправно; -1 — неисправно, но сколько, неизвестно. */
    public long downSeconds(long serverNowMs) {
        long since = store.getLong(K_SINCE, 0);
        if (since == 0) return store.get(K_SINCE) == null ? 0 : -1;
        if (serverNowMs <= 0 || serverNowMs < since) return -1;
        return (serverNowMs - since) / 1000;
    }
}
