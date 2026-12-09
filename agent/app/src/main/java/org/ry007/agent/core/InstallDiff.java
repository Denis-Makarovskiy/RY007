package org.ry007.agent.core;

import java.util.Set;
import java.util.TreeSet;

/** Какие пакеты появились с прошлого раза. Первый запуск (известных ещё нет) запоминает всё и ничего не сообщает. */
public final class InstallDiff {
    private InstallDiff() {}

    public static Set<String> added(Set<String> known, Set<String> installedNow, boolean firstRun) {
        Set<String> r = new TreeSet<>(installedNow);
        r.removeAll(known);
        return firstRun ? new TreeSet<String>() : r;
    }
}
