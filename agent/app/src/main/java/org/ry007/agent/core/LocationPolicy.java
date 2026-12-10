package org.ry007.agent.core;

import org.json.JSONObject;

/**
 * Раздел подписанной политики {@code device.location} (ADR-015): период геолокации в минутах. Чистая логика без android.*.
 * 0 — выключено, иначе 5..1440. Нет раздела (старый сервер) или он негоден — {@link #INVALID}: прежнее значение остаётся
 * (QR при привязке — только начальное значение до первой политики). Негодное число не «выключает» геолокацию молча.
 */
public final class LocationPolicy {
    public static final String K_INTERVAL = "location_interval_min";
    public static final String K_SENT_ELAPSED = "location_sent_elapsed_ms";   // монотонные часы телефона в момент последней точки
    public static final String K_SENT_SERVER = "location_sent_server_ms";     // серверное время в тот же момент (0 — якоря ещё не было)
    public static final int MIN = 5;
    public static final int MAX = 1440;
    public static final int INVALID = -1;
    /** Допуск: проход синхронизации идёт примерно раз в 15 минут, точка не должна уезжать на целый лишний проход из-за секунд. */
    static final long SLACK_MS = 2 * 60_000L;

    private LocationPolicy() {}

    public static boolean valid(int v) {
        return v == 0 || (v >= MIN && v <= MAX);
    }

    /** @return период из раздела или {@link #INVALID}, если раздела нет, число не целое или вне 0 | 5..1440 */
    public static int parse(JSONObject section) {
        if (section == null) return INVALID;
        Object v = section.opt("interval_min");
        if (!(v instanceof Integer) && !(v instanceof Long)) return INVALID;   // дробные и строки не принимаем
        long n = ((Number) v).longValue();
        return n >= 0 && n <= MAX && valid((int) n) ? (int) n : INVALID;
    }

    /** Значение из QR-extras (строка из 1-4 цифр, период допустимый) или {@link #INVALID}. */
    public static int parseExtra(String s) {
        if (s == null || !s.matches("^[0-9]{1,4}$")) return INVALID;
        int n = Integer.parseInt(s);
        return valid(n) ? n : INVALID;
    }

    /** Сохранённый период; нет значения или оно негодно — 0 (выключено: «неизвестно» не равно «включить»). */
    public static int stored(KeyValueStore s) {
        long v = s.getLong(K_INTERVAL, 0);
        return v >= 0 && v <= MAX && valid((int) v) ? (int) v : 0;
    }

    /** Применить разобранное значение: негодное оставляет прежнее. @return true, если сохранённое значение изменилось. */
    public static boolean apply(KeyValueStore s, int parsed) {
        if (parsed == INVALID) return false;
        boolean had = s.get(K_INTERVAL) != null;
        int before = stored(s);
        if (had && before == parsed) return false;
        s.putLong(K_INTERVAL, parsed);
        return true;
    }

    /**
     * Пора ли брать точку. Время не по стенным часам: разрыв считается по монотонным часам (если они не откатились, то есть
     * без перезагрузки) и по серверному времени (если оно известно в обе точки). Хватает любого из двух. Точки ещё не было — пора.
     * Ни один разрыв посчитать нельзя (перезагрузка и нет якоря) — тоже пора: лишняя точка лучше потерянной.
     */
    public static boolean due(int intervalMin, long lastElapsedMs, long nowElapsedMs, long lastServerMs, long nowServerMs) {
        if (intervalMin <= 0) return false;
        if (lastElapsedMs <= 0 && lastServerMs <= 0) return true;
        long need = Math.max(intervalMin * 60_000L - Math.min(SLACK_MS, intervalMin * 30_000L), 0);
        boolean any = false;
        if (lastElapsedMs > 0 && nowElapsedMs >= lastElapsedMs) {
            any = true;
            if (nowElapsedMs - lastElapsedMs >= need) return true;
        }
        if (lastServerMs > 0 && nowServerMs >= lastServerMs) {
            any = true;
            if (nowServerMs - lastServerMs >= need) return true;
        }
        return !any;
    }
}
