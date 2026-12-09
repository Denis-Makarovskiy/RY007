package org.ry007.agent.core;

/** Задержка повтора: 30 с, 1, 2, 4 ... до 1 часа. {@code jitter} от 0 до 1 добавляет до 20% (задаёт вызывающий). */
public final class RetryPolicy {
    public static final long BASE_MS = 30_000;
    public static final long MAX_MS = 3_600_000;

    private RetryPolicy() {}

    public static long delayMs(int attempt, double jitter) {
        int a = Math.max(1, Math.min(attempt, 20));
        long d = Math.min(MAX_MS, BASE_MS << Math.min(a - 1, 12));
        return d + (long) (d * 0.2 * Math.max(0, Math.min(1, jitter)));
    }
}
