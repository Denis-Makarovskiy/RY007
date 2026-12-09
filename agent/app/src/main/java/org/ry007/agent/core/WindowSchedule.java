package org.ry007.agent.core;

/**
 * «Окна связи»: сеть приложения открыта {@code windowMs} в начале каждого периода {@code periodMs}, остальное время закрыта.
 * Отсчёт от серверного времени, выровненного по эпохе (период кратен минуте): телефонные часы не участвуют, перезагрузка
 * фазу не сдвигает.
 */
public final class WindowSchedule {
    public final long windowMs;
    public final long periodMs;

    public WindowSchedule(long windowMs, long periodMs) {
        if (windowMs < 1 || periodMs <= windowMs) throw new IllegalArgumentException("окно должно быть короче периода");
        this.windowMs = windowMs;
        this.periodMs = periodMs;
    }

    public boolean isOpen(long serverMs) {
        return Math.floorMod(serverMs, periodMs) < windowMs;
    }

    /** Ближайшая смена состояния (открытие или закрытие) строго после serverMs. */
    public long nextEdge(long serverMs) {
        long phase = Math.floorMod(serverMs, periodMs);
        long start = serverMs - phase;
        return phase < windowMs ? start + windowMs : start + periodMs;
    }
}
