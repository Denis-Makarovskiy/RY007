package org.ry007.agent.core;

import java.time.Instant;
import java.time.format.DateTimeParseException;

/** Время сервера в виде YYYY-MM-DDTHH:MM:SSZ <-> миллисекунды UTC. */
public final class Iso {
    private Iso() {}

    /** @return миллисекунды или Long.MIN_VALUE, если строка не разобралась */
    public static long parseMs(String s) {
        if (s == null) return Long.MIN_VALUE;
        try {
            return Instant.parse(s.trim()).toEpochMilli();
        } catch (DateTimeParseException e) {
            return Long.MIN_VALUE;
        }
    }

    public static String format(long ms) {
        return Instant.ofEpochMilli(ms / 1000 * 1000).toString();   // секунды, UTC, суффикс Z
    }
}
