package org.ry007.agent.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** Отбор записей использования приложений для отправки: убирает пустое и ограничивает объём. */
public final class UsageAggregator {
    public static final class Entry {
        public final String pkg;
        public final long foregroundMs;

        public Entry(String pkg, long foregroundMs) {
            this.pkg = pkg;
            this.foregroundMs = foregroundMs;
        }
    }

    public static final int MIN_SECONDS = 5;
    public static final int MAX_ENTRIES = 60;

    private UsageAggregator() {}

    /** Не меньше {@link #MIN_SECONDS} с, свой пакет не считаем, самые долгие первыми, не больше {@link #MAX_ENTRIES}. */
    public static List<Entry> select(List<Entry> raw, String ownPackage) {
        List<Entry> r = new ArrayList<>();
        for (Entry e : raw) {
            if (e.pkg == null || e.pkg.isEmpty() || e.pkg.equals(ownPackage)) continue;
            if (e.foregroundMs / 1000 < MIN_SECONDS) continue;
            r.add(e);
        }
        Collections.sort(r, new Comparator<Entry>() {
            @Override public int compare(Entry a, Entry b) { return Long.compare(b.foregroundMs, a.foregroundMs); }
        });
        return r.size() > MAX_ENTRIES ? new ArrayList<>(r.subList(0, MAX_ENTRIES)) : r;
    }
}
