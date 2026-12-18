package org.ry007.agent.ui;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.T;
import org.ry007.agent.core.ActivityMeter;
import org.ry007.agent.core.DayGoal;
import org.ry007.agent.core.GoalDayState;
import org.ry007.agent.core.GoalGate;
import org.ry007.agent.core.PuzzleProgression;
import org.ry007.agent.goal.GoalRuntime;

/**
 * Окно цели дня (ADR-019): поверх прикрытого приложения. Цель и прогресс по пунктам, кнопки «Открыть …» для приложений цели и
 * «Я сделал» для ручных пунктов, затем кнопка напоминания (первая разблокировка за день) или пазл. «Назад» и «домой» всегда ведут на
 * главный экран и разблокировкой не считаются: звонки и экстренная помощь не отрезаются, просто приложение не открывается. Код доступа
 * не нужен: это действия подростка, а не обход меры. Каждое показанное окно пишет событие goal_gate с исходом.
 */
public class GoalActivity extends Activity {
    public static final String EXTRA_PKG = "pkg";

    /** Окно открыто сейчас: повторная проверка по истечении разблокировки поверх него не запускается. */
    public static volatile boolean showing;

    private Agent agent;
    private GoalRuntime goalRt;
    private DayGoal goal;
    private GoalGate.Decision decision;
    private String pkg = "";
    private String outcome = "left";
    private boolean emitted;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        agent = Agent.get(this);
        goalRt = GoalRuntime.get(this);
        setShowWhenLocked(true);
        showing = true;
        show(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        emitOutcome();   // прежнее окно закрыто, новое — новое событие
        show(intent);
    }

    private void show(Intent in) {
        pkg = in.getStringExtra(EXTRA_PKG) == null ? "" : in.getStringExtra(EXTRA_PKG);
        outcome = "left";
        emitted = false;
        goal = goalRt.activeGoal();
        decision = goal == null ? GoalGate.NONE : goalRt.evaluate(pkg);
        if (goal == null || !decision.gated()) {   // цель уже выполнена или кончилась: окно не нужно
            emitted = true;
            finish();
            if (!pkg.isEmpty()) launch(pkg);
            return;
        }
        build();
    }

    private void build() {
        long now = agent.eventTime();
        ActivityMeter meter = goalRt.meter(goal);
        GoalDayState day = goalRt.dayState(goal);
        LinearLayout col = UiKit.column(this);
        col.addView(UiKit.title(this, T.GOAL_TITLE_PREFIX + ": " + goal.title));
        col.addView(UiKit.text(this, decision.kind == GoalGate.Kind.PUZZLE ? T.GOAL_PUZZLE_HINT : T.GOAL_REMEMBER_HINT, 16, false));
        col.addView(UiKit.spacer(this, 8));
        boolean idle = false;
        for (final DayGoal.Item it : goal.items) {
            if (it.isApp()) {
                int doneMin = meter.totals(it.pkg, now).countedS / 60;
                boolean done = doneMin >= it.minutes;
                String line = T.goalProgressLine(it.title, Math.min(doneMin, it.minutes), it.minutes) + (done ? "  ✓" : "");
                col.addView(UiKit.text(this, line, 18, true));
                col.addView(UiKit.button(this, T.goalOpen(it.title), v -> openGoalApp(it.pkg)));
                idle |= meter.idleWarning(it.pkg, now);
            } else {
                boolean done = it.done;
                col.addView(UiKit.text(this, it.title + (done ? ": " + T.GOAL_MANUAL_DONE + "  ✓" : ""), 18, true));
                if (!done) {
                    if (day.claimed(it.id)) col.addView(UiKit.text(this, T.GOAL_CLAIM_SENT, 14, false));
                    else col.addView(UiKit.button(this, T.GOAL_CLAIM + ": " + it.title, v -> claim(it.id, v)));
                }
            }
        }
        if (idle) col.addView(UiKit.warning(this, T.GOAL_IDLE_NOTE));
        if (meter.mode() == ActivityMeter.Mode.UNKNOWN) col.addView(UiKit.warning(this, T.GOAL_ACTIVITY_UNKNOWN));
        col.addView(UiKit.spacer(this, 12));
        if (decision.kind == GoalGate.Kind.REMINDER) {
            col.addView(UiKit.button(this, T.goalRemember(goal.graceMinutes), v -> unlock(0)));
        } else {
            addPuzzle(col);
        }
        col.addView(UiKit.button(this, T.GOAL_HOME, v -> goHome()));
        setContentView(UiKit.scroll(this, col));
    }

    private void addPuzzle(LinearLayout col) {
        int cols = PuzzleProgression.cols(decision.pieces), rows = PuzzleProgression.rows(decision.pieces);
        long seed = (goal.id + "|" + goal.day).hashCode() * 31L + decision.unlockNumber;
        final long startedMono = SystemClock.elapsedRealtime();
        PuzzleView pv = new PuzzleView(this, iconBitmap(pkg), rows, cols, seed, () -> {
            int solveS = (int) ((SystemClock.elapsedRealtime() - startedMono) / 1000L);
            Toast.makeText(this, T.GOAL_SOLVED, Toast.LENGTH_SHORT).show();
            unlock(solveS);
        });
        col.addView(pv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    /** Значок приложения, которое подросток открывает, как квадратная картинка (в памяти, на диск не пишется). */
    private Bitmap iconBitmap(String p) {
        int size = 384;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        try {
            Drawable d = getPackageManager().getApplicationIcon(p);
            Canvas c = new Canvas(bmp);
            d.setBounds(0, 0, size, size);
            d.draw(c);
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            // значка нет: пазл соберётся из фона
        }
        return bmp;
    }

    private void unlock(int solveS) {
        goalRt.unlock(goal, pkg, decision, solveS);
        outcome = "unlocked";
        emitOutcome();
        finish();
        launch(pkg);
    }

    private void openGoalApp(String p) {
        Intent launch = getPackageManager().getLaunchIntentForPackage(p);
        if (launch == null) {
            Toast.makeText(this, T.GOAL_NO_APP, Toast.LENGTH_LONG).show();
            return;
        }
        outcome = "opened_goal_app";
        emitOutcome();
        finish();
        startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private void claim(String itemId, View button) {
        goalRt.claim(goal, itemId);
        if ("left".equals(outcome)) outcome = "claimed";
        button.setEnabled(false);
        Toast.makeText(this, T.GOAL_CLAIM_SENT, Toast.LENGTH_LONG).show();
    }

    private void launch(String p) {
        Intent launch = getPackageManager().getLaunchIntentForPackage(p);
        if (launch == null) return;
        try {
            startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            AgentLog.e("goal launch", e);
        }
    }

    private void goHome() {
        finish();
        startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    @Override public void onBackPressed() { goHome(); }

    private void emitOutcome() {
        if (emitted || goal == null) return;
        emitted = true;
        goalRt.gateOutcome(goal, outcome, pkg);
    }

    @Override
    protected void onDestroy() {
        showing = false;
        emitOutcome();   // ушёл назад, домой или экран погас: «left» (или «claimed», если успел отметить пункт)
        super.onDestroy();
    }
}
