package org.ry007.agent.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Нормализация текста перед поиском красных флажков (ADR-013). Чистая логика без android.*.
 * <ul>
 *   <li>нижний регистр, {@code ё} как {@code е}, диакритика сербской латиницы (č ć š ž đ) как простая латиница;</li>
 *   <li>всё, что не буква и не цифра (знаки, эмодзи, управляющие), становится пробелом, пробелы схлопываются;</li>
 *   <li>буквы вразнобой по одной ({@code с.у.и.ц.и.д}, {@code с у и ц и д}, четыре и более подряд) склеиваются в слово;</li>
 *   <li>в слове, где есть кириллица, похожие латинские буквы читаются как кириллица ({@code суицuд}), а в словах из букв цифры-замены
 *       читаются как буквы ({@code 0} как о, {@code 3} как з или e, {@code 4} как ч или a, {@code 6} как б);</li>
 *   <li>повтор одной буквы три и более раза подряд сжимается до одной ({@code суууицид}, {@code дааааа}).</li>
 * </ul>
 * {@link #map} связывает каждый знак нормализованного текста с позицией в исходном: по ней вырезается фрагмент из оригинала.
 */
public final class RedFlagText {
    public final String norm;
    /** {@code map[i]} — индекс знака исходного текста, из которого получился знак {@code norm[i]}. */
    public final int[] map;
    public final int originalLength;

    private RedFlagText(String norm, int[] map, int originalLength) {
        this.norm = norm;
        this.map = map;
        this.originalLength = originalLength;
    }

    private static final String LATIN_LIKE = "acepoxykmthb";
    private static final String CYR_LIKE = "асерохукмтнв";
    private static final int MAX_INPUT = 4000;

    private static boolean isCyr(char c) {
        return (c >= 'а' && c <= 'я') || c == 'ё' || (c >= 'ѐ' && c <= 'џ') || (c >= 'ә' && c <= 'ӹ');
    }

    private static boolean isLat(char c) {
        return c >= 'a' && c <= 'z';
    }

    private static char lower(char c) {
        if (c == 'ё' || c == 'Ё') return 'е';
        char l = Character.toLowerCase(c);
        switch (l) {
            case 'č': case 'ć': return 'c';
            case 'š': return 's';
            case 'ž': return 'z';
            case 'đ': return 'd';
            default: return l;
        }
    }

    /** Один знак слова и его позиция в оригинале. */
    private static final class Tok {
        final StringBuilder text = new StringBuilder();
        final List<Integer> pos = new ArrayList<>();
    }

    public static RedFlagText of(String original) {
        String src = original == null ? "" : original;
        if (src.length() > MAX_INPUT) src = src.substring(0, MAX_INPUT);
        // 1. слова: подряд идущие буквы и цифры
        List<Tok> toks = new ArrayList<>();
        Tok cur = null;
        for (int i = 0; i < src.length(); i++) {
            char c = lower(src.charAt(i));
            if (isInvisible(c)) continue;   // нулевая ширина внутри слова не разрывает его
            boolean word = Character.isLetterOrDigit(c) && !Character.isSurrogate(c);
            if (word) {
                if (cur == null) {
                    cur = new Tok();
                    toks.add(cur);
                }
                cur.text.append(c);
                cur.pos.add(i);
            } else {
                cur = null;
            }
        }
        // 2. склейка одиночных букв (4 и более подряд)
        List<Tok> joined = new ArrayList<>();
        for (int i = 0; i < toks.size(); ) {
            int j = i;
            while (j < toks.size() && toks.get(j).text.length() == 1 && Character.isLetter(toks.get(j).text.charAt(0))) j++;
            if (j - i >= 4) {
                Tok m = new Tok();
                for (int k = i; k < j; k++) {
                    m.text.append(toks.get(k).text);
                    m.pos.addAll(toks.get(k).pos);
                }
                joined.add(m);
                i = j;
            } else {
                joined.add(toks.get(i));
                i++;
            }
        }
        // 3. подмена похожих знаков и сжатие повторов, сборка строки
        StringBuilder out = new StringBuilder();
        List<Integer> map = new ArrayList<>();
        for (Tok t : joined) {
            fix(t);
            if (out.length() > 0) {
                out.append(' ');
                map.add(map.get(map.size() - 1));
            }
            for (int k = 0; k < t.text.length(); ) {
                char c = t.text.charAt(k);
                int e = k;
                while (e < t.text.length() && t.text.charAt(e) == c) e++;
                int run = e - k;
                int keep = run >= 3 && Character.isLetter(c) ? 1 : run;   // три и более одинаковых букв подряд: оставляем одну (цифры не трогаем)
                for (int q = 0; q < keep; q++) {
                    out.append(c);
                    map.add(t.pos.get(k + q));
                }
                k = e;
            }
        }
        int[] arr = new int[map.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = map.get(i);
        return new RedFlagText(out.toString(), arr, src.length());
    }

    /** Подмена в одном слове: латиница под кириллицу и цифры под буквы. Слова только из цифр не трогаются (телефоны, числа). */
    private static void fix(Tok t) {
        String s = t.text.toString();
        int letters = 0, cyr = 0, lat = 0, digits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetter(c)) {
                letters++;
                if (isCyr(c)) cyr++;
                else if (isLat(c)) lat++;
            } else if (Character.isDigit(c)) {
                digits++;
            }
        }
        if (letters < 3) return;
        StringBuilder b = new StringBuilder(s.length());
        boolean cyrWord = cyr > 0 && cyr >= lat;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (cyrWord && isLat(c)) {
                int k = LATIN_LIKE.indexOf(c);
                b.append(k >= 0 ? CYR_LIKE.charAt(k) : c);
            } else if (Character.isDigit(c) && digits <= letters / 2) {
                b.append(digitAs(c, cyrWord));
            } else {
                b.append(c);
            }
        }
        t.text.setLength(0);
        t.text.append(b);
    }

    private static char digitAs(char d, boolean cyrillic) {
        switch (d) {
            case '0': return cyrillic ? 'о' : 'o';
            case '3': return cyrillic ? 'з' : 'e';
            case '4': return cyrillic ? 'ч' : 'a';
            case '6': return cyrillic ? 'б' : 'b';
            case '1': return cyrillic ? d : 'i';
            case '5': return cyrillic ? d : 's';
            case '7': return cyrillic ? d : 't';
            default: return d;
        }
    }

    /**
     * Короткий фрагмент оригинала вокруг найденного места (в знаках нормализованного текста): не длиннее {@code max} знаков,
     * управляющие знаки и переводы строк заменены пробелом, обрезка по границе слова с многоточием. Весь остальной текст не уходит.
     */
    public String fragment(String original, int normStart, int normEnd, int max) {
        String src = original == null ? "" : original;
        if (src.length() > MAX_INPUT) src = src.substring(0, MAX_INPUT);
        if (map.length == 0 || src.isEmpty()) return "";
        int ns = Math.max(0, Math.min(normStart, map.length - 1));
        int ne = Math.max(ns, Math.min(normEnd - 1, map.length - 1));
        int from = map[ns];
        int to = Math.min(src.length(), map[ne] + 1);
        int matchLen = Math.max(1, to - from);
        int room = Math.max(0, max - Math.min(matchLen, max));
        int start = Math.max(0, from - room / 2);
        int end = Math.min(src.length(), to + (room - (from - start)));
        start = Math.max(0, Math.min(start, end - Math.min(max, end)));   // если справа не хватило места, добираем слева
        // не режем слово посередине (кроме самого совпадения)
        while (start > 0 && start < from && !Character.isWhitespace(src.charAt(start - 1))) start++;
        while (end < src.length() && end > to && !Character.isWhitespace(src.charAt(end))) end--;
        String s = clean(src.substring(start, end));
        boolean left = start > 0, right = end < src.length();
        int budget = max - (left ? 1 : 0) - (right ? 1 : 0);
        if (s.length() > budget) s = s.substring(0, Math.max(0, budget)).trim();
        return (left ? "…" : "") + s + (right ? "…" : "");
    }

    private static boolean isInvisible(char c) {
        return (c >= '\u200b' && c <= '\u200f') || (c >= '\u202a' && c <= '\u202e') || (c >= '\u2066' && c <= '\u2069') || c == '\ufeff';
    }

    /** Убирает управляющие и невидимые знаки, схлопывает пробелы. */
    public static String clean(String s) {
        StringBuilder b = new StringBuilder(s.length());
        boolean space = true;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (isInvisible(c)) continue;   // знаки направления и нулевой ширины пропадают, не оставляя пробела
            boolean bad = Character.isWhitespace(c) || Character.isISOControl(c);
            if (bad) {
                if (!space) b.append(' ');
                space = true;
            } else {
                b.append(c);
                space = false;
            }
        }
        return b.toString().trim();
    }
}
