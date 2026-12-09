package org.ry007.agent.pairing;

import android.os.Build;

import org.json.JSONException;
import org.json.JSONObject;
import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.Base64Url;
import org.ry007.agent.core.Consent;
import org.ry007.agent.core.KeyPin;
import org.ry007.agent.core.ServerUrl;
import org.ry007.agent.net.ApiClient;

import java.security.MessageDigest;
import java.util.UUID;

/**
 * Привязка по коду: сначала публичный ключ сервера (без токена, ничего не тратит), потом enroll, потом запись в защищённое
 * хранилище. Idempotency-Key живёт на диске до успеха: повтор после потерянного ответа получит тот же результат.
 */
public final class Enroller {
    public static final class Result {
        public final boolean ok;
        public final String error;   // код для T.enrollError

        Result(boolean ok, String error) {
            this.ok = ok;
            this.error = error;
        }
    }

    private Enroller() {}

    /** Вызывать не из главного потока. */
    public static Result enroll(Agent agent, String serverInput, String code) {
        String server = ServerUrl.normalize(serverInput, agent.isDebuggableBuild());
        if (server == null) return new Result(false, "bad_server");
        ApiClient api = new ApiClient(server, agent.versionName());

        ApiClient.Response pk = api.get("/v1/public-key", null);
        if (!pk.ok()) return new Result(false, pk.code < 0 ? "network" : errorCode(pk));
        String keyId;
        String publicKey;
        try {
            JSONObject o = new JSONObject(pk.body);
            keyId = o.getString("key_id");
            publicKey = o.getString("public_key");
            if (!"Ed25519".equals(o.optString("algorithm")) || Base64Url.decode(publicKey).length != 32) return new Result(false, "bad_key");
        } catch (JSONException | IllegalArgumentException e) {
            return new Result(false, "bad_key");
        }
        String pin = agent.state.get("key_pin_sha256");
        // В боевой сборке отпечаток из QR обязателен (ADR-006): без него ключ сервера принимался бы на доверии.
        switch (KeyPin.check(agent.isDebuggableBuild(), pin, sha256Hex(Base64Url.decode(publicKey)))) {
            case PIN_REQUIRED: return new Result(false, "pin_required");
            case PIN_MISMATCH: return new Result(false, "pin_mismatch");
            default: break;
        }

        String idem = agent.state.get("enroll_idem");
        if (idem == null) {
            idem = UUID.randomUUID().toString();
            agent.state.put("enroll_idem", idem);
        }
        String body;
        try {
            JSONObject req = new JSONObject().put("code", code.trim()).put("untrusted_label", Build.MODEL == null ? "Телефон" : Build.MODEL)
                    .put("agent_version", agent.versionName());
            // Согласие подростка (S1D): версия условий и время; сервер запишет своё время. Нет записи — не отправляем.
            Consent.addTo((k, v) -> {
                try {
                    req.put(k, v);
                } catch (JSONException ignored) { /* ключ не null */ }
            }, Consent.read(agent.state));
            body = req.toString();
        } catch (JSONException e) {
            return new Result(false, "bad_code");
        }
        ApiClient.Response r = api.post("/v1/device/enroll", null, idem, body);
        if (!r.ok()) {
            String err = r.code < 0 ? "network" : errorCode(r);
            if (r.code >= 400 && r.code < 500 && !"idempotency_key_reused".equals(err)) agent.state.remove("enroll_idem");   // другой код — другой ключ
            return new Result(false, err);
        }
        try {
            JSONObject o = new JSONObject(r.body);
            Credentials c = new Credentials(server, o.getString("device_id"), o.getString("device_token"), keyId, publicKey);
            agent.saveCredentials(c);
        } catch (Exception e) {
            AgentLog.e("enroll: save failed", e);
            return new Result(false, "storage");
        }
        agent.state.remove("enroll_idem");
        agent.state.put("server_url", server);
        return new Result(true, null);
    }

    private static String errorCode(ApiClient.Response r) {
        try {
            JSONObject o = new JSONObject(r.body);
            String e = o.optString("error", "");
            if (!e.isEmpty()) return e.replaceAll("[^a-z0-9_]", "_");
        } catch (JSONException ignored) { /* ответ не JSON */ }
        return r.reason();
    }

    static String sha256Hex(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Нужен для проверки при ручном вводе адреса. */
    public static boolean serverLooksValid(Agent agent, String input) {
        return ServerUrl.normalize(input, agent.isDebuggableBuild()) != null;
    }
}
