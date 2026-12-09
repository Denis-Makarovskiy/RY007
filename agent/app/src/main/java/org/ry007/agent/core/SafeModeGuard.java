package org.ry007.agent.core;

/**
 * Безопасный режим при сбоях применения политики (по мотивам ADR-017 Pipidaster, упрощённо). Если применение политики
 * падает {@link #LIMIT} раз подряд (исключение при применении или смерть процесса посреди применения), агент возвращается к
 * последней рабочей политике и сообщает об этом. В безопасном режиме версия, из-за которой вошли, не применяется; любая другая
 * версия пробуется, и первая удачная выводит из режима. Состояние хранится в {@link KeyValueStore} (запись синхронная).
 */
public final class SafeModeGuard {
    public static final int LIMIT = 3;

    static final String K_STREAK = "sm_streak";
    static final String K_APPLYING = "sm_applying";
    static final String K_SAFE = "sm_safe";
    static final String K_BAD_VERSION = "sm_bad_version";
    static final String K_SINCE = "sm_since";
    static final String K_LAST_GOOD = "sm_last_good";

    public enum Verdict {
        /** Продолжаем как обычно. */ OK,
        /** Только что вошли в безопасный режим: откатиться на последнюю рабочую политику. */ ENTER_SAFE,
        /** Уже в безопасном режиме, версия известно плохая: не применять. */ SKIP
    }

    private final KeyValueStore kv;
    private final int limit;

    public SafeModeGuard(KeyValueStore kv) {
        this(kv, LIMIT);
    }

    public SafeModeGuard(KeyValueStore kv, int limit) {
        this.kv = kv;
        this.limit = limit;
    }

    public synchronized boolean isSafe() { return "1".equals(kv.get(K_SAFE)); }
    public synchronized int streak() { return (int) kv.getLong(K_STREAK, 0); }
    public synchronized String badVersion() { return kv.get(K_BAD_VERSION); }
    public synchronized String lastGoodVersion() { return kv.get(K_LAST_GOOD); }
    public synchronized long safeSinceMs() { return kv.getLong(K_SINCE, 0); }

    /**
     * Вызывать при старте процесса: если прошлое применение не закончилось (процесс умер), это сбой той версии.
     * @return ENTER_SAFE, если из-за этого вошли в безопасный режим
     */
    public synchronized Verdict recoverAfterCrash(long nowMs) {
        String v = kv.get(K_APPLYING);
        if (v == null) return Verdict.OK;
        kv.remove(K_APPLYING);
        return registerFailure(v, nowMs);
    }

    /** Перед применением версии. SKIP — применять не надо. */
    public synchronized Verdict beginApply(String version) {
        if (isSafe() && version.equals(kv.get(K_BAD_VERSION))) return Verdict.SKIP;
        kv.put(K_APPLYING, version);
        return Verdict.OK;
    }

    /** Применение завершилось успешно. @return true, если этим вышли из безопасного режима */
    public synchronized boolean applySucceeded(String version) {
        kv.remove(K_APPLYING);
        kv.put(K_STREAK, "0");
        kv.put(K_LAST_GOOD, version);
        if (!isSafe()) return false;
        kv.remove(K_SAFE);
        kv.remove(K_BAD_VERSION);
        kv.remove(K_SINCE);
        return true;
    }

    /** Применение упало с исключением. */
    public synchronized Verdict applyFailed(String version, long nowMs) {
        kv.remove(K_APPLYING);
        return registerFailure(version, nowMs);
    }

    private Verdict registerFailure(String version, long nowMs) {
        long streak = kv.getLong(K_STREAK, 0) + 1;
        kv.putLong(K_STREAK, streak);
        if (isSafe()) {   // уже в безопасном режиме: пробная версия не удалась, остаёмся на последней рабочей
            kv.put(K_BAD_VERSION, version);
            return Verdict.SKIP;
        }
        if (streak < limit) return Verdict.OK;
        kv.put(K_SAFE, "1");
        kv.put(K_BAD_VERSION, version);
        kv.putLong(K_SINCE, nowMs);
        return Verdict.ENTER_SAFE;
    }
}
