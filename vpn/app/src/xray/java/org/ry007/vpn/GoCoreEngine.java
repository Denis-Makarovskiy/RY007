package org.ry007.vpn;

import xraycore.Xraycore;

/**
 * Ядро на Go (gomobile bind пакета ry007.local/vpn/xraycore). Имена методов — как gomobile переводит экспортируемые
 * функции Go: первая буква строчная, Go int -> Java long. Сборка AAR — job CI {@code vpn-core} (vpn/README.md).
 * Сигнатуры сверены с Java-заготовками, которые порождает {@code gobind -lang=java} для этого пакета (NDK для этого не нужен;
 * файл компилируется против них и против Android 15); сверка по настоящему AAR — шаг «Сверка AAR» в job {@code vpn-build}.
 */
public final class GoCoreEngine implements CoreEngine {
    @Override public boolean available() { return true; }
    @Override public void start(String paramsJson, int tunFd) throws Exception { Xraycore.start(paramsJson, tunFd); }
    @Override public void stop() throws Exception { Xraycore.stop(); }
    @Override public boolean running() { return Xraycore.running(); }
    @Override public void setControls(String json) throws Exception { Xraycore.setControls(json); }
    @Override public void setServerTime(long ms) { Xraycore.setServerTime(ms); }
    @Override public void setServerUp(boolean up) { Xraycore.setServerUp(up); }
    @Override public int sweep() { return (int) Xraycore.sweep(); }
    @Override public long nextWindowEdgeInMs() { return Xraycore.nextWindowEdgeInMs(); }
    @Override public int probe(String url, int timeoutSeconds) throws Exception { return (int) Xraycore.probe(url, timeoutSeconds); }
    @Override public String controlStats() { return Xraycore.controlStats(); }
    @Override public String stopNote() { return Xraycore.stopNote(); }

    @Override public void setCollectDomains(boolean on) { Xraycore.setCollectDomains(on); }
    @Override public String takeNetUsage() { return Xraycore.takeNetUsage(); }

    @Override public void setUidResolver(final UidLookup lookup) {
        Xraycore.setUidResolver(new xraycore.UidResolver() {
            @Override public long ownerUid(String proto, String srcIp, long srcPort, String dstIp, long dstPort) {
                return lookup.ownerUid(proto, srcIp, (int) srcPort, dstIp, (int) dstPort);
            }

            @Override public String packagesOf(long uid) { return lookup.packagesOf((int) uid); }
        });
    }
}
