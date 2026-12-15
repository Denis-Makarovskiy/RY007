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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Решение «поднимать ли красный флажок» (ADR-013): поверх {@link RedFlagMatcher} добавляет накопление слабых совпадений,
 * повтор (одна тема в одной беседе одного приложения не чаще раза за паузу), суточные потолки и сигналы «незнакомый контакт» и
 * «новая группа» (раз на нового отправителя и группу в приложении). Чистая логика без android.*: время передаётся снаружи (серверное
 * «сейчас» агента), состояние лежит в {@link KeyValueStore}. Беседа в состоянии и в событии представлена солёным хешем, имён там нет.
 * <p>Потоки: вызовы сериализованы (служба уведомлений и служба специальных возможностей живут в разных потоках).
 * RY007-ASSUMPTION: сутки для потолков считаются по UTC: часовой пояс семьи агенту неизвестен; для потолка это не важно.
 */
public final class RedFlagEngine {
    public static final String KEY_STATE = "rf_state_v1";
    public static final long DAY_MS = 86_400_000L;
    /** Всего флажков по текстам за сутки (кроме суицида и самоповреждения: у него свой, больший потолок). */
    public static final int DAILY_CAP = 30;
    public static final int SUICIDE_DAILY_CAP = 100;
    /** Один и тот же текст в одной беседе не разбирается повторно в течение этого времени (уведомления обновляются и дублируются). */
    public static final long SEEN_MS = 10 * 60_000L;
    private static final int MAX_SEEN = 512, MAX_COOL = 200, MAX_ACC = 100, MAX_SENDERS = 500, MAX_GROUPS = 200, MAX_NAME = 80;

    public static final String SUICIDE = "suicide_selfharm";
    public static final String UNKNOWN_CONTACT = "unknown_contact";
    public static final String NEW_GROUP = "new_group";

    /** Флажок к отправке. */
    public static final class Detection {
        public final String topic;
        public final int severity;
        public final String app;
        public final String fragment;
        public final String conversationRef;
        /** Подростку показать экран поддержки (суицид и самоповреждение). */
        public final boolean support;

        Detection(String topic, int severity, String app, String fragment, String conversationRef) {
            this.topic = topic;
            this.severity = severity;
            this.app = app;
            this.fragment = fragment;
            this.conversationRef = conversationRef;
            this.support = SUICIDE.equals(topic);
        }
    }

    public static final class Result {
        public final List<Detection> detections = new ArrayList<>();
        /** Темы, по которым флажок не поднят из-за суточного потолка (для события rf_flag_capped). */
        public final List<String> capped = new ArrayList<>();
        /** Сколько совпадений погасили пауза и повтор (не флажок, а счётчик петли обратной связи). */
        public int suppressed;
    }

    private final KeyValueStore store;
    private final FlagDictionary dict;
    private final Map<String, Long> seen = new LinkedHashMap<>();
    private final Map<String, String> seenSource = new java.util.HashMap<>();   // источник последнего показа текста (для дублей между источниками)
    private JSONObject state;
    private boolean dirty;

    public RedFlagEngine(KeyValueStore store, FlagDictionary dict) {
        this.store = store;
        this.dict = dict;
    }

    public FlagDictionary dictionary() {
        return dict;
    }

    // --- тексты ----------------------------------------------------------------------------------------------------
    /**
     * @param convKey       устойчивый признак беседы (заголовок беседы, ключ уведомления...), в событие уходит только его хеш
     * @param senderUnknown отправитель точно не из контактов (понижает порог накопления у тем, где так задано)
     */
    public synchronized Result onText(RedFlagsPolicy policy, String app, String convKey, boolean senderUnknown, String text, long nowMs) {
        return onText(policy, app, convKey, senderUnknown, text, nowMs, "");
    }

    /**
     * @param source откуда текст (notif | a11y_notif | screen ...): один и тот же текст от другого источника за 10 минут это дубль,
     *               даже если название беседы у источников записано по-разному (уведомление и экран одного чата)
     */
    public synchronized Result onText(RedFlagsPolicy policy, String app, String convKey, boolean senderUnknown, String text, long nowMs,
                                      String source) {
        Result res = new Result();
        if (policy == null || !policy.watches(app) || text == null || text.trim().length() < 3) return res;
        String conv = convKey == null ? "" : convKey;
        if (alreadySeen(app, conv, text, nowMs, source == null ? "" : source)) return res;
        List<RedFlagMatcher.Hit> hits = RedFlagMatcher.scan(text, dict);
        if (hits.isEmpty()) return res;
        JSONObject st = load(nowMs);
        String ref = ref(st, app, conv);
        for (RedFlagMatcher.Hit hit : hits) {
            FlagDictionary.Topic topic = dict.topic(hit.topic);
            if (topic == null) continue;
            String key = app + "|" + hit.topic + "|" + ref;
            long windowMs = topic.windowHours * 3_600_000L;
            boolean eligible = hit.strong;
            if (!eligible) {
                int prior = pruneAndCount(st, key, nowMs, windowMs);
                eligible = hit.weakRules >= topic.thresholdFor(senderUnknown) || prior + 1 >= topic.thresholdFor(senderUnknown);
                if (!eligible) {
                    addAcc(st, key, nowMs);   // копим: этого одного мало
                    continue;
                }
            }
            long last = cooldownOf(st, key);
            if (last > 0 && nowMs >= last && nowMs - last < topic.cooldownMinutes * 60_000L) {
                res.suppressed++;
                continue;
            }
            boolean suicide = SUICIDE.equals(hit.topic);
            if (st.optInt("count", 0) >= (suicide ? SUICIDE_DAILY_CAP : DAILY_CAP)) {
                res.capped.add(hit.topic);
                continue;
            }
            put(st, "count", st.optInt("count", 0) + 1);
            setCooldown(st, key, nowMs);
            clearAcc(st, key);
            int sev = hit.strong ? hit.severity : Math.min(hit.severity, 2);
            res.detections.add(new Detection(hit.topic, sev, app, hit.fragment, ref));
        }
        if (dirty) save();
        return res;
    }

    // --- незнакомый контакт и новая группа ---------------------------------------------------------------------------
    /**
     * Пишет человек, которого нет в контактах телефона. Раз на нового отправителя в приложении, не больше {@code unknownDailyCap}
     * в сутки вместе с «новой группой».
     * @param contacts список контактов; null — читать контакты нельзя (право не выдано): сигналов нет, а не «все незнакомые»
     */
    public synchronized Result onSender(RedFlagsPolicy policy, ContactIndex contacts, String app, String senderTitle, long nowMs) {
        Result res = new Result();
        if (policy == null || !policy.watches(app) || contacts == null || senderTitle == null) return res;
        String title = RedFlagText.clean(senderTitle);
        if (title.isEmpty()) return res;
        if (title.length() > MAX_NAME) title = title.substring(0, MAX_NAME).trim();
        if (isServiceSender(policy, app, title)) return res;
        if (contacts.isKnown(title)) return res;
        String id = ContactIndex.looksLikePhone(title) ? "p:" + ContactIndex.phoneKey(title) : "n:" + ContactIndex.normName(title);
        JSONObject st = load(nowMs);
        String h = hash(st.optString("salt") + "|s|" + app + "|" + id);
        if (listHas(st, "senders", h)) return res;
        if (st.optInt("ucount", 0) >= policy.unknownDailyCap) {
            res.capped.add(UNKNOWN_CONTACT);
            return res;
        }
        listAdd(st, "senders", h, MAX_SENDERS);
        put(st, "ucount", st.optInt("ucount", 0) + 1);
        res.detections.add(new Detection(UNKNOWN_CONTACT, 1, app, title, ref(st, app, "sender:" + id)));
        if (dirty) save();
        return res;
    }

    /** Уведомление «вас добавили в группу или чат» (русский и английский). Раз на новую группу в приложении. */
    public synchronized Result onGroupNotice(RedFlagsPolicy policy, String app, String noticeText, long nowMs) {
        Result res = new Result();
        if (policy == null || !policy.watches(app) || noticeText == null) return res;
        String name = RedFlagMatcher.newGroupName(noticeText, dict);
        if (name == null) return res;
        JSONObject st = load(nowMs);
        String h = hash(st.optString("salt") + "|g|" + app + "|" + ContactIndex.normName(name.isEmpty() ? noticeText : name));
        if (listHas(st, "groups", h)) return res;
        if (st.optInt("ucount", 0) >= policy.unknownDailyCap) {
            res.capped.add(NEW_GROUP);
            return res;
        }
        listAdd(st, "groups", h, MAX_GROUPS);
        put(st, "ucount", st.optInt("ucount", 0) + 1);
        String frag = RedFlagText.clean(noticeText);
        if (frag.length() > RedFlagMatcher.FRAGMENT_MAX) frag = frag.substring(0, RedFlagMatcher.FRAGMENT_MAX - 1).trim() + "…";
        res.detections.add(new Detection(NEW_GROUP, 1, app, frag, ref(st, app, "group:" + h)));
        if (dirty) save();
        return res;
    }

    /** Отправитель точно не из контактов (и не служба, не системный заголовок): понижает порог накопления у слабых совпадений. */
    public boolean senderIsUnknown(RedFlagsPolicy policy, ContactIndex contacts, String app, String senderTitle) {
        if (contacts == null || senderTitle == null) return false;
        String title = RedFlagText.clean(senderTitle);
        if (title.isEmpty() || isServiceSender(policy, app, title)) return false;
        return !contacts.isKnown(title);
    }

    /** Отправитель-служба (банк, магазин): буквенное имя в SMS или короткий цифровой номер. Они не «незнакомый контакт». */
    boolean isServiceSender(RedFlagsPolicy policy, String app, String title) {
        if (dict.systemTitles != null && dict.systemTitles.matcher(ContactIndex.normName(title)).matches()) return true;
        if (!RedFlagsPolicy.SMS_PACKAGES.contains(app)) return false;
        if (dict.serviceSender != null && dict.serviceSender.matcher(title).matches() && !ContactIndex.looksLikePhone(title)) return true;
        return title.matches("^[0-9]{1,5}$");
    }

    // --- состояние -------------------------------------------------------------------------------------------------
    private boolean alreadySeen(String app, String conv, String text, long nowMs, String source) {
        String k = hash(app + "|" + conv + "|" + text);
        String ka = hash("any|" + app + "|" + text);   // тот же текст без беседы: ловит дубль от другого источника
        Long prev = seen.get(k);
        boolean dup = prev != null && nowMs >= prev && nowMs - prev < SEEN_MS;
        if (!dup) {
            Long prevAny = seen.get(ka);
            String prevSrc = seenSource.get(ka);
            dup = prevAny != null && prevSrc != null && !prevSrc.equals(source) && nowMs >= prevAny && nowMs - prevAny < SEEN_MS;
        }
        if (dup) return true;
        remember(k, nowMs);
        remember(ka, nowMs);
        seenSource.put(ka, source);
        return false;
    }

    private void remember(String k, long nowMs) {
        seen.remove(k);
        seen.put(k, nowMs);
        if (seen.size() > MAX_SEEN) {
            Iterator<String> it = seen.keySet().iterator();
            String old = it.next();
            it.remove();
            seenSource.remove(old);
        }
    }

    private JSONObject load(long nowMs) {
        if (state == null) {
            String raw = store.get(KEY_STATE);
            try {
                state = raw == null ? new JSONObject() : new JSONObject(raw);
            } catch (JSONException e) {
                state = new JSONObject();   // испорченное состояние начинаем заново: хуже потерять паузы, чем встать
            }
        }
        long day = nowMs / DAY_MS;
        if (state.optString("salt").isEmpty()) {
            byte[] b = new byte[12];
            new SecureRandom().nextBytes(b);
            put(state, "salt", hex(b));
        }
        if (state.optLong("day", -1) != day) {
            put(state, "day", day);
            put(state, "count", 0);
            put(state, "ucount", 0);
        }
        if (dirty) save();
        return state;
    }

    private void save() {
        dirty = false;
        try {
            store.put(KEY_STATE, state.toString());
        } catch (RuntimeException e) {
            // не удалось записать: работаем дальше из памяти
        }
    }

    private void put(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
            dirty = true;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private long cooldownOf(JSONObject st, String key) {
        JSONObject c = st.optJSONObject("cool");
        return c == null ? 0 : c.optLong(key, 0);
    }

    private void setCooldown(JSONObject st, String key, long nowMs) {
        JSONObject c = st.optJSONObject("cool");
        if (c == null) c = new JSONObject();
        put(c, key, nowMs);
        trim(c, MAX_COOL);
        put(st, "cool", c);
    }

    private int pruneAndCount(JSONObject st, String key, long nowMs, long windowMs) {
        JSONObject acc = st.optJSONObject("acc");
        JSONArray a = acc == null ? null : acc.optJSONArray(key);
        if (a == null) return 0;
        JSONArray kept = new JSONArray();
        for (int i = 0; i < a.length(); i++) {
            long t = a.optLong(i, 0);
            if (t > 0 && nowMs >= t && nowMs - t < windowMs) kept.put(t);
        }
        if (kept.length() != a.length()) {
            put(acc, key, kept);
        }
        return kept.length();
    }

    private void addAcc(JSONObject st, String key, long nowMs) {
        JSONObject acc = st.optJSONObject("acc");
        if (acc == null) acc = new JSONObject();
        JSONArray a = acc.optJSONArray(key);
        if (a == null) a = new JSONArray();
        a.put(nowMs);
        put(acc, key, a);
        trim(acc, MAX_ACC);
        put(st, "acc", acc);
    }

    private void clearAcc(JSONObject st, String key) {
        JSONObject acc = st.optJSONObject("acc");
        if (acc != null && acc.has(key)) {
            acc.remove(key);
            dirty = true;
        }
    }

    /** Оставляет не больше {@code max} ключей: лишние (по порядку обхода) убираются. */
    private static void trim(JSONObject o, int max) {
        while (o.length() > max) {
            Iterator<String> it = o.keys();
            if (!it.hasNext()) return;
            o.remove(it.next());
        }
    }

    private boolean listHas(JSONObject st, String name, String h) {
        JSONArray a = st.optJSONArray(name);
        if (a == null) return false;
        for (int i = 0; i < a.length(); i++) if (h.equals(a.optString(i))) return true;
        return false;
    }

    private void listAdd(JSONObject st, String name, String h, int max) {
        JSONArray a = st.optJSONArray(name);
        JSONArray out = new JSONArray();
        int from = a == null ? 0 : Math.max(0, a.length() - (max - 1));
        if (a != null) for (int i = from; i < a.length(); i++) out.put(a.optString(i));
        out.put(h);
        put(st, name, out);
    }

    private String ref(JSONObject st, String app, String conv) {
        return hash(st.optString("salt") + "|c|" + app + "|" + conv).substring(0, 16);
    }

    static String hash(String s) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x));
        return sb.toString();
    }
}
