package org.ry007.agent.ui;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.ry007.agent.Agent;
import org.ry007.agent.T;
import org.ry007.agent.signals.Appeals;

/** Экран перед запуском приложения: предупреждение (warn) или пауза N секунд (pause_before_launch) с причиной, затем пропуск. */
public class GateActivity extends Activity {
    public static final String EXTRA_PKG = "pkg";
    public static final String EXTRA_MEASURE = "measure";
    public static final String EXTRA_PAUSE = "pause";
    public static final String EXTRA_WAIT = "wait";
    public static final String EXTRA_REASON = "reason";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Agent agent;
    private String pkg = "";
    private String measure = "";
    private int left;
    private Button open;
    private final Runnable tickDown = new Runnable() {
        @Override public void run() {
            left--;
            updateOpen();
            if (left > 0) handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        agent = Agent.get(this);
        setShowWhenLocked(true);
        show(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        show(intent);
    }

    private void show(Intent in) {
        handler.removeCallbacks(tickDown);
        pkg = in.getStringExtra(EXTRA_PKG) == null ? "" : in.getStringExtra(EXTRA_PKG);
        measure = in.getStringExtra(EXTRA_MEASURE) == null ? "" : in.getStringExtra(EXTRA_MEASURE);
        boolean pause = in.getBooleanExtra(EXTRA_PAUSE, false);
        left = pause ? Math.max(1, in.getIntExtra(EXTRA_WAIT, 10)) : 0;
        String reason = in.getStringExtra(EXTRA_REASON);

        LinearLayout col = UiKit.column(this);
        col.addView(UiKit.title(this, pause ? T.GATE_PAUSE_TITLE : T.GATE_WARN_TITLE));
        col.addView(UiKit.text(this, label(pkg), 20, true));
        col.addView(UiKit.text(this, reason != null ? T.reason(reason) : T.GATE_NO_REASON, 18, false));
        col.addView(UiKit.spacer(this, 16));
        open = UiKit.button(this, T.GATE_OPEN, v -> proceed());
        col.addView(open);
        col.addView(UiKit.button(this, T.GATE_CANCEL, v -> goHome()));
        TextView appeal = UiKit.text(this, T.APPEAL, 16, false);
        appeal.setPadding(0, UiKit.dp(this, 16), 0, 0);
        // ADR-012: сам экран паузы работает без кода (мера должна действовать), а «Оспорить» просит код доступа
        appeal.setOnClickListener(v -> AccessUi.require(this, agent, () -> {
            boolean sent = !measure.isEmpty() && Appeals.send(agent, measure, "");
            Toast.makeText(this, sent ? T.APPEAL_SENT : T.APPEAL_WAIT, Toast.LENGTH_LONG).show();
        }));
        col.addView(appeal);
        setContentView(UiKit.scroll(this, col));
        updateOpen();
        if (left > 0) handler.postDelayed(tickDown, 1000);
    }

    private void updateOpen() {
        open.setEnabled(left <= 0);
        open.setText(left > 0 ? T.gateWait(left) : T.GATE_OPEN);
    }

    private String label(String p) {
        try {
            PackageManager pm = getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(p, 0)));
        } catch (PackageManager.NameNotFoundException e) {
            return p;
        }
    }

    private void proceed() {
        agent.gate.markPassed(pkg, System.currentTimeMillis());
        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        finish();
        if (launch != null) startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private void goHome() {
        finish();
        startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    @Override public void onBackPressed() { goHome(); }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(tickDown);
        super.onDestroy();
    }
}
