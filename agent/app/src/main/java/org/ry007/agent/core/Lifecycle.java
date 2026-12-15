package org.ry007.agent.core;

/** Решения для событий lifecycle (ADR-017 п. 4). Чистая логика без android.*. */
public final class Lifecycle {
    private Lifecycle() {}

    public static final String K_BOOT_ID = "lc_boot_id";
    public static final String K_VERSION_CODE = "lc_version_code";
    public static final String K_ALIVE_MS = "lc_alive_ms";
    public static final String K_LAST_PREFIX = "lc_last_";
    /** Сетевые события и разряд батареи не чаще раза в 5 минут (по виду). */
    public static final long NET_MIN_GAP_MS = 5 * 60_000L;
    /** Повтор того же вида в пределах этого окна — тот же приём (манифестный и динамический приёмник оба сработали). */
    public static final long DUP_WINDOW_MS = 10_000L;
    /** Порог ACTION_BATTERY_LOW у большинства сборок Android. */
    public static final int BATTERY_LOW_PERCENT = 15;

    /** @return boot | update | restart, либо null, если это первый запуск (сравнивать не с чем: событие не посылаем). */
    public static String startReason(String prevBootId, String curBootId, long prevVersionCode, long curVersionCode) {
        if (prevBootId == null && prevVersionCode <= 0) return null;
        if (prevBootId == null || !prevBootId.equals(curBootId)) return "boot";
        if (prevVersionCode > 0 && prevVersionCode != curVersionCode) return "update";
        return "restart";
    }

    /** Можно ли послать событие такого вида сейчас: не чаще {@code minGapMs} от прошлого (часы откатились — можно). */
    public static boolean allow(long lastMs, long nowMs, long minGapMs) {
        return lastMs <= 0 || nowMs < lastMs || nowMs - lastMs >= minGapMs;
    }

    /** Проход: пора ли сказать battery_low (ACTION_BATTERY_LOW не пришёл, а заряд низкий). {@code alreadySent}: уже сказали при этом разряде. */
    public static boolean batteryLowNow(int percent, boolean charging, boolean alreadySent) {
        return !alreadySent && !charging && percent >= 0 && percent <= BATTERY_LOW_PERCENT;
    }

    /** Метка «уже сказали» сбрасывается, когда заряд поднялся над порогом или пошла зарядка. */
    public static boolean batteryLowRearm(int percent, boolean charging) {
        return charging || percent > BATTERY_LOW_PERCENT + 5;
    }
}
