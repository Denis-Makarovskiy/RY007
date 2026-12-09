package org.ry007.vpn.core;

import org.json.JSONException;
import org.json.JSONObject;
import org.ry007.agent.core.Base64Url;
import org.ry007.agent.core.Ed25519;

import java.nio.charset.StandardCharsets;

/**
 * Проверка ответа GET /v1/device/vpn-config. Та же схема, что у политики агента (ADR-005), другой префикс домена:
 * подпись Ed25519 над {@code "ry007/vpn-config/v1\n" || байты envelope}. Подпись политики не годится как подпись конфигурации
 * и наоборот. Внешние поля ответа не подписаны и не используются: устройство, время и содержимое берутся из envelope.
 * Откат на старую конфигурацию отсекается по серверному времени внутри envelope.
 */
public final class VpnConfigVerifier {
    public static final byte[] PREFIX = "ry007/vpn-config/v1\n".getBytes(StandardCharsets.US_ASCII);

    public enum Status { OK, BAD_FORMAT, KEY_MISMATCH, BAD_SIGNATURE, DEVICE_MISMATCH, STALE }

    public static final class Result {
        public final Status status;
        public final VpnConfig config;   // только при OK

        Result(Status status, VpnConfig config) {
            this.status = status;
            this.config = config;
        }

        public boolean ok() { return status == Status.OK; }

        /** Короткий код причины для событий ([a-z0-9_]). */
        public String reason() { return status.name().toLowerCase(java.util.Locale.ROOT); }
    }

    private VpnConfigVerifier() {}

    /**
     * @param pinnedPublicKeyB64u  ключ сервера, закреплённый агентом при привязке
     * @param pinnedKeyId          его key_id
     * @param deviceId             device_id этого телефона (от агента)
     * @param lastAcceptedServerMs серверное время последней принятой конфигурации (0 — не было)
     */
    public static Result verify(String responseJson, String pinnedPublicKeyB64u, String pinnedKeyId, String deviceId,
                                long lastAcceptedServerMs) {
        try {
            JSONObject r = new JSONObject(responseJson);
            if (!r.getString("key_id").equals(pinnedKeyId)) return new Result(Status.KEY_MISMATCH, null);
            byte[] envelope = Base64Url.decode(r.getString("envelope"));
            byte[] signature = Base64Url.decode(r.getString("signature"));
            byte[] message = new byte[PREFIX.length + envelope.length];
            System.arraycopy(PREFIX, 0, message, 0, PREFIX.length);
            System.arraycopy(envelope, 0, message, PREFIX.length, envelope.length);
            if (!Ed25519.verify(Base64Url.decode(pinnedPublicKeyB64u), message, signature)) return new Result(Status.BAD_SIGNATURE, null);
            VpnConfig cfg = VpnConfig.parse(envelope);
            if (!cfg.deviceId.equals(deviceId)) return new Result(Status.DEVICE_MISMATCH, null);
            if (cfg.serverTimeMs < lastAcceptedServerMs) return new Result(Status.STALE, null);
            return new Result(Status.OK, cfg);
        } catch (JSONException | IllegalArgumentException e) {
            return new Result(Status.BAD_FORMAT, null);
        }
    }
}
