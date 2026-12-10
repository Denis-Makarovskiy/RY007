package org.ry007.agent.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.ry007.agent.Agent;
import org.ry007.agent.T;
import org.ry007.agent.core.AccessGuard;

/**
 * Код доступа к приложению (ADR-012): окно ввода кода и «страж» для кнопок, которые открывают экраны агента.
 * Нет кода в политике: всё работает по-старому. Окна принуждения (пауза перед запуском, блок телефона, диалог системы)
 * показываются без кода, чтобы меры работали; кнопки в них, ведущие на экраны агента («Подробнее», «Оспорить»), просят код.
 * RY007-ASSUMPTION: решение владельца 10.12.2026; экран условий и «Оспорить» тоже за кодом.
 */
final class AccessUi {
    private AccessUi() {}

    /** Выполнить {@code onOk} сразу, если кода нет или сеанс открыт; иначе показать окно ввода кода и выполнить после верного кода. */
    static void require(final Activity a, final Agent agent, final Runnable onOk) {
        if (!agent.accessLocked()) {
            agent.unlock.touch(agent.monoNow());
            onOk.run();
            return;
        }
        final AlertDialog[] dlg = new AlertDialog[1];
        View v = prompt(a, agent, new Runnable() {
            @Override public void run() {
                if (dlg[0] != null) dlg[0].dismiss();
                onOk.run();
            }
        }, new Runnable() {
            @Override public void run() {
                if (dlg[0] != null) dlg[0].dismiss();
            }
        });
        dlg[0] = new AlertDialog.Builder(a).setView(UiKit.scroll(a, (LinearLayout) v)).setCancelable(true).create();
        dlg[0].getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        dlg[0].show();
    }

    /**
     * Содержимое окна ввода кода. Верный код открывает сеанс (до погасшего экрана или 5 минут без действий) и вызывает
     * {@code onOk}. {@code onCancel} может быть null (на главном экране отмены нет).
     */
    static View prompt(final Activity a, final Agent agent, final Runnable onOk, final Runnable onCancel) {
        LinearLayout col = UiKit.column(a);
        col.addView(UiKit.title(a, T.CODE_TITLE));
        col.addView(UiKit.text(a, T.CODE_WHY, 16, false));
        final EditText input = UiKit.input(a, T.CODE_HINT_ENTER, false);
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(8)});
        col.addView(input);
        final TextView note = UiKit.warning(a, "");
        col.addView(note);
        final Button open = UiKit.button(a, T.CODE_OPEN, null);
        col.addView(open);
        if (onCancel != null) col.addView(UiKit.button(a, T.CODE_CANCEL, new View.OnClickListener() {
            @Override public void onClick(View v) { onCancel.run(); }
        }));
        final Handler h = new Handler(Looper.getMainLooper());
        final Runnable[] tick = new Runnable[1];
        tick[0] = new Runnable() {
            @Override public void run() {
                long wait = AccessGuard.waitMs(agent.state, agent.accessNow());
                open.setEnabled(wait <= 0);
                if (wait > 0) {
                    note.setText(T.codeWait((wait + 999) / 1000));
                    h.postDelayed(this, 1000);
                } else if (note.getText().toString().startsWith("Слишком")) {
                    note.setText("");
                }
            }
        };
        open.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String code = input.getText().toString();
                input.setText("");
                AccessGuard.Attempt r = AccessGuard.attempt(agent.state, code, agent.accessNow());
                switch (r.result) {
                    case OK:
                        agent.unlock.unlock(agent.monoNow());
                        agent.eventThrottled("access_code_ok", "unlock", 3_600_000);   // для петли: пользуются ли кодом (не чаще раза в час)
                        onOk.run();
                        return;
                    case NO_CODE:   // код сняли, пока окно было открыто
                        onOk.run();
                        return;
                    case BAD_FORMAT:
                        note.setText(T.CODE_BAD_FORMAT);
                        return;
                    case LOCKED:
                        break;
                    default:   // WRONG
                        if (r.lockoutEvent) {   // 5-й неверный ввод подряд и каждый пятый после: родителю уйдёт сообщение; кода в событии нет
                            agent.event("access_code_lockout", null, r.fails);
                            org.ry007.agent.sched.SyncScheduler.runNow(agent.context);
                        }
                        if (r.waitMs <= 0) note.setText(T.codeTriesLeft(AccessGuard.FREE_TRIES - r.fails));
                }
                h.removeCallbacks(tick[0]);
                tick[0].run();
            }
        });
        col.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) { tick[0].run(); }
            @Override public void onViewDetachedFromWindow(View v) { h.removeCallbacks(tick[0]); }
        });
        return col;
    }
}
