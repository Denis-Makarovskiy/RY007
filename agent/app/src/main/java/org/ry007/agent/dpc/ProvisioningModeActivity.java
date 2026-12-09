package org.ry007.agent.dpc;

import android.app.Activity;
import android.app.admin.DevicePolicyManager;
import android.content.Intent;
import android.os.Bundle;

import org.ry007.agent.Agent;
import org.ry007.agent.pairing.ProvisioningExtras;

/** Android 12+: ответ на ACTION_GET_PROVISIONING_MODE. Всегда полностью управляемое устройство (fully managed). */
public class ProvisioningModeActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ProvisioningExtras.store(Agent.get(this), ProvisioningExtras.fromIntent(getIntent()));
        Intent result = new Intent();
        result.putExtra(DevicePolicyManager.EXTRA_PROVISIONING_MODE, DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE);
        setResult(RESULT_OK, result);
        finish();
    }
}
