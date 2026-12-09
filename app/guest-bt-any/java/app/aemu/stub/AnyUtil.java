package app.aemu.stub;

import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.os.IBinder;
import android.os.Parcel;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Hidden-API plumbing that works on every Android version from 4.1 to 7.1 by looking at what the guest really has. */
final class AnyUtil {
    static final String PERM_BLUETOOTH = "android.permission.BLUETOOTH";
    private static Object am;
    private static Method broadcast;
    private static boolean amFailed;

    private AnyUtil() { }

    static void addService(String name, IBinder binder) throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        sm.getMethod("addService", String.class, IBinder.class).invoke(null, name, binder);
    }

    /** The guest's own proxy class for a binder of [iface] (what IFoo.Stub.asInterface returns). */
    static Object asInterface(Class<?> iface, IBinder b) {
        if (b == null) return null;
        try {
            return Class.forName(iface.getName() + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, b);
        } catch (Throwable e) {
            BtLog.w("asInterface " + iface.getName(), e);
            return null;
        }
    }

    /**
     * BluetoothDevice's constructor (4.2+) looks the service up, which would bind back to this very service. Give it
     * our IBluetooth first so building devices never loops through binder.
     */
    static void primeDeviceService(IBinder adapter) {
        try {
            Field f = BluetoothDevice.class.getDeclaredField("sService");
            f.setAccessible(true);
            if (f.get(null) == null) f.set(null, asInterface(Class.forName("android.bluetooth.IBluetooth"), adapter));
        } catch (Throwable e) {
            BtLog.w("cannot prime BluetoothDevice.sService", e);
        }
    }

    static BluetoothDevice device(String address) {
        Parcel p = Parcel.obtain();
        try {
            p.writeString(address);
            p.setDataPosition(0);
            return BluetoothDevice.CREATOR.createFromParcel(p);
        } finally {
            p.recycle();
        }
    }

    static BluetoothClass deviceClass(int cls) {
        Parcel p = Parcel.obtain();
        try {
            p.writeInt(cls);
            p.setDataPosition(0);
            return BluetoothClass.CREATOR.createFromParcel(p);
        } finally {
            p.recycle();
        }
    }

    /** 4.1 passes addresses as strings, 4.2+ passes BluetoothDevice objects. */
    static String address(Object o) {
        if (o instanceof BluetoothDevice) return ((BluetoothDevice) o).getAddress().toUpperCase();
        if (o instanceof String) return ((String) o).toUpperCase();
        return null;
    }

    /**
     * Calls [name] on a callback proxy, with the arguments that fit its signature in this version (or does nothing when
     * the version has no such method). Candidates are tried in order; the first whose argument count and types fit wins.
     */
    static void call(Object target, String name, Object... candidate) {
        if (target == null) return;
        try {
            for (Method m : target.getClass().getMethods()) {
                if (!m.getName().equals(name)) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length != candidate.length) continue;
                boolean fits = true;
                for (int i = 0; i < pt.length && fits; i++) fits = boxed(pt[i]).isInstance(candidate[i]);
                if (fits) { m.invoke(target, candidate); return; }
            }
        } catch (Throwable e) {
            Throwable c = e.getCause() != null ? e.getCause() : e;
            if (!(c instanceof android.os.RemoteException) && !(c instanceof android.os.DeadObjectException)) BtLog.w("callback " + name, c);
        }
    }

    private static Class<?> boxed(Class<?> t) {
        if (t == int.class) return Integer.class;
        if (t == boolean.class) return Boolean.class;
        if (t == long.class) return Long.class;
        return t;
    }

    /**
     * Protected broadcasts need a system/root caller; the service runs as the guest's root, like `am broadcast`.
     * IActivityManager.broadcastIntent has 11 arguments on 4.1-4.2, 12 on 4.3-5.1 (appOp) and 13 on 6.0-7.1
     * (permission array, options), so the call is built from the parameter types the guest reports.
     */
    static synchronized void broadcast(Intent intent, String permission) {
        if (amFailed) return;
        try {
            if (am == null) {
                am = Class.forName("android.app.ActivityManagerNative").getMethod("getDefault").invoke(null);
                if (am == null) return;    // activity manager not up yet; the caller may retry
                for (Method m : am.getClass().getMethods()) {
                    if (m.getName().equals("broadcastIntent") && fitsBroadcast(m.getParameterTypes())) { broadcast = m; break; }
                }
                if (broadcast == null) { amFailed = true; BtLog.i("no usable IActivityManager.broadcastIntent; broadcasts disabled"); return; }
            }
            broadcast.invoke(am, broadcastArgs(broadcast.getParameterTypes(), intent, permission));
        } catch (Throwable e) {
            am = null;
            Throwable c = e.getCause() != null ? e.getCause() : e;
            BtLog.w("broadcast " + intent.getAction() + " failed", c);
        }
    }

    /** (caller, intent, resolvedType, resultTo, resultCode, resultData, map, permission[s], [appOp], [options], serialized, sticky, userId) */
    static boolean fitsBroadcast(Class<?>[] t) {
        if (t.length < 11 || t.length > 13) return false;
        return t[1] == Intent.class && t[t.length - 1] == int.class && t[t.length - 2] == boolean.class && t[t.length - 3] == boolean.class;
    }

    static Object[] broadcastArgs(Class<?>[] t, Intent intent, String permission) {
        Object[] a = new Object[t.length];
        int strings = 0, ints = 0;
        boolean sawBoolean = false;
        for (int i = 0; i < t.length; i++) {
            Class<?> c = t[i];
            if (c == Intent.class) a[i] = intent;
            else if (c == String[].class) a[i] = permission == null ? null : new String[] {permission};
            else if (c == String.class) { strings++; a[i] = strings == 3 ? permission : null; }   // resolvedType, resultData, permission
            else if (c == boolean.class) { sawBoolean = true; a[i] = Boolean.FALSE; }
            else if (c == int.class) {
                ints++;
                a[i] = sawBoolean ? Integer.valueOf(-1)          // userId: USER_ALL
                        : ints == 1 ? Integer.valueOf(0)         // resultCode
                        : Integer.valueOf(-1);                   // appOp: none
            }
            else a[i] = null;                                    // caller, resultTo, map, options
        }
        return a;
    }
}
