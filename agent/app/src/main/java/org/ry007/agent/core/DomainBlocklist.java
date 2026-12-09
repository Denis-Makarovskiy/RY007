package org.ry007.agent.core;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Список заблокированных доменов для DNS-фильтра. Мера «блок сайта» действует на домен и все его поддомены:
 * {@code example.com} закрывает {@code example.com} и {@code a.b.example.com}, но не {@code badexample.com}.
 * Имена — данные из политики и из DNS-запроса: только проверка формата и сравнение, ничего не исполняется.
 */
public final class DomainBlocklist {
    private static final Pattern LABEL = Pattern.compile("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$");
    public static final DomainBlocklist EMPTY = new DomainBlocklist(Collections.<String>emptySet());

    private final Set<String> domains;

    public DomainBlocklist(Collection<String> targets) {
        Set<String> s = new HashSet<>();
        for (String t : targets) {
            String n = normalize(t);
            if (n != null) s.add(n);
        }
        this.domains = Collections.unmodifiableSet(s);
    }

    /** Домен в нижнем регистре без точки в конце или null, если формат неверный (как проверка сервера: не меньше двух меток). */
    public static String normalize(String name) {
        if (name == null) return null;
        String d = name.toLowerCase(Locale.ROOT);
        if (d.endsWith(".")) d = d.substring(0, d.length() - 1);
        if (d.isEmpty() || d.length() > 253) return null;
        String[] labels = d.split("\\.", -1);
        if (labels.length < 2) return null;
        for (String l : labels) if (!LABEL.matcher(l).matches()) return null;
        String last = labels[labels.length - 1];
        if (last.chars().allMatch(Character::isDigit)) return null;   // IP-адрес — не домен
        return d;
    }

    public boolean isEmpty() {
        return domains.isEmpty();
    }

    public int size() {
        return domains.size();
    }

    /** Закрыто ли имя из DNS-запроса: само имя или любой его родитель в списке. */
    public boolean matches(String queryName) {
        if (domains.isEmpty() || queryName == null) return false;
        String n = queryName.toLowerCase(Locale.ROOT);
        if (n.endsWith(".")) n = n.substring(0, n.length() - 1);
        int from = 0;
        while (from < n.length()) {
            if (domains.contains(n.substring(from))) return true;
            int dot = n.indexOf('.', from);
            if (dot < 0) break;
            from = dot + 1;
        }
        return false;
    }
}
