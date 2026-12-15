package org.ry007.agent.watch;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.telephony.PhoneStateListener;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;

import org.json.JSONObject;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.CallStateTracker;
import org.ry007.agent.core.CollectPolicy;
import org.ry007.agent.core.CommsEvents;

/**
 * Запасной путь для звонков (ADR-017 п. 5): состояние звонка по {@code READ_PHONE_STATE} ({@code TelephonyCallback} с Android 12,
 * {@code PhoneStateListener} ниже). Событие {@code call} без номера и имени, направление и длительность по переходам состояния.
 * Событие уходит, только если сбор связи включён и {@code READ_CALL_LOG} НЕ выдан (иначе звонок придёт из журнала, и дублей не
 * будет). Регистрация проверяется раз в минуту из тика службы: права и политика появляются после запуска службы.
 */
final class CallStateWatcher {
    private final Agent agent;
    private final Handler handler;
    private final CallStateTracker tracker = new CallStateTracker();
    private TelephonyManager tm;
    private Object registered;   // TelephonyCallback или PhoneStateListener

    CallStateWatcher(Agent agent, Handler handler) {
        this.agent = agent;
        this.handler = handler;
    }

    /** Поддерживает регистрацию в соответствии с политикой и правами (идемпотентно). Вызывать из потока обработчика. */
    void ensure() {
        try {
            Context c = agent.context;
            boolean want = !agent.revoked() && CollectPolicy.current(agent.state).comms;
            if (!want) {
                stop();
                return;
            }
            if (registered != null) return;
            if (c.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
                agent.eventThrottled("comms_permission", "phone_state", 24 * 3_600_000L);
                return;
            }
            tm = (TelephonyManager) c.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm == null) return;
            if (Build.VERSION.SDK_INT >= 31) {
                Cb cb = new Cb();
                tm.registerTelephonyCallback(c.getMainExecutor(), cb);
                registered = cb;
            } else {
                final PhoneStateListener l = new PhoneStateListener() {
                    @Override @SuppressWarnings("deprecation")
                    public void onCallStateChanged(int state, String phoneNumber) {
                        onState(state);
                    }
                };
                tm.listen(l, PhoneStateListener.LISTEN_CALL_STATE);
                registered = l;
            }
            agent.eventThrottled("comms_fallback", "phone_state_listening", 24 * 3_600_000L);
        } catch (RuntimeException e) {
            AgentLog.e("call state watcher", e);
            registered = null;
            agent.eventThrottled("comms_fallback", "register_failed", 6 * 3_600_000L);
        }
    }

    void stop() {
        Object r = registered;
        registered = null;
        if (r == null || tm == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 31 && r instanceof TelephonyCallback) tm.unregisterTelephonyCallback((TelephonyCallback) r);
            else if (r instanceof PhoneStateListener) tm.listen((PhoneStateListener) r, PhoneStateListener.LISTEN_NONE);
        } catch (RuntimeException e) {
            AgentLog.e("call state unregister", e);
        }
    }

    private void onState(int state) {
        handler.post(() -> {
            try {
                CallStateTracker.Call call = tracker.onState(state, System.currentTimeMillis());
                if (call == null) return;
                Context c = agent.context;
                if (agent.revoked() || !CollectPolicy.current(agent.state).comms) return;
                // журнал звонков доступен: звонок придёт оттуда с номером или именем, запасной путь молчит (иначе дубль)
                if (c.checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED) return;
                long server = agent.serverNow();
                long shift = server > 0 ? server - System.currentTimeMillis() : 0;
                JSONObject ev = CommsEvents.callNoNumber(System.currentTimeMillis() + shift, call.direction, call.startedAtMs + shift, call.seconds);
                if (ev != null) agent.queue.enqueue(ev);
            } catch (RuntimeException e) {
                AgentLog.e("call state event", e);
            }
        });
    }

    private final class Cb extends TelephonyCallback implements TelephonyCallback.CallStateListener {
        @Override
        public void onCallStateChanged(int state) {
            onState(state);
        }
    }
}
