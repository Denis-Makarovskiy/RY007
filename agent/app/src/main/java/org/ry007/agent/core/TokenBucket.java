package org.ry007.agent.core;

/**
 * Ограничитель скорости (режим bandwidth): «ведро» с жетонами-байтами. {@link #reserve} не отбрасывает, а говорит, сколько
 * ждать, чтобы средняя скорость не превысила заданную. Пока не используется Android-слоем: нужен пересылатель трафика
 * (ADR-006, «что осталось»). Время передаёт вызывающий (монотонные мс), поэтому проверяется без часов.
 */
public final class TokenBucket {
    private final double bytesPerMs;
    private final double burst;
    private double tokens;
    private long lastMs;
    private boolean started;

    public TokenBucket(long bytesPerSecond, long burstBytes) {
        if (bytesPerSecond < 1 || burstBytes < 1) throw new IllegalArgumentException();
        this.bytesPerMs = bytesPerSecond / 1000.0;
        this.burst = burstBytes;
        this.tokens = burstBytes;
    }

    /** Ведро для скорости в кбит/с из меры: порция вперёд — около полусекунды, не меньше двух пакетов. */
    public static TokenBucket ofKbps(int kbps) {
        long rate = kbps * 125L;   // кбит/с -> байт/с
        return new TokenBucket(rate, Math.max(3000, rate / 2));
    }

    /** Занять {@code bytes}; вернуть, через сколько мс их можно отправить (0 — сразу). */
    public synchronized long reserve(long nowMs, long bytes) {
        if (!started) {
            started = true;
            lastMs = nowMs;
        }
        long elapsed = Math.max(0, nowMs - lastMs);
        lastMs = Math.max(lastMs, nowMs);
        tokens = Math.min(burst, tokens + elapsed * bytesPerMs);
        tokens -= bytes;
        if (tokens >= 0) return 0;
        return (long) Math.ceil(-tokens / bytesPerMs);
    }
}
