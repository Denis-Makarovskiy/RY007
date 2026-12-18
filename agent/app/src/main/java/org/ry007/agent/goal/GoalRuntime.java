package org.ry007.agent.goal;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.SystemClock;

import org.json.JSONObject;
import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.ActivityMeter;
import org.ry007.agent.core.DayGoal;
import org.ry007.agent.core.GoalDayState;
import org.ry007.agent.core.GoalGate;
import org.ry007.agent.core.GoalProgress;
import org.ry007.agent.core.PolicyEnvelope;
import org.ry007.agent.core.SignalEvents;
import org.ry007.agent.redflags.RedFlagAccessibilityService;
import org.ry007.agent.watch.WatchService;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Склейка цели дня на телефоне (ADR-019): действующая цель из последней рабочей политики, окно цели, счётчик активности, события.
 * Решения лежат в {@code core} ({@link GoalGate}, {@link ActivityMeter}, {@link GoalProgress}); здесь только Android и состояние.
 * Один объект на процесс. Итоги дня переживают перезапуск процесса: счётчик активности пишется в файл состояния (ключ дня), на
 * сервер уходят только числа.
 */
public final class GoalRuntime {
    private static final String K_METER = "goal_meter", K_METER_KEY = "goal_meter_key", K_ITEMS_DONE = "goal_items_done";
    private static final long LAUNCHERS_TTL_MS = 10 * 60_000L;

    private static volatile GoalRuntime instance;

    public static GoalRuntime get(Context c) {
        GoalRuntime r = instance;
        if (r == null) {
            synchronized (GoalRuntime.class) {
                r = instance;
                if (r == null) instance = r = new GoalRuntime(Agent.get(c));
            }
        }
        return r;
    }

    private final Agent agent;
    private final GoalGate gate;
    private ActivityMeter meter = new ActivityMeter();
    private String meterKey = "";
    private String curFg = "";
    private boolean grantWatch;
    private Set<String> launchers = Collections.emptySet();
    private long launchersAt;
    private String lastEventPackages = "";

    private GoalRuntime(Agent agent) {
        this.agent = agent;
        this.gate = new GoalGate(agent.context.getPackageName());
    }

    // --- цель и состояние дня -----------------------------------------------------------------------------------------

    /** Цель, действующая сейчас: политика есть, телефон не отвязан, серверное «сейчас» внутри суток цели. Иначе null. */
    public DayGoal activeGoal() {
        if (agent.revoked()) return null;
        PolicyEnvelope p = agent.policies.good();
        if (p == null || p.dayGoal == null) return null;
        return p.dayGoal.activeAt(agent.serverNow()) ? p.dayGoal : null;
    }

    public synchronized GoalDayState dayState(DayGoal g) {
        ensureMeter(g);
        return GoalDayState.forGoal(agent.state, g);
    }

    private void ensureMeter(DayGoal g) {
        String key = g.dayKey();
        if (key.equals(meterKey)) return;
        meter = key.equals(agent.state.get(K_METER_KEY)) ? ActivityMeter.fromJson(agent.state.get(K_METER)) : new ActivityMeter();
        meterKey = key;
        if (!key.equals(agent.state.get(K_METER_KEY))) {
            agent.state.put(K_METER_KEY, key);
            agent.state.put(K_METER, meter.toJson(agent.eventTime()));
            agent.state.put(K_ITEMS_DONE, "");
        }
        meter.setAccessibility(RedFlagAccessibilityService.isConnected());
    }

    public synchronized ActivityMeter meter(DayGoal g) {
        ensureMeter(g);
        return meter;
    }

    private void persist() {
        if (!meterKey.isEmpty()) agent.state.put(K_METER, meter.toJson(agent.eventTime()));
    }

    /** Цель выполнена: родитель отметил всё (server_done), либо локальный признак. Обновляет признак по итогам минут. */
    public synchronized boolean isCompleted(DayGoal g) {
        if (g.serverDone) return true;
        GoalDayState d = dayState(g);
        if (d.completed()) return true;
        long now = agent.eventTime();
        if (GoalProgress.complete(g, meter, now)) {
            d.markCompleted();
            onCompleted(g, d, now);
            return true;
        }
        return false;
    }

    private void onCompleted(DayGoal g, GoalDayState d, long now) {
        persist();
        enqueue(progressEvent(g, d, now, true));
        if (!d.completedSent()) {   // один раз за день
            enqueue(SignalEvents.goalCompleted(now, g.id, g.day));
            d.markCompletedSent();
        }
    }

    // --- решение окна ---------------------------------------------------------------------------------------------------

    public synchronized GoalGate.Decision evaluate(String pkg) {
        DayGoal g = activeGoal();
        if (g == null || pkg == null || pkg.isEmpty()) return GoalGate.NONE;
        if (isCompleted(g)) return GoalGate.NONE;
        GoalDayState d = dayState(g);
        Set<String> prot = agent.engine.isProtected(pkg) ? Collections.singleton(pkg) : Collections.<String>emptySet();
        return gate.decide(agent.serverNow(), g, d, pkg, hasLauncherIcon(pkg), prot, launcherPackages(), agent.monoNow());
    }

    private boolean hasLauncherIcon(String pkg) {
        try {
            return agent.context.getPackageManager().getLaunchIntentForPackage(pkg) != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private Set<String> launcherPackages() {
        long now = SystemClock.elapsedRealtime();
        if (launchersAt == 0 || now - launchersAt > LAUNCHERS_TTL_MS) {
            Set<String> s = new HashSet<>();
            try {
                Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
                List<ResolveInfo> l = agent.context.getPackageManager().queryIntentActivities(home, PackageManager.MATCH_ALL);
                for (ResolveInfo ri : l) if (ri.activityInfo != null) s.add(ri.activityInfo.packageName);
            } catch (RuntimeException e) {
                AgentLog.e("goal launchers", e);
            }
            launchers = s;
            launchersAt = now;
        }
        return launchers;
    }

    /** Разблокировка получена (кнопка напоминания или собранный пазл): открыть все прикрытые на grace минут. */
    public synchronized void unlock(DayGoal g, String pkg, GoalGate.Decision d, int solveS) {
        GoalDayState day = dayState(g);
        int n = day.recordUnlock();
        gate.grant(agent.monoNow(), g.graceMinutes);
        grantWatch = true;
        boolean puzzle = d.kind == GoalGate.Kind.PUZZLE;
        enqueue(SignalEvents.goalUnlock(agent.eventTime(), g.id, g.day, n, puzzle ? "puzzle" : "reminder", puzzle ? d.actualPieces : 0,
                puzzle ? solveS : 0, pkg));
        WatchService.scheduleGoalRecheck(g.graceMinutes * 60_000L);
    }

    /** true один раз после того, как разблокировка вышла: пора проверить приложение на экране заново. */
    public synchronized boolean takeGrantExpiry() {
        if (grantWatch && !gate.grantActive(agent.monoNow())) {
            grantWatch = false;
            return true;
        }
        return false;
    }

    public void gateOutcome(DayGoal g, String outcome, String pkg) {
        enqueue(SignalEvents.goalGate(agent.eventTime(), g.id, g.day, outcome, pkg));
    }

    public void claim(DayGoal g, String itemId) {
        dayState(g).claim(itemId);
        enqueue(SignalEvents.goalClaim(agent.eventTime(), g.id, g.day, itemId));
    }

    // --- что на экране ----------------------------------------------------------------------------------------------------

    public synchronized String currentForeground() { return curFg; }

    /** Приложение вышло на передний план (не наше). Время на экране считается только для приложений цели. */
    public synchronized void onForeground(String pkg) {
        curFg = pkg == null ? "" : pkg;
        DayGoal g = activeGoal();
        if (g == null) return;
        ensureMeter(g);
        meter.setAccessibility(RedFlagAccessibilityService.isConnected());
        meter.setForeground(g.goalPackages().contains(curFg) ? curFg : "", agent.eventTime());
    }

    public synchronized void onBackground(String pkg) {
        if (pkg != null && pkg.equals(curFg)) curFg = "";
        DayGoal g = activeGoal();
        if (g == null) return;
        ensureMeter(g);
        if (pkg != null && pkg.equals(meter.foreground())) meter.setForeground("", agent.eventTime());
    }

    public synchronized void onScreenOff() {
        curFg = "";
        DayGoal g = activeGoal();
        if (g == null) return;
        ensureMeter(g);
        meter.setForeground("", agent.eventTime());
        persist();
    }

    /** Приложение цели на экране и цель не выполнена: туда смотрит служба спецвозможностей. Иначе null. */
    public synchronized String foregroundGoalPackage() {
        DayGoal g = activeGoal();
        if (g == null || g.serverDone) return null;
        if (!g.goalPackages().contains(curFg)) return null;
        return dayState(g).completed() ? null : curFg;
    }

    /** Пакеты, события которых нужны службе спецвозможностей для проверки активности (пусто — цели нет или она выполнена). */
    public synchronized Set<String> eventPackages() {
        DayGoal g = activeGoal();
        if (g == null || g.serverDone || dayState(g).completed()) return Collections.emptySet();
        return g.goalPackages();
    }

    /** Действие подростка в приложении (только факт; содержимого событий мы не читаем). */
    public synchronized void onInteraction(String pkg) {
        DayGoal g = activeGoal();
        if (g == null || !g.goalPackages().contains(pkg)) return;
        ensureMeter(g);
        meter.onInteraction(pkg, agent.eventTime());
    }

    public synchronized void onScreen(String pkg, ActivityMeter.Screen s) {
        DayGoal g = activeGoal();
        if (g == null || !g.goalPackages().contains(pkg)) return;
        ensureMeter(g);
        meter.onScreen(pkg, agent.eventTime(), s);
    }

    // --- минутный тик и отчёты ---------------------------------------------------------------------------------------------

    /** Раз в минуту: учесть время, сохранить, поймать выполнение пункта и цели, вернуть фильтр службы спецвозможностей. */
    public synchronized void tick() {
        DayGoal g = activeGoal();
        if (g == null) {
            syncEventPackages(Collections.<String>emptySet());
            return;
        }
        ensureMeter(g);
        meter.setAccessibility(RedFlagAccessibilityService.isConnected());
        long now = agent.eventTime();
        meter.accrue(now);
        GoalDayState d = dayState(g);
        boolean done = isCompleted(g);
        if (!done) reportNewlyDoneItems(g, d, now);
        persist();
        syncEventPackages(done ? Collections.<String>emptySet() : g.goalPackages());
    }

    private void syncEventPackages(Set<String> pk) {
        String sig = String.join(",", new java.util.TreeSet<>(pk));
        if (!sig.equals(lastEventPackages)) {
            lastEventPackages = sig;
            RedFlagAccessibilityService.refresh();   // фильтр пакетов службы берёт eventPackages() заново
        }
    }

    /** Пункт стал выполненным: сразу отправляем прогресс, не дожидаясь синхронизации. */
    private void reportNewlyDoneItems(DayGoal g, GoalDayState d, long now) {
        String stored = agent.state.get(K_ITEMS_DONE);
        Set<String> was = new HashSet<>();
        if (stored != null && !stored.isEmpty()) Collections.addAll(was, stored.split(","));
        boolean added = false;
        for (DayGoal.Item i : g.items) {
            if (GoalProgress.itemDone(i, meter, now) && was.add(i.id)) added = true;
        }
        if (added) {
            agent.state.put(K_ITEMS_DONE, String.join(",", was));
            enqueue(progressEvent(g, d, now, false));
        }
    }

    /** Из прохода синхронизации (SignalCollector): прогресс дня. Нет цели — ничего не шлём. */
    public synchronized void reportProgress() {
        DayGoal g = activeGoal();
        if (g == null) return;
        ensureMeter(g);
        meter.setAccessibility(RedFlagAccessibilityService.isConnected());
        long now = agent.eventTime();
        meter.accrue(now);
        boolean done = isCompleted(g);
        enqueue(progressEvent(g, dayState(g), now, done));
        persist();
    }

    private JSONObject progressEvent(DayGoal g, GoalDayState d, long now, boolean completed) {
        return SignalEvents.goalProgress(now, g.id, g.day, GoalProgress.items(g, meter, now), meter.mode().label, d.unlocks(), completed);
    }

    private void enqueue(JSONObject o) {
        try {
            agent.queue.enqueue(o);
        } catch (RuntimeException e) {
            AgentLog.e("goal event enqueue failed", e);
        }
    }
}
