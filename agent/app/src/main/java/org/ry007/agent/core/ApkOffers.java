package org.ry007.agent.core;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;

/**
 * Проверка ответа GET /v1/device/vpn-config со стороны агента ради раздела {@code apk} (S3-RELEASE): подпись Ed25519 над
 * {@code "ry007/vpn-config/v1\n" || байты envelope}, закреплённый ключ сервера, свой device_id. Приложению VPN конфигурация
 * пересылается как есть, а агент читает из неё только предложения APK. Внешние поля ответа не подписаны и не используются.
 * Откат (воспроизведение старого ответа) отсекается по серверному времени внутри envelope.
 */
public final class ApkOffers {
    public static final byte[] PREFIX = "ry007/vpn-config/v1\n".getBytes(StandardCharsets.US_ASCII);

    public enum Status { OK, BAD_FORMAT, KEY_MISMATCH, BAD_SIGNATURE, DEVICE_MISMATCH, STALE }

    public static final class Result {
        public final Status status;
        public final ApkOffer vpn;     // null: предложения нет (или оно негодное)
        public final ApkOffer agent;
        public final long serverTimeMs;
        /** В подписанном конверте раздел apk был, но предложение не разобралось (сервер ошибся): отличается от «предложения нет». */
        public final boolean vpnMalformed;
        public final boolean agentMalformed;

        Result(Status status, ApkOffer vpn, ApkOffer agent, long serverTimeMs, boolean vpnMalformed, boolean agentMalformed) {
            this.status = status;
            this.vpn = vpn;
            this.agent = agent;
            this.serverTimeMs = serverTimeMs;
            this.vpnMalformed = vpnMalformed;
            this.agentMalformed = agentMalformed;
        }

        public boolean ok() { return status == Status.OK; }

        public String reason() { return status.name().toLowerCase(java.util.Locale.ROOT); }
    }

    private ApkOffers() {}

    private static Result fail(Status s) {
        return new Result(s, null, null, 0, false, false);
    }

    public static Result verify(String responseJson, String pinnedPublicKeyB64u, String pinnedKeyId, String deviceId,
                                long lastAcceptedServerMs) {
        try {
            JSONObject r = new JSONObject(responseJson);
            if (!(r.get("key_id") instanceof String) || !r.getString("key_id").equals(pinnedKeyId)) return fail(Status.KEY_MISMATCH);
            byte[] envelope = Base64Url.decode(r.getString("envelope"));
            byte[] signature = Base64Url.decode(r.getString("signature"));
            byte[] message = new byte[PREFIX.length + envelope.length];
            System.arraycopy(PREFIX, 0, message, 0, PREFIX.length);
            System.arraycopy(envelope, 0, message, PREFIX.length, envelope.length);
            if (!Ed25519.verify(Base64Url.decode(pinnedPublicKeyB64u), message, signature)) return fail(Status.BAD_SIGNATURE);
            JSONObject env = new JSONObject(new String(envelope, StandardCharsets.UTF_8));
            Object dev = env.get("device_id");
            if (!(dev instanceof String) || !dev.equals(deviceId)) return fail(Status.DEVICE_MISMATCH);
            Object st = env.get("server_time");
            long ms = st instanceof String ? Iso.parseMs((String) st) : Long.MIN_VALUE;
            if (ms == Long.MIN_VALUE) return fail(Status.BAD_FORMAT);
            if (ms < lastAcceptedServerMs) return fail(Status.STALE);
            ApkOffer vpn = null, agent = null;
            boolean vpnBad = false, agentBad = false;
            Object apk = env.has("apk") ? env.get("apk") : null;
            if (apk instanceof JSONObject) {
                JSONObject a = (JSONObject) apk;
                if (a.has("vpn")) {
                    vpn = ApkOffer.parse(a.get("vpn"));
                    vpnBad = vpn == null;
                }
                if (a.has("agent")) {
                    agent = ApkOffer.parse(a.get("agent"));
                    agentBad = agent == null;
                }
            } else if (apk != null) {
                vpnBad = true;
                agentBad = true;
            }
            return new Result(Status.OK, vpn, agent, ms, vpnBad, agentBad);
        } catch (JSONException | IllegalArgumentException e) {
            return fail(Status.BAD_FORMAT);
        }
    }
}
