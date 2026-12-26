package org.ry007.agent.core;

/**
 * Состояние лимита за сутки в файле (ADR-023): наибольшее насчитанное время (откат часов его не уменьшает), число подмен, было ли
 * предупреждение за минуту. Ключ — id меры и день: новая мера или новые сутки начинают с нуля.
 */
public final class GroupDayState {
    static final String K_KEY = "gl_day_key", K_USED = "gl_day_used", K_REDIRECTS = "gl_day_redirects", K_WARNED = "gl_day_warned";

    private final KeyValueStore s;

    private GroupDayState(KeyValueStore s) {
        this.s = s;
    }

    public static GroupDayState forDay(KeyValueStore s, String measureId, String day) {
        String key = measureId + "|" + day;
        if (!key.equals(s.get(K_KEY))) {
            s.put(K_USED, "0");
            s.put(K_REDIRECTS, "0");
            s.put(K_WARNED, "0");
            s.put(K_KEY, key);
        }
        return new GroupDayState(s);
    }

    public long usedSeconds() { return Math.max(0, s.getLong(K_USED, 0)); }

    /** Записать насчитанное; @return большее из нового и прежнего. */
    public long recordUsed(long seconds) {
        long was = usedSeconds();
        if (seconds <= was) return was;
        s.putLong(K_USED, seconds);
        return seconds;
    }

    public int redirects() { return (int) Math.max(0, s.getLong(K_REDIRECTS, 0)); }

    public void countRedirect() { s.putLong(K_REDIRECTS, redirects() + 1L); }

    public boolean warned() { return "1".equals(s.get(K_WARNED)); }

    public void markWarned() { s.put(K_WARNED, "1"); }
}
