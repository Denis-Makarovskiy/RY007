package org.ry007.agent.dpc;

import android.app.Activity;
import android.os.Bundle;

/** Android 12+: ACTION_ADMIN_POLICY_COMPLIANCE. Меры агент применяет сам, здесь достаточно подтвердить шаг. */
public class PolicyComplianceActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setResult(RESULT_OK);
        finish();
    }
}
