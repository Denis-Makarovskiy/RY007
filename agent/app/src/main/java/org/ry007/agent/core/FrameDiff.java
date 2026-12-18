package org.ry007.agent.core;

/**
 * Сравнение двух уменьшенных снимков экрана (32×32, оттенки серого, по байту на точку) для проверки активности (ADR-019).
 * Сами снимки в этот класс приходят уже уменьшенными и нигде не хранятся.
 */
public final class FrameDiff {
    public static final int SIDE = 32;
    public static final int SIZE = SIDE * SIDE;
    /**
     * RY007-ASSUMPTION: порог «экран живой» — средняя абсолютная разница яркости больше 3,0 из 255 (около 1,2 %). Подобран по памяти:
     * мигание курсора и часы в строке состояния меньше порога, прокрутка ленты и видео сильно больше. Проверить на живом Redmi
     * (Duolingo, YouTube, статичный экран) и подстроить.
     */
    public static final double CHANGE_THRESHOLD = 3.0;
    /** Чёрный снимок (окно с FLAG_SECURE даёт чёрный экран): средняя яркость не больше этого и нет светлых точек. */
    static final int BLACK_MEAN = 2, BLACK_MAX = 6;

    private FrameDiff() {}

    public static boolean valid(byte[] f) {
        return f != null && f.length == SIZE;
    }

    /** Средняя абсолютная разница яркости; -1, если снимок негоден. */
    public static double meanAbsDiff(byte[] a, byte[] b) {
        if (!valid(a) || !valid(b)) return -1;
        long sum = 0;
        for (int i = 0; i < SIZE; i++) sum += Math.abs((a[i] & 0xff) - (b[i] & 0xff));
        return (double) sum / SIZE;
    }

    /** Снимок почти чёрный целиком: так выглядит защищённое окно (его не видно), а не «экран не менялся». */
    public static boolean looksBlack(byte[] f) {
        if (!valid(f)) return false;
        long sum = 0;
        int max = 0;
        for (byte x : f) {
            int v = x & 0xff;
            sum += v;
            max = Math.max(max, v);
        }
        return sum / SIZE <= BLACK_MEAN && max <= BLACK_MAX;
    }

    /** CHANGED / UNCHANGED, а при негодных или чёрных снимках UNAVAILABLE (проверить нельзя, это не «без изменений»). */
    public static ActivityMeter.Screen compare(byte[] prev, byte[] cur) {
        if (!valid(prev) || !valid(cur) || looksBlack(cur)) return ActivityMeter.Screen.UNAVAILABLE;
        return meanAbsDiff(prev, cur) > CHANGE_THRESHOLD ? ActivityMeter.Screen.CHANGED : ActivityMeter.Screen.UNCHANGED;
    }
}
