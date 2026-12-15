package org.ry007.vpn;

/**
 * Ядро туннеля. Реализация {@code GoCoreEngine} (Xray + обработчик ctl, gomobile) входит в сборку, только если есть
 * {@code libs/xraycore.aar}; иначе {@link UnavailableCoreEngine}: туннеля нет, интернет идёт напрямую (отказ в открытую сторону).
 */
public interface CoreEngine {
    /** Ядро с нашим обработчиком собрано в эту сборку? */
    boolean available();

    /** @param paramsJson Params ядра (пустой адрес — режим «только меры»); @param tunFd дескриптор tun, им владеет служба */
    void start(String paramsJson, int tunFd) throws Exception;

    void stop() throws Exception;

    boolean running();

    /** JSON раздела split/controls (ctl.ParseConfig). Ошибка — прежняя конфигурация остаётся. */
    void setControls(String json) throws Exception;

    void setServerTime(long ms);

    void setServerUp(boolean up);

    int sweep();

    /** Через сколько мс граница окна связи по серверному времени; -1 — нет. */
    long nextWindowEdgeInMs();

    /** HTTP GET через точку входа (минуя tun); код ответа. Исключение — сервер недоступен. */
    int probe(String url, int timeoutSeconds) throws Exception;

    /** Счётчики решений одним JSON, только числа. */
    String controlStats();

    String stopNote();

    /** Учёт сети по приложениям и часам (ADR-017 п. 3): включить или выключить (выключение стирает накопленное). */
    void setCollectDomains(boolean on);

    /** Итоги закрытых часов одним JSON-массивом (ctl.HourStat), с удалением из памяти ядра; открытый час не отдаётся. "[]" — нет. */
    String takeNetUsage();

    void setUidResolver(UidLookup lookup);

    /** Что Java даёт ядру для определения владельца соединения. */
    interface UidLookup {
        /** -1 — не определён */
        int ownerUid(String proto, String srcIp, int srcPort, String dstIp, int dstPort);

        /** имена пакетов через запятую */
        String packagesOf(int uid);
    }
}
