package org.ry007.vpn;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;

import org.ry007.vpn.core.CallerCheck;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/** Проверка вызывающего (только агент). Отпечаток сертификата агента закрепляется сборкой: {@code BuildConfig.AGENT_CERT_SHA256}. */
final class Callers {
    private Callers() {}

    static boolean allowed(Context c, String pkg) {
        try {
            PackageManager pm = c.getPackageManager();
            PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
            List<String> certs = new ArrayList<>();
            if (pi.signingInfo != null) {
                for (Signature s : pi.signingInfo.getApkContentsSigners()) certs.add(sha256(s.toByteArray()));
            }
            List<String> pinned = new ArrayList<>();
            for (String p : BuildConfig.AGENT_CERT_SHA256.split(",")) if (!p.trim().isEmpty()) pinned.add(p.trim());
            boolean same = pm.checkSignatures(pkg, c.getPackageName()) == PackageManager.SIGNATURE_MATCH;
            return CallerCheck.allowed(pkg, certs, Vpn.AGENT_PACKAGE, pinned, same);
        } catch (Exception e) {
            return false;
        }
    }

    private static String sha256(byte[] b) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (byte x : MessageDigest.getInstance("SHA-256").digest(b)) sb.append(String.format("%02x", x));
        return sb.toString();
    }

}
