package org.ry007.agent.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/** Содержимое подписанного envelope: меры, версия, серверное время. Разбирается только после проверки подписи. */
public final class PolicyEnvelope {
    static final Pattern PACKAGE = Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$");

    public final String deviceId;
    public final String version;
    public final long serverTimeMs;
    public final boolean showReasons;
    public final List<Measure> measures;
    /** Меры неизвестного вида или с неверной целью: пропущены (политика подписана, но агент их не понимает). */
    public final int skipped;
    /** Раздел {@code trust} (ADR-009): адреса сервера как пришли (не проверены на https: их проверяет {@link ServerFailover}). Пусто — раздела нет. */
    public final List<String> serverUrls;
    /** Ключ-преемник подписи (ADR-009) или null; форма проверена (key_id по шаблону, ключ 32 байта). */
    public final String nextKeyId;
    public final String nextPublicKey;
    /** Раздел {@code device.frp_accounts} (ADR-010): числовые ID Google-аккаунтов защиты от сброса. Пусто — раздела нет или он негоден. Личные данные: не логировать. */
    public final List<String> frpAccounts;
    /** Раздел {@code device.access_code} (ADR-012) есть в envelope. Нет раздела — родитель кода не задал или снял его. */
    public final boolean accessCodePresent;
    /** Разобранный раздел или null, если его нет либо он негоден (тогда {@link #accessCodePresent} true: «негоден» не равно «снят»). */
    public final AccessCode accessCode;

    PolicyEnvelope(String deviceId, String version, long serverTimeMs, boolean showReasons, List<Measure> measures, int skipped) {
        this(deviceId, version, serverTimeMs, showReasons, measures, skipped, new ArrayList<String>(), null, null, new ArrayList<String>());
    }

    PolicyEnvelope(String deviceId, String version, long serverTimeMs, boolean showReasons, List<Measure> measures, int skipped,
                   List<String> serverUrls, String nextKeyId, String nextPublicKey, List<String> frpAccounts) {
        this(deviceId, version, serverTimeMs, showReasons, measures, skipped, serverUrls, nextKeyId, nextPublicKey, frpAccounts, false, null);
    }

    /** Раздел {@code device.red_flags} (ADR-013). Нет раздела или он негоден — {@link RedFlagsPolicy#OFF}: без явного указания сервера тексты не читаются. */
    public final RedFlagsPolicy redFlags;

    PolicyEnvelope(String deviceId, String version, long serverTimeMs, boolean showReasons, List<Measure> measures, int skipped,
                   List<String> serverUrls, String nextKeyId, String nextPublicKey, List<String> frpAccounts,
                   boolean accessCodePresent, AccessCode accessCode) {
        this(deviceId, version, serverTimeMs, showReasons, measures, skipped, serverUrls, nextKeyId, nextPublicKey, frpAccounts,
                accessCodePresent, accessCode, RedFlagsPolicy.OFF);
    }

    /** Раздел {@code device.location} (ADR-015): период, минуты; {@link LocationPolicy#INVALID}, если раздела нет или он негоден (прежнее значение остаётся). */
    public final int locationIntervalMin;

    PolicyEnvelope(String deviceId, String version, long serverTimeMs, boolean showReasons, List<Measure> measures, int skipped,
                   List<String> serverUrls, String nextKeyId, String nextPublicKey, List<String> frpAccounts,
                   boolean accessCodePresent, AccessCode accessCode, RedFlagsPolicy redFlags) {
        this(deviceId, version, serverTimeMs, showReasons, measures, skipped, serverUrls, nextKeyId, nextPublicKey, frpAccounts,
                accessCodePresent, accessCode, redFlags, LocationPolicy.INVALID);
    }

    /** Раздел {@code device.collect} (ADR-017). Нет раздела или он негоден — {@link CollectPolicy#OFF}. */
    public final CollectPolicy collect;

    PolicyEnvelope(String deviceId, String version, long serverTimeMs, boolean showReasons, List<Measure> measures, int skipped,
                   List<String> serverUrls, String nextKeyId, String nextPublicKey, List<String> frpAccounts,
                   boolean accessCodePresent, AccessCode accessCode, RedFlagsPolicy redFlags, int locationIntervalMin) {
        this(deviceId, version, serverTimeMs, showReasons, measures, skipped, serverUrls, nextKeyId, nextPublicKey, frpAccounts,
                accessCodePresent, accessCode, redFlags, locationIntervalMin, CollectPolicy.OFF);
    }

    PolicyEnvelope(String deviceId, String version, long serverTimeMs, boolean showReasons, List<Measure> measures, int skipped,
                   List<String> serverUrls, String nextKeyId, String nextPublicKey, List<String> frpAccounts,
                   boolean accessCodePresent, AccessCode accessCode, RedFlagsPolicy redFlags, int locationIntervalMin,
                   CollectPolicy collect) {
        this(deviceId, version, serverTimeMs, showReasons, measures, skipped, serverUrls, nextKeyId, nextPublicKey, frpAccounts,
                accessCodePresent, accessCode, redFlags, locationIntervalMin, collect, null, false);
    }

    /** Раздел {@code device.day_goal} (ADR-019) или null: раздела нет либо он негоден (тогда {@link #dayGoalInvalid} true: «негоден» считаем и пишем в журнал). */
    public final DayGoal dayGoal;
    public final boolean dayGoalInvalid;

    PolicyEnvelope(String deviceId, String version, long serverTimeMs, boolean showReasons, List<Measure> measures, int skipped,
                   List<String> serverUrls, String nextKeyId, String nextPublicKey, List<String> frpAccounts,
                   boolean accessCodePresent, AccessCode accessCode, RedFlagsPolicy redFlags, int locationIntervalMin,
                   CollectPolicy collect, DayGoal dayGoal, boolean dayGoalInvalid) {
        this(deviceId, version, serverTimeMs, showReasons, measures, skipped, serverUrls, nextKeyId, nextPublicKey, frpAccounts,
                accessCodePresent, accessCode, redFlags, locationIntervalMin, collect, dayGoal, dayGoalInvalid, null, false);
    }

    /**
     * Раздел {@code device.group_limit} (ADR-023) как пришёл (JSON), только годный; null — раздела нет или он негоден (тогда
     * {@link #groupLimitInvalid} true). Раздел не влияет на version, поэтому агент хранит его отдельно от «последней рабочей» политики.
     */
    public final String groupLimitJson;
    public final boolean groupLimitInvalid;

    PolicyEnvelope(String deviceId, String version, long serverTimeMs, boolean showReasons, List<Measure> measures, int skipped,
                   List<String> serverUrls, String nextKeyId, String nextPublicKey, List<String> frpAccounts,
                   boolean accessCodePresent, AccessCode accessCode, RedFlagsPolicy redFlags, int locationIntervalMin,
                   CollectPolicy collect, DayGoal dayGoal, boolean dayGoalInvalid, String groupLimitJson, boolean groupLimitInvalid) {
        this.groupLimitJson = groupLimitJson;
        this.groupLimitInvalid = groupLimitInvalid;
        this.dayGoal = dayGoal;
        this.dayGoalInvalid = dayGoalInvalid;
        this.collect = collect == null ? CollectPolicy.OFF : collect;
        this.locationIntervalMin = locationIntervalMin;
        this.redFlags = redFlags == null ? RedFlagsPolicy.OFF : redFlags;
        this.accessCodePresent = accessCodePresent;
        this.accessCode = accessCode;
        this.frpAccounts = Collections.unmodifiableList(frpAccounts);
        this.serverUrls = Collections.unmodifiableList(serverUrls);
        this.nextKeyId = nextKeyId;
        this.nextPublicKey = nextPublicKey;
        this.deviceId = deviceId;
        this.version = version;
        this.serverTimeMs = serverTimeMs;
        this.showReasons = showReasons;
        this.measures = Collections.unmodifiableList(measures);
        this.skipped = skipped;
    }

    public static final PolicyEnvelope EMPTY = new PolicyEnvelope("", "", 0, true, new ArrayList<Measure>(), 0);

    /** @throws JSONException если структура не та (политика не применяется) */
    public static PolicyEnvelope parse(byte[] envelopeUtf8) throws JSONException {
        JSONObject o = new JSONObject(new String(envelopeUtf8, java.nio.charset.StandardCharsets.UTF_8));
        long server = Iso.parseMs(o.getString("server_time"));
        if (server == Long.MIN_VALUE) throw new JSONException("server_time");
        boolean show = o.getBoolean("show_reasons");
        JSONArray arr = o.getJSONArray("measures");
        List<Measure> list = new ArrayList<>();
        int skipped = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject m = arr.getJSONObject(i);
            String kind = m.getString("kind");
            String targetKind = m.getString("target_kind");
            String target = m.getString("target");
            long exp = Iso.parseMs(m.getString("expires_at"));
            if (exp == Long.MIN_VALUE || !knownKind(kind) || !validTarget(kind, targetKind, target)) {
                skipped++;
                continue;
            }
            int wait = 0;
            JSONObject params = m.optJSONObject("params");
            if (Measure.PAUSE.equals(kind)) wait = clamp(params == null ? 10 : params.optInt("wait_seconds", 10), 1, 120);
            String slowMode = null;
            int windowSeconds = 0, periodMinutes = 0, kbps = 0, delayMs = 0;
            if (Measure.SLOWDOWN.equals(kind)) {
                // числа из подписанной политики всё равно проверяем: непонятная мера пропускается, а не «угадывается»
                slowMode = params == null ? null : params.optString("mode", "");
                if (Measure.MODE_WINDOWS.equals(slowMode)) {
                    windowSeconds = params.optInt("window_seconds", 0);
                    periodMinutes = params.optInt("period_minutes", 0);
                    if (windowSeconds < 1 || periodMinutes < 1 || periodMinutes > 60 || windowSeconds >= periodMinutes * 60) slowMode = null;
                } else if (Measure.MODE_BANDWIDTH.equals(slowMode)) {
                    kbps = params.optInt("kbps", 0);
                    if (kbps < 1) slowMode = null;
                } else if (Measure.MODE_LATENCY.equals(slowMode)) {
                    delayMs = params.optInt("delay_ms", 0);
                    if (delayMs < 1) slowMode = null;
                } else {
                    slowMode = null;
                }
                if (slowMode == null) {
                    skipped++;
                    continue;
                }
            }
            String reason = show && m.has("reason") && !m.isNull("reason") ? m.getString("reason") : null;
            list.add(new Measure(m.getString("id"), kind, targetKind, target, wait, reason, m.optString("created_by", ""), exp,
                    slowMode, windowSeconds, periodMinutes, kbps, delayMs));
        }
        List<String> urls = new ArrayList<>();
        String nextId = null, nextPub = null;
        JSONObject trust = o.optJSONObject("trust");   // кривой раздел доверия не отменяет подписанные меры: просто игнорируется
        if (trust != null) {
            JSONArray ua = trust.optJSONArray("server_urls");
            if (ua != null) for (int i = 0; i < ua.length() && urls.size() < 16; i++) if (ua.opt(i) instanceof String) urls.add(ua.optString(i));
            JSONObject nk = trust.optJSONObject("next_key");
            if (nk != null && nk.opt("key_id") instanceof String && nk.opt("public_key") instanceof String
                    && KeyRotation.validKeyId(nk.optString("key_id")) && KeyRotation.validPublicKey(nk.optString("public_key"))) {
                nextId = nk.optString("key_id");
                nextPub = nk.optString("public_key");
            }
        }
        JSONObject device = o.optJSONObject("device");
        boolean acPresent = device != null && device.has("access_code");
        AccessCode ac = acPresent ? AccessCode.parse(device.optJSONObject("access_code")) : null;
        DayGoal dayGoal = null;
        boolean dayGoalInvalid = false;
        if (device != null && device.has("day_goal") && !device.isNull("day_goal")) {   // нет раздела — цели нет; негодный раздел — как нет, но считаем
            dayGoal = DayGoal.parse(device.optJSONObject("day_goal"));
            dayGoalInvalid = dayGoal == null;
        }
        String groupLimit = null;
        boolean groupLimitInvalid = false;
        if (device != null && device.has("group_limit") && !device.isNull("group_limit")) {
            JSONObject gl = device.optJSONObject("group_limit");
            if (GroupLimit.parse(gl) != null) groupLimit = gl.toString();
            else groupLimitInvalid = true;
        }
        return new PolicyEnvelope(o.getString("device_id"), o.getString("version"), server, show, list, skipped, urls, nextId, nextPub,
                frpAccounts(device), acPresent, ac, RedFlagsPolicy.parse(device == null ? null : device.optJSONObject("red_flags")),
                LocationPolicy.parse(device == null ? null : device.optJSONObject("location")), CollectPolicy.parse(device),
                dayGoal, dayGoalInvalid, groupLimit, groupLimitInvalid);
    }

    /** {@code device.frp_accounts}: не больше 5 числовых ID (5-30 цифр). Любой негодный элемент или лишний размер — весь список пуст («нет» лучше негодного). */
    static List<String> frpAccounts(JSONObject device) {
        List<String> out = new ArrayList<>();
        JSONArray a = device == null ? null : device.optJSONArray("frp_accounts");
        if (a == null) return out;
        for (int i = 0; i < a.length(); i++) {
            Object v = a.opt(i);
            if (!(v instanceof String) || !FrpDecision.validId((String) v) || out.size() >= FrpDecision.MAX_ACCOUNTS
                    || out.contains(v)) return new ArrayList<>();
            out.add((String) v);
        }
        return out;
    }

    static boolean knownKind(String k) {
        return Measure.WARN.equals(k) || Measure.PAUSE.equals(k) || Measure.SLOWDOWN.equals(k) || Measure.BLOCK_APP.equals(k)
                || Measure.BLOCK_SITE.equals(k) || Measure.BLOCK_DEVICE.equals(k);
    }

    static boolean validTarget(String kind, String targetKind, String target) {
        if (Measure.BLOCK_DEVICE.equals(kind)) return "device".equals(targetKind) && target.isEmpty();
        if (Measure.BLOCK_SITE.equals(kind)) return "site".equals(targetKind) && DomainBlocklist.normalize(target) != null;
        return "app".equals(targetKind) && target.length() <= 255 && PACKAGE.matcher(target).matches();
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
