package org.ry007.agent;

import android.app.Application;

import org.ry007.agent.core.SafeModeGuard;

/** Старт процесса: если прошлое применение политики оборвалось смертью процесса, это сбой той версии (безопасный режим). */
public class AgentApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        final Agent agent = Agent.get(this);
        // ADR-012: погас экран — приложение снова просит код
        registerReceiver(new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, android.content.Intent i) { agent.unlock.lock(); }
        }, new android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF));
        // ADR-017 п. 4: agent_start (boot | update | restart) и boot; привязку читает хранилище ключей, поэтому не в главном потоке
        new Thread(() -> org.ry007.agent.signals.LifecycleRecorder.onProcessStart(agent), "ry007-lifecycle").start();
        try {
            if (agent.guard.recoverAfterCrash(System.currentTimeMillis()) == SafeModeGuard.Verdict.ENTER_SAFE) {
                agent.event("safe_mode_entered", "process_died_while_applying", 1);
                agent.tamper("safe_mode", "process_died_while_applying");
            }
        } catch (RuntimeException e) {
            AgentLog.e("recover after crash", e);
        }
    }
}
