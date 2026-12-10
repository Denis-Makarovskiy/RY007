package org.ry007.agent.dpc;

import android.app.PendingIntent;
import android.app.admin.DevicePolicyManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.os.SystemClock;

import org.ry007.agent.AgentLog;
import org.ry007.agent.core.ApkOffer;
import org.ry007.agent.core.ApkUpdate;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

import javax.net.ssl.SSLException;

/**
 * Скачивание, проверка и тихая установка APK владельцем устройства (S3-RELEASE, S1F-VPN-INSTALL, ADR-008). Блокирующий:
 * только из рабочего потока. Порядок: адрес https (с перенаправлениями только на https) -> файл с подсчётом SHA-256 и
 * потолком размера -> разбор пакета (имя, версия, сертификаты подписи) -> {@link ApkUpdate#verifyFile} -> сессия
 * {@link PackageInstaller}. Файл не ставится, пока хоть одна проверка не сошлась. Результат установки приходит позже в
 * {@link ApkInstallReceiver}. Ничего из ответа сервера, кроме подписанного предложения, не используется.
 */
public final class ApkInstaller {
    public static final String ACTION = "org.ry007.agent.APK_INSTALL_RESULT";
    public static final String EXTRA_TARGET = "org.ry007.agent.target";
    public static final String EXTRA_CODE = "org.ry007.agent.version_code";
    private static final long DOWNLOAD_BUDGET_MS = 8 * 60_000L;   // у рабочего процесса WorkManager около 10 минут на всё

    private ApkInstaller() {}

    public static boolean isOwner(Context c) {
        DevicePolicyManager dpm = (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
        return dpm != null && dpm.isDeviceOwnerApp(c.getPackageName());
    }

    /** Версия установленного пакета; -1, если его нет. */
    public static long installedVersionCode(Context c, String pkg) {
        try {
            return c.getPackageManager().getPackageInfo(pkg, 0).getLongVersionCode();
        } catch (PackageManager.NameNotFoundException e) {
            return -1;
        }
    }

    /** Отпечатки (SHA-256, hex) подписантов установленного пакета; пусто, если пакета нет или подписи не читаются. */
    public static List<String> installedCerts(Context c, String pkg) {
        try {
            return certsOf(c.getPackageManager().getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES));
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return new ArrayList<>();
        }
    }

    /**
     * @param target   "vpn" или "agent" (для приёмника результата)
     * @param pins     закреплённые отпечатки цели (пусто — отладка, см. {@link ApkUpdate#verifyFile})
     * @param ownCerts подписи самого агента
     * @return null: сессия установки принята системой, результат придёт в приёмник; иначе короткий код причины
     */
    public static String install(Context c, File workDir, String target, String pkg, ApkOffer offer, List<String> pins,
                                 List<String> ownCerts) {
        if (!isOwner(c)) return "not_owner";
        if (!workDir.isDirectory() && !workDir.mkdirs()) return "no_storage";
        File apk = new File(workDir, target + ".apk");
        try {
            String[] sha = new String[1];
            String dl = download(offer.url, apk, sha);
            if (dl != null) return dl;
            PackageInfo pi = c.getPackageManager().getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNING_CERTIFICATES);
            if (pi == null) return "not_apk";
            String bad = ApkUpdate.verifyFile(pkg, offer, sha[0], pi.packageName, pi.getLongVersionCode(), certsOf(pi), pins, ownCerts);
            if (bad != null) return bad;
            return commit(c, apk, target, pkg, offer.versionCode);
        } catch (SecurityException e) {
            AgentLog.e("apk install " + target, e);
            return "security_exception";
        } catch (IOException | RuntimeException e) {
            AgentLog.e("apk install " + target, e);
            return "io";
        } finally {
            //noinspection ResultOfMethodCallIgnored
            apk.delete();
        }
    }

    private static String commit(Context c, File apk, String target, String pkg, long versionCode) throws IOException {
        PackageInstaller installer = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        p.setAppPackageName(pkg);
        p.setSize(apk.length());
        if (Build.VERSION.SDK_INT >= 31) p.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        int id = installer.createSession(p);
        boolean committed = false;
        try (PackageInstaller.Session s = installer.openSession(id)) {
            try (InputStream in = new FileInputStream(apk); OutputStream out = s.openWrite("base.apk", 0, apk.length())) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                s.fsync(out);
            }
            // Явный компонент и FLAG_MUTABLE: система дописывает в намерение статус установки.
            Intent it = new Intent(c, ApkInstallReceiver.class).setAction(ACTION).putExtra(EXTRA_TARGET, target).putExtra(EXTRA_CODE, versionCode);
            PendingIntent pend = PendingIntent.getBroadcast(c, id, it, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            s.commit(pend.getIntentSender());
            committed = true;
        } finally {
            if (!committed) {
                try {
                    installer.abandonSession(id);
                } catch (RuntimeException ignored) {
                    // сессия уже закрыта
                }
            }
        }
        return null;
    }

    /** Скачать с ручными перенаправлениями (только https). Возвращает null или код причины; SHA-256 файла — в {@code sha[0]}. */
    static String download(String url, File to, String[] sha) {
        long deadline = SystemClock.elapsedRealtime() + DOWNLOAD_BUDGET_MS;
        String cur = url;
        for (int hop = 0; hop <= ApkUpdate.MAX_REDIRECTS; hop++) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(cur).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(20_000);
                c.setReadTimeout(30_000);
                c.setRequestProperty("User-Agent", "ry007-agent");
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    cur = ApkUpdate.redirectTarget(cur, c.getHeaderField("Location"));
                    if (cur == null) return "bad_redirect";
                    continue;
                }
                if (code != 200) return "http_" + code;
                long len = c.getContentLengthLong();
                if (len > ApkUpdate.MAX_APK_BYTES) return "too_large";
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                long total = 0;
                try (InputStream in = c.getInputStream(); OutputStream out = new java.io.FileOutputStream(to)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        total += n;
                        if (total > ApkUpdate.MAX_APK_BYTES) return "too_large";
                        if (SystemClock.elapsedRealtime() > deadline) return "timeout";
                        md.update(buf, 0, n);
                        out.write(buf, 0, n);
                    }
                }
                if (total == 0 || (len >= 0 && total != len)) return "truncated";
                sha[0] = ApkUpdate.hex(md.digest());
                return null;
            } catch (SocketTimeoutException e) {
                return "timeout";
            } catch (UnknownHostException e) {
                return "dns";
            } catch (SSLException e) {
                return "tls";
            } catch (IOException | java.security.NoSuchAlgorithmException | RuntimeException e) {
                return "io";
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return "too_many_redirects";
    }

    private static List<String> certsOf(PackageInfo pi) {
        List<String> r = new ArrayList<>();
        if (pi != null && pi.signingInfo != null) {
            for (Signature s : pi.signingInfo.getApkContentsSigners()) {
                try {
                    r.add(ApkUpdate.hex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray())));
                } catch (java.security.NoSuchAlgorithmException e) {
                    return new ArrayList<>();
                }
            }
        }
        return r;
    }
}
