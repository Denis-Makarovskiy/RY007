package org.ry007.agent.dpc;

import android.app.admin.DeviceAdminService;

/**
 * Привязка системы к владельцу устройства: пока она есть, процесс агента получает повышенный приоритет и система
 * поднимает его после гибели (ADR-055 Pipidaster, ступень К0). Сам ничего не делает.
 */
public class AgentAdminService extends DeviceAdminService {
}
