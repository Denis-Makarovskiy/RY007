package org.ry007.agent.vpn;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;

import org.ry007.agent.AgentLog;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

/**
 * Пересылка разрешённых DNS-запросов настоящему DNS сети (тому, что выдал Wi-Fi или оператор). Свои публичные DNS не
 * подставляем: запросы подростка не должны уходить третьим лицам. Сокеты защищены {@code protect()}, иначе пошли бы в
 * собственный туннель.
 */
final class DnsUpstream {
    interface Protector {
        boolean protect(DatagramSocket s);
    }

    private static final long CACHE_MS = 30_000;
    private static final int TIMEOUT_MS = 2500;

    private final Context context;
    private final Protector protector;
    private volatile List<InetAddress> servers = new ArrayList<>();
    private volatile long loadedAt;

    DnsUpstream(Context context, Protector protector) {
        this.context = context;
        this.protector = protector;
    }

    private List<InetAddress> servers() {
        long now = System.currentTimeMillis();
        List<InetAddress> s = servers;
        if (!s.isEmpty() && now - loadedAt < CACHE_MS && now >= loadedAt) return s;
        List<InetAddress> fresh = new ArrayList<>();
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm != null) {
            Network n = cm.getActiveNetwork();   // наш процесс в туннеле не состоит, поэтому это настоящая сеть
            LinkProperties lp = n == null ? null : cm.getLinkProperties(n);
            if (lp != null) fresh.addAll(lp.getDnsServers());
        }
        servers = fresh;
        loadedAt = now;
        return fresh;
    }

    /** Ответ сервера (байты как есть) или null: сети нет, никто не ответил. */
    byte[] query(byte[] payload) {
        for (InetAddress server : servers()) {
            try (DatagramSocket s = new DatagramSocket()) {
                if (!protector.protect(s)) return null;
                s.setSoTimeout(TIMEOUT_MS);
                s.send(new DatagramPacket(payload, payload.length, server, 53));
                byte[] buf = new byte[4096];
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                byte[] r = new byte[p.getLength()];
                System.arraycopy(buf, 0, r, 0, r.length);
                return r;
            } catch (java.io.IOException e) {
                AgentLog.w("dns upstream " + e.getClass().getSimpleName());
            }
        }
        servers = new ArrayList<>();   // перечитать на следующий раз: сеть могла смениться
        return null;
    }
}
