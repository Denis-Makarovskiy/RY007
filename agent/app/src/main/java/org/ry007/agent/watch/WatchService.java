package org.ry007.agent.watch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.EnforcementPlan;
import org.ry007.agent.sched.Boot;
import org.ry007.agent.signals.SignalCollector;
import org.ry007.agent.ui.GateActivity;

/**
 * Постоянная служба переднего плана (тип systemExempted: владелец устройства вправе) с тихим уведомлением. Нужна на HyperOS:
 * оболочка щадит процесс с такой службой (ADR-005, по мотивам ADR-055 Pipidaster К1). Делает три вещи:
 * 1) пока экран включён, раз в секунду читает UsageEvents и, увидев запуск приложения с мерой warn/pause_before_launch,
 *    показывает экран-предупреждение; 2) раз в минуту вызывает Boot.tick (меры по сроку, смена часов, доступ к статистике);
 * 3) на PACKAGE_ADDED сразу сообщает о новом приложении и применяет меры к нему.
 */
public class WatchService extends Service {
    private static final String CHANNEL = "ry007_status";
    private static final int NOTIF_ID = 7007;
    private static final long TICK_MS = 60_000;

    private Agent agent;
    private HandlerThread thread;
    private final BroadcastReceiver lifecycleReceiver = new org.ry007.agent.sched.LifecycleReceiver();
    private NetworkWatcher networkWatcher;
    private CallStateWatcher callWatcher;
    private Handler handler;
    private long cursor;
    private boolean screenOn = true;
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            try {
                pollEvents();
            } catch (RuntimeException e) {
                AgentLog.e("poll events", e);
            }
            if (screenOn) handler.postDelayed(this, agent.vendor.watchPollMs);
        }
    };
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            Boot.tick(getApplicationContext());
            if (callWatcher != null) callWatcher.ensure();   // ADR-017 п. 5: запасной путь звонков, если сбор связи включён
            handler.postDelayed(this, TICK_MS);
        }
    };
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String a = intent.getAction();
            if (Intent.ACTION_SCREEN_ON.equals(a)) {
                screenOn = true;
                cursor = System.currentTimeMillis();
                handler.removeCallbacks(poll);
                handler.post(poll);
            } else if (Intent.ACTION_SCREEN_OFF.equals(a)) {
                screenOn = false;
                handler.removeCallbacks(poll);
                agent.gate.reset();
            } else if (Intent.ACTION_PACKAGE_ADDED.equals(a)) {
                handler.post(() -> {
                    new SignalCollector(agent).collectInstalls();
                    Boot.tick(getApplicationContext());
                });
            } else {   // смена времени или часового пояса
                handler.post(() -> Boot.tick(getApplicationContext()));
            }
        }
    };

    public static void start(Context c) {
        try {
            c.startForegroundService(new Intent(c, WatchService.class));
        } catch (RuntimeException e) {   // ForegroundServiceStartNotAllowedException и т.п.: не роняем агента
            Agent agent = Agent.get(c);
            agent.eventThrottled("enforcement_degraded", "fgs_start_refused", 3_600_000);
            AgentLog.e("start watch service", e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        agent = Agent.get(this);
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Работа агента", NotificationManager.IMPORTANCE_MIN);
        ch.setShowBadge(false);
        ch.setSound(null, null);
        ch.enableVibration(false);
        ch.enableLights(false);
        ch.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
        nm.createNotificationChannel(ch);
        Notification.Builder nb = new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setContentTitle("RY007 работает").setShowWhen(false).setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE).setVisibility(Notification.VISIBILITY_SECRET).setLocalOnly(true);
        // С Android 14 пользователь может смахнуть уведомление службы; сама служба при этом работает (ADR-005). Ниже 14 смахнуть
        // нельзя и без ongoing не нужно: оставляем ongoing, чтобы уведомление не пропадало случайно.
        if (Build.VERSION.SDK_INT < 34) nb.setOngoing(true);
        Notification n = nb.build();
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED);
            else startForeground(NOTIF_ID, n);
        } catch (RuntimeException e) {   // тип службы не разрешён на этой сборке: работаем без службы, меры по минутному тику
            agent.eventThrottled("enforcement_degraded", "fgs_denied", 3_600_000);
            AgentLog.e("startForeground", e);
            stopSelf();
            return;
        }
        thread = new HandlerThread("ry007-watch");
        thread.start();
        handler = new Handler(thread.getLooper());
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        screenOn = pm == null || pm.isInteractive();
        cursor = System.currentTimeMillis();
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_TIME_CHANGED);
        f.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        registerReceiver(receiver, f);
        IntentFilter pf = new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
        pf.addDataScheme("package");
        registerReceiver(receiver, pf);
        // ADR-017 п. 4: выключение, режим полёта, низкий заряд (динамически: BATTERY_LOW в манифест не попадает) и сеть
        IntentFilter lf = new IntentFilter(Intent.ACTION_SHUTDOWN);
        lf.addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED);
        lf.addAction(Intent.ACTION_BATTERY_LOW);
        try {
            registerReceiver(lifecycleReceiver, lf);
        } catch (RuntimeException e) {
            AgentLog.e("register lifecycle receiver", e);
        }
        networkWatcher = new NetworkWatcher(agent, handler);
        networkWatcher.start();
        callWatcher = new CallStateWatcher(agent, handler);
        handler.post(tick);
        if (screenOn) handler.post(poll);
    }

    private void pollEvents() {
        if (agent.revoked()) return;
        UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) return;
        long now = System.currentTimeMillis();
        UsageEvents ev = usm.queryEvents(cursor, now);
        UsageEvents.Event e = new UsageEvents.Event();
        long maxTs = cursor;
        EnforcementPlan plan = null;
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e);
            long ts = e.getTimeStamp();
            maxTs = Math.max(maxTs, ts);
            if (e.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED) {
                if (plan == null) plan = agent.currentPlan();
                EnforcementPlan.Gate g = agent.gate.onForeground(e.getPackageName(), ts, plan.gates);
                if (g != null) showGate(e.getPackageName(), g);
            } else if (e.getEventType() == UsageEvents.Event.ACTIVITY_PAUSED) {
                agent.gate.onBackground(e.getPackageName(), ts);
            }
        }
        cursor = Math.max(maxTs + 1, now - 3000);   // небольшое перекрытие: запоздавшие события; повторы безвредны (шлюз идемпотентен)
    }

    private void showGate(String pkg, EnforcementPlan.Gate g) {
        Intent i = new Intent(this, GateActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NO_HISTORY
                        | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                .putExtra(GateActivity.EXTRA_PKG, pkg).putExtra(GateActivity.EXTRA_MEASURE, g.measureId)
                .putExtra(GateActivity.EXTRA_PAUSE, g.pause).putExtra(GateActivity.EXTRA_WAIT, g.waitSeconds)
                .putExtra(GateActivity.EXTRA_REASON, g.reason);
        try {
            startActivity(i);   // Device Owner вправе запускать экран из фона. RY007-ASSUMPTION: проверить на Android 15 / HyperOS
        } catch (RuntimeException ex) {
            agent.eventThrottled("enforcement_degraded", "gate_start_refused", 3_600_000);
            AgentLog.e("start gate", ex);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) { return START_STICKY; }
    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        try {
            unregisterReceiver(receiver);
        } catch (RuntimeException ignored) { /* не был зарегистрирован */ }
        try {
            unregisterReceiver(lifecycleReceiver);
        } catch (RuntimeException ignored) { /* не был зарегистрирован */ }
        if (networkWatcher != null) networkWatcher.stop();
        if (callWatcher != null) handler.post(callWatcher::stop);
        if (thread != null) thread.quitSafely();
        super.onDestroy();
    }
}
