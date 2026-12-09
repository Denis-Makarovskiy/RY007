package org.ry007.agent.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Что агенту надо сделать на телефоне сейчас. Чистые данные: Android-часть только выполняет. */
public final class EnforcementPlan {
    /** Экран перед запуском приложения: предупреждение (waitSeconds=0) или пауза. */
    public static final class Gate {
        public final String measureId;
        public final boolean pause;
        public final int waitSeconds;
        public final String reason;

        Gate(String measureId, boolean pause, int waitSeconds, String reason) {
            this.measureId = measureId;
            this.pause = pause;
            this.waitSeconds = waitSeconds;
            this.reason = reason;
        }
    }

    /** Блок приложения: причина для экрана «приложение приостановлено». */
    public final Map<String, Measure> suspend;
    public final Set<String> refusedProtected;
    public final Measure blockDevice;
    public final Map<String, Gate> gates;
    /** block_site и app_slowdown: приняты, но применять нечем до VPN-модуля (шаг 1б-2). */
    public final List<Measure> deferred;
    /** Ближайшее истечение среди действующих мер, серверное мс; -1 если мер нет. */
    public final long nextExpiryMs;
    public final int skipped;

    EnforcementPlan(Map<String, Measure> suspend, Set<String> refused, Measure blockDevice, Map<String, Gate> gates,
                    List<Measure> deferred, long nextExpiryMs, int skipped) {
        this.suspend = Collections.unmodifiableMap(suspend);
        this.refusedProtected = Collections.unmodifiableSet(refused);
        this.blockDevice = blockDevice;
        this.gates = Collections.unmodifiableMap(gates);
        this.deferred = Collections.unmodifiableList(deferred);
        this.nextExpiryMs = nextExpiryMs;
        this.skipped = skipped;
    }

    public static EnforcementPlan empty() {
        return new EnforcementPlan(new TreeMap<String, Measure>(), new TreeSet<String>(), null,
                new TreeMap<String, Gate>(), new ArrayList<Measure>(), -1, 0);
    }

    public boolean isEmpty() {
        return suspend.isEmpty() && blockDevice == null && gates.isEmpty() && deferred.isEmpty();
    }

    /** Приложения, которые надо приостановить сверх уже приостановленных нами. */
    public Set<String> toSuspend(Set<String> alreadySuspendedByUs) {
        Set<String> r = new TreeSet<>(suspend.keySet());
        r.removeAll(alreadySuspendedByUs);
        return r;
    }

    /** Приостановленные нами приложения, которые пора вернуть (мера истекла, отменена или цель стала защищённой). */
    public Set<String> toUnsuspend(Set<String> alreadySuspendedByUs) {
        Set<String> r = new TreeSet<>(alreadySuspendedByUs);
        r.removeAll(suspend.keySet());
        return r;
    }
}
