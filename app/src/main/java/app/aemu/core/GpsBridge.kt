/* Added for AEmulator Plus (2026-12-06): emulated GPS. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import android.net.LocalSocket
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import app.aemu.core.GpsProtocol as G
import app.aemu.core.BluetoothProtocol as P

/** One line of the GPS manager's activity list. */
class GpsLogEntry(val time: Long, val text: String)

/**
 * The host half of the emulated GPS (docs/emulated-gps.md). The guest's GPS receiver (native/gnsshal: a HAL the guest's own
 * location service loads) connects to /dev/aemu_gps; this class tells it where the guest is. The position can be changed at any moment, while the VM runs: [setFix] (typed in, picked on
 * the map), or [startMoving], which walks the position along a heading at a speed, once a second. The last position is stored
 * with the VM ([save]) and is where the next boot starts.
 */
class GpsBridge(
    paths: VmPaths,
    private val enabled: () -> Boolean,
    start: GpsFix,
    private val save: (GpsFix) -> Unit,
    private val log: (String) -> Unit,
) {
    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val server = UnixServer(File(paths.root, "dev/aemu_gps"), "gps") { socket -> serveClient(socket) }
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "gps-move").apply { isDaemon = true } }
    private var out: OutputStream? = null
    private var client: LocalSocket? = null
    private var walk: ScheduledFuture<*>? = null
    private var lastSaved = 0L

    @Volatile var fix: GpsFix = start
        private set
    /** satellites in view: off = the guest gets no fixes (a tunnel, indoors) */
    @Volatile var signal: Boolean = true
        private set
    @Volatile var moving: Boolean = false
        private set
    /** heading and speed of the movement in progress (or the last one) */
    @Volatile var heading: Float = 0f
        private set
    @Volatile var speed: Float = GpsEmu.Pace.WALK.mps
        private set
    @Volatile var guestLinked = false
        private set
    @Volatile var guestState: Int = -1
        private set
    @Volatile var guestMessage: String = ""
        private set

    private val log0 = ArrayList<GpsLogEntry>()
    val entries: List<GpsLogEntry> get() = synchronized(log0) { ArrayList(log0) }
    val serving: Boolean get() = server.running

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    private fun changed() { main.post { listeners.forEach { it() } } }

    private fun note(text: String) {
        synchronized(log0) { log0 += GpsLogEntry(System.currentTimeMillis(), text); if (log0.size > MAX_LOG) log0.subList(0, log0.size - MAX_LOG).clear() }
        changed()
    }

    fun clearLog() { synchronized(log0) { log0.clear() }; changed() }

    // ---- lifecycle -------------------------------------------------------------------------------------------

    fun serve(): Boolean {
        if (!enabled()) return false
        val ok = server.start(log)
        log("gps: bridge ${if (ok) "ready" else "unavailable"}, start position ${fix.encode()}")
        if (ok) note("bridge ready, position ${GpsGeo.format(fix.lat, fix.lon)}")
        return ok
    }

    fun stop() {
        stopWalking()
        runCatching { saveNow() }
        server.stop()
        val c = synchronized(lock) { client.also { client = null; out = null } }
        runCatching { c?.close() }
        guestLinked = false
        guestState = -1
        guestMessage = ""
        changed()
    }

    // ---- what the guest is told -------------------------------------------------------------------------------

    /** Puts the guest at [f] now. A manual change ends a movement in progress. */
    fun setFix(f: GpsFix, why: String = "position set") {
        if (!f.valid) return
        if (moving) stopWalking()
        place(f.copy(speed = -1f, bearing = -1f))
        note("$why: ${GpsGeo.format(f.lat, f.lon)}, accuracy ${f.accuracy.toInt()} m")
        saveNow()
    }

    private fun place(f: GpsFix) {
        fix = f
        sendEvent(G.EV_FIX, G.encodeFix(f))
        changed()
    }

    fun setSignal(on: Boolean) {
        if (signal == on) return
        signal = on
        sendEvent(G.EV_SIGNAL, BtWriter().u8(if (on) 1 else 0).build())
        note(if (on) "GPS signal on" else "GPS signal off: the guest gets no fixes")
        changed()
    }

    // ---- movement --------------------------------------------------------------------------------------------

    /** Moves the guest along [headingDeg] at [metersPerSecond], a step every second, until [stopMoving] or a manual position. */
    fun startMoving(headingDeg: Float, metersPerSecond: Float) {
        if (metersPerSecond <= 0f) { stopMoving(); return }
        val h = ((headingDeg % 360f) + 360f) % 360f
        synchronized(lock) {
            walk?.cancel(false)
            heading = h; speed = metersPerSecond; moving = true
            walk = timer.scheduleAtFixedRate({ step() }, 0, STEP_MS, TimeUnit.MILLISECONDS)
        }
        note("moving: heading ${h.toInt()}°, ${"%.1f".format(metersPerSecond * 3.6f)} km/h")
        changed()
    }

    fun stopMoving() {
        if (!moving) return
        stopWalking()
        place(fix.copy(speed = 0f))
        note("movement stopped at ${GpsGeo.format(fix.lat, fix.lon)}")
        saveNow()
    }

    private fun stopWalking() {
        synchronized(lock) { walk?.cancel(false); walk = null; moving = false }
        changed()
    }

    private fun step() {
        try {
            if (!moving) return
            val f = fix
            val (la, lo) = GpsGeo.destination(f.lat, f.lon, heading.toDouble(), speed * STEP_MS / 1000.0)
            place(f.copy(lat = la, lon = lo, speed = speed, bearing = heading))
            // the stored position follows a long walk, but not on every step
            val now = System.currentTimeMillis()
            if (now - lastSaved > SAVE_EVERY_MS) saveNow()
        } catch (e: Throwable) { log("gps: step failed: $e") }
    }

    private fun saveNow() {
        lastSaved = System.currentTimeMillis()
        runCatching { save(fix) }.onFailure { log("gps: cannot store the position: ${it.message}") }
    }

    // ---- the guest connection -------------------------------------------------------------------------------

    private fun serveClient(socket: LocalSocket) {
        val os = socket.outputStream
        synchronized(lock) { runCatching { client?.close() }; client = socket; out = os }
        try {
            val input = socket.inputStream
            while (true) {
                val frame = P.read(input) ?: break
                when (frame.op) {
                    G.OP_HELLO -> handleHello(frame)
                    G.OP_STATUS -> handleStatus(frame)
                    else -> reply(frame.id, G.ERR_INVALID)
                }
            }
        } catch (e: Exception) {
            log("gps: guest connection ended: ${e.message}")
        } finally {
            synchronized(lock) { if (client === socket) { client = null; out = null } }
            guestLinked = false
            changed()
        }
    }

    private fun handleHello(f: P.Frame) {
        val ok = f.payload.size >= 5 && f.payload.copyOfRange(0, 4).contentEquals(G.MAGIC) && (f.payload[4].toInt() and 255) == G.VERSION
        if (!ok) { reply(f.id, G.ERR_INVALID); return }
        val api = if (f.payload.size >= 6) f.payload[5].toInt() and 255 else 0
        guestLinked = true
        reply(f.id, G.OK, BtWriter().u8(G.PROV_GPS).u8(if (signal) 1 else 0).build())
        note("guest GPS receiver connected" + if (api > 0) " (API $api)" else "")
        sendEvent(G.EV_FIX, G.encodeFix(fix))
        changed()
    }

    private fun handleStatus(f: P.Frame) {
        val r = BtReader(f.payload)
        val st = r.u8()
        val msg = runCatching { r.string() }.getOrDefault("")
        val changedState = st != guestState || msg != guestMessage
        guestState = st; guestMessage = msg
        reply(f.id, G.OK)
        // the position text changes with every report: only state changes and errors are worth a line
        if (changedState && (st != G.ST_ACTIVE || guestMessage.startsWith("reporting").not())) note("guest: $msg")
        changed()
    }

    private fun reply(id: Int, status: Int, data: ByteArray = ByteArray(0)) = write(P.Frame(G.OP_RESP, id, BtWriter().i32(status).bytes(data).build()))

    private fun sendEvent(op: Int, payload: ByteArray) = write(P.Frame(op, 0, payload))

    private fun write(frame: P.Frame) {
        val os = synchronized(lock) { out } ?: return
        val bytes = P.encode(frame)
        try { synchronized(os) { os.write(bytes); os.flush() } } catch (e: Exception) { log("gps: write failed: ${e.message}") }
    }

    companion object {
        private const val MAX_LOG = 200
        private const val STEP_MS = 1000L
        private const val SAVE_EVERY_MS = 10_000L
    }
}
