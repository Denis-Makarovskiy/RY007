package org.ry007.agent.ui;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.widget.LinearLayout;
import android.widget.Toast;

import org.json.JSONObject;
import org.ry007.agent.Agent;
import org.ry007.agent.T;
import org.ry007.agent.policy.Enforcer;
import org.ry007.agent.signals.Appeals;

/** «Подробнее» в системном диалоге приостановленного приложения (SHOW_SUSPENDED_APP_DETAILS): причина, срок, «Оспорить». */
public class SuspendedDetailsActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        final Agent agent = Agent.get(this);
        // ADR-012: «Подробнее» из системного диалога открывает экран агента, поэтому он за кодом доступа (если код задан)
        if (agent.accessLocked()) {
            setContentView(UiKit.scroll(this, (LinearLayout) AccessUi.prompt(this, agent, new Runnable() {
                @Override public void run() { show(agent); }
            }, new Runnable() {
                @Override public void run() { finish(); }
            })));
            return;
        }
        show(agent);
    }

    private void show(final Agent agent) {
        String pkg = getIntent().getStringExtra(Intent.EXTRA_PACKAGE_NAME);
        JSONObject info = pkg == null ? null : new Enforcer(agent).blockInfo(pkg);
        LinearLayout col = UiKit.column(this);
        col.addView(UiKit.title(this, T.SUSPENDED_TITLE));
        col.addView(UiKit.text(this, pkg == null ? "" : label(pkg), 20, true));
        final String measureId = info == null ? "" : info.optString("id");
        if (info != null && info.has("reason")) col.addView(UiKit.text(this, T.reason(info.optString("reason")), 18, false));
        if (info != null && info.has("until")) col.addView(UiKit.text(this, T.until(UiKit.when(info.optLong("until"))), 16, false));
        col.addView(UiKit.button(this, T.APPEAL, v -> {
            boolean sent = !measureId.isEmpty() && Appeals.send(agent, measureId, "");
            Toast.makeText(this, sent ? T.APPEAL_SENT : T.APPEAL_WAIT, Toast.LENGTH_LONG).show();
        }));
        col.addView(UiKit.button(this, "Закрыть", v -> finish()));
        setContentView(UiKit.scroll(this, col));
    }

    private String label(String p) {
        try {
            PackageManager pm = getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(p, 0)));
        } catch (PackageManager.NameNotFoundException e) {
            return p;
        }
    }
}
