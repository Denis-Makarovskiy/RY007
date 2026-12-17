package org.ry007.agent.core;

/**
 * Чистая логика авто-включения доступа к уведомлениям (ADR-013, изменение 17.12.2026). Решение владельца RY007 (Denis, 17.12):
 * служба специальных возможностей сама открывает переключатель нашего listener'а и подтверждает его, потому что владелец
 * устройства не может выдать этот доступ программно, а телефон не в руках родителя. Это НАМЕРЕННЫЙ обход экрана согласия, и он
 * ограничен строго нашим собственным компонентом (см. {@code NotifAccessGranter}).
 *
 * <p>Здесь только решения без android.*: пора ли пытаться (с суточным окном, чтобы не ломиться бесконечно) и какой статус события
 * записать по исходу. Клики по узлам, Intent и ожидание отсчёта HyperOS — в {@code redflags/NotifAccessGranter}.
 */
public final class NotifAccessAutoGrant {
    /** Не чаще одной попытки в сутки на устройство: экран настроек открывается поверх всего, частить нельзя. */
    public static final long COOLDOWN_MS = 24 * 3_600_000L;
    /** Сколько ждём, пока кнопка «Разрешить» станет доступной (HyperOS держит её на отсчёте). */
    public static final long ALLOW_WAIT_MS = 12_000L;
    /** Общий предел одной попытки: если за это время исход не определён, закрываем экран и пишем статус по флагам. */
    public static final long ATTEMPT_BUDGET_MS = 20_000L;

    public static final String EVENT = "rf_nacc_autogrant";
    public static final String OK = "ok";
    public static final String NO_TOGGLE = "no_toggle";
    public static final String NO_ALLOW = "no_allow";
    public static final String BLOCKED_COUNTDOWN = "blocked_countdown";
    public static final String OPEN_FAILED = "open_failed";
    public static final String EXCEPTION = "exception";

    private NotifAccessAutoGrant() {}

    /**
     * Пора ли пытаться включить доступ автоматически.
     *
     * @param rfEnabled      распознавание красных флажков включено семьёй в политике
     * @param bound          агент привязан (есть учётные данные)
     * @param revoked        агент отозван
     * @param a11yConnected  наша служба специальных возможностей подключена (единственный механизм обхода)
     * @param notifAccess    доступ к уведомлениям уже выдан
     * @param lastAttemptMs  когда пытались в прошлый раз (стенные часы), 0 — ещё не пытались
     * @param nowMs          текущие стенные часы
     */
    public static boolean shouldAttempt(boolean rfEnabled, boolean bound, boolean revoked, boolean a11yConnected,
                                        boolean notifAccess, long lastAttemptMs, long nowMs) {
        if (!rfEnabled || !bound || revoked || !a11yConnected || notifAccess) return false;
        if (lastAttemptMs <= 0) return true;
        long since = nowMs - lastAttemptMs;
        return since < 0 || since >= COOLDOWN_MS;   // since<0: часы перевели назад — не блокируем попытку
    }

    /**
     * Статус события по исходу попытки.
     *
     * @param toggleFound        нашли и нажали наш переключатель на экране настроек
     * @param allowAppeared      появился диалог подтверждения с кнопкой «Разрешить»
     * @param allowBecameUsable  кнопка «Разрешить» стала доступной (не на отсчёте) в пределах ожидания
     * @param notifAccessNow     после попытки доступ к уведомлениям выдан
     */
    public static String outcome(boolean toggleFound, boolean allowAppeared, boolean allowBecameUsable, boolean notifAccessNow) {
        if (notifAccessNow) return OK;
        if (!toggleFound) return NO_TOGGLE;
        if (allowAppeared && !allowBecameUsable) return BLOCKED_COUNTDOWN;
        return NO_ALLOW;
    }
}
