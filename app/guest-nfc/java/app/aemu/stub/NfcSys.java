package app.aemu.stub;

import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

import java.lang.reflect.Method;

/** Hidden-API plumbing: a system Context (to start activities, send broadcasts, send PendingIntents) and the service manager. */
final class NfcSys {
    private static volatile Context ctx;
    private static boolean ctxTried;

    private NfcSys() { }

    static void addService(String name, IBinder binder) throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        sm.getMethod("addService", String.class, IBinder.class).invoke(null, name, binder);
    }

    /** Must first be called on the thread that owns the main Looper: ActivityThread builds its Handler there. */
    static synchronized Context context() {
        if (ctx != null || ctxTried) return ctx;
        ctxTried = true;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("systemMain").invoke(null);
            ctx = (Context) at.getMethod("getSystemContext").invoke(thread);
            NfcLog.i("system context ready");
        } catch (Throwable e) {
            Throwable c = e.getCause() != null ? e.getCause() : e;
            NfcLog.w("no system context; tag intents fall back to the am command", c);
        }
        return ctx;
    }

    static void broadcast(Intent intent) {
        Context c = ctx;
        if (c != null) {
            try { c.sendBroadcast(intent); return; } catch (Throwable e) { NfcLog.w("sendBroadcast failed", e); }
        }
        // no Context: the state broadcast only carries an int, `am` can send it
        StringBuilder sb = new StringBuilder("am broadcast -a ").append(intent.getAction());
        android.os.Bundle ex = intent.getExtras();
        if (ex != null) for (String k : ex.keySet()) {
            Object v = ex.get(k);
            if (v instanceof Integer) sb.append(" --ei ").append(k).append(' ').append(v);
        }
        exec(sb.toString());
    }

    static void exec(String cmd) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", cmd});
            p.getOutputStream().close();
        } catch (Throwable e) {
            NfcLog.w("exec failed: " + cmd, e);
        }
    }

    static Method method(Class<?> c, String name) {
        for (Method m : c.getMethods()) if (m.getName().equals(name)) return m;
        return null;
    }
}
