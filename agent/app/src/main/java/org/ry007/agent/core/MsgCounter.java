package org.ry007.agent.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Почасовые счётчики уведомлений мессенджеров (ADR-017 п. 5): по приложению {@code incoming} (уникальные уведомления о сообщениях),
 * {@code conversations} (разные беседы по солёному хешу) и {@code unknown_senders} (разные отправители не из контактов).
 * Ни имён, ни текстов в хранилище нет: беседы и отправители лежат только солёными хешами (соль своя, на телефоне), текст — только
 * хешем для отсева дублей. Дубли отсеиваются как в {@link RedFlagEngine}: тот же (приложение, беседа, текст) за 10 минут, а тот же
 * текст из другого источника ({@code notif} и {@code a11y_notif}) — даже при другой беседе. Состояние в {@link KeyValueStore}
 * переживает перезапуск; закрытый час отдаётся {@link #takeClosed} один раз.
 */
public final class MsgCounter {
    public static final long HOUR_MS = 3_600_000L;
    public static final long DUP_MS = 10 * 60_000L;
    public static final int MAX_SEEN = 300;
    public static final int MAX_SET = 500;
    public static final int MAX_APPS = 64;
    static final String K_STATE = "msg_count_state", K_SALT = "msg_count_salt";

    /** Закрытый час одного приложения. */
    public static final class Closed {
        public final long hourStartMs;
        public final String pkg;
        public final int incoming, conversations, unknownSenders;

        Closed(long hourStartMs, String pkg, int incoming, int conversations, int unknownSenders) {
            this.hourStartMs = hourStartMs;
            this.pkg = pkg;
            this.incoming = incoming;
            this.conversations = conversations;
            this.unknownSenders = unknownSenders;
        }
    }

    private final KeyValueStore store;
    private JSONObject st;

    public MsgCounter(KeyValueStore store) {
        this.store = store;
    }

    /**
     * Одно уведомление.
     * @param convKey         заголовок беседы (или отправителя) — хешируется, не хранится
     * @param text            текст последнего сообщения — только для хеша дублей; пустой — уведомление не считается
     * @param source          notif | a11y_notif
     * @param unknownSenders  имена отправителей, которых нет в контактах (хешируются, не хранятся)
     */
    public synchronized boolean add(String pkg, String convKey, String text, String source, List<String> unknownSenders, long nowMs) {
        if (pkg == null || pkg.isEmpty() || text == null || text.trim().isEmpty() || nowMs <= 0) return false;
        JSONObject s = load();
        roll(s, nowMs);
        if (duplicate(s, pkg, convKey, text, source == null ? "" : source, nowMs)) {
            save();
            return false;
        }
        JSONObject apps = s.optJSONObject("apps");
        JSONObject a = apps.optJSONObject(pkg);
        if (a == null) {
            if (apps.length() >= MAX_APPS) {
                save();
                return false;
            }
            a = new JSONObject();
            put(apps, pkg, a);
        }
        put(a, "inc", a.optInt("inc", 0) + 1);
        addHash(a, "conv", hash(salt() + "|c|" + pkg + "|" + (convKey == null ? "" : convKey)));
        if (unknownSenders != null) {
            for (String u : unknownSenders) if (u != null && !u.trim().isEmpty()) addHash(a, "unk", hash(salt() + "|u|" + pkg + "|" + u));
        }
        save();
        return true;
    }

    /** Закрытые часы (час счётчика уже прошёл к {@code nowMs}); отдаются один раз и стираются. Приложения без уведомлений не попадают. */
    public synchronized List<Closed> takeClosed(long nowMs) {
        JSONObject s = load();
        roll(s, nowMs);
        List<Closed> out = new ArrayList<>();
        JSONArray cl = s.optJSONArray("closed");
        for (int i = 0; cl != null && i < cl.length(); i++) {
            JSONObject o = cl.optJSONObject(i);
            if (o == null) continue;
            out.add(new Closed(o.optLong("h"), o.optString("p"), o.optInt("i"), o.optInt("c"), o.optInt("u")));
        }
        if (cl != null && cl.length() > 0) {
            put(s, "closed", new JSONArray());
            save();
        }
        return out;
    }

    /** Стереть всё (сбор выключен родителем): ничего накопленного не остаётся. */
    public synchronized void clear() {
        st = null;
        store.remove(K_STATE);
    }

    // --- внутреннее -----------------------------------------------------------------------------------------------------
    private void roll(JSONObject s, long nowMs) {
        long hour = nowMs / HOUR_MS * HOUR_MS;
        long cur = s.optLong("hour", 0);
        if (cur == 0) {
            put(s, "hour", hour);
            return;
        }
        if (hour <= cur) return;   // тот же час (или часы ушли назад: копим в прежний)
        JSONArray closed = s.optJSONArray("closed");
        if (closed == null) closed = new JSONArray();
        JSONObject apps = s.optJSONObject("apps");
        Iterator<String> it = apps.keys();
        while (it.hasNext()) {
            String pkg = it.next();
            JSONObject a = apps.optJSONObject(pkg);
            if (a == null || a.optInt("inc", 0) <= 0) continue;
            JSONArray conv = a.optJSONArray("conv"), unk = a.optJSONArray("unk");
            closed.put(obj("h", cur, "p", pkg, "i", a.optInt("inc"), "c", conv == null ? 0 : conv.length(), "u", unk == null ? 0 : unk.length()));
        }
        while (closed.length() > 200) closed = drop(closed);   // телефон долго не отдавал: старые отбрасываем
        put(s, "closed", closed);
        put(s, "apps", new JSONObject());
        put(s, "hour", hour);
    }

    private boolean duplicate(JSONObject s, String pkg, String conv, String text, String source, long nowMs) {
        JSONObject seen = s.optJSONObject("seen");
        String k = hash(pkg + "|" + (conv == null ? "" : conv) + "|" + text);
        String ka = hash("any|" + pkg + "|" + text);
        long prev = seen.optLong(k, -1);
        boolean dup = prev >= 0 && nowMs >= prev && nowMs - prev < DUP_MS;
        if (!dup) {
            long prevAny = seen.optLong(ka, -1);
            String prevSrc = seen.optString(ka + "s", null);
            dup = prevAny >= 0 && prevSrc != null && !prevSrc.equals(source) && nowMs >= prevAny && nowMs - prevAny < DUP_MS;
        }
        if (dup) return true;
        put(seen, k, nowMs);
        put(seen, ka, nowMs);
        put(seen, ka + "s", source);
        prune(seen, nowMs);
        return false;
    }

    /** Убрать устаревшее и держать не больше MAX_SEEN записей (метки источника «...s» идут вместе со своим хешем). */
    private void prune(JSONObject seen, long nowMs) {
        List<String> drop = new ArrayList<>();
        Iterator<String> it = seen.keys();
        int stamps = 0;
        while (it.hasNext()) {
            String key = it.next();
            if (key.endsWith("s") && key.length() == 65) continue;
            long t = seen.optLong(key, 0);
            if (nowMs - t >= DUP_MS || t > nowMs) drop.add(key);
            else stamps++;
        }
        for (String key : drop) {
            seen.remove(key);
            seen.remove(key + "s");
        }
        if (stamps > MAX_SEEN) {   // всё свежее и всё же слишком много: начинаем набор заново (хуже один лишний дубль, чем рост без предела)
            List<String> all = new ArrayList<>();
            Iterator<String> it2 = seen.keys();
            while (it2.hasNext()) all.add(it2.next());
            for (String key : all) seen.remove(key);
        }
    }

    private static void addHash(JSONObject a, String field, String h) {
        JSONArray arr = a.optJSONArray(field);
        if (arr == null) {
            arr = new JSONArray();
            put(a, field, arr);
        }
        String sh = h.substring(0, 16);
        for (int i = 0; i < arr.length(); i++) if (sh.equals(arr.optString(i))) return;
        if (arr.length() < MAX_SET) arr.put(sh);
    }

    private static JSONArray drop(JSONArray a) {
        JSONArray r = new JSONArray();
        for (int i = 1; i < a.length(); i++) r.put(a.opt(i));
        return r;
    }

    private String salt() {
        String s = store.get(K_SALT);
        if (s == null || s.isEmpty()) {
            byte[] b = new byte[12];
            new SecureRandom().nextBytes(b);
            StringBuilder h = new StringBuilder();
            for (byte x : b) h.append(String.format("%02x", x));
            s = h.toString();
            store.put(K_SALT, s);
        }
        return s;
    }

    private JSONObject load() {
        if (st != null) return st;
        String raw = store.get(K_STATE);
        try {
            st = raw == null ? new JSONObject() : new JSONObject(raw);
        } catch (JSONException e) {
            st = new JSONObject();   // испорченное состояние начинаем заново
        }
        if (st.optJSONObject("apps") == null) put(st, "apps", new JSONObject());
        if (st.optJSONObject("seen") == null) put(st, "seen", new JSONObject());
        return st;
    }

    private void save() {
        if (st != null) store.put(K_STATE, st.toString());
    }

    private static JSONObject obj(Object... kv) {
        JSONObject o = new JSONObject();
        for (int i = 0; i + 1 < kv.length; i += 2) put(o, (String) kv[i], kv[i + 1]);
        return o;
    }

    private static void put(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    static String hash(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder h = new StringBuilder();
            for (byte x : d) h.append(String.format("%02x", x));
            return h.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
