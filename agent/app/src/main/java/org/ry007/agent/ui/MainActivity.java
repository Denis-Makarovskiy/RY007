package org.ry007.agent.ui;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.ry007.agent.Agent;
import org.ry007.agent.T;
import org.ry007.agent.core.Measure;
import org.ry007.agent.core.SetupChecklist;
import org.ry007.agent.dpc.OwnerBaseline;
import org.ry007.agent.limit.GroupLimitRuntime;
import org.ry007.agent.pairing.Credentials;
import org.ry007.agent.pairing.Enroller;
import org.ry007.agent.sched.Boot;
import org.ry007.agent.sched.SyncScheduler;
import org.ry007.agent.setup.SetupFacts;
import org.ry007.agent.setup.SetupIntents;
import org.ry007.agent.signals.Appeals;

import java.util.List;

/**
 * Единственный экран приложения: условия для подростка (первый запуск) -> код привязки -> состояние (меры, что включить).
 * Телефон открыт по умолчанию: сюда подросток заходит сам, когда хочет посмотреть меры и их причины.
 */
public class MainActivity extends Activity {
    private Agent agent;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        agent = Agent.get(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        render();
    }

    private boolean lockShown;

    /** Любое касание: пока сеанс кода открыт, отодвигает его конец; сеанс кончился (5 минут без действий) — снова просим код. */
    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        if (agent == null) return;
        if (agent.accessLocked()) {
            if (!lockShown) render();
        } else {
            agent.unlock.touch(agent.monoNow());
        }
    }

    private void render() {
        // ADR-012: всё в приложении, включая условия и «Оспорить», за кодом доступа, если родитель его задал
        if (agent.accessLocked()) {
            lockShown = true;
            setContentView(UiKit.scroll(this, (LinearLayout) AccessUi.prompt(this, agent, this::render, null)));
            return;
        }
        lockShown = false;
        if (!agent.termsAccepted()) showTerms();
        else if (agent.credentialState() != Credentials.LoadState.OK) showEnroll(agent.credentialState() == Credentials.LoadState.UNREADABLE);
        else showStatus();
    }

    // --- условия ---------------------------------------------------------------------------------------------------
    private void showTerms() {
        LinearLayout col = UiKit.column(this);
        col.addView(UiKit.title(this, T.TERMS_TITLE));
        col.addView(UiKit.text(this, T.TERMS_BODY, 17, false));
        final TextView note = UiKit.warning(this, "");
        col.addView(UiKit.button(this, T.AGREE, v -> {
            agent.acceptTerms();
            render();
        }));
        col.addView(UiKit.button(this, T.DISAGREE, v -> note.setText(T.DISAGREE_NOTE)));
        col.addView(note);
        setContentView(UiKit.scroll(this, col));
    }

    // --- привязка --------------------------------------------------------------------------------------------------
    private void showEnroll(boolean unreadable) {
        LinearLayout col = UiKit.column(this);
        col.addView(UiKit.title(this, T.ENROLL_TITLE));
        if (unreadable) col.addView(UiKit.warning(this, T.CREDS_UNREADABLE));
        col.addView(UiKit.text(this, T.ENROLL_HINT, 17, false));
        String provisioned = agent.state.get("server_url");
        // Адрес вводится вручную только в разработке или на телефоне, где агент не владелец. Иначе адрес должен прийти из QR:
        // иначе можно привязаться к чужому серверу, который подпишет политику «без мер» (ADR-005, риск R1).
        boolean manualAllowed = provisioned == null && (agent.isDebuggableBuild() || !OwnerBaseline.isOwner(this));
        final EditText server = UiKit.input(this, T.SERVER_HINT, false);
        server.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        if (provisioned != null) {
            col.addView(UiKit.text(this, provisioned, 16, false));
            server.setText(provisioned);
        } else if (manualAllowed) {
            col.addView(server);
        } else {
            col.addView(UiKit.warning(this, "В QR нет адреса сервера. Настройте телефон заново по QR от родителя."));
        }
        final EditText code = UiKit.input(this, T.CODE_HINT, false);
        code.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        col.addView(code);
        final TextView status = UiKit.warning(this, "");
        col.addView(UiKit.button(this, T.ENROLL_BUTTON, v -> {
            if (provisioned == null && !manualAllowed) return;
            status.setText(T.ENROLLING);
            final String s = server.getText().toString();
            final String c = code.getText().toString();
            new Thread(() -> {
                final Enroller.Result r = Enroller.enroll(agent, s, c);
                ui.post(() -> {
                    if (r.ok) {
                        new Thread(() -> Boot.start(getApplicationContext(), "enrolled"), "ry007-after-enroll").start();
                        render();
                    } else {
                        status.setText(T.enrollError(r.error));
                    }
                });
            }, "ry007-enroll").start();
        }));
        col.addView(status);
        setContentView(UiKit.scroll(this, col));
    }

    // --- состояние -------------------------------------------------------------------------------------------------
    private void showStatus() {
        LinearLayout col = UiKit.column(this);
        col.addView(UiKit.title(this, T.STATUS_TITLE));
        col.addView(UiKit.text(this, T.OPEN_BY_DEFAULT, 17, false));
        if (!OwnerBaseline.isOwner(this)) col.addView(UiKit.warning(this, T.NOT_OWNER));
        if (agent.guard.isSafe()) col.addView(UiKit.warning(this, T.SAFE_MODE));
        if (agent.revoked()) col.addView(UiKit.warning(this, T.REVOKED));
        if (agent.state.getLong("last_policy_server_ms", 0) == 0) col.addView(UiKit.warning(this, T.POLICY_UNKNOWN));

        col.addView(UiKit.spacer(this, 8));
        col.addView(UiKit.text(this, T.MEASURES_TITLE, 20, true));
        List<Measure> ms = agent.activeMeasures();
        final GroupLimitRuntime.Status limit = GroupLimitRuntime.get(this).status();   // ADR-023; null и при выключенном показе причин
        if (ms.isEmpty() && limit == null) col.addView(UiKit.text(this, T.NO_MEASURES, 16, false));
        if (limit != null) {
            col.addView(UiKit.text(this, T.limitLine(limit.usedMinutes, limit.limitMinutes), 17, true));
            col.addView(UiKit.text(this, (limit.reason != null ? T.reason(limit.reason) + ". " : "") + T.until(UiKit.when(limit.expiresAtMs)), 15, false));
            col.addView(UiKit.button(this, T.APPEAL, v -> {
                boolean sent = Appeals.send(agent, limit.measureId, "");
                Toast.makeText(this, sent ? T.APPEAL_SENT : T.APPEAL_WAIT, Toast.LENGTH_LONG).show();
            }));
        }
        for (final Measure m : ms) {
            col.addView(UiKit.text(this, kindName(m) + (m.target.isEmpty() ? "" : ": " + m.target) + vpnNote(m), 17, true));
            col.addView(UiKit.text(this, (m.reason != null ? T.reason(m.reason) + ". " : "") + T.until(UiKit.when(m.expiresAtMs)), 15, false));
            col.addView(UiKit.button(this, T.APPEAL, v -> {
                boolean sent = Appeals.send(agent, m.id, "");
                Toast.makeText(this, sent ? T.APPEAL_SENT : T.APPEAL_WAIT, Toast.LENGTH_LONG).show();
            }));
        }

        final SetupChecklist.Facts facts = SetupFacts.read(agent);
        List<SetupChecklist.Item> items = SetupChecklist.build(facts, agent.vendor);
        col.addView(UiKit.spacer(this, 8));
        col.addView(UiKit.text(this, T.SETUP_TITLE, 20, true));
        if (!agent.vendor.setupHint.isEmpty()) col.addView(UiKit.text(this, agent.vendor.setupHint, 14, false));
        for (final SetupChecklist.Item it : items) {
            col.addView(UiKit.text(this, itemName(it.id) + (it.done ? " — " + T.SETUP_DONE : ""), 16, false));
            if (it.id.equals(SetupChecklist.USAGE_ACCESS) && !it.done) col.addView(UiKit.text(this, T.SETUP_USAGE_WHY, 14, false));
            if (!it.done) {   // ADR-013: зачем нужен пункт красных флажков
                if (it.id.equals(SetupChecklist.NOTIFICATION_ACCESS)) col.addView(UiKit.text(this, T.SETUP_NACC_WHY + " " + T.SETUP_RESTRICTED, 14, false));
                if (it.id.equals(SetupChecklist.ACCESSIBILITY)) col.addView(UiKit.text(this, T.SETUP_A11Y_WHY + " " + T.SETUP_RESTRICTED, 14, false));
                if (it.id.equals(SetupChecklist.CONTACTS)) col.addView(UiKit.text(this, T.SETUP_CONT_WHY, 14, false));
            }
            if (!it.done) {
                col.addView(UiKit.button(this, T.SETUP_OPEN, v -> SetupIntents.open(this, agent, it.id)));
                if (it.id.equals(SetupChecklist.AUTOSTART)) {
                    col.addView(UiKit.button(this, T.SETUP_CONFIRM, v -> {
                        agent.state.put("autostart_confirmed", "1");
                        render();
                    }));
                }
            }
        }
        col.addView(UiKit.spacer(this, 8));
        col.addView(UiKit.button(this, T.SYNC_NOW, v -> SyncScheduler.runNow(getApplicationContext())));
        setContentView(UiKit.scroll(this, col));
    }

    /** Для мер через VPN: честно говорим, действует ли мера («неизвестно» — не «действует»). */
    private String vpnNote(Measure m) {
        if (!Measure.BLOCK_SITE.equals(m.kind) && !Measure.SLOWDOWN.equals(m.kind)) return "";
        String ids = agent.state.get("vpn_deferred_ids");
        if (ids != null && java.util.Arrays.asList(ids.split(",")).contains(m.id)) return " (принято, пока не действует)";
        String st = agent.state.get("vpn_state");
        if (st == null || st.isEmpty() || st.equals("off")) return " (проверяем)";
        if (st.startsWith("failed")) return " (не удалось включить)";
        return "";
    }

    private static String kindName(Measure m) {
        switch (m.kind) {
            case Measure.WARN: return "Предупреждение";
            case Measure.PAUSE: return "Пауза перед запуском";
            case Measure.BLOCK_APP: return "Приложение приостановлено";
            case Measure.BLOCK_DEVICE: return "Телефон заблокирован";
            case Measure.BLOCK_SITE: return "Сайт закрыт";
            case Measure.SLOWDOWN: return "Замедление приложения";
            default: return m.kind;
        }
    }

    private static String itemName(String id) {
        switch (id) {
            case SetupChecklist.USAGE_ACCESS: return T.SETUP_USAGE;
            case SetupChecklist.BATTERY: return T.SETUP_BATTERY;
            case SetupChecklist.AUTOSTART: return T.SETUP_AUTOSTART;
            case SetupChecklist.NOTIFICATIONS: return T.SETUP_NOTIF;
            case SetupChecklist.NOTIFICATION_ACCESS: return T.SETUP_NACC;
            case SetupChecklist.ACCESSIBILITY: return T.SETUP_A11Y;
            case SetupChecklist.CONTACTS: return T.SETUP_CONT;
            default: return T.SETUP_LOCATION;
        }
    }
}
