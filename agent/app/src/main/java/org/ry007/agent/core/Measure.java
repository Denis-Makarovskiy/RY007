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

    public Measure(String id, String kind, String targetKind, String target, int waitSeconds, String reason,
                   String createdBy, long expiresAtMs) {
        this.id = id;
        this.kind = kind;
        this.targetKind = targetKind;
        this.target = target;
        this.waitSeconds = waitSeconds;
        this.reason = reason;
        this.createdBy = createdBy;
        this.expiresAtMs = expiresAtMs;
    }

    public boolean activeAt(long serverNowMs) {
        return expiresAtMs > serverNowMs;
    }
}
