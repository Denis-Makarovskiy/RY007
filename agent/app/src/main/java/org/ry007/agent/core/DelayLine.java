package org.ry007.agent.core;

import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Очередь «выдать не раньше срока» (режим latency: каждый пакет получает добавочную задержку). Порядок среди равных сроков
 * сохраняется. Размер ограничен: переполнение отвергается, а не растёт без предела. Пока не используется Android-слоем
 * (нужен пересылатель трафика, ADR-006).
 */
public final class DelayLine<T> {
    private static final class Entry<T> implements Comparable<Entry<T>> {
        final long due;
        final long seq;
        final T item;

        Entry(long due, long seq, T item) {
            this.due = due;
            this.seq = seq;
            this.item = item;
        }

        @Override public int compareTo(Entry<T> o) {
            int c = Long.compare(due, o.due);
            return c != 0 ? c : Long.compare(seq, o.seq);
        }
    }

    private final PriorityQueue<Entry<T>> q = new PriorityQueue<>();
    private final int maxItems;
    private long seq;

    public DelayLine(int maxItems) {
        this.maxItems = maxItems;
    }

    /** @return false, если очередь полна (вызывающий отбрасывает пакет: для TCP это обычная потеря) */
    public synchronized boolean add(T item, long nowMs, long delayMs) {
        if (q.size() >= maxItems) return false;
        q.add(new Entry<>(nowMs + Math.max(0, delayMs), seq++, item));
        return true;
    }

    public synchronized List<T> pollDue(long nowMs) {
        List<T> r = new ArrayList<>();
        while (!q.isEmpty() && q.peek().due <= nowMs) r.add(q.poll().item);
        return r;
    }

    /** Срок ближайшего элемента или -1, если пусто. */
    public synchronized long nextDueMs() {
        return q.isEmpty() ? -1 : q.peek().due;
    }

    public synchronized int size() {
        return q.size();
    }
}
