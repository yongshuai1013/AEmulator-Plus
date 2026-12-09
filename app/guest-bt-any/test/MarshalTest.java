package app.aemu.stub;
import android.bluetooth.BluetoothDevice;
import android.os.*;
import java.lang.reflect.*;
import java.util.*;

/** Runs the aidl-generated Proxy of one Android version against AnyBinder: arguments, results, and every method's default. */
public class MarshalTest {
    static int failures = 0;
    static void check(boolean ok, String what) { if (!ok) { failures++; System.out.println("   FAIL " + what); } }

    static final String ADDR = "AA:BB:CC:DD:EE:01";
    static final UUID U = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb");

    static Object sample(Class<?> t, Type g) throws Exception {
        if (t == int.class) return 1; if (t == long.class) return 1L; if (t == boolean.class) return true;
        if (t == String.class) return ADDR; if (t == byte[].class) return new byte[]{1, 2}; if (t == int[].class) return new int[]{1};
        if (t == BluetoothDevice.class) return new BluetoothDevice(ADDR);
        if (t == ParcelUuid.class) return new ParcelUuid(U);
        if (t == ParcelFileDescriptor.class) return new ParcelFileDescriptor(1);
        if (t == IBinder.class) return new Binder();
        if (List.class.isAssignableFrom(t)) return new ArrayList<Object>();
        if (t.isInterface()) {
            final Class<?> it = t;
            return Proxy.newProxyInstance(t.getClassLoader(), new Class<?>[]{t}, new InvocationHandler() {
                final Binder b = new Binder();
                public Object invoke(Object p, Method m, Object[] a) { return m.getName().equals("asBinder") ? b : null; } });
        }
        if (Parcelable.class.isAssignableFrom(t)) return t.getDeclaredConstructor().newInstance();
        return null;
    }

    public static void main(String[] argv) throws Exception {
        final List<String> calls = new ArrayList<String>();
        final Map<String, Object[]> seen = new HashMap<String, Object[]>();
        AnyBinder.Handler h = new AnyBinder.Handler() {
            public Object call(Method m, Object[] a) {
                String n = m.getName(); seen.put(n, a); calls.add(n);
                switch (n) {
                    case "isEnabled": return true;
                    case "getState": case "getBluetoothState": return 12;
                    case "getAddress": return "02:00:00:00:00:00";
                    case "getBondedDevices": case "listBonds":
                        return m.getReturnType().getComponentType() == String.class ? (Object) new String[]{ADDR, "AA:BB:CC:DD:EE:02"}
                                : (Object) new BluetoothDevice[]{new BluetoothDevice(ADDR), new BluetoothDevice("AA:BB:CC:DD:EE:02")};
                    case "getRemoteName": return "Watch";
                    case "getRemoteClass": return 0x240404;
                    case "createBond": case "setScanMode": return true;
                    case "connectSocket": return new ParcelFileDescriptor(7);
                    case "createSocketChannel": return new ParcelFileDescriptor(8);
                    case "registerAdapter": try { return new AnyBinder("android.bluetooth.IBluetooth", this); } catch (Exception e) { throw new RuntimeException(e); }
                    default: return AnyBinder.NOT_HANDLED;
                }
            }
        };

        for (String ifaceName : new String[]{"android.bluetooth.IBluetooth", "android.bluetooth.IBluetoothManager"}) {
            Class<?> iface;
            try { iface = Class.forName(ifaceName); } catch (ClassNotFoundException e) { System.out.println(" " + ifaceName + ": not in this version"); continue; }
            AnyBinder b = new AnyBinder(ifaceName, h);
            Object proxy = Class.forName(ifaceName + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, b);
            check(!iface.isInstance(b), "binder is not itself the interface");
            check(b.methodCount() == iface.getMethods().length - 1, "every method has a transaction code (" + b.methodCount() + " of " + (iface.getMethods().length - 1) + ")");
            int ok = 0, handled = 0;
            for (Method m : iface.getMethods()) {
                Object[] args = new Object[m.getParameterTypes().length];
                for (int i = 0; i < args.length; i++) args[i] = sample(m.getParameterTypes()[i], m.getGenericParameterTypes()[i]);
                if (m.getName().equals("setScanMode")) args = new Object[]{21, 120};
                calls.clear();
                try {
                    Object r = m.invoke(proxy, args);
                    ok++;
                    if (!calls.isEmpty()) handled++;
                    // results the handler scripted must come back intact
                    switch (m.getName()) {
                        case "isEnabled": check(Boolean.TRUE.equals(r), "isEnabled true"); break;
                        case "getState": case "getBluetoothState": check(Integer.valueOf(12).equals(r), "getState 12"); break;
                        case "getRemoteName": check("Watch".equals(r), "getRemoteName"); break;
                        case "getRemoteClass": check(Integer.valueOf(0x240404).equals(r), "getRemoteClass"); break;
                        case "getBondedDevices": check(((BluetoothDevice[]) r).length == 2 && ((BluetoothDevice[]) r)[0].getAddress().equals(ADDR), "getBondedDevices"); break;
                        case "listBonds": check(((String[]) r).length == 2, "listBonds"); break;
                        case "connectSocket": check(((ParcelFileDescriptor) r).id == 7, "connectSocket fd"); break;
                        case "createSocketChannel": check(((ParcelFileDescriptor) r).id == 8, "createSocketChannel fd"); break;
                        case "registerAdapter": check(r != null, "registerAdapter returns an IBluetooth"); break;
                        case "getBluetoothGatt": check(r == null, "no gatt"); break;
                        case "isMultipleAdvertisementSupported": check(Boolean.FALSE.equals(r), "default false"); break;
                    }
                } catch (InvocationTargetException e) {
                    check(false, m.getName() + " -> " + e.getCause());
                }
                // arguments must arrive as sent
                Object[] got = seen.get(m.getName());
                if (got != null && calls.contains(m.getName())) {
                    check(got.length == args.length, m.getName() + " argument count");
                    for (int i = 0; i < got.length && i < args.length; i++) {
                        Object s = args[i], g = got[i];
                        boolean same = s == null ? g == null
                                : s instanceof BluetoothDevice ? ((BluetoothDevice) s).getAddress().equals(((BluetoothDevice) g).getAddress())
                                : s instanceof ParcelUuid ? ((ParcelUuid) s).getUuid().equals(((ParcelUuid) g).getUuid())
                                : s instanceof byte[] ? Arrays.equals((byte[]) s, (byte[]) g)
                                : s instanceof int[] ? Arrays.equals((int[]) s, (int[]) g)
                                : m.getParameterTypes()[i].isInterface() || s instanceof IBinder ? g != null
                                : s instanceof Parcelable ? g != null && g.getClass() == s.getClass()
                                : s.equals(g);
                        check(same, m.getName() + " argument " + i + " sent " + s + " got " + g);
                    }
                }
            }
            System.out.println(" " + ifaceName.substring(ifaceName.lastIndexOf('.') + 1) + ": " + ok + "/" + iface.getMethods().length
                    + " methods round-trip, " + handled + " reached the handler");
        }
        System.out.println(failures == 0 ? " OK" : " " + failures + " FAILURES");
        System.exit(failures == 0 ? 0 : 1);
    }
}
