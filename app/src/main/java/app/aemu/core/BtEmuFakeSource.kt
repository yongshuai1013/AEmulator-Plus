/* Added for AEmulator Plus, 2026-12-05: emulated Bluetooth (fake devices, VM-to-VM, selective host passthrough). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import app.aemu.core.BluetoothProtocol as P

/** One place the emulated adapter gets devices from: fake devices, other VMs, or the phone. */
internal interface BtEmuSource {
    fun owns(address: String): Boolean
    fun bonded(): List<BtDevice>
    /** Report devices to [listener] until the returned handle is closed; [BtScanListener.onDone] only when this source's scan ends by itself. */
    fun startScan(classic: Boolean, le: Boolean, listener: BtScanListener): AutoCloseable
    fun openSpp(address: String, uuid: UUID, secure: Boolean, listener: BtSppListener, done: (Int, BtSppLink?) -> Unit)
    fun openGatt(address: String, listener: BtGattListener): BtGattLink?
    fun createBond(address: String): Int
    /** [P.ENOENT] when [address] is not paired. */
    fun removeBond(address: String): Int
    fun close()
}

/**
 * The fake devices of [BtEmuStore], played back to the guest: they show up in scans with the configured name, class, signal
 * and advertisement, accept GATT and RFCOMM connections, serve their characteristics, notify on a schedule and answer
 * writes with the configured rules. Edits in the manager apply to scans at once; open connections keep the tree they
 * connected with, like a real peripheral, and drop when the device is removed or put out of range.
 */
internal class BtEmuFakeSource(
    private val store: BtEmuStore,
    private val events: () -> BtEvents?,
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "bt-emu").apply { isDaemon = true } },
    private val random: Random = Random.Default,
    private val scanSeconds: Long = 10,
) : BtEmuSource {
    private companion object { const val MIN_CONNECT_MS = 25 }
    private interface Link { val deviceId: String; fun drop(status: Int) }
    private val links = CopyOnWriteArrayList<Link>()
    private val bonding = HashSet<String>()
    private val watch: AutoCloseable = store.addListener { dropGone() }
    private val stamp = SimpleDateFormat("HH:mm:ss", Locale.US)

    override fun owns(address: String) = store.state().deviceAt(address) != null

    override fun bonded(): List<BtDevice> = store.state().devices.filter { it.bonded }.map { toDevice(it, if (it.hasLe && !it.hasClassic) P.KIND_LE else P.KIND_CLASSIC) }

    private fun toDevice(d: FakeDevice, kind: Int) = BtDevice(d.address.uppercase(), d.name, kind, d.deviceClass)
    private fun note(d: FakeDevice, text: String) = store.log("${synchronized(stamp) { stamp.format(Date()) }} ${d.name}: $text")
    private fun later(ms: Int, block: () -> Unit): ScheduledFuture<*> =
        scheduler.schedule({ try { block() } catch (_: Exception) {} }, ms.toLong().coerceAtLeast(0), TimeUnit.MILLISECONDS)

    // ---- scanning -------------------------------------------------------------------------------------------------

    override fun startScan(classic: Boolean, le: Boolean, listener: BtScanListener): AutoCloseable {
        val closed = AtomicBoolean()
        val tick = scheduler.scheduleAtFixedRate({
            if (closed.get()) return@scheduleAtFixedRate
            try {
                for (d in store.state().devices) {
                    if (!d.present) continue
                    val rssi = (d.rssi + if (d.rssiJitter > 0) random.nextInt(-d.rssiJitter, d.rssiJitter + 1) else 0).coerceIn(-127, 20)
                    if (le && d.hasLe) listener.onResult(toDevice(d, P.KIND_LE), rssi, d.advertisement())
                    else if (classic && d.hasClassic) listener.onResult(toDevice(d, P.KIND_CLASSIC), rssi, ByteArray(0))
                }
            } catch (_: Exception) {}
        }, 0, 1000, TimeUnit.MILLISECONDS)
        // A classic inquiry ends by itself after about ten seconds; an LE scan runs until it is stopped.
        val finish = if (classic && !le) scheduler.schedule({ if (!closed.getAndSet(true)) { tick.cancel(false); listener.onDone() } }, scanSeconds, TimeUnit.SECONDS) else null
        return AutoCloseable { closed.set(true); tick.cancel(false); finish?.cancel(false) }
    }

    // ---- bonding --------------------------------------------------------------------------------------------------

    override fun createBond(address: String): Int {
        val d = store.state().deviceAt(address) ?: return P.ENODEV
        if (d.bonded) return P.EBUSY
        if (!d.present) return P.EIO
        synchronized(bonding) { if (!bonding.add(d.address.uppercase())) return P.EBUSY }
        events()?.bondChanged(d.address.uppercase(), 11, 10)
        note(d, "pairing")
        later(900) { completeBond(d.id) }
        return P.OK
    }

    override fun removeBond(address: String): Int {
        val d = store.state().deviceAt(address) ?: return P.ENODEV
        if (!d.bonded) return P.ENOENT
        store.update { s -> s.copy(devices = s.devices.map { if (it.id == d.id) it.copy(bonded = false) else it }) }
        events()?.bondChanged(d.address.uppercase(), 10, 12)
        note(d, "unpaired")
        return P.OK
    }

    private fun completeBond(id: String) {
        val d = store.state().device(id) ?: return
        synchronized(bonding) { bonding.remove(d.address.uppercase()) }
        store.update { s -> s.copy(devices = s.devices.map { if (it.id == id) it.copy(bonded = true) else it }) }
        events()?.bondChanged(d.address.uppercase(), 12, 11)
        note(d, "paired")
    }

    // ---- RFCOMM ---------------------------------------------------------------------------------------------------

    override fun openSpp(address: String, uuid: UUID, secure: Boolean, listener: BtSppListener, done: (Int, BtSppLink?) -> Unit) {
        val first = store.state().deviceAt(address)
        later(first?.connectDelayMs ?: 1000) {
            val d = store.state().deviceAt(address)
            val spec = d?.spp?.firstOrNull { it.uuid == uuid }
            if (d == null || !d.present || !d.hasClassic || d.failConnect || spec == null) {
                if (d != null) note(d, "RFCOMM ${BtUuid.label(uuid)} refused")
                done(P.ENOTCONN, null); return@later
            }
            if (secure && d.requirePairing && !d.bonded) { events()?.bondChanged(d.address.uppercase(), 11, 10); completeBond(d.id) }
            note(d, "RFCOMM ${BtUuid.label(uuid)} connected")
            val link = SppLink(d.id, d.name, spec, listener)
            links += link
            done(P.OK, link)
            link.begin()
        }
    }

    private inner class SppLink(override val deviceId: String, private val name: String, val spec: FakeSpp, private val listener: BtSppListener) : BtSppLink, Link {
        private var started = false
        private var closed = false
        private val pending = ArrayList<ByteArray>()
        private var stream: ScheduledFuture<*>? = null

        fun begin() {
            val queued: List<ByteArray>
            synchronized(this) { started = true; queued = pending.toList(); pending.clear() }
            queued.forEach { listener.onData(it) }
            if (spec.mode == SppMode.STREAM && spec.stream.isNotEmpty())
                stream = scheduler.scheduleAtFixedRate({ send(spec.stream) }, spec.intervalMs.toLong(), spec.intervalMs.toLong(), TimeUnit.MILLISECONDS)
        }

        fun send(data: ByteArray) {
            if (data.isEmpty()) return
            synchronized(this) { if (closed) return; if (!started) { pending += data; return } }
            listener.onData(data)
        }

        override fun write(data: ByteArray): Int {
            if (closed) return P.ENOTCONN
            store.log("${synchronized(stamp) { stamp.format(Date()) }} $name: <- ${BtHex.format(data.copyOf(minOf(data.size, 32)))}${if (data.size > 32) " …" else ""}")
            val reply = when (spec.mode) {
                SppMode.ECHO -> data
                SppMode.RULES -> spec.rules.firstOrNull { it.matches(data) }?.reply
                else -> null
            }
            if (reply != null && reply.isNotEmpty()) later(5) { send(reply) }
            return P.OK
        }

        override fun close() { synchronized(this) { if (closed) return; closed = true }; stream?.cancel(false); links -= this }
        override fun drop(status: Int) {
            val was = synchronized(this) { !closed.also { closed = true } }
            stream?.cancel(false); links -= this
            if (was) listener.onClosed(P.EIO)
        }
    }

    // ---- GATT -----------------------------------------------------------------------------------------------------

    override fun openGatt(address: String, listener: BtGattListener): BtGattLink? {
        val d = store.state().deviceAt(address) ?: return GhostGatt(listener)
        val link = GattLink(d, listener)
        links += link
        link.connect()
        return link
    }

    /** Connecting to an address nobody has: fails like a device that is not there. */
    private inner class GhostGatt(private val listener: BtGattListener) : BtGattLink {
        init { later(1500) { listener.onState(false, 133) } }
        override fun discover() = P.ENOTCONN
        override fun read(attr: Int) = P.ENOTCONN
        override fun write(attr: Int, writeType: Int, value: ByteArray) = P.ENOTCONN
        override fun setNotify(attr: Int, enable: Boolean) = P.ENOTCONN
        override fun requestMtu(mtu: Int) = P.ENOTCONN
        override fun close() {}
    }

    private inner class GattLink(private val device: FakeDevice, private val listener: BtGattListener) : BtGattLink, Link {
        override val deviceId get() = device.id
        private val index = GattIndex(device)
        private val values = HashMap<Int, ByteArray>()
        private val cccd = HashMap<Int, Int>()
        private val jobs = HashMap<Int, ScheduledFuture<*>>()
        private val counters = HashMap<Int, Long>()
        @Volatile private var connected = false
        @Volatile private var closed = false

        fun connect() {
            // Never instant: the session registers the link only after openGatt returns, and an event that beats it is dropped.
            later(maxOf(device.connectDelayMs, MIN_CONNECT_MS)) {
                if (closed) return@later
                val now = store.state().device(device.id)
                if (now == null || !now.present || now.failConnect) { note(device, "GATT connect failed"); listener.onState(false, 133); return@later }
                connected = true
                note(device, "GATT connected")
                listener.onState(true, 0)
            }
        }

        private fun guarded(block: () -> Unit): Int {
            if (closed || !connected) return P.ENOTCONN
            later(15) { if (!closed && connected) block() }
            return P.OK
        }

        override fun discover() = guarded { listener.onServices(0, index.attrs) }

        override fun read(attr: Int): Int {
            val ch = index.chars[attr]; val ds = index.descs[attr]
            if (ch == null && ds == null) return P.ENOENT
            return guarded {
                if (ch != null) {
                    if (ch.spec.props and BtProps.READ == 0) listener.onRead(attr, 2, ByteArray(0))
                    else listener.onRead(attr, 0, synchronized(this) { values[attr] } ?: ch.spec.value)
                } else {
                    val bits = synchronized(this) { cccd[ds!!.char.id] }
                    listener.onRead(attr, 0, if (BtUuid.label(ds!!.uuid) == "2902") byteArrayOf((bits ?: 0).toByte(), 0) else ds.initial)
                }
            }
        }

        override fun write(attr: Int, writeType: Int, value: ByteArray): Int {
            val ch = index.chars[attr]; val ds = index.descs[attr]
            if (ch == null && ds == null) return P.ENOENT
            return guarded {
                if (ds != null) {
                    if (BtUuid.label(ds.uuid) == "2902") setCccd(ds.char, if (value.isEmpty()) 0 else value[0].toInt() and 3)
                    listener.onWrite(attr, 0)
                } else {
                    val spec = ch!!.spec
                    if (spec.props and (BtProps.WRITE or BtProps.WRITE_NO_RESPONSE) == 0) { listener.onWrite(attr, 3); return@guarded }
                    synchronized(this) { values[attr] = value }
                    store.log("${synchronized(stamp) { stamp.format(Date()) }} ${device.name}: ${BtUuid.label(spec.uuid)} <- ${BtHex.format(value.copyOf(minOf(value.size, 32)))}")
                    listener.onWrite(attr, 0)
                    spec.reactTo?.let { target -> index.charByUuid(target)?.let { react(spec, it, value) } }
                }
            }
        }

        private fun react(from: FakeCharacteristic, target: GattIndex.Char, written: ByteArray) {
            val reply = if (from.rules.isEmpty()) written else from.rules.firstOrNull { it.matches(written) }?.reply
            if (reply != null && reply.isNotEmpty()) later(10) { if (subscribed(target.id)) listener.onChanged(target.id, reply) }
        }

        private fun subscribed(charId: Int) = synchronized(this) { (cccd[charId] ?: 0) != 0 }

        private fun setCccd(ch: GattIndex.Char, bits: Int) {
            synchronized(this) { cccd[ch.id] = bits; jobs.remove(ch.id)?.cancel(false) }
            note(device, "${BtUuid.label(ch.spec.uuid)} notifications ${if (bits != 0) "on" else "off"}")
            val spec = ch.spec
            if (bits != 0 && spec.pattern != NotifyPattern.NONE) {
                val job = scheduler.scheduleAtFixedRate({
                    try { if (!closed && connected) listener.onChanged(ch.id, payload(ch)) } catch (_: Exception) {}
                }, spec.intervalMs.toLong(), spec.intervalMs.toLong(), TimeUnit.MILLISECONDS)
                synchronized(this) { jobs[ch.id] = job }
            }
        }

        private fun payload(ch: GattIndex.Char): ByteArray {
            val spec = ch.spec
            return when (spec.pattern) {
                NotifyPattern.COUNTER -> {
                    val n = synchronized(this) {
                        val next = (counters[ch.id] ?: spec.value.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 255) }) + 1
                        counters[ch.id] = next; next
                    }
                    ByteArray(spec.patternSize) { i -> (n ushr (8 * (spec.patternSize - 1 - i))).toByte() }
                }
                NotifyPattern.RANDOM -> ByteArray(spec.patternSize).also { random.nextBytes(it) }
                else -> synchronized(this) { values[ch.id] } ?: spec.value
            }
        }

        /** Manager: send [bytes] on [uuid] now, as if the device produced them; false when nobody is subscribed. */
        fun push(uuid: UUID, bytes: ByteArray): Boolean {
            val ch = index.charByUuid(uuid) ?: return false
            if (closed || !connected || !subscribed(ch.id)) return false
            synchronized(this) { values[ch.id] = bytes }
            listener.onChanged(ch.id, bytes)
            return true
        }

        override fun setNotify(attr: Int, enable: Boolean) = if (index.chars.containsKey(attr)) P.OK else P.ENOENT

        override fun requestMtu(mtu: Int) = guarded { listener.onMtu(mtu.coerceIn(23, device.maxMtu), 0) }

        override fun close() {
            closed = true
            synchronized(this) { jobs.values.forEach { it.cancel(false) }; jobs.clear() }
            links -= this
        }

        override fun drop(status: Int) {
            if (closed) return
            val was = connected
            connected = false
            synchronized(this) { jobs.values.forEach { it.cancel(false) }; jobs.clear() }
            note(device, "GATT disconnected ($status)")
            if (was) listener.onState(false, status)
        }
    }

    // ---- manager actions ------------------------------------------------------------------------------------------

    /** Notify [bytes] on characteristic [uuid] of every open connection to [deviceId]; the number of clients that got it. */
    fun pushNotification(deviceId: String, uuid: UUID, bytes: ByteArray): Int =
        links.filterIsInstance<GattLink>().filter { it.deviceId == deviceId }.count { it.push(uuid, bytes) }

    /** Send [bytes] into every open serial connection to [deviceId] (all its services, or just [uuid]). */
    fun pushSerial(deviceId: String, uuid: UUID?, bytes: ByteArray): Int =
        links.filterIsInstance<SppLink>().filter { it.deviceId == deviceId && (uuid == null || it.spec.uuid == uuid) }.onEach { it.send(bytes) }.size

    /** Cut every connection to [deviceId], as if it walked away. */
    fun disconnect(deviceId: String) { links.filter { it.deviceId == deviceId }.forEach { it.drop(19) } }

    fun connectionCount(deviceId: String) = links.count { it.deviceId == deviceId }

    private fun dropGone() {
        val state = store.state()
        for (l in links.toList()) {
            val d = state.device(l.deviceId)
            if (d == null || !d.present) l.drop(8)
        }
    }

    override fun close() {
        watch.close()
        links.toList().forEach { runCatching { it.drop(19) } }
        scheduler.shutdownNow()
    }
}
