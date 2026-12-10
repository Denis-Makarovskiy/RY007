package org.ry007.agent.core;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Смена адреса сервера по сети (ADR-009). Адреса приходят в подписанной политике ({@code trust.server_urls}, первый
 * основной) и запоминаются: только https, по {@link ServerUrl}, без повторов, не больше {@link #MAX}. Агент держится за
 * текущий адрес, пока он работает. Переключение на другой адрес из подписанного списка — только если
 * (а) текущий не отвечает: {@link #FAIL_COUNT} подряд неудачных проходов за {@link #FAIL_SPAN_MS} и дольше (сеть, 5xx, 404;
 *     401/403/429 и прочие 4xx — не отказ адреса), либо адрес из списка первый и не совпадает с текущим (плановый переезд), и
 * (б) кандидат на {@code GET /v1/public-key} отдаёт тот же публичный ключ, что закреплён (или запомненный преемник):
 *     сверяется SHA-256 сырого ключа ({@link #keyMatches}).
 * Решения чистые; время — часы телефона, только для интервалов (как у повтора установки APK), не для мер.
 * <p>RY007-ASSUMPTION: ответ /v1/public-key не подписан, поэтому проверка (б) защищает от ошибки в настройке адреса, а не
 * от злонамеренного адреса: адреса подписаны действующим ключом, и это основное доверие.
 */
public final class ServerFailover {
    public static final int MAX = 4;
    public static final int FAIL_COUNT = 3;
    public static final long FAIL_SPAN_MS = 30L * 60_000;
    public static final long PROBE_EVERY_MS = 15L * 60_000;
    static final String K_URLS = "srv_urls";
    static final String K_FAILS = "srv_fail_n";
    static final String K_FAIL_FIRST = "srv_fail_first_ms";
    static final String K_PROBE_AT = "srv_probe_at_ms";
    static final String K_PROBE_N = "srv_probe_n";

    public static final class Plan {
        public final String url;
        public final int index;      // позиция в списке
        public final String reason;  // planned | failover

        Plan(String url, int index, String reason) {
            this.url = url;
            this.index = index;
            this.reason = reason;
        }

        /** Причина для события server_moved ([a-z0-9_]): planned_0, failover_2. */
        public String eventReason() { return reason + "_" + index; }
    }

    private ServerFailover() {}

    /** Нормализованный список без повторов, до {@link #MAX}; негодные адреса пропускаются. */
    public static List<String> normalizeList(List<String> raw, boolean allowLocalHttp) {
        Set<String> out = new LinkedHashSet<>();
        for (String s : raw) {
            String n = ServerUrl.normalize(s, allowLocalHttp);
            if (n != null) out.add(n);
            if (out.size() >= MAX) break;
        }
        return new ArrayList<>(out);
    }

    public static List<String> stored(KeyValueStore st) {
        List<String> r = new ArrayList<>();
        String v = st.get(K_URLS);
        if (v != null && !v.isEmpty()) for (String s : v.split("\n")) if (!s.isEmpty()) r.add(s);
        return r;
    }

    private static void store(KeyValueStore st, List<String> urls) {
        StringBuilder b = new StringBuilder();
        for (String u : urls) b.append(u).append('\n');
        st.put(K_URLS, b.toString());
    }

    /** Запомнить список из проверенной политики. Пустой или негодный не стирает прежний (раздела могло не быть). */
    public static boolean remember(KeyValueStore st, PolicyEnvelope env, boolean allowLocalHttp) {
        List<String> n = normalizeList(env.serverUrls, allowLocalHttp);
        if (n.isEmpty() || n.equals(stored(st))) return false;
        store(st, n);
        return true;
    }

    /** Отказ адреса, а не клиента: нет ответа, 5xx, 404. */
    public static boolean isOutage(int httpCode) {
        return httpCode < 0 || httpCode >= 500 || httpCode == 404;
    }

    public static void recordSuccess(KeyValueStore st) {
        st.remove(K_FAILS);
        st.remove(K_FAIL_FIRST);
    }

    public static void recordFailure(KeyValueStore st, long nowMs) {
        long n = st.getLong(K_FAILS, 0);
        if (n == 0 || st.getLong(K_FAIL_FIRST, 0) > nowMs) st.putLong(K_FAIL_FIRST, nowMs);
        st.putLong(K_FAILS, n + 1);
    }

    static boolean failing(KeyValueStore st, long nowMs) {
        long first = st.getLong(K_FAIL_FIRST, 0);
        return st.getLong(K_FAILS, 0) >= FAIL_COUNT && first > 0 && nowMs - first >= FAIL_SPAN_MS;
    }

    /**
     * Кандидат на проверку сейчас или null. Не чаще раза в {@link #PROBE_EVERY_MS}; при нескольких кандидатах по очереди.
     * Плановый переезд (первый адрес списка не текущий) имеет приоритет и не ждёт отказа текущего.
     */
    public static Plan next(KeyValueStore st, String currentUrl, long nowMs) {
        List<String> list = stored(st);
        if (list.isEmpty()) return null;
        long last = st.getLong(K_PROBE_AT, 0);
        if (last > 0 && nowMs >= last && nowMs - last < PROBE_EVERY_MS) return null;
        if (!list.get(0).equals(currentUrl)) return new Plan(list.get(0), 0, "planned");
        if (!failing(st, nowMs)) return null;
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) if (!list.get(i).equals(currentUrl)) idx.add(i);
        if (idx.isEmpty()) return null;
        int i = idx.get((int) (st.getLong(K_PROBE_N, 0) % idx.size()));
        return new Plan(list.get(i), i, "failover");
    }

    /** Отметить, что кандидата проверили (удачно или нет): следующая проверка через {@link #PROBE_EVERY_MS}, затем другой кандидат. */
    public static void markProbe(KeyValueStore st, long nowMs) {
        st.putLong(K_PROBE_AT, nowMs);
        st.putLong(K_PROBE_N, st.getLong(K_PROBE_N, 0) + 1);
    }

    /** Кандидат отдал ключ, который мы знаем (закреплённый или запомненный преемник): SHA-256 сырого ключа совпадает. */
    public static boolean keyMatches(String candidatePublicKeyB64u, String pinnedPublicKeyB64u, String successorPublicKeyB64u) {
        byte[] c = decode(candidatePublicKeyB64u);
        if (c == null || c.length != 32) return false;
        return sameKey(c, decode(pinnedPublicKeyB64u)) || sameKey(c, decode(successorPublicKeyB64u));
    }

    private static byte[] decode(String s) {
        try {
            return s == null ? null : Base64Url.decode(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean sameKey(byte[] a, byte[] b) {
        if (b == null || b.length != 32) return false;
        try {
            return java.security.MessageDigest.isEqual(sha(a), sha(b));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] sha(byte[] x) throws java.security.NoSuchAlgorithmException {
        return java.security.MessageDigest.getInstance("SHA-256").digest(x);
    }

    /**
     * Переключились: счётчики сброшены, старый адрес остаётся в списке (после основного, список не длиннее {@link #MAX}).
     * Следующая подписанная политика с нового адреса заменит список целиком.
     */
    public static void switched(KeyValueStore st, String oldUrl, String newUrl) {
        List<String> list = stored(st);
        list.remove(oldUrl);
        list.remove(newUrl);
        list.add(0, newUrl);   // новый адрес — первый: плановый переезд на него не повторяется
        if (list.size() < MAX) list.add(oldUrl);
        else if (list.size() == MAX) list.set(MAX - 1, oldUrl);
        store(st, list.size() > MAX ? list.subList(0, MAX) : list);
        recordSuccess(st);
        st.remove(K_PROBE_AT);
    }
}
