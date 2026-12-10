package org.ry007.agent.dpc;

import android.app.admin.DevicePolicyManager;
import android.app.admin.FactoryResetProtectionPolicy;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.FrpDecision;

import java.util.HashSet;
import java.util.List;

/**
 * Защита от сброса через recovery (FRP, ADR-010, закрывает риск R2 из ADR-005): после сброса телефон попросит вход в один из
 * выделенных Google-аккаунтов владельца. Список приходит в подписанной политике ({@code device.frp_accounts}, числовые ID).
 * Применяется, только если список не пуст и изменился ({@link FrpDecision}); результат читается обратно. В событиях и состоянии
 * ID аккаунтов нет. Сбой и «не поддерживается» (SDK &lt; 30, SecurityException/UnsupportedOperationException на прошивках
 * производителей) не отбрасывают политику: это события {@code frp_failed} и {@code frp_unsupported}, состояние уходит в device_state.
 */
public final class FrpPolicy {
    private static final long FAILED_EVERY_MS = 6 * 3_600_000L;
    private static final long UNSUPPORTED_EVERY_MS = 24 * 3_600_000L;

    private FrpPolicy() {}

    public static void apply(Agent agent, List<String> accounts) {
        try {
            applyChecked(agent, accounts);
        } catch (RuntimeException e) {   // защита от сброса не должна ронять применение политики
            AgentLog.e("frp", e);
            fail(agent, "unexpected");
        }
    }

    private static void applyChecked(Agent agent, List<String> accounts) {
        if (!FrpDecision.shouldApply(accounts, agent.state)) return;
        Context c = agent.context;
        if (Build.VERSION.SDK_INT < 30) {
            FrpDecision.markState(agent.state, "unsupported");
            agent.eventThrottled("frp_unsupported", "sdk_" + Build.VERSION.SDK_INT, UNSUPPORTED_EVERY_MS);
            return;
        }
        DevicePolicyManager dpm = (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
        if (dpm == null || !dpm.isDeviceOwnerApp(c.getPackageName())) {
            fail(agent, "not_owner");
            return;
        }
        ComponentName admin = OwnerBaseline.admin(c);
        try {
            FactoryResetProtectionPolicy p = new FactoryResetProtectionPolicy.Builder()
                    .setFactoryResetProtectionAccounts(accounts).setFactoryResetProtectionEnabled(true).build();
            dpm.setFactoryResetProtectionPolicy(admin, p);
            FactoryResetProtectionPolicy back = dpm.getFactoryResetProtectionPolicy(admin);
            if (back == null || !back.isFactoryResetProtectionEnabled()
                    || back.getFactoryResetProtectionAccounts() == null
                    || !new HashSet<>(back.getFactoryResetProtectionAccounts()).equals(new HashSet<>(accounts))) {
                fail(agent, "readback_mismatch");   // прошивка приняла вызов, но политику не сохранила
                return;
            }
        } catch (SecurityException e) {
            fail(agent, "securityexception");
            return;
        } catch (UnsupportedOperationException e) {
            FrpDecision.markState(agent.state, "unsupported");
            agent.eventThrottled("frp_unsupported", "oem_refused", UNSUPPORTED_EVERY_MS);
            return;
        }
        FrpDecision.markApplied(agent.state, accounts);
        agent.event("frp_applied", null, 1);
    }

    private static void fail(Agent agent, String reason) {
        FrpDecision.markState(agent.state, "failed");
        agent.eventThrottled("frp_failed", reason, FAILED_EVERY_MS);
    }
}
