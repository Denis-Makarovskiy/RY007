package org.ry007.agent.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Построители событий для POST /v1/device/signals (схемы сервера: server/ry007/schemas.py). Время — серверное, как его видит агент. */
public final class SignalEvents {
    private SignalEvents() {}

    private static JSONObject base(String type, long atMs) throws JSONException {
        return new JSONObject().put("type", type).put("occurred_at", Iso.format(atMs));
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        String t = s.replaceAll("[\\x00-\\x08\\x0b\\x0c\\x0e-\\x1f\\x7f]", " ").trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    public static JSONObject appUsage(long atMs, String pkg, String label, int seconds) {
        try {
            return base("app_usage", atMs).put("untrusted_package", cut(pkg, 255)).put("untrusted_app_label", cut(label, 100))
                    .put("foreground_seconds", Math.max(0, Math.min(86400, seconds)));
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    public static JSONObject appInstalled(long atMs, String pkg, String label) {
        try {
            return base("app_installed", atMs).put("untrusted_package", cut(pkg, 255)).put("untrusted_app_label", cut(label, 100));
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    public static JSONObject location(long atMs, double lat, double lon, float accuracyM) {
        try {
            JSONObject o = base("location", atMs).put("lat", lat).put("lon", lon);
            if (accuracyM >= 0 && accuracyM <= 100000) o.put("accuracy_m", (double) accuracyM);
            return o;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /** Без блока VPN (старый вызов). */
    public static JSONObject deviceState(long atMs, int battery, boolean charging, String network, long lastPolicyAtMs,
                                         String policyVersion, String agentVersion, boolean safeMode) {
        return deviceState(atMs, battery, charging, network, lastPolicyAtMs, policyVersion, agentVersion, safeMode, null);
    }

    /**
     * Блок {@code vpn} в device_state (ADR-008): путь (route: app | local | none), установлено ли приложение VPN, его состояние
     * (stopped | starting | up | controls_only | open | error | unknown), код причины, версия принятой конфигурации, ядро
     * (xray | none | unknown) и сколько секунд приложение неисправно, пока нужно (downSeconds < 0 — неизвестно, поле не
     * посылается; 0 — исправно). status null — приложение не установлено или не опрошено: состояние {@code unknown}.
     */
    public static JSONObject vpnBlock(String route, boolean appInstalled, VpnStatus status, long downSeconds) {
        return vpnBlock(route, appInstalled, status, downSeconds, null);
    }

    /**
     * То же и версия приложения VPN (versionName). Пустая, негодная (не из букв, цифр и {@code . _ + -}) или неизвестная версия
     * (null) не посылается: сервер покажет «неизвестно». Длинная обрезается до 40 знаков.
     */
    public static JSONObject vpnBlock(String route, boolean appInstalled, VpnStatus status, long downSeconds, String appVersion) {
        try {
            VpnStatus st = status == null ? VpnStatus.unknown() : status;
            JSONObject o = new JSONObject().put("route", route).put("app_installed", appInstalled).put("state", st.state)
                    .put("engine", st.engine);
            if (!st.reason.isEmpty()) o.put("reason", st.reason);
            if (!st.configVersion.isEmpty()) o.put("config_version", st.configVersion);
            if (downSeconds >= 0) o.put("down_seconds", Math.min(downSeconds, 31_536_000L));
            if (!st.probeError.isEmpty()) o.put("probe_error", st.probeError);   // неизвестно — поля нет
            if (!st.endpoint.isEmpty()) o.put("endpoint", st.endpoint);
            if (st.openRestarts >= 0) o.put("open_restarts", st.openRestarts);
            if (st.openSeconds >= 0) o.put("open_seconds", st.openSeconds);
            String v = cut(appVersion, 40);
            if (appInstalled && v.matches("^[A-Za-z0-9._+-]+$")) o.put("app_version", v);
            return o;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /**
     * Доверие (ADR-009) для device_state: какой ключ подписи закреплён, знает ли агент ключ-преемника и каким адресом сервера
     * пользуется. Нужно оператору, чтобы понять, когда безопасно менять ключ и адрес. Пустые значения не посылаются («неизвестно»).
     */
    public static JSONObject withTrust(JSONObject deviceState, String pinnedKeyId, String successorKeyId, String serverUrl) {
        try {
            if (pinnedKeyId != null && !pinnedKeyId.isEmpty()) deviceState.put("pinned_key_id", cut(pinnedKeyId, 64));
            if (successorKeyId != null && !successorKeyId.isEmpty()) deviceState.put("successor_key_id", cut(successorKeyId, 64));
            if (serverUrl != null && serverUrl.matches("^https?://[A-Za-z0-9.-]{1,200}(:[0-9]{1,5})?$")) deviceState.put("server_url", serverUrl);
            return deviceState;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /** network: wifi | mobile | none | unknown. lastPolicyAtMs <= 0 — «неизвестно» (поле не посылается). vpn — {@link #vpnBlock}, null — нет. */
    public static JSONObject deviceState(long atMs, int battery, boolean charging, String network, long lastPolicyAtMs,
                                         String policyVersion, String agentVersion, boolean safeMode, JSONObject vpn) {
        try {
            JSONObject o = base("device_state", atMs).put("battery_percent", Math.max(0, Math.min(100, battery)))
                    .put("charging", charging).put("network", network).put("safe_mode", safeMode);
            if (lastPolicyAtMs > 0) o.put("last_policy_at", Iso.format(lastPolicyAtMs));
            if (policyVersion != null && policyVersion.matches("^[A-Za-z0-9_-]{1,64}$")) o.put("policy_version", policyVersion);
            if (agentVersion != null && !agentVersion.isEmpty()) o.put("agent_version", cut(agentVersion, 40));
            if (vpn != null) o.put("vpn", vpn);
            return o;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /** Является ли агент владельцем устройства. owner null — проверка не удалась: поле не посылается («неизвестно», а не «нет»). */
    public static JSONObject withDeviceOwner(JSONObject deviceState, Boolean owner) {
        try {
            if (owner != null) deviceState.put("device_owner", owner.booleanValue());
            return deviceState;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /** ADR-010: состояние защиты от сброса для device_state (on | off | unsupported | failed | unknown); без ID аккаунтов. Негодное значение не посылается. */
    public static JSONObject withFrp(JSONObject deviceState, String frp) {
        try {
            if ("on".equals(frp) || "off".equals(frp) || "unsupported".equals(frp) || "failed".equals(frp) || "unknown".equals(frp)) {
                deviceState.put("frp", frp);
            }
            return deviceState;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /**
     * ADR-012: код доступа к приложению для device_state: set | none | unknown и метка кода (начало соли, не секрет; только при set).
     * Самого кода и хеша здесь нет.
     */
    public static JSONObject withAccessCode(JSONObject deviceState, String state, String ref) {
        try {
            if ("set".equals(state) || "none".equals(state) || "unknown".equals(state)) {
                deviceState.put("access_code", state);
                if ("set".equals(state) && ref != null && ref.matches("^[A-Za-z0-9_-]{4,16}$")) deviceState.put("access_code_ref", ref);
            }
            return deviceState;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /**
     * ADR-013: красный флажок. topic: suicide_selfharm | drugs | alcohol | obsession | bullying | adult_stranger | blackmail |
     * money_request | unknown_contact | new_group | other. Фрагмент режется до 160 знаков, хеш беседы 8-32 hex или не посылается.
     */
    public static JSONObject redFlag(long atMs, String topic, int severity, String app, String fragment, String conversationRef) {
        try {
            JSONObject o = base("red_flag", atMs).put("topic", topic).put("severity", Math.max(1, Math.min(3, severity)))
                    .put("untrusted_app", cut(app, 255)).put("untrusted_fragment", cut(fragment, RedFlagMatcher.FRAGMENT_MAX + 2));
            if (conversationRef != null && conversationRef.matches("^[0-9a-f]{8,32}$")) o.put("conversation_ref", conversationRef);
            return o;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /**
     * ADR-013: блок {@code red_flags} в device_state: включено ли распознавание, выданы ли доступ к уведомлениям, служба специальных
     * возможностей и чтение контактов, версия словаря, когда последний раз виден текст мессенджера (lastTextAtMs <= 0 — не видел).
     * Только флаги и числа.
     */
    public static JSONObject withRedFlags(JSONObject deviceState, boolean enabled, boolean notificationAccess, boolean accessibility,
                                          boolean contacts, int dictVersion, long lastTextAtMs) {
        return withRedFlags(deviceState, enabled, notificationAccess, accessibility, contacts, dictVersion, lastTextAtMs, accessibility);
    }

    /**
     * a11yNotifications: служба специальных возможностей включена и эта версия агента умеет через неё получать уведомления
     * (поле a11y_notifications; старый агент его не шлёт).
     */
    public static JSONObject withRedFlags(JSONObject deviceState, boolean enabled, boolean notificationAccess, boolean accessibility,
                                          boolean contacts, int dictVersion, long lastTextAtMs, boolean a11yNotifications) {
        try {
            JSONObject b = new JSONObject().put("enabled", enabled).put("notification_access", notificationAccess)
                    .put("accessibility", accessibility).put("contacts", contacts).put("a11y_notifications", a11yNotifications);
            if (dictVersion >= 0 && dictVersion <= 100000) b.put("dict_version", dictVersion);
            if (lastTextAtMs > 0) b.put("last_text_at", Iso.format(lastTextAtMs));
            deviceState.put("red_flags", b);
            return deviceState;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /**
     * Блок «location» для device_state (ADR-015): период, который телефон сейчас держит, выданы ли права и включены ли службы
     * геолокации. Только флаги и числа, координат тут нет.
     */
    public static JSONObject withLocation(JSONObject deviceState, int intervalMin, boolean permission, boolean servicesOn) {
        try {
            deviceState.put("location", new JSONObject().put("interval_min", intervalMin).put("permission", permission)
                    .put("services_on", servicesOn));
            return deviceState;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /** kind: vpn_disabled | factory_reset | developer_mode | time_changed | admin_removal | other | signature_invalid | usage_access_revoked | safe_mode | notification_access_revoked | accessibility_revoked | battery_restricted */
    public static JSONObject tamper(long atMs, String kind, String detail) {
        try {
            return base("tamper_attempt", atMs).put("kind", kind).put("untrusted_detail", cut(detail, 200));
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    public static JSONObject appeal(long atMs, String measureId, String text) {
        try {
            return base("appeal", atMs).put("measure_id", measureId).put("untrusted_text", cut(text, 500));
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /** ADR-017: сеанс приложения. Время начала и конца — серверное, как его видит агент; occurred_at = ended_at. */
    public static JSONObject appSession(String pkg, String label, long startedMs, long endedMs, boolean system) {
        try {
            long sec = Math.max(0, Math.min(86400, (endedMs - startedMs) / 1000));
            return base("app_session", endedMs).put("untrusted_package", cut(pkg, 255)).put("untrusted_app_label", cut(label, 100))
                    .put("started_at", Iso.format(startedMs)).put("ended_at", Iso.format(endedMs)).put("seconds", (int) sec)
                    .put("system", system);
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /** ADR-017: событие экрана. kind: on | off | unlock. */
    public static JSONObject screen(long atMs, String kind) {
        try {
            return base("screen", atMs).put("kind", kind);
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /**
     * ADR-017: событие жизненного цикла. kind: boot | shutdown | airplane_on | airplane_off | agent_start | battery_low |
     * network_lost | network_back. uptimeS (для boot) и reason + lastAliveAtMs (для agent_start) необязательны: uptimeS &lt; 0,
     * reason null, lastAliveAtMs &lt;= 0 не посылаются.
     */
    public static JSONObject lifecycle(long atMs, String kind, long uptimeS, String reason, long lastAliveAtMs) {
        try {
            JSONObject o = base("lifecycle", atMs).put("kind", kind);
            if (uptimeS >= 0) o.put("uptime_s", Math.min(uptimeS, 1_000_000_000L));
            if ("boot".equals(reason) || "update".equals(reason) || "restart".equals(reason)) o.put("reason", reason);
            if (lastAliveAtMs > 0) o.put("last_alive_at", Iso.format(lastAliveAtMs));
            return o;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /**
     * ADR-017 п. 6: часовой пояс, источник зарядки, наушники и что применено из выключателей сбора. null не посылается
     * («неизвестно»); негодное значение тоже. Блок {@code comms} здесь не заполняется.
     */
    public static JSONObject withDeviceExtras(JSONObject deviceState, String timezone, String chargingSource, String headphones,
                                              CollectPolicy collect) {
        try {
            String tz = DeviceExtras.timezone(timezone);
            if (tz != null) deviceState.put("timezone", tz);
            if ("ac".equals(chargingSource) || "usb".equals(chargingSource) || "wireless".equals(chargingSource)
                    || "none".equals(chargingSource)) deviceState.put("charging_source", chargingSource);
            if ("wired".equals(headphones) || "bluetooth".equals(headphones) || "none".equals(headphones)
                    || "unknown".equals(headphones)) deviceState.put("headphones", headphones);
            if (collect != null) deviceState.put("collect", new JSONObject().put("domains", collect.domains).put("comms", collect.comms));
            return deviceState;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /**
     * ADR-017 п. 5: блок {@code comms} в device_state: {@code calls} и {@code sms} — ok | no_permission | off. Негодное значение блок
     * не добавляет («неизвестно» на сервере).
     */
    public static JSONObject withComms(JSONObject deviceState, String calls, String sms) {
        try {
            if (okState(calls) && okState(sms)) deviceState.put("comms", new JSONObject().put("calls", calls).put("sms", sms));
            return deviceState;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    private static boolean okState(String v) {
        return "ok".equals(v) || "no_permission".equals(v) || "off".equals(v);
    }

    /** Событие работы агента (петля обратной связи). reason — [a-z0-9_]{1,40} или null. */
    public static JSONObject agentEvent(long atMs, String name, String reason, int count) {
        try {
            JSONObject o = base("agent_event", atMs).put("name", name).put("count", Math.max(1, Math.min(100000, count)));
            String r = reason == null ? null : reason.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
            if (r != null && !r.isEmpty()) o.put("reason", r.length() > 40 ? r.substring(0, 40) : r);
            return o;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    // --- цель дня (ADR-019) --------------------------------------------------------------------------------------------

    /** goal_progress: при синхронизации и при выполнении пункта. activity — checked | touch_only | unknown. */
    public static JSONObject goalProgress(long atMs, String goalId, String day, java.util.List<GoalProgress.Item> items, String activity,
                                          int unlocks, boolean completed) {
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            for (GoalProgress.Item i : items) {
                arr.put(new JSONObject().put("id", cut(i.id, 64)).put("counted_s", Math.max(0, i.countedS)).put("open_s", Math.max(0, i.openS))
                        .put("idle_s", Math.max(0, i.idleS)));
            }
            return base("goal_progress", atMs).put("goal_id", cut(goalId, 64)).put("day", cut(day, 10)).put("items", arr)
                    .put("activity", activity).put("unlocks", Math.max(0, unlocks)).put("completed", completed);
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /** goal_unlock: kind — reminder | puzzle; для напоминания pieces и solve_s равны 0; package — данные с телефона. */
    public static JSONObject goalUnlock(long atMs, String goalId, String day, int n, String kind, int pieces, int solveS, String pkg) {
        try {
            return base("goal_unlock", atMs).put("goal_id", cut(goalId, 64)).put("day", cut(day, 10)).put("n", Math.max(1, n)).put("kind", kind)
                    .put("pieces", Math.max(0, pieces)).put("solve_s", Math.max(0, Math.min(86400, solveS))).put("package", cut(pkg, 255));
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /** goal_gate: каждое показанное окно; outcome — unlocked | opened_goal_app | left | claimed. */
    public static JSONObject goalGate(long atMs, String goalId, String day, String outcome, String pkg) {
        try {
            return base("goal_gate", atMs).put("goal_id", cut(goalId, 64)).put("day", cut(day, 10)).put("outcome", outcome)
                    .put("package", cut(pkg, 255));
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /** goal_claim: «Я сделал» по пункту manual. */
    public static JSONObject goalClaim(long atMs, String goalId, String day, String itemId) {
        try {
            return base("goal_claim", atMs).put("goal_id", cut(goalId, 64)).put("day", cut(day, 10)).put("item_id", cut(itemId, 64));
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /** goal_completed: один раз за день; at_server — серверное время выполнения. */
    public static JSONObject goalCompleted(long atMs, String goalId, String day) {
        try {
            return base("goal_completed", atMs).put("goal_id", cut(goalId, 64)).put("day", cut(day, 10)).put("at_server", Iso.format(atMs));
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    // --- общий лимит группы (ADR-023) ------------------------------------------------------------------------------------

    /**
     * group_limit_progress: при каждой синхронизации, пока мера есть. {@code usedSeconds} < 0 — неизвестно (нет доступа к статистике),
     * уходит null и {@code no_usage_access}. apps — не больше 10, по убыванию; названия пакетов — данные с телефона.
     */
    public static JSONObject groupLimitProgress(long atMs, String measureId, String day, long limitSeconds, long usedSeconds,
                                                int redirects, java.util.Map<String, Long> appSeconds) {
        try {
            boolean known = usedSeconds >= 0;
            JSONArray apps = new JSONArray();
            if (known && appSeconds != null) {
                java.util.List<java.util.Map.Entry<String, Long>> l = new java.util.ArrayList<>(appSeconds.entrySet());
                l.sort((a, b) -> a.getValue().equals(b.getValue()) ? a.getKey().compareTo(b.getKey()) : Long.compare(b.getValue(), a.getValue()));
                for (java.util.Map.Entry<String, Long> e : l) {
                    if (apps.length() >= 10) break;
                    if (e.getValue() > 0) apps.put(new JSONObject().put("untrusted_package", cut(e.getKey(), 255))
                            .put("seconds", Math.min(86400, e.getValue())));
                }
            }
            return base("group_limit_progress", atMs).put("measure_id", cut(measureId, 64)).put("day", cut(day, 10))
                    .put("limit_s", Math.max(0, Math.min(86400, limitSeconds)))
                    .put("used_s", known ? (Object) Long.valueOf(Math.min(86400, usedSeconds)) : JSONObject.NULL)
                    .put("access", known ? "ok" : "no_usage_access").put("redirects", Math.max(0, Math.min(100000, redirects)))
                    .put("apps", apps);
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /** group_limit_redirect: outcome — opened | store | home | failed. */
    public static JSONObject groupLimitRedirect(long atMs, String measureId, String day, long usedSeconds, String pkg, String outcome) {
        try {
            return base("group_limit_redirect", atMs).put("measure_id", cut(measureId, 64)).put("day", cut(day, 10))
                    .put("used_s", Math.max(0, Math.min(86400, usedSeconds))).put("untrusted_package", cut(pkg, 255)).put("outcome", outcome);
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }
}
