/* Added for AEmulator Plus, 2026-12-05: emulated Bluetooth (fake devices, VM-to-VM, selective host passthrough). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Everything the person configures in the Bluetooth manager of one VM. */
class BtEmuState(
    val devices: List<FakeDevice> = emptyList(),
    /** Addresses of host devices the guest may see and use; nothing else of the phone's Bluetooth is reachable. */
    val exposedHost: Set<String> = emptySet(),
    val peersEnabled: Boolean = true,
    val adapterName: String = "AEmulator Bluetooth",
    /** Blank: derived from the VM slot, so two machines never share an address. */
    val adapterAddress: String = "",
    /** Other VMs this machine is paired with (adapter address to name); saved with the rest, so the pairing outlasts a restart. */
    val bondedPeers: Map<String, String> = emptyMap(),
    /** Peers whose pairing was removed here but who have not confirmed it yet (they were away); keeps their repeated bond from reviving it. */
    val pendingUnbond: Set<String> = emptySet(),
) {
    fun copy(
        devices: List<FakeDevice> = this.devices, exposedHost: Set<String> = this.exposedHost, peersEnabled: Boolean = this.peersEnabled,
        adapterName: String = this.adapterName, adapterAddress: String = this.adapterAddress, bondedPeers: Map<String, String> = this.bondedPeers,
        pendingUnbond: Set<String> = this.pendingUnbond,
    ) = BtEmuState(devices, exposedHost, peersEnabled, adapterName, adapterAddress, bondedPeers, pendingUnbond)

    fun device(id: String) = devices.firstOrNull { it.id == id }
    fun deviceAt(address: String) = devices.firstOrNull { it.address.equals(address, ignoreCase = true) }
}

/**
 * The manager's data: thread-safe, saved to [file] after every change (null = memory only), with change listeners for the
 * UI and the live sources, and a short activity log of what the guest did with the fake devices.
 */
class BtEmuStore(private val file: File?) {
    private val lock = Any()
    private var state: BtEmuState = load()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val activity = ArrayDeque<String>()

    fun state(): BtEmuState = synchronized(lock) { state }

    fun update(block: (BtEmuState) -> BtEmuState) {
        synchronized(lock) { state = block(state); save() }
        listeners.forEach { runCatching { it() } }
    }

    fun addListener(l: () -> Unit): AutoCloseable { listeners += l; return AutoCloseable { listeners -= l } }

    fun log(line: String) {
        synchronized(lock) { activity.addLast(line); while (activity.size > MAX_LOG) activity.removeFirst() }
        listeners.forEach { runCatching { it() } }
    }

    fun logLines(): List<String> = synchronized(lock) { activity.toList() }
    fun clearLog() { synchronized(lock) { activity.clear() }; listeners.forEach { runCatching { it() } } }

    private fun load(): BtEmuState {
        val f = file ?: return BtEmuState()
        return try { if (f.isFile) BtEmuJson.decode(f.readText()) else BtEmuState() } catch (_: Exception) { BtEmuState() }
    }

    private fun save() {
        val f = file ?: return
        try {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(BtEmuJson.encode(state))
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        } catch (_: Exception) { /* the manager keeps working from memory */ }
    }

    companion object {
        const val MAX_LOG = 200
        const val MAX_DEVICES = 64
        const val MAX_BONDED_PEERS = 64
        fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(12)
        fun fileFor(filesDir: File, imageId: String) = File(File(filesDir, "btemu"), imageId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.ifEmpty { "default" } + ".json")
    }
}

/** JSON form of [BtEmuState]; unknown or broken fields fall back to defaults so an old file never blocks the VM. */
object BtEmuJson {
    private const val VERSION = 1

    fun encode(s: BtEmuState): String = JSONObject()
        .put("v", VERSION)
        .put("peers", s.peersEnabled).put("adapterName", s.adapterName).put("adapterAddress", s.adapterAddress)
        .put("exposedHost", JSONArray(s.exposedHost.toList()))
        .put("bondedPeers", JSONArray().also { a -> s.bondedPeers.forEach { (addr, name) -> a.put(JSONObject().put("address", addr).put("name", name)) } })
        .put("pendingUnbond", JSONArray(s.pendingUnbond.toList()))
        .put("devices", JSONArray().also { a -> s.devices.forEach { a.put(device(it)) } })
        .toString()

    fun decode(text: String): BtEmuState {
        val o = JSONObject(text)
        val d = BtEmuState()
        val devices = ArrayList<FakeDevice>()
        o.optJSONArray("devices")?.let { a -> for (i in 0 until minOf(a.length(), BtEmuStore.MAX_DEVICES)) runCatching { devices += readDevice(a.getJSONObject(i)) } }
        val exposed = LinkedHashSet<String>()
        o.optJSONArray("exposedHost")?.let { a -> for (i in 0 until a.length()) BluetoothProtocol.normalizeAddress(a.optString(i))?.let { exposed += it } }
        val bonded = LinkedHashMap<String, String>()
        o.optJSONArray("bondedPeers")?.let { a -> for (i in 0 until minOf(a.length(), BtEmuStore.MAX_BONDED_PEERS)) runCatching {
            val e = a.getJSONObject(i); BluetoothProtocol.normalizeAddress(e.getString("address"))?.let { bonded[it.uppercase()] = e.optString("name", "") } } }
        val pending = LinkedHashSet<String>()
        o.optJSONArray("pendingUnbond")?.let { a -> for (i in 0 until minOf(a.length(), BtEmuStore.MAX_BONDED_PEERS)) BluetoothProtocol.normalizeAddress(a.optString(i))?.let { pending += it } }
        return BtEmuState(devices, exposed, o.optBoolean("peers", d.peersEnabled), o.optString("adapterName", d.adapterName).ifBlank { d.adapterName },
            o.optString("adapterAddress", "").let { BluetoothProtocol.normalizeAddress(it) ?: "" }, bonded, pending)
    }

    private fun device(x: FakeDevice) = JSONObject()
        .put("id", x.id).put("name", x.name).put("address", x.address).put("kind", x.kind.name).put("class", x.deviceClass)
        .put("rssi", x.rssi).put("jitter", x.rssiJitter).put("present", x.present).put("bonded", x.bonded)
        .put("pairing", x.requirePairing).put("delay", x.connectDelayMs).put("fail", x.failConnect).put("share", x.shareWithVms)
        .put("mtu", x.maxMtu).put("mfrData", BtHex.format(x.manufacturerData))
        .apply {
            x.txPower?.let { put("tx", it) }; x.manufacturerId?.let { put("mfr", it) }
            x.rawAdvertisement?.let { put("raw", BtHex.format(it)) }
        }
        .put("services", JSONArray().also { a -> x.services.forEach { a.put(service(it)) } })
        .put("spp", JSONArray().also { a -> x.spp.forEach { a.put(spp(it)) } })

    private fun service(s: FakeService) = JSONObject().put("uuid", s.uuid.toString())
        .put("chars", JSONArray().also { a -> s.characteristics.forEach { a.put(char(it)) } })

    private fun char(c: FakeCharacteristic) = JSONObject().put("uuid", c.uuid.toString()).put("props", c.props)
        .put("value", BtHex.format(c.value)).put("pattern", c.pattern.name).put("interval", c.intervalMs).put("size", c.patternSize)
        .apply { c.reactTo?.let { put("reactTo", it.toString()) } }
        .put("rules", rules(c.rules))
        .put("descs", JSONArray().also { a -> c.descriptors.forEach { a.put(JSONObject().put("uuid", it.uuid.toString()).put("value", BtHex.format(it.value))) } })

    private fun spp(s: FakeSpp) = JSONObject().put("uuid", s.uuid.toString()).put("name", s.name).put("mode", s.mode.name)
        .put("stream", BtHex.format(s.stream)).put("interval", s.intervalMs).put("rules", rules(s.rules))

    private fun rules(r: List<SppRule>) = JSONArray().also { a -> r.forEach { a.put(JSONObject().put("match", BtHex.format(it.match)).put("reply", BtHex.format(it.reply))) } }

    private fun readDevice(o: JSONObject): FakeDevice {
        val services = ArrayList<FakeService>()
        o.optJSONArray("services")?.let { a -> for (i in 0 until a.length()) runCatching { services += readService(a.getJSONObject(i)) } }
        val spp = ArrayList<FakeSpp>()
        o.optJSONArray("spp")?.let { a -> for (i in 0 until a.length()) runCatching { spp += readSpp(a.getJSONObject(i)) } }
        return FakeDevice(
            id = o.getString("id"), name = o.optString("name", ""), address = o.getString("address"),
            kind = enumOr(o.optString("kind"), BtEmuKind.LE), deviceClass = o.optInt("class", 0), rssi = o.optInt("rssi", -60),
            rssiJitter = o.optInt("jitter", 4), present = o.optBoolean("present", true), bonded = o.optBoolean("bonded", false),
            requirePairing = o.optBoolean("pairing", false), connectDelayMs = o.optInt("delay", 300), failConnect = o.optBoolean("fail", false),
            shareWithVms = o.optBoolean("share", false), txPower = if (o.has("tx")) o.optInt("tx") else null,
            manufacturerId = if (o.has("mfr")) o.optInt("mfr") else null, manufacturerData = BtHex.parse(o.optString("mfrData")) ?: ByteArray(0),
            rawAdvertisement = if (o.has("raw")) BtHex.parse(o.optString("raw")) else null, maxMtu = o.optInt("mtu", 247),
            services = services, spp = spp,
        ).sanitized()
    }

    private fun readService(o: JSONObject): FakeService {
        val chars = ArrayList<FakeCharacteristic>()
        o.optJSONArray("chars")?.let { a -> for (i in 0 until a.length()) runCatching { chars += readChar(a.getJSONObject(i)) } }
        return FakeService(BtUuid.parse(o.getString("uuid"))!!, chars)
    }

    private fun readChar(o: JSONObject): FakeCharacteristic {
        val descs = ArrayList<FakeDescriptor>()
        o.optJSONArray("descs")?.let { a -> for (i in 0 until a.length()) runCatching {
            val d = a.getJSONObject(i); descs += FakeDescriptor(BtUuid.parse(d.getString("uuid"))!!, BtHex.parse(d.optString("value")) ?: ByteArray(0)) } }
        return FakeCharacteristic(BtUuid.parse(o.getString("uuid"))!!, o.optInt("props", BtProps.READ), BtHex.parse(o.optString("value")) ?: ByteArray(0), descs,
            enumOr(o.optString("pattern"), NotifyPattern.NONE), o.optInt("interval", 1000).coerceIn(50, 600_000), o.optInt("size", 2).coerceIn(1, 512),
            if (o.has("reactTo")) BtUuid.parse(o.optString("reactTo")) else null, readRules(o.optJSONArray("rules")))
    }

    private fun readSpp(o: JSONObject) = FakeSpp(BtUuid.parse(o.getString("uuid"))!!, o.optString("name", "Serial"), enumOr(o.optString("mode"), SppMode.ECHO),
        readRules(o.optJSONArray("rules")), BtHex.parse(o.optString("stream")) ?: ByteArray(0), o.optInt("interval", 1000).coerceIn(50, 600_000))

    private fun readRules(a: JSONArray?): List<SppRule> {
        val out = ArrayList<SppRule>()
        if (a != null) for (i in 0 until a.length()) runCatching {
            val r = a.getJSONObject(i); out += SppRule(BtHex.parse(r.optString("match")) ?: ByteArray(0), BtHex.parse(r.optString("reply")) ?: ByteArray(0)) }
        return out
    }

    private inline fun <reified E : Enum<E>> enumOr(name: String, fallback: E): E = enumValues<E>().firstOrNull { it.name == name } ?: fallback
}
