package app.aemu.stub;

import java.io.ByteArrayOutputStream;

/**
 * Wire format of the NFC bridge (host side: NfcProtocol.kt). One stream socket on /dev/aemu_nfc, frames both ways:
 * u32le length (5 + payload) | u8 op | u32le id | payload. Every guest request gets one RESP with the same id
 * (i32 status, then op-specific data); host events (op >= 0x80) carry id 0 and arrive at any time.
 */
final class NfcWire {
    private NfcWire() { }

    static final String SOCKET = "/dev/aemu_nfc";
    static final int MAX_FRAME = 262_144;

    // guest -> host
    static final int OP_HELLO = 0x01, OP_STATE = 0x02, OP_PUSH = 0x03,
            OP_TAG_CONNECT = 0x10, OP_TAG_CLOSE = 0x11, OP_TRANSCEIVE = 0x12, OP_NDEF_READ = 0x13, OP_NDEF_WRITE = 0x14,
            OP_NDEF_READONLY = 0x15, OP_NDEF_FORMAT = 0x16, OP_PRESENT = 0x17;
    static final int OP_RESP = 0x7F;
    // host -> guest
    static final int EV_TAG = 0x80, EV_TAG_LOST = 0x81, EV_ENABLE = 0x82, EV_BEAM_PEER = 0x83, EV_BEAM_RX = 0x84;

    // statuses: 0 or the guest NFC stack's own error codes (negative), plus two transceive outcomes
    static final int OK = 0, ERR_IO = -1, ERR_CONNECT = -5, ERR_WRITE = -7, ERR_INVALID = -8, ERR_NOT_SUPPORTED = -16,
            ERR_TAGLOST = -20, ERR_TOO_LONG = -21, ENODEV = -19, ETIMEDOUT = -110;

    // TagTechnology ids
    static final int T_NFC_A = 1, T_NFC_B = 2, T_ISO_DEP = 3, T_NFC_F = 4, T_NFC_V = 5, T_NDEF = 6, T_NDEF_FORMATABLE = 7,
            T_MIFARE_CLASSIC = 8, T_MIFARE_ULTRALIGHT = 9, T_NFC_BARCODE = 10;

    static void put32(byte[] b, int at, int v) {
        for (int i = 0; i < 4; i++) b[at + i] = (byte) (v >>> (8 * i));
    }

    static int get32(byte[] b, int at) {
        int v = 0;
        for (int i = 0; i < 4; i++) v |= (b[at + i] & 255) << (8 * i);
        return v;
    }

    /** Little-endian reader; underflow throws so a malformed event is dropped whole. */
    static final class Rd {
        private final byte[] d;
        private int pos;
        Rd(byte[] d) { this.d = d; }
        int remaining() { return d.length - pos; }
        private void need(int n) { if (n < 0 || n > remaining()) throw new IllegalArgumentException("truncated payload"); }
        int u8() { need(1); return d[pos++] & 255; }
        int u16() { need(2); int v = (d[pos] & 255) | ((d[pos + 1] & 255) << 8); pos += 2; return v; }
        int i32() { need(4); int v = get32(d, pos); pos += 4; return v; }
        byte[] bytes(int n) { need(n); byte[] r = new byte[n]; System.arraycopy(d, pos, r, 0, n); pos += n; return r; }
        byte[] rest() { return bytes(remaining()); }
        byte[] blob8() { return bytes(u8()); }
        String string() { int n = u16(); try { return new String(bytes(n), "UTF-8"); } catch (java.io.UnsupportedEncodingException e) { return ""; } }
    }

    static final class Wr {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        Wr u8(int v) { out.write(v & 255); return this; }
        Wr u16(int v) { out.write(v & 255); out.write((v >>> 8) & 255); return this; }
        Wr i32(int v) { byte[] b = new byte[4]; put32(b, 0, v); out.write(b, 0, 4); return this; }
        Wr bytes(byte[] b) { out.write(b, 0, b.length); return this; }
        Wr blob32(byte[] b) { i32(b.length); return bytes(b); }
        byte[] build() { return out.toByteArray(); }
    }
}
