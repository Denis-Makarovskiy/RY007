package org.ry007.agent.signals;

import android.os.SystemClock;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.Lifecycle;
import org.ry007.agent.core.SignalEvents;

/**
 * События lifecycle (ADR-017 п. 4): загрузка, выключение, режим полёта, запуск агента, низкий заряд, пропажа и возврат сети.
 * Каждое событие ставится в очередь синхронно (файл очереди пишется до возврата): выключение успевает попасть на диск.
 * Один и тот же вид в пределах {@link Lifecycle#DUP_WINDOW_MS} считается одним приёмом (манифестный и динамический приёмник
 * могут сработать оба); сеть и низкий заряд — не чаще раза в 5 минут.
 */
public final class LifecycleRecorder {
    private LifecycleRecorder() {}

    private static final String K_BAT_LOW_SENT = "lc_batlow_sent";
    private static final long ALIVE_EVERY_MS = 5 * 60_000L;
    private static volatile long aliveWrittenElapsed;

    /** Ставит событие. @return false, если оно подавлено (повтор или слишком часто) или агент не привязан. */
    public static synchronized boolean emit(Agent agent, String kind, long atMs, long uptimeS, String reason, long lastAliveMs, long minGapMs) {
        try {
            if (agent.revoked() || agent.credentials() == null) return false;   // до привязки и после отвязки очередь не копим
            long wall = System.currentTimeMillis();
            String key = Lifecycle.K_LAST_PREFIX + kind;
            if (!Lifecycle.allow(agent.state.getLong(key, 0), wall, minGapMs)) return false;
            agent.state.putLong(key, wall);   // метка до очереди: сбой посередине теряет событие, но не дублирует
            agent.queue.enqueue(SignalEvents.lifecycle(atMs > 0 ? atMs : agent.eventTime(), kind, uptimeS, reason, lastAliveMs));
            return true;
        } catch (RuntimeException e) {
            AgentLog.e("lifecycle " + kind, e);
            return false;
        }
    }

    public static boolean emit(Agent agent, String kind) {
        return emit(agent, kind, 0, -1, null, 0, Lifecycle.DUP_WINDOW_MS);
    }

    /** Агент точно работает сейчас: время (серверное, если известно) в state. Из тика не чаще раза в 5 минут, из прохода всегда. */
    public static void markAlive(Agent agent, boolean force) {
        long el = SystemClock.elapsedRealtime();
        if (!force && aliveWrittenElapsed > 0 && el - aliveWrittenElapsed < ALIVE_EVERY_MS && el >= aliveWrittenElapsed) return;
        aliveWrittenElapsed = el;
        try {
            agent.state.putLong(Lifecycle.K_ALIVE_MS, agent.eventTime());
        } catch (RuntimeException e) {
            AgentLog.e("mark alive", e);
        }
    }

    /**
     * Старт процесса агента. Причина: boot (изменился номер загрузки; тогда ещё и событие boot с uptime_s), update (изменился versionCode),
     * restart (процесс стартовал не после загрузки: систему выгружала агента). Первый запуск ничего не шлёт.
     * Вызывать не из главного потока (читает привязку из хранилища ключей).
     */
    public static void onProcessStart(Agent agent) {
        try {
            long versionCode = versionCode(agent);
            String bootId = Agent.bootId(agent.context);
            String reason = Lifecycle.startReason(agent.state.get(Lifecycle.K_BOOT_ID), bootId,
                    agent.state.getLong(Lifecycle.K_VERSION_CODE, 0), versionCode);
            long lastAlive = agent.state.getLong(Lifecycle.K_ALIVE_MS, 0);
            agent.state.put(Lifecycle.K_BOOT_ID, bootId);   // до событий: повторный старт не продублирует
            agent.state.putLong(Lifecycle.K_VERSION_CODE, versionCode);
            if (reason != null) {
                long uptimeMs = SystemClock.elapsedRealtime();
                long now = agent.eventTime();
                if ("boot".equals(reason)) {   // момент загрузки: сейчас минус время работы телефона
                    emit(agent, "boot", Math.max(1, now - uptimeMs), uptimeMs / 1000, null, 0, Lifecycle.DUP_WINDOW_MS);
                }
                emit(agent, "agent_start", now, -1, reason, lastAlive, Lifecycle.DUP_WINDOW_MS);
            }
            markAlive(agent, true);
        } catch (RuntimeException e) {
            AgentLog.e("lifecycle process start", e);
        }
    }

    private static long versionCode(Agent agent) {
        try {
            return agent.context.getPackageManager().getPackageInfo(agent.context.getPackageName(), 0).getLongVersionCode();
        } catch (Exception e) {
            return 0;
        }
    }

    /** ACTION_BATTERY_LOW. */
    public static void onBatteryLow(Agent agent) {
        if (emit(agent, "battery_low", 0, -1, null, 0, Lifecycle.NET_MIN_GAP_MS)) agent.state.put(K_BAT_LOW_SENT, "1");
    }

    /**
     * Проход: приёмник мог не дожить (процесс выгружен), а заряд низкий и не заряжается: говорим battery_low сами. Метка
     * сбрасывается, когда заряд снова выше порога или пошла зарядка.
     */
    public static void checkBatteryLow(Agent agent, int percent, boolean charging) {
        try {
            boolean sent = "1".equals(agent.state.get(K_BAT_LOW_SENT));
            if (sent && Lifecycle.batteryLowRearm(percent, charging)) {
                agent.state.remove(K_BAT_LOW_SENT);
                sent = false;
            }
            if (Lifecycle.batteryLowNow(percent, charging, sent)) onBatteryLow(agent);
        } catch (RuntimeException e) {
            AgentLog.e("battery low check", e);
        }
    }
}
