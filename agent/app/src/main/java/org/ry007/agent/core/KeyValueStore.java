package org.ry007.agent.core;

/** Маленькое долговечное хранилище строк. Запись синхронная: счётчик сбоев нельзя потерять, если процесс умрёт сразу после. */
public interface KeyValueStore {
    String get(String key);
    void put(String key, String value);
    void remove(String key);

    default long getLong(String key, long def) {
        String v = get(key);
        if (v == null) return def;
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    default void putLong(String key, long value) {
        put(key, Long.toString(value));
    }
}
