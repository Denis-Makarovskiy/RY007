package org.ry007.agent.core;

/**
 * Сеанс «приложение открыто кодом» (ADR-012): живёт, пока экран не погас и с последнего действия прошло не больше
 * {@value #IDLE_MS} мс. Только в памяти процесса: смерть процесса и перезагрузка закрывают сеанс. Время монотонное
 * (SystemClock.elapsedRealtime), передаёт вызывающий.
 */
public final class UnlockSession {
    public static final long IDLE_MS = 5 * 60_000L;
    private boolean open;
    private long lastMs;

    public synchronized void unlock(long nowMs) {
        open = true;
        lastMs = nowMs;
    }

    /** Подросток что-то делает в приложении: отодвигает конец сеанса. Закрытый сеанс не открывает. */
    public synchronized void touch(long nowMs) {
        if (open && isOpen(nowMs)) lastMs = nowMs;
    }

    /** Экран погас или нужно закрыть сеанс сразу. */
    public synchronized void lock() {
        open = false;
    }

    public synchronized boolean isOpen(long nowMs) {
        if (!open) return false;
        if (nowMs < lastMs || nowMs - lastMs > IDLE_MS) {   // часы не должны идти назад; если пошли, сеанс закрываем
            open = false;
            return false;
        }
        return true;
    }
}
