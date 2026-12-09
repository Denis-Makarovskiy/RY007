package org.ry007.agent.core;

import org.json.JSONObject;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Векторы, сгенерированные настоящим кодом сервера (agent/tools/gen_policy_vectors.py). */
final class Vectors {
    final JSONObject root;
    final String publicKey;
    final String keyId;
    final long serverTimeMs;
    String deviceId;

    Vectors() throws Exception {
        try (InputStream in = Vectors.class.getResourceAsStream("/policy_vectors.json")) {
            root = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        publicKey = root.getString("public_key");
        keyId = root.getString("key_id");
        serverTimeMs = Iso.parseMs(root.getString("server_time"));
        // device_id внутри подписанного envelope; берём его из самого вектора
        deviceId = new JSONObject(new String(Base64Url.decode(root.getJSONObject("cases").getJSONObject("valid").getString("envelope")),
                StandardCharsets.UTF_8)).getString("device_id");
    }

    String caseJson(String name) throws Exception {
        return root.getJSONObject("cases").getJSONObject(name).toString();
    }

    PolicyVerifier.Result verify(String name) throws Exception {
        return PolicyVerifier.verify(caseJson(name), publicKey, keyId, deviceId, 0);
    }
}
