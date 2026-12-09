package org.ry007.agent.core;

/**
 * Предохранитель VPN: если туннель подряд не поднимается {@link #LIMIT} раза, агент перестаёт его требовать (отключает
 * always-on) и сообщает о сбое, а не оставляет телефон без сети или в вечном перезапуске. Телефон открыт по умолчанию.
 * Следующая попытка — когда политика изменится (вызывающий сбрасывает счётчик через {@link #reset}).
 */
public final class VpnFailGuard {
    public static final int LIMIT = 3;
    private static final String K = "vpn_fail_streak";
    private final KeyValueStore store;

    public VpnFailGuard(KeyValueStore store) {
        this.store = store;
    }

    public void recordFailure() {
        store.putLong(K, store.getLong(K, 0) + 1);
    }

    public void recordSuccess() {
        if (store.get(K) != null) store.remove(K);
    }

    public void reset() {
        recordSuccess();
    }

    /** Сдаёмся: ещё одна попытка поднять туннель не нужна. */
    public boolean giveUp() {
        return store.getLong(K, 0) >= LIMIT;
    }
}
