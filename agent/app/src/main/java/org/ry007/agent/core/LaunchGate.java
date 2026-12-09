package org.ry007.agent.core;

import java.util.HashMap;
import java.util.Map;

/**
 * Решает, показывать ли экран-предупреждение или паузу при запуске приложения. Получает события «приложение вышло на
 * передний план / ушло с него» (время — по часам событий, нужны только разности) и отметки «подросток прошёл экран».
 * Прошедший экран не повторяется, пока приложение на переднем плане и ещё {@link #GRACE_MS} после ухода с него
 * (быстрое переключение между приложениями не должно каждый раз ставить паузу).
 */
public final class LaunchGate {
    public static final long GRACE_MS = 30_000;

    private final String ownPackage;
    private final Map<String, Long> passedLastSeen = new HashMap<>();   // pkg -> когда последний раз видели на переднем плане после прохода
    private String foreground = "";

    public LaunchGate(String ownPackage) {
        this.ownPackage = ownPackage;
    }

    /** @return gate, если надо показать экран для pkg, иначе null */
    public synchronized EnforcementPlan.Gate onForeground(String pkg, long timeMs, Map<String, EnforcementPlan.Gate> gates) {
        if (pkg == null || pkg.isEmpty() || pkg.equals(ownPackage)) return null;   // свой экран (и экран прохода) не считаем запуском
        if (pkg.equals(foreground)) return null;   // повторное событие того же приложения
        foreground = pkg;
        EnforcementPlan.Gate g = gates.get(pkg);
        if (g == null) return null;
        Long last = passedLastSeen.get(pkg);
        if (last != null && timeMs - last <= GRACE_MS) {
            passedLastSeen.put(pkg, timeMs);
            return null;
        }
        passedLastSeen.remove(pkg);
        return g;
    }

    public synchronized void onBackground(String pkg, long timeMs) {
        if (pkg == null) return;
        if (passedLastSeen.containsKey(pkg)) passedLastSeen.put(pkg, timeMs);
        if (pkg.equals(foreground)) foreground = "";
    }

    /** Подросток прошёл экран и открывает приложение. */
    public synchronized void markPassed(String pkg, long timeMs) {
        passedLastSeen.put(pkg, timeMs);
        foreground = pkg;
    }

    /** Сброс (например, экран погас): следующий запуск снова проверяется. */
    public synchronized void reset() {
        foreground = "";
    }
}
