package org.ry007.agent.goal;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Handler;
import android.view.Display;

import org.ry007.agent.AgentLog;
import org.ry007.agent.core.ActivityMeter;
import org.ry007.agent.core.FrameDiff;

import java.util.Random;

/**
 * Проверка «экран живой» для цели дня (ADR-019): пока приложение цели на экране и цель не выполнена, раз в минуту в случайную секунду
 * службы спецвозможностей делают снимок ({@code takeScreenshot}, Android 11+), он сразу уменьшается до 32×32 в оттенках серого и
 * сравнивается с предыдущим. Снимок живёт только в памяти на время этого вызова: ни на диск, ни в сеть он не попадает, дальше идёт
 * лишь результат «изменился / не изменился / недоступен». Любой сбой (Android ниже 11, запрет снимков, защищённое окно, слишком частый
 * вызов) — «недоступен»: минуты тогда считаются по действиям подростка.
 */
public final class ScreenProbe {
    private final AccessibilityService svc;
    private final Handler handler;
    private final GoalRuntime goal;
    private final Random rnd = new Random();
    private byte[] prev;
    private String prevPkg = "";
    private boolean running;

    private final Runnable cycle = new Runnable() {
        @Override public void run() {
            if (!running) return;
            handler.postDelayed(shoot, 8_000 + rnd.nextInt(44_000));   // случайная секунда этой минуты
            handler.postDelayed(this, 60_000);
        }
    };

    private final Runnable shoot = new Runnable() {
        @Override public void run() {
            try {
                capture();
            } catch (RuntimeException e) {
                AgentLog.e("goal screenshot", e);
            }
        }
    };

    public ScreenProbe(AccessibilityService svc, Handler handler) {
        this.svc = svc;
        this.handler = handler;
        this.goal = GoalRuntime.get(svc);
    }

    public void start() {
        if (running) return;
        running = true;
        handler.postDelayed(cycle, 30_000);
    }

    public void stop() {
        running = false;
        handler.removeCallbacks(cycle);
        handler.removeCallbacks(shoot);
        prev = null;
        prevPkg = "";
    }

    private void capture() {
        final String pkg = goal.foregroundGoalPackage();
        if (pkg == null) {
            prev = null;
            prevPkg = "";
            return;
        }
        if (Build.VERSION.SDK_INT < 30) {
            goal.onScreen(pkg, ActivityMeter.Screen.UNAVAILABLE);
            return;
        }
        take(pkg);
    }

    // RY007-ASSUMPTION: takeScreenshot и canTakeScreenshot (API 30) без SDK не собирались и на живом Redmi не проверены.
    @android.annotation.TargetApi(30)
    private void take(final String pkg) {
        svc.takeScreenshot(Display.DEFAULT_DISPLAY, svc.getMainExecutor(), new AccessibilityService.TakeScreenshotCallback() {
            @Override public void onSuccess(AccessibilityService.ScreenshotResult result) {
                byte[] gray = null;
                Bitmap hw = null, soft = null, small = null;
                try {
                    hw = Bitmap.wrapHardwareBuffer(result.getHardwareBuffer(), result.getColorSpace());
                    if (hw != null) {
                        soft = hw.copy(Bitmap.Config.ARGB_8888, false);
                        if (soft != null) {
                            small = Bitmap.createScaledBitmap(soft, FrameDiff.SIDE, FrameDiff.SIDE, true);
                            gray = toGray(small);
                        }
                    }
                } catch (RuntimeException | OutOfMemoryError e) {
                    gray = null;
                } finally {
                    if (small != null && small != soft) small.recycle();
                    if (soft != null) soft.recycle();
                    if (hw != null) hw.recycle();
                    try {
                        result.getHardwareBuffer().close();
                    } catch (RuntimeException ignored) { /* уже закрыт */ }
                }
                report(pkg, gray);
            }

            @Override public void onFailure(int errorCode) {
                report(pkg, null);
            }
        });
    }

    private static byte[] toGray(Bitmap b) {
        int[] px = new int[FrameDiff.SIZE];
        b.getPixels(px, 0, FrameDiff.SIDE, 0, 0, FrameDiff.SIDE, FrameDiff.SIDE);
        byte[] g = new byte[FrameDiff.SIZE];
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            g[i] = (byte) (((c >> 16 & 0xff) * 299 + (c >> 8 & 0xff) * 587 + (c & 0xff) * 114) / 1000);
        }
        return g;
    }

    /** Результат снимка: gray == null — снимок недоступен. Если приложение тем временем сменилось, результат выбрасывается. */
    private void report(String pkg, byte[] gray) {
        if (!pkg.equals(goal.foregroundGoalPackage())) {
            prev = null;
            prevPkg = "";
            return;
        }
        if (gray == null || FrameDiff.looksBlack(gray)) {
            prev = null;
            goal.onScreen(pkg, ActivityMeter.Screen.UNAVAILABLE);
            return;
        }
        if (prev == null || !pkg.equals(prevPkg)) {   // первый снимок приложения: сравнивать пока не с чем
            prev = gray;
            prevPkg = pkg;
            return;
        }
        ActivityMeter.Screen s = FrameDiff.compare(prev, gray);
        prev = gray;
        goal.onScreen(pkg, s);
    }
}
