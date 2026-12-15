package org.ry007.agent.core;

/**
 * Курсор по времени для журналов звонков и SMS (ADR-017 п. 5). Первая выдача и выдача после долгого перерыва — только последние
 * 24 часа. Курсор — наибольшее {@code DATE} из уже отданных строк (а не «сейчас»): звонок, который ещё идёт, попадает в журнал
 * в конце с датой начала, и курсор «сейчас» его бы потерял. Время здесь — часы телефона (так хранит журнал); к серверному
 * времени события приводятся сдвигом при сборке.
 */
public final class CommsCursor {
    public static final long EVERY_MS = 15 * 60_000L;
    public static final long MAX_BACK_MS = 24 * 3600_000L;

    private CommsCursor() {}

    /** Пора ли проходить: прошлого прохода не было, часы ушли назад или прошло не меньше периода. */
    public static boolean due(long lastPassMs, long nowMs) {
        return lastPassMs <= 0 || nowMs < lastPassMs || nowMs - lastPassMs >= EVERY_MS;
    }

    /** Строки с {@code DATE} строго больше этого значения. Негодный курсор (0, из будущего, старше суток) — сутки назад. */
    public static long since(long cursorMs, long nowMs) {
        long floor = nowMs - MAX_BACK_MS;
        if (cursorMs <= 0 || cursorMs > nowMs) return floor;
        return Math.max(cursorMs, floor);
    }

    /** Новый курсор после прохода: наибольшая отданная дата (или прежний курсор, если строк не было). */
    public static long next(long cursorMs, long maxSeenMs, long nowMs) {
        return Math.max(cursorMs > nowMs ? 0 : cursorMs, maxSeenMs);
    }
}
