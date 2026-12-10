package org.ry007.agent.core;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Поиск опасных тем в одном тексте (ADR-013). Без состояния и без android.*: текст и словарь на входе, найденные темы на выходе.
 * Решение «поднимать ли флажок» (накопление, повтор, потолок) принимает {@link RedFlagEngine}.
 */
public final class RedFlagMatcher {
    private RedFlagMatcher() {}

    /** Найденное по одной теме в одном тексте. */
    public static final class Hit {
        public final String topic;
        public final int severity;
        /** Есть сильное совпадение: достаточно одного. */
        public final boolean strong;
        /** Сколько разных слабых правил сработало в этом тексте. */
        public final int weakRules;
        public final String ruleId;
        /** Фрагмент оригинала вокруг первого сильного (иначе первого) совпадения. */
        public final String fragment;

        Hit(String topic, int severity, boolean strong, int weakRules, String ruleId, String fragment) {
            this.topic = topic;
            this.severity = severity;
            this.strong = strong;
            this.weakRules = weakRules;
            this.ruleId = ruleId;
            this.fragment = fragment;
        }
    }

    public static final int FRAGMENT_MAX = 160;

    public static List<Hit> scan(String original, FlagDictionary dict) {
        List<Hit> hits = new ArrayList<>();
        if (original == null || original.trim().length() < 3) return hits;
        RedFlagText t = RedFlagText.of(original);
        if (t.norm.length() < 3) return hits;
        for (FlagDictionary.Topic topic : dict.topics) {
            FlagDictionary.Rule best = null;
            int bestStart = 0, bestEnd = 0;
            int weak = 0;
            for (FlagDictionary.Rule r : topic.rules) {
                Matcher m = r.pattern.matcher(t.norm);
                boolean found = false;
                while (m.find()) {
                    if (m.end() == m.start() || suppressed(t.norm, m.start(), m.end(), topic)) continue;
                    found = true;
                    if (best == null || (r.strong && !best.strong)) {
                        best = r;
                        bestStart = m.start();
                        bestEnd = m.end();
                    }
                    break;
                }
                if (found && !r.strong) weak++;
            }
            if (best == null) continue;
            boolean strong = best.strong;
            int sev = best.severity > 0 ? best.severity : topic.severity;
            hits.add(new Hit(topic.id, sev, strong, weak, best.id, t.fragment(original, bestStart, bestEnd, FRAGMENT_MAX)));
        }
        return hits;
    }

    /** Рядом с совпадением (в пределах окна темы) есть слово-исключение: «убил время», «сфоткай доску». */
    private static boolean suppressed(String norm, int start, int end, FlagDictionary.Topic topic) {
        if (topic.negative.isEmpty() || topic.negWindow <= 0) return false;
        int from = Math.max(0, start - topic.negWindow);
        int to = Math.min(norm.length(), end + topic.negWindow);
        String around = norm.substring(from, to);
        for (Pattern n : topic.negative) if (n.matcher(around).find()) return true;
        return false;
    }

    /** Имя группы из уведомления «вас добавили в группу», либо null. Работает по оригиналу (знаки нужны для кавычек). */
    public static String newGroupName(String original, FlagDictionary dict) {
        if (original == null || original.isEmpty()) return null;
        String text = original.length() > 400 ? original.substring(0, 400) : original;
        text = text.replace('Ё', 'е').replace('ё', 'е');
        for (Pattern p : dict.groupPatterns) {
            Matcher m = p.matcher(text);
            if (m.find()) {
                String name = null;
                try {
                    name = m.group("name");
                } catch (IllegalArgumentException e) {
                    // у правила нет именованной группы: имя неизвестно, но сам факт добавления есть
                }
                name = name == null ? "" : RedFlagText.clean(name).replaceAll("[»\"”“]+$", "").trim();
                return name.length() > 60 ? name.substring(0, 60) : name;
            }
        }
        return null;
    }
}
