package app.aemu.stub;

import android.os.Looper;

/**
 * Entry point: app_process -Djava.class.path=/system/framework/aemu-nfc.jar /system/bin app.aemu.stub.NfcStub nfc
 * Registers the guest "nfc" service and keeps the connection to the host NFC bridge (/dev/aemu_nfc).
 * The jar is built once per Android release family (guest-nfc/build.sh); the host installs the one that fits the image.
 */
public final class NfcStub {
    private NfcStub() { }

    public static void main(String[] args) throws Exception {
        String name = args.length > 0 ? args[0] : "nfc";
        Looper.prepare();
        NfcSys.context();                       // on the main-looper thread, see NfcSys.context()
        NfcCore core = new NfcCore();
        NfcSys.addService(name, new NfcAdapterService(core));
        NfcLog.i("service " + name + " registered");
        core.start();
        Looper.loop();
    }
}
