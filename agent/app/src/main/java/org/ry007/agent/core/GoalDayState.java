package org.ry007.agent.core;

/**
 * Состояние цели за день в файле (ADR-019): число разблокировок, «выполнено», отметки «Я сделал», что уже отправлено. Ключ — id цели
 * и день: перезагрузка и перезапуск не сбрасывают сложность, новый день или новая цель начинают с нуля.
 */
public final class GoalDayState {
    static final String K_KEY = "goal_day_key", K_UNLOCKS = "goal_unlocks", K_DONE = "goal_completed", K_CLAIMS = "goal_claims",
            K_SENT = "goal_completed_sent_key";

    private final KeyValueStore s;
    public final String key;

    private GoalDayState(KeyValueStore s, String key) {
        this.s = s;
        this.key = key;
    }

    /** Состояние для цели; если в файле другой день или другая цель — сброс. */
    public static GoalDayState forGoal(KeyValueStore s, DayGoal g) {
        String key = g.dayKey();
        if (!key.equals(s.get(K_KEY))) {
            s.put(K_UNLOCKS, "0");
            s.put(K_DONE, "0");
            s.put(K_CLAIMS, "");
            s.put(K_KEY, key);
        }
        return new GoalDayState(s, key);
    }

    public int unlocks() { return (int) Math.max(0, s.getLong(K_UNLOCKS, 0)); }

    /** Номер следующей разблокировки: 1 — напоминание, 2 и дальше — пазл. */
    public int nextUnlockNumber() { return unlocks() + 1; }

    /** @return номер только что записанной разблокировки */
    public int recordUnlock() {
        int n = unlocks() + 1;
        s.putLong(K_UNLOCKS, n);
        return n;
    }

    public boolean completed() { return "1".equals(s.get(K_DONE)); }
    public void markCompleted() { s.put(K_DONE, "1"); }

    public boolean claimed(String itemId) {
        String c = s.get(K_CLAIMS);
        return c != null && (("," + c + ",").contains("," + itemId + ","));
    }

    public void claim(String itemId) {
        if (claimed(itemId)) return;
        String c = s.get(K_CLAIMS);
        s.put(K_CLAIMS, c == null || c.isEmpty() ? itemId : c + "," + itemId);
    }

    /** goal_completed уходит один раз за день: признак отправки лежит под тем же ключом дня. */
    public boolean completedSent() { return key.equals(s.get(K_SENT)); }
    public void markCompletedSent() { s.put(K_SENT, key); }
}
