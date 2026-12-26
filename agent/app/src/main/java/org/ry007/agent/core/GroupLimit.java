package org.ry007.agent.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Раздел подписанной политики {@code device.group_limit} (ADR-023): общий дневной лимит на группу приложений. Чистая логика без
 * android.*. Разбор строгий: раздел негоден — {@link #parse} вернёт null (лимита нет, ничего не «угадываем»). Отрезки суток кончились
 * или часов сервера нет — лимит не действует («неизвестно», а не «запрещено»).
 */
public final class GroupLimit {
    public static final String PLAY_PACKAGE = "com.android.vending";
    public static final String CATEGORY_GAME = "game";
    public static final String CATEGORY_VIDEO = "video";
    public static final int MINUTES_MAX = 600, MAX_PACKAGES = 60, MAX_EXCLUDE = 30, MAX_DAYS = 31, MAX_REASON = 500;

    /** Сутки семьи в серверном времени: [startMs, endMs). */
    public static final class Day {
        public final String day;
        public final long startMs, endMs;

        Day(String day, long startMs, long endMs) {
            this.day = day;
            this.startMs = startMs;
            this.endMs = endMs;
        }
    }

    public final String id, rev, redirectPackage;
    public final int minutes;
    public final Set<String> autoCategories, packages, exclude;
    public final long expiresAtMs;
    /** Причина или null (семья причины не показывает либо сервер её не прислал). */
    public final String reason;
    public final List<Day> days;

    private GroupLimit(String id, String rev, int minutes, String redirectPackage, Set<String> autoCategories, Set<String> packages,
                       Set<String> exclude, long expiresAtMs, String reason, List<Day> days) {
        this.id = id;
        this.rev = rev;
        this.minutes = minutes;
        this.redirectPackage = redirectPackage;
        this.autoCategories = Collections.unmodifiableSet(autoCategories);
        this.packages = Collections.unmodifiableSet(packages);
        this.exclude = Collections.unmodifiableSet(exclude);
        this.expiresAtMs = expiresAtMs;
        this.reason = reason;
        this.days = Collections.unmodifiableList(days);
    }

    public long limitSeconds() { return minutes * 60L; }

    /** Сутки, в которые попадает серверное «сейчас», или null. */
    public Day currentDay(long serverNowMs) {
        if (serverNowMs <= 0) return null;
        for (Day d : days) if (serverNowMs >= d.startMs && serverNowMs < d.endMs) return d;
        return null;
    }

    /** Мера не истекла и есть отрезок на сегодня. */
    public boolean activeAt(long serverNowMs) {
        return serverNowMs < expiresAtMs && currentDay(serverNowMs) != null;
    }

    /**
     * Входит ли приложение в группу. Порядок: «никогда» (само открываемое приложение, Google Play, защищённые и свой пакет агента,
     * лаунчеры, звонилка) > {@code exclude} > {@code packages} > категории.
     *
     * @param category категория приложения: "game", "video" или null
     * @param never    защищённые пакеты и свой пакет ({@link MeasureEngine#isProtected})
     * @param system   лаунчеры и звонилка по умолчанию
     */
    public boolean isMember(String pkg, String category, Predicate<String> never, Set<String> system) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (pkg.equals(redirectPackage) || pkg.equals(PLAY_PACKAGE) || never.test(pkg) || system.contains(pkg)) return false;
        if (exclude.contains(pkg)) return false;
        if (packages.contains(pkg)) return true;
        return category != null && autoCategories.contains(category);
    }

    private static String text(JSONObject o, String k, int max) {
        Object v = o.opt(k);
        if (!(v instanceof String)) return null;
        String s = ((String) v).trim();
        return s.isEmpty() || s.length() > max ? null : s;
    }

    private static boolean validPackage(Object v) {
        return v instanceof String && ((String) v).length() <= 255 && PolicyEnvelope.PACKAGE.matcher((String) v).matches();
    }

    private static Set<String> packageSet(Object v, int max) {
        if (!(v instanceof JSONArray) || ((JSONArray) v).length() > max) return null;
        JSONArray a = (JSONArray) v;
        Set<String> s = new LinkedHashSet<>();
        for (int i = 0; i < a.length(); i++) {
            if (!validPackage(a.opt(i))) return null;
            s.add((String) a.opt(i));
        }
        return s;
    }

    private static long time(JSONObject o, String k) {
        Object v = o.opt(k);
        return v instanceof String ? Iso.parseMs((String) v) : Long.MIN_VALUE;
    }

    /** @return разобранный раздел или null (нет раздела или он негоден) */
    public static GroupLimit parse(JSONObject o) {
        if (o == null) return null;
        String id = text(o, "id", 64), rev = text(o, "rev", 64);
        Object min = o.opt("minutes"), redirect = o.opt("redirect_package");
        if (id == null || !id.matches("^[A-Za-z0-9-]+$") || rev == null) return null;
        if (!(min instanceof Integer || min instanceof Long)) return null;
        long minutes = ((Number) min).longValue();
        if (minutes < 1 || minutes > MINUTES_MAX || !validPackage(redirect)) return null;
        JSONArray cats = o.optJSONArray("auto_categories");
        if (cats == null || cats.length() > 8) return null;
        Set<String> categories = new LinkedHashSet<>();
        for (int i = 0; i < cats.length(); i++) {
            Object c = cats.opt(i);
            if (!CATEGORY_GAME.equals(c) && !CATEGORY_VIDEO.equals(c)) return null;
            categories.add((String) c);
        }
        Set<String> packages = packageSet(o.opt("packages"), MAX_PACKAGES);
        Set<String> exclude = packageSet(o.opt("exclude"), MAX_EXCLUDE);
        long expires = time(o, "expires_at");
        if (packages == null || exclude == null || expires == Long.MIN_VALUE) return null;
        JSONArray arr = o.optJSONArray("days");
        if (arr == null || arr.length() < 1 || arr.length() > MAX_DAYS) return null;
        List<Day> days = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject d = arr.optJSONObject(i);
            if (d == null) return null;
            String day = text(d, "day", 10);
            long start = time(d, "start"), end = time(d, "end");
            if (day == null || !day.matches("^\\d{4}-\\d{2}-\\d{2}$") || start == Long.MIN_VALUE || end == Long.MIN_VALUE || end <= start) return null;
            days.add(new Day(day, start, end));
        }
        String reason = null;
        if (o.has("reason") && !o.isNull("reason")) {
            Object r = o.opt("reason");
            if (!(r instanceof String)) return null;
            String t = ((String) r).replaceAll("[\\x00-\\x1f\\x7f]", " ").trim();
            if (!t.isEmpty()) reason = t.length() > MAX_REASON ? t.substring(0, MAX_REASON) : t;
        }
        return new GroupLimit(id, rev, (int) minutes, (String) redirect, categories, packages, exclude, expires, reason, days);
    }
}
