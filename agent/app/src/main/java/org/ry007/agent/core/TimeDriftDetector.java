package org.ry007.agent.core;

/**
 * Замечает смену часов на телефоне: стенные часы ушли от монотонных больше чем на допуск. Только сигнал tamper time_changed;
 * на меры это не влияет (меры считаются по серверному времени, {@link ServerClock}).
 */
public final class TimeDriftDetector {
    public static final long TOLERANCE_MS = 120_000;

    private TimeDriftDetector() {}

    /** @return на сколько миллисекунд часы «прыгнули» (со знаком) или 0, если в допуске / другая загрузка */
    public static long drift(long prevWallMs, long prevElapsedMs, long wallMs, long elapsedMs, boolean sameBoot) {
        if (!sameBoot || prevWallMs <= 0 || elapsedMs < prevElapsedMs) return 0;
        long delta = (wallMs - prevWallMs) - (elapsedMs - prevElapsedMs);
        return Math.abs(delta) > TOLERANCE_MS ? delta : 0;
    }
}
