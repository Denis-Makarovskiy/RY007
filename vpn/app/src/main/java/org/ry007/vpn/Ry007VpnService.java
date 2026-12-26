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
import org.ry007.vpn.core.ProbeError;
import org.ry007.vpn.core.VpnConfig;
import org.ry007.vpn.core.VpnConfigVerifier;

/**
 * Служба VPN (скелет карточки S1E-VPN-APP, ADR-008). Что делает: берёт последнюю проверенную конфигурацию из хранилища,
 * поднимает tun, запускает ядро (туннель до сервера + наш обработчик соединений), следит за здоровьем сервера (проба: три
 * сбоя подряд — fail-open, соединения идут напрямую, меры продолжают работать) и закрывает соединения на границах окон связи.
 * Пока сервер недоступен (open), ядро пересоздаётся на следующей точке входа с нарастающими паузами ({@link #RESTART_DELAYS_MS}).
 * Чего ещё нет (следующие карточки): автомат состояний с паузами и защитой от падений, учёт трафика, отправка состояния агентом, уведомление на Android 13+ без разрешения.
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
    // Открытое состояние: когда пересоздавать ядро на следующей точке входа. Первый раз через 90 с после перехода в open, затем
    // через 2, 5, 10 минут после предыдущего перезапуска, дальше каждые 15 минут (последний элемент повторяется).
    static final long[] RESTART_DELAYS_MS = {90_000L, 120_000L, 300_000L, 600_000L, 900_000L};
    private static final long PROBE_AFTER_RESTART_MS = 5_000L;   // после перезапуска проверяем скоро, не ждём 30 с

    private HandlerThread thread;
    private Handler h;
    private ParcelFileDescriptor tun;
    private VpnConfig applied;
    private int endpointIndex;
    private int probeFails;
    private boolean serverUp = true;
    private long openSince;          // elapsedRealtime перехода в open; 0 — сервер доступен
    private long nextRestartAt;      // elapsedRealtime, не раньше которого пересоздаём ядро
    private int openRestarts;        // перезапусков с начала текущего open
    private int totalRestarts;       // перезапусков с запуска службы
    private volatile boolean reconcilePending;   // замена конфигурации ещё в очереди: перезапуск по сбою её не опережает
    private final Runnable tickRunnable = this::tick;

    private static volatile Ry007VpnService instance;

    /**
     * Попросить службу перечитать хранилище (после applyConfig). Службу сам не запускаем: её поднимает always-on, который
     * включает агент, пока VPN нужен (так VPN не мигает, когда нужды нет). Безопасно вызывать из любого потока.
     */
    static void refresh(Context c) {
        Ry007VpnService s = instance;
        if (s == null || s.h == null) return;
        s.reconcilePending = true;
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
        reconcilePending = true;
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
        reconcilePending = false;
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
            // список точек сменился (или конфигурации ещё не было): начинаем с первой, иначе новая первичная точка не пробуется до сбоя
            if (!VpnConfig.sameEndpointOrder(applied, cfg)) endpointIndex = 0;
            teardown();
            Vpn.setState("starting", "");
            if (!startCore(cfg)) {
                Vpn.setState("error", "establish_null");
                return;
            }
            probeFails = 0;
            serverUp = true;
            clearOpen();
            Vpn.setState(cfg.hasTunnel() ? "up" : "controls_only", "");
            armTimers();
        } catch (Exception e) {
            teardown();
            Vpn.setState("error", "start_failed");
        }
    }

    /** Поднять tun и запустить ядро на текущей точке входа ({@link #endpointIndex}). false — tun не создан. Исключения наружу. */
    private boolean startCore(VpnConfig cfg) throws Exception {
        CoreEngine core = Vpn.engine;
        tun = buildTun(cfg);
        if (tun == null) return false;
        core.setControls(cfg.goControlsJson());
        core.start(cfg.goParamsJson(endpointIndex), tun.getFd());
        applied = cfg;
        Vpn.setEndpoint(endpointId(cfg));
        return true;
    }

    private String endpointId(VpnConfig cfg) {
        if (cfg == null || cfg.endpoints.isEmpty()) return null;
        int i = Math.floorMod(endpointIndex, cfg.endpoints.size());
        String tag = cfg.endpoints.get(i).tag;
        return tag != null && tag.matches("^[A-Za-z0-9_-]{1,32}$") ? tag : String.valueOf(i);   // негодный тег — номер
    }

    private void clearOpen() {
        openSince = 0;
        openRestarts = 0;
        nextRestartAt = 0;
        Vpn.setOpenDiag(0L, 0, totalRestarts);   // 0 — не в open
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
        h.removeCallbacks(tickRunnable);
        h.post(tickRunnable);
    }

    /** Минутный и граничный тик: закрыть соединения закрывшихся окон, проверить сервер. */
    private void tick() {
        CoreEngine core = Vpn.engine;
        if (!core.running()) return;
        core.sweep();
        long edge = core.nextWindowEdgeInMs();
        long next = PROBE_EVERY_MS;
        if (edge > 0 && edge < next) next = edge + 50;   // граница окна: закрываем соединения ровно в момент закрытия
        if (applied != null && applied.hasTunnel()) {
            probeServer(core);
            if (!serverUp && maybeRestartOnNextEndpoint(core)) next = PROBE_AFTER_RESTART_MS + 50;
        }
        h.postDelayed(tickRunnable, next);
    }

    private long lastProbe;

    private void probeServer(CoreEngine core) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastProbe < PROBE_EVERY_MS) return;
        lastProbe = now;
        boolean ok;
        String err = null;
        try {
            int code = core.probe(PROBE_URL, 8);   // через точку входа: достижимость сервера и выход в интернет с его стороны
            ok = code > 0;
            if (!ok) err = ProbeError.classify(null, code);
        } catch (Exception e) {
            ok = false;
            err = ProbeError.classify(e.getMessage(), 0);   // причина сбоя: код вместо текста ошибки (без адресов)
        }
        probeFails = ok ? 0 : probeFails + 1;
        boolean up = probeFails < PROBE_FAILS_TO_OPEN;
        if (!ok) Vpn.setProbeError(err);
        else Vpn.setProbeError(null);
        if (up != serverUp) {
            serverUp = up;
            core.setServerUp(up);   // fail-open: соединения идут напрямую, меры работают
            if (up) {
                clearOpen();   // вернулись: паузы перезапуска сбрасываем
                Vpn.setState("up", "");
            } else {
                openSince = now;
                openRestarts = 0;
                nextRestartAt = now + RESTART_DELAYS_MS[0];
                Vpn.setOpenDiag(openSince, openRestarts, totalRestarts);
                Vpn.setState("open", "server_unreachable");
            }
        }
        if (!serverUp) Vpn.setOpenDiag(openSince, openRestarts, totalRestarts);
    }

    /**
     * Сервер недоступен (open): по расписанию {@link #RESTART_DELAYS_MS} пересоздать ядро на следующей точке входа. Пока идёт
     * перезапуск, служба остаётся в open (соединения напрямую, меры действуют: controls и серверное время живут в ядре отдельно
     * от экземпляра Xray); «up» объявляет только успешная проба. true — перезапуск сделан (пробу ждём скоро).
     */
    private boolean maybeRestartOnNextEndpoint(CoreEngine core) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (serverUp || openSince == 0 || now < nextRestartAt || reconcilePending || applied == null) return false;
        VpnConfig cfg = applied;
        try {
            if (core.running()) core.stop();   // сначала ядро, потом tun, как в teardown
        } catch (Exception ignore) { /* итог в stopNote() */ }
        closeTun();
        endpointIndex = Math.floorMod(endpointIndex + 1, cfg.endpoints.size());
        openRestarts++;
        totalRestarts++;
        nextRestartAt = now + RESTART_DELAYS_MS[Math.min(openRestarts, RESTART_DELAYS_MS.length - 1)];
        try {
            if (!startCore(cfg)) throw new IllegalStateException("establish_null");
            core.setServerUp(false);   // остаёмся в open: «up» только после успешной пробы
            probeFails = PROBE_FAILS_TO_OPEN;
            lastProbe = now - PROBE_EVERY_MS + PROBE_AFTER_RESTART_MS;
            Vpn.setState("open", "server_unreachable");
            Vpn.setOpenDiag(openSince, openRestarts, totalRestarts);
        } catch (Exception e) {
            teardown();
            Vpn.setState("error", "restart_failed");
            clearOpen();
            reconcilePending = true;
            h.postDelayed(this::reconcile, 10_000L);   // обычный путь поднимет службу заново
            return false;
        }
        return true;
    }

    private void teardown() {
        CoreEngine core = Vpn.engine;
        try {
            if (core.running()) core.stop();   // порядок: сначала ядро, потом tun (ADR Pipidaster: гасим стек до закрытия дескриптора)
        } catch (Exception ignore) { /* итог в stopNote() */ }
        closeTun();
        applied = null;
        clearOpen();
        Vpn.setEndpoint(null);
        Vpn.setProbeError(null);
    }

    private void closeTun() {
        if (tun != null) {
            try {
                tun.close();
            } catch (Exception ignore) { /* уже закрыт */ }
            tun = null;
        }
    }
}
