package org.ry007.agent.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Что должен делать локальный VPN (ADR-006). Чистые данные: Android-слой только выполняет.
 * <ul>
 *  <li>{@code block_site} -> режим DNS: туннель берёт только DNS-запросы всех приложений (кроме агента), заблокированные
 *  имена получают NXDOMAIN, остальные пересылаются как есть.</li>
 *  <li>{@code app_slowdown/windows} -> режим CUT: пока окно приложения закрыто, оно одно уходит в туннель целиком, и пакеты
 *  отбрасываются; в открытое окно приложение в туннеле не состоит и ходит напрямую. Туннель пересоздаётся на границах окон.</li>
 *  <li>Один туннель на телефон, у него один набор приложений: вместе с блоком сайта окна не применяются (сайт важнее),
 *  это сообщается как {@code measure_deferred}. bandwidth и latency ждут пересылателя трафика.</li>
 * </ul>
 */
public final class VpnPlan {
    public enum Mode { NONE, DNS, CUT }

    /** Мера, которую принять можно, а применить пока нечем, и код причины ([a-z0-9_]). */
    public static final class Deferred {
        public final Measure measure;
        public final String reason;

        Deferred(Measure measure, String reason) {
            this.measure = measure;
            this.reason = reason;
        }
    }

    /** Состояние туннеля в данный серверный момент. */
    public static final class State {
        public final Mode mode;
        public final Set<String> cutApps;
        /** Серверное мс, когда состояние может измениться из-за окон; -1 — само не меняется. */
        public final long nextEdgeMs;

        State(Mode mode, Set<String> cutApps, long nextEdgeMs) {
            this.mode = mode;
            this.cutApps = Collections.unmodifiableSet(cutApps);
            this.nextEdgeMs = nextEdgeMs;
        }

        /** Ключ конфигурации туннеля: пока он тот же, пересоздавать туннель не надо. */
        public String key() {
            return mode == Mode.CUT ? "CUT:" + String.join(",", cutApps) : mode.name();
        }
    }

    public final DomainBlocklist blocklist;
    public final Map<String, WindowSchedule> windows;
    public final List<Deferred> deferred;

    private VpnPlan(DomainBlocklist blocklist, Map<String, WindowSchedule> windows, List<Deferred> deferred) {
        this.blocklist = blocklist;
        this.windows = Collections.unmodifiableMap(windows);
        this.deferred = Collections.unmodifiableList(deferred);
    }

    public static final VpnPlan NONE = new VpnPlan(DomainBlocklist.EMPTY, new TreeMap<String, WindowSchedule>(), new ArrayList<Deferred>());

    public static VpnPlan of(EnforcementPlan p) {
        DomainBlocklist list = new DomainBlocklist(p.sites.keySet());
        boolean sites = !list.isEmpty();
        Map<String, WindowSchedule> windows = new TreeMap<>();
        List<Deferred> deferred = new ArrayList<>();
        for (Map.Entry<String, Measure> e : p.slowdowns.entrySet()) {
            Measure m = e.getValue();
            WindowSchedule w = m.windowSchedule();
            if (w == null) {
                deferred.add(new Deferred(m, Measure.MODE_BANDWIDTH.equals(m.slowMode) ? "slowdown_bandwidth_no_forwarder"
                        : "slowdown_latency_no_forwarder"));
            } else if (sites) {
                deferred.add(new Deferred(m, "slowdown_waits_for_site_block"));
            } else {
                windows.put(e.getKey(), w);
            }
        }
        return new VpnPlan(list, windows, deferred);
    }

    public boolean needed() {
        return !blocklist.isEmpty() || !windows.isEmpty();
    }

    public State stateAt(long serverNowMs) {
        if (!blocklist.isEmpty()) return new State(Mode.DNS, new TreeSet<String>(), -1);
        if (windows.isEmpty() || serverNowMs <= 0) return new State(Mode.NONE, new TreeSet<String>(), -1);   // время неизвестно: не режем
        Set<String> cut = new TreeSet<>();
        long next = Long.MAX_VALUE;
        for (Map.Entry<String, WindowSchedule> e : windows.entrySet()) {
            if (!e.getValue().isOpen(serverNowMs)) cut.add(e.getKey());
            next = Math.min(next, e.getValue().nextEdge(serverNowMs));
        }
        return new State(cut.isEmpty() ? Mode.NONE : Mode.CUT, cut, next);
    }
}
