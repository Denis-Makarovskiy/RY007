package org.ry007.agent.net;

import org.ry007.agent.AgentLog;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;

import javax.net.ssl.SSLException;

/** Минимальный HTTPS-клиент. Без перенаправлений, с ограничением размера ответа и разбором причины сбоя сети. */
public final class ApiClient {
    public static final class Response {
        /** HTTP-код; -1, если ответа нет (тогда смотрите {@link #netError}). */
        public final int code;
        public final String body;
        public final String netError;   // null | timeout | dns | tls | io

        Response(int code, String body, String netError) {
            this.code = code;
            this.body = body;
            this.netError = netError;
        }

        public boolean ok() { return code >= 200 && code < 300; }

        /** Короткий код причины для событий агента: http_500, timeout, dns... */
        public String reason() { return code > 0 ? "http_" + code : (netError == null ? "io" : netError); }
    }

    private static final int MAX_BODY = 1 << 20;
    private final String base;
    private final String userAgent;

    public ApiClient(String baseUrl, String agentVersion) {
        this.base = baseUrl;
        this.userAgent = "ry007-agent/" + agentVersion;
    }

    public Response get(String path, String bearer) {
        return call("GET", path, bearer, null, null);
    }

    public Response post(String path, String bearer, String idempotencyKey, String jsonBody) {
        return call("POST", path, bearer, idempotencyKey, jsonBody);
    }

    private Response call(String method, String path, String bearer, String idemKey, String body) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + path).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15_000);
            c.setReadTimeout(20_000);
            c.setRequestMethod(method);
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("User-Agent", userAgent);
            if (bearer != null) c.setRequestProperty("Authorization", "Bearer " + bearer);
            if (idemKey != null) c.setRequestProperty("Idempotency-Key", idemKey);
            if (body != null) {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                c.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream out = c.getOutputStream()) { out.write(bytes); }
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            return new Response(code, in == null ? "" : read(in), null);
        } catch (SocketTimeoutException e) {
            return new Response(-1, "", "timeout");
        } catch (UnknownHostException e) {
            return new Response(-1, "", "dns");
        } catch (SSLException e) {
            return new Response(-1, "", "tls");
        } catch (IOException e) {
            return new Response(-1, "", "io");
        } catch (RuntimeException e) {
            AgentLog.e("http call failed", e);
            return new Response(-1, "", "io");
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String read(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = i.read(buf)) > 0) {
                if (out.size() + n > MAX_BODY) throw new IOException("response too large");
                out.write(buf, 0, n);
            }
            return out.toString("UTF-8");
        }
    }
}
