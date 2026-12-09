package app.aemu.stub;

import android.nfc.FormatException;
import android.nfc.INfcTag;
import android.nfc.NdefMessage;
import android.nfc.Tag;
import android.nfc.TransceiveResult;

import java.util.HashMap;
import java.util.Map;

/**
 * INfcTag: what Tag.getTagService() talks to - connect, transceive, NDEF read/write. Everything that touches the tag itself is
 * answered by the host (a virtual tag or the phone's reader); the tag's static data comes from the discovery event.
 * The methods below are the union of the Android 4.4 - 13 interface: each build compiles against one release's INfcTag and the
 * methods that release does not declare are simply extra.
 */
final class NfcTagService extends INfcTag.Stub {
    private final NfcCore core;
    private final Map<Integer, Integer> timeouts = new HashMap<Integer, Integer>();

    NfcTagService(NfcCore core) { this.core = core; }

    private NfcWire.Wr req(int handle) { return new NfcWire.Wr().i32(handle); }

    private int status(int op, byte[] payload) {
        NfcLink.Result r = core.link.request(op, payload);
        return r.status;
    }

    // 4.4 only
    public int close(int nativeHandle) {
        status(NfcWire.OP_TAG_CLOSE, req(nativeHandle).build());
        return NfcWire.OK;
    }

    @Override public int connect(int nativeHandle, int technology) {
        if (core.tag(nativeHandle) == null) return NfcWire.ERR_CONNECT;
        return status(NfcWire.OP_TAG_CONNECT, req(nativeHandle).u8(technology).build());
    }

    @Override public int reconnect(int nativeHandle) {
        if (core.tag(nativeHandle) == null) return NfcWire.ERR_CONNECT;
        return status(NfcWire.OP_TAG_CONNECT, req(nativeHandle).u8(0).build());      // technology 0: reconnect what is connected
    }

    @Override public int[] getTechList(int nativeHandle) {
        NfcCore.TagInfo ti = core.tag(nativeHandle);
        return ti != null ? ti.techs : null;
    }

    @Override public boolean isNdef(int nativeHandle) {
        NfcCore.TagInfo ti = core.tag(nativeHandle);
        return ti != null && ti.hasNdef;
    }

    @Override public boolean isPresent(int nativeHandle) {
        if (core.tag(nativeHandle) == null) return false;
        return status(NfcWire.OP_PRESENT, req(nativeHandle).build()) == NfcWire.OK;
    }

    @Override public TransceiveResult transceive(int nativeHandle, byte[] data, boolean raw) {
        if (core.tag(nativeHandle) == null) return new TransceiveResult(TransceiveResult.RESULT_TAGLOST, null);
        NfcLink.Result r = core.link.request(NfcWire.OP_TRANSCEIVE, req(nativeHandle).u8(raw ? 1 : 0).blob32(data != null ? data : new byte[0]).build());
        if (r.status == NfcWire.OK) {
            try {
                NfcWire.Rd rd = new NfcWire.Rd(r.data);
                return new TransceiveResult(TransceiveResult.RESULT_SUCCESS, rd.bytes(rd.i32()));
            } catch (RuntimeException e) {
                return new TransceiveResult(TransceiveResult.RESULT_FAILURE, null);
            }
        }
        if (r.status == NfcWire.ERR_TAGLOST) return new TransceiveResult(TransceiveResult.RESULT_TAGLOST, null);
        if (r.status == NfcWire.ERR_TOO_LONG) return new TransceiveResult(TransceiveResult.RESULT_EXCEEDED_LENGTH, null);
        return new TransceiveResult(TransceiveResult.RESULT_FAILURE, null);
    }

    @Override public NdefMessage ndefRead(int nativeHandle) {
        NfcCore.TagInfo ti = core.tag(nativeHandle);
        if (ti == null) return null;
        NfcLink.Result r = core.link.request(NfcWire.OP_NDEF_READ, req(nativeHandle).build());
        if (!r.ok()) return ti.message;
        try {
            NfcWire.Rd rd = new NfcWire.Rd(r.data);
            int n = rd.i32();
            if (n < 0) return null;
            return new NdefMessage(rd.bytes(n));
        } catch (FormatException e) {
            return null;
        } catch (RuntimeException e) {
            return ti.message;
        }
    }

    @Override public int ndefWrite(int nativeHandle, NdefMessage msg) {
        if (core.tag(nativeHandle) == null || msg == null) return NfcWire.ERR_INVALID;
        int st = status(NfcWire.OP_NDEF_WRITE, req(nativeHandle).blob32(msg.toByteArray()).build());
        if (st == NfcWire.OK) { NfcCore.TagInfo ti = core.tag(nativeHandle); if (ti != null) ti.message = msg; }
        return st;
    }

    @Override public int ndefMakeReadOnly(int nativeHandle) {
        int st = status(NfcWire.OP_NDEF_READONLY, req(nativeHandle).build());
        if (st == NfcWire.OK) { NfcCore.TagInfo ti = core.tag(nativeHandle); if (ti != null) ti.ndefWritable = false; }
        return st;
    }

    @Override public boolean ndefIsWritable(int nativeHandle) {
        NfcCore.TagInfo ti = core.tag(nativeHandle);
        return ti != null && ti.ndefWritable;
    }

    @Override public int formatNdef(int nativeHandle, byte[] key) {
        return status(NfcWire.OP_NDEF_FORMAT, req(nativeHandle).blob32(key != null ? key : new byte[0]).build());
    }

    @Override public Tag rediscover(int nativeHandle) {
        NfcCore.TagInfo ti = core.tag(nativeHandle);
        return ti != null ? ti.tag : null;
    }

    @Override public int setTimeout(int technology, int timeout) {
        synchronized (timeouts) { timeouts.put(technology, timeout); }
        return NfcWire.OK;
    }

    @Override public int getTimeout(int technology) {
        synchronized (timeouts) { Integer t = timeouts.get(technology); return t != null ? t : 618; }
    }

    @Override public void resetTimeouts() { synchronized (timeouts) { timeouts.clear(); } }

    @Override public boolean canMakeReadOnly(int ndefType) { return ndefType == 1 || ndefType == 2 || ndefType == 4; }

    @Override public int getMaxTransceiveLength(int technology) {
        switch (technology) {
            case NfcWire.T_NFC_A: case NfcWire.T_NFC_B: case NfcWire.T_NFC_V: return 253;
            case NfcWire.T_NFC_F: return 252;
            case NfcWire.T_ISO_DEP: return 261;
            case NfcWire.T_MIFARE_CLASSIC: return 16;
            case NfcWire.T_MIFARE_ULTRALIGHT: return 64;
            default: return 253;
        }
    }

    @Override public boolean getExtendedLengthApdusSupported() { return false; }

    // Android 13: the framework asks whether a cached Tag still matches the field
    public boolean isTagUpToDate(long cookie) { return core.tag((int) cookie) != null; }
}
