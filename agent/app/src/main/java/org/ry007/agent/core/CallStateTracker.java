package org.ry007.agent.core;

/**
 * Запасной путь для звонков без {@code READ_CALL_LOG} (ADR-017 п. 5): по переходам состояния телефона
 * (IDLE / RINGING / OFFHOOK, как у {@code TelephonyManager.CALL_STATE_*}) определяет направление и длительность. Номера и имени нет.
 * RINGING→OFFHOOK — входящий (принят), RINGING→IDLE — пропущенный (отклонённый от пропущенного по одному состоянию не отличить),
 * IDLE→OFFHOOK — исходящий; длительность — от OFFHOOK до IDLE. Чистая логика, время подаёт вызывающий.
 * RY007-ASSUMPTION: второй звонок во время разговора (OFFHOOK→RINGING→OFFHOOK) считается продолжением первого.
 */
public final class CallStateTracker {
    public static final int IDLE = 0, RINGING = 1, OFFHOOK = 2;

    /** Закончившийся звонок. */
    public static final class Call {
        public final String direction;   // in | out | missed
        public final long startedAtMs;
        public final long seconds;

        Call(String direction, long startedAtMs, long seconds) {
            this.direction = direction;
            this.startedAtMs = startedAtMs;
            this.seconds = seconds;
        }
    }

    private int state = IDLE;
    private boolean incoming;
    private long ringStartMs, talkStartMs;

    /** @return законченный звонок или null (переход не завершает звонок или состояние негодно) */
    public synchronized Call onState(int newState, long atMs) {
        if (newState < IDLE || newState > OFFHOOK || newState == state) return null;
        Call done = null;
        int old = state;
        state = newState;
        if (newState == RINGING) {
            incoming = true;
            ringStartMs = atMs;
        } else if (newState == OFFHOOK) {
            if (old == IDLE) incoming = false;   // набрали сами
            talkStartMs = atMs;
        } else {   // IDLE
            if (old == RINGING) {
                done = new Call("missed", ringStartMs, 0);
            } else if (old == OFFHOOK) {
                done = new Call(incoming ? "in" : "out", talkStartMs, Math.max(0, (atMs - talkStartMs) / 1000));
            }
            incoming = false;
        }
        return done;
    }
}
