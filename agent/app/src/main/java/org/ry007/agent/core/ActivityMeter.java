package org.ry007.agent.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.TreeMap;

/**
 * Проверка активности в приложениях цели (ADR-019): минуты-вёдра по приложению. Минута засчитывается, если приложение было на
 * экране и в ней был признак занятий: действие подростка (нажатие, прокрутка, ввод) или изменение экрана по снимкам. Минуты без
 * признаков — «без активности»: не засчитываются, но и не наказываются. Служба спецвозможностей выключена: проверки нет, время на
 * экране засчитывается, режим {@link Mode#UNKNOWN} («неизвестно», а не «всё хорошо»). Чистая логика: время приходит параметрами
 * (серверное мс), ни картинок, ни текста тут нет. Не потокобезопасна по составу: все методы synchronized.
 */
public final class ActivityMeter {
    public enum Screen { CHANGED, UNCHANGED, UNAVAILABLE }

    public enum Mode {
        CHECKED("checked"), TOUCH_ONLY("touch_only"), UNKNOWN("unknown");
        public final String label;
        Mode(String l) { label = l; }
    }

    /** Итог по приложению за день, секунды. */
    public static final class Totals {
        public final int countedS, openS, idleS;
        Totals(int counted, int open) {
            this.countedS = counted;
            this.openS = open;
            this.idleS = Math.max(0, open - counted);
        }
    }

    static final int F_TOUCH = 1, F_CHANGED = 2, F_UNCHANGED = 4, F_UNCHECKED = 8;
    /** Один отрезок «на экране» за раз не длиннее этого: если событие «ушло с экрана» потерялось, хвост не засчитывается. */
    static final long MAX_ACCRUE_MS = 150_000L;
    static final long OPEN_MINUTE_MS = 20_000L;
    public static final int IDLE_WARN_MINUTES = 5;

    private static final class Bucket {
        long fgMs;
        int flags;
        boolean active() { return (flags & (F_TOUCH | F_CHANGED | F_UNCHECKED)) != 0; }
    }

    private final Map<String, TreeMap<Long, Bucket>> perPkg = new HashMap<>();
    private String fgPkg = "";
    private long fgSince;
    private boolean a11y = true;
    private int screenOk, screenUnavailable;

    public synchronized void setAccessibility(boolean on) { a11y = on; }

    /** Какое приложение цели сейчас на экране ("" — никакого из них). Отрезок предыдущего закрывается. */
    public synchronized void setForeground(String pkg, long nowMs) {
        accrueLocked(nowMs);
        fgPkg = pkg == null ? "" : pkg;
        fgSince = nowMs;
    }

    public synchronized String foreground() { return fgPkg; }

    /** Учесть время на экране до nowMs (вызывается раз в минуту и перед чтением итогов). */
    public synchronized void accrue(long nowMs) { accrueLocked(nowMs); }

    private void accrueLocked(long nowMs) {
        if (!fgPkg.isEmpty() && nowMs > fgSince) {
            long from = fgSince, to = Math.min(nowMs, fgSince + MAX_ACCRUE_MS);
            while (from < to) {
                long minute = from / 60_000L;
                long end = Math.min(to, (minute + 1) * 60_000L);
                Bucket b = bucket(fgPkg, minute);
                b.fgMs += end - from;
                if (!a11y) b.flags |= F_UNCHECKED;
                from = end;
            }
        }
        fgSince = nowMs;
    }

    private Bucket bucket(String pkg, long minute) {
        TreeMap<Long, Bucket> m = perPkg.get(pkg);
        if (m == null) perPkg.put(pkg, m = new TreeMap<>());
        Bucket b = m.get(minute);
        if (b == null) m.put(minute, b = new Bucket());
        return b;
    }

    /** Действие подростка в приложении цели (только факт и время, без содержания). */
    public synchronized void onInteraction(String pkg, long nowMs) {
        bucket(pkg, nowMs / 60_000L).flags |= F_TOUCH;
    }

    /** Итог сравнения снимков в приложении цели. */
    public synchronized void onScreen(String pkg, long nowMs, Screen s) {
        Bucket b = bucket(pkg, nowMs / 60_000L);
        if (s == Screen.CHANGED) { b.flags |= F_CHANGED; screenOk++; }
        else if (s == Screen.UNCHANGED) { b.flags |= F_UNCHANGED; screenOk++; }
        else screenUnavailable++;
    }

    public synchronized Totals totals(String pkg, long nowMs) {
        accrueLocked(nowMs);
        TreeMap<Long, Bucket> m = perPkg.get(pkg);
        long open = 0, counted = 0;
        if (m != null) {
            for (Bucket b : m.values()) {
                open += b.fgMs;
                if (b.active()) counted += b.fgMs;
            }
        }
        return new Totals((int) (counted / 1000), (int) (open / 1000));
    }

    /** checked — есть и действия, и снимки; touch_only — снимки недоступны; unknown — служба спецвозможностей выключена. */
    public synchronized Mode mode() {
        if (!a11y) return Mode.UNKNOWN;
        return screenOk > 0 ? Mode.CHECKED : Mode.TOUCH_ONLY;
    }

    public synchronized boolean screenshotsUnavailable() { return a11y && screenOk == 0 && screenUnavailable > 0; }

    /** Сколько последних минут подряд приложение было открыто без признаков занятий (для подсказки в окне цели). */
    public synchronized int idleStreakMinutes(String pkg, long nowMs) {
        accrueLocked(nowMs);
        TreeMap<Long, Bucket> m = perPkg.get(pkg);
        if (m == null) return 0;
        long nowMin = nowMs / 60_000L;
        int n = 0;
        for (long k = nowMin; k > nowMin - 60; k--) {
            Bucket b = m.get(k);
            boolean open = b != null && b.fgMs >= OPEN_MINUTE_MS;
            if (!open) {
                if (k == nowMin) continue;   // текущая минута ещё не набралась
                break;
            }
            if (b.active()) break;
            n++;
        }
        return n;
    }

    public synchronized boolean idleWarning(String pkg, long nowMs) { return idleStreakMinutes(pkg, nowMs) >= IDLE_WARN_MINUTES; }

    // --- сохранение (переживает перезапуск процесса) ------------------------------------------------------------------

    public synchronized String toJson(long nowMs) {
        accrueLocked(nowMs);
        try {
            JSONObject root = new JSONObject().put("ok", screenOk).put("un", screenUnavailable);
            JSONObject pk = new JSONObject();
            for (Map.Entry<String, TreeMap<Long, Bucket>> e : perPkg.entrySet()) {
                JSONObject mm = new JSONObject();
                for (Map.Entry<Long, Bucket> b : e.getValue().entrySet()) {
                    mm.put(Long.toString(b.getKey()), new JSONArray().put(b.getValue().fgMs).put(b.getValue().flags));
                }
                pk.put(e.getKey(), mm);
            }
            return root.put("b", pk).toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Негодный или пустой текст — чистый счётчик (хуже «потерять день», чем упасть). */
    public static ActivityMeter fromJson(String s) {
        ActivityMeter m = new ActivityMeter();
        if (s == null || s.isEmpty()) return m;
        try {
            JSONObject root = new JSONObject(s);
            m.screenOk = root.optInt("ok", 0);
            m.screenUnavailable = root.optInt("un", 0);
            JSONObject pk = root.optJSONObject("b");
            if (pk != null) {
                for (Iterator<String> it = pk.keys(); it.hasNext(); ) {
                    String pkg = it.next();
                    JSONObject mm = pk.getJSONObject(pkg);
                    TreeMap<Long, Bucket> t = new TreeMap<>();
                    for (Iterator<String> ik = mm.keys(); ik.hasNext(); ) {
                        String key = ik.next();
                        JSONArray a = mm.getJSONArray(key);
                        Bucket b = new Bucket();
                        b.fgMs = Math.max(0, a.getLong(0));
                        b.flags = a.getInt(1);
                        t.put(Long.parseLong(key), b);
                    }
                    m.perPkg.put(pkg, t);
                }
            }
        } catch (JSONException | NumberFormatException e) {
            return new ActivityMeter();
        }
        return m;
    }
}
