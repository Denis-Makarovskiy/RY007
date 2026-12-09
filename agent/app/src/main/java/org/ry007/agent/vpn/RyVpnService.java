package org.ry007.agent.vpn;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.VpnService;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.DomainBlocklist;
import org.ry007.agent.core.PacketCodec;
import org.ry007.agent.core.VpnFailGuard;
import org.ry007.agent.core.VpnPlan;

import java.io.IOException;

/**
 * Локальный VPN агента (ADR-006). Два режима, один на весь телефон (Android даёт одному приложению один туннель):
 * <ul>
 *  <li>DNS: в туннель попадает только адрес «нашего DNS» от всех приложений, кроме агента. Блок сайтов.</li>
 *  <li>CUT: в туннеле только приложения, у которых окно связи сейчас закрыто, маршрут «всё», пакеты отбрасываются.
 *  Когда окно открывается, приложение выводится из туннеля (туннель пересоздаётся без него) и ходит напрямую.</li>
 * </ul>
 * Состояние пересчитывается из последней рабочей политики и серверного времени; туннель пересоздаётся только при смене
 * ключа конфигурации. Часы телефона не читаются.
 * RY007-ASSUMPTION: пересоздание туннеля на границе окна рвёт соединения закрываемого приложения — это и есть «окно»;
 * проверить на живом телефоне, не мешает ли смена туннеля остальным приложениям (HyperOS).
 */
public class RyVpnService extends VpnService {
    static final String ACTION_REFRESH = "org.ry007.agent.vpn.REFRESH";
    static final String TUN_ADDR = "10.255.7.1";
    static final String DNS_ADDR = "10.255.7.2";
    static final int DNS_ADDR_INT = PacketCodec.addr(DNS_ADDR);
    private static final String TUN_ADDR6 = "fd07:7:7:7::1";
    private static final long STATS_EVERY_MS = 3_600_000L;
    private static final long EDGE_SLACK_MS = 150;
    private static final long RETRY_MS = 30_000;

    private static volatile RyVpnService instance;

    private Agent agent;
    private HandlerThread thread;
    private Handler handler;
    private ParcelFileDescriptor tun;
    private TunLoop loop;
    private String currentKey = "NONE";
    private String reportedClass = "";
    private volatile DomainBlocklist blocklist = DomainBlocklist.EMPTY;
    private final TunLoop.Stats stats = new TunLoop.Stats();
    private long edgeSwitches;
    private DnsUpstream upstream;
    private final Runnable refreshTask = this::refreshNow;
    private final Runnable statsTask = new Runnable() {
        @Override public void run() {
            flushStats();
            handler.postDelayed(this, STATS_EVERY_MS);
        }
    };

    /** Попросить службу пересчитать состояние (запустить её, если не работает). Исключение — запуск запрещён системой. */
    static void refresh(Context c) {
        RyVpnService s = instance;
        if (s != null) {
            s.handler.removeCallbacks(s.refreshTask);
            s.handler.post(s.refreshTask);
            return;
        }
        c.startService(VpnController.refreshIntent(c));
    }

    static void stopIfRunning(Context c) {
        RyVpnService s = instance;
        if (s != null) s.handler.post(s::shutdown);
    }

    @Override public void onCreate() {
        super.onCreate();
        agent = Agent.get(this);
        thread = new HandlerThread("ry007-vpn");
        thread.start();
        handler = new Handler(thread.getLooper());
        upstream = new DnsUpstream(getApplicationContext(), this::protect);
        handler.postDelayed(statsTask, STATS_EVERY_MS);
        instance = this;   // последним: refresh() из других потоков уже может пользоваться handler
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        handler.removeCallbacks(refreshTask);
        handler.post(refreshTask);
        return START_STICKY;   // always-on: система сама поднимет службу после сбоя
    }

    @Override public void onRevoke() {
        // система отозвала туннель (кто-то включил другой VPN или сняли согласие): честно сообщаем и пробуем снова
        closeTun();
        currentKey = "NONE";
        if ("APP".equals(agent.state.get("vpn_applied_route"))) {   // штатно: VPN передан приложению org.ry007.vpn, это не сбой
            agent.state.put("vpn_state", "off");
            stopSelf();
            return;
        }
        agent.state.put("vpn_state", "failed:revoked");
        agent.eventThrottled("vpn_apply_failed", "revoked", 600_000);
        handler.postDelayed(refreshTask, RETRY_MS);
    }

    @Override public void onDestroy() {
        flushStats();
        closeTun();
        if (instance == this) instance = null;
        handler.removeCallbacksAndMessages(null);
        thread.quitSafely();
        super.onDestroy();
    }

    private void shutdown() {
        closeTun();
        currentKey = "NONE";
        agent.state.put("vpn_state", "off");
        reportedClass = "off";
        stopSelf();
    }

    private void refreshNow() {
        try {
            refreshLocked();
        } catch (RuntimeException e) {
            AgentLog.e("vpn refresh", e);
            fail("exception");
        }
    }

    private void refreshLocked() {
        VpnFailGuard guard = new VpnFailGuard(agent.state);
        VpnPlan vp = VpnPlan.of(agent.currentPlan());
        blocklist = vp.blocklist;
        if (!vp.needed() || "APP".equals(agent.state.get("vpn_applied_route"))) {   // нужды нет или VPN отдан приложению org.ry007.vpn (ADR-008)
            shutdown();
            return;
        }
        if (guard.giveUp()) {
            VpnController.giveUp(agent);
            shutdown();
            return;
        }
        long now = agent.serverNow();
        VpnPlan.State st = vp.stateAt(now);
        String klass = !vp.blocklist.isEmpty() ? "dns" : "windows";
        if (!st.key().equals(currentKey) || (st.mode != VpnPlan.Mode.NONE && tun == null)) {
            if (klass.equals("windows") && !st.key().equals(currentKey)) edgeSwitches++;
            if (!switchTo(st)) return;
        }
        if (!klass.equals(reportedClass)) {   // событие о смене вида, а не о каждой границе окна: иначе очередь сигналов забьётся
            reportedClass = klass;
            agent.state.put("vpn_state", klass);
            agent.event("vpn_applied", klass, 1);
        }
        handler.removeCallbacks(refreshTask);
        if (st.nextEdgeMs > 0) handler.postDelayed(refreshTask, Math.max(EDGE_SLACK_MS, st.nextEdgeMs - now + EDGE_SLACK_MS));
    }

    /** Поднять туннель под состояние st. false — не вышло (сбой записан, повтор запланирован). */
    private boolean switchTo(VpnPlan.State st) {
        VpnFailGuard guard = new VpnFailGuard(agent.state);
        if (st.mode == VpnPlan.Mode.NONE) {
            closeTun();
            currentKey = st.key();
            guard.recordSuccess();
            return true;
        }
        if (VpnService.prepare(this) != null) {   // согласие на VPN не выдано, и always-on его не заменил
            return fail("consent_missing");
        }
        Builder b = new Builder().setSession("RY007").setMtu(1500).setBlocking(true).setMetered(false)
                .addAddress(TUN_ADDR, 32).addDnsServer(DNS_ADDR).addRoute(DNS_ADDR, 32);
        int apps = 0;
        if (st.mode == VpnPlan.Mode.DNS) {
            try {
                b.addDisallowedApplication(getPackageName());   // свой трафик агента (синхронизация) идёт мимо туннеля
            } catch (PackageManager.NameNotFoundException e) {
                return fail("self_not_found");
            }
        } else {
            b.addAddress(TUN_ADDR6, 128).addRoute("0.0.0.0", 0).addRoute("::", 0);
            for (String pkg : st.cutApps) {
                try {
                    b.addAllowedApplication(pkg);
                    apps++;
                } catch (PackageManager.NameNotFoundException e) {
                    AgentLog.w("slowdown target not installed: " + pkg);   // приложения нет: резать нечего
                }
            }
            if (apps == 0) {
                closeTun();
                currentKey = "NONE";
                return true;
            }
        }
        ParcelFileDescriptor fresh;
        try {
            fresh = b.establish();
        } catch (RuntimeException e) {
            AgentLog.e("vpn establish", e);
            return fail("establish_exception");
        }
        if (fresh == null) return fail("establish_null");   // согласие отозвано
        TunLoop old = loop;
        ParcelFileDescriptor oldTun = tun;
        TunLoop nl = new TunLoop(fresh.getFileDescriptor(), st.mode, () -> blocklist, upstream, stats);
        nl.start();
        loop = nl;
        tun = fresh;
        currentKey = st.key();
        if (old != null) old.stopLoop();
        closeQuietly(oldTun);
        guard.recordSuccess();
        return true;
    }

    private boolean fail(String reason) {
        new VpnFailGuard(agent.state).recordFailure();
        agent.state.put("vpn_state", "failed:" + reason);
        reportedClass = "";
        agent.eventThrottled("vpn_apply_failed", reason, 600_000);
        handler.removeCallbacks(refreshTask);
        handler.postDelayed(refreshTask, RETRY_MS);
        return false;
    }

    private void closeTun() {
        TunLoop l = loop;
        ParcelFileDescriptor t = tun;
        loop = null;
        tun = null;
        if (l != null) l.stopLoop();
        closeQuietly(t);
    }

    private static void closeQuietly(ParcelFileDescriptor p) {
        if (p == null) return;
        try {
            p.close();
        } catch (IOException e) {
            AgentLog.w("tun close: " + e.getClass().getSimpleName());
        }
    }

    /** Раз в час: сколько имён закрыто, сколько запросов не удалось, сколько раз переключались окна. */
    private void flushStats() {
        long blocked = stats.dnsBlocked.getAndSet(0);
        long failed = stats.dnsFailed.getAndSet(0);
        long fwd = stats.dnsForwarded.getAndSet(0);
        long sw = edgeSwitches;
        edgeSwitches = 0;
        stats.dropped.set(0);
        if (blocked > 0) agent.event("vpn_dns_blocked", null, (int) Math.min(blocked, 100000));
        if (failed > 0 && failed * 3 > fwd + blocked) {   // сбои — больше трети запросов: это уже сообщение, а не шум
            agent.event("vpn_dns_failed", "upstream", (int) Math.min(failed, 100000));
        }
        if (sw > 0) agent.event("vpn_window_switches", null, (int) Math.min(sw, 100000));
    }
}
