/* Added for AEmulator Plus, 2026-12-08: emulated GPS for Android 1.1 - 2.2. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.stub;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.IBinder;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Guest process of the emulated GPS on the releases before libhardware's GPS module (Android 1.1 - 2.2, API 2-8), where
 * GpsLocationProvider reaches its chip through gps_get_interface() of the firmware's own libhardware_legacy.so and nothing
 * we install can stand in for that. So the position goes the other way in: this process speaks the host GPS bridge protocol
 * (/dev/aemu_gps, docs/emulated-gps.md, the same frames as native/gnsshal) and hands every fix to LocationManagerService as
 * the "gps" test provider (addTestProvider / setTestProviderLocation, there since 1.0; the caller is root, which passes the
 * ACCESS_MOCK_LOCATION check). Those releases have no isFromMockProvider() (API 18), so an app cannot tell. What this cannot
 * give 1.x / 2.x guests: a satellite list (GpsStatus) and NMEA, there is no receiver behind the provider.
 *
 * Usage: app_process -Djava.class.path=/system/framework/aemu-wifi.jar /system/bin app.aemu.stub.GpsStub
 */
public final class GpsStub {
    private static final String SOCKET = "/dev/aemu_gps";
    private static final String PROVIDER = "gps";
    private static final int OP_HELLO = 0x01, OP_STATUS = 0x02, OP_RESP = 0x7F, EV_FIX = 0x80, EV_SIGNAL = 0x81;
    private static final int ST_STARTING = 0, ST_WAITING = 1, ST_ACTIVE = 3, ST_ERROR = 4;

    private static final Object lock = new Object();
    private static double lat, lon, alt = Double.NaN;
    private static float acc = 10f, speed = -1f, bearing = -1f;
    private static boolean haveFix, signal = true, linked;
    private static volatile OutputStream out;
    private static int nextId = 1;

    private GpsStub() { }

    public static void main(String[] args) {
        try {
            run();
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.out.flush();
        }
    }

    private static IBinder service(String name) {
        try {
            return (IBinder) Refl.callStatic(Refl.cls("android.os.ServiceManager"), "checkService", name);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void run() throws Exception {
        Refl.log("gps: waiting for the location service");
        IBinder b = null;
        for (int i = 0; i < 600 && b == null; i++) {
            b = service("location");
            if (b == null) Thread.sleep(1000);
        }
        if (b == null) { Refl.log("gps: no location service, giving up"); return; }
        Object lm = Refl.callStatic(Refl.cls("android.location.ILocationManager$Stub"), "asInterface", b);
        if (lm == null) { Refl.log("gps: ILocationManager not available"); return; }
        Thread t = new Thread("aemu-gps-link") {
            public void run() { link(); }
        };
        t.setDaemon(true);
        t.start();

        boolean installed = false, enabled = false;
        int sent = 0;
        while (true) {
            Thread.sleep(1000);
            boolean have, sig, up;
            double la, lo, al; float ac, sp, be;
            synchronized (lock) { have = haveFix; sig = signal; up = linked; la = lat; lo = lon; al = alt; ac = acc; sp = speed; be = bearing; }
            try {
                if (!installed) {
                    // the stock gps provider (when the firmware has one) is replaced by the test provider of the same name
                    Refl.call(lm, "addTestProvider", PROVIDER, Boolean.FALSE, Boolean.TRUE, Boolean.FALSE, Boolean.FALSE,
                            Boolean.TRUE, Boolean.TRUE, Boolean.TRUE, Integer.valueOf(3) /* POWER_HIGH */, Integer.valueOf(1) /* ACCURACY_FINE */);
                    installed = true;
                    Refl.log("gps: test provider installed");
                }
                boolean want = up && sig && have;
                if (want != enabled) {
                    Refl.call(lm, "setTestProviderEnabled", PROVIDER, Boolean.valueOf(want));
                    enabled = want;
                }
                if (want) {
                    android.location.Location l = new android.location.Location(PROVIDER);
                    l.setLatitude(la);
                    l.setLongitude(lo);
                    if (al == al) l.setAltitude(al);
                    l.setAccuracy(ac);
                    if (sp >= 0f) l.setSpeed(sp);
                    if (be >= 0f) l.setBearing(be);
                    l.setTime(System.currentTimeMillis());
                    Refl.call(lm, "setTestProviderLocation", PROVIDER, l);
                    if (sent++ == 0) status(ST_ACTIVE, "test provider");
                } else {
                    sent = 0;
                    if (up) status(sig ? ST_WAITING : ST_WAITING, sig ? "waiting for a position" : "no signal");
                }
            } catch (Throwable e) {
                Refl.log("gps: " + e);
                status(ST_ERROR, "location service: " + e.getClass().getSimpleName());
                installed = false; enabled = false;
            }
        }
    }

    private static int lastState = -1;
    private static String lastMsg = "";

    /** u8 state, string message: not repeated */
    private static void status(int state, String msg) {
        if (state == lastState && msg.equals(lastMsg)) return;
        lastState = state; lastMsg = msg;
        byte[] m;
        try { m = msg.getBytes("UTF-8"); } catch (Exception e) { m = new byte[0]; }
        int n = Math.min(m.length, 200);
        byte[] p = new byte[3 + n];
        p[0] = (byte) state; p[1] = (byte) n; p[2] = (byte) (n >> 8);
        System.arraycopy(m, 0, p, 3, n);
        send(OP_STATUS, p);
    }

    private static synchronized void send(int op, byte[] payload) {
        OutputStream o = out;
        if (o == null) return;
        try {
            byte[] f = new byte[9 + payload.length];
            put32(f, 0, 5 + payload.length);
            f[4] = (byte) op;
            put32(f, 5, nextId++);
            System.arraycopy(payload, 0, f, 9, payload.length);
            o.write(f);
            o.flush();
        } catch (IOException e) {
            out = null;
        }
    }

    private static void put32(byte[] b, int o, int v) {
        b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); b[o + 2] = (byte) (v >> 16); b[o + 3] = (byte) (v >> 24);
    }

    private static int get32(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8) | ((b[o + 2] & 0xff) << 16) | ((b[o + 3] & 0xff) << 24);
    }

    private static double getDouble(byte[] b, int o) {
        long lo = get32(b, o) & 0xffffffffL, hi = get32(b, o + 4) & 0xffffffffL;
        return Double.longBitsToDouble((hi << 32) | lo);
    }

    /** the host link: connects, says HELLO, then reads fixes and signal changes; reconnects by itself */
    private static void link() {
        while (true) {
            LocalSocket s = null;
            try {
                s = new LocalSocket();
                s.connect(new LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.FILESYSTEM));
                out = s.getOutputStream();
                DataInputStream in = new DataInputStream(s.getInputStream());
                int helloId = nextId;
                send(OP_HELLO, new byte[] { 'G', 'P', 'S', '1', 1, (byte) Refl.SDK });
                lastState = -1;
                while (true) {
                    byte[] h = new byte[4];
                    in.readFully(h);
                    int len = get32(h, 0);
                    if (len < 5 || len > 4096) throw new IOException("bad frame");
                    byte[] f = new byte[len];
                    in.readFully(f);
                    int op = f[0] & 0xff, id = get32(f, 1), n = len - 5;
                    if (op == EV_FIX && n >= 36) {
                        double la = getDouble(f, 5), lo = getDouble(f, 13), al = getDouble(f, 21);
                        float ac = Float.intBitsToFloat(get32(f, 29)), sp = Float.intBitsToFloat(get32(f, 33)), be = Float.intBitsToFloat(get32(f, 37));
                        if (la == la && lo == lo && la >= -90 && la <= 90 && lo >= -180 && lo <= 180 && ac >= 0f) {
                            synchronized (lock) { lat = la; lon = lo; alt = al; acc = ac; speed = sp; bearing = be; haveFix = true; }
                        }
                    } else if (op == EV_SIGNAL && n >= 1) {
                        synchronized (lock) { signal = f[5] != 0; }
                    } else if (op == OP_RESP && id == helloId && n >= 4 && get32(f, 5) == 0) {
                        synchronized (lock) { linked = true; if (n >= 6) signal = f[10] != 0; }
                        status(ST_STARTING, "linked");
                    }
                }
            } catch (Throwable t) {
                // not up yet, or the host closed: try again
            } finally {
                synchronized (lock) { linked = false; }
                out = null;
                if (s != null) { try { s.close(); } catch (Throwable ignore) { } }
            }
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
        }
    }
}
