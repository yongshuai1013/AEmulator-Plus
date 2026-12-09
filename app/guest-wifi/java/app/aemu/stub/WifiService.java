/* Modified for AEmulator Super Plus, 2026-10-11: neighbouring networks and signal level.
 * Modified for AEmulator Plus, 2026-11-01: Android 8 - 17 (answers typed by the guest's own interface, listener based connect/save/forget). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.stub;

import android.content.Intent;
import android.net.DhcpInfo;
import android.net.wifi.WifiConfiguration;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.SystemClock;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * IWifiManager for a guest that has no wireless hardware: the one network the host configured is always in range, and
 * it is connected while Wi-Fi is switched on and the network has not been forgotten or disconnected. A secured network
 * only accepts its own passphrase.
 *
 * Transaction codes and return types are read from the guest framework's own IWifiManager at start-up, so the same
 * service serves Android 4.0 through 17; methods that are not implemented answer "false / 0 / null" in the type the guest's
 * interface declares (a long, a String, a list, a binder ... - see {@link #writeDefault}).
 */
final class WifiService extends Binder {
    static final String DESCRIPTOR = "android.net.wifi.IWifiManager";
    static final int NET_ID = 0;
    /** Private transaction that only this service answers: how the watcher tells our "wifi" from the framework's own. */
    static final int PROBE = 0x41454d55;
    static final int PROBE_ANSWER = 0x57494649;

    /** Told when the connection comes or goes (the network agent that carries it into ConnectivityService). */
    interface Listener {
        void onConnectionChanged(boolean connected);
        void onSwitched();
    }

    private static final int STATE_DISABLED = 1;
    private static final int STATE_ENABLED = 3;
    private static final int AP_STATE_DISABLED = 11;

    private volatile WifiConfig cfg;
    private final Map<Integer, String> names = new HashMap<Integer, String>();
    private final Map<String, Method> methods = new HashMap<String, Method>();
    private final Map<Integer, Boolean> addedOk = new HashMap<Integer, Boolean>();
    private int nextId = 100;
    private volatile String activeSsid;
    private volatile String activeSec = "none";
    private volatile int activeRssi;
    private volatile String activeBssid;
    private volatile int activeKbps;
    private volatile int activeFreq = 2437;
    private volatile int activeStd = 4;
    static final int DEFAULT_KBPS = 100000;

    private boolean enabled = Refl.SDK < 34;
    private boolean saved = true;
    private final java.util.LinkedHashSet<String> known = new java.util.LinkedHashSet<String>();
    private boolean down;          // disconnect() was called: stays off until reconnect / enableNetwork / connect
    private boolean connected = true;
    private String linkSsid;
    private Listener listener;
    private volatile android.net.Network currentNetwork;
    private volatile LegacyWifi legacy;
    private final Messenger messenger;
    private final Handler scanHandler;
    private final List<Object> scanCallbacks = new ArrayList<Object>();
    private final List<IBinder> scanCallbackBinders = new ArrayList<IBinder>();
    private final List<Object> stateListeners = new ArrayList<Object>();
    private final List<IBinder> stateListenerBinders = new ArrayList<IBinder>();
    private final java.util.Set<String> unhandled = new java.util.HashSet<String>();

    WifiService(WifiConfig cfg, Looper looper) throws Exception {
        this.cfg = cfg;
        this.saved = cfg.autoConnect;
        if (saved) known.add(cfg.ssid);
        this.connected = cfg.autoConnect && enabled;
        this.linkSsid = connected ? cfg.ssid : null;
        Class<?> stub = Class.forName(DESCRIPTOR + "$Stub");
        for (Field f : stub.getDeclaredFields()) {
            if (!f.getName().startsWith("TRANSACTION_")) continue;
            f.setAccessible(true);
            names.put(f.getInt(null), f.getName().substring("TRANSACTION_".length()));
        }
        for (Method m : Class.forName(DESCRIPTOR).getMethods()) {
            if (!methods.containsKey(m.getName())) methods.put(m.getName(), m);
        }
        messenger = new Messenger(new ChannelHandler(looper));
        scanHandler = new Handler(looper);
        if (Refl.SDK >= 21) {
            scanHandler.post(publishTask);
            scanHandler.postDelayed(refreshTask, REFRESH_MS);
        }
        StringBuilder all = new StringBuilder();
        for (Map.Entry<Integer, String> e : names.entrySet()) all.append(e.getKey()).append('=').append(e.getValue()).append(' ');
        Refl.log("transactions: " + all.toString().trim());
        Refl.log("IWifiManager: " + names.size() + " transactions, " + (connected ? "connected to " : "ready for ") + cfg.ssid
                + (cfg.secured ? " (" + cfg.security + ")" : " (open)"));
    }

    /** The host rewrote the settings file while the guest runs: new networks, names, passwords and signal show at once. */
    void reload(WifiConfig n) {
        WifiConfig old = cfg;
        cfg = n;
        String a = activeSsid;
        if (a != null) {
            if (a.equals(n.ssid)) adoptMain();
            else for (WifiConfig.Extra x : n.extras) if (x.ssid.equals(a)) adoptExtra(x);
        }
        boolean drop = false;
        synchronized (this) {
            if (a != null && connected) {
                boolean listed = a.equals(n.ssid);
                for (WifiConfig.Extra x : n.extras) if (x.ssid.equals(a)) listed = true;
                boolean wasListed = a.equals(old.ssid);
                for (WifiConfig.Extra x : old.extras) if (x.ssid.equals(a)) wasListed = true;
                drop = wasListed && !listed;
            }
            if (drop) { down = true; activeSsid = null; }
        }
        Refl.log("settings reloaded: " + (1 + n.extras.size()) + " network(s)" + (drop ? ", the connected one was removed" : ""));
        update();
        if (Refl.SDK >= 21 && scanHandler != null) {
            scanHandler.post(publishTask);
            scheduleScanDone();
        }
    }

    private long lastKick;

    /**
     * A Wi-Fi screen scans (it just opened or is refreshing); not tied to the state queries, which the broadcasts themselves trigger. The framework's own Wi-Fi stack, which has no radio, keeps sending
     * "disabled" and "not connected" broadcasts that such a screen follows, so ours are sent again right away (and once more a
     * moment later, in case one of those arrives after) instead of at the next periodic one.
     */
    private void kick() {
        if (Refl.SDK < 21 || scanHandler == null) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastKick < 5000) return;
        lastKick = now;
        scanHandler.post(publishTask);
        scanHandler.postDelayed(publishTask, 700);
        scanHandler.postDelayed(publishTask, 2000);
        scanHandler.postDelayed(publishTask, 4000);
    }

    private void notifyState() {
        List<Object> ls;
        synchronized (stateListeners) { ls = new ArrayList<Object>(stateListeners); }
        for (Object l : ls) Refl.call(l, "onWifiStateChanged");
    }

    void republish() {
        if (Refl.SDK >= 21 && scanHandler != null) scanHandler.post(publishTask);
    }

    void setLegacy(LegacyWifi l) {
        legacy = l;
    }

    synchronized boolean isEnabled() {
        return enabled;
    }

    synchronized void setListener(Listener l) {
        listener = l;
    }

    void setNetwork(android.net.Network n) {
        currentNetwork = n;
    }

    synchronized boolean isConnected() {
        return connected;
    }

    private final Runnable configsChanged = new Runnable() {
        @Override public void run() {
            Intent i = new Intent("android.net.wifi.CONFIGURED_NETWORKS_CHANGED");
            i.addFlags(0x10000000);
            i.putExtra("multipleChanges", true);
            Bcast.send(i);
        }
    };

    private void update() {
        LegacyWifi lg = legacy;
        if (lg != null) lg.changed();
        if (Refl.SDK >= 21 && scanHandler != null) {
            scanHandler.removeCallbacks(publishTask);
            scanHandler.postDelayed(publishTask, 600);
        }
        boolean now = enabled && saved && !down;
        Listener l = null;
        String cur = ssid();
        boolean switched = false;
        synchronized (this) {
            if (now == connected) {
                if (!now || linkSsid == null || linkSsid.equals(cur)) return;
                switched = true;
            }
            connected = now;
            linkSsid = now ? cur : null;
            l = listener;
        }
        if (Refl.SDK >= 21 && scanHandler != null) scanHandler.postDelayed(configsChanged, 300);
        if (switched) {
            Refl.log("switched to " + cur);
            if (l != null) l.onSwitched();
            return;
        }
        Refl.log(now ? "connected to " + cur : "disconnected");
        if (l != null) l.onConnectionChanged(now);
    }

    // ------------------------------------------------------------------ wifi direct feature detection

    /** True when the guest has android.hardware.wifi.direct declared (TreeFixer writes aemu-wifi-direct.xml). */
    private static boolean hasWifiDirectFeature() {
        try {
            // PackageManager.hasSystemFeature is the canonical check, but this process has no Context;
            // the permission file TreeFixer writes is a faster, dependency-free indicator.
            java.io.File f = new java.io.File("/system/etc/permissions/aemu-wifi-direct.xml");
            return f.isFile() && f.length() > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------ credentials

    private static String unquote(String s) {
        if (s == null) return null;
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) return s.substring(1, s.length() - 1);
        return s;
    }

    /** True when [c] names our network and carries its passphrase (or none, for an open network). */
    private boolean credentialsOk(WifiConfiguration c) {
        if (c == null) return false;
        String name = unquote(c.SSID);
        if (name == null || name.length() == 0) return false;
        String psk = unquote(c.preSharedKey);
        if (cfg.ssid.equals(name)) {
            boolean ok = cfg.secured ? psk != null && psk.equals(cfg.psk) : psk == null || psk.length() == 0;
            if (ok) adoptMain();
            return ok;
        }
        for (WifiConfig.Extra x : cfg.extras) {
            if (!x.ssid.equals(name)) continue;
            boolean ok = x.secured() ? psk != null && psk.equals(x.psk) : psk == null || psk.length() == 0;
            if (ok) adoptExtra(x);
            return ok;
        }
        // any other name is a network the user typed in: the host's connection is presented under it
        remember(name);
        activeSsid = name;
        activeSec = psk != null && psk.length() >= 8 ? "wpa2" : "none";
        activeRssi = cfg.rssi;
        activeBssid = cfg.bssid;
        activeKbps = 0;
        activeFreq = 2437;
        activeStd = WifiConfig.standardCode("auto", "24");
        return true;
    }

    private void remember(String name) {
        synchronized (known) { known.add(name); }
    }

    private String ssidForId(int id) {
        if (id == NET_ID) return cfg.ssid;
        if (id > NET_ID && id <= cfg.extras.size()) return cfg.extras.get(id - 1).ssid;
        return null;
    }

    private boolean knownId(int id) {
        String n = ssidForId(id);
        if (n == null) return false;
        synchronized (known) { return known.contains(n); }
    }

    private void joinId(int id) {
        if (id == NET_ID) adoptMain();
        else if (id > NET_ID && id <= cfg.extras.size()) adoptExtra(cfg.extras.get(id - 1));
    }

    private void forgetId(int id) {
        String n = ssidForId(id);
        if (n == null) return;
        synchronized (known) { known.remove(n); }
        if (n.equals(ssid())) { saved = false; update(); }
    }

    private void adoptMain() {
        WifiConfig c = cfg;
        remember(c.ssid);
        activeSsid = c.ssid; activeSec = c.security; activeRssi = c.rssi; activeBssid = c.bssid; activeKbps = c.speedKbps;
        activeFreq = c.frequency; activeStd = WifiConfig.standardCode(c.standard, c.band);
    }

    private void adoptExtra(WifiConfig.Extra x) {
        remember(x.ssid);
        activeSsid = x.ssid; activeSec = x.security; activeRssi = x.rssi; activeBssid = x.bssid; activeKbps = x.speedKbps;
        activeFreq = WifiConfig.connFreq(x.band); activeStd = WifiConfig.standardCode(x.standard, x.band);
    }

    int frequency() {
        return activeSsid != null ? activeFreq : cfg.frequency;
    }

    int wifiStd() {
        return activeSsid != null ? activeStd : WifiConfig.standardCode(cfg.standard, cfg.band);
    }

    private String ssid() {
        String a = activeSsid;
        return a != null ? a : cfg.ssid;
    }

    /** Speed limit of the network in use, kbit/s; 0 = none. */
    int limitKbps() {
        WifiConfig c = cfg;
        String a = activeSsid;
        if (a == null) return c.speedKbps;
        if (a.equals(c.ssid)) return c.speedKbps;
        for (WifiConfig.Extra x : c.extras) if (x.ssid.equals(a)) return x.speedKbps;
        return activeKbps;
    }

    int bandwidthKbps() {
        int k = limitKbps();
        return k > 0 ? k : DEFAULT_KBPS;
    }

    int rssi() {
        return activeSsid != null ? activeRssi : cfg.rssi;
    }

    String bssid() {
        String b = activeBssid;
        return activeSsid != null && b != null ? b : cfg.bssid;
    }

    private String security() {
        return activeSsid != null ? activeSec : cfg.security;
    }

    private static WifiConfiguration readConfig(Parcel data) {
        if (data.dataAvail() < 4 || data.readInt() == 0) return null;
        // CREATOR is hidden in the public SDK; the field is there at run time
        try {
            @SuppressWarnings("unchecked") android.os.Parcelable.Creator<WifiConfiguration> c =
                (android.os.Parcelable.Creator<WifiConfiguration>) WifiConfiguration.class.getField("CREATOR").get(null);
            return c.createFromParcel(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ objects handed to apps

    private Object wifiSsid() {
        return wifiSsid(ssid());
    }

    private static Object wifiSsid(String name) {
        Class<?> c = Refl.cls("android.net.wifi.WifiSsid");
        byte[] raw;
        try {
            raw = name.getBytes("UTF-8");
        } catch (Throwable t) {
            raw = name.getBytes();
        }
        try {
            Object s = Refl.callStatic(c, "createFromHex", Refl.hex(raw));
            if (s != null) return s;
        } catch (Throwable ignored) { }
        Object s = Refl.callStatic(c, "createFromAsciiEncoded", name);
        // 12+: the factories are named after what they take
        if (s == null) s = Refl.callStatic(c, "fromBytes", raw);
        if (s == null) s = Refl.callStatic(c, "createFromByteArray", raw);
        if (s == null) s = Refl.callStatic(c, "fromUtf8Text", name);
        return s;
    }

    private String activeOrCfgSsid() {
        return activeSsid != null ? activeSsid : cfg.ssid;
    }

    private static int securityType(String sec) {
        String u = sec == null ? "" : sec.toUpperCase();
        if (u.contains("SAE") || u.contains("WPA3")) return 4;
        if (u.contains("WEP")) return 1;
        if (u.contains("OPEN") || u.length() == 0 || u.equals("NONE")) return 0;
        return 2;
    }

    Object wifiInfo() {
        Object wi = Refl.newNoArg("android.net.wifi.WifiInfo");
        if (wi == null || !isConnected()) return wi;
        // before 4.2 the name is a plain String, from 4.2 a WifiSsid
        Object ssid = wifiSsid();
        Refl.call(wi, "setSSID", ssid != null ? ssid : ssid());
        Refl.call(wi, "setBSSID", bssid());
        Refl.call(wi, "setMacAddress", cfg.mac);
        Refl.call(wi, "setNetworkId", Integer.valueOf(activeId()));
        Refl.call(wi, "setIsPrimary", Boolean.TRUE);
        Refl.call(wi, "setNetworkKey", "\"" + activeOrCfgSsid() + "\"-" + security());
        Refl.call(wi, "setCurrentSecurityType", Integer.valueOf(securityType(security())));
        Refl.call(wi, "setRssi", Integer.valueOf(rssi()));
        int cap = limitKbps();
        Refl.call(wi, "setLinkSpeed", Integer.valueOf(cap > 0 ? Math.max(1, cap / 1000) : cfg.speed));
        Refl.call(wi, "setFrequency", Integer.valueOf(frequency()));
        if (Refl.SDK >= 30) Refl.call(wi, "setWifiStandard", Integer.valueOf(wifiStd()));
        Refl.call(wi, "setMeteredHint", Boolean.FALSE);
        try {
            Refl.call(wi, "setInetAddress", InetAddress.getByName(cfg.ip));
        } catch (Throwable ignored) { }
        try {
            Class<?> ss = Class.forName("android.net.wifi.SupplicantState");
            Object completed = ss.getField("COMPLETED").get(null);
            Refl.call(wi, "setSupplicantState", completed);
        } catch (Throwable ignored) { }
        return wi;
    }

    private static void addScans(List<Parcelable> list, String name, String base, String security, int rssi, String band, String standard) {
        for (int f : WifiConfig.freqs(band)) {
            Object o = scanResult(name, WifiConfig.bssidAt(band, f, base), WifiConfig.caps(security), rssi, f,
                    WifiConfig.standardCode(standard, f >= 5925 ? "6" : f >= 5000 ? "5" : "24"));
            if (o instanceof Parcelable) list.add((Parcelable) o);
        }
    }

    /** The network the user typed in (neither the configured one nor a listed one), once joined: it is in range too. */
    private boolean joinedFreeForm() {
        String a = activeSsid;
        if (a == null || a.equals(cfg.ssid)) return false;
        for (WifiConfig.Extra x : cfg.extras) if (x.ssid.equals(a)) return false;
        return true;
    }

    /** One entry of the scan list. */
    private static Object scanResult(String name, String bssid, String caps, int rssi, int frequency, int standard) {
        Class<?> ssidClass = Refl.cls("android.net.wifi.WifiSsid");
        Object ssid = wifiSsid(name);
        Object r = null;
        if (ssidClass != null) {
            r = Refl.create("android.net.wifi.ScanResult",
                    new Class<?>[] { ssidClass, String.class, String.class, int.class, int.class, long.class },
                    ssid, bssid, caps, Integer.valueOf(rssi),
                    Integer.valueOf(frequency), Long.valueOf(SystemClock.elapsedRealtime() * 1000L));
        } else {
            // before 4.2: ScanResult(String ssid, String bssid, String caps, int level, int frequency)
            r = Refl.create("android.net.wifi.ScanResult",
                    new Class<?>[] { String.class, String.class, String.class, int.class, int.class },
                    name, bssid, caps, Integer.valueOf(rssi), Integer.valueOf(frequency));
        }
        if (r == null && ssidClass != null) {
            // newer frameworks: a longer constructor that starts with the same six parameters
            Class<?> sr = Refl.cls("android.net.wifi.ScanResult");
            if (sr != null) {
                for (java.lang.reflect.Constructor<?> k : sr.getDeclaredConstructors()) {
                    Class<?>[] p = k.getParameterTypes();
                    if (p.length < 6 || p[0] != ssidClass || p[1] != String.class || p[2] != String.class) continue;
                    Object[] a = new Object[p.length];
                    for (int i = 0; i < p.length; i++) a[i] = Refl.defaultFor(p[i]);
                    a[0] = ssid; a[1] = bssid; a[2] = caps;
                    a[3] = Integer.valueOf(rssi); a[4] = Integer.valueOf(frequency);
                    a[5] = Long.valueOf(SystemClock.elapsedRealtime() * 1000L);
                    try {
                        k.setAccessible(true);
                        r = k.newInstance(a);
                        break;
                    } catch (Throwable t) {
                        Refl.log("ScanResult constructor: " + t);
                    }
                }
            }
        }
        if (r == null) {
            // Android 12+: the (WifiSsid, String, String, int, int, long) constructor is gone and the long one starts
            // (WifiSsid, String, long, ...). The plain constructor still exists; the public fields are filled in below.
            r = Refl.newNoArg("android.net.wifi.ScanResult");
        }
        if (r == null) return null;
        Refl.setField(r, "SSID", name);
        Refl.setField(r, "BSSID", bssid);
        Refl.setField(r, "capabilities", caps);
        Refl.setField(r, "level", Integer.valueOf(rssi));
        Refl.setField(r, "frequency", Integer.valueOf(frequency));
        if (Refl.SDK >= 30) Refl.setField(r, "wifiStandard", Integer.valueOf(standard));
        Refl.setField(r, "timestamp", Long.valueOf(SystemClock.elapsedRealtime() * 1000L));
        if (ssid != null) Refl.setField(r, "wifiSsid", ssid);
        return r;
    }

    private int activeId() {
        String a = activeSsid;
        if (a == null || a.equals(cfg.ssid)) return NET_ID;
        int i = 1;
        for (WifiConfig.Extra x : cfg.extras) {
            if (x.ssid.equals(a)) return i;
            i++;
        }
        return NET_ID;
    }

    private int idOf(String name) {
        if (name.equals(cfg.ssid)) return NET_ID;
        int i = 1;
        for (WifiConfig.Extra x : cfg.extras) {
            if (x.ssid.equals(name)) return i;
            i++;
        }
        return activeId();
    }

    private String securityOf(String name) {
        if (name.equals(cfg.ssid)) return cfg.security;
        for (WifiConfig.Extra x : cfg.extras) if (x.ssid.equals(name)) return x.security;
        return security();
    }

    private WifiConfiguration savedConfig(String name) {
        WifiConfiguration c = new WifiConfiguration();
        c.SSID = "\"" + name + "\"";
        c.networkId = idOf(name);
        c.status = isConnected() && name.equals(ssid()) ? WifiConfiguration.Status.CURRENT : WifiConfiguration.Status.ENABLED;
        String sec = securityOf(name);
        if ("wpa3".equals(sec)) {
            c.allowedKeyManagement.set(8); // KeyMgmt.SAE, not in the older SDKs
            c.allowedProtocols.set(WifiConfiguration.Protocol.RSN);
            c.allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.CCMP);
            c.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.CCMP);
        } else if ("wpa".equals(sec)) {
            c.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
            c.allowedProtocols.set(WifiConfiguration.Protocol.WPA);
            c.allowedProtocols.set(WifiConfiguration.Protocol.RSN);
            c.allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.TKIP);
            c.allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.CCMP);
            c.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.TKIP);
            c.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.CCMP);
        } else if ("wpa2".equals(sec)) {
            c.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
            c.allowedProtocols.set(WifiConfiguration.Protocol.RSN);
            c.allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.CCMP);
            c.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.CCMP);
        } else {
            c.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
        }
        return c;
    }

    private DhcpInfo dhcpInfo() {
        DhcpInfo d = new DhcpInfo();
        d.ipAddress = WifiConfig.ipInt(cfg.ip);
        d.gateway = WifiConfig.ipInt(cfg.gateway);
        d.netmask = WifiConfig.netmaskInt(cfg.prefix);
        d.dns1 = WifiConfig.ipInt(cfg.dns1);
        d.dns2 = WifiConfig.ipInt(cfg.dns2);
        d.serverAddress = WifiConfig.ipInt(cfg.gateway);
        d.leaseDuration = 86400;
        return d;
    }

    // ------------------------------------------------------------------ transport

    /** A list result: 4.4 returns List<T>, newer frameworks ParceledListSlice<T>, whatever the guest's interface says. */
    private void writeList(String method, List<? extends Parcelable> list, Parcel reply) {
        Method m = methods.get(method);
        boolean slice = m != null && m.getReturnType().getName().endsWith("ParceledListSlice");
        if (!slice) {
            reply.writeTypedList(list);
            return;
        }
        Object s = Refl.create(m.getReturnType().getName(), new Class<?>[] { List.class }, list);
        if (s instanceof Parcelable) {
            reply.writeInt(1);
            ((Parcelable) s).writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
        } else {
            reply.writeInt(0);
        }
    }

    /** An empty answer in the type the guest's interface declares: a slice or list with no items, an empty map. */
    private void writeEmpty(String name, Parcel reply) {
        Method m = methods.get(name);
        Class<?> t = m == null ? List.class : m.getReturnType();
        if (t.getName().endsWith("ParceledListSlice")) writeList(name, new ArrayList<Parcelable>(), reply);
        else if (Map.class.isAssignableFrom(t)) reply.writeInt(0);
        else reply.writeTypedList(new ArrayList<Parcelable>());
    }

    private void writeDefaultBool(String name, Parcel reply) {
        Method m = methods.get(name);
        if (m == null || m.getReturnType() != void.class) reply.writeInt(0);
    }

    private static void writeParcelable(Parcel reply, Parcelable p) {
        if (p == null) {
            reply.writeInt(0);
        } else {
            reply.writeInt(1);
            p.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
        }
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws android.os.RemoteException {
        if (code == INTERFACE_TRANSACTION) {
            if (reply != null) reply.writeString(DESCRIPTOR);
            return true;
        }
        if (code == PROBE) {
            if (reply != null) reply.writeInt(PROBE_ANSWER);
            return true;
        }
        String name = names.get(Integer.valueOf(code));
        if (name == null) return super.onTransact(code, data, reply, flags);
        try {
            data.enforceInterface(DESCRIPTOR);
            handle(name, data, reply);
        } catch (Throwable t) {
            Refl.log(name + " failed: " + t);
            if (reply != null) {
                reply.setDataSize(0);
                reply.setDataPosition(0);
                reply.writeNoException();
                reply.writeInt(0);
            }
        }
        return true;
    }

    /**
     * 21+: nothing sends the Wi-Fi state broadcasts any more (the framework's own state machine does, and it has no radio
     * here). Settings and the setup wizard follow them, so a reconnect that only moves the NetworkAgent is never "seen".
     */
    private final Runnable publishTask = new Runnable() {
        @Override public void run() {
            try {
                boolean en, con;
                synchronized (WifiService.this) { en = enabled; con = connected; }
                Intent ws = new Intent("android.net.wifi.WIFI_STATE_CHANGED");
                ws.addFlags(0x10000000);
                ws.putExtra("wifi_state", en ? 3 : 1);
                ws.putExtra("previous_wifi_state", en ? 3 : 1);
                Bcast.send(ws, true);

                Object ss = enumConst("android.net.wifi.SupplicantState", con ? "COMPLETED" : en ? "DISCONNECTED" : "INACTIVE");
                if (ss instanceof Parcelable) {
                    Intent si = new Intent("android.net.wifi.supplicant.STATE_CHANGE");
                    si.addFlags(0x10000000);
                    si.putExtra("newState", (Parcelable) ss);
                    Bcast.send(si, true);
                }

                Intent ns = new Intent("android.net.wifi.STATE_CHANGE");
                ns.addFlags(0x10000000);
                Object ni = Refl.create("android.net.NetworkInfo", new Class<?>[] { int.class, int.class, String.class, String.class },
                        Integer.valueOf(1), Integer.valueOf(0), "WIFI", "");
                if (ni != null) {
                    Refl.call(ni, "setDetailedState", enumConst("android.net.NetworkInfo$DetailedState", con ? "CONNECTED" : "DISCONNECTED"),
                            null, con ? bssid() : null);
                    Refl.call(ni, "setIsAvailable", Boolean.valueOf(en));
                    if (ni instanceof Parcelable) ns.putExtra("networkInfo", (Parcelable) ni);
                }
                if (con) {
                    ns.putExtra("bssid", bssid());
                    Object wi = wifiInfo();
                    if (wi instanceof Parcelable) ns.putExtra("wifiInfo", (Parcelable) wi);
                }
                Bcast.send(ns, true);
                if (con) {
                    Intent rs = new Intent("android.net.wifi.RSSI_CHANGED");
                    rs.addFlags(0x10000000);
                    rs.putExtra("newRssi", rssi());
                    Bcast.send(rs);
                }
                Refl.log("state broadcasts: enabled=" + en + " connected=" + con);
            } catch (Throwable t) {
                Refl.log("state broadcasts failed: " + t);
            }
        }
    };

    /** How often the state is published again on its own (21+), so a guest that refreshes its picture periodically never sees the link drift to "disconnected". */
    private static final long REFRESH_MS = 10000;

    /**
     * One self-rescheduling task, separate from [publishTask] (which is also posted on its own after every reconnect and scan):
     * re-posting publishTask from itself would start one more endless chain for each of those posts.
     */
    private final Runnable refreshTask = new Runnable() {
        @Override public void run() {
            publishTask.run();
            if (scanHandler != null) scanHandler.postDelayed(this, REFRESH_MS);
        }
    };

    private static Object enumConst(String cls, String name) {
        try {
            return Class.forName(cls).getField(name).get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    static int signalLevel(int rssi) {
        if (rssi <= -100) return 0;
        if (rssi >= -55) return 4;
        return (int) ((float) (rssi + 100) * 4f / 45f);
    }

    /** startScan() finished: tell the guest that results are ready (broadcast and, on 11+, the registered callbacks). */
    private void scheduleScanDone() {
        scanHandler.postDelayed(new Runnable() {
            @Override public void run() {
                Intent i = new Intent("android.net.wifi.SCAN_RESULTS");
                i.putExtra("resultsUpdated", true);
                i.addFlags(0x10000000); // FLAG_RECEIVER_FOREGROUND
                Bcast.send(i);
                List<Object> cbs;
                synchronized (scanCallbacks) { cbs = new ArrayList<Object>(scanCallbacks); }
                for (Object c : cbs) Refl.call(c, "onScanResultsAvailable");
            }
        }, 400);
    }

    private synchronized void handle(String name, Parcel data, Parcel reply) {
        if (reply == null) return; // one-way call: nothing to answer
        reply.writeNoException();
        if (name.startsWith("addOrUpdateNetwork") || name.startsWith("addNetwork") || name.equals("enableNetwork")
                || name.equals("disableNetwork") || name.equals("removeNetwork") || name.equals("disconnect")
                || name.equals("reconnect") || name.equals("reassociate") || name.equals("connect")
                || name.equals("save") || name.equals("forget") || name.equals("setWifiEnabled")
                || name.toLowerCase().contains("suggestion")
                || name.toLowerCase().contains("networkrequest")) {
            Refl.log("call: " + name);
        }
        if (name.equals("startScan")) kick();
        if (name.equals("getWifiEnabledState")) {
            reply.writeInt(enabled ? STATE_ENABLED : STATE_DISABLED);
        } else if (name.equals("getWifiApEnabledState")) {
            reply.writeInt(AP_STATE_DISABLED);
        } else if (name.equals("setWifiEnabled")) {
            // 4.4: (boolean), 6.0+: (String callingPackage, boolean)
            if (data.dataAvail() > 4) data.readString();
            enabled = data.readInt() != 0;
            update();
            notifyState();
            reply.writeInt(1);
        } else if (name.equals("getConnectionInfo")) {
            Object wi = wifiInfo();
            writeParcelable(reply, wi instanceof Parcelable ? (Parcelable) wi : null);
        } else if (name.equals("getScanResults")) {
            List<Parcelable> list = new ArrayList<Parcelable>();
            if (enabled) addScans(list, cfg.ssid, cfg.base, cfg.security, cfg.rssi, cfg.band, cfg.standard);
            if (enabled) for (WifiConfig.Extra x : cfg.extras) addScans(list, x.ssid, x.base, x.security, x.rssi, x.band, x.standard);
            if (enabled && joinedFreeForm()) addScans(list, ssid(), bssid(), security(), rssi(), "24", "auto");
            writeList("getScanResults", list, reply);
        } else if (name.equals("getConfiguredNetworks") || name.equals("getPrivilegedConfiguredNetworks")) {
            List<Parcelable> list = new ArrayList<Parcelable>();
            List<String> names;
            synchronized (known) { names = new ArrayList<String>(known); }
            for (String n : names) list.add(savedConfig(n));
            writeList(name, list, reply);
        } else if (name.equals("getDhcpInfo")) {
            writeParcelable(reply, dhcpInfo());
        } else if (name.equals("addOrUpdateNetwork")) {
            WifiConfiguration c = readConfig(data);
            boolean ok = credentialsOk(c);
            Refl.log("addOrUpdateNetwork: ssid=" + (c == null ? "null" : c.SSID) + " psk=" + (c != null && c.preSharedKey != null) + " -> " + (ok ? "accepted" : "rejected (expected " + cfg.ssid + ")"));
            int id = ok ? activeId() : nextId++;
            addedOk.put(Integer.valueOf(id), Boolean.valueOf(ok));
            reply.writeInt(id);
        } else if (name.equals("enableNetwork")) {
            int id = data.readInt();
            boolean ok = knownId(id) || Boolean.TRUE.equals(addedOk.get(Integer.valueOf(id)));
            if (ok) { joinId(id); saved = true; down = false; update(); }
            reply.writeInt(1);
        } else if (name.equals("removeNetwork")) {
            int id = data.readInt();
            forgetId(id);
            addedOk.remove(Integer.valueOf(id));
            reply.writeInt(1);
        } else if (name.equals("disableNetwork")) {
            int id = data.readInt();
            if (id == activeId()) { down = true; update(); }
            reply.writeInt(1);
        } else if (name.equals("disconnect")) {
            down = true;
            update();
            reply.writeInt(1);
        } else if (name.equals("reconnect") || name.equals("reassociate")) {
            down = false;
            update();
            reply.writeInt(1);
        } else if (name.equals("pingSupplicant") || name.equals("saveConfiguration") || name.equals("isScanAlwaysAvailable")
                || name.equals("acquireWifiLock")) {
            reply.writeInt(1);
        } else if (name.equals("getPasspointConfigurations") || name.equals("getMatchingWifiConfig")
                || name.equals("getMatchingOsuProviders") || name.equals("getAllowedDevices")
                || name.equals("getHotspotClients")
                || name.equals("getWifiConfigForMatchedNetworkSuggestionsSharedWithUser")) {
            // no Passpoint profiles, OSU providers or hotspot clients here. 8.1 Settings walks getPasspointConfigurations()
            // without a null check, so these must be real empty collections, not null.
            writeEmpty(name, reply);
        } else if (name.equals("getSupportedFeatures")) {
            // WIFI_FEATURE_INFRA (0x1) always; WIFI_FEATURE_P2P (0x8) when android.hardware.wifi.direct is declared
            // in the guest (the feature is added by TreeFixer for Samsung / Huawei / api 34+ firmware whose WiFi Display
            // or WifiEnhanceService requires it). Without the P2P bit the wifip2p service may refuse to initialise.
            long features = 0x1L; // WIFI_FEATURE_INFRA
            if (hasWifiDirectFeature()) features |= 0x8L; // WIFI_FEATURE_P2P
            Method fm = methods.get(name);
            if (fm != null && fm.getReturnType() == long.class) reply.writeLong(features); else reply.writeInt((int) features);
        } else if (name.equals("reportActivityInfo")) {
            writeParcelable(reply, null); // no controller energy counters to report
        } else if (name.equals("requestActivityInfo")) {
            // the ResultReceiver gets an empty bundle: the caller treats it as "no data"
            try {
                if (data.readInt() != 0) {
                    android.os.ResultReceiver rr = android.os.ResultReceiver.CREATOR.createFromParcel(data);
                    rr.send(0, new android.os.Bundle());
                }
            } catch (Throwable t) {
                Refl.log("requestActivityInfo: " + t);
            }
        } else if (name.equals("stopSoftAp") || name.equals("stopLocalOnlyHotspot") || name.equals("enableAggressiveHandover")) {
            reply.writeInt(1);
        } else if (name.equals("startSoftAp") || name.equals("setWifiApEnabled")) {
            writeDefaultBool(name, reply); // there is no AP mode
        } else if (name.equals("getFactoryMacAddresses")) {
            reply.writeStringArray(new String[] { cfg.mac });
        } else if (name.equals("calculateSignalLevel")) {
            int r = data.readInt();
            reply.writeInt(r <= -100 ? 0 : r >= -55 ? 4 : (int) ((r + 100) * 4f / 45f));
        } else if (name.equals("getVerboseLoggingLevel") || name.equals("getAggressiveHandover")) {
            reply.writeInt(0);
        } else if (name.equals("getCurrentNetwork")) {
            writeParcelable(reply, connected ? currentNetwork : null);
        } else if (name.equals("addWifiStateChangedListener") || name.equals("removeWifiStateChangedListener")) {
            IBinder b = data.readStrongBinder();
            if (b != null) {
                if (name.startsWith("add")) {
                    try {
                        Class<?> cb = Class.forName("android.net.wifi.IWifiStateChangedListener$Stub");
                        Object o = cb.getMethod("asInterface", IBinder.class).invoke(null, b);
                        synchronized (stateListeners) { stateListenerBinders.add(b); stateListeners.add(o); }
                        final Object fresh = o;
                        if (scanHandler != null) {
                            Runnable tell = new Runnable() { @Override public void run() { Refl.call(fresh, "onWifiStateChanged"); } };
                            scanHandler.postDelayed(tell, 200);
                            scanHandler.postDelayed(tell, 1500);
                        }
                        Refl.log("addWifiStateChangedListener: " + stateListeners.size() + " listener(s)");
                    } catch (Throwable t) {
                        Refl.log("addWifiStateChangedListener: " + t);
                    }
                } else {
                    synchronized (stateListeners) {
                        int i = stateListenerBinders.indexOf(b);
                        if (i >= 0) { stateListenerBinders.remove(i); stateListeners.remove(i); }
                    }
                }
            }
        } else if (name.equals("registerScanResultsCallback") || name.equals("unregisterScanResultsCallback")) {
            // 11+: the guest's WifiManager waits for onScanResultsAvailable() after startScan()
            IBinder b = data.readStrongBinder();
            if (b != null) {
                if (name.startsWith("register")) {
                    try {
                        Class<?> cb = Class.forName("android.net.wifi.IScanResultsCallback$Stub");
                        Object o = cb.getMethod("asInterface", IBinder.class).invoke(null, b);
                        synchronized (scanCallbacks) { scanCallbackBinders.add(b); scanCallbacks.add(o); }
                        Refl.log("registerScanResultsCallback: " + scanCallbacks.size() + " listener(s)");
                        if (enabled) scheduleScanDone();
                    } catch (Throwable t) {
                        Refl.log("registerScanResultsCallback: " + t);
                    }
                } else {
                    synchronized (scanCallbacks) {
                        int i = scanCallbackBinders.indexOf(b);
                        if (i >= 0) { scanCallbackBinders.remove(i); scanCallbacks.remove(i); }
                    }
                }
            }
        } else if (name.equals("startScan")) {
            scheduleScanDone();
            LegacyWifi lg = legacy;
            if (lg != null) lg.scanDone();
            Method sm = methods.get(name);
            if (sm != null && sm.getReturnType() == boolean.class) reply.writeInt(1); // 10+: boolean startScan(...)
        } else if (name.toLowerCase().contains("messenger")) {
            // 4.0 hands WifiManager the state machine's messenger (getWifiStateMachineMessenger), 4.1+ the service's
            writeParcelable(reply, messenger);
        } else if ((name.equals("connect") || name.equals("save") || name.equals("forget")) && listenerCall(name, data)) {
            // answered through the caller's IActionListener (10+)
        } else {
            if (unhandled.add(name)) Refl.log("not implemented, answering 0/null: " + name);
            writeDefault(name, reply);
        }
    }

    /**
     * The answer of a method this service does not implement, in the type the guest's own interface returns: a boolean or an int
     * is 0, a long is 0L, a String, an array, a list or a parcelable is null, a binder is null. Writing one int for everything (as
     * before) shifts the reader of a long and makes a null binder unreadable: 8+ asks for getSupportedFeatures() (a long) and
     * many callbacks registrations first thing.
     */
    private void writeDefault(String name, Parcel reply) {
        Method m = methods.get(name);
        Class<?> t = m == null ? int.class : m.getReturnType();
        if (t == void.class) return;
        if (t == long.class) reply.writeLong(0L);
        else if (t == float.class) reply.writeFloat(0f);
        else if (t == double.class) reply.writeDouble(0d);
        else if (t == boolean.class || t == int.class || t == short.class || t == byte.class || t == char.class) reply.writeInt(0);
        else if (t == String.class) reply.writeString(null);
        else if (t == CharSequence.class) reply.writeInt(0);
        else if (t.isArray()) reply.writeInt(-1);
        else if (t.getName().endsWith("ParceledListSlice")) writeList(name, new ArrayList<Parcelable>(), reply);
        else if (List.class.isAssignableFrom(t)) reply.writeInt(-1);
        else if (IBinder.class.isAssignableFrom(t) || IInterface.class.isAssignableFrom(t)) reply.writeStrongBinder(null);
        else reply.writeInt(0); // a nullable parcelable (or anything else the old way)
    }

    /**
     * Android 10+ (and 8 with the same generated names): connect / save / forget do not use the messenger channel but take
     * an IActionListener. The parameters are read in the order the guest's interface declares them (a WifiConfiguration, the
     * network id, a binder token, the listener, a callback id: it differs between 10, 11 and 12+).
     * Returns false when the method has no listener parameter (the messenger channel of 4.x - 9 is used then).
     */
    private boolean listenerCall(String name, Parcel data) {
        Method m = methods.get(name);
        Class<?> al = Refl.cls("android.net.wifi.IActionListener");
        if (m == null || al == null) return false;
        Class<?>[] pt = m.getParameterTypes();
        boolean has = false;
        for (Class<?> p : pt) if (p == al) has = true;
        if (!has) return false;
        WifiConfiguration c = null;
        int netId = -1;
        boolean haveId = false;
        Object listener = null;
        for (Class<?> p : pt) {
            if (p == WifiConfiguration.class) c = readConfig(data);
            else if (p == int.class) { int v = data.readInt(); if (!haveId) { netId = v; haveId = true; } }
            else if (p == boolean.class) data.readInt();
            else if (p == String.class) data.readString();
            else if (p == IBinder.class) data.readStrongBinder();
            else if (p == al) {
                IBinder b = data.readStrongBinder();
                try {
                    Class<?> stub = Class.forName(al.getName() + "$Stub");
                    listener = b == null ? null : stub.getMethod("asInterface", IBinder.class).invoke(null, b);
                } catch (Throwable t) {
                    Refl.log("IActionListener: " + t);
                }
            } else break;
        }
        Refl.log(name + ": config=" + (c == null ? "null" : c.SSID) + " netId=" + netId + " listener=" + (listener != null));
        boolean ok;
        if (name.equals("forget")) {
            forgetId(netId);
            ok = true;
        } else {
            if (c != null) ok = credentialsOk(c);
            else ok = knownId(netId) || Boolean.TRUE.equals(addedOk.get(Integer.valueOf(netId)));
            if (ok) {
                if (c == null) joinId(netId);
                saved = true;
                if (name.equals("connect")) down = false;
                update();
            }
        }
        if (listener != null) {
            Refl.log(name + ": " + (ok ? "onSuccess" : "onFailure"));
            if (ok) Refl.call(listener, "onSuccess");
            else Refl.call(listener, "onFailure", Integer.valueOf(0));
        }
        return true;
    }

    // ------------------------------------------------------------------ the AsyncChannel WifiManager.connect()/save()/forget() use

    private final class ChannelHandler extends Handler {
        private final int fullConnection;
        private final int fullyConnected;
        private final int connectNetwork;
        private final int saveNetwork;
        private final int forgetNetwork;
        private final Class<?> mgr = Refl.cls("android.net.wifi.WifiManager");
        private final Class<?> sm = Refl.cls("android.net.wifi.WifiStateMachine");

        /** First constant that exists under any of [names] in WifiManager or WifiStateMachine (names differ between 4.0 and 4.1+). */
        private int konst(int fallback, String... names) {
            for (String n : names) {
                for (Class<?> c : new Class<?>[] { mgr, sm }) {
                    if (c == null) continue;
                    int v = Refl.intConst(c, n, Integer.MIN_VALUE);
                    if (v != Integer.MIN_VALUE) return v;
                }
            }
            return fallback;
        }

        ChannelHandler(Looper looper) {
            super(looper);
            Class<?> ac = Refl.cls("com.android.internal.util.AsyncChannel");
            fullConnection = Refl.intConst(ac, "CMD_CHANNEL_FULL_CONNECTION", -1);
            fullyConnected = Refl.intConst(ac, "CMD_CHANNEL_FULLY_CONNECTED", -1);
            connectNetwork = konst(-1, "CONNECT_NETWORK", "CMD_CONNECT_NETWORK");
            saveNetwork = konst(-1, "SAVE_NETWORK", "CMD_SAVE_NETWORK");
            forgetNetwork = konst(-1, "FORGET_NETWORK", "CMD_FORGET_NETWORK");
            Refl.log("channel codes: connect=" + connectNetwork + " save=" + saveNetwork + " forget=" + forgetNetwork
                    + " full=" + fullConnection);
        }

        private void answer(Message in, int what, int arg1) {
            if (in.replyTo == null || what < 0) return;
            Message m = Message.obtain();
            m.what = what;
            m.arg1 = arg1;
            m.arg2 = in.arg2; // the key of the caller's ActionListener
            try {
                in.replyTo.send(m);
            } catch (Throwable t) {
                Refl.log("reply: " + t);
            }
        }

        @Override
        public void handleMessage(Message msg) {
            synchronized (WifiService.this) {
                handleLocked(msg);
            }
        }

        private void handleLocked(Message msg) {
            if (msg.what == fullConnection) {
                answer(msg, fullyConnected, 0);
                return;
            }
            boolean connect = msg.what == connectNetwork;
            boolean save = msg.what == saveNetwork;
            boolean forget = msg.what == forgetNetwork;
            if (!connect && !save && !forget) { Refl.log("channel message ignored: what=" + msg.what); return; }
            // the matching *_FAILED / *_SUCCEEDED codes follow the command in WifiManager (BASE + 1, +2, +3 ...)
            int failed = msg.what + 1;
            int succeeded = msg.what + 2;
            String tag = connect ? "CONNECT_NETWORK" : save ? "SAVE_NETWORK" : "FORGET_NETWORK";
            failed = konst(failed, tag + "_FAILED");
            succeeded = konst(succeeded, tag + "_SUCCEEDED");
            if (forget) {
                forgetId(msg.arg1);
                answer(msg, succeeded, 0);
                return;
            }
            boolean ok;
            if (msg.obj instanceof WifiConfiguration) ok = credentialsOk((WifiConfiguration) msg.obj);
            else ok = knownId(msg.arg1) || Boolean.TRUE.equals(addedOk.get(Integer.valueOf(msg.arg1)));
            if (ok) {
                if (!(msg.obj instanceof WifiConfiguration)) joinId(msg.arg1);
                saved = true;
                if (connect) down = false;
                update();
                answer(msg, succeeded, 0);
            } else {
                answer(msg, failed, 0);
            }
        }
    }
}
