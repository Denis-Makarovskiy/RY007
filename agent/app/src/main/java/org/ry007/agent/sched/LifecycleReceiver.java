package org.ry007.agent.sched;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import org.ry007.agent.Agent;
import org.ry007.agent.signals.LifecycleRecorder;

/**
 * ACTION_SHUTDOWN, режим полёта, низкий заряд (ADR-017 п. 4). Зарегистрирован и в манифесте (выключение и режим полёта
 * входят в исключения неявных рассылок), и динамически из {@code WatchService} (низкий заряд в манифест не попадает).
 * Повтор одного вида в 10 секунд подавляется в {@link LifecycleRecorder}. Работает синхронно: при выключении времени мало,
 * очередь пишется на диск до возврата.
 */
public class LifecycleReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        Agent agent = Agent.get(context);
        switch (intent.getAction()) {
            case Intent.ACTION_SHUTDOWN:
                LifecycleRecorder.markAlive(agent, true);
                LifecycleRecorder.emit(agent, "shutdown");
                break;
            case Intent.ACTION_AIRPLANE_MODE_CHANGED:
                LifecycleRecorder.emit(agent, intent.getBooleanExtra("state", false) ? "airplane_on" : "airplane_off");
                break;
            case Intent.ACTION_BATTERY_LOW:
                LifecycleRecorder.onBatteryLow(agent);
                break;
            default:
                break;
        }
    }
}
