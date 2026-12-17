package org.ry007.agent.redflags;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.accessibility.AccessibilityNodeInfo;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.NotifAccessAutoGrant;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * НАМЕРЕННЫЙ обход экрана согласия для доступа к уведомлениям (ADR-013, решение владельца RY007 от 17.12.2026). Владелец устройства
 * не может выдать этот доступ программно, телефон не в руках родителя, поэтому наша служба специальных возможностей сама открывает
 * экран переключателя НАШЕГО listener'а и подтверждает его. Строго ограничено:
 * <ul>
 *   <li>открываем системой предусмотренный прямой экран переключателя именно нашего компонента
 *       ({@link RedFlagNotificationService}), а не общий список — чужие переключатели не трогаем;</li>
 *   <li>работаем только пока активна попытка; с экрана настроек ничего не читаем в движок флажков;</li>
 *   <li>не чаще раза в сутки ({@link NotifAccessAutoGrant#COOLDOWN_MS}); по исходу — событие родителю.</li>
 * </ul>
 * Решения «пора ли пытаться» и «какой статус» — в чистом {@link NotifAccessAutoGrant} (покрыто JVM-тестами). Здесь клики по узлам,
 * Intent и ожидание отсчёта HyperOS. RY007-ASSUMPTION: на живом HyperOS не проверено (нет устройства и Android SDK в контейнере);
 * тексты кнопки подтверждения и наличие/длительность отсчёта взяты из общих знаний.
 */
public final class NotifAccessGranter {
    private static final NotifAccessGranter INSTANCE = new NotifAccessGranter();

    /** Пакет системных настроек, где живёт экран переключателя доступа к уведомлениям (в т.ч. на HyperOS). */
    static final String SETTINGS_PKG = "com.android.settings";
    private static final String STATE_LAST = "nacc_autogrant_last_ms";

    /** Тексты кнопки подтверждения в диалоге «разрешить доступ к уведомлениям». RY007-ASSUMPTION: на HyperOS не проверено. */
    private static final List<String> ALLOW_LABELS = Arrays.asList("разрешить", "allow", "ок", "ok", "да", "yes");
    private static final int MAX_NODES = 400, MAX_DEPTH = 25;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private volatile boolean active;
    private long attemptDeadlineMs;   // elapsedRealtime: общий предел попытки
    private long allowDeadlineMs;      // elapsedRealtime: до каких пор ждём, пока «Разрешить» перестанет быть на отсчёте
    private boolean toggleFound, allowAppeared, allowBecameUsable;
    private Agent agent;

    private NotifAccessGranter() {}

    public static NotifAccessGranter get() {
        return INSTANCE;
    }

    public static boolean isActive() {
        return INSTANCE.active;
    }

    /** Минутный тик (ADR-013): если пора — начать попытку. Вызывается из {@code Boot.checkRedFlags}, когда доступа к уведомлениям нет. */
    public void maybeStart(Agent agent, boolean rfEnabled, boolean a11yConnected, boolean notifAccess) {
        if (active) return;
        long now = System.currentTimeMillis();
        long last = agent.state.getLong(STATE_LAST, 0);
        boolean bound = agent.credentials() != null;
        if (!NotifAccessAutoGrant.shouldAttempt(rfEnabled, bound, agent.revoked(), a11yConnected, notifAccess, last, now)) return;
        agent.state.putLong(STATE_LAST, now);   // пишем сразу: даже при сбое не частим чаще раза в сутки
        start(agent);
    }

    private void start(Agent agent) {
        this.agent = agent;
        this.toggleFound = this.allowAppeared = this.allowBecameUsable = false;
        this.attemptDeadlineMs = SystemClock.elapsedRealtime() + NotifAccessAutoGrant.ATTEMPT_BUDGET_MS;
        this.allowDeadlineMs = 0;
        this.active = true;
        AgentLog.i("nacc-autogrant: start (служба спецвозможностей попробует включить доступ к уведомлениям)");
        RedFlagAccessibilityService.enterGrantMode();   // слушать окно настроек на время попытки
        if (!openToggleScreen(agent.context)) {
            AgentLog.w("nacc-autogrant: не удалось открыть экран переключателя");
            finish(NotifAccessAutoGrant.OPEN_FAILED);
            return;
        }
        // страховка: если экран не пришёл службе или исход не определился — закрыть по общему пределу
        handler.postDelayed(this::timeoutTick, NotifAccessAutoGrant.ATTEMPT_BUDGET_MS + 500);
    }

    /** Прямой экран переключателя именно нашего listener'а (Android 11+), с откатом на общий список. */
    private boolean openToggleScreen(Context c) {
        ComponentName ours = new ComponentName(c, RedFlagNotificationService.class);
        if (Build.VERSION.SDK_INT >= 30 && tryStart(c, new Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, ours.flattenToString()))) {
            return true;
        }
        return tryStart(c, new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
    }

    private boolean tryStart(Context c, Intent i) {
        try {
            c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
            return true;
        } catch (RuntimeException e) {
            AgentLog.e("nacc-autogrant: startActivity", e);
            return false;
        }
    }

    /** Пришло событие от окна настроек. Вызывается службой только пока {@link #isActive()} и пакет — настройки. */
    void onSettingsWindow(AccessibilityService service) {
        if (!active) return;
        try {
            if (RedFlagAccess.notificationAccess(service)) {   // уже выдано (например, переключатель был включён)
                finish(NotifAccessAutoGrant.OK);
                return;
            }
            if (SystemClock.elapsedRealtime() > attemptDeadlineMs) {
                finish(NotifAccessAutoGrant.outcome(toggleFound, allowAppeared, allowBecameUsable, false));
                return;
            }
            AccessibilityNodeInfo root = service.getRootInActiveWindow();
            if (root == null) return;
            try {
                if (!toggleFound) {
                    if (tryToggle(root)) {
                        toggleFound = true;
                        AgentLog.i("nacc-autogrant: переключатель нашего listener'а нажат");
                    }
                    return;   // диалог подтверждения разберём на следующем событии окна
                }
                tryAllow(service, root);
            } finally {
                recycle(root);
            }
        } catch (RuntimeException e) {
            AgentLog.e("nacc-autogrant: событие настроек", e);
            finish(NotifAccessAutoGrant.EXCEPTION);
        }
    }

    /** Нажать выключенный переключатель на экране переключателя именно нашего компонента. */
    private boolean tryToggle(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo sw = findSwitch(root, new int[]{MAX_NODES}, 0);
        if (sw == null) return false;
        try {
            if (sw.isChecked()) return false;   // уже включён — ждём, пока система подтвердит доступ
            AccessibilityNodeInfo target = sw.isClickable() ? sw : clickableAncestor(sw);
            return target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        } finally {
            recycle(sw);
        }
    }

    /** Найти и нажать кнопку подтверждения; на HyperOS она может быть на отсчёте — тогда ждём до {@link #allowDeadlineMs}. */
    private void tryAllow(AccessibilityService service, AccessibilityNodeInfo root) {
        AccessibilityNodeInfo allow = findAllowButton(root, new int[]{MAX_NODES}, 0);
        if (allow == null) return;
        try {
            allowAppeared = true;
            if (allowDeadlineMs == 0) allowDeadlineMs = SystemClock.elapsedRealtime() + NotifAccessAutoGrant.ALLOW_WAIT_MS;
            if (allow.isEnabled() && allow.isClickable()) {
                allowBecameUsable = true;
                boolean clicked = allow.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                AgentLog.i("nacc-autogrant: нажата кнопка подтверждения (" + clicked + ")");
                // дать системе записать разрешение, затем проверить и закрыть
                handler.postDelayed(() -> finish(NotifAccessAutoGrant.outcome(true, true, true,
                        RedFlagAccess.notificationAccess(service))), 600);
            } else if (SystemClock.elapsedRealtime() < allowDeadlineMs) {
                AgentLog.i("nacc-autogrant: кнопка подтверждения на отсчёте, ждём");
                handler.postDelayed(() -> pollAllow(service), 1000);
            } else {
                finish(NotifAccessAutoGrant.BLOCKED_COUNTDOWN);
            }
        } finally {
            recycle(allow);
        }
    }

    private void pollAllow(AccessibilityService service) {
        if (!active) return;
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) {
            if (SystemClock.elapsedRealtime() < allowDeadlineMs) handler.postDelayed(() -> pollAllow(service), 1000);
            else finish(NotifAccessAutoGrant.BLOCKED_COUNTDOWN);
            return;
        }
        try {
            tryAllow(service, root);
        } finally {
            recycle(root);
        }
    }

    private void timeoutTick() {
        if (!active) return;
        AgentLog.i("nacc-autogrant: превышен предел попытки");
        finish(NotifAccessAutoGrant.outcome(toggleFound, allowAppeared, allowBecameUsable, false));
    }

    private void finish(String status) {
        if (!active) return;
        active = false;
        handler.removeCallbacksAndMessages(null);
        try {
            if (agent != null) {
                agent.event(NotifAccessAutoGrant.EVENT, status, 1);
                AgentLog.i("nacc-autogrant: итог " + status);
            }
        } catch (RuntimeException e) {
            AgentLog.e("nacc-autogrant: событие итога", e);
        }
        RedFlagAccessibilityService.leaveGrantMode();   // вернуть фильтр к мессенджерам и уйти с экрана настроек
        agent = null;
    }

    // --- поиск узлов (ограниченный обход) ---

    private AccessibilityNodeInfo findSwitch(AccessibilityNodeInfo node, int[] budget, int depth) {
        if (node == null || depth > MAX_DEPTH || budget[0]-- <= 0) return null;
        CharSequence cls = node.getClassName();
        if (cls != null) {
            String s = cls.toString();
            if (s.endsWith("Switch") || s.endsWith("SwitchCompat") || s.endsWith("ToggleButton")
                    || s.endsWith("CheckBox") || node.isCheckable()) {
                return AccessibilityNodeInfo.obtain(node);
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            try {
                AccessibilityNodeInfo hit = findSwitch(child, budget, depth + 1);
                if (hit != null) return hit;
            } finally {
                recycle(child);
            }
        }
        return null;
    }

    private AccessibilityNodeInfo findAllowButton(AccessibilityNodeInfo node, int[] budget, int depth) {
        if (node == null || depth > MAX_DEPTH || budget[0]-- <= 0) return null;
        if (matchesAllow(node.getText()) || matchesAllow(node.getContentDescription())) {
            return node.isClickable() ? AccessibilityNodeInfo.obtain(node) : firstClickableSelfOrAncestor(node);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            try {
                AccessibilityNodeInfo hit = findAllowButton(child, budget, depth + 1);
                if (hit != null) return hit;
            } finally {
                recycle(child);
            }
        }
        return null;
    }

    private static boolean matchesAllow(CharSequence cs) {
        if (cs == null) return false;
        String t = cs.toString().trim().toLowerCase(Locale.ROOT);
        if (t.isEmpty() || t.length() > 40) return false;   // длинный текст — это пояснение диалога, не кнопка
        for (String label : ALLOW_LABELS) if (t.equals(label)) return true;
        return false;
    }

    private static AccessibilityNodeInfo firstClickableSelfOrAncestor(AccessibilityNodeInfo node) {
        if (node.isClickable()) return AccessibilityNodeInfo.obtain(node);
        return clickableAncestor(node);
    }

    private static AccessibilityNodeInfo clickableAncestor(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo p = node.getParent();
        int guard = 0;
        while (p != null && guard++ < 8) {
            if (p.isClickable()) return p;
            AccessibilityNodeInfo next = p.getParent();
            recycle(p);
            p = next;
        }
        recycle(p);
        return null;
    }

    @SuppressWarnings("deprecation")
    private static void recycle(AccessibilityNodeInfo n) {
        if (n == null) return;
        try {
            n.recycle();
        } catch (RuntimeException e) {
            // уже возвращён
        }
    }
}
