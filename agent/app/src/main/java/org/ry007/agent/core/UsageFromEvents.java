package org.ry007.agent.core;

import java.util.HashMap;
import java.util.Map;

/**
 * Время на переднем плане по событиям UsageEvents (точнее, чем агрегаты UsageStats, которые считаются дневными корзинами и
 * при повторных запросах дают повторный счёт). Событие «приложение вышло на передний план» открывает отрезок, «ушло», «экран
 * погас» или «выключение» закрывает. Отрезок, открытый на конец окна, засчитывается до конца окна и переносится в следующее.
 */
public final class UsageFromEvents {
    public static final int RESUMED = 1;               // UsageEvents.Event.ACTIVITY_RESUMED
    public static final int PAUSED = 2;                // ACTIVITY_PAUSED
    public static final int SCREEN_INTERACTIVE = 15;
    public static final int SCREEN_NON_INTERACTIVE = 16;
    public static final int SHUTDOWN = 26;             // DEVICE_SHUTDOWN
    private static final long MAX_SEGMENT_MS = 12L * 3600_000;

    public static final class Result {
        public final Map<String, Long> foregroundMs;
        public final String openPkg;     // null, если на конец окна ничего не открыто
        public final long openSinceMs;

        Result(Map<String, Long> m, String openPkg, long openSinceMs) {
            this.foregroundMs = m;
            this.openPkg = openPkg;
            this.openSinceMs = openSinceMs;
        }
    }

    private final Map<String, Long> total = new HashMap<>();
    private String open;
    private long since;

    public UsageFromEvents(String openPkgAtStart, long openSinceMs) {
        this.open = openPkgAtStart;
        this.since = openSinceMs;
    }

    public void add(int type, String pkg, long ts) {
        switch (type) {
            case RESUMED:
                if (pkg == null) return;
                if (open != null && !open.equals(pkg)) close(ts);   // «ушло» потерялось
                if (open == null) {
                    open = pkg;
                    since = ts;
                }
                break;
            case PAUSED:
                if (open != null && open.equals(pkg)) close(ts);
                break;
            case SCREEN_NON_INTERACTIVE:
            case SHUTDOWN:
                if (open != null) close(ts);
                break;
            default:
                break;
        }
    }

    private void close(long ts) {
        long d = Math.max(0, Math.min(ts - since, MAX_SEGMENT_MS));
        if (d > 0) total.merge(open, d, Long::sum);
        open = null;
    }

    public Result finish(long endMs) {
        String carry = open;
        if (open != null) {
            long d = Math.max(0, Math.min(endMs - since, MAX_SEGMENT_MS));
            if (d > 0) total.merge(open, d, Long::sum);
        }
        return new Result(total, carry, endMs);
    }
}
