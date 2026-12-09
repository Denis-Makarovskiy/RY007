package org.ry007.agent.core;

/**
 * Разбор и сборка IPv4-пакетов из туннеля: UDP-ответ DNS и TCP RST. Больше агент пакетов не строит (ADR-006: пересылателя
 * TCP нет). IPv6 и фрагменты не разбираются ({@link #parse} вернёт null) — такие пакеты просто отбрасываются.
 */
public final class PacketCodec {
    public static final int PROTO_TCP = 6;
    public static final int PROTO_UDP = 17;
    public static final int TCP_FIN = 0x01, TCP_SYN = 0x02, TCP_RST = 0x04, TCP_ACK = 0x10;

    public static final class Ip4 {
        public int proto;
        public int src, dst;
        public int srcPort, dstPort;
        public int payloadOff, payloadLen;
        public int tcpFlags;
        public long seq, ack;
    }

    private PacketCodec() {}

    public static boolean isIpv4(byte[] b, int len) {
        return len >= 1 && (b[0] >> 4) == 4;
    }

    public static int addr(String dotted) {
        String[] p = dotted.split("\\.");
        if (p.length != 4) throw new IllegalArgumentException(dotted);
        int r = 0;
        for (String s : p) r = (r << 8) | Integer.parseInt(s);
        return r;
    }

    /** Разобрать IPv4 UDP/TCP без фрагментации; иначе null. */
    public static Ip4 parse(byte[] b, int len) {
        if (len < 20 || (b[0] >> 4) != 4) return null;
        int ihl = (b[0] & 0x0F) * 4;
        int total = u16(b, 2);
        if (ihl < 20 || total < ihl || total > len) return null;
        if ((u16(b, 6) & 0x3FFF) != 0) return null;   // фрагмент или «ещё фрагменты»
        Ip4 r = new Ip4();
        r.proto = b[9] & 0xFF;
        r.src = i32(b, 12);
        r.dst = i32(b, 16);
        if (r.proto == PROTO_UDP) {
            if (total < ihl + 8) return null;
            r.srcPort = u16(b, ihl);
            r.dstPort = u16(b, ihl + 2);
            int ulen = u16(b, ihl + 4);
            if (ulen < 8 || ihl + ulen > total) return null;
            r.payloadOff = ihl + 8;
            r.payloadLen = ulen - 8;
            return r;
        }
        if (r.proto == PROTO_TCP) {
            if (total < ihl + 20) return null;
            int doff = (b[ihl + 12] >> 4) * 4;
            if (doff < 20 || ihl + doff > total) return null;
            r.srcPort = u16(b, ihl);
            r.dstPort = u16(b, ihl + 2);
            r.seq = i32(b, ihl + 4) & 0xFFFFFFFFL;
            r.ack = i32(b, ihl + 8) & 0xFFFFFFFFL;
            r.tcpFlags = b[ihl + 13] & 0x3F;
            r.payloadOff = ihl + doff;
            r.payloadLen = total - ihl - doff;
            return r;
        }
        return null;
    }

    /** UDP-пакет от (src:sport) к (dst:dport) с данными payload. */
    public static byte[] buildUdp(int src, int sport, int dst, int dport, byte[] payload, int off, int len) {
        byte[] p = new byte[20 + 8 + len];
        header(p, p.length, PROTO_UDP, src, dst);
        put16(p, 20, sport);
        put16(p, 22, dport);
        put16(p, 24, 8 + len);
        System.arraycopy(payload, off, p, 28, len);
        int c = l4Checksum(p, 20, 8 + len, PROTO_UDP, src, dst);
        put16(p, 26, c == 0 ? 0xFFFF : c);
        return p;
    }

    /** RST в ответ на сегмент req (RFC 793): быстрый отказ вместо молчания. */
    public static byte[] buildTcpReset(Ip4 req) {
        byte[] p = new byte[40];
        header(p, 40, PROTO_TCP, req.dst, req.src);
        put16(p, 20, req.dstPort);
        put16(p, 22, req.srcPort);
        long seq, ack;
        int flags;
        if ((req.tcpFlags & TCP_ACK) != 0) {
            seq = req.ack;
            ack = 0;
            flags = TCP_RST;
        } else {
            seq = 0;
            ack = (req.seq + req.payloadLen + ((req.tcpFlags & TCP_SYN) != 0 ? 1 : 0) + ((req.tcpFlags & TCP_FIN) != 0 ? 1 : 0)) & 0xFFFFFFFFL;
            flags = TCP_RST | TCP_ACK;
        }
        put32(p, 24, seq);
        put32(p, 28, ack);
        p[32] = (byte) 0x50;   // длина заголовка 20 байт
        p[33] = (byte) flags;
        int c = l4Checksum(p, 20, 20, PROTO_TCP, req.dst, req.src);
        put16(p, 36, c);
        return p;
    }

    /** Контрольная сумма, которая должна получиться для целого IP-заголовка (проверка в тестах): 0 у верного. */
    public static int ipHeaderChecksum(byte[] p, int ihl) {
        return fold(sum(p, 0, ihl, 0));
    }

    /** Контрольная сумма сегмента с псевдозаголовком; у верного сегмента вместе с полем контрольной суммы получится 0. */
    public static int l4Checksum(byte[] p, int off, int len, int proto, int src, int dst) {
        long s = (src >>> 16) + (src & 0xFFFF) + (dst >>> 16) + (dst & 0xFFFF) + proto + len;
        return fold(sum(p, off, len, s));
    }

    private static void header(byte[] p, int total, int proto, int src, int dst) {
        p[0] = 0x45;
        put16(p, 2, total);
        p[8] = 64;
        p[9] = (byte) proto;
        put32(p, 12, src & 0xFFFFFFFFL);
        put32(p, 16, dst & 0xFFFFFFFFL);
        put16(p, 10, fold(sum(p, 0, 20, 0)));
    }

    private static long sum(byte[] p, int off, int len, long s) {
        for (int i = 0; i + 1 < len; i += 2) s += ((p[off + i] & 0xFF) << 8) | (p[off + i + 1] & 0xFF);
        if ((len & 1) != 0) s += (p[off + len - 1] & 0xFF) << 8;
        return s;
    }

    private static int fold(long s) {
        while ((s >> 16) != 0) s = (s & 0xFFFF) + (s >> 16);
        return (int) (~s & 0xFFFF);
    }

    private static int u16(byte[] b, int p) {
        return ((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF);
    }

    private static int i32(byte[] b, int p) {
        return ((b[p] & 0xFF) << 24) | ((b[p + 1] & 0xFF) << 16) | ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
    }

    private static void put16(byte[] b, int p, int v) {
        b[p] = (byte) (v >> 8);
        b[p + 1] = (byte) v;
    }

    private static void put32(byte[] b, int p, long v) {
        b[p] = (byte) (v >> 24);
        b[p + 1] = (byte) (v >> 16);
        b[p + 2] = (byte) (v >> 8);
        b[p + 3] = (byte) v;
    }
}
