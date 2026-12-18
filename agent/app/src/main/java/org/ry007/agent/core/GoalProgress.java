package org.ry007.agent.core;

import java.util.ArrayList;
import java.util.List;

/** Прогресс цели из итогов {@link ActivityMeter} и отметок родителя (ADR-019). */
public final class GoalProgress {
    private GoalProgress() {}

    /** Пункт для события goal_progress: секунды засчитанные, на экране и без активности. */
    public static final class Item {
        public final String id;
        public final int countedS, openS, idleS;
        public Item(String id, int countedS, int openS, int idleS) {
            this.id = id;
            this.countedS = countedS;
            this.openS = openS;
            this.idleS = idleS;
        }
    }

    /** Только пункты app_minutes (ручные сервер знает сам по отметкам). */
    public static List<Item> items(DayGoal g, ActivityMeter meter, long nowMs) {
        List<Item> out = new ArrayList<>();
        for (DayGoal.Item i : g.items) {
            if (!i.isApp()) continue;
            ActivityMeter.Totals t = meter.totals(i.pkg, nowMs);
            out.add(new Item(i.id, t.countedS, t.openS, t.idleS));
        }
        return out;
    }

    /** Пункт выполнен: приложение — набрано время, ручной — отметил родитель (отметка подростка «Я сделал» не считается). */
    public static boolean itemDone(DayGoal.Item i, ActivityMeter meter, long nowMs) {
        if (i.isApp()) return meter.totals(i.pkg, nowMs).countedS >= i.minutes * 60;
        return i.done;
    }

    public static boolean complete(DayGoal g, ActivityMeter meter, long nowMs) {
        for (DayGoal.Item i : g.items) if (!itemDone(i, meter, nowMs)) return false;
        return true;
    }
}
