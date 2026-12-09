package org.ry007.agent.core;

/**
 * Согласие подростка с условиями: что отправлять серверу при привязке (S1D). Чистая логика без android.*.
 * Версия и время хранятся на телефоне при нажатии «Согласен»; сервер записывает собственное время приёма, время телефона
 * ему нужно только для справки.
 */
public final class Consent {
    /** Ключи в {@link KeyValueStore}; те же, что пишет Agent.acceptTerms(). */
    public static final String KEY_VERSION = "terms_version";
    public static final String KEY_WALL_MS = "terms_accepted_wall_ms";

    /** Версия условий и время принятия (UTC, секунды). */
    public final long version;
    public final String acceptedAtIso;

    private Consent(long version, String acceptedAtIso) {
        this.version = version;
        this.acceptedAtIso = acceptedAtIso;
    }

    /** @return согласие или null, если условия не принимались (или записано непонятно): тогда серверу ничего не отправляем, он покажет «неизвестно» */
    public static Consent read(KeyValueStore state) {
        long version = state.getLong(KEY_VERSION, 0);
        long wall = state.getLong(KEY_WALL_MS, 0);
        if (version < 1 || version > 10000 || wall <= 0) return null;
        return new Consent(version, Iso.format(wall));
    }

    /** Добавляет поля в JSON тела enroll (в боевом коде это org.json). Здесь без зависимостей: возвращает пару для ручной подстановки. */
    public interface Sink {
        void put(String key, Object value);
    }

    public static void addTo(Sink body, Consent c) {
        if (c == null) return;
        body.put("terms_version", c.version);
        body.put("terms_accepted_at", c.acceptedAtIso);
    }
}
