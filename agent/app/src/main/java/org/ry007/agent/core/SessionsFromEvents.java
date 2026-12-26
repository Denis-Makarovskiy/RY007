package org.ry007.agent.core;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Сеансы приложений и события экрана из потока UsageEvents (ADR-017 п. 1). Чистая логика без android.*.
 * <ul>
 * <li>Сеанс открывает «приложение вышло на передний план» (ACTIVITY_RESUMED / MOVE_TO_FOREGROUND), закрывает «ушло» другого
 * приложения, погасший экран, выключение. Повторы одного приложения (переход между окнами внутри него) схлопываются: пауза
 * короче {@link #MERGE_GAP_MS} сеанс не рвёт.</li>
 * <li>Сеанс короче {@link #MIN_SECONDS} с не отдаётся. Сеанс, открытый на конец прохода, остаётся открытым и уходит, когда
 * закончится; состояние переносится между проходами через {@link #save()} / {@link #restore(String)}.</li>
 * <li>Экран: on (SCREEN_INTERACTIVE), off (SCREEN_NON_INTERACTIVE), unlock (KEYGUARD_HIDDEN); подряд одинаковые схлопываются.</li>
 * </ul>
 * Границу прохода держит вызывающий (курсор запроса); события старше уже разобранных пропускаются, так что повторное чтение
 * того же окна безвредно.
 */
public final class SessionsFromEvents {
    public static final int RESUMED = 1;               // ACTIVITY_RESUMED = MOVE_TO_FOREGROUND
    public static final int PAUSED = 2;                // ACTIVITY_PAUSED = MOVE_TO_BACKGROUND
    public static final int SCREEN_INTERACTIVE = 15;
    public static final int SCREEN_NON_INTERACTIVE = 16;
    public static final int KEYGUARD_SHOWN = 17;
    public static final int KEYGUARD_HIDDEN = 18;
    public static final int SHUTDOWN = 26;             // DEVICE_SHUTDOWN
    public static final int STARTUP = 27;              // DEVICE_STARTUP

    public static final long MIN_SECONDS = 3;
    public static final long MERGE_GAP_MS = 3000;
    /** Дольше сеанс не бывает: потерянное «ушло» не должно дать сутки экранного времени. */
    public static final long MAX_SESSION_MS = 12L * 3600_000;

    public static final class Session {
        public final String pkg;
        public final long startMs, endMs;

        Session(String pkg, long startMs, long endMs) {
            this.pkg = pkg;
            this.startMs = startMs;
            this.endMs = endMs;
        }

        public int seconds() {
            return (int) ((endMs - startMs) / 1000);
        }
    }

    public static final class Screen {
        public final String kind;   // on | off | unlock
        public final long atMs;

        Screen(String kind, long atMs) {
            this.kind = kind;
            this.atMs = atMs;
        }
    }

    private String open;          // пакет открытого сеанса или null
    private long since;
    private long pausedAt;        // >0: приложение ушло с переднего плана в этот момент, сеанс ещё держим (вдруг вернётся сразу)
    private long lastTs;          // время последнего разобранного события
    private String lastScreen = "";
    private final List<Session> done = new ArrayList<>();
    private final List<Screen> screens = new ArrayList<>();

    public SessionsFromEvents() {}

    /** Состояние из прошлого прохода; нет или негодно — чистое. */
    public static SessionsFromEvents restore(String json) {
        SessionsFromEvents s = new SessionsFromEvents();
        if (json == null || json.isEmpty()) return s;
        try {
            JSONObject o = new JSONObject(json);
            String pkg = o.optString("pkg", "");
            long since = o.optLong("since", 0);
            if (!pkg.isEmpty() && since > 0) {
                s.open = pkg;
                s.since = since;
                s.pausedAt = Math.max(0, o.optLong("paused", 0));
            }
            s.lastTs = Math.max(0, o.optLong("last", 0));
            s.lastScreen = o.optString("screen", "");
        } catch (JSONException e) {
            return new SessionsFromEvents();
        }
        return s;
    }

    public String save() {
        try {
            JSONObject o = new JSONObject().put("last", lastTs).put("screen", lastScreen);
            if (open != null) o.put("pkg", open).put("since", since).put("paused", pausedAt);
            return o.toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    public String openPackage() {
        return open;
    }

    /** Начало открытого сеанса (имеет смысл, только когда {@link #openPackage} не null). */
    long openSince() {
        return since;
    }

    /** Когда открытое приложение ушло с переднего плана (сеанс ещё держим); 0 — оно на переднем плане. */
    long openPausedAt() {
        return pausedAt;
    }

    public void add(int type, String pkg, long ts) {
        if (ts <= 0 || ts < lastTs) return;   // старое событие (повторное чтение окна)
        long prevTs = lastTs;
        lastTs = ts;
        switch (type) {
            case RESUMED:
                if (pkg == null || pkg.isEmpty()) return;
                if (open != null && open.equals(pkg)) {
                    if (pausedAt > 0 && ts - pausedAt > MERGE_GAP_MS) {   // вернулись после настоящей паузы
                        emit(open, since, pausedAt);
                        since = ts;
                    }
                    pausedAt = 0;
                } else {
                    if (open != null) emit(open, since, pausedAt > 0 ? pausedAt : ts);   // «ушло» потерялось
                    open = pkg;
                    since = ts;
                    pausedAt = 0;
                }
                break;
            case PAUSED:
                if (open != null && open.equals(pkg) && pausedAt == 0) pausedAt = ts;
                break;
            case SCREEN_NON_INTERACTIVE:
                closeOpen(ts);
                screen("off", ts);
                break;
            case SCREEN_INTERACTIVE:
                screen("on", ts);
                break;
            case KEYGUARD_HIDDEN:
                screen("unlock", ts);
                break;
            case KEYGUARD_SHOWN:
                lastScreen = "locked";   // следующая разблокировка снова считается
                break;
            case SHUTDOWN:
                closeOpen(ts);
                break;
            case STARTUP:
                if (open != null) closeAtLast(prevTs);
                break;
            default:
                break;
        }
    }

    /** Конец прохода: пауза, затянувшаяся дольше {@link #MERGE_GAP_MS}, закрывает сеанс; иначе он остаётся открытым. */
    public void finish(long nowMs) {
        if (open != null && pausedAt > 0 && nowMs - pausedAt > MERGE_GAP_MS) {
            emit(open, since, pausedAt);
            open = null;
            pausedAt = 0;
        }
    }

    public List<Session> takeSessions() {
        List<Session> r = new ArrayList<>(done);
        done.clear();
        return r;
    }

    public List<Screen> takeScreens() {
        List<Screen> r = new ArrayList<>(screens);
        screens.clear();
        return r;
    }

    private void closeOpen(long ts) {
        if (open == null) return;
        emit(open, since, pausedAt > 0 ? pausedAt : ts);
        open = null;
        pausedAt = 0;
    }

    private void closeAtLast(long lastEventTs) {
        emit(open, since, pausedAt > 0 ? pausedAt : Math.max(lastEventTs, since));
        open = null;
        pausedAt = 0;
    }

    private void screen(String kind, long ts) {
        if (kind.equals(lastScreen)) return;
        lastScreen = kind;
        screens.add(new Screen(kind, ts));
    }

    private void emit(String pkg, long start, long end) {
        if (end <= start) return;
        long e = Math.min(end, start + MAX_SESSION_MS);
        if ((e - start) / 1000 < MIN_SECONDS) return;
        done.add(new Session(pkg, start, e));
    }
}
