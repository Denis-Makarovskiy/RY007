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
    private static final Pattern PACKAGE = Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$");

    public final String deviceId;
    public final String version;
    public final long serverTimeMs;
    public final boolean showReasons;
    public final List<Measure> measures;
    /** Меры неизвестного вида или с неверной целью: пропущены (политика подписана, но агент их не понимает). */
    public final int skipped;

    PolicyEnvelope(String deviceId, String version, long serverTimeMs, boolean showReasons, List<Measure> measures, int skipped) {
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
            String reason = show && m.has("reason") && !m.isNull("reason") ? m.getString("reason") : null;
            list.add(new Measure(m.getString("id"), kind, targetKind, target, wait, reason, m.optString("created_by", ""), exp));
        }
        return new PolicyEnvelope(o.getString("device_id"), o.getString("version"), server, show, list, skipped);
    }

    static boolean knownKind(String k) {
        return Measure.WARN.equals(k) || Measure.PAUSE.equals(k) || Measure.SLOWDOWN.equals(k) || Measure.BLOCK_APP.equals(k)
                || Measure.BLOCK_SITE.equals(k) || Measure.BLOCK_DEVICE.equals(k);
    }

    static boolean validTarget(String kind, String targetKind, String target) {
        if (Measure.BLOCK_DEVICE.equals(kind)) return "device".equals(targetKind) && target.isEmpty();
        if (Measure.BLOCK_SITE.equals(kind)) return "site".equals(targetKind) && !target.isEmpty();
        return "app".equals(targetKind) && target.length() <= 255 && PACKAGE.matcher(target).matches();
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
