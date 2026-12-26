package org.ry007.agent.core;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Сколько каждое приложение было на переднем плане в [dayStart, now] по потоку UsageEvents (ADR-023). Сеансы собирает
 * {@link SessionsFromEvents}; здесь к закрытым добавляется открытый сейчас, а сеанс через полночь обрезается по полуночи. События надо
 * брать с запасом {@link #LOOKBACK_MS} до начала суток. Все времена — по часам телефона (как у событий).
 */
public final class GroupUsage {
    /** Дольше сеанс не бывает ({@link SessionsFromEvents#MAX_SESSION_MS}): больший запас ничего не даст. */
    public static final long LOOKBACK_MS = SessionsFromEvents.MAX_SESSION_MS;

    private final long dayStartMs;
    private final SessionsFromEvents sessions = new SessionsFromEvents();
    private final Map<String, Long> ms = new HashMap<>();
    private String foreground = "";

    public GroupUsage(long dayStartMs) {
        this.dayStartMs = dayStartMs;
    }

    /** События по порядку времени. */
    public void add(int type, String pkg, long ts) {
        sessions.add(type, pkg, ts);
    }

    /** Подвести итог на момент {@code nowMs}; вызывается один раз. */
    public void finish(long nowMs) {
        sessions.finish(nowMs);
        List<SessionsFromEvents.Session> done = sessions.takeSessions();
        for (SessionsFromEvents.Session s : done) count(s.pkg, s.startMs, Math.min(s.endMs, nowMs));
        String open = sessions.openPackage();
        if (open != null) {
            long paused = sessions.openPausedAt();
            long end = paused > 0 ? paused : nowMs;
            count(open, sessions.openSince(), Math.min(Math.min(end, nowMs), sessions.openSince() + SessionsFromEvents.MAX_SESSION_MS));
            if (paused == 0) foreground = open;
        }
    }

    private void count(String pkg, long start, long end) {
        long from = Math.max(start, dayStartMs);
        if (end > from) ms.merge(pkg, end - from, Long::sum);
    }

    /** Приложение, открытое прямо сейчас, или пустая строка. */
    public String foreground() { return foreground; }

    /** Миллисекунды по пакетам за сутки (все приложения; отбор по группе делает вызывающий). */
    public Map<String, Long> millis() { return ms; }
}
