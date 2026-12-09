package app.aemu.stub;

import android.os.Looper;

import java.lang.reflect.Method;

/**
 * Entry point: app_process ... app.aemu.stub.AnyBtService bluetooth_manager
 * The guest Bluetooth service for Android 4.1-7.1 (classic Bluetooth through the host bridge). If anything in the setup
 * fails before the service is registered, the placeholder BtStub (aemu-stubs.jar, also on the class path) takes over so
 * the guest still boots with a Bluetooth service.
 */
public final class AnyBtService {
    private AnyBtService() { }

    public static void main(String[] args) throws Exception {
        String name = args.length > 0 ? args[0] : "bluetooth_manager";
        AnyCore core = null;
        try {
            Looper.prepare();
            core = new AnyCore();
            AnyUtil.primeDeviceService(core.adapter);
            AnyUtil.addService(name, core.serviceBinder());
        } catch (Throwable t) {
            BtLog.w("generic client failed, using the placeholder service", t);
            try {
                Method main = Class.forName("app.aemu.stub.BtStub").getMethod("main", String[].class);
                main.invoke(null, (Object) args);
                return;
            } catch (Throwable fallback) {
                BtLog.w("placeholder not available either", fallback);
                throw new Exception(t);
            }
        }
        BtLog.i("service " + name + " registered (generic host bridge client, API " + android.os.Build.VERSION.SDK_INT + ")");
        core.start();
        Looper.loop();
    }
}
