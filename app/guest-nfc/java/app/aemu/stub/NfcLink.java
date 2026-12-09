package app.aemu.stub;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Client of the host NFC bridge. Requests block until their RESP arrives; host events go to the {@link Listener} on one
 * ordered worker, so a listener may itself send requests. Reconnects for as long as the process lives: the bridge only
 * exists while the VM setting is on.
 */
final class NfcLink {
    interface Listener {
        void onConnected(boolean emulated, boolean hostNfc);
        void onDisconnected();
        void onEvent(int op, byte[] payload);
    }

    static final class Result {
        final int status;
        final byte[] data;
        Result(int status, byte[] data) { this.status = status; this.data = data; }
        boolean ok() { return status == NfcWire.OK; }
    }

    private static final class Pending {
        final CountDownLatch done = new CountDownLatch(1);
        volatile Result result;
    }

    private static final class Frame {
        final int op, id;
        final byte[] payload;
        Frame(int op, int id, byte[] payload) { this.op = op; this.id = id; this.payload = payload; }
    }

    private final Listener listener;
    private final Object writeLock = new Object();
    private final Map<Integer, Pending> pending = new HashMap<Integer, Pending>();
    private final ExecutorService events = Executors.newSingleThreadExecutor();
    private int nextId = 1;
    private volatile OutputStream out;
    private volatile boolean connected;

    NfcLink(Listener listener) { this.listener = listener; }

    boolean isConnected() { return connected; }

    void start() {
        Thread t = new Thread("aemu-nfc-host") {
            @Override public void run() { loop(); }
        };
        t.setDaemon(true);
        t.start();
    }

    private void loop() {
        long backoff = 1000;
        while (true) {
            LocalSocket s = null;
            try {
                s = new LocalSocket();
                s.connect(new LocalSocketAddress(NfcWire.SOCKET, LocalSocketAddress.Namespace.FILESYSTEM));
                InputStream in = s.getInputStream();
                out = s.getOutputStream();
                int helloId = allocId();
                send(NfcWire.OP_HELLO, helloId, new NfcWire.Wr().bytes(new byte[]{'N', 'F', 'P', '1'}).u8(1).build());
                Frame f;
                do {
                    f = readFrame(in);
                    if (f == null) throw new EOFException("closed during HELLO");
                } while (!(f.op == NfcWire.OP_RESP && f.id == helloId));
                NfcWire.Rd r = new NfcWire.Rd(f.payload);
                int status = r.i32();
                if (status != NfcWire.OK) throw new IOException("HELLO refused: " + status);
                final boolean emulated = r.u8() != 0;
                final boolean hostNfc = r.u8() != 0;
                connected = true;
                backoff = 1000;
                events.execute(new Runnable() {
                    public void run() { try { listener.onConnected(emulated, hostNfc); } catch (Throwable e) { NfcLog.w("onConnected failed", e); } }
                });
                while ((f = readFrame(in)) != null) {
                    if (f.op == NfcWire.OP_RESP) { complete(f); continue; }
                    final int op = f.op;
                    final byte[] payload = f.payload;
                    events.execute(new Runnable() {
                        public void run() {
                            try { listener.onEvent(op, payload); } catch (Throwable e) { NfcLog.w("event 0x" + Integer.toHexString(op) + " failed", e); }
                        }
                    });
                }
            } catch (Throwable e) {
                if (connected) NfcLog.i("host link lost: " + e);
            } finally {
                boolean was = connected;
                connected = false;
                out = null;
                failAll();
                if (s != null) try { s.close(); } catch (IOException ignored) { }
                if (was) events.execute(new Runnable() { public void run() { try { listener.onDisconnected(); } catch (Throwable ignored) { } } });
            }
            try { Thread.sleep(backoff); } catch (InterruptedException ignored) { }
            if (backoff < 5000) backoff += 1000;
        }
    }

    /** Sends a request and waits for its reply; never throws, a dead link answers ENODEV. */
    Result request(int op, byte[] payload, long timeoutMs) {
        if (!connected) return new Result(NfcWire.ENODEV, new byte[0]);
        int id = allocId();
        Pending p = new Pending();
        synchronized (pending) { pending.put(id, p); }
        try {
            send(op, id, payload);
            if (!p.done.await(timeoutMs, TimeUnit.MILLISECONDS)) return new Result(NfcWire.ETIMEDOUT, new byte[0]);
            return p.result != null ? p.result : new Result(NfcWire.ENODEV, new byte[0]);
        } catch (Throwable e) {
            return new Result(NfcWire.ERR_IO, new byte[0]);
        } finally {
            synchronized (pending) { pending.remove(id); }
        }
    }

    Result request(int op, byte[] payload) { return request(op, payload, 10000); }

    private int allocId() {
        synchronized (pending) { int id = nextId++; if (nextId <= 0 || nextId == 0x7fffffff) nextId = 1; return id; }
    }

    private void send(int op, int id, byte[] payload) throws IOException {
        if (payload.length + 5 > NfcWire.MAX_FRAME) throw new IOException("frame too large");
        byte[] b = new byte[9 + payload.length];
        NfcWire.put32(b, 0, 5 + payload.length);
        b[4] = (byte) op;
        NfcWire.put32(b, 5, id);
        System.arraycopy(payload, 0, b, 9, payload.length);
        OutputStream o = out;
        if (o == null) throw new IOException("not connected");
        synchronized (writeLock) { o.write(b); o.flush(); }
    }

    private void complete(Frame f) {
        Pending p;
        synchronized (pending) { p = pending.get(f.id); }
        if (p == null) return;
        try {
            NfcWire.Rd r = new NfcWire.Rd(f.payload);
            int status = r.i32();
            p.result = new Result(status, r.rest());
        } catch (Throwable e) {
            p.result = new Result(NfcWire.ERR_IO, new byte[0]);
        }
        p.done.countDown();
    }

    private void failAll() {
        synchronized (pending) {
            for (Pending p : pending.values()) { p.result = new Result(NfcWire.ENODEV, new byte[0]); p.done.countDown(); }
        }
    }

    private static Frame readFrame(InputStream in) throws IOException {
        int first = in.read();
        if (first < 0) return null;
        byte[] head = new byte[4];
        head[0] = (byte) first;
        readFully(in, head, 1, 3);
        long len = NfcWire.get32(head, 0) & 0xffffffffL;
        if (len < 5 || len > NfcWire.MAX_FRAME) throw new IOException("bad frame length " + len);
        byte[] body = new byte[(int) len];
        readFully(in, body, 0, body.length);
        byte[] payload = new byte[body.length - 5];
        System.arraycopy(body, 5, payload, 0, payload.length);
        return new Frame(body[0] & 255, NfcWire.get32(body, 1), payload);
    }

    private static void readFully(InputStream in, byte[] b, int off, int n) throws IOException {
        int done = 0;
        while (done < n) {
            int k = in.read(b, off + done, n - done);
            if (k < 0) throw new EOFException("stream ended inside a frame");
            done += k;
        }
    }
}
