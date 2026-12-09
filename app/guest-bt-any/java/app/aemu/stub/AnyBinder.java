package app.aemu.stub;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.RemoteException;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A Binder for ANY version of an AIDL interface of the guest framework. Nothing is compiled against the interface:
 * the guest's own interface class gives the method list, its Stub the transaction codes (TRANSACTION_name), and the
 * method signatures say how to read the arguments and write the result with the same rules aidl generates. A method
 * the handler does not know gets the default answer for its return type, so a version that has more methods than this
 * code knows about still works.
 */
final class AnyBinder extends Binder {
    /** Answers one call; [AnyBinder.NOT_HANDLED] means "not mine, use the default". */
    interface Handler {
        Object call(Method m, Object[] args) throws Exception;
    }

    static final Object NOT_HANDLED = new Object();

    private static final class Unreadable extends Exception {
        Unreadable(String m) { super(m); }
    }

    private final String descriptor;
    private final Handler handler;
    private final Map<Integer, Method> byCode = new HashMap<Integer, Method>();

    AnyBinder(String ifaceName, Handler handler) throws Exception {
        this.handler = handler;
        Class<?> iface = Class.forName(ifaceName);
        Class<?> stub = Class.forName(ifaceName + "$Stub");
        String d = ifaceName;
        try {
            Field f = stub.getDeclaredField("DESCRIPTOR");
            f.setAccessible(true);
            d = (String) f.get(null);
        } catch (Throwable ignored) { }
        descriptor = d;
        for (Method m : iface.getMethods()) {
            try {
                Field f = stub.getDeclaredField("TRANSACTION_" + m.getName());
                f.setAccessible(true);
                byCode.put(f.getInt(null), m);
            } catch (NoSuchFieldException ignored) { }
        }
        if (byCode.isEmpty()) throw new IllegalStateException("no transactions found for " + ifaceName);
        attachInterface(null, descriptor);
    }

    /** The interface's method for a transaction code (tests and diagnostics). */
    Method method(int code) { return byCode.get(code); }
    int methodCount() { return byCode.size(); }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == INTERFACE_TRANSACTION) {
            reply.writeString(descriptor);
            return true;
        }
        Method m = byCode.get(code);
        if (m == null) return super.onTransact(code, data, reply, flags);
        try {
            data.enforceInterface(descriptor);
        } catch (SecurityException e) {
            reply.writeException(e);
            return true;
        }
        Object result = AnyBinder.NOT_HANDLED;
        Throwable failure = null;
        try {
            Object[] args = readArgs(data, m);
            if (args != null) result = handler.call(m, args);
        } catch (Throwable t) {
            failure = t;
        }
        // a one-way call (7.0 has some) has nobody waiting for an answer, and may come without a reply parcel
        if (reply == null || (flags & IBinder.FLAG_ONEWAY) != 0) {
            if (failure != null) BtLog.w("call " + m.getName() + " failed", failure);
            return true;
        }
        if (failure != null) {
            BtLog.w("call " + m.getName() + " failed", failure);
            reply.writeException(binderException(failure));
            return true;
        }
        if (result == NOT_HANDLED) result = defaultFor(m.getReturnType());
        reply.writeNoException();
        try {
            writeResult(reply, m.getReturnType(), m.getGenericReturnType(), result);
        } catch (Throwable t) {
            BtLog.w("result of " + m.getName() + " not written", t);
        }
        return true;
    }

    private static Exception binderException(Throwable t) {
        if (t instanceof SecurityException || t instanceof IllegalArgumentException || t instanceof NullPointerException
                || t instanceof IllegalStateException || t instanceof UnsupportedOperationException) return (Exception) t;
        return new IllegalStateException(String.valueOf(t));
    }

    // ---- reading arguments -----------------------------------------------------------------------------------------

    /** The arguments, or null when one of them has a type this code cannot read (the default answer is used). */
    private Object[] readArgs(Parcel data, Method m) {
        Class<?>[] types = m.getParameterTypes();
        Type[] generic = m.getGenericParameterTypes();
        Object[] args = new Object[types.length];
        try {
            for (int i = 0; i < types.length; i++) args[i] = readArg(data, types[i], generic[i]);
        } catch (Unreadable e) {
            BtLog.i("call " + m.getName() + ": " + e.getMessage());
            return null;
        }
        return args;
    }

    private static Object readArg(Parcel p, Class<?> t, Type g) throws Unreadable {
        if (t == int.class) return p.readInt();
        if (t == boolean.class) return p.readInt() != 0;
        if (t == long.class) return p.readLong();
        if (t == byte.class) return p.readByte();
        if (t == float.class) return p.readFloat();
        if (t == double.class) return p.readDouble();
        if (t == String.class) return p.readString();
        if (t == byte[].class) return p.createByteArray();
        if (t == int[].class) return p.createIntArray();
        if (t == String[].class) return p.createStringArray();
        if (t == IBinder.class) return p.readStrongBinder();
        if (t.isInterface() && hasStub(t)) return AnyUtil.asInterface(t, p.readStrongBinder());
        if (Parcelable.class.isAssignableFrom(t)) {
            if (p.readInt() == 0) return null;
            return creator(t).createFromParcel(p);
        }
        if (t.isArray() && Parcelable.class.isAssignableFrom(t.getComponentType())) return p.createTypedArray(creator(t.getComponentType()));
        if (List.class.isAssignableFrom(t) && g instanceof ParameterizedType) {
            Type e = ((ParameterizedType) g).getActualTypeArguments()[0];
            if (e == String.class) return p.createStringArrayList();
            if (e instanceof Class && Parcelable.class.isAssignableFrom((Class<?>) e)) return p.createTypedArrayList(creator((Class<?>) e));
        }
        throw new Unreadable("cannot read argument of type " + t.getName());
    }

    @SuppressWarnings("unchecked")
    private static Parcelable.Creator<Object> creator(Class<?> t) throws Unreadable {
        try {
            return (Parcelable.Creator<Object>) t.getField("CREATOR").get(null);
        } catch (Throwable e) {
            throw new Unreadable("no CREATOR in " + t.getName());
        }
    }

    private static boolean hasStub(Class<?> iface) {
        try { Class.forName(iface.getName() + "$Stub"); return true; } catch (Throwable e) { return false; }
    }

    // ---- writing results -------------------------------------------------------------------------------------------

    static Object defaultFor(Class<?> t) {
        if (t == boolean.class) return Boolean.FALSE;
        if (t == int.class) return Integer.valueOf(0);
        if (t == long.class) return Long.valueOf(0);
        return null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void writeResult(Parcel r, Class<?> t, Type g, Object v) throws Unreadable {
        if (t == void.class) return;
        if (t == boolean.class) { r.writeInt(Boolean.TRUE.equals(v) ? 1 : 0); return; }
        if (t == int.class) { r.writeInt(v == null ? 0 : ((Number) v).intValue()); return; }
        if (t == long.class) { r.writeLong(v == null ? 0 : ((Number) v).longValue()); return; }
        if (t == String.class) { r.writeString((String) v); return; }
        if (t == byte[].class) { r.writeByteArray((byte[]) v); return; }
        if (t == int[].class) { r.writeIntArray((int[]) v); return; }
        if (t == String[].class) { r.writeStringArray((String[]) v); return; }
        if (t == IBinder.class || (t.isInterface() && hasStub(t))) {
            IBinder b = v instanceof IBinder ? (IBinder) v : v instanceof IInterface ? ((IInterface) v).asBinder() : null;
            r.writeStrongBinder(b);
            return;
        }
        if (Parcelable.class.isAssignableFrom(t)) {
            if (v == null) { r.writeInt(0); return; }
            r.writeInt(1);
            ((Parcelable) v).writeToParcel(r, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
            return;
        }
        if (t.isArray() && Parcelable.class.isAssignableFrom(t.getComponentType())) {
            r.writeTypedArray((Parcelable[]) v, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
            return;
        }
        if (List.class.isAssignableFrom(t) && g instanceof ParameterizedType) {
            Type e = ((ParameterizedType) g).getActualTypeArguments()[0];
            if (e == String.class) { r.writeStringList((List<String>) v); return; }
            if (e instanceof Class && Parcelable.class.isAssignableFrom((Class<?>) e)) { r.writeTypedList((List) v); return; }
        }
        throw new Unreadable("cannot write result of type " + t.getName());
    }
}
