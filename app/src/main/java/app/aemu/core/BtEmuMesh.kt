/* Added for AEmulator Plus, 2026-12-05: emulated Bluetooth (fake devices, VM-to-VM, selective host passthrough). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import app.aemu.core.BluetoothProtocol as P

// ---- transport (replaceable in tests) -----------------------------------------------------------------------------

internal interface MeshStream { val input: InputStream; val output: OutputStream; fun close() }
internal interface MeshServer { /** Blocks; null once the server is closed. */ fun accept(): MeshStream?; fun close() }
internal interface MeshTransport {
    fun listen(name: String): MeshServer?
    fun connect(name: String): MeshStream?
}

/**
 * Every VM is a process of its own (":vm", ":vm1" ...), so machines reach each other through abstract-namespace local sockets.
 * Any app on the phone could connect to such a name, so a peer whose uid is not this app's is dropped before a byte is read.
 */
internal class AndroidMeshTransport : MeshTransport {
    private val uid = android.os.Process.myUid()

    private class Stream(val socket: android.net.LocalSocket) : MeshStream {
        override val input: InputStream get() = socket.inputStream
        override val output: OutputStream get() = socket.outputStream
        override fun close() { runCatching { socket.close() } }
    }

    private fun trusted(socket: android.net.LocalSocket) = try { socket.peerCredentials.uid == uid } catch (_: Exception) { false }

    override fun listen(name: String): MeshServer? = try {
        val server = android.net.LocalServerSocket(name)
        object : MeshServer {
            override fun accept(): MeshStream? {
                while (true) {
                    val s = try { server.accept() } catch (_: Exception) { return null }
                    if (trusted(s)) return Stream(s)
                    runCatching { s.close() }
                }
            }
            override fun close() { runCatching { server.close() } }
        }
    } catch (_: Exception) { null }

    override fun connect(name: String): MeshStream? {
        val s = android.net.LocalSocket()
        return try {
            s.connect(android.net.LocalSocketAddress(name, android.net.LocalSocketAddress.Namespace.ABSTRACT))
            if (trusted(s)) Stream(s) else { s.close(); null }
        } catch (_: Exception) { runCatching { s.close() }; null }
    }
}

// ---- what machines tell each other --------------------------------------------------------------------------------

internal class MeshPeerDevice(val address: String, val name: String, val kind: Int, val deviceClass: Int, val rssi: Int, val record: ByteArray)

internal class MeshCatalog(val label: String, val adapterName: String, val adapterAddress: String, val deviceClass: Int, val devices: List<MeshPeerDevice>)

internal class MeshPeer(val slot: Int, val catalog: MeshCatalog)

/** What the local machine answers when another machine asks for something. */
internal interface MeshHandler {
    fun catalog(): MeshCatalog
    fun isLocalAdapter(address: String): Boolean
    /** A peer opens a serial connection to a service the guest listens on; [P.OK] when the guest's session took it. */
    fun incomingSppGuest(src: String, uuid: UUID, conn: BtAcceptedSpp): Int
    /** A peer opens a serial connection to one of this machine's shared fake devices. */
    fun incomingSppDevice(target: String, uuid: UUID, secure: Boolean, listener: BtSppListener, done: (Int, BtSppLink?) -> Unit)
    /** A peer opens a GATT connection to one of this machine's shared fake devices; null when it has none at that address. */
    fun incomingGatt(target: String, listener: BtGattListener): BtGattLink?
    /** A peer paired with this machine's adapter ([address] is the peer's adapter, verified against its catalog); idempotent. */
    fun incomingBond(address: String, name: String)
    /** Adapter addresses of the peers this machine is bonded with, so the bond can be repeated when one of them rejoins. */
    fun bondedPeers(): Collection<String>
    /** A peer removed its pairing with this machine ([address] verified like for [incomingBond]); idempotent. */
    fun incomingUnbond(address: String)
    /** Peers this machine removed the pairing with but could not tell yet. */
    fun pendingUnbonds(): Collection<String>
    /** [address] confirmed the removal; there is nothing left to tell it. */
    fun unbondDelivered(address: String)
}

internal object MeshOp {
    const val HELLO = 1
    const val CATALOG = 2
    const val SPP_OPEN = 3
    const val SPP_DATA = 4
    const val SPP_CLOSE = 5
    const val GATT_OPEN = 6
    const val GATT_CMD = 7
    const val GATT_EVT = 8
    /** One-way "we are paired": the sender's adapter address and name. Repeated whenever a bonded peer joins again. */
    const val BOND = 9
    /** A request that answers with a status: the sender's adapter address, "we are no longer paired". */
    const val UNBOND = 10
    const val RESP = 0x7F

    const val EV_STATE = 1; const val EV_SERVICES = 2; const val EV_READ = 3; const val EV_WRITE = 4; const val EV_CHANGED = 5; const val EV_MTU = 6
    const val CMD_DISCOVER = 1; const val CMD_READ = 2; const val CMD_WRITE = 3; const val CMD_NOTIFY = 4; const val CMD_MTU = 5; const val CMD_CLOSE = 6

    const val MAX_SHARED = 32
    const val MAX_RECORD = 256
    const val REQUEST_TIMEOUT_MS = 15_000L

    fun encodeCatalog(c: MeshCatalog): ByteArray {
        val w = BtWriter().string(c.label).string(c.adapterName).string(c.adapterAddress).u32(c.deviceClass.toLong() and 0xffffffffL)
        val devs = c.devices.take(MAX_SHARED)
        w.u16(devs.size)
        for (d in devs) {
            val rec = if (d.record.size > MAX_RECORD) d.record.copyOf(MAX_RECORD) else d.record
            w.string(d.address).string(d.name).u8(d.kind).u32(d.deviceClass.toLong() and 0xffffffffL).u16(d.rssi).u16(rec.size).bytes(rec)
        }
        return w.build()
    }

    fun decodeCatalog(r: BtReader): MeshCatalog {
        val label = r.string(); val name = r.string(); val addr = r.string(); val cls = r.u32().toInt()
        val n = r.u16()
        if (n > MAX_SHARED) throw P.FormatException("too many shared devices")
        val devs = List(n) {
            val a = r.string(); val nm = r.string(); val kind = r.u8(); val dc = r.u32().toInt(); val rssi = r.u16().toShort().toInt()
            MeshPeerDevice(P.normalizeAddress(a) ?: throw P.FormatException("bad address"), nm, kind, dc, rssi, r.bytes(r.u16()))
        }
        return MeshCatalog(label, name, P.normalizeAddress(addr) ?: throw P.FormatException("bad address"), cls, devs)
    }
}

/**
 * Connects the emulated adapters of the VMs that run at the same time. Each machine listens on a socket named after its
 * slot; a machine connects to every lower slot, so each pair shares exactly one connection. Over it machines exchange
 * a catalog (the adapter and the fake devices shared with other VMs) and tunnel serial connections and GATT
 * connections. A machine's guest is reachable over serial services it listens on; GATT is served by shared fake devices only
 * because the guest's Bluetooth service has no GATT server.
 */
internal class BtEmuMesh(
    private val slot: Int,
    private val transport: MeshTransport,
    private val nameOf: (Int) -> String,
    private val handler: MeshHandler,
    private val log: (String) -> Unit = {},
    private val retryMs: Long = 2000,
    private val slots: Int = VmSlots.COUNT,
) {
    private val peers = ConcurrentHashMap<Int, PeerConn>()
    @Volatile var onChanged: (() -> Unit)? = null
    @Volatile private var running = false
    private var server: MeshServer? = null
    private var timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "bt-mesh").apply { isDaemon = true } }
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "bt-mesh-io").apply { isDaemon = true } }

    @Synchronized fun start() {
        if (running) return
        running = true
        if (timer.isShutdown) timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "bt-mesh").apply { isDaemon = true } }
        val s = transport.listen(nameOf(slot))
        server = s
        if (s == null) log("bluetooth: mesh socket for slot $slot unavailable; other VMs cannot connect here")
        else pool.execute {
            while (running) {
                val stream = s.accept() ?: break
                pool.execute { PeerConn(stream, initiator = false, slot = -1).run() }
            }
        }
        timer.scheduleWithFixedDelay({ try { connectLower() } catch (_: Exception) {} }, 0, retryMs, TimeUnit.MILLISECONDS)
    }

    @Synchronized fun stop() {
        if (!running) return
        running = false
        server?.close(); server = null
        timer.shutdownNow()
        peers.values.toList().forEach { it.close() }
    }

    fun peers(): List<MeshPeer> = peers.values.mapNotNull { c -> c.catalog?.let { MeshPeer(c.slot, it) } }.sortedBy { it.slot }

    /** The local catalog changed (a device was shared, renamed, removed): tell everyone. */
    fun announce() { peers.values.forEach { it.sendCatalog() } }

    fun owns(address: String) = peerFor(address) != null

    /** Tell the machine whose adapter is [address] that this one paired with it; false when it is not connected. */
    /** Tell the machine whose adapter is [address] that the pairing is gone; the answer clears the pending mark, so an absent peer is told when it joins again. */
    fun unbond(address: String): Boolean = peers.values.firstOrNull { c -> c.catalog?.adapterAddress.equals(address, true) }?.sendUnbond() ?: false

    fun bond(address: String): Boolean = peers.values.firstOrNull { c -> c.catalog?.adapterAddress.equals(address, true) }?.sendBond() ?: false

    private fun peerFor(address: String): PeerConn? = peers.values.firstOrNull { c ->
        c.catalog?.let { cat -> cat.adapterAddress.equals(address, true) || cat.devices.any { it.address.equals(address, true) } } == true
    }

    private fun connectLower() {
        for (s in 0 until minOf(slot, slots)) {
            if (!running) return
            if (peers.containsKey(s)) continue
            val stream = transport.connect(nameOf(s)) ?: continue
            pool.execute { PeerConn(stream, initiator = true, slot = s).run() }
        }
    }

    // ---- outgoing requests ----------------------------------------------------------------------------------------

    fun openSpp(address: String, uuid: UUID, secure: Boolean, listener: BtSppListener, done: (Int, BtSppLink?) -> Unit) {
        val peer = peerFor(address) ?: return done(P.ENODEV, null)
        val chan = peer.newId()
        val end = peer.RemoteSpp(chan, listener)
        peer.spp[chan] = end
        peer.request(MeshOp.SPP_OPEN, BtWriter().u32(chan.toLong()).string(handler.catalog().adapterAddress).string(address.uppercase()).uuid(uuid).u8(if (secure) 1 else 0).build()) { status, _ ->
            if (status == P.OK) { done(P.OK, end); end.begin() }
            else { peer.spp.remove(chan); done(status, null) }
        }
    }

    fun openGatt(address: String, listener: BtGattListener): BtGattLink? {
        val peer = peerFor(address) ?: return null
        val id = peer.newId()
        val link = peer.RemoteGatt(id, listener)
        peer.gattClient[id] = link
        peer.request(MeshOp.GATT_OPEN, BtWriter().u32(id.toLong()).string(address.uppercase()).build()) { status, _ ->
            if (status != P.OK) { peer.gattClient.remove(id); listener.onState(false, 133) }
        }
        return link
    }

    // ---- one connection to one other machine ----------------------------------------------------------------------

    private interface SppEnd { fun deliver(data: ByteArray); fun remoteClosed(reason: Int) }

    private inner class PeerConn(private val stream: MeshStream, private val initiator: Boolean, @Volatile var slot: Int) {
        @Volatile var catalog: MeshCatalog? = null
        @Volatile private var closed = false
        private val ids = AtomicInteger(if (initiator) -1 else 0)
        private val reqs = AtomicInteger(1)
        val spp = ConcurrentHashMap<Int, SppEnd>()
        val gattClient = ConcurrentHashMap<Int, RemoteGatt>()
        private val gattServed = ConcurrentHashMap<Int, BtGattLink>()
        private val pending = ConcurrentHashMap<Int, (Int, BtReader) -> Unit>()

        /** Channel and connection ids: the machine that connected uses odd numbers, the one that accepted even ones. */
        fun newId(): Int = ids.addAndGet(2)

        fun send(op: Int, id: Int, payload: ByteArray): Boolean {
            if (closed) return false
            return try { val bytes = P.encode(P.Frame(op, id, payload)); synchronized(stream.output) { stream.output.write(bytes); stream.output.flush() }; true }
            catch (_: Exception) { close(); false }
        }

        fun sendCatalog() { send(MeshOp.CATALOG, 0, MeshOp.encodeCatalog(handler.catalog())) }

        fun sendBond(): Boolean {
            val me = handler.catalog()
            return send(MeshOp.BOND, 0, BtWriter().string(me.adapterAddress).string(me.adapterName).build())
        }

        fun sendUnbond(): Boolean {
            val theirs = catalog?.adapterAddress ?: return false
            request(MeshOp.UNBOND, BtWriter().string(handler.catalog().adapterAddress).build()) { status, _ -> if (status == P.OK) handler.unbondDelivered(theirs) }
            return true
        }

        /** Send a request that gets one [MeshOp.RESP] with a status; [then] runs with it (or with a timeout / disconnect status). */
        fun request(op: Int, payload: ByteArray, then: (Int, BtReader) -> Unit) {
            val id = reqs.getAndIncrement()
            val once = java.util.concurrent.atomic.AtomicBoolean()
            val cb: (Int, BtReader) -> Unit = { st, r -> if (once.compareAndSet(false, true)) then(st, r) }
            pending[id] = cb
            try { timer.schedule({ pending.remove(id)?.invoke(P.ETIMEDOUT, BtReader(ByteArray(0))) }, MeshOp.REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
            if (!send(op, id, payload)) { pending.remove(id); cb(P.ENOTCONN, BtReader(ByteArray(0))) }
        }

        private fun reply(id: Int, status: Int) { send(MeshOp.RESP, id, BtWriter().i32(status).build()) }

        fun run() {
            try {
                send(MeshOp.HELLO, 0, BtWriter().u8(P.VERSION).u8(slot0()).bytes(MeshOp.encodeCatalog(handler.catalog())).build())
                while (!closed) {
                    val f = P.read(stream.input) ?: break
                    handle(f)
                }
            } catch (_: Exception) {
            } finally { close() }
        }

        private fun slot0() = this@BtEmuMesh.slot

        private fun handle(f: P.Frame) {
            val r = BtReader(f.payload)
            if (f.op != MeshOp.HELLO && catalog == null) return        // nothing before the handshake
            try {
                when (f.op) {
                    MeshOp.HELLO -> {
                        if (r.u8() != P.VERSION) { close(); return }
                        val theirs = r.u8()
                        if (theirs !in 0 until slots || theirs == this@BtEmuMesh.slot || (initiator && theirs != slot)) { close(); return }
                        slot = theirs
                        catalog = MeshOp.decodeCatalog(r)
                        val old = peers.put(theirs, this)
                        if (old != null && old !== this) old.close()
                        log("bluetooth: VM in slot $theirs joined the mesh")
                        // a peer that restarted has forgotten the pairing; the same goes for us, which it answers in kind
                        // (a pairing removed while it was away is told instead, and its repeated bond is ignored until it confirms)
                        val theirAdapter = catalog?.adapterAddress
                        if (theirAdapter != null) {
                            if (handler.pendingUnbonds().any { it.equals(theirAdapter, true) }) sendUnbond()
                            else if (handler.bondedPeers().any { it.equals(theirAdapter, true) }) sendBond()
                        }
                        onChanged?.invoke()
                    }
                    MeshOp.CATALOG -> { catalog = MeshOp.decodeCatalog(r); onChanged?.invoke() }
                    MeshOp.RESP -> pending.remove(f.id)?.invoke(r.i32(), r)
                    MeshOp.BOND -> {
                        val address = P.normalizeAddress(r.string()) ?: throw P.FormatException("bad address"); val name = r.string()
                        // only the machine on this connection can pair as itself
                        if (!address.equals(catalog?.adapterAddress, true)) return
                        handler.incomingBond(address, name)
                        onChanged?.invoke()
                    }
                    MeshOp.UNBOND -> {
                        val address = P.normalizeAddress(r.string()) ?: throw P.FormatException("bad address")
                        if (!address.equals(catalog?.adapterAddress, true)) { reply(f.id, P.EINVAL); return }
                        handler.incomingUnbond(address)
                        reply(f.id, P.OK)
                        onChanged?.invoke()
                    }
                    MeshOp.SPP_OPEN -> sppOpen(f.id, r)
                    MeshOp.SPP_DATA -> { val ch = r.i32(); spp[ch]?.deliver(r.rest()) }
                    MeshOp.SPP_CLOSE -> { val ch = r.i32(); val reason = r.i32(); spp.remove(ch)?.remoteClosed(reason) }
                    MeshOp.GATT_OPEN -> gattOpen(f.id, r)
                    MeshOp.GATT_CMD -> gattCommand(r)
                    MeshOp.GATT_EVT -> { val id = r.i32(); gattClient[id]?.event(r.u8(), r) }
                }
            } catch (_: P.FormatException) {
                if (f.id != 0 && f.op != MeshOp.RESP) reply(f.id, P.EINVAL)
            }
        }

        // ---- serving the other machine's requests ----

        private fun sppOpen(reqId: Int, r: BtReader) {
            val chan = r.i32(); val src = r.string(); val target = r.string(); val uuid = r.uuid(); val secure = r.u8() != 0
            if (handler.isLocalAdapter(target)) {
                var taken = false
                val accepted = object : BtAcceptedSpp {
                    override fun link(listener: BtSppListener): BtSppLink { taken = true; return RemoteSpp(chan, listener).also { spp[chan] = it; ended = it } }
                    private var ended: RemoteSpp? = null
                    override fun begin() { ended?.begin() }
                    override fun reject() { send(MeshOp.SPP_CLOSE, 0, BtWriter().u32(chan.toLong()).i32(P.EIO).build()) }
                }
                val status = handler.incomingSppGuest(P.normalizeAddress(src) ?: src, uuid, accepted)
                reply(reqId, if (taken && status == P.OK) P.OK else if (status != P.OK) status else P.EBUSY)
            } else {
                val listener = object : BtSppListener {
                    override fun onData(data: ByteArray) { send(MeshOp.SPP_DATA, 0, BtWriter().u32(chan.toLong()).bytes(data).build()) }
                    override fun onClosed(reason: Int) { if (spp.remove(chan) != null) send(MeshOp.SPP_CLOSE, 0, BtWriter().u32(chan.toLong()).i32(reason).build()) }
                }
                handler.incomingSppDevice(target, uuid, secure, listener) { status, link ->
                    if (status == P.OK && link != null) {
                        spp[chan] = object : SppEnd {
                            override fun deliver(data: ByteArray) { link.write(data) }
                            override fun remoteClosed(reason: Int) { link.close() }
                        }
                    }
                    reply(reqId, status)
                }
            }
        }

        private fun gattOpen(reqId: Int, r: BtReader) {
            val id = r.i32(); val target = r.string()
            val listener = object : BtGattListener {
                private fun ev(kind: Int, w: BtWriter) { send(MeshOp.GATT_EVT, 0, BtWriter().u32(id.toLong()).u8(kind).bytes(w.build()).build()) }
                override fun onState(connected: Boolean, status: Int) = ev(MeshOp.EV_STATE, BtWriter().u8(if (connected) 1 else 0).i32(status))
                override fun onServices(status: Int, attrs: List<BtGattAttr>) {
                    val limited = attrs.take(2000)
                    val w = BtWriter().i32(status).u16(limited.size)
                    limited.forEach { w.u16(it.id).u8(it.kind).uuid(it.uuid).u16(it.parent).u32(it.props.toLong() and 0xffffffffL) }
                    ev(MeshOp.EV_SERVICES, w)
                }
                override fun onRead(attr: Int, status: Int, value: ByteArray) = ev(MeshOp.EV_READ, BtWriter().u16(attr).i32(status).bytes(value.copyOf(minOf(value.size, P.MAX_GATT_VALUE))))
                override fun onWrite(attr: Int, status: Int) = ev(MeshOp.EV_WRITE, BtWriter().u16(attr).i32(status))
                override fun onChanged(attr: Int, value: ByteArray) = ev(MeshOp.EV_CHANGED, BtWriter().u16(attr).bytes(value.copyOf(minOf(value.size, P.MAX_GATT_VALUE))))
                override fun onMtu(mtu: Int, status: Int) = ev(MeshOp.EV_MTU, BtWriter().u16(mtu).i32(status))
            }
            val link = handler.incomingGatt(P.normalizeAddress(target) ?: target, listener)
            if (link == null) { reply(reqId, P.ENODEV); return }
            gattServed[id] = link
            reply(reqId, P.OK)
        }

        private fun gattCommand(r: BtReader) {
            val id = r.i32(); val cmd = r.u8()
            val link = gattServed[id] ?: return
            // A refused command still has to answer, because the client waits for the event the command would have produced.
            fun failEv(kind: Int, w: BtWriter) { send(MeshOp.GATT_EVT, 0, BtWriter().u32(id.toLong()).u8(kind).bytes(w.build()).build()) }
            when (cmd) {
                MeshOp.CMD_DISCOVER -> link.discover().takeIf { it != P.OK }?.let { failEv(MeshOp.EV_SERVICES, BtWriter().i32(it).u16(0)) }
                MeshOp.CMD_READ -> { val a = r.u16(); link.read(a).takeIf { it != P.OK }?.let { failEv(MeshOp.EV_READ, BtWriter().u16(a).i32(it)) } }
                MeshOp.CMD_WRITE -> { val a = r.u16(); val t = r.u8(); val v = r.rest()
                    link.write(a, t, v).takeIf { it != P.OK }?.let { failEv(MeshOp.EV_WRITE, BtWriter().u16(a).i32(it)) } }
                MeshOp.CMD_NOTIFY -> { val a = r.u16(); link.setNotify(a, r.u8() != 0) }
                MeshOp.CMD_MTU -> link.requestMtu(r.u16()).takeIf { it != P.OK }?.let { failEv(MeshOp.EV_MTU, BtWriter().u16(23).i32(it)) }
                MeshOp.CMD_CLOSE -> { gattServed.remove(id)?.close() }
            }
        }

        fun close() {
            if (closed) return
            closed = true
            stream.close()
            if (slot >= 0 && peers[slot] === this) { peers.remove(slot); log("bluetooth: VM in slot $slot left the mesh") }
            pending.values.toList().also { pending.clear() }.forEach { it(P.ENOTCONN, BtReader(ByteArray(0))) }
            spp.values.toList().also { spp.clear() }.forEach { runCatching { it.remoteClosed(P.EIO) } }
            gattClient.values.toList().also { gattClient.clear() }.forEach { runCatching { it.peerGone() } }
            gattServed.values.toList().also { gattServed.clear() }.forEach { runCatching { it.close() } }
            onChanged?.invoke()
        }

        /** A serial connection to the other machine. Incoming data waits until [begin], so nothing is lost before the session knows the channel. */
        inner class RemoteSpp(private val chan: Int, private val listener: BtSppListener) : BtSppLink, SppEnd {
            private var begun = false
            private var done = false
            private val queue = ArrayList<() -> Unit>()

            fun begin() { val run: List<() -> Unit>; synchronized(this) { begun = true; run = queue.toList(); queue.clear() }; run.forEach { it() } }
            private fun after(action: () -> Unit) { val now: Boolean; synchronized(this) { now = begun; if (!now) queue += action }; if (now) action() }

            override fun deliver(data: ByteArray) = after { listener.onData(data) }
            override fun remoteClosed(reason: Int) = after { listener.onClosed(reason) }
            override fun write(data: ByteArray): Int =
                if (done) P.ENOTCONN else if (send(MeshOp.SPP_DATA, 0, BtWriter().u32(chan.toLong()).bytes(data).build())) P.OK else P.ENOTCONN
            override fun close() {
                if (done) return
                done = true
                if (spp.remove(chan) != null) send(MeshOp.SPP_CLOSE, 0, BtWriter().u32(chan.toLong()).i32(0).build())
            }
        }

        /** A GATT connection to a shared fake device on the other machine; every call is a command, every answer an event. */
        inner class RemoteGatt(private val id: Int, private val listener: BtGattListener) : BtGattLink {
            private fun cmd(kind: Int, w: BtWriter = BtWriter()): Int =
                if (send(MeshOp.GATT_CMD, 0, BtWriter().u32(id.toLong()).u8(kind).bytes(w.build()).build())) P.OK else P.ENOTCONN

            override fun discover() = cmd(MeshOp.CMD_DISCOVER)
            override fun read(attr: Int) = cmd(MeshOp.CMD_READ, BtWriter().u16(attr))
            override fun write(attr: Int, writeType: Int, value: ByteArray) = cmd(MeshOp.CMD_WRITE, BtWriter().u16(attr).u8(writeType).bytes(value))
            override fun setNotify(attr: Int, enable: Boolean) = cmd(MeshOp.CMD_NOTIFY, BtWriter().u16(attr).u8(if (enable) 1 else 0))
            override fun requestMtu(mtu: Int) = cmd(MeshOp.CMD_MTU, BtWriter().u16(mtu))
            override fun close() { if (gattClient.remove(id) != null) cmd(MeshOp.CMD_CLOSE) }

            fun peerGone() = listener.onState(false, 8)

            fun event(kind: Int, r: BtReader) {
                when (kind) {
                    MeshOp.EV_STATE -> listener.onState(r.u8() != 0, r.i32())
                    MeshOp.EV_SERVICES -> {
                        val status = r.i32(); val n = r.u16()
                        listener.onServices(status, List(n) { BtGattAttr(r.u16(), r.u8(), r.uuid(), r.u16(), r.u32().toInt()) })
                    }
                    MeshOp.EV_READ -> { val a = r.u16(); val st = r.i32(); listener.onRead(a, st, r.rest()) }
                    MeshOp.EV_WRITE -> { val a = r.u16(); listener.onWrite(a, r.i32()) }
                    MeshOp.EV_CHANGED -> { val a = r.u16(); listener.onChanged(a, r.rest()) }
                    MeshOp.EV_MTU -> { val m = r.u16(); listener.onMtu(m, r.i32()) }
                }
            }
        }
    }
}
