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
import org.ry007.agent.core.GoalGate;
import org.ry007.agent.goal.GoalRuntime;
import org.ry007.agent.limit.GroupLimitRuntime;
import org.ry007.agent.sched.Boot;
import org.ry007.agent.signals.SignalCollector;
import org.ry007.agent.ui.GateActivity;
import org.ry007.agent.ui.GoalActivity;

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

    /** Для будильника повторной проверки цели дня по истечении разблокировки (ADR-019). */
    private static volatile WatchService self;

    private Agent agent;
    private GoalRuntime goal;
    private GroupLimitRuntime limit;
    private volatile String goalFg = "";   // приложение, для которого окно цели уже решено (повторные события того же приложения пропускаем)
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
            try {
                goal.tick();   // ADR-019: время в приложениях цели, выполнение пунктов
                recheckGoalIfGrantExpired();
            } catch (RuntimeException e) {
                AgentLog.e("goal tick", e);
            }
            try {
                limit.tick();   // ADR-023: общий лимит группы
            } catch (RuntimeException e) {
                AgentLog.e("group limit tick", e);
            }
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
                limit.setScreenOn(true);
            } else if (Intent.ACTION_SCREEN_OFF.equals(a)) {
                screenOn = false;
                handler.removeCallbacks(poll);
                agent.gate.reset();
                goalFg = "";
                goal.onScreenOff();
                limit.setScreenOn(false);
            } else if (Intent.ACTION_USER_PRESENT.equals(a)) {
                limit.setScreenOn(true);
            } else if (Intent.ACTION_PACKAGE_ADDED.equals(a)) {
                final String added = intent.getData() == null ? null : intent.getData().getSchemeSpecificPart();
                handler.post(() -> {
                    new SignalCollector(agent).collectInstalls();
                    Boot.tick(getApplicationContext());
                    limit.onPackageAdded(added);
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
        goal = GoalRuntime.get(this);
        limit = GroupLimitRuntime.get(this);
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
        self = this;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        screenOn = pm == null || pm.isInteractive();
        limit.attach(handler);
        limit.setScreenOn(screenOn);
        cursor = System.currentTimeMillis();
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_USER_PRESENT);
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
                String pkg = e.getPackageName();
                if (plan == null) plan = agent.currentPlan();
                if (!pkg.equals(getPackageName())) goal.onForeground(pkg);   // счётчик активности цели (ADR-019)
                boolean blocked = plan.blockDevice != null || plan.suspend.containsKey(pkg);
                // ADR-023: порядок — блок устройства, приостановка, лимит группы, пауза, цель дня. Забрал лимит — прочие окна не показываем.
                if (!pkg.equals(getPackageName()) && checkLimit(pkg, blocked)) continue;
                EnforcementPlan.Gate g = agent.gate.onForeground(pkg, ts, plan.gates);
                if (g != null) {
                    showGate(pkg, g);   // меры по риску главнее окна цели; цель проверится при следующем запуске, когда экран меры пройден
                } else if (!blocked) {
                    checkGoal(pkg, false);
                }
            } else if (e.getEventType() == UsageEvents.Event.ACTIVITY_PAUSED) {
                agent.gate.onBackground(e.getPackageName(), ts);
                goal.onBackground(e.getPackageName());
                if (e.getPackageName().equals(goalFg)) goalFg = "";
            }
        }
        cursor = Math.max(maxTs + 1, now - 3000);   // небольшое перекрытие: запоздавшие события; повторы безвредны (шлюз идемпотентен)
    }

    private boolean checkLimit(String pkg, boolean blocked) {
        try {
            return limit.onForeground(pkg, blocked);
        } catch (RuntimeException e) {
            AgentLog.e("group limit check", e);
            return false;
        }
    }

    /** Окно цели дня (ADR-019) для приложения, вышедшего на передний план. force — повторная проверка после конца разблокировки. */
    private void checkGoal(String pkg, boolean force) {
        try {
            if (pkg == null || pkg.isEmpty() || pkg.equals(getPackageName())) return;
            if (!force && pkg.equals(goalFg)) return;
            if (GoalActivity.showing) return;   // окно уже открыто: не пересобирать пазл
            if (pkg.equals(limit.protectionTarget())) {   // ADR-023: сюда увёл лимит; до замка цели, иначе взаимная блокировка
                goalFg = pkg;
                return;
            }
            GoalGate.Decision d = goal.evaluate(pkg);
            goalFg = pkg;
            if (d.gated()) showGoal(pkg);
        } catch (RuntimeException e) {
            AgentLog.e("goal check", e);
        }
    }

    private void showGoal(String pkg) {
        Intent i = new Intent(this, GoalActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NO_HISTORY
                        | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                .putExtra(GoalActivity.EXTRA_PKG, pkg);
        try {
            startActivity(i);   // как GateActivity: владелец устройства вправе запускать экран из фона. RY007-ASSUMPTION: проверить на Android 15 / HyperOS
        } catch (RuntimeException ex) {
            agent.eventThrottled("goal_gate_failed", "start_refused", 3_600_000);   // ADR-019, петля обратной связи: окно не открылось
            AgentLog.e("start goal gate", ex);
        }
    }

    private void recheckGoalIfGrantExpired() {
        if (goal.takeGrantExpiry()) checkGoal(goal.currentForeground(), true);
    }

    /** Разблокировка цели кончится через delayMs (монотонные часы телефона): проверить приложение на экране заново. Минутный тик — запасной путь. */
    public static void scheduleGoalRecheck(long delayMs) {
        final WatchService s = self;
        if (s == null || s.handler == null) return;
        s.handler.postDelayed(() -> {
            try {
                s.recheckGoalIfGrantExpired();
            } catch (RuntimeException e) {
                AgentLog.e("goal recheck", e);
            }
        }, delayMs + 500);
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
        if (self == this) self = null;
        if (limit != null) limit.detach();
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
