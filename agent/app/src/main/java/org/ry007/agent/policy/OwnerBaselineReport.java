package org.ry007.agent.policy;

import org.ry007.agent.Agent;
import org.ry007.agent.dpc.OwnerBaseline;

/** Переводит итог защитной базы в события для родителя-невидимой петли: чего не хватает, не чаще раза в сутки на причину. */
final class OwnerBaselineReport {
    private OwnerBaselineReport() {}

    static void report(Agent agent, OwnerBaseline.Report r) {
        if (!r.owner) {
            agent.eventThrottled("enforcement_degraded", "not_device_owner", 24 * 3_600_000L);
            return;
        }
        for (String m : r.missing) agent.eventThrottled("enforcement_degraded", m, 24 * 3_600_000L);
    }
}
