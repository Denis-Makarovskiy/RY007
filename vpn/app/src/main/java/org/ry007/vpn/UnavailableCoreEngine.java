package org.ry007.vpn;

/** Заглушка без ядра: сборка без {@code libs/xraycore.aar}. Туннель не поднимается, об этом честно сообщает {@link #available()}. */
public final class UnavailableCoreEngine implements CoreEngine {
    @Override public boolean available() { return false; }
    @Override public void start(String paramsJson, int tunFd) throws Exception { throw new IllegalStateException("core_unavailable"); }
    @Override public void stop() {}
    @Override public boolean running() { return false; }
    @Override public void setControls(String json) {}
    @Override public void setServerTime(long ms) {}
    @Override public void setServerUp(boolean up) {}
    @Override public int sweep() { return 0; }
    @Override public long nextWindowEdgeInMs() { return -1; }
    @Override public int probe(String url, int timeoutSeconds) throws Exception { throw new IllegalStateException("core_unavailable"); }
    @Override public String controlStats() { return "{}"; }
    @Override public String stopNote() { return "core_unavailable"; }
    @Override public void setCollectDomains(boolean on) {}
    @Override public String takeNetUsage() { throw new IllegalStateException("core_unavailable"); }
    @Override public void setUidResolver(UidLookup lookup) {}
}
