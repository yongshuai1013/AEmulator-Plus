package app.aemu.stub;
import android.os.IBinder;
/** Test shim: the one AnyUtil method AnyBinder needs. */
final class AnyUtil {
    static Object asInterface(Class<?> iface, IBinder b) {
        if (b == null) return null;
        try { return Class.forName(iface.getName() + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, b); }
        catch (Throwable e) { throw new RuntimeException(e); }
    }
}
