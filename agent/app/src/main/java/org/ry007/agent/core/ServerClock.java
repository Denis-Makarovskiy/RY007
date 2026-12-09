package org.ry007.agent.core;

/**
 * Серверное «сейчас» без доверия к часам телефона. Якорь: серверное время из последней проверенной политики и
 * монотонные часы телефона (elapsedRealtime) в тот же момент. Пока телефон не перезагружался, время = якорь + прошедшее по
 * монотонным часам (стенные часы не читаются вообще). После перезагрузки elapsedRealtime обнулён: оценка = якорь + рост
 * стенных часов с момента якоря, но не меньше якоря (откат стенных часов время не отматывает, меры не «продлеваются»
 * назад и не снимаются раньше срока). RY007-ASSUMPTION: смену часов вперёд после перезагрузки без сети закрывает запрет
 * смены даты и времени (DISALLOW_CONFIG_DATE_TIME) и сигнал time_changed; на живом телефоне проверить.
 */
public final class ServerClock {
    public enum Quality { PRECISE, ESTIMATED, UNKNOWN }

    private final long serverMs;
    private final long elapsedMs;
    private final long wallMs;
    private final String bootId;

    public ServerClock(long serverMs, long elapsedMs, long wallMs, String bootId) {
        this.serverMs = serverMs;
        this.elapsedMs = elapsedMs;
        this.wallMs = wallMs;
        this.bootId = bootId == null ? "" : bootId;
    }

    public static final ServerClock NONE = new ServerClock(0, 0, 0, "");

    public boolean hasAnchor() { return serverMs > 0; }
    public long anchorServerMs() { return serverMs; }
    public long anchorElapsedMs() { return elapsedMs; }
    public long anchorWallMs() { return wallMs; }
    public String anchorBootId() { return bootId; }

    private boolean sameBoot(long elapsedNow, String bootNow) {
        return bootId.equals(bootNow == null ? "" : bootNow) && elapsedNow >= elapsedMs;
    }

    public Quality quality(long elapsedNow, String bootNow) {
        if (!hasAnchor()) return Quality.UNKNOWN;
        return sameBoot(elapsedNow, bootNow) ? Quality.PRECISE : Quality.ESTIMATED;
    }

    /** Серверное время сейчас, мс; 0, если якоря нет (тогда мер быть не должно). */
    public long now(long elapsedNow, long wallNow, String bootNow) {
        if (!hasAnchor()) return 0;
        if (sameBoot(elapsedNow, bootNow)) return serverMs + (elapsedNow - elapsedMs);
        return serverMs + Math.max(0, wallNow - wallMs);
    }
}
