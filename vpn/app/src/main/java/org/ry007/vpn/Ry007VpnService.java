package org.ry007.vpn;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;

import org.ry007.vpn.core.ConfigVault;
import org.ry007.vpn.core.VpnConfig;
import org.ry007.vpn.core.VpnConfigVerifier;

/**
 * Служба VPN (скелет карточки S1E-VPN-APP, ADR-008). Что делает: берёт последнюю проверенную конфигурацию из хранилища,
 * поднимает tun, запускает ядро (туннель до сервера + наш обработчик соединений), следит за здоровьем сервера (проба: три
 * сбоя подряд — fail-open, соединения идут напрямую, меры продолжают работать) и закрывает соединения на границах окон связи.
 * Чего ещё нет (следующие карточки): автомат состояний с паузами и защитой от падений, ротация точек входа по сбоям,
 * учёт трафика, отправка состояния агентом, уведомление на Android 13+ без разрешения.
 * Устройство-владелец включает службу как always-on; приложение само себя и агент исключает из tun.
 */
public final class Ry007VpnService extends VpnService {
    private static final int NOTIF_ID = 7;
    // Проба связи через выход proxy (xcore.Dial без входа идёт в первый выход, то есть в proxy). Нейтральный адрес с ответом 204:
    // SNI точки входа для этого не годится, это чужой сайт-маскировка Reality с сертификатом на другое имя (проба падала всегда).
    // RY007-ASSUMPTION: адрес постоянный; если понадобится менять, отдавать его в подписанной конфигурации.
    static final String PROBE_URL = "https://www.gstatic.com/generate_204";
    private static final int PROBE_FAILS_TO_OPEN = 3;
    private static final long PROBE_EVERY_MS = 30_000L;

    private HandlerThread thread;
    private Handler h;
    private ParcelFileDescriptor tun;
    private VpnConfig applied;
    private int endpointIndex;
    private int probeFails;
    private boolean serverUp = true;

    private static volatile Ry007VpnService instance;

    /**
     * Попросить службу перечитать хранилище (после applyConfig). Службу сам не запускаем: её поднимает always-on, который
     * включает агент, пока VPN нужен (так VPN не мигает, когда нужды нет). Безопасно вызывать из любого потока.
     */
    static void refresh(Context c) {
        Ry007VpnService s = instance;
        if (s == null || s.h == null) return;
        s.h.post(s::reconcile);
    }

    /** Остановить службу: агент снял always-on, VPN больше не нужен. Идемпотентно. */
    static void requestStop(Context c) {
        Ry007VpnService s = instance;
        if (s == null || s.h == null) return;
        s.h.post(() -> {
            s.teardown();
            Vpn.setState("stopped", "not_needed");
            s.stopSelf();
        });
    }

    @Override public void onCreate() {
        super.onCreate();
        thread = new HandlerThread("ry007-vpn");
        thread.start();
        h = new Handler(thread.getLooper());
        Vpn.engine.setUidResolver(new UidLookupImpl(this));
        Vpn.applyCollectDomains(this);
        instance = this;
        foreground();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        h.post(this::reconcile);
        return START_STICKY;
    }

    @Override public void onRevoke() {   // пользователь или система отозвали VPN
        h.post(() -> {
            teardown();
            Vpn.setState("stopped", "revoked");
        });
    }

    @Override public void onDestroy() {
        if (instance == this) instance = null;
        h.removeCallbacksAndMessages(null);
        teardown();
        thread.quitSafely();
        super.onDestroy();
    }

    private void foreground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel("vpn", "Защищённая связь", NotificationManager.IMPORTANCE_MIN);
        ch.setShowBadge(false);
        ch.setSound(null, null);
        ch.enableVibration(false);
        ch.enableLights(false);
        ch.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
        nm.createNotificationChannel(ch);
        Notification.Builder nb = new Notification.Builder(this, "vpn").setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setContentTitle("RY007: защищённая связь").setShowWhen(false).setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE).setVisibility(Notification.VISIBILITY_SECRET).setLocalOnly(true);
        // С Android 14 уведомление можно смахнуть, служба продолжает работать; ниже 14 оставляем ongoing.
        if (Build.VERSION.SDK_INT < 34) nb.setOngoing(true);
        Notification n = nb.build();
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED);
        else startForeground(NOTIF_ID, n);
    }

    /** Приводит службу в соответствие с хранилищем. Идемпотентно. */
    private void reconcile() {
        ConfigVault.Stored st = Vpn.vault(this).load();
        if (st == null) {
            teardown();
            Vpn.setState("stopped", "no_config");   // нет конфигурации: «неизвестно», туннеля нет, интернет напрямую
            return;
        }
        VpnConfigVerifier.Result r = VpnConfigVerifier.verify(st.responseJson, st.publicKey, st.keyId, st.deviceId, 0);
        if (!r.ok()) {
            teardown();
            Vpn.setState("error", "config_" + r.reason());
            return;
        }
        CoreEngine core = Vpn.engine;
        if (!core.available()) {
            teardown();
            Vpn.setState("error", "core_unavailable");
            return;
        }
        VpnConfig cfg = r.config;
        core.setServerTime(cfg.serverTimeMs);
        Vpn.applyCollectDomains(this);
        try {
            if (core.running() && applied != null && sameTunnel(applied, cfg)) {
                core.setControls(cfg.goControlsJson());   // горячая замена мер: туннель не пересоздаётся
                applied = cfg;
                armTimers();
                return;
            }
            teardown();
            Vpn.setState("starting", "");
            tun = buildTun(cfg);
            if (tun == null) {
                Vpn.setState("error", "establish_null");
                return;
            }
            core.setControls(cfg.goControlsJson());
            core.start(cfg.goParamsJson(endpointIndex), tun.getFd());
            applied = cfg;
            probeFails = 0;
            serverUp = true;
            Vpn.setState(cfg.hasTunnel() ? "up" : "controls_only", "");
            armTimers();
        } catch (Exception e) {
            teardown();
            Vpn.setState("error", "start_failed");
        }
    }

    private static boolean sameTunnel(VpnConfig a, VpnConfig b) {
        return a.goParamsJson(0).equals(b.goParamsJson(0)) && a.dns.equals(b.dns) && a.bypassPackages.equals(b.bypassPackages);
    }

    private ParcelFileDescriptor buildTun(VpnConfig cfg) throws Exception {
        Builder b = new Builder().setSession("RY007").setMtu(cfg.mtu).setBlocking(true)
                .addAddress("10.255.8.2", 30).addRoute("0.0.0.0", 0)
                .addAddress("fd7a:7007:8::2", 126).addRoute("::", 0);
        for (String d : cfg.dns) b.addDnsServer(d);
        // исключаем из своего туннеля: себя (выход direct и точка входа идут из этого процесса) и агента (связь с сервером управления)
        b.addDisallowedApplication(getPackageName());
        try {
            b.addDisallowedApplication(Vpn.AGENT_PACKAGE);
        } catch (Exception ignore) { /* агент не найден: он и не нужен */ }
        for (String p : cfg.bypassPackages) {
            try {
                b.addDisallowedApplication(p);
            } catch (Exception ignore) { /* пакета нет на телефоне */ }
        }
        return b.establish();
    }

    private void armTimers() {
        h.removeCallbacks(this::tick);
        h.post(this::tick);
    }

    /** Минутный и граничный тик: закрыть соединения закрывшихся окон, проверить сервер. */
    private void tick() {
        CoreEngine core = Vpn.engine;
        if (!core.running()) return;
        core.sweep();
        long edge = core.nextWindowEdgeInMs();
        long next = PROBE_EVERY_MS;
        if (edge > 0 && edge < next) next = edge + 50;   // граница окна: закрываем соединения ровно в момент закрытия
        if (applied != null && applied.hasTunnel()) probeServer(core);
        h.postDelayed(this::tick, next);
    }

    private long lastProbe;

    private void probeServer(CoreEngine core) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastProbe < PROBE_EVERY_MS) return;
        lastProbe = now;
        boolean ok;
        try {
            ok = core.probe(PROBE_URL, 8) > 0;   // через точку входа: достижимость сервера и выход в интернет с его стороны
        } catch (Exception e) {
            ok = false;
        }
        probeFails = ok ? 0 : probeFails + 1;
        boolean up = probeFails < PROBE_FAILS_TO_OPEN;
        if (up != serverUp) {
            serverUp = up;
            core.setServerUp(up);   // fail-open: соединения идут напрямую, меры работают
            Vpn.setState(up ? "up" : "open", up ? "" : "server_unreachable");
            if (!up) endpointIndex++;   // следующая точка входа при следующем запуске (ротация: полноценно — следующая карточка)
        }
    }

    private void teardown() {
        CoreEngine core = Vpn.engine;
        try {
            if (core.running()) core.stop();   // порядок: сначала ядро, потом tun (ADR Pipidaster: гасим стек до закрытия дескриптора)
        } catch (Exception ignore) { /* итог в stopNote() */ }
        if (tun != null) {
            try {
                tun.close();
            } catch (Exception ignore) { /* уже закрыт */ }
            tun = null;
        }
        applied = null;
    }
}
