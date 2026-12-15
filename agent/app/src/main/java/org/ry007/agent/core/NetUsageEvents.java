package org.ry007.agent.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * События {@code net_usage} (ADR-017 п. 3) из итогов приложения VPN. Формат строго по server/ry007/schemas.py (NetUsageEvent,
 * NetDomain): {@code hour_start}, {@code untrusted_package} (1..255), {@code bytes_up}/{@code bytes_down} (0..1e13),
 * {@code connections} (0..1e9), {@code domains} (не больше 20: {@code untrusted_domain} 1..253, {@code bytes}, {@code connections}).
 * {@code occurred_at} — конец часа (серверное время приложения VPN), {@code event_id} — UUID v4.
 * Вход: JSON-массив от приложения VPN (ctl.HourStat: hour_start_ms, package, bytes_up, bytes_down, connections,
 * domains[{domain, bytes, connections}]). Чистая логика, без android.*. Всё, что пришло от приложения, — данные: обрезается и
 * чистится от управляющих знаков; негодная запись отбрасывается и считается, остальные не теряются.
 */
public final class NetUsageEvents {
    public static final int MAX_DOMAINS = 20;
    public static final int MAX_PACKAGE = 255;
    public static final int MAX_DOMAIN = 253;
    public static final long BYTES_MAX = 10_000_000_000_000L;
    public static final long CONNECTIONS_MAX = 1_000_000_000L;
    public static final long HOUR_MS = 3_600_000L;

    private NetUsageEvents() {}

    public static final class Result {
        public final List<JSONObject> events = new ArrayList<>();
        /** Сколько записей отброшено как негодные. */
        public int rejected;
        /** Весь ответ не разобран (не JSON-массив). */
        public boolean unparsable;
    }

    public static Result build(String json) {
        Result r = new Result();
        JSONArray arr;
        try {
            arr = new JSONArray(json);
        } catch (JSONException | NullPointerException e) {
            r.unparsable = true;
            return r;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            JSONObject ev = o == null ? null : one(o);
            if (ev == null) r.rejected++;
            else r.events.add(ev);
        }
        return r;
    }

    private static JSONObject one(JSONObject o) {
        long hour = o.optLong("hour_start_ms", -1);
        String pkg = cut(o.optString("package", ""), MAX_PACKAGE);
        if (hour <= 0 || hour % HOUR_MS != 0 || pkg.isEmpty()) return null;
        try {
            JSONArray ds = new JSONArray();
            JSONArray in = o.optJSONArray("domains");
            for (int i = 0; in != null && i < in.length() && ds.length() < MAX_DOMAINS; i++) {
                JSONObject d = in.optJSONObject(i);
                String name = d == null ? "" : cut(d.optString("domain", ""), MAX_DOMAIN);
                if (name.isEmpty()) continue;
                ds.put(new JSONObject().put("untrusted_domain", name).put("bytes", clamp(d.optLong("bytes", 0), BYTES_MAX))
                        .put("connections", clamp(d.optLong("connections", 0), CONNECTIONS_MAX)));
            }
            return new JSONObject().put("type", "net_usage").put("occurred_at", Iso.format(hour + HOUR_MS))
                    .put("event_id", UUID.randomUUID().toString()).put("hour_start", Iso.format(hour))
                    .put("untrusted_package", pkg).put("bytes_up", clamp(o.optLong("bytes_up", 0), BYTES_MAX))
                    .put("bytes_down", clamp(o.optLong("bytes_down", 0), BYTES_MAX))
                    .put("connections", clamp(o.optLong("connections", 0), CONNECTIONS_MAX)).put("domains", ds);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** На сколько вырос счётчик переполнения приложения VPN. Счётчик ниже прежнего — процесс VPN перезапускался: считаем с нуля. */
    public static long overflowDelta(long previous, long current) {
        if (current <= 0) return 0;
        return current >= previous ? current - previous : current;
    }

    private static long clamp(long v, long max) {
        return v < 0 ? 0 : Math.min(v, max);
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        String t = s.replaceAll("[\\x00-\\x08\\x0b\\x0c\\x0e-\\x1f\\x7f]", " ").trim();
        return t.length() > max ? t.substring(0, max).trim() : t;
    }
}
