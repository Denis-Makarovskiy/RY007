package org.ry007.agent.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Защита от сброса (FRP, ADR-010): чистая логика решения, без android.*. Когда применять список аккаунтов из подписанной
 * политики и что сообщать в device_state. В состоянии хранится хеш списка, а не сами ID.
 * RY007-ASSUMPTION: пустой или отсутствующий список НЕ снимает уже назначенную защиту (снятие защиты требует отдельной явной команды в будущем).
 */
public final class FrpDecision {
    public static final int MAX_ACCOUNTS = 5;
    public static final String K_HASH = "frp_applied_hash";    // хеш последнего успешно применённого списка
    public static final String K_STATE = "frp_state";          // on | off | unsupported | failed
    private static final Pattern ID = Pattern.compile("^[0-9]{5,30}$");

    private FrpDecision() {}

    public static boolean validId(String id) {
        return id != null && ID.matcher(id).matches();
    }

    /** SHA-256 (hex) отсортированного списка: порядок в политике не важен. Пустой список — пустая строка. */
    public static String hash(List<String> accounts) {
        if (accounts == null || accounts.isEmpty()) return "";
        List<String> sorted = new ArrayList<>(accounts);
        Collections.sort(sorted);
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(String.join(",", sorted).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Применять, только если список не пуст и отличается от последнего применённого. Сбой прошлой попытки хеш не записывает: повтор на следующем проходе. */
    public static boolean shouldApply(List<String> accounts, KeyValueStore state) {
        if (accounts == null || accounts.isEmpty()) return false;
        return !hash(accounts).equals(state.get(K_HASH));
    }

    public static void markApplied(KeyValueStore state, List<String> accounts) {
        state.put(K_HASH, hash(accounts));
        state.put(K_STATE, "on");
    }

    public static void markState(KeyValueStore state, String frpState) {
        state.put(K_STATE, frpState);
    }

    /** Значение для device_state.frp: on | off | unsupported | failed | unknown (не применялось: неизвестно, а не «выключено»). Без ID. */
    public static String report(KeyValueStore state) {
        String s = state.get(K_STATE);
        return "on".equals(s) || "off".equals(s) || "unsupported".equals(s) || "failed".equals(s) ? s : "unknown";
    }
}
