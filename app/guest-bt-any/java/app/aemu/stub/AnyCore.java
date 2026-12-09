package app.aemu.stub;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.os.IBinder;
import android.os.IInterface;
import android.os.ParcelFileDescriptor;
import android.os.ParcelUuid;
import android.os.RemoteCallbackList;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The guest's Bluetooth adapter for any Android 4.1-7.1 framework: the same behaviour as {@link BtCore} (host adapter
 * and the emulated adapter of the Bluetooth manager both sit behind {@link BtHost}), but spoken through
 * {@link AnyBinder}, so it needs no compile-time copy of the version's AIDL. Classic Bluetooth only: discovery,
 * bonding, serial (RFCOMM) client and server. There is no BLE here: the version-specific GATT interface is not bridged
 * on these versions, so {@code getBluetoothGatt} answers null and the guest reports no Bluetooth LE.
 */
final class AnyCore implements BtHost.Listener {
    static final int STATE_OFF = 10, STATE_TURNING_ON = 11, STATE_ON = 12, STATE_TURNING_OFF = 13;
    static final int BOND_NONE = 10, BOND_BONDING = 11, BOND_BONDED = 12;
    static final int SCAN_NONE = 20, SCAN_CONNECTABLE = 21, SCAN_DISCOVERABLE = 23;
    static final int CAP_CLASSIC_SCAN = 1, CAP_SPP = 4, CAP_LISTEN = 32;

    private static final class Dev {
        String name = "";
        int kind;          // 1 classic, 2 LE, 3 both
        int cls;
    }

    private final Object lock = new Object();
    private final BtHost host = new BtHost(this);
    private final BtSpp spp = new BtSpp(host);
    private final RemoteCallbackList<IInterface> callbacks = new RemoteCallbackList<IInterface>();
    private final RemoteCallbackList<IInterface> managerCallbacks = new RemoteCallbackList<IInterface>();
    private final RemoteCallbackList<IInterface> stateCallbacks = new RemoteCallbackList<IInterface>();
    private final ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor();

    private boolean hostUp, hostEnabled, guestOn = true;
    private int hostCaps;
    private String hostName = "";
    private String nameOverride;
    private int state = STATE_OFF;
    private int scanMode = SCAN_CONNECTABLE;
    private int discoverableTimeout = 120;
    private java.util.concurrent.ScheduledFuture<?> discoverableRevert;
    private boolean discovering;
    private final Map<String, Dev> known = new HashMap<String, Dev>();
    private final Set<String> hostBonded = new HashSet<String>();
    private final Set<String> removed = new HashSet<String>();      // bonds the guest dropped; the host keeps its own
    private final Map<String, Integer> bonding = new HashMap<String, Integer>();

    final AnyBinder adapter;
    final AnyBinder manager;

    AnyCore() throws Exception {
        adapter = new AnyBinder("android.bluetooth.IBluetooth", new AdapterHandler());
        // 4.1 has no manager: its "bluetooth" service is the adapter itself
        AnyBinder m = null;
        try {
            m = new AnyBinder("android.bluetooth.IBluetoothManager", new ManagerHandler());
        } catch (ClassNotFoundException e) {
            BtLog.i("no IBluetoothManager in this framework");
        }
        manager = m;
    }

    void start() { host.start(); }

    // ---------------------------------------------------------------------------------------------------------
    // state

    int state() { synchronized (lock) { return state; } }
    private boolean isOn() { return state() == STATE_ON; }
    private boolean has(int cap) { return (hostCaps & cap) != 0; }
    private int computeState() { return hostUp && hostEnabled && guestOn ? STATE_ON : STATE_OFF; }

    /** Moves the visible state to what the host and the guest switch say, with the intermediate steps apps expect. */
    private void refreshState() {
        int from, to;
        synchronized (lock) {
            from = state;
            to = computeState();
            if (from == to) return;
            state = to;
        }
        int mid = to == STATE_ON ? STATE_TURNING_ON : STATE_TURNING_OFF;
        stateBroadcast(from, mid);
        stateBroadcast(mid, to);
        if (to == STATE_OFF) {
            synchronized (lock) {
                discovering = false;
                scanMode = SCAN_CONNECTABLE;
                bonding.clear();
            }
            spp.closeAll();
        }
        notifyUpDown(to == STATE_ON);
    }

    private void stateBroadcast(int prev, int now) {
        Intent i = new Intent(BluetoothAdapter.ACTION_STATE_CHANGED);
        i.putExtra(BluetoothAdapter.EXTRA_PREVIOUS_STATE, prev);
        i.putExtra(BluetoothAdapter.EXTRA_STATE, now);
        i.addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY);
        AnyUtil.broadcast(i, AnyUtil.PERM_BLUETOOTH);
        int n = callbacks.beginBroadcast();
        try {
            for (int k = 0; k < n; k++) AnyUtil.call(callbacks.getBroadcastItem(k), "onBluetoothStateChange", prev, now);
        } finally { callbacks.finishBroadcast(); }
    }

    private void notifyUpDown(boolean up) {
        int n = stateCallbacks.beginBroadcast();
        try {
            for (int k = 0; k < n; k++) AnyUtil.call(stateCallbacks.getBroadcastItem(k), "onBluetoothStateChange", Boolean.valueOf(up));
        } finally { stateCallbacks.finishBroadcast(); }
    }

    // ---------------------------------------------------------------------------------------------------------
    // BtHost.Listener

    @Override public void onConnected(int caps, boolean enabled, String name) {
        synchronized (lock) { hostUp = true; hostCaps = caps; hostEnabled = enabled; hostName = name == null ? "" : name; }
        BtLog.i("host link up (caps=" + caps + ", adapter " + (enabled ? "on" : "off") + ")");
        refreshHostBonded();
        refreshState();
    }

    @Override public void onDisconnected() {
        synchronized (lock) { hostUp = false; }
        BtLog.i("host link down");
        refreshState();
    }

    @Override public void onEvent(int op, byte[] payload) {
        BtHost.Rd r = new BtHost.Rd(payload);
        switch (op) {
            case BtHost.EV_ADAPTER_STATE: {
                boolean on = r.u8() != 0;
                synchronized (lock) { hostEnabled = on; }
                refreshState();
                break;
            }
            case BtHost.EV_SCAN_RESULT: scanResult(r); break;
            case BtHost.EV_SCAN_DONE: scanDone(); break;
            case BtHost.EV_BOND_STATE: hostBond(r.string().toUpperCase(), r.u8(), r.u8()); break;
            case BtHost.EV_SPP_DATA: case BtHost.EV_SPP_CLOSED: case BtHost.EV_SPP_ACCEPT: spp.onEvent(op, r); break;
            default: break;      // GATT events: not bridged on these versions
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // discovery (classic)

    private void scanResult(BtHost.Rd r) {
        String addr = r.string().toUpperCase();
        String name = r.string();
        int rssi = r.i16();
        int kind = r.u8();
        int cls = (int) r.u32();
        r.bytes(r.u16());
        remember(addr, name, kind, cls);
        if (kind == 2) return;      // LE results only matter to a GATT client
        boolean want;
        synchronized (lock) { want = discovering; }
        if (!want) return;
        Intent i = new Intent(BluetoothDevice.ACTION_FOUND);
        i.putExtra(BluetoothDevice.EXTRA_DEVICE, AnyUtil.device(addr));
        i.putExtra(BluetoothDevice.EXTRA_RSSI, (short) rssi);
        if (name.length() > 0) i.putExtra(BluetoothDevice.EXTRA_NAME, name);
        if (cls != 0) i.putExtra(BluetoothDevice.EXTRA_CLASS, AnyUtil.deviceClass(cls));
        AnyUtil.broadcast(i, AnyUtil.PERM_BLUETOOTH);
    }

    private void scanDone() {
        boolean was;
        synchronized (lock) { was = discovering; discovering = false; }
        if (was) AnyUtil.broadcast(new Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED), AnyUtil.PERM_BLUETOOTH);
    }

    private int applyScan() {
        boolean on;
        synchronized (lock) { on = discovering; }
        BtHost.Result res = on
                ? host.request(BtHost.OP_SCAN_START, new BtHost.Wr().u8(1).build())
                : host.request(BtHost.OP_SCAN_STOP, new byte[0]);
        return res.status;
    }

    private void remember(String addr, String name, int kind, int cls) {
        synchronized (lock) {
            Dev d = known.get(addr);
            if (d == null) { d = new Dev(); known.put(addr, d); }
            if (name != null && name.length() > 0) d.name = name;
            if (kind != 0) d.kind |= kind;
            if (cls != 0) d.cls = cls;
        }
    }

    private Dev dev(String addr) { synchronized (lock) { return addr == null ? null : known.get(addr); } }

    // ---------------------------------------------------------------------------------------------------------
    // bonding

    private void refreshHostBonded() {
        BtHost.Result res = host.request(BtHost.OP_BONDED, new byte[0]);
        if (!res.ok()) return;
        try {
            BtHost.Rd r = new BtHost.Rd(res.data);
            int n = r.u16();
            Set<String> now = new HashSet<String>();
            for (int k = 0; k < n; k++) {
                String addr = r.string().toUpperCase();
                String name = r.string();
                int kind = r.u8();
                int cls = (int) r.u32();
                now.add(addr);
                remember(addr, name, kind, cls);
            }
            synchronized (lock) { hostBonded.clear(); hostBonded.addAll(now); }
        } catch (RuntimeException e) {
            BtLog.w("bad BONDED reply", e);
        }
    }

    private int bondOf(String addr) {
        if (addr == null) return BOND_NONE;
        synchronized (lock) {
            Integer b = bonding.get(addr);
            if (b != null) return b;
            return hostBonded.contains(addr) && !removed.contains(addr) ? BOND_BONDED : BOND_NONE;
        }
    }

    private void bondBroadcast(String addr, int now, int prev) {
        Intent i = new Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        i.putExtra(BluetoothDevice.EXTRA_DEVICE, AnyUtil.device(addr));
        i.putExtra(BluetoothDevice.EXTRA_BOND_STATE, now);
        i.putExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, prev);
        AnyUtil.broadcast(i, AnyUtil.PERM_BLUETOOTH);
    }

    /** Bond progress reported by the phone (it runs the real pairing dialog itself). */
    private void hostBond(String addr, int now, int prev) {
        int before;
        synchronized (lock) {
            before = bondOf(addr);
            if (now == BOND_BONDING) bonding.put(addr, BOND_BONDING);
            else {
                bonding.remove(addr);
                if (now == BOND_BONDED) { hostBonded.add(addr); removed.remove(addr); }
                else hostBonded.remove(addr);
            }
        }
        if (before != now) bondBroadcast(addr, now, before);
    }

    // ---------------------------------------------------------------------------------------------------------
    // adapter operations

    private boolean enable() {
        boolean ok;
        synchronized (lock) {
            ok = hostUp && hostEnabled;     // an app cannot switch the phone's adapter on
            if (ok) guestOn = true;
        }
        if (!ok) return false;
        int before = state();
        refreshState();
        if (before == STATE_ON) {
            // already on: replay the transition so a freshly registered receiver (the setup wizard) still sees it
            sched.schedule(new Runnable() {
                public void run() { stateBroadcast(STATE_TURNING_ON, STATE_ON); }
            }, 300, TimeUnit.MILLISECONDS);
        }
        return true;
    }

    private boolean disable() {
        synchronized (lock) { guestOn = false; }
        refreshState();
        return true;
    }

    private String address() {
        BtHost.Result res = host.request(BtHost.OP_ADAPTER_INFO, new byte[0]);
        if (res.ok()) {
            try {
                BtHost.Rd r = new BtHost.Rd(res.data);
                r.u8(); r.string();
                return r.string();
            } catch (RuntimeException ignored) { }
        }
        return "02:00:00:00:00:00";
    }

    private String name() {
        synchronized (lock) {
            if (nameOverride != null) return nameOverride;
            return hostName.length() > 0 ? hostName : android.os.Build.MODEL;
        }
    }

    private int scanMode() { synchronized (lock) { return state == STATE_ON ? scanMode : SCAN_NONE; } }

    /** The phone's own discoverable mode needs a user prompt on the host, so the mode is tracked in the guest only. */
    private boolean setScanMode(int mode, int duration) {
        if (mode != SCAN_NONE && mode != SCAN_CONNECTABLE && mode != SCAN_DISCOVERABLE) return false;
        int prev;
        synchronized (lock) {
            if (state != STATE_ON) return false;
            prev = scanMode;
            scanMode = mode;
            if (discoverableRevert != null) { discoverableRevert.cancel(false); discoverableRevert = null; }
            if (mode == SCAN_DISCOVERABLE && duration > 0) {
                discoverableRevert = sched.schedule(new Runnable() {
                    public void run() { setScanMode(SCAN_CONNECTABLE, 0); }
                }, duration, TimeUnit.SECONDS);
            }
        }
        if (prev != mode) {
            Intent i = new Intent(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED);
            i.putExtra(BluetoothAdapter.EXTRA_SCAN_MODE, mode);
            i.putExtra(BluetoothAdapter.EXTRA_PREVIOUS_SCAN_MODE, prev);
            i.addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY);
            AnyUtil.broadcast(i, AnyUtil.PERM_BLUETOOTH);
        }
        return true;
    }

    private boolean startDiscovery() {
        if (!isOn() || !has(CAP_CLASSIC_SCAN)) return false;
        synchronized (lock) { discovering = true; }
        AnyUtil.broadcast(new Intent(BluetoothAdapter.ACTION_DISCOVERY_STARTED), AnyUtil.PERM_BLUETOOTH);
        if (applyScan() != BtHost.OK) {
            synchronized (lock) { discovering = false; }
            AnyUtil.broadcast(new Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED), AnyUtil.PERM_BLUETOOTH);
            return false;
        }
        return true;
    }

    private boolean cancelDiscovery() {
        boolean was;
        synchronized (lock) { was = discovering; discovering = false; }
        if (!was) return true;
        applyScan();
        AnyUtil.broadcast(new Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED), AnyUtil.PERM_BLUETOOTH);
        return true;
    }

    /** Bonded devices as the version wants them: BluetoothDevice[] on 4.2+, address strings on 4.1 (listBonds). */
    private Object bonded(Class<?> returnType) {
        List<String> addrs = new ArrayList<String>();
        if (isOn()) {
            refreshHostBonded();
            synchronized (lock) { for (String a : hostBonded) if (!removed.contains(a)) addrs.add(a); }
        }
        if (returnType.getComponentType() == String.class) return addrs.toArray(new String[addrs.size()]);
        BluetoothDevice[] out = new BluetoothDevice[addrs.size()];
        for (int k = 0; k < out.length; k++) out[k] = AnyUtil.device(addrs.get(k));
        return out;
    }

    private boolean createBond(String addr) {
        if (addr == null || !isOn()) return false;
        if (bondOf(addr) != BOND_NONE) return false;
        boolean hostHas;
        synchronized (lock) { hostHas = hostBonded.contains(addr); }
        if (hostHas) {
            // the phone already trusts this device; the guest just takes its own bond back, no host dialog
            synchronized (lock) { removed.remove(addr); }
            bondBroadcast(addr, BOND_BONDING, BOND_NONE);
            bondBroadcast(addr, BOND_BONDED, BOND_BONDING);
            return true;
        }
        if (!has(BtHost.CAP_BOND)) return false;
        synchronized (lock) { bonding.put(addr, BOND_BONDING); }
        BtHost.Result res = host.request(BtHost.OP_BOND_CREATE, new BtHost.Wr().string(addr).build(), 20000);
        if (!res.ok()) {
            synchronized (lock) { bonding.remove(addr); }
            return false;
        }
        bondBroadcast(addr, BOND_BONDING, BOND_NONE);
        return true;
    }

    private boolean cancelBond(String addr) {
        if (addr == null) return false;
        boolean was;
        synchronized (lock) { was = bonding.remove(addr) != null; }
        if (was) bondBroadcast(addr, BOND_NONE, BOND_BONDING);
        return was;
    }

    /** Guest-only: dropping a bond here must never unpair the user's real headphones, car or watch on the phone. */
    private boolean removeBond(String addr) {
        if (addr == null) return false;
        int before = bondOf(addr);
        if (before == BOND_NONE) return false;
        synchronized (lock) { removed.add(addr); bonding.remove(addr); }
        // an emulated adapter owns its pairings and drops them too (the other VM hears of it); a phone never takes this
        if (has(BtHost.CAP_BOND_REMOVE)) host.request(BtHost.OP_BOND_REMOVE, new BtHost.Wr().string(addr).build(), 5000);
        bondBroadcast(addr, BOND_NONE, before);
        return true;
    }

    private ParcelFileDescriptor connectSocket(String addr, int type, ParcelUuid uuid, int flag) {
        if (addr == null || type != 1 || uuid == null || !isOn() || !has(CAP_SPP)) return null;   // RFCOMM by UUID only
        try {
            return spp.connect(addr, uuid.getUuid(), (flag & 3) != 0);
        } catch (Throwable e) {
            BtLog.w("connectSocket failed", e);
            return null;
        }
    }

    /** BluetoothServerSocket (RFCOMM by UUID): the phone listens and every incoming connection is handed over as an fd. */
    private ParcelFileDescriptor createSocketChannel(int type, String serviceName, ParcelUuid uuid, int flag) {
        if (type != 1 || uuid == null || !isOn() || !has(CAP_SPP) || !has(CAP_LISTEN)) return null;
        try {
            return spp.listen(serviceName, uuid.getUuid(), (flag & 3) != 0);
        } catch (Throwable e) {
            BtLog.w("createSocketChannel failed", e);
            return null;
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // IBluetooth, by method name

    private final class AdapterHandler implements AnyBinder.Handler {
        @Override public Object call(Method m, Object[] a) {
            String n = m.getName();
            switch (n) {
                case "isEnabled": return isOn();
                case "getState": case "getBluetoothState": return state();
                case "enable": case "enableNoAutoConnect": return enable();
                case "disable": return disable();
                case "getAddress": return address();
                case "getName": return name();
                case "setName": synchronized (lock) { nameOverride = (String) a[0]; } return true;
                case "getScanMode": return scanMode();
                case "setScanMode": return setScanMode((Integer) a[0], (Integer) a[1]);
                case "getDiscoverableTimeout": synchronized (lock) { return discoverableTimeout; }
                case "setDiscoverableTimeout": synchronized (lock) { discoverableTimeout = (Integer) a[0]; } return true;
                case "startDiscovery": return startDiscovery();
                case "cancelDiscovery": return cancelDiscovery();
                case "isDiscovering": synchronized (lock) { return discovering; }
                case "getBondedDevices": case "listBonds": return bonded(m.getReturnType());
                case "createBond": return createBond(AnyUtil.address(a[0]));
                case "cancelBondProcess": return cancelBond(AnyUtil.address(a[0]));
                case "removeBond": return removeBond(AnyUtil.address(a[0]));
                case "getBondState": return bondOf(AnyUtil.address(a[0]));
                case "getRemoteName": case "getRemoteAlias": {
                    Dev d = dev(AnyUtil.address(a[0]));
                    return d != null && d.name.length() > 0 ? d.name : null;
                }
                case "getRemoteType": { Dev d = dev(AnyUtil.address(a[0])); return d == null ? 0 : d.kind; }
                case "getRemoteClass": { Dev d = dev(AnyUtil.address(a[0])); return d != null && d.cls != 0 ? d.cls : 0xFF000000; }
                case "setRemoteAlias": case "setPin": case "setPasskey": case "setPairingConfirmation": case "cancelPairingUserInput":
                    return true;     // pairing input is handled by the phone's own dialog; accept so the guest UI does not report a failure
                case "registerCallback": if (a[0] != null) callbacks.register((IInterface) a[0]); return AnyBinder.NOT_HANDLED;
                case "unregisterCallback": if (a[0] != null) callbacks.unregister((IInterface) a[0]); return AnyBinder.NOT_HANDLED;
                case "connectSocket": return connectSocket(AnyUtil.address(a[0]), (Integer) a[1], (ParcelUuid) a[2], (Integer) a[4]);
                case "createSocketChannel": return createSocketChannel((Integer) a[0], (String) a[1], (ParcelUuid) a[2], (Integer) a[4]);
                default: return AnyBinder.NOT_HANDLED;
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // IBluetoothManager (4.2+), by method name

    private final class ManagerHandler implements AnyBinder.Handler {
        @Override public Object call(Method m, Object[] a) {
            switch (m.getName()) {
                // the adapter object stays "up" for the whole life of the service; BluetoothAdapter asks
                // isEnabled()/getState() on it, which answer STATE_OFF while the host adapter is off or the link is down
                case "registerAdapter": if (a[0] != null) managerCallbacks.register((IInterface) a[0]); return adapter;
                case "unregisterAdapter": if (a[0] != null) managerCallbacks.unregister((IInterface) a[0]); return AnyBinder.NOT_HANDLED;
                case "registerStateChangeCallback": if (a[0] != null) stateCallbacks.register((IInterface) a[0]); return AnyBinder.NOT_HANDLED;
                case "unregisterStateChangeCallback": if (a[0] != null) stateCallbacks.unregister((IInterface) a[0]); return AnyBinder.NOT_HANDLED;
                case "isEnabled": return isOn();
                case "getState": return state();
                case "enable": case "enableNoAutoConnect": return enable();
                case "disable": return disable();
                case "getAddress": return address();
                case "getName": return name();
                default: return AnyBinder.NOT_HANDLED;     // getBluetoothGatt: null (no LE), bindBluetoothProfileService: false, ...
            }
        }
    }

    /** The binder to register as "bluetooth_manager" (4.2+) or "bluetooth" (4.1). */
    IBinder serviceBinder() { return manager != null ? manager : adapter; }
}
