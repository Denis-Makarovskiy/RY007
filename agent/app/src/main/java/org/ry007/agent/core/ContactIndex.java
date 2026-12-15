package org.ry007.agent.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Список контактов телефона для вывода «этот человек не из контактов» (ADR-013). Чистая логика: имена и номера читает
 * Android-часть ({@code ContactsContract}), здесь только нормализация и сравнение. В память попадает минимум: нормализованные
 * имена и «хвосты» номеров; на сервер ничего из этого не уходит.
 * <p>Имена сравниваются без регистра, без {@code ё}, без знаков и эмодзи, по словам и без учёта порядка: «Анна Каренина» известна под
 * «Каренина Анна», под «Анна» и под «Анна К.». Номера сравниваются по последним 10 цифрам (+7 и 8 в начале не мешают).
 * RY007-ASSUMPTION: прозвища и переводы имён («Мама» и «Mom») не угадываем; лучше лишний редкий сигнал, чем пропуск.
 */
public final class ContactIndex {
    public static final int MAX_CONTACTS = 20000;
    private static final int PHONE_KEY_DIGITS = 10;

    private final Set<String> names = new HashSet<>();
    private final List<String[]> nameTokens = new ArrayList<>();
    private final Set<String> phones = new HashSet<>();
    /** Ключ номера -> отображаемое имя (для событий связи, ADR-017 п. 5); только в памяти телефона. */
    private final java.util.Map<String, String> phoneNames = new java.util.HashMap<>();

    private ContactIndex() {}

    /** Имя и номера из пар «имя, номер» (одна строка телефонной таблицы контактов): и для сравнения, и для поиска имени по номеру. */
    public static ContactIndex of(Collection<String> displayNames, Collection<String> phoneNumbers, Collection<String[]> namePhonePairs) {
        ContactIndex ix = of(displayNames, phoneNumbers);
        if (namePhonePairs != null) {
            for (String[] p : namePhonePairs) {
                if (p == null || p.length < 2 || ix.phoneNames.size() >= MAX_CONTACTS * 2) continue;
                String k = phoneKey(p[1]);
                String n = p[0] == null ? "" : p[0].trim();
                if (k != null && !n.isEmpty() && !ix.phoneNames.containsKey(k)) ix.phoneNames.put(k, n);
            }
        }
        return ix;
    }

    /** Имя контакта по номеру или null (номера нет в контактах, номер негоден). */
    public String nameForNumber(String number) {
        String k = phoneKey(number);
        return k == null ? null : phoneNames.get(k);
    }

    public static ContactIndex of(Collection<String> displayNames, Collection<String> phoneNumbers) {
        ContactIndex ix = new ContactIndex();
        if (displayNames != null) {
            for (String n : displayNames) {
                if (ix.nameTokens.size() >= MAX_CONTACTS) break;
                String norm = normName(n);
                if (norm.isEmpty() || !ix.names.add(norm)) continue;
                ix.nameTokens.add(norm.split(" "));
            }
        }
        if (phoneNumbers != null) {
            for (String p : phoneNumbers) {
                if (ix.phones.size() >= MAX_CONTACTS * 2) break;
                String k = phoneKey(p);
                if (k != null) ix.phones.add(k);
            }
        }
        return ix;
    }

    public int size() {
        return names.size() + phones.size();
    }

    /** Нижний регистр, е вместо ё, только буквы и цифры, слова через один пробел. */
    public static String normName(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        boolean space = true;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == 'ё' || c == 'Ё') c = 'е';
            c = Character.toLowerCase(c);
            if (Character.isLetterOrDigit(c) && !Character.isSurrogate(c)) {
                b.append(c);
                space = false;
            } else if (!space) {
                b.append(' ');
                space = true;
            }
        }
        return b.toString().trim();
    }

    /** Телефон ли это: только цифры и знаки номера, не меньше шести цифр. */
    public static boolean looksLikePhone(String s) {
        if (s == null) return false;
        int digits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isDigit(c)) digits++;
            else if (c != '+' && c != '-' && c != '(' && c != ')' && c != '.' && !Character.isSpaceChar(c) && !Character.isWhitespace(c)) return false;
        }
        return digits >= 6;
    }

    /** Ключ номера: последние 10 цифр (или все, если их 6-9); null, если цифр меньше шести. */
    public static String phoneKey(String s) {
        if (s == null) return null;
        StringBuilder d = new StringBuilder();
        for (int i = 0; i < s.length(); i++) if (Character.isDigit(s.charAt(i))) d.append(s.charAt(i));
        if (d.length() < 6) return null;
        return d.length() > PHONE_KEY_DIGITS ? d.substring(d.length() - PHONE_KEY_DIGITS) : d.toString();
    }

    /** Знаем ли этого отправителя. Пустое или нераспознаваемое имя считается «известным»: без основания не сигналим. */
    public boolean isKnown(String title) {
        if (looksLikePhone(title)) {
            String k = phoneKey(title);
            return k == null || phones.contains(k);
        }
        String n = normName(title);
        if (n.isEmpty()) return true;
        if (names.contains(n)) return true;
        String[] t = n.split(" ");
        for (String[] c : nameTokens) {
            if (subset(t, c) || subset(c, t)) return true;
        }
        return false;
    }

    /** Все слова {@code a} есть среди слов {@code b} (слово из 1-2 знаков считается инициалом: «к» подходит к «каренина»). */
    private static boolean subset(String[] a, String[] b) {
        for (String x : a) {
            boolean ok = false;
            for (String y : b) {
                if (x.equals(y) || (x.length() <= 2 && y.startsWith(x) && y.length() > x.length())) {
                    ok = true;
                    break;
                }
            }
            if (!ok) return false;
        }
        return true;
    }
}
