package org.ry007.agent.dpc;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.ApkUpdate;
import org.ry007.agent.sched.SyncScheduler;

/**
 * Итог установки APK, который агент отдал {@link PackageInstaller}. Событие работы {@code vpn_install_ok} /
 * {@code vpn_install_failed} с причиной (петля обратной связи); сбой запоминается для ожидания перед повтором
 * ({@link ApkUpdate}). Обновление самого агента: процесс при успехе заменяется, итог видит следующая синхронизация.
 */
public class ApkInstallReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(final Context context, final Intent intent) {
        if (intent == null || !ApkInstaller.ACTION.equals(intent.getAction())) return;
        final PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                handle(context, intent);
            } catch (RuntimeException e) {
                AgentLog.e("apk install result", e);
            } finally {
                pending.finish();
            }
        }, "ry007-apk-result").start();
    }

    private static void handle(Context c, Intent intent) {
        Agent agent = Agent.get(c);
        String target = intent.getStringExtra(ApkInstaller.EXTRA_TARGET);
        if (!"vpn".equals(target) && !"agent".equals(target)) return;
        long code = intent.getLongExtra(ApkInstaller.EXTRA_CODE, 0);
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Integer.MIN_VALUE);
        if (status == Integer.MIN_VALUE) return;
        String reason = ApkUpdate.installReason(status);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {   // тихо не вышло; окно подтверждения подростку не показываем
            int id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
            try {
                if (id >= 0) c.getPackageManager().getPackageInstaller().abandonSession(id);
            } catch (RuntimeException ignored) {
                // сессия уже закрыта
            }
        }
        agent.state.remove(ApkUpdate.pendingCodeKey(target));
        agent.state.remove(ApkUpdate.pendingAtKey(target));
        String prefix = "vpn".equals(target) ? "vpn_install_" : "agent_update_";
        if (status == PackageInstaller.STATUS_SUCCESS) {
            ApkUpdate.clearFailure(agent.state, target);
            agent.event(prefix + "ok", "v" + code, 1);
            if ("vpn".equals(target)) {
                OwnerBaseline.apply(agent);          // запрет удаления и остановки приложения VPN сразу
                SyncScheduler.runSoon(c, 1);         // передать ему конфигурацию, не дожидаясь следующего прохода
            }
        } else {
            ApkUpdate.recordFailure(agent.state, target, code, System.currentTimeMillis());
            agent.event(prefix + "failed", reason, 1);
        }
    }
}
