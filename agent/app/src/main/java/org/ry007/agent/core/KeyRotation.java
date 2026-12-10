package org.ry007.agent.core;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.regex.Pattern;

/**
 * Смена ключа подписи сервера по сети (ADR-009). Действующий (закреплённый) ключ в подписанной политике объявляет
 * ключ-преемника ({@code trust.next_key}); агент его запоминает. Когда приходит ответ, подписанный преемником (key_id
 * совпал и подпись сошлась с запомненным ключом), преемник становится закреплённым ключом. Всё остальное, подписанное
 * неизвестным ключом, отвергается как раньше. Чистая логика: хранилище и проверка подписи передаются снаружи.
 * <p>RY007-ASSUMPTION: объявление без {@code next_key} запомненного преемника не стирает (реплика с устаревшими настройками
 * не должна «забыть» его); отменить преемника можно, объявив другого.
 */
public final class KeyRotation {
    static final String K_ID = "succ_key_id";
    static final String K_PUB = "succ_public_key";
    private static final Pattern KEY_ID = Pattern.compile("^[A-Za-z0-9._:-]{1,64}$");

    public static final class Key {
        public final String keyId;
        public final String publicKeyB64u;

        public Key(String keyId, String publicKeyB64u) {
            this.keyId = keyId;
            this.publicKeyB64u = publicKeyB64u;
        }
    }

    private KeyRotation() {}

    public static boolean validKeyId(String s) {
        return s != null && KEY_ID.matcher(s).matches();
    }

    public static boolean validPublicKey(String b64u) {
        try {
            return b64u != null && Base64Url.decode(b64u).length == 32;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Запомненный преемник или null. */
    public static Key successor(KeyValueStore st) {
        String id = st.get(K_ID), pub = st.get(K_PUB);
        return id != null && pub != null && validKeyId(id) && validPublicKey(pub) ? new Key(id, pub) : null;
    }

    /**
     * Запомнить преемника из проверенной политики. Не запоминается, если форма неверна, key_id или ключ совпадают с
     * закреплёнными (нечего менять) или key_id совпал с закреплённым при другом ключе (так подмену под тем же именем не принять).
     * @return true, если запомнено новое значение
     */
    public static boolean remember(KeyValueStore st, PolicyEnvelope env, String pinnedKeyId, String pinnedPublicKey) {
        if (env.nextKeyId == null || env.nextPublicKey == null) return false;
        if (env.nextKeyId.equals(pinnedKeyId) || env.nextPublicKey.equals(pinnedPublicKey)) return false;
        Key cur = successor(st);
        if (cur != null && cur.keyId.equals(env.nextKeyId) && cur.publicKeyB64u.equals(env.nextPublicKey)) return false;
        st.put(K_ID, env.nextKeyId);
        st.put(K_PUB, env.nextPublicKey);
        return true;
    }

    /** Забыть преемника (после повышения). */
    public static void clear(KeyValueStore st) {
        st.remove(K_ID);
        st.remove(K_PUB);
    }

    /** key_id из ответа сервера (политика или конфигурация) или null, если ответ не разбирается. */
    public static String responseKeyId(String responseJson) {
        try {
            Object k = new JSONObject(responseJson).opt("key_id");
            return k instanceof String ? (String) k : null;
        } catch (JSONException e) {
            return null;
        }
    }

    /**
     * Если ответ подписан ключом-преемником (key_id не равен закреплённому и равен запомненному), вернуть преемника: ответ
     * нужно проверять его ключом, а при успехе повысить ({@link #promoted}). Иначе null: проверка идёт закреплённым ключом.
     */
    public static Key candidateFor(KeyValueStore st, String responseJson, String pinnedKeyId) {
        String id = responseKeyId(responseJson);
        if (id == null || id.equals(pinnedKeyId)) return null;
        Key s = successor(st);
        return s != null && s.keyId.equals(id) ? s : null;
    }

    /** Итог повышения: преемник закреплён, запомненный преемник забыт. Вызывать только после успешной проверки ответа его ключом. */
    public static Key promoted(KeyValueStore st, Key candidate) {
        clear(st);
        return candidate;
    }
}
