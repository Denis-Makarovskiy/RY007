package org.ry007.agent.dpc;

import android.app.admin.DeviceAdminReceiver;
import android.content.Context;
import android.content.Intent;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.pairing.ProvisioningExtras;
import org.ry007.agent.sched.Boot;

/** Приёмник администратора устройства (DPC). Владельцем агент становится при установке по QR (docs/agent-provisioning.md). */
public class AgentAdminReceiver extends DeviceAdminReceiver {
    @Override
    public void onEnabled(Context context, Intent intent) {
        AgentLog.i("device admin enabled");
        Boot.start(context, "admin_enabled");
    }

    @Override
    public void onProfileProvisioningComplete(Context context, Intent intent) {
        AgentLog.i("provisioning complete");
        ProvisioningExtras.store(Agent.get(context), ProvisioningExtras.fromIntent(intent));
        Boot.start(context, "provisioning_complete");
    }

    @Override
    public CharSequence onDisableRequested(Context context, Intent intent) {
        // Владельца устройства отключить нельзя; попытку всё равно фиксируем: это сигнал для родителя.
        Agent.get(context).tamper("admin_removal", "disable_requested");
        return "Агента нельзя отключить: он управляет устройством.";
    }

    @Override
    public void onDisabled(Context context, Intent intent) {
        AgentLog.w("device admin disabled");
        Agent.get(context).tamper("admin_removal", "admin_disabled");
    }
}
