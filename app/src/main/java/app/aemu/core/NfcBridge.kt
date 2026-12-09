/* Added for AEmulator Plus (2026-12-05): emulated NFC. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import android.app.Activity
import android.content.Context
import android.net.LocalSocket
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import app.aemu.core.NfcProtocol as N
import app.aemu.core.BluetoothProtocol as P

/** Where the guest's tags come from. */
enum class NfcMode(val id: String) {
    /** Fully emulated: the NFC manager composes virtual tags and shows what the guest does to them. */
    EMULATED("emulated"),
    /** The phone's own NFC reader supplies the tags, and the guest's reads, writes and commands go to the real tag. */
    HOST("host");

    companion object { fun byId(id: String?) = entries.firstOrNull { it.id == id } ?: EMULATED }
}

/** One line of the manager's activity log. */
class NfcLogEntry(val time: Long, val kind: Kind, val text: String) {
    /** FROM_GUEST: output of the guest (what it wrote, sent or asked); TO_GUEST: input the host gave it. */
    enum class Kind { FROM_GUEST, TO_GUEST, INFO }
}

enum class HostNfcState { NO_HARDWARE, OFF, ON }

/**
 * The host half of the emulated NFC (docs/emulated-nfc.md). The guest's NFC service (aemu-nfc.jar) talks to
 * /dev/aemu_nfc; this class answers from the current tag, which is a virtual one made in the NFC manager ([NfcMode.EMULATED])
 * or one the phone's reader found ([NfcMode.HOST]). One guest connection at a time; one tag at a time, as with a phone held
 * against a card. Everything the guest does is also written to [entries], which the manager shows.
 */
class NfcBridge(
    private val ctx: Context,
    paths: VmPaths,
    private val enabled: () -> Boolean,
    startMode: NfcMode,
    private val saveMode: (NfcMode) -> Unit,
    private val log: (String) -> Unit,
) {
    private val lock = Any()
    private val pool: ExecutorService = Executors.newCachedThreadPool { r -> Thread(r, "nfc-req").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val server = UnixServer(File(paths.root, "dev/aemu_nfc"), "nfc") { socket -> serveClient(socket) }
    private var out: OutputStream? = null
    private var client: LocalSocket? = null
    private var activity: Activity? = null
    private var readerOn = false
    private var nextHandle = 1

    @Volatile var mode: NfcMode = startMode
        private set
    @Volatile var guestLinked = false
        private set
    /** the guest's adapter state as it last reported it (null = nothing heard yet) */
    @Volatile var guestEnabled: Boolean? = null
        private set
    @Volatile var tag: NfcTagSource? = null
        private set
    @Volatile private var tagHandle = 0
    /** host mode: let the guest write to the phone's real tags (never persisted; off at every boot) */
    @Volatile var allowHostWrites = false

    private val log0 = ArrayList<NfcLogEntry>()
    val entries: List<NfcLogEntry> get() = synchronized(log0) { ArrayList(log0) }
    val serving: Boolean get() = server.running

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    private fun changed() { main.post { listeners.forEach { it() } } }

    private fun note(kind: NfcLogEntry.Kind, text: String) {
        synchronized(log0) { log0 += NfcLogEntry(System.currentTimeMillis(), kind, text); if (log0.size > MAX_LOG) log0.subList(0, log0.size - MAX_LOG).clear() }
        changed()
    }

    fun clearLog() { synchronized(log0) { log0.clear() }; changed() }

    val hostState: HostNfcState get() {
        val a = NfcAdapter.getDefaultAdapter(ctx) ?: return HostNfcState.NO_HARDWARE
        return if (a.isEnabled) HostNfcState.ON else HostNfcState.OFF
    }

    // ---- lifecycle -------------------------------------------------------------------------------------------

    fun serve(): Boolean {
        if (!enabled()) return false
        val ok = server.start(log)
        log("nfc: bridge ${if (ok) "ready" else "unavailable"}, mode ${mode.id}, phone NFC ${hostState.name.lowercase()}")
        if (ok) note(NfcLogEntry.Kind.INFO, "bridge ready (${mode.id} mode)")
        applyReader()
        return ok
    }

    fun stop() {
        synchronized(lock) { tag?.close(); tag = null; tagHandle = 0 }
        disableReader()
        server.stop()
        val c = synchronized(lock) { client.also { client = null; out = null } }
        runCatching { c?.close() }
        guestLinked = false
        guestEnabled = null
        changed()
    }

    // ---- mode, tags ------------------------------------------------------------------------------------------

    fun setMode(m: NfcMode) {
        if (m == mode) return
        removeTag()
        mode = m
        runCatching { saveMode(m) }
        note(NfcLogEntry.Kind.INFO, "mode: ${m.id}")
        applyReader()
        changed()
    }

    /** Puts [src] in front of the guest (replacing the tag that was there). */
    fun presentTag(src: NfcTagSource) {
        val handle: Int
        synchronized(lock) {
            tag?.let { old -> sendEvent(N.EV_TAG_LOST, BtWriter().i32(tagHandle).build()); old.close() }
            handle = nextHandle++
            tag = src; tagHandle = handle
        }
        note(NfcLogEntry.Kind.TO_GUEST, "tag in range: ${src.label}, uid ${src.uid.hex()}, ${src.techs.joinToString(" ") { N.techName(it) }}")
        sendEvent(N.EV_TAG, encodeTag(handle, src))
        if (src is HostTag) watch(src)
    }

    fun removeTag() {
        val gone: NfcTagSource?
        val handle: Int
        synchronized(lock) { gone = tag; handle = tagHandle; tag = null; tagHandle = 0 }
        if (gone == null) return
        gone.close()
        sendEvent(N.EV_TAG_LOST, BtWriter().i32(handle).build())
        note(NfcLogEntry.Kind.TO_GUEST, "tag removed")
    }

    /** A tap: the tag comes into range and leaves again after [holdMs]. */
    fun tap(src: NfcTagSource, holdMs: Long = 1500) {
        presentTag(src)
        main.postDelayed({ if (tag === src) removeTag() }, holdMs)
    }

    fun setGuestAdapter(on: Boolean) = sendEvent(N.EV_ENABLE, BtWriter().u8(if (on) 1 else 0).build())

    /** Beam: a peer is in range, the guest hands over the foreground app's push message (it shows up as output). */
    fun beamPeer() { note(NfcLogEntry.Kind.TO_GUEST, "Beam peer in range"); sendEvent(N.EV_BEAM_PEER, ByteArray(0)) }

    fun beamReceive(ndef: ByteArray) {
        note(NfcLogEntry.Kind.TO_GUEST, "Beam message: ${NdefTools.describe(ndef)}")
        sendEvent(N.EV_BEAM_RX, BtWriter().blob32(ndef).build())
    }

    // ---- the phone's own reader (host mode) -----------------------------------------------------------------

    fun attach(a: Activity) { synchronized(lock) { activity = a }; applyReader() }
    fun detach(a: Activity) { synchronized(lock) { if (activity === a) activity = null }; disableReader() }

    private val readerCallback = NfcAdapter.ReaderCallback { t: Tag -> onPhoneTag(t) }

    private fun applyReader() {
        val a = synchronized(lock) { activity }
        if (a == null || !server.running || mode != NfcMode.HOST) { disableReader(); return }
        val adapter = NfcAdapter.getDefaultAdapter(ctx)
        if (adapter == null) { note(NfcLogEntry.Kind.INFO, "this phone has no NFC reader"); return }
        if (!adapter.isEnabled) { note(NfcLogEntry.Kind.INFO, "the phone's NFC is switched off"); return }
        if (readerOn) return
        val flags = NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_NFC_F or
            NfcAdapter.FLAG_READER_NFC_V or NfcAdapter.FLAG_READER_NFC_BARCODE
        runCatching {
            adapter.enableReaderMode(a, readerCallback, flags, Bundle())
            readerOn = true
            note(NfcLogEntry.Kind.INFO, "reading tags with the phone's NFC")
        }.onFailure { note(NfcLogEntry.Kind.INFO, "cannot start the phone's reader: ${it.message}") }
    }

    private fun disableReader() {
        if (!readerOn) return
        val a = synchronized(lock) { activity }
        readerOn = false
        runCatching { if (a != null) NfcAdapter.getDefaultAdapter(ctx)?.disableReaderMode(a) }
    }

    /** Re-evaluates the reader after the user came back from the system's NFC settings. */
    fun refreshHost() { disableReader(); applyReader(); changed() }

    private fun onPhoneTag(t: Tag) {
        if (mode != NfcMode.HOST) return
        pool.execute {
            runCatching { presentTag(HostTag(t, { allowHostWrites }, { note(NfcLogEntry.Kind.INFO, it) })) }
                .onFailure { note(NfcLogEntry.Kind.INFO, "tag not usable: ${it.message}") }
        }
    }

    private fun watch(src: HostTag) {
        Thread({
            while (tag === src) {
                try { Thread.sleep(PRESENCE_MS) } catch (_: InterruptedException) { return@Thread }
                if (tag !== src) return@Thread
                if (!src.present()) { if (tag === src) removeTag(); return@Thread }
            }
        }, "nfc-presence").apply { isDaemon = true; start() }
    }

    // ---- the guest connection -------------------------------------------------------------------------------

    private fun serveClient(socket: LocalSocket) {
        val os = socket.outputStream
        synchronized(lock) { runCatching { client?.close() }; client = socket; out = os }
        try {
            val input: InputStream = socket.inputStream
            while (true) {
                val frame = P.read(input) ?: break
                if (frame.op == N.OP_HELLO) { handleHello(frame); continue }
                pool.execute {
                    val (status, data) = try { handle(frame) } catch (e: Exception) { log("nfc: request 0x${frame.op.toString(16)} failed: $e"); N.ERR_IO to ByteArray(0) }
                    reply(frame.id, status, data)
                }
            }
        } catch (e: Exception) {
            log("nfc: guest connection ended: ${e.message}")
        } finally {
            synchronized(lock) { if (client === socket) { client = null; out = null } }
            guestLinked = false
            changed()
        }
    }

    private fun handleHello(f: P.Frame) {
        val ok = f.payload.size >= 5 && f.payload.copyOfRange(0, 4).contentEquals(N.MAGIC) && (f.payload[4].toInt() and 255) == N.VERSION
        if (!ok) { reply(f.id, N.ERR_INVALID, ByteArray(0)); return }
        guestLinked = true
        reply(f.id, N.OK, BtWriter().u8(if (mode == NfcMode.EMULATED) 1 else 0).u8(if (hostState != HostNfcState.NO_HARDWARE) 1 else 0).build())
        note(NfcLogEntry.Kind.INFO, "guest NFC service connected")
        // a tag that was already in range when the guest (re)started
        val (src, h) = synchronized(lock) { tag to tagHandle }
        if (src != null) sendEvent(N.EV_TAG, encodeTag(h, src))
    }

    private fun reply(id: Int, status: Int, data: ByteArray) = write(P.Frame(N.OP_RESP, id, BtWriter().i32(status).bytes(data).build()))

    private fun sendEvent(op: Int, payload: ByteArray) = write(P.Frame(op, 0, payload))

    private fun write(frame: P.Frame) {
        val os = synchronized(lock) { out } ?: return
        val bytes = P.encode(frame)
        try { synchronized(os) { os.write(bytes); os.flush() } } catch (e: Exception) { log("nfc: write failed: ${e.message}") }
    }

    /** The tag the guest means by [handle], or null when it is gone (a stale handle is a lost tag). */
    private fun tagFor(handle: Int): NfcTagSource? = synchronized(lock) { if (handle == tagHandle) tag else null }

    private fun handle(f: P.Frame): Pair<Int, ByteArray> {
        val r = BtReader(f.payload)
        val none = ByteArray(0)
        when (f.op) {
            N.OP_STATE -> {
                val on = r.u8() != 0
                guestEnabled = on
                note(NfcLogEntry.Kind.FROM_GUEST, "NFC ${if (on) "switched on" else "switched off"} in the guest")
                return N.OK to none
            }
            N.OP_PUSH -> {
                val msg = r.blob32() ?: return N.ERR_INVALID to none
                note(NfcLogEntry.Kind.FROM_GUEST, "Beam push: ${NdefTools.describe(msg)}  [${msg.hex()}]")
                return N.OK to none
            }
        }
        val handle = r.i32()
        val src = tagFor(handle) ?: return N.ERR_TAGLOST to none
        return when (f.op) {
            N.OP_TAG_CONNECT -> {
                val tech = r.u8()
                val st = src.connect(tech)
                if (tech != 0) note(NfcLogEntry.Kind.FROM_GUEST, "connect ${N.techName(tech)}" + if (st != N.OK) " failed ($st)" else "")
                st to none
            }
            N.OP_TAG_CLOSE -> { src.close(); N.OK to none }
            N.OP_TRANSCEIVE -> {
                r.u8()
                val cmd = r.blob32() ?: ByteArray(0)
                val (st, rsp) = src.transceive(cmd)
                note(NfcLogEntry.Kind.FROM_GUEST, "command ${cmd.hex()}")
                note(NfcLogEntry.Kind.TO_GUEST, if (st == N.OK) "response ${rsp.hex().ifEmpty { "(empty)" }}" else "no response ($st)")
                st to BtWriter().blob32(rsp).build()
            }
            N.OP_NDEF_READ -> {
                val m = src.ndefRead()
                note(NfcLogEntry.Kind.FROM_GUEST, "NDEF read: ${NdefTools.describe(m)}")
                N.OK to BtWriter().blob32(m).build()
            }
            N.OP_NDEF_WRITE -> {
                val m = r.blob32() ?: return N.ERR_INVALID to none
                val st = src.ndefWrite(m)
                note(NfcLogEntry.Kind.FROM_GUEST, "NDEF write: ${NdefTools.describe(m)}  [${m.hex()}]" + if (st != N.OK) " - failed ($st)" else "")
                st to none
            }
            N.OP_NDEF_READONLY -> { val st = src.makeReadOnly(); note(NfcLogEntry.Kind.FROM_GUEST, "make read-only" + if (st != N.OK) " - refused ($st)" else ""); st to none }
            N.OP_NDEF_FORMAT -> { val st = src.format(); note(NfcLogEntry.Kind.FROM_GUEST, "format NDEF" + if (st != N.OK) " - refused ($st)" else ""); st to none }
            N.OP_PRESENT -> (if (src.present()) N.OK else N.ERR_TAGLOST) to none
            else -> N.ERR_NOT_SUPPORTED to none
        }
    }

    companion object {
        private const val MAX_LOG = 400
        private const val PRESENCE_MS = 500L
    }
}
