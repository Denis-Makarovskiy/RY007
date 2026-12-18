package org.ry007.agent.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Раздел подписанной политики {@code device.day_goal} (ADR-019): цель дня. Чистая логика без android.*.
 * Раздел негоден (нет обязательного поля, пакет не по шаблону, лишние пункты) — {@link #parse} вернёт null: цели нет, ничего не
 * прикрываем (неизвестное не превращаем в «угаданную» цель). Числа в допустимых пределах зажимаются, а не отвергаются.
 */
public final class DayGoal {
    public static final String KIND_APP = "app_minutes";
    public static final String KIND_MANUAL = "manual";
    public static final int MAX_ITEMS = 10, MAX_ALLOWED = 30, MAX_TITLE = 80;
    public static final int GRACE_DEFAULT = 5, GRACE_MIN = 1, GRACE_MAX = 30;
    public static final int MINUTES_MIN = 1, MINUTES_MAX = 600;

    /** Пункт цели. Для manual {@code pkg} пуст, {@code minutes} 0; {@code done} — отметка родителя (приходит в политике). */
    public static final class Item {
        public final String id, kind, title, pkg;
        public final int minutes;
        public final boolean done;

        Item(String id, String kind, String title, String pkg, int minutes, boolean done) {
            this.id = id;
            this.kind = kind;
            this.title = title;
            this.pkg = pkg;
            this.minutes = minutes;
            this.done = done;
        }

        public boolean isApp() { return KIND_APP.equals(kind); }
    }

    /** Параметры пазла: прогрессия числа частей (см. {@link PuzzleProgression}). */
    public static final class Puzzle {
        public static final String ARITHMETIC = "arithmetic";
        public static final String GEOMETRIC = "geometric";
        public final String progression;
        public final int start, step, max;
        public final double ratio;

        public Puzzle(String progression, int start, int step, double ratio, int max) {
            this.progression = progression;
            this.start = start;
            this.step = step;
            this.ratio = ratio;
            this.max = max;
        }

        public static Puzzle defaults() { return new Puzzle(ARITHMETIC, 4, 2, 1.5, 64); }
    }

    public final String id, rev, day, title;
    public final long dayStartMs, dayEndMs;
    public final int graceMinutes;
    public final List<Item> items;
    public final Set<String> allowed;
    public final Puzzle puzzle;
    public final boolean serverDone;

    DayGoal(String id, String rev, String day, long dayStartMs, long dayEndMs, String title, int graceMinutes, List<Item> items,
            Set<String> allowed, Puzzle puzzle, boolean serverDone) {
        this.id = id;
        this.rev = rev;
        this.day = day;
        this.dayStartMs = dayStartMs;
        this.dayEndMs = dayEndMs;
        this.title = title;
        this.graceMinutes = graceMinutes;
        this.items = Collections.unmodifiableList(items);
        this.allowed = Collections.unmodifiableSet(allowed);
        this.puzzle = puzzle;
        this.serverDone = serverDone;
    }

    /** Ключ дня для состояния: перезагрузка не меняет его, новый день или новая цель меняют. */
    public String dayKey() { return id + "|" + day; }

    /** Серверное «сейчас» внутри суток цели. 0 и меньше (часов нет) — «неизвестно», не «в сутках». */
    public boolean activeAt(long serverNowMs) {
        return serverNowMs > 0 && serverNowMs >= dayStartMs && serverNowMs < dayEndMs;
    }

    /** Приложения пунктов {@code app_minutes}. */
    public Set<String> goalPackages() {
        Set<String> s = new LinkedHashSet<>();
        for (Item i : items) if (i.isApp()) s.add(i.pkg);
        return s;
    }

    private static String str(JSONObject o, String k, int max) {
        Object v = o.opt(k);
        if (!(v instanceof String)) return null;
        String s = ((String) v).replaceAll("[\\x00-\\x1f\\x7f]", " ").trim();
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    private static Integer intOf(Object v) {
        if (v instanceof Integer || v instanceof Long) return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, ((Number) v).longValue()));
        return null;
    }

    /** @return разобранная цель или null (раздела нет, не объект или негоден) */
    public static DayGoal parse(JSONObject o) {
        if (o == null) return null;
        try {
            String id = str(o, "id", 64), rev = str(o, "rev", 64), day = str(o, "day", 10), title = str(o, "title", MAX_TITLE);
            if (id == null || id.isEmpty() || rev == null || day == null || !day.matches("^\\d{4}-\\d{2}-\\d{2}$") || title == null || title.isEmpty()) return null;
            Object ds = o.opt("day_start"), de = o.opt("day_end");
            if (!(ds instanceof String) || !(de instanceof String)) return null;
            long start = Iso.parseMs((String) ds), end = Iso.parseMs((String) de);
            if (start == Long.MIN_VALUE || end == Long.MIN_VALUE || end <= start) return null;
            int grace = GRACE_DEFAULT;
            if (o.has("grace_minutes")) {
                Integer g = intOf(o.opt("grace_minutes"));
                if (g == null) return null;
                grace = clamp(g, GRACE_MIN, GRACE_MAX);
            }
            JSONArray arr = o.optJSONArray("items");
            if (arr == null || arr.length() < 1 || arr.length() > MAX_ITEMS) return null;
            List<Item> items = new ArrayList<>();
            Set<String> ids = new LinkedHashSet<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it == null) return null;
                String iid = str(it, "id", 64), kind = str(it, "kind", 20), ititle = str(it, "title", MAX_TITLE);
                if (iid == null || !iid.matches("^[a-z0-9_]{1,16}$") || kind == null || ititle == null || ititle.isEmpty() || !ids.add(iid)) return null;
                if (KIND_APP.equals(kind)) {
                    String pkg = str(it, "package", 255);
                    Integer min = intOf(it.opt("minutes"));
                    if (pkg == null || !PolicyEnvelope.PACKAGE.matcher(pkg).matches() || min == null) return null;
                    items.add(new Item(iid, kind, ititle, pkg, clamp(min, MINUTES_MIN, MINUTES_MAX), false));
                } else if (KIND_MANUAL.equals(kind)) {
                    items.add(new Item(iid, kind, ititle, "", 0, Boolean.TRUE.equals(it.opt("done"))));
                } else {
                    return null;   // неизвестный вид пункта: цель понять нельзя
                }
            }
            Set<String> allowed = new LinkedHashSet<>();
            JSONArray al = o.optJSONArray("allowed");
            if (al != null) {
                for (int i = 0; i < al.length() && allowed.size() < MAX_ALLOWED; i++) {
                    Object p = al.opt(i);
                    // негодный пакет в «разрешённых» пропускаем (цель строже, чем задумано, но не слепая)
                    if (p instanceof String && ((String) p).length() <= 255 && PolicyEnvelope.PACKAGE.matcher((String) p).matches()) allowed.add((String) p);
                }
            }
            Puzzle puzzle = Puzzle.defaults();
            if (o.has("puzzle") && !o.isNull("puzzle")) {
                JSONObject p = o.optJSONObject("puzzle");
                if (p == null) return null;
                String prog = str(p, "progression", 20);
                if (!Puzzle.ARITHMETIC.equals(prog) && !Puzzle.GEOMETRIC.equals(prog)) return null;
                Integer st = p.has("start") ? intOf(p.opt("start")) : Integer.valueOf(4);
                Integer sp = p.has("step") ? intOf(p.opt("step")) : Integer.valueOf(2);
                Integer mx = p.has("max") ? intOf(p.opt("max")) : Integer.valueOf(64);
                Object rv = p.has("ratio") ? p.opt("ratio") : Double.valueOf(1.5);
                if (st == null || sp == null || mx == null || !(rv instanceof Number)) return null;
                double ratio = ((Number) rv).doubleValue();
                if (Double.isNaN(ratio) || Double.isInfinite(ratio)) return null;
                puzzle = new Puzzle(prog, clamp(st, 4, 36), clamp(sp, 1, 20), Math.max(1.1, Math.min(3.0, ratio)), clamp(mx, 4, 100));
            }
            return new DayGoal(id, rev, day, start, end, title, grace, items, allowed, puzzle, Boolean.TRUE.equals(o.opt("server_done")));
        } catch (RuntimeException e) {
            return null;
        }
    }
}
