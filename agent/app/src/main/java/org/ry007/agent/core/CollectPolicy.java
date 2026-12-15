package org.ry007.agent.core;

import org.json.JSONObject;

/**
 * Раздел подписанной политики {@code device.collect} (ADR-017): выключатели семьи «домены и трафик по приложениям» и «звонки,
 * SMS, счётчики мессенджеров». Нет раздела (старый сервер) или он негоден — оба выключены: без явного указания сервера эти
 * данные телефон не собирает. Каждое поле проверяется отдельно и принимается только как настоящий JSON-boolean
 * (число 1 и строка "yes" не «включено»).
 */
public final class CollectPolicy {
    public static final String K_DOMAINS = "collect_domains";
    public static final String K_COMMS = "collect_comms";

    public static final CollectPolicy OFF = new CollectPolicy(false, false);

    public final boolean domains, comms;

    private CollectPolicy(boolean domains, boolean comms) {
        this.domains = domains;
        this.comms = comms;
    }

    public static CollectPolicy of(boolean domains, boolean comms) {
        return domains || comms ? new CollectPolicy(domains, comms) : OFF;
    }

    /**
     * @param deviceSection раздел {@code device} подписанного envelope (в нём ищется {@code collect}) или null. Для удобства
     *                      принимается и сам раздел {@code collect} (объект без ключа {@code collect}, но с {@code domains}/{@code comms}).
     */
    public static CollectPolicy parse(JSONObject deviceSection) {
        if (deviceSection == null) return OFF;
        JSONObject c;
        Object inner = deviceSection.opt("collect");
        if (inner != null) {
            if (!(inner instanceof JSONObject)) return OFF;
            c = (JSONObject) inner;
        } else if (deviceSection.has("domains") || deviceSection.has("comms")) {
            c = deviceSection;
        } else {
            return OFF;
        }
        return of(Boolean.TRUE.equals(c.opt("domains")), Boolean.TRUE.equals(c.opt("comms")));
    }

    /** Применить разобранную политику: сохраняется на каждой проверенной политике (нет раздела — выключено). @return true, если значение изменилось. */
    public static boolean apply(KeyValueStore s, CollectPolicy p) {
        CollectPolicy before = current(s);
        boolean had = s.get(K_DOMAINS) != null && s.get(K_COMMS) != null;
        s.put(K_DOMAINS, p.domains ? "1" : "0");
        s.put(K_COMMS, p.comms ? "1" : "0");
        return !had || before.domains != p.domains || before.comms != p.comms;
    }

    /** Последняя применённая политика; ничего не применено или значение негодно — выключено. */
    public static CollectPolicy current(KeyValueStore state) {
        if (state == null) return OFF;
        return of("1".equals(state.get(K_DOMAINS)), "1".equals(state.get(K_COMMS)));
    }

    /** Короткая метка для события: d1c0. */
    public String label() {
        return "d" + (domains ? 1 : 0) + "c" + (comms ? 1 : 0);
    }
}
