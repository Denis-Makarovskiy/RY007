package org.ry007.agent;

import android.util.Log;

/** Журнал на устройстве. В сообщения не кладём токены, коды привязки и тексты, пришедшие с сервера или других приложений. */
public final class AgentLog {
    private static final String TAG = "ry007";

    private AgentLog() {}

    public static void i(String m) { Log.i(TAG, m); }
    public static void w(String m) { Log.w(TAG, m); }
    public static void e(String m, Throwable t) { Log.e(TAG, m + ": " + t.getClass().getName(), t); }
}
