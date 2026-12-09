package app.aemu.stub;

/** stdout of the service lands in run/aemu-nfc.log on the host. */
final class NfcLog {
    private NfcLog() { }
    static void i(String m) { System.out.println("aemu-nfc: " + m); System.out.flush(); }
    static void w(String m, Throwable t) { System.out.println("aemu-nfc: " + m + (t != null ? ": " + t : "")); System.out.flush(); }
}
