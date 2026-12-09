package org.ry007.agent.dpc;

import org.ry007.agent.Agent;

/**
 * Запрет режима разработчика и отладки по USB включён всегда, кроме двух случаев разработки: отладочная сборка
 * (FLAG_DEBUGGABLE) или ключ DEV_ALLOW_DEBUGGING=1 в QR при настройке телефона. Боевой QR (agent/tools/make_provisioning_json.py)
 * этого ключа не содержит. Подросток ни на то, ни на другое повлиять не может: сборка подписана, а QR читается только при
 * заводской настройке, которую сам он не повторит (сброс запрещён).
 */
public final class DebugAccess {
    private DebugAccess() {}

    public static boolean lockdown(Agent agent) {
        return !(agent.isDebuggableBuild() || "1".equals(agent.state.get("dev_allow_debugging")));
    }
}
