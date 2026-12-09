package app.aemu.stub;
final class BtLog { static void i(String m) { System.out.println("   log: " + m); } static void w(String m, Throwable t) { System.out.println("   log: " + m + ": " + t); } }
