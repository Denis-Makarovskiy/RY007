package org.ry007.agent.core;

/**
 * Решение «выдавать ли разрешение владельцем устройства». Каждый вызов {@code setPermissionGrantState(GRANTED)} заставляет
 * Android заново показать уведомление «организация разрешает доступ к геоданным» (со звуком), поэтому вызываем только когда
 * разрешение ещё не выдано. Без {@code android.*}: числа состояния передаёт вызывающий.
 */
public final class GrantDecision {
    /** Значение {@code DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED}. */
    public static final int STATE_GRANTED = 1;

    private GrantDecision() {
    }

    /** true, если выдача нужна: политика не в состоянии «выдано» или самого разрешения у приложения нет. */
    public static boolean needed(int grantState, boolean selfPermissionGranted) {
        return grantState != STATE_GRANTED || !selfPermissionGranted;
    }
}
