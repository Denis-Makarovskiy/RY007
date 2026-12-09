package org.ry007.agent.vpn;

import org.ry007.agent.AgentLog;
import org.ry007.agent.core.DnsMessage;
import org.ry007.agent.core.DomainBlocklist;
import org.ry007.agent.core.PacketCodec;
import org.ry007.agent.core.VpnPlan;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Цикл чтения туннеля. Умеет три вещи, больше ничего:
 * 1) UDP-запрос на наш DNS-адрес: заблокированное имя -> NXDOMAIN, иначе пересылка настоящему DNS;
 * 2) TCP на наш DNS-адрес (в том числе DoT, порт 853): сразу RST, чтобы клиент не ждал и вернулся к обычному DNS;
 * 3) всё остальное отбрасывается (режим CUT: «окно закрыто»; в режиме DNS другого трафика в туннеле нет).
 * Пакеты не складываются в очередь: нет памяти, которая растёт от трафика закрытого приложения.
 */
final class TunLoop extends Thread {
    /** Счётчики для петли обратной связи: обнуляются при выгрузке. */
    static final class Stats {
        final AtomicLong dnsBlocked = new AtomicLong();
        final AtomicLong dnsForwarded = new AtomicLong();
        final AtomicLong dnsFailed = new AtomicLong();
        final AtomicLong dropped = new AtomicLong();
    }

    private final FileInputStream in;
    private final FileOutputStream out;
    private final VpnPlan.Mode mode;
    private final Supplier<DomainBlocklist> blocklist;
    private final DnsUpstream upstream;
    private final Stats stats;
    private volatile boolean stopped;
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 6, 10, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(64),
            new ThreadPoolExecutor.AbortPolicy());

    TunLoop(java.io.FileDescriptor fd, VpnPlan.Mode mode, Supplier<DomainBlocklist> blocklist, DnsUpstream upstream, Stats stats) {
        super("ry007-tun");
        this.in = new FileInputStream(fd);
        this.out = new FileOutputStream(fd);
        this.mode = mode;
        this.blocklist = blocklist;
        this.upstream = upstream;
        this.stats = stats;
    }

    void stopLoop() {
        stopped = true;
        pool.shutdownNow();
    }

    @Override public void run() {
        byte[] buf = new byte[32768];
        try {
            while (!stopped) {
                int n = in.read(buf);
                if (n < 0) break;
                if (n == 0) continue;
                handle(buf, n);
            }
        } catch (IOException e) {
            if (!stopped) AgentLog.w("tun read ended: " + e.getClass().getSimpleName());
        } catch (RuntimeException e) {
            AgentLog.e("tun loop", e);
        } finally {
            stopLoop();
        }
    }

    private void handle(byte[] buf, int n) {
        PacketCodec.Ip4 ip = PacketCodec.parse(buf, n);
        if (ip == null || ip.dst != RyVpnService.DNS_ADDR_INT || mode != VpnPlan.Mode.DNS) {
            stats.dropped.incrementAndGet();
            return;
        }
        if (ip.proto == PacketCodec.PROTO_TCP) {
            write(PacketCodec.buildTcpReset(ip));
            return;
        }
        if (ip.proto != PacketCodec.PROTO_UDP || ip.dstPort != 53 || ip.payloadLen < 12) {
            stats.dropped.incrementAndGet();
            return;
        }
        final byte[] query = new byte[ip.payloadLen];
        System.arraycopy(buf, ip.payloadOff, query, 0, ip.payloadLen);
        final int clientAddr = ip.src;
        final int clientPort = ip.srcPort;
        try {
            pool.execute(() -> answer(query, clientAddr, clientPort));
        } catch (RejectedExecutionException e) {
            stats.dnsFailed.incrementAndGet();   // очередь полна: клиент повторит запрос сам
        }
    }

    private void answer(byte[] query, int clientAddr, int clientPort) {
        DnsMessage.Question q = DnsMessage.parseQuery(query, 0, query.length);
        if (q == null) {
            stats.dropped.incrementAndGet();
            return;
        }
        byte[] resp;
        if (blocklist.get().matches(q.name)) {
            resp = DnsMessage.errorResponse(query, 0, q, DnsMessage.RCODE_NXDOMAIN);
            stats.dnsBlocked.incrementAndGet();
        } else {
            resp = upstream.query(query);
            if (resp == null) {
                resp = DnsMessage.errorResponse(query, 0, q, DnsMessage.RCODE_SERVFAIL);
                stats.dnsFailed.incrementAndGet();
            } else {
                stats.dnsForwarded.incrementAndGet();
            }
        }
        write(PacketCodec.buildUdp(RyVpnService.DNS_ADDR_INT, 53, clientAddr, clientPort, resp, 0, resp.length));
    }

    private void write(byte[] packet) {
        synchronized (out) {
            try {
                out.write(packet);
            } catch (IOException e) {
                if (!stopped) AgentLog.w("tun write failed: " + e.getClass().getSimpleName());
            }
        }
    }
}
