package org.ry007.vpn.core;

/** Итог «агент передал конфигурацию». Коды короткие, [a-z0-9_]: уходят агенту, а он шлёт событие. */
public final class ApplyResult {
    public static final String OK = "ok";
    public static final String CALLER_REFUSED = "caller_refused";
    public static final String PIN_MISMATCH = "pin_mismatch";
    public static final String STORE_FAILED = "store_failed";
    private ApplyResult() {}
}
