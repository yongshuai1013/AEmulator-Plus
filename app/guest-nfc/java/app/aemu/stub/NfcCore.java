package app.aemu.stub;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.nfc.FormatException;
import android.nfc.NdefMessage;
import android.nfc.NdefRecord;
import android.nfc.Tag;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcelable;

import org.xmlpull.v1.XmlPullParser;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The guest NFC stack in miniature: the adapter state, the tags the host presented, and what the platform NfcService does
 * with a tag - hand it to a reader-mode app, to the foreground app, or start the activity that registered for it.
 * The host decides where tags come from (a virtual tag from the NFC manager, or the phone's own reader).
 */
final class NfcCore implements NfcLink.Listener {
    static final int STATE_OFF = 1, STATE_TURNING_ON = 2, STATE_ON = 3, STATE_TURNING_OFF = 4;

    static final String ACTION_NDEF = "android.nfc.action.NDEF_DISCOVERED", ACTION_TECH = "android.nfc.action.TECH_DISCOVERED",
            ACTION_TAG = "android.nfc.action.TAG_DISCOVERED", ACTION_STATE = "android.nfc.action.ADAPTER_STATE_CHANGED";
    static final String EXTRA_TAG = "android.nfc.extra.TAG", EXTRA_ID = "android.nfc.extra.ID",
            EXTRA_NDEF = "android.nfc.extra.NDEF_MESSAGES", EXTRA_STATE = "android.nfc.extra.ADAPTER_STATE";
    static final int READER_NFC_A = 1, READER_NFC_B = 2, READER_NFC_F = 4, READER_NFC_V = 8;

    /** What the host said about one tag when it appeared. */
    static final class TagInfo {
        int handle;
        byte[] id;
        int[] techs;
        boolean hasNdef;
        boolean ndefWritable;
        int ndefType;
        Tag tag;
        NdefMessage message;
        Bundle[] extras;

        boolean has(int tech) { for (int t : techs) if (t == tech) return true; return false; }
    }

    final NfcLink link = new NfcLink(this);
    final NfcTagService tagService = new NfcTagService(this);
    volatile int state = STATE_ON;
    volatile boolean ndefPush = true;
    volatile boolean emulated = true;

    private final Map<Integer, TagInfo> tags = new HashMap<Integer, TagInfo>();
    private IBinder readerToken;
    private Object readerCallback;
    private int readerFlags;
    private PendingIntent fgIntent;
    private IntentFilter[] fgFilters;
    private String[][] fgTech;
    private Object appCallback;

    void start() { link.start(); }

    // ---- NfcLink.Listener -------------------------------------------------------------------------------------

    @Override public void onConnected(boolean emulated, boolean hostNfc) {
        this.emulated = emulated;
        NfcLog.i("host bridge up, mode " + (emulated ? "emulated" : "host NFC") + (hostNfc ? "" : " (phone has no NFC)"));
        link.request(NfcWire.OP_STATE, new NfcWire.Wr().u8(state == STATE_ON ? 1 : 0).build());
    }

    @Override public void onDisconnected() {
        NfcLog.i("host bridge down");
        synchronized (tags) { tags.clear(); }
    }

    @Override public void onEvent(int op, byte[] payload) {
        NfcWire.Rd r = new NfcWire.Rd(payload);
        switch (op) {
            case NfcWire.EV_TAG: onTag(r); break;
            case NfcWire.EV_TAG_LOST: synchronized (tags) { tags.remove(r.i32()); } break;
            case NfcWire.EV_ENABLE: setState(r.u8() != 0); break;
            case NfcWire.EV_BEAM_PEER: onBeamPeer(); break;
            case NfcWire.EV_BEAM_RX: onBeamReceived(r.bytes(r.i32())); break;
            default: NfcLog.i("unknown event 0x" + Integer.toHexString(op));
        }
    }

    // ---- adapter state ---------------------------------------------------------------------------------------

    boolean setState(boolean on) {
        int target = on ? STATE_ON : STATE_OFF;
        if (state == target) return true;
        state = target;
        Intent i = new Intent(ACTION_STATE);
        i.putExtra(EXTRA_STATE, target);
        i.addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY);
        NfcSys.broadcast(i);
        link.request(NfcWire.OP_STATE, new NfcWire.Wr().u8(on ? 1 : 0).build());
        if (!on) synchronized (tags) { tags.clear(); }
        return true;
    }

    // ---- tags ------------------------------------------------------------------------------------------------

    TagInfo tag(int handle) { synchronized (tags) { return tags.get(handle); } }

    private void onTag(NfcWire.Rd r) {
        TagInfo ti = new TagInfo();
        ti.handle = r.i32();
        ti.id = r.blob8();
        int n = r.u8();
        ti.techs = new int[n];
        ti.extras = new Bundle[n];
        for (int i = 0; i < n; i++) {
            int tech = r.u8();
            NfcWire.Rd e = new NfcWire.Rd(r.bytes(r.u16()));
            ti.techs[i] = tech;
            ti.extras[i] = extrasFor(tech, e, ti);
        }
        ti.tag = buildTag(ti);
        if (ti.tag == null) { NfcLog.i("cannot build a Tag object on this framework"); return; }
        synchronized (tags) { tags.put(ti.handle, ti); }
        NfcLog.i("tag " + hex(ti.id) + " techs=" + ti.techs.length + (ti.message != null ? " ndef" : ""));
        if (state != STATE_ON) return;
        dispatch(ti);
    }

    private Bundle extrasFor(int tech, NfcWire.Rd e, TagInfo ti) {
        Bundle b = new Bundle();
        switch (tech) {
            case NfcWire.T_NFC_A: b.putByteArray("atqa", e.bytes(2)); b.putShort("sak", (short) e.u8()); break;
            case NfcWire.T_NFC_B: b.putByteArray("appdata", e.bytes(4)); b.putByteArray("protinfo", e.bytes(3)); break;
            case NfcWire.T_ISO_DEP: {
                byte[] hist = e.blob8(), hi = e.blob8();
                if (hist.length > 0) b.putByteArray("histbytes", hist);
                if (hi.length > 0) b.putByteArray("hiresp", hi);
                break;
            }
            case NfcWire.T_NFC_F: b.putByteArray("pmm", e.bytes(8)); b.putByteArray("systemcode", e.bytes(2)); break;
            case NfcWire.T_NFC_V: b.putByte("respflags", (byte) e.u8()); b.putByte("dsfid", (byte) e.u8()); break;
            case NfcWire.T_NDEF: {
                ti.hasNdef = true;
                ti.ndefType = e.u8();
                int max = e.i32();
                int cardState = e.u8();               // 1 read-only, 2 read/write, 3 unknown
                int len = e.i32();
                ti.ndefWritable = cardState == 2;
                b.putInt("ndefmaxlength", max);
                b.putInt("ndefcardstate", cardState);
                b.putInt("ndeftype", ti.ndefType);
                if (len >= 0) {
                    try {
                        ti.message = new NdefMessage(e.bytes(len));
                        b.putParcelable("ndefmsg", ti.message);
                    } catch (FormatException ex) { NfcLog.w("tag carries a malformed NDEF message", ex); }
                }
                break;
            }
            case NfcWire.T_NFC_BARCODE: b.putInt("barcodetype", e.i32()); break;
            default: break;                           // Mifare Classic / Ultralight / formatable: an empty Bundle is what the framework expects
        }
        return b;
    }

    private Tag buildTag(TagInfo ti) {
        try {
            for (Constructor<?> c : Tag.class.getDeclaredConstructors()) {
                Class<?>[] p = c.getParameterTypes();
                if (p.length < 5 || p[0] != byte[].class || p[1] != int[].class || p[2] != Bundle[].class) continue;
                Object[] a = new Object[p.length];
                a[0] = ti.id; a[1] = ti.techs; a[2] = ti.extras; a[3] = ti.handle;
                for (int i = 4; i < p.length; i++) a[i] = p[i] == long.class ? (Object) Long.valueOf(ti.handle) : tagService;
                c.setAccessible(true);
                return (Tag) c.newInstance(a);
            }
        } catch (Throwable e) {
            NfcLog.w("Tag constructor failed", e.getCause() != null ? e.getCause() : e);
        }
        return null;
    }

    // ---- app registrations (INfcAdapter) ---------------------------------------------------------------------

    synchronized void setReaderMode(IBinder token, Object callback, int flags) {
        if (readerToken != null && token != readerToken) { /* the previous owner is replaced, as the platform does */ }
        readerToken = callback != null ? token : null;
        readerCallback = callback;
        readerFlags = flags;
        if (callback != null && token != null) {
            try {
                token.linkToDeath(new IBinder.DeathRecipient() {
                    public void binderDied() { setReaderMode(null, null, 0); }
                }, 0);
            } catch (Throwable ignored) { }
        }
    }

    synchronized void setForeground(PendingIntent pi, IntentFilter[] filters, String[][] techLists) {
        fgIntent = pi;
        fgFilters = filters;
        fgTech = techLists;
    }

    synchronized void setAppCallback(Object cb) { appCallback = cb; }

    // ---- dispatch --------------------------------------------------------------------------------------------

    private void dispatch(TagInfo ti) {
        Object reader; int flags; PendingIntent fg; IntentFilter[] filters; String[][] fgTechLists;
        synchronized (this) { reader = readerCallback; flags = readerFlags; fg = fgIntent; filters = fgFilters; fgTechLists = fgTech; }
        if (reader != null) {
            if (readerMatches(ti, flags)) {
                try {
                    Method m = NfcSys.method(reader.getClass(), "onTagDiscovered");
                    if (m != null) m.invoke(reader, ti.tag);
                } catch (Throwable e) { NfcLog.w("reader callback failed", e.getCause() != null ? e.getCause() : e); }
            }
            return;
        }
        Context ctx = NfcSys.context();
        NdefMessage msg = ti.message;
        if (fg != null && ctx != null && tryForeground(ctx, ti, msg, fg, filters, fgTechLists)) return;
        if (ctx == null) { dispatchWithoutContext(ti); return; }
        String aar = msg != null ? androidAppRecord(msg) : null;
        if (msg != null && startIfResolved(ctx, ndefIntent(ti, msg), aar)) return;
        if (aar != null && launchPackage(ctx, ti, aar)) return;
        if (startTech(ctx, ti)) return;
        startIfResolved(ctx, tagIntent(ti), null);
    }

    private static boolean readerMatches(TagInfo ti, int flags) {
        int mask = flags & 0xf;
        if (mask == 0) return true;
        return ((mask & READER_NFC_A) != 0 && ti.has(NfcWire.T_NFC_A)) || ((mask & READER_NFC_B) != 0 && ti.has(NfcWire.T_NFC_B))
                || ((mask & READER_NFC_F) != 0 && ti.has(NfcWire.T_NFC_F)) || ((mask & READER_NFC_V) != 0 && ti.has(NfcWire.T_NFC_V));
    }

    private Intent baseIntent(String action, TagInfo ti) {
        Intent i = new Intent(action);
        i.putExtra(EXTRA_TAG, (Parcelable) ti.tag);
        i.putExtra(EXTRA_ID, ti.id);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }

    private Intent ndefIntent(TagInfo ti, NdefMessage msg) {
        Intent i = baseIntent(ACTION_NDEF, ti);
        i.putExtra(EXTRA_NDEF, new Parcelable[]{msg});
        applyNdefData(i, msg);
        return i;
    }

    private static void applyNdefData(Intent i, NdefMessage msg) {
        NdefRecord[] recs = msg.getRecords();
        if (recs == null || recs.length == 0) return;
        Uri uri = recs[0].toUri();
        String mime = recs[0].toMimeType();
        if (uri != null || mime != null) i.setDataAndType(uri, mime);
    }

    private Intent tagIntent(TagInfo ti) { return baseIntent(ACTION_TAG, ti); }

    private Intent techIntent(TagInfo ti) {
        Intent i = baseIntent(ACTION_TECH, ti);
        if (ti.message != null) i.putExtra(EXTRA_NDEF, new Parcelable[]{ti.message});
        return i;
    }

    private boolean tryForeground(Context ctx, TagInfo ti, NdefMessage msg, PendingIntent pi, IntentFilter[] filters, String[][] techLists) {
        try {
            if (msg != null) {
                Intent in = ndefIntent(ti, msg);
                if (in.getData() != null || in.getType() != null) {
                    if (filterMatch(in, filters, techLists != null)) { pi.send(ctx, -1, in); return true; }
                }
            }
            if (techMatch(ti, techLists)) { pi.send(ctx, -1, techIntent(ti)); return true; }
            Intent in = tagIntent(ti);
            if (filterMatch(in, filters, techLists != null)) { pi.send(ctx, -1, in); return true; }
        } catch (Throwable e) {
            NfcLog.w("foreground dispatch failed", e);
        }
        return false;
    }

    private static boolean filterMatch(Intent in, IntentFilter[] filters, boolean hasTechFilter) {
        if (filters != null) {
            for (IntentFilter f : filters) {
                if (f != null && f.match(in.getAction(), in.getType(), in.getScheme(), in.getData(), in.getCategories(), "NFC") >= 0) return true;
            }
            return false;
        }
        return !hasTechFilter;
    }

    private static boolean techMatch(TagInfo ti, String[][] lists) {
        if (lists == null) return false;
        List<String> have = new ArrayList<String>();
        for (int t : ti.techs) have.add(techName(t));
        for (String[] list : lists) if (list != null && have.containsAll(java.util.Arrays.asList(list))) return true;
        return false;
    }

    private boolean startIfResolved(Context ctx, Intent in, String aarPackage) {
        try {
            if (aarPackage != null) in.setPackage(aarPackage);
            List<ResolveInfo> hits = ctx.getPackageManager().queryIntentActivities(in, PackageManager.MATCH_DEFAULT_ONLY);
            if (hits == null || hits.isEmpty()) return false;
            ctx.startActivity(in);
            return true;
        } catch (Throwable e) {
            NfcLog.w("startActivity " + in.getAction() + " failed", e);
            return false;
        }
    }

    private boolean launchPackage(Context ctx, TagInfo ti, String pkg) {
        try {
            Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            if (launch == null) return false;
            launch.putExtra(EXTRA_TAG, (Parcelable) ti.tag);
            launch.putExtra(EXTRA_ID, ti.id);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(launch);
            return true;
        } catch (Throwable e) {
            NfcLog.w("launch " + pkg + " failed", e);
            return false;
        }
    }

    /** TECH_DISCOVERED: an activity matches when its nfc tech-list resource names only technologies the tag has. */
    private boolean startTech(Context ctx, TagInfo ti) {
        try {
            PackageManager pm = ctx.getPackageManager();
            Intent in = techIntent(ti);
            List<ResolveInfo> hits = pm.queryIntentActivities(in, PackageManager.MATCH_DEFAULT_ONLY);
            if (hits == null) return false;
            List<ActivityInfo> ok = new ArrayList<ActivityInfo>();
            for (ResolveInfo ri : hits) if (ri.activityInfo != null && activityMatches(pm, ri.activityInfo, ti)) ok.add(ri.activityInfo);
            if (ok.isEmpty()) return false;
            if (ok.size() == 1) in.setComponent(new ComponentName(ok.get(0).packageName, ok.get(0).name));
            ctx.startActivity(in);
            return true;
        } catch (Throwable e) {
            NfcLog.w("tech dispatch failed", e);
            return false;
        }
    }

    private static boolean activityMatches(PackageManager pm, ActivityInfo ai, TagInfo ti) {
        android.content.res.XmlResourceParser p = null;
        try {
            p = ai.loadXmlMetaData(pm, ACTION_TECH);
            if (p == null) return false;
            List<String> have = new ArrayList<String>();
            for (int t : ti.techs) have.add(techName(t));
            List<String> cur = null;
            boolean any = false;
            for (int ev = p.getEventType(); ev != XmlPullParser.END_DOCUMENT; ev = p.next()) {
                if (ev == XmlPullParser.START_TAG) {
                    String n = p.getName();
                    if ("tech-list".equals(n)) cur = new ArrayList<String>();
                    else if ("tech".equals(n) && cur != null) cur.add(p.nextText().trim());
                } else if (ev == XmlPullParser.END_TAG && "tech-list".equals(p.getName()) && cur != null) {
                    if (!cur.isEmpty() && have.containsAll(cur)) any = true;
                    cur = null;
                }
            }
            return any;
        } catch (Throwable e) {
            return false;
        } finally {
            if (p != null) p.close();
        }
    }

    /** No Context (see NfcSys.context): an NDEF URL or MIME type can still reach an app through the am command. */
    private void dispatchWithoutContext(TagInfo ti) {
        NdefMessage msg = ti.message;
        if (msg == null || msg.getRecords() == null || msg.getRecords().length == 0) return;
        Uri uri = msg.getRecords()[0].toUri();
        String mime = msg.getRecords()[0].toMimeType();
        StringBuilder sb = new StringBuilder("am start -a ").append(ACTION_NDEF);
        if (uri != null) sb.append(" -d '").append(uri.toString().replace("'", "")).append('\'');
        if (mime != null) sb.append(" -t '").append(mime.replace("'", "")).append('\'');
        if (uri != null || mime != null) NfcSys.exec(sb.toString());
    }

    private static String androidAppRecord(NdefMessage msg) {
        NdefRecord[] recs = msg.getRecords();
        if (recs == null) return null;
        for (NdefRecord r : recs) {
            if (r.getTnf() == NdefRecord.TNF_EXTERNAL_TYPE && "android.com:pkg".equals(new String(r.getType()))) {
                try { return new String(r.getPayload(), "UTF-8"); } catch (java.io.UnsupportedEncodingException e) { return null; }
            }
        }
        return null;
    }

    // ---- Beam (peer-to-peer NDEF push) ----------------------------------------------------------------------

    /** The host says a peer is in range: ask the foreground app for its message and hand it to the host. */
    void invokeBeam() { onBeamPeer(); }

    private void onBeamPeer() {
        Object cb;
        synchronized (this) { cb = appCallback; }
        if (cb == null || !ndefPush || state != STATE_ON) { NfcLog.i("beam peer ignored (no push message or Beam off)"); return; }
        try {
            Method m = NfcSys.method(cb.getClass(), "createBeamShareData");
            if (m == null) return;
            Object data = m.getParameterTypes().length == 0 ? m.invoke(cb) : m.invoke(cb, (byte) 0);
            NdefMessage msg = null;
            if (data != null) {
                Field f = data.getClass().getField("ndefMessage");
                msg = (NdefMessage) f.get(data);
            }
            if (msg == null) { NfcLog.i("app has no NDEF message to push"); return; }
            link.request(NfcWire.OP_PUSH, new NfcWire.Wr().blob32(msg.toByteArray()).build());
            Method done = NfcSys.method(cb.getClass(), "onNdefPushComplete");
            if (done != null) { if (done.getParameterTypes().length == 0) done.invoke(cb); else done.invoke(cb, (byte) 0); }
        } catch (Throwable e) {
            NfcLog.w("beam push failed", e.getCause() != null ? e.getCause() : e);
        }
    }

    /** A message pushed to the guest: dispatched like a tag's NDEF, without a Tag. */
    private void onBeamReceived(byte[] raw) {
        try {
            NdefMessage msg = new NdefMessage(raw);
            Context ctx = NfcSys.context();
            if (ctx == null || state != STATE_ON) return;
            Intent in = new Intent(ACTION_NDEF);
            in.putExtra(EXTRA_NDEF, new Parcelable[]{msg});
            in.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            applyNdefData(in, msg);
            startIfResolved(ctx, in, androidAppRecord(msg));
        } catch (Throwable e) {
            NfcLog.w("beam receive failed", e);
        }
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    static String techName(int t) {
        switch (t) {
            case NfcWire.T_NFC_A: return "android.nfc.tech.NfcA";
            case NfcWire.T_NFC_B: return "android.nfc.tech.NfcB";
            case NfcWire.T_ISO_DEP: return "android.nfc.tech.IsoDep";
            case NfcWire.T_NFC_F: return "android.nfc.tech.NfcF";
            case NfcWire.T_NFC_V: return "android.nfc.tech.NfcV";
            case NfcWire.T_NDEF: return "android.nfc.tech.Ndef";
            case NfcWire.T_NDEF_FORMATABLE: return "android.nfc.tech.NdefFormatable";
            case NfcWire.T_MIFARE_CLASSIC: return "android.nfc.tech.MifareClassic";
            case NfcWire.T_MIFARE_ULTRALIGHT: return "android.nfc.tech.MifareUltralight";
            case NfcWire.T_NFC_BARCODE: return "android.nfc.tech.NfcBarcode";
            default: return "tech" + t;
        }
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 255));
        return sb.toString();
    }
}
