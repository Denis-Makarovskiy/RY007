package org.ry007.agent.core;

/** Мера из проверенной политики. Строки target и reason — данные сервера, на экран выводятся как текст. */
public final class Measure {
    public static final String WARN = "warn";
    public static final String PAUSE = "pause_before_launch";
    public static final String SLOWDOWN = "app_slowdown";
    public static final String BLOCK_APP = "block_app";
    public static final String BLOCK_SITE = "block_site";
    public static final String BLOCK_DEVICE = "block_device";

    public final String id;
    public final String kind;
    public final String targetKind;
    public final String target;
    public final int waitSeconds;          // только pause_before_launch
    public final String reason;            // null, если родитель отключил показ причин
    public final String createdBy;
    public final long expiresAtMs;
    /** Только app_slowdown: режим (windows, bandwidth, latency) и его числа; для остальных мер null/0. */
    public final String slowMode;
    public final int windowSeconds;
    public final int periodMinutes;
    public final int kbps;
    public final int delayMs;

    public static final String MODE_WINDOWS = "windows";
    public static final String MODE_BANDWIDTH = "bandwidth";
    public static final String MODE_LATENCY = "latency";

    public Measure(String id, String kind, String targetKind, String target, int waitSeconds, String reason,
                   String createdBy, long expiresAtMs) {
        this(id, kind, targetKind, target, waitSeconds, reason, createdBy, expiresAtMs, null, 0, 0, 0, 0);
    }

    public Measure(String id, String kind, String targetKind, String target, int waitSeconds, String reason,
                   String createdBy, long expiresAtMs, String slowMode, int windowSeconds, int periodMinutes, int kbps,
                   int delayMs) {
        this.id = id;
        this.kind = kind;
        this.targetKind = targetKind;
        this.target = target;
        this.waitSeconds = waitSeconds;
        this.reason = reason;
        this.createdBy = createdBy;
        this.expiresAtMs = expiresAtMs;
        this.slowMode = slowMode;
        this.windowSeconds = windowSeconds;
        this.periodMinutes = periodMinutes;
        this.kbps = kbps;
        this.delayMs = delayMs;
    }

    /** Расписание окон связи для app_slowdown/windows; null для остальных. */
    public WindowSchedule windowSchedule() {
        return MODE_WINDOWS.equals(slowMode) ? new WindowSchedule(windowSeconds * 1000L, periodMinutes * 60_000L) : null;
    }

    public boolean activeAt(long serverNowMs) {
        return expiresAtMs > serverNowMs;
    }
}
