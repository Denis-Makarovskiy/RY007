package org.ry007.agent.watch;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Handler;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.Lifecycle;
import org.ry007.agent.signals.LifecycleRecorder;

/**
 * network_lost / network_back (ADR-017 п. 4) по сети по умолчанию, пока жив процесс. Смена Wi-Fi на мобильную сеть (старая ушла,
 * новая сразу есть) потерей не считается: проверка через {@link #SETTLE_MS}. Не чаще раза в 5 минут на вид.
 */
final class NetworkWatcher {
    private static final long SETTLE_MS = 3000;

    private final Agent agent;
    private final Handler handler;
    private final ConnectivityManager cm;
    private boolean lost;   // уже сказали «потеряна» и ещё не сказали «вернулась»
    private ConnectivityManager.NetworkCallback callback;
    private final Runnable check = new Runnable() {
        @Override public void run() {
            try {
                if (!lost && cm.getActiveNetwork() == null) {
                    lost = true;
                    LifecycleRecorder.emit(agent, "network_lost", 0, -1, null, 0, Lifecycle.NET_MIN_GAP_MS);
                }
            } catch (RuntimeException e) {
                AgentLog.e("network check", e);
            }
        }
    };

    NetworkWatcher(Agent agent, Handler handler) {
        this.agent = agent;
        this.handler = handler;
        this.cm = (ConnectivityManager) agent.context.getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    void start() {
        if (cm == null || callback != null) return;
        callback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) {
                handler.removeCallbacks(check);
                if (lost) {
                    lost = false;
                    LifecycleRecorder.emit(agent, "network_back", 0, -1, null, 0, Lifecycle.NET_MIN_GAP_MS);
                }
            }

            @Override public void onLost(Network network) {
                handler.removeCallbacks(check);
                handler.postDelayed(check, SETTLE_MS);
            }
        };
        try {
            cm.registerDefaultNetworkCallback(callback, handler);
        } catch (RuntimeException e) {
            callback = null;
            AgentLog.e("network callback", e);
        }
    }

    void stop() {
        handler.removeCallbacks(check);
        if (cm == null || callback == null) return;
        try {
            cm.unregisterNetworkCallback(callback);
        } catch (RuntimeException ignored) { /* не был зарегистрирован */ }
        callback = null;
    }
}
