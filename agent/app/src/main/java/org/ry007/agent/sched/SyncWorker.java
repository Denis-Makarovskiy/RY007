package org.ry007.agent.sched;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.policy.Enforcer;
import org.ry007.agent.policy.PolicySync;
import org.ry007.agent.signals.SignalCollector;
import org.ry007.agent.signals.SignalSender;
import org.ry007.agent.vpn.VpnSync;

/** Полный проход: тик (меры по сроку), политика, сбор сигналов, отправка очереди. */
public class SyncWorker extends Worker {
    public SyncWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        Agent agent = Agent.get(getApplicationContext());
        try {
            Boot.tick(getApplicationContext());
            Enforcer enforcer = new Enforcer(agent);
            PolicySync.Outcome o = new PolicySync(agent, enforcer).sync();
            AgentLog.i("policy sync: " + o);
            VpnSync.run(agent, enforcer);   // конфигурация и состояние приложения VPN: после политики, чтобы меры совпадали
            agent.state.putLong("last_sync_wall_ms", System.currentTimeMillis());
            new SignalCollector(agent).collectAll();
            new SignalSender(agent).flush();
            return Result.success();
        } catch (RuntimeException e) {
            AgentLog.e("sync worker", e);
            agent.eventThrottled("policy_apply_failed", "sync_" + e.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT), 3_600_000);
            return Result.retry();
        }
    }
}
