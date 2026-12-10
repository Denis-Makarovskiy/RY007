package org.ry007.agent.redflags;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.RedFlagsPolicy;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/**
 * Читает текст в окнах мессенджеров (ADR-013), только из приложений списка политики и только при смене содержимого, не чаще раза
 * в 1,5 секунды на приложение. Поля пароля пропускаются целиком. Остальной экран (другие приложения) не читается: список пакетов
 * задаётся службе динамически и сверяется ещё раз в коде. Включает службу человек в настройках специальных возможностей.
 * RY007-ASSUMPTION: DevicePolicyManager.setPermittedAccessibilityServices не используем: он только ограничивает другие службы и
 * может отключить подростку нужные (экранный диктор, переключатели), а нашу не включает.
 */
public class RedFlagAccessibilityService extends AccessibilityService {
    static volatile boolean connected;
    private static volatile WeakReference<RedFlagAccessibilityService> self = new WeakReference<>(null);
    private static final long THROTTLE_MS = 1500L;
    private static final int MAX_NODES = 500, MAX_DEPTH = 30, MAX_TEXT = 500;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final java.util.Map<String, Long> lastScan = new java.util.HashMap<>();
    private final java.util.Set<String> pending = new java.util.HashSet<>();

    public static boolean isConnected() {
        return connected;
    }

    /** Список пакетов или политика изменились: перенастроить фильтр событий. Вызывается из минутного тика. */
    public static void refresh() {
        RedFlagAccessibilityService s = self.get();
        if (s != null) s.applyConfig();
    }

    @Override
    protected void onServiceConnected() {
        connected = true;
        self = new WeakReference<>(this);
        applyConfig();
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        connected = false;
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
            RedFlagsPolicy p = RedFlagRuntime.get(this).policy();
            // выключено или списка нет: слушаем только собственный пакет (то есть никого), а не «все приложения»
            info.packageNames = p.enabled && !p.packages.isEmpty() ? p.packageList().toArray(new String[0]) : new String[]{getPackageName()};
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
            if (!RedFlagRuntime.get(this).watches(pkg)) return;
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
        if (t != null && t.length() >= 3) {
            String s = t.length() > MAX_TEXT ? t.subSequence(0, MAX_TEXT).toString() : t.toString();
            out.add(s);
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
