package org.ry007.agent.core;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;

/**
 * Проверка ответа GET /v1/device/policy. Подпись Ed25519 над {@code "ry007/policy/v1\n" || байты envelope}; публичный
 * ключ закреплён при привязке. Внешние поля ответа (version, server_time) НЕ подписаны и не используются: меры, версия и
 * время берутся только из подписанного envelope. Откат на старую политику отсекается по серверному времени внутри envelope.
 */
public final class PolicyVerifier {
    public static final byte[] PREFIX = "ry007/policy/v1\n".getBytes(StandardCharsets.US_ASCII);

    public enum Status { OK, BAD_FORMAT, KEY_MISMATCH, BAD_SIGNATURE, DEVICE_MISMATCH, STALE }

    public static final class Result {
        public final Status status;
        public final PolicyEnvelope envelope;   // только при OK
        public final String envelopeJson;       // исходный проверенный envelope (для хранения «последней рабочей» политики)

        Result(Status status, PolicyEnvelope envelope, String envelopeJson) {
            this.status = status;
            this.envelope = envelope;
            this.envelopeJson = envelopeJson;
        }

        public boolean ok() { return status == Status.OK; }

        /** Короткий код причины для событий агента ([a-z0-9_]). */
        public String reason() { return status.name().toLowerCase(java.util.Locale.ROOT); }
    }

    private PolicyVerifier() {}

    /**
     * @param pinnedPublicKeyB64u ключ, закреплённый при привязке
     * @param pinnedKeyId         его key_id
     * @param deviceId            наш device_id
     * @param lastAcceptedServerMs серверное время последней принятой политики (0, если не было)
     */
    public static Result verify(String responseJson, String pinnedPublicKeyB64u, String pinnedKeyId, String deviceId,
                                long lastAcceptedServerMs) {
        try {
            JSONObject r = new JSONObject(responseJson);
            String keyId = r.getString("key_id");
            if (!keyId.equals(pinnedKeyId)) return new Result(Status.KEY_MISMATCH, null, null);
            byte[] envelope = Base64Url.decode(r.getString("envelope"));
            byte[] signature = Base64Url.decode(r.getString("signature"));
            byte[] message = new byte[PREFIX.length + envelope.length];
            System.arraycopy(PREFIX, 0, message, 0, PREFIX.length);
            System.arraycopy(envelope, 0, message, PREFIX.length, envelope.length);
            if (!Ed25519.verify(Base64Url.decode(pinnedPublicKeyB64u), message, signature)) {
                return new Result(Status.BAD_SIGNATURE, null, null);
            }
            PolicyEnvelope env = PolicyEnvelope.parse(envelope);
            if (!env.deviceId.equals(deviceId)) return new Result(Status.DEVICE_MISMATCH, null, null);
            if (env.serverTimeMs < lastAcceptedServerMs) return new Result(Status.STALE, null, null);
            return new Result(Status.OK, env, new String(envelope, StandardCharsets.UTF_8));
        } catch (JSONException | IllegalArgumentException e) {
            return new Result(Status.BAD_FORMAT, null, null);
        }
    }
}
