package org.ry007.agent.core;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.TreeMap;

/**
 * Состояние приложения VPN, как его отдаёт {@code ControlService.status()} (ADR-008 «Петля обратной связи»). Ответ — данные
 * чужого процесса: разбирается строго, всё лишнее отбрасывается, непонятное становится «неизвестно» ({@link #UNKNOWN}).
 */
public final class VpnStatus {
    public static final String UNKNOWN = "unknown";
    private static final java.util.Set<String> STATES = new java.util.HashSet<>(java.util.Arrays.asList(
            "stopped", "starting", "up", "controls_only", "open", "error", UNKNOWN));

    /** stopped | starting | up | controls_only | open | error | unknown */
    public final String state;
    /** Короткий код причины [a-z0-9_]{0,40}; пусто — нет. */
    public final String reason;
    /** Ядро с нашим обработчиком собрано в APK VPN (иначе туннеля и мер нет). */
    public final boolean coreAvailable;
    public final boolean running;
    /** В последней принятой конфигурации есть туннель (клиент на сервере). null — не сказано. */
    public final Boolean tunnel;
    /** content_version последней принятой конфигурации; пусто — неизвестно. */
    public final String configVersion;
    /** xray | none | unknown */
    public final String engine;
    public final Map<String, Long> stats;

    private VpnStatus(String state, String reason, boolean core, boolean running, Boolean tunnel, String configVersion, String engine,
                      Map<String, Long> stats) {
        this.state = state;
        this.reason = reason;
        this.coreAvailable = core;
        this.running = running;
        this.tunnel = tunnel;
        this.configVersion = configVersion;
        this.engine = engine;
        this.stats = Collections.unmodifiableMap(stats);
    }

    public static VpnStatus unknown() {
        return new VpnStatus(UNKNOWN, "", false, false, null, "", UNKNOWN, new TreeMap<String, Long>());
    }

    /** Разбор ответа. Мусор, не-JSON, неизвестное состояние — {@link #unknown()}. */
    public static VpnStatus parse(String json) {
        if (json == null) return unknown();
        try {
            JSONObject o = new JSONObject(json);
            String st = o.optString("state", UNKNOWN);
            if (!STATES.contains(st)) return unknown();
            String reason = clean(o.optString("reason", ""), 40);
            String ver = o.optString("config_version", "");
            if (!ver.matches("^[A-Za-z0-9_-]{1,64}$")) ver = "";
            boolean core = o.optBoolean("core", false);
            String engine = o.optString("engine", core ? "xray" : "none");
            if (!engine.equals("xray") && !engine.equals("none")) engine = UNKNOWN;
            Boolean tunnel = o.has("tunnel") && !o.isNull("tunnel") ? Boolean.valueOf(o.optBoolean("tunnel", false)) : null;
            Map<String, Long> stats = new TreeMap<>();
            JSONObject s = o.optJSONObject("stats");
            if (s != null) {
                Iterator<?> it = s.keys();   // у org.json Android нет keySet()
                while (it.hasNext()) {
                    String k = String.valueOf(it.next());
                    if (k.matches("^[a-z_]{1,24}$") && stats.size() < 32) stats.put(k, Math.max(0L, s.optLong(k, 0)));
                }
            }
            return new VpnStatus(st, reason, core, o.optBoolean("running", false), tunnel, ver, engine, stats);
        } catch (JSONException e) {
            return unknown();
        }
    }

    private static String clean(String s, int max) {
        String t = s == null ? "" : s.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        return t.length() > max ? t.substring(0, max) : t;
    }

    /** Работает и меры действуют: туннель поднят, «только меры» или открытая сторона (сервер лёг, меры продолжают). */
    public boolean healthy() {
        return running && (state.equals("up") || state.equals("controls_only") || state.equals("open"));
    }

    /** Код для события {@code vpn_state}: состояние и причина, [a-z0-9_]{1,40}. */
    public String eventReason() {
        String r = reason.isEmpty() ? state : state + "_" + reason;
        return r.length() > 40 ? r.substring(0, 40) : r;
    }

    /** Отвергнута ли конфигурация или нет ядра: сами собой такие состояния не лечатся, пробовать этот путь рано. */
    public boolean broken() {
        return !coreAvailable || (state.equals("error") && (reason.startsWith("config_") || reason.equals("core_unavailable")));
    }
}
