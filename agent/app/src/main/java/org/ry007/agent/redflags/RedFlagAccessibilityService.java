package org.ry007.agent.redflags;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.GroupLimit;
import org.ry007.agent.core.RedFlagsPolicy;
import org.ry007.agent.goal.GoalRuntime;
import org.ry007.agent.goal.ScreenProbe;
import org.ry007.agent.limit.GroupLimitRuntime;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/**
 * Читает текст в окнах мессенджеров и их уведомления (событие TYPE_NOTIFICATION_STATE_CHANGED, ADR-013 изменение 14.12.2026), только из приложений списка политики и только при смене содержимого, не чаще раза
 * в 1,5 секунды на приложение. Поля пароля пропускаются целиком. Остальной экран (другие приложения) не читается: список пакетов
 * задаётся службе динамически и сверяется ещё раз в коде. Включает службу человек в настройках специальных возможностей.
 * RY007-ASSUMPTION: DevicePolicyManager.setPermittedAccessibilityServices не используем: он только ограничивает другие службы и
 * может отключить подростку нужные (экранный диктор, переключатели), а нашу не включает.
 */
public class RedFlagAccessibilityService extends AccessibilityService {
    static volatile boolean connected;
    private static volatile boolean grantMode;   // активен обход включения доступа к уведомлениям (NotifAccessGranter)
    private static volatile WeakReference<RedFlagAccessibilityService> self = new WeakReference<>(null);
    static final String SOURCE_NOTICE = "a11y_notif";
    private static final long THROTTLE_MS = 1500L;
    private static final int MAX_NODES = 500, MAX_DEPTH = 30, MAX_TEXT = 500;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final java.util.Map<String, Long> lastScan = new java.util.HashMap<>();
    private final java.util.Set<String> pending = new java.util.HashSet<>();
    private ScreenProbe probe;   // ADR-019: проверка активности в приложениях цели дня

    public static boolean isConnected() {
        return connected;
    }

    /** Список пакетов или политика изменились: перенастроить фильтр событий. Вызывается из минутного тика. */
    public static void refresh() {
        RedFlagAccessibilityService s = self.get();
        if (s != null) s.applyConfig();
    }

    /** ADR-023: посмотреть страницу магазина через delayMs (она могла загрузиться без событий для нас). */
    public static void scanStore(long delayMs) {
        final RedFlagAccessibilityService s = self.get();
        if (s == null) return;
        s.handler.postDelayed(() -> {
            try {
                GroupLimitRuntime.get(s).onStoreWindow(s);
            } catch (RuntimeException e) {
                AgentLog.e("a11y store scan", e);
            }
        }, delayMs);
    }

    /** Войти в режим обхода: временно слушать и окно настроек (ADR-013, 17.12). Возврат фильтра — {@link #leaveGrantMode()}. */
    public static void enterGrantMode() {
        grantMode = true;
        refresh();
    }

    /** Выйти из режима обхода: уйти с экрана настроек (Назад) и вернуть фильтр к мессенджерам. */
    public static void leaveGrantMode() {
        grantMode = false;
        RedFlagAccessibilityService s = self.get();
        if (s == null) return;
        try {
            s.performGlobalAction(GLOBAL_ACTION_BACK);
            s.handler.postDelayed(() -> {
                try {
                    s.performGlobalAction(GLOBAL_ACTION_BACK);
                } catch (RuntimeException e) {
                    AgentLog.e("a11y leave grant back", e);
                }
            }, 350);
        } catch (RuntimeException e) {
            AgentLog.e("a11y leave grant", e);
        }
        s.applyConfig();
    }

    @Override
    protected void onServiceConnected() {
        connected = true;
        self = new WeakReference<>(this);
        applyConfig();
        if (probe == null) probe = new ScreenProbe(this, handler);
        probe.start();
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        connected = false;
        if (probe != null) probe.stop();
        Agent.get(this).eventThrottled("rf_a11y_down", "unbound", 3_600_000L);
        return super.onUnbind(intent);
    }

    @Override
    public void onInterrupt() {
        // ничего не держим
    }

    private void applyConfig() {
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) return;
            java.util.Set<String> pk = new java.util.LinkedHashSet<>(RedFlagRuntime.get(this).eventPackages());   // флажки и счётчики связи (ADR-017)
            pk.addAll(GoalRuntime.get(this).eventPackages());   // ADR-019: приложения цели дня (только факт действий, без содержимого)
            if (grantMode) pk.add(NotifAccessGranter.SETTINGS_PKG);   // на время обхода слушаем ещё и окно настроек
            String store = GroupLimitRuntime.get(this).storeEventPackage();   // ADR-023: только пока идёт окно установки
            if (store != null) pk.add(store);
            // выключено или списка нет: слушаем только собственный пакет (то есть никого), а не «все приложения»
            info.packageNames = !pk.isEmpty() ? pk.toArray(new String[0]) : new String[]{getPackageName()};
            setServiceInfo(info);
        } catch (RuntimeException e) {
            AgentLog.e("a11y config", e);
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        try {
            if (event == null || event.getPackageName() == null) return;
            final String pkg = event.getPackageName().toString();
            if (grantMode && NotifAccessGranter.isActive() && NotifAccessGranter.SETTINGS_PKG.equals(pkg)) {
                NotifAccessGranter.get().onSettingsWindow(this);   // только клики по НАШЕМУ переключателю; текст в движок не идёт
                return;
            }
            if (GroupLimit.PLAY_PACKAGE.equals(pkg) && GroupLimitRuntime.get(this).storeWindowActive()) {
                GroupLimitRuntime.get(this).onStoreWindow(this);   // ADR-023: только кнопка «Установить»; текст в движок не идёт
                return;
            }
            if (isInteraction(event.getEventType())) {
                // ADR-019: действие подростка в приложении цели. Берём только факт и пакет, текста события не читаем; красных флажков это не касается.
                GoalRuntime.get(this).onInteraction(pkg);
                return;
            }
            RedFlagRuntime rt = RedFlagRuntime.get(this);
            if (!rt.accepts(pkg)) return;
            if (event.getEventType() == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
                onNotificationEvent(pkg, event);   // не экран: без троттлинга и без getRootInActiveWindow
                return;
            }
            if (!rt.watches(pkg)) return;   // экран читаем только для красных флажков, не для счётчиков связи
            long now = android.os.SystemClock.elapsedRealtime();
            Long last = lastScan.get(pkg);
            if (last != null && now >= last && now - last < THROTTLE_MS) {
                if (pending.add(pkg)) {   // последнее состояние экрана не пропускаем: один отложенный просмотр
                    handler.postDelayed(() -> {
                        pending.remove(pkg);
                        scan(pkg);
                    }, THROTTLE_MS);
                }
                return;
            }
            scan(pkg);
        } catch (RuntimeException e) {
            AgentLog.e("a11y event", e);
        }
    }

    private static boolean isInteraction(int type) {
        return type == AccessibilityEvent.TYPE_VIEW_CLICKED || type == AccessibilityEvent.TYPE_VIEW_SCROLLED
                || type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED || type == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START;
    }

    /** Уведомление, показанное системой: если в событии есть Notification, читаем его так же, как служба уведомлений; иначе берём text события. */
    private void onNotificationEvent(String pkg, AccessibilityEvent event) {
        RedFlagRuntime rt = RedFlagRuntime.get(this);
        android.os.Parcelable data = event.getParcelableData();
        RedFlagRuntime.Notice notice = null;
        if (data instanceof android.app.Notification) {
            android.app.Notification n = (android.app.Notification) data;
            if ((n.flags & (android.app.Notification.FLAG_GROUP_SUMMARY | android.app.Notification.FLAG_ONGOING_EVENT)) != 0) return;
            notice = NoticeExtract.fromNotification(pkg, n, SOURCE_NOTICE);
        }
        if (notice == null) {
            List<CharSequence> texts = event.getText();
            StringBuilder sb = new StringBuilder();
            if (texts != null) {
                for (CharSequence t : texts) {
                    if (t == null || t.length() == 0) continue;
                    if (sb.length() > 0) sb.append(' ');
                    sb.append(t.length() > MAX_TEXT ? t.subSequence(0, MAX_TEXT) : t);
                }
            }
            if (sb.length() < 3) return;
            notice = new RedFlagRuntime.Notice(pkg, null, sb.toString(), null, null, false);
            notice.source = SOURCE_NOTICE;
        }
        rt.onNotice(notice);
    }

    private void scan(String pkg) {
        lastScan.put(pkg, android.os.SystemClock.elapsedRealtime());
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        try {
            if (root.getPackageName() == null || !pkg.contentEquals(root.getPackageName())) return;   // окно уже другого приложения
            List<String> lines = new ArrayList<>();
            int[] budget = {MAX_NODES};
            walk(root, 0, lines, budget);
            if (lines.isEmpty()) return;
            String title = null;
            try {
                if (root.getWindow() != null && root.getWindow().getTitle() != null) title = root.getWindow().getTitle().toString();
            } catch (RuntimeException e) {
                title = null;
            }
            RedFlagRuntime.get(this).onScreen(pkg, title, lines);
        } finally {
            recycle(root);
        }
    }

    private void walk(AccessibilityNodeInfo node, int depth, List<String> out, int[] budget) {
        if (node == null || depth > MAX_DEPTH || budget[0]-- <= 0) return;
        if (node.isPassword()) return;   // поле пароля: ни текста, ни детей
        CharSequence t = node.getText();
        String text = null;
        if (t != null && t.length() >= 3) {
            text = t.length() > MAX_TEXT ? t.subSequence(0, MAX_TEXT).toString() : t.toString();
            out.add(text);
        }
        // Telegram и др. кладут текст сообщения в описание, а не в text; одинаковое с text не дублируем
        CharSequence d = node.getContentDescription();
        if (d != null && d.length() >= 3) {
            String ds = d.length() > MAX_TEXT ? d.subSequence(0, MAX_TEXT).toString() : d.toString();
            if (!ds.equals(text)) out.add(ds);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            try {
                walk(child, depth + 1, out, budget);
            } finally {
                recycle(child);
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static void recycle(AccessibilityNodeInfo n) {
        try {
            n.recycle();
        } catch (RuntimeException e) {
            // уже возвращён
        }
    }
}
