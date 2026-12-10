package org.ry007.agent.ui;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import org.ry007.agent.Agent;
import org.ry007.agent.T;
import org.ry007.agent.core.Measure;
import org.ry007.agent.signals.Appeals;

import java.lang.ref.WeakReference;

/**
 * Экран «телефон заблокирован родителем» (мера block_device). Работает в режиме lock task: кроме этого экрана и звонилки
 * ничего не открывается. Показывает причину (если родитель не выключил), срок и кнопки «Оспорить» и «Экстренный вызов».
 * Сам закрывается и снимает lock task, когда мера кончилась (серверное время) или отменена.
 */
public class BlockedDeviceActivity extends Activity {
    private static volatile WeakReference<BlockedDeviceActivity> current = new WeakReference<>(null);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Agent agent;
    private String measureId = "";
    private final Runnable check = new Runnable() {
        @Override public void run() {
            refresh();
            handler.postDelayed(this, 2000);
        }
    };

    /** Попросить открытый экран перепроверить, нужна ли ещё блокировка. */
    public static void requestRefresh() {
        final BlockedDeviceActivity a = current.get();
        if (a != null) a.runOnUiThread(a::refresh);
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        agent = Agent.get(this);
        current = new WeakReference<>(this);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        build();
    }

    private void build() {
        Measure block = agent.currentPlan().blockDevice;
        LinearLayout col = UiKit.column(this);
        col.addView(UiKit.title(this, T.BLOCKED_TITLE));
        if (block == null) {
            col.addView(UiKit.text(this, T.BLOCKED_NO_REASON, 18, false));
        } else {
            measureId = block.id;
            col.addView(UiKit.text(this, block.reason != null ? T.reason(block.reason) : T.BLOCKED_NO_REASON, 20, false));
            col.addView(UiKit.text(this, T.until(UiKit.when(block.expiresAtMs)), 16, false));
        }
        final EditText say = UiKit.input(this, "Что вы хотите сказать родителю (необязательно)", true);
        col.addView(UiKit.spacer(this, 16));
        col.addView(say);
        // ADR-012: экран блокировки работает без кода, «Оспорить» просит код доступа; «Экстренный вызов» всегда свободен
        col.addView(UiKit.button(this, T.APPEAL, v -> AccessUi.require(this, agent, () -> {
            boolean sent = !measureId.isEmpty() && Appeals.send(agent, measureId, say.getText().toString());
            Toast.makeText(this, sent ? T.APPEAL_SENT : T.APPEAL_WAIT, Toast.LENGTH_LONG).show();
        })));
        col.addView(UiKit.button(this, T.EMERGENCY, v -> startActivity(new Intent(Intent.ACTION_DIAL))));
        setContentView(UiKit.scroll(this, col));
    }

    private void refresh() {
        Measure block = agent.currentPlan().blockDevice;
        if (block == null) {
            try {
                if (isLocked()) stopLockTask();
            } catch (RuntimeException ignored) { /* уже не в режиме */ }
            finish();
        } else if (!isLocked()) {
            try {
                startLockTask();
            } catch (RuntimeException ignored) { /* пакет ещё не в списке lock task: повторим на следующем тике */ }
        }
    }

    private boolean isLocked() {
        ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        return am != null && am.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE;
    }

    @Override protected void onResume() { super.onResume(); handler.post(check); }
    @Override protected void onPause() { super.onPause(); handler.removeCallbacks(check); }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (current.get() == this) current = new WeakReference<>(null);
    }

    @Override public void onBackPressed() { /* назад закрыт: выйти можно только когда мера кончится */ }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        return keyCode == KeyEvent.KEYCODE_BACK || super.onKeyDown(keyCode, event);
    }
}
