/* Added for AEmulator Plus, 2026-12-05: emulated Bluetooth (fake devices, VM-to-VM, selective host passthrough). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import app.aemu.core.BluetoothProtocol as P

enum class BtHostStatus { READY, NO_ADAPTER, NO_PERMISSION, ADAPTER_OFF }

/** What the phone currently offers: the adapter (null unless usable) and why not. */
internal class BtHostAccess(val backend: BtBackend?, val status: BtHostStatus)

/**
 * One scan of the phone shared by everybody who wants to see its devices: the guest (which only gets the devices it was
 * given) and the manager's host list (which sees everything, so the person can choose). The phone runs one discovery at
 * a time, so two scans must not each start their own.
 */
internal class BtHostScanMux(private val host: () -> BtBackend?) {
    private class Sub(val classic: Boolean, val le: Boolean, val persistent: Boolean, val accept: (String) -> Boolean, val listener: BtScanListener)
    private val subs = CopyOnWriteArrayList<Sub>()
    private var running = false
    private val timer: ScheduledExecutorService by lazy { Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "bt-emu-host").apply { isDaemon = true } } }

    private val fanOut = object : BtScanListener {
        override fun onResult(device: BtDevice, rssi: Int, record: ByteArray) {
            for (s in subs) {
                val kindOk = if (device.kind == P.KIND_LE) s.le else s.classic
                if (kindOk && s.accept(device.address.uppercase())) s.listener.onResult(device, rssi, record)
            }
        }
        override fun onDone() {
            subs.filter { !it.le }.forEach { it.listener.onDone() }
            if (subs.any { it.persistent }) timer.schedule({ restart() }, 1, TimeUnit.SECONDS)
        }
    }

    @Synchronized fun subscribe(classic: Boolean, le: Boolean, persistent: Boolean, accept: (String) -> Boolean, listener: BtScanListener): AutoCloseable {
        val sub = Sub(classic, le, persistent, accept, listener)
        subs += sub
        if (!running) restart()
        return AutoCloseable { unsubscribe(sub) }
    }

    @Synchronized private fun unsubscribe(sub: Sub) {
        subs -= sub
        if (subs.isEmpty() && running) { running = false; runCatching { host()?.stopScan() } }
    }

    @Synchronized private fun restart() {
        if (subs.isEmpty()) { running = false; return }
        val h = host() ?: run { running = false; return }
        running = h.startScan(true, true, fanOut) == P.OK
    }
}

/** The other VMs' adapters and shared devices, seen from this machine. */
internal class BtEmuPeerSource(private val mesh: () -> BtEmuMesh?, private val enabled: () -> Boolean, private val store: BtEmuStore, private val scanSeconds: Long = 10) : BtEmuSource {
    private val timer: ScheduledExecutorService by lazy { Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "bt-emu-peers").apply { isDaemon = true } } }
    var events: BtEvents? = null

    override fun owns(address: String) = enabled() && mesh()?.owns(address) == true

    /** Paired peers come from the store, so they stay listed after a restart, also while the other VM is not running. */
    override fun bonded(): List<BtDevice> {
        val known = mesh()?.peers().orEmpty().associate { it.catalog.adapterAddress.uppercase() to it.catalog.deviceClass }
        return store.state().bondedPeers.map { BtDevice(it.key, it.value, P.KIND_CLASSIC, known[it.key] ?: PHONE_CLASS) }
    }

    /** Remember the pairing; false when it was already known (or the list is full). */
    private fun remember(address: String, name: String): Boolean {
        var added = false
        store.update { s ->
            if (s.bondedPeers.containsKey(address) || s.bondedPeers.size >= BtEmuStore.MAX_BONDED_PEERS) s
            else { added = true; s.copy(bondedPeers = s.bondedPeers + (address to name), pendingUnbond = s.pendingUnbond - address) }
        }
        return added
    }

    fun hasBond(address: String) = store.state().bondedPeers.containsKey(address.uppercase())

    /** The pairing goes at once; a peer that is not connected is told when it joins again. */
    override fun removeBond(address: String): Int {
        val a = address.uppercase()
        var had = false
        store.update { s ->
            if (!s.bondedPeers.containsKey(a)) s
            else { had = true; s.copy(bondedPeers = s.bondedPeers - a, pendingUnbond = s.pendingUnbond + a) }
        }
        if (!had) return P.ENOENT
        events?.bondChanged(a, 10, 12)
        mesh()?.unbond(a)
        return P.OK
    }

    /** The other machine removed its pairing with this one; nothing to tell it back. */
    fun acceptUnbond(address: String) {
        val a = address.uppercase()
        var had = false
        store.update { s ->
            if (!s.bondedPeers.containsKey(a) && !s.pendingUnbond.contains(a)) s
            else { had = s.bondedPeers.containsKey(a); s.copy(bondedPeers = s.bondedPeers - a, pendingUnbond = s.pendingUnbond - a) }
        }
        if (had) events?.bondChanged(a, 10, 12)
    }

    fun unbondDelivered(address: String) {
        val a = address.uppercase()
        if (store.state().pendingUnbond.contains(a)) store.update { s -> s.copy(pendingUnbond = s.pendingUnbond - a) }
    }

    fun pendingAddresses(): List<String> = store.state().pendingUnbond.toList()

    override fun startScan(classic: Boolean, le: Boolean, listener: BtScanListener): AutoCloseable {
        val closed = AtomicBoolean()
        val tick = timer.scheduleAtFixedRate({
            if (closed.get() || !enabled()) return@scheduleAtFixedRate
            try {
                for (p in mesh()?.peers().orEmpty()) {
                    val c = p.catalog
                    if (le) listener.onResult(BtDevice(c.adapterAddress, c.adapterName, P.KIND_LE, c.deviceClass), -45, advertise(c.adapterName))
                    else if (classic) listener.onResult(BtDevice(c.adapterAddress, c.adapterName, P.KIND_CLASSIC, c.deviceClass), -45, ByteArray(0))
                    for (d in c.devices) {
                        val hasLe = d.kind and 2 != 0; val hasClassic = d.kind and 1 != 0
                        if (le && hasLe) listener.onResult(BtDevice(d.address, d.name, P.KIND_LE, d.deviceClass), d.rssi, d.record)
                        else if (classic && hasClassic) listener.onResult(BtDevice(d.address, d.name, P.KIND_CLASSIC, d.deviceClass), d.rssi, ByteArray(0))
                    }
                }
            } catch (_: Exception) {}
        }, 0, 1000, TimeUnit.MILLISECONDS)
        val finish = if (classic && !le) timer.schedule({ if (!closed.getAndSet(true)) { tick.cancel(false); listener.onDone() } }, scanSeconds, TimeUnit.SECONDS) else null
        return AutoCloseable { closed.set(true); tick.cancel(false); finish?.cancel(false) }
    }

    private fun advertise(name: String): ByteArray {
        val n = name.toByteArray(Charsets.UTF_8).let { if (it.size > 29) it.copyOf(29) else it }
        return byteArrayOf(2, 0x01, 0x06, (n.size + 1).toByte(), 0x09) + n
    }

    override fun openSpp(address: String, uuid: UUID, secure: Boolean, listener: BtSppListener, done: (Int, BtSppLink?) -> Unit) {
        val m = mesh()
        if (m == null || !enabled()) done(P.ENODEV, null) else m.openSpp(address, uuid, secure, listener, done)
    }

    override fun openGatt(address: String, listener: BtGattListener): BtGattLink? = if (enabled()) mesh()?.openGatt(address, listener) else null

    /** Machines on one phone need no PIN: pairing succeeds at once and the bond is saved with the VM's Bluetooth settings. */
    override fun createBond(address: String): Int {
        val p = mesh()?.peers()?.firstOrNull { it.catalog.adapterAddress.equals(address, true) } ?: return P.ENODEV
        val a = p.catalog.adapterAddress.uppercase()
        if (store.state().bondedPeers.containsKey(a) || !remember(a, p.catalog.adapterName)) return P.EBUSY
        events?.bondChanged(a, 11, 10); events?.bondChanged(a, 12, 11)
        mesh()?.bond(a)
        return P.OK
    }

    /** The other machine paired with this one: remember it and walk the guest through bonding to bonded. Already known: nothing to report. */
    fun acceptBond(address: String, name: String) {
        if (!enabled()) return
        val a = address.uppercase()
        if (store.state().pendingUnbond.contains(a)) return      // we removed it and the peer has not heard yet: its repeat must not revive it
        if (!remember(a, name)) return
        events?.bondChanged(a, 11, 10); events?.bondChanged(a, 12, 11)
    }

    fun bondedAddresses(): List<String> = store.state().bondedPeers.keys.toList()

    override fun close() { if (timer.isShutdown.not()) runCatching { timer.shutdownNow() } }

    companion object {
        const val PHONE_CLASS = 0x5A020C
        /** Major class Wearable (0x700), minor Wrist Watch (0x04). */
        const val WATCH_CLASS = 0x000704
    }
}

/**
 * The guest's Bluetooth adapter when "Emulated Bluetooth" is on. It never owns a radio: what the guest sees is the union of
 * the fake devices of the manager, the other running VMs, and exactly those phone devices the person put on the host list.
 * Nothing else of the phone is reachable.
 */
internal class BtEmuBackend(
    val store: BtEmuStore,
    private val slot: Int,
    private val label: String,
    private val hostAccess: () -> BtHostAccess,
    transport: MeshTransport?,
    private val log: (String) -> Unit = {},
    meshNames: (Int) -> String = { "aemu-btmesh-$it" },
    meshRetryMs: Long = 2000,
    /** A watch image: it shows up to other machines as a wrist watch (device class and name), so the Wear companion on a phone VM lists it. */
    private val wear: Boolean = false,
) : BtBackend, MeshHandler {
    @Volatile private var events: BtEvents? = null
    private val fake = BtEmuFakeSource(store, { events })
    private val hostMux = BtHostScanMux { hostAccess().backend }
    private val peers: BtEmuPeerSource
    private val mesh: BtEmuMesh?
    private val scans = CopyOnWriteArrayList<AutoCloseable>()
    private class GuestListener(val uuid: UUID, val listener: BtAcceptListener)
    private val guestListeners = java.util.concurrent.ConcurrentHashMap<Int, GuestListener>()
    private var nextListener = 1
    private val watch: AutoCloseable
    private val peerWatchers = CopyOnWriteArrayList<() -> Unit>()

    init {
        mesh = if (transport != null) BtEmuMesh(slot, transport, meshNames, this, log, meshRetryMs).also { m -> m.onChanged = { peerWatchers.forEach { w -> runCatching { w() } } } } else null
        peers = BtEmuPeerSource({ mesh }, { store.state().peersEnabled }, store)
        watch = store.addListener { syncMesh() }
        syncMesh()
    }

    private fun syncMesh() {
        val m = mesh ?: return
        if (store.state().peersEnabled) { m.start(); m.announce() } else m.stop()
    }

    private fun exposed(address: String) = store.state().exposedHost.contains(address.uppercase())
    private fun hostFor(address: String): BtBackend? = if (exposed(address)) hostAccess().backend else null

    // ---- BtBackend ------------------------------------------------------------------------------------------------

    override val classicSupported get() = true
    override val leSupported get() = true
    override fun enabled() = true
    override fun adapterName(): String {
        val n = store.state().adapterName
        if (!wear || n != BtEmuState().adapterName) return n
        // the default name says nothing; a watch advertises like a real one ("LG G Watch 0001"), the address tail keeps two watches apart
        val base = label.substringBefore('\u00b7').trim().ifEmpty { "Watch" }
        return base + " " + adapterAddress().replace(":", "").takeLast(4)
    }
    override fun adapterAddress() = store.state().adapterAddress.ifEmpty { BtEmuAddress.forSlot(slot) }
    override fun attachEvents(sink: BtEvents?) { events = sink; peers.events = sink }
    override fun visible(address: String) = fake.owns(address) || exposed(address) || peers.owns(address)

    override fun bonded(): List<BtDevice> {
        val own = fake.bonded() + peers.bonded()
        val hostBonded = hostAccess().backend?.let { h -> runCatching { h.bonded() }.getOrDefault(emptyList()).filter { exposed(it.address) } }.orEmpty()
        return (own + hostBonded).distinctBy { it.address }
    }

    override fun startScan(classic: Boolean, le: Boolean, listener: BtScanListener): Int {
        stopScan()
        val state = store.state()
        val useHost = state.exposedHost.isNotEmpty() && hostAccess().backend != null
        var remaining = 2 + (if (useHost) 1 else 0)
        val finished = java.util.concurrent.atomic.AtomicInteger()
        val gate = object : BtScanListener {
            override fun onResult(device: BtDevice, rssi: Int, record: ByteArray) = listener.onResult(device, rssi, record)
            override fun onDone() { if (finished.incrementAndGet() >= remaining) listener.onDone() }
        }
        scans += fake.startScan(classic, le, gate)
        scans += peers.startScan(classic, le, gate)
        if (useHost) scans += hostMux.subscribe(classic, le, false, { exposed(it) && !fake.owns(it) }, gate)
        return P.OK
    }

    override fun stopScan() { scans.toList().also { scans.clear() }.forEach { runCatching { it.close() } } }

    override fun openSpp(address: String, uuid: UUID, secure: Boolean, listener: BtSppListener, done: (Int, BtSppLink?) -> Unit) {
        when {
            fake.owns(address) -> fake.openSpp(address, uuid, secure, listener, done)
            peers.owns(address) -> peers.openSpp(address, uuid, secure, listener, done)
            else -> hostFor(address)?.openSpp(address, uuid, secure, listener, done) ?: done(P.ENODEV, null)
        }
    }

    override fun openGatt(address: String, listener: BtGattListener): BtGattLink? = when {
        fake.owns(address) -> fake.openGatt(address, listener)
        peers.owns(address) -> peers.openGatt(address, listener)
        else -> hostFor(address)?.openGatt(address, listener)
    }

    override fun createBond(address: String): Int = when {
        fake.owns(address) -> fake.createBond(address)
        peers.owns(address) -> peers.createBond(address)
        else -> hostFor(address)?.createBond(address) ?: P.ENODEV
    }

    override val removeBondSupported get() = true

    /** Pairings of fake devices and of other VMs are this adapter's own; the phone's are never removed from here. */
    override fun removeBond(address: String): Int = when {
        fake.owns(address) -> fake.removeBond(address)
        peers.hasBond(address) || peers.owns(address) -> peers.removeBond(address)
        else -> P.ENODEV
    }

    override fun listenSpp(name: String, uuid: UUID, secure: Boolean, listener: BtAcceptListener): BtListenLink? {
        val id = synchronized(this) { nextListener++ }
        guestListeners[id] = GuestListener(uuid, listener)
        // Phone connections are accepted only from devices on the host list.
        val hostLink = if (store.state().exposedHost.isNotEmpty()) hostAccess().backend?.listenSpp(name, uuid, secure, object : BtAcceptListener {
            override fun onAccepted(address: String, conn: BtAcceptedSpp) { if (exposed(address)) listener.onAccepted(address, conn) else conn.reject() }
        }) else null
        return object : BtListenLink { override fun close() { guestListeners.remove(id); hostLink?.close() } }
    }

    // ---- what other VMs ask of this one ---------------------------------------------------------------------------

    override fun catalog(): MeshCatalog {
        val shared = store.state().devices.filter { it.shareWithVms && it.present }.map { d ->
            MeshPeerDevice(d.address.uppercase(), d.name, when (d.kind) { BtEmuKind.CLASSIC -> 1; BtEmuKind.LE -> 2; BtEmuKind.DUAL -> 3 }, d.deviceClass, d.rssi, d.advertisement())
        }
        return MeshCatalog(label, adapterName(), adapterAddress().uppercase(), if (wear) BtEmuPeerSource.WATCH_CLASS else BtEmuPeerSource.PHONE_CLASS, shared)
    }

    override fun isLocalAdapter(address: String) = adapterAddress().equals(address, true)

    /**
     * The newest listener for the service gets the connection first: Wear's play-services keeps several server sockets on one
     * service and the older ones can be stale. A listener that rejects it (or fails) passes it on to the next older one.
     */
    override fun incomingSppGuest(src: String, uuid: UUID, conn: BtAcceptedSpp): Int {
        val candidates = guestListeners.entries.filter { it.value.uuid == uuid }.sortedByDescending { it.key }.map { it.value }
        if (candidates.isEmpty()) return P.ENOENT
        for (l in candidates) {
            var taken = false; var refused = false
            val attempt = object : BtAcceptedSpp {
                override fun link(listener: BtSppListener): BtSppLink { taken = true; return conn.link(listener) }
                override fun begin() { conn.begin() }
                override fun reject() { refused = true }
            }
            try { l.listener.onAccepted(src, attempt) } catch (_: Exception) { refused = true }
            if (taken || !refused) return P.OK
        }
        return P.EBUSY                       // every listener turned it down; the caller reports the failure to the peer
    }

    override fun incomingBond(address: String, name: String) = peers.acceptBond(address, name)

    override fun bondedPeers(): Collection<String> = peers.bondedAddresses()

    override fun incomingUnbond(address: String) = peers.acceptUnbond(address)

    override fun pendingUnbonds(): Collection<String> = peers.pendingAddresses()

    override fun unbondDelivered(address: String) = peers.unbondDelivered(address)

    override fun incomingSppDevice(target: String, uuid: UUID, secure: Boolean, listener: BtSppListener, done: (Int, BtSppLink?) -> Unit) {
        val d = store.state().deviceAt(target)
        if (d == null || !d.shareWithVms) done(P.ENODEV, null) else fake.openSpp(target, uuid, secure, listener, done)
    }

    override fun incomingGatt(target: String, listener: BtGattListener): BtGattLink? {
        val d = store.state().deviceAt(target)
        return if (d == null || !d.shareWithVms) null else fake.openGatt(target, listener)
    }

    // ---- manager --------------------------------------------------------------------------------------------------

    fun hostStatus(): BtHostStatus = hostAccess().status

    /** Every device the phone sees, not only the ones on the host list; [onResult] runs on a Bluetooth thread. */
    fun discoverHost(onResult: (BtDevice, Int) -> Unit): AutoCloseable =
        if (hostAccess().backend == null) AutoCloseable { }
        else hostMux.subscribe(true, true, true, { true }, object : BtScanListener {
            override fun onResult(device: BtDevice, rssi: Int, record: ByteArray) = onResult(device, rssi)
            override fun onDone() {}
        })

    fun hostBonded(): List<BtDevice> = hostAccess().backend?.let { runCatching { it.bonded() }.getOrDefault(emptyList()) }.orEmpty()

    fun peerList(): List<MeshPeer> = if (store.state().peersEnabled) mesh?.peers().orEmpty() else emptyList()
    fun addPeerListener(l: () -> Unit): AutoCloseable { peerWatchers += l; return AutoCloseable { peerWatchers -= l } }

    fun pushNotification(deviceId: String, uuid: UUID, bytes: ByteArray) = fake.pushNotification(deviceId, uuid, bytes)
    fun pushSerial(deviceId: String, uuid: UUID?, bytes: ByteArray) = fake.pushSerial(deviceId, uuid, bytes)
    fun disconnectDevice(deviceId: String) = fake.disconnect(deviceId)
    fun connectionCount(deviceId: String) = fake.connectionCount(deviceId)

    fun close() {
        watch.close()
        stopScan()
        mesh?.stop()
        peers.close()
        fake.close()
    }
}
