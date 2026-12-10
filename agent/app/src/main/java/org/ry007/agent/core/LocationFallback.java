package org.ry007.agent.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Запасные источники геолокации (ADR-015): внутри здания GPS молчит, а сеть и «объединённый» провайдер находят точку.
 * Чистая логика без android.*: какие источники пробовать, в каком порядке и сколько ждать, и можно ли взять последнюю известную точку.
 */
public final class LocationFallback {
    public static final String FUSED = "fused";
    public static final String NETWORK = "network";
    public static final String GPS = "gps";
    public static final String LAST = "last";   // метка источника для события location_fix, когда взяли последнюю известную точку

    public static final int FUSED_TIMEOUT_S = 20;
    public static final int NETWORK_TIMEOUT_S = 15;
    public static final int GPS_TIMEOUT_S = 20;
    /** Нижняя граница возраста последней точки, минуты: чаще раза в 15 минут проход синхронизации не идёт. */
    public static final int MIN_LAST_AGE_MIN = 15;

    private LocationFallback() {}

    /** Одна попытка: источник и сколько секунд ждать ответа. */
    public static final class Attempt {
        public final String provider;
        public final int timeoutSeconds;

        Attempt(String provider, int timeoutSeconds) {
            this.provider = provider;
            this.timeoutSeconds = timeoutSeconds;
        }
    }

    /** Порядок: fused, network, gps; только включённые. Пустой список — геолокация выключена. */
    public static List<Attempt> plan(boolean fusedEnabled, boolean networkEnabled, boolean gpsEnabled) {
        List<Attempt> out = new ArrayList<>(3);
        if (fusedEnabled) out.add(new Attempt(FUSED, FUSED_TIMEOUT_S));
        if (networkEnabled) out.add(new Attempt(NETWORK, NETWORK_TIMEOUT_S));
        if (gpsEnabled) out.add(new Attempt(GPS, GPS_TIMEOUT_S));
        return Collections.unmodifiableList(out);
    }

    /** Предельный возраст последней известной точки: не меньше 15 минут и не меньше периода сбора. */
    public static long maxLastAgeMs(int intervalMin) {
        return Math.max(intervalMin, MIN_LAST_AGE_MIN) * 60_000L;
    }

    /**
     * Годится ли последняя известная точка. Возраст — по монотонным часам: nowElapsedNanos (SystemClock.elapsedRealtimeNanos) минус
     * fixElapsedNanos (Location.getElapsedRealtimeNanos). Точка «из будущего» или без времени (0 и меньше) не годится.
     */
    public static boolean acceptLast(long nowElapsedNanos, long fixElapsedNanos, int intervalMin) {
        if (fixElapsedNanos <= 0) return false;
        long ageNanos = nowElapsedNanos - fixElapsedNanos;
        if (ageNanos < 0) return false;
        return ageNanos <= maxLastAgeMs(intervalMin) * 1_000_000L;
    }

    /** Индекс самой свежей точки из времён (elapsedRealtimeNanos) или -1, если список пуст. */
    public static int newestIndex(long[] fixElapsedNanos) {
        int best = -1;
        for (int i = 0; i < fixElapsedNanos.length; i++) {
            if (best < 0 || fixElapsedNanos[i] > fixElapsedNanos[best]) best = i;
        }
        return best;
    }
}
