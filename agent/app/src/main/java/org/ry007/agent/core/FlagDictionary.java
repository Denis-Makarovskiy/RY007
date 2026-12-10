package org.ry007.agent.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Словарь красных флажков (ADR-013): темы, правила со сленгом на русском, английском и сербском, исключения, правила «добавили в
 * группу». Лежит ресурсом агента {@code ry007_red_flags_dict.json}, у него есть версия. Разбор отделён от поиска: позже сервер
 * сможет присылать подписанные обновления словаря, тогда достаточно вызвать {@link #parse(String)} на проверенном тексте
 * (RY007-ASSUMPTION: сейчас такой доставки нет, словарь обновляется вместе с агентом). Плохое правило пропускается и считается
 * в {@link #badRules}; негодный JSON даёт исключение, а не пустой словарь.
 */
public final class FlagDictionary {
    public static final String RESOURCE = "/ry007_red_flags_dict.json";
    // Без Pattern.UNICODE_CHARACTER_CLASS: Android (ICU) этот флаг не поддерживает и бросает IllegalArgumentException, из-за чего
    // на телефоне не загружался весь словарь (rf_dict_bad:load_failed, v0.1.6). \\w и \\b переписываются в {@link #portable}
    // в явные классы Unicode, одинаковые на JVM и на Android.
    private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
    private static final String WORD = "\\p{L}\\p{N}_";
    private static final String BOUNDARY = "(?:(?<=[" + WORD + "])(?![" + WORD + "])|(?<![" + WORD + "])(?=[" + WORD + "]))";

    /** Переписывает \\w, \\W и \\b в классы Unicode: на JVM без флага они только ASCII, на Android флага нет. */
    static String portable(String re) {
        StringBuilder out = new StringBuilder(re.length() + 32);
        boolean inClass = false;
        for (int i = 0; i < re.length(); i++) {
            char ch = re.charAt(i);
            if (ch == '\\' && i + 1 < re.length()) {
                char n = re.charAt(++i);
                if (n == 'w') out.append(inClass ? WORD : "[" + WORD + "]");
                else if (n == 'W' && !inClass) out.append("[^" + WORD + "]");
                else if (n == 'b' && !inClass) out.append(BOUNDARY);
                else out.append(ch).append(n);
                continue;
            }
            if (ch == '[' && !inClass) inClass = true;
            else if (ch == ']' && inClass) inClass = false;
            out.append(ch);
        }
        return out.toString();
    }

    public static final class Rule {
        public final String id;
        public final Pattern pattern;
        /** Одного такого совпадения достаточно. Слабое копится до порога темы. */
        public final boolean strong;
        /** Серьёзность правила (1-3), 0 — как у темы. */
        public final int severity;

        Rule(String id, Pattern pattern, boolean strong, int severity) {
            this.id = id;
            this.pattern = pattern;
            this.strong = strong;
            this.severity = severity;
        }
    }

    public static final class Topic {
        public final String id;
        public final int severity;
        /** Сколько слабых совпадений за {@link #windowHours} часов в одной беседе поднимают флажок. */
        public final int threshold;
        /** Порог, когда отправитель не из контактов (0 — как {@link #threshold}). */
        public final int unknownThreshold;
        public final int windowHours;
        public final int cooldownMinutes;
        public final List<Rule> rules;
        public final List<Pattern> negative;
        public final int negWindow;

        Topic(String id, int severity, int threshold, int unknownThreshold, int windowHours, int cooldownMinutes, List<Rule> rules,
              List<Pattern> negative, int negWindow) {
            this.id = id;
            this.severity = severity;
            this.threshold = threshold;
            this.unknownThreshold = unknownThreshold;
            this.windowHours = windowHours;
            this.cooldownMinutes = cooldownMinutes;
            this.rules = Collections.unmodifiableList(rules);
            this.negative = Collections.unmodifiableList(negative);
            this.negWindow = negWindow;
        }

        public int thresholdFor(boolean senderUnknown) {
            return senderUnknown && unknownThreshold > 0 ? unknownThreshold : threshold;
        }
    }

    public final int version;
    public final List<Topic> topics;
    /** Правила «подростка добавили в группу или чат»: имя группы в именованной группе {@code name}. Работают по оригиналу в нижнем регистре. */
    public final List<Pattern> groupPatterns;
    public final Pattern systemTitles;
    public final Pattern serviceSender;
    /** Сколько правил не разобралось (негодное регулярное выражение); ноль в исправном словаре. */
    public final int badRules;

    private FlagDictionary(int version, List<Topic> topics, List<Pattern> groups, Pattern systemTitles, Pattern serviceSender, int badRules) {
        this.version = version;
        this.topics = Collections.unmodifiableList(topics);
        this.groupPatterns = Collections.unmodifiableList(groups);
        this.systemTitles = systemTitles;
        this.serviceSender = serviceSender;
        this.badRules = badRules;
    }

    public Topic topic(String id) {
        for (Topic t : topics) if (t.id.equals(id)) return t;
        return null;
    }

    /** Словарь из ресурсов агента. @throws IllegalStateException ресурса нет или он негоден */
    public static FlagDictionary loadBundled() {
        try (InputStream in = FlagDictionary.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IllegalStateException("словарь красных флажков не найден в ресурсах");
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return parse(new String(bo.toByteArray(), StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            throw new IllegalStateException("словарь красных флажков не читается", e);
        }
    }

    /** Разбор словаря. Это же точка, куда придёт подписанное обновление словаря с сервера (после проверки подписи). */
    public static FlagDictionary parse(String json) throws JSONException {
        JSONObject o = new JSONObject(json);
        int version = o.getInt("version");
        if (version < 1) throw new JSONException("version");
        int[] bad = {0};
        List<Topic> topics = new ArrayList<>();
        JSONArray ta = o.getJSONArray("topics");
        for (int i = 0; i < ta.length(); i++) {
            JSONObject t = ta.getJSONObject(i);
            List<Rule> rules = new ArrayList<>();
            JSONArray ra = t.getJSONArray("rules");
            for (int k = 0; k < ra.length(); k++) {
                JSONObject r = ra.getJSONObject(k);
                Pattern p = compile(r.getString("re"), bad);
                if (p != null) rules.add(new Rule(r.getString("id"), p, r.optBoolean("strong", false), clampSev(r.optInt("sev", 0), true)));
            }
            List<Pattern> neg = new ArrayList<>();
            JSONArray na = t.optJSONArray("negative");
            if (na != null) for (int k = 0; k < na.length(); k++) {
                Pattern p = compile(na.getString(k), bad);
                if (p != null) neg.add(p);
            }
            topics.add(new Topic(t.getString("id"), clampSev(t.getInt("severity"), false), Math.max(1, t.optInt("threshold", 1)),
                    Math.max(0, t.optInt("unknown_threshold", 0)), Math.max(1, t.optInt("window_h", 24)),
                    Math.max(1, t.optInt("cooldown_min", 60)), rules, neg, Math.max(0, t.optInt("neg_window", 0))));
        }
        List<Pattern> groups = new ArrayList<>();
        JSONArray ga = o.optJSONArray("groups");
        if (ga != null) for (int i = 0; i < ga.length(); i++) {
            Pattern p = compile(ga.getJSONObject(i).getString("re"), bad);
            if (p != null) groups.add(p);
        }
        Pattern sys = compile(o.optString("system_titles", ""), bad);
        Pattern svc = compileCase(o.optString("service_sender", ""), bad);
        return new FlagDictionary(version, topics, groups, sys, svc, bad[0]);
    }

    private static int clampSev(int s, boolean allowZero) {
        if (s == 0 && allowZero) return 0;
        return Math.max(1, Math.min(3, s));
    }

    private static Pattern compile(String re, int[] bad) {
        if (re == null || re.isEmpty()) return null;
        try {
            return Pattern.compile(portable(re), FLAGS);
        } catch (IllegalArgumentException e) {   // PatternSyntaxException и неподдержанные флаги
            bad[0]++;
            return null;
        }
    }

    /** Без CASE_INSENSITIVE: «имя из заглавных» и есть признак служебного отправителя. */
    private static Pattern compileCase(String re, int[] bad) {
        if (re == null || re.isEmpty()) return null;
        try {
            return Pattern.compile(portable(re));
        } catch (IllegalArgumentException e) {
            bad[0]++;
            return null;
        }
    }
}
