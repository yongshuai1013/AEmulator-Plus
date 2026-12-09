/* Added for AEmulator Plus, 2026-12-05: emulated Bluetooth (fake devices, VM-to-VM, selective host passthrough). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.util.UUID
import kotlin.random.Random
import app.aemu.core.BluetoothProtocol as P

/** How the guest's Bluetooth is served: nothing, the phone's whole adapter, or the emulated adapter with its manager. */
enum class BtMode { OFF, HOST, EMULATED }

/** 16/32/128-bit UUID text <-> [UUID]. Short forms use the Bluetooth base UUID. */
object BtUuid {
    private const val BASE = "-0000-1000-8000-00805f9b34fb"
    const val SPP = "00001101-0000-1000-8000-00805f9b34fb"
    const val CCCD = 0x2902

    fun parse(text: String): UUID? {
        val t = text.trim().removePrefix("0x").removePrefix("0X")
        if (t.isEmpty()) return null
        return try {
            when {
                t.length == 4 && t.all(::isHex) -> UUID.fromString("0000$t$BASE")
                t.length == 8 && t.all(::isHex) -> UUID.fromString("$t$BASE")
                t.length == 36 -> UUID.fromString(t)
                t.length == 32 && t.all(::isHex) ->
                    UUID.fromString("${t.substring(0, 8)}-${t.substring(8, 12)}-${t.substring(12, 16)}-${t.substring(16, 20)}-${t.substring(20)}")
                else -> null
            }
        } catch (_: IllegalArgumentException) { null }
    }

    fun short(v: Int): UUID = UUID.fromString(String.format("%08x%s", v, BASE))

    /** "180D" for a 16-bit UUID, "0000fff0" style 32-bit, otherwise the full text. */
    fun label(u: UUID): String {
        val s = u.toString()
        return if (s.endsWith(BASE) && s.startsWith("0000")) s.substring(4, 8).uppercase()
        else if (s.endsWith(BASE)) s.substring(0, 8).uppercase() else s
    }

    private fun isHex(c: Char) = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
}

object BtHex {
    /** "0A ff", "0x0a,0xff", "0a:ff" and "0aff" all give the same bytes; null when it is not an even number of hex digits. */
    fun parse(text: String): ByteArray? {
        var t = text.trim()
        if (t.isEmpty()) return ByteArray(0)
        t = t.replace(Regex("0[xX]"), "").replace(Regex("[\\s,:;-]+"), "")
        if (t.length % 2 != 0 || !t.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return ByteArray(t.length / 2) { t.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    fun format(b: ByteArray): String = b.joinToString(" ") { "%02X".format(it.toInt() and 255) }
}

object BtProps {
    const val BROADCAST = 1
    const val READ = 2
    const val WRITE_NO_RESPONSE = 4
    const val WRITE = 8
    const val NOTIFY = 16
    const val INDICATE = 32
}

object BtEmuAddress {
    /** A locally administered unicast address ("02:xx:...") so it can never clash with a real vendor's. */
    fun random(random: Random = Random.Default): String =
        (listOf(0x02) + List(5) { random.nextInt(256) }).joinToString(":") { "%02X".format(it) }

    fun forSlot(slot: Int) = "02:AE:4D:00:00:%02X".format(slot and 255)
}

enum class BtEmuKind { CLASSIC, LE, DUAL }
enum class NotifyPattern { NONE, FIXED, COUNTER, RANDOM }
enum class SppMode { ECHO, RULES, STREAM, SILENT }

/** Reply [reply] to data that starts with [match] (an empty [match] matches everything). */
class SppRule(val match: ByteArray, val reply: ByteArray) {
    fun matches(data: ByteArray) = data.size >= match.size && match.indices.all { data[it] == match[it] }
}

class FakeDescriptor(val uuid: UUID, val value: ByteArray = ByteArray(0))

/**
 * One GATT characteristic. [pattern] decides what a subscribed client receives every [intervalMs]: the [value] again, a
 * counter, or random bytes ([patternSize] long). [reactTo] + [rules]: after a write, the matching rule's reply (or the
 * written bytes when there are no rules) is notified on the characteristic [reactTo], like a serial-over-GATT service.
 */
class FakeCharacteristic(
    val uuid: UUID,
    val props: Int,
    val value: ByteArray = ByteArray(0),
    val descriptors: List<FakeDescriptor> = emptyList(),
    val pattern: NotifyPattern = NotifyPattern.NONE,
    val intervalMs: Int = 1000,
    val patternSize: Int = 2,
    val reactTo: UUID? = null,
    val rules: List<SppRule> = emptyList(),
)

class FakeService(val uuid: UUID, val characteristics: List<FakeCharacteristic> = emptyList())

/** A classic serial (RFCOMM) service of a fake device. */
class FakeSpp(
    val uuid: UUID,
    val name: String = "Serial",
    val mode: SppMode = SppMode.ECHO,
    val rules: List<SppRule> = emptyList(),
    val stream: ByteArray = "hello\r\n".toByteArray(),
    val intervalMs: Int = 1000,
)

/**
 * A device that exists only in the emulator. Everything the guest can observe about it is a field here: name, address,
 * class, signal, the raw advertisement, the GATT tree, the serial services, whether it is bonded or needs pairing, and
 * whether connecting works.
 */
class FakeDevice(
    val id: String,
    val name: String,
    val address: String,
    val kind: BtEmuKind = BtEmuKind.LE,
    val deviceClass: Int = 0,
    val rssi: Int = -60,
    val rssiJitter: Int = 4,
    val present: Boolean = true,
    val bonded: Boolean = false,
    val requirePairing: Boolean = false,
    val connectDelayMs: Int = 300,
    val failConnect: Boolean = false,
    val shareWithVms: Boolean = false,
    val txPower: Int? = null,
    val manufacturerId: Int? = null,
    val manufacturerData: ByteArray = ByteArray(0),
    /** When set, reported to the guest exactly as given instead of being built from the fields above. */
    val rawAdvertisement: ByteArray? = null,
    val maxMtu: Int = 247,
    val services: List<FakeService> = emptyList(),
    val spp: List<FakeSpp> = emptyList(),
) {
    fun copy(
        id: String = this.id, name: String = this.name, address: String = this.address, kind: BtEmuKind = this.kind,
        deviceClass: Int = this.deviceClass, rssi: Int = this.rssi, rssiJitter: Int = this.rssiJitter, present: Boolean = this.present,
        bonded: Boolean = this.bonded, requirePairing: Boolean = this.requirePairing, connectDelayMs: Int = this.connectDelayMs,
        failConnect: Boolean = this.failConnect, shareWithVms: Boolean = this.shareWithVms, txPower: Int? = this.txPower,
        manufacturerId: Int? = this.manufacturerId, manufacturerData: ByteArray = this.manufacturerData,
        rawAdvertisement: ByteArray? = this.rawAdvertisement, maxMtu: Int = this.maxMtu,
        services: List<FakeService> = this.services, spp: List<FakeSpp> = this.spp,
    ) = FakeDevice(id, name, address, kind, deviceClass, rssi, rssiJitter, present, bonded, requirePairing, connectDelayMs,
        failConnect, shareWithVms, txPower, manufacturerId, manufacturerData, rawAdvertisement, maxMtu, services, spp)

    val hasClassic get() = kind != BtEmuKind.LE
    val hasLe get() = kind != BtEmuKind.CLASSIC

    /** The scan record the guest sees: [rawAdvertisement] verbatim, or flags + name + TX power + service UUIDs + manufacturer data. */
    fun advertisement(): ByteArray {
        rawAdvertisement?.let { return it }
        val out = java.io.ByteArrayOutputStream()
        fun ad(type: Int, data: ByteArray) { out.write(data.size + 1); out.write(type); out.write(data) }
        ad(0x01, byteArrayOf(0x06))
        if (name.isNotEmpty()) ad(0x09, name.toByteArray(Charsets.UTF_8).let { if (it.size > 29) it.copyOf(29) else it })
        txPower?.let { ad(0x0A, byteArrayOf(it.coerceIn(-127, 127).toByte())) }
        val shorts = ArrayList<Int>(); val longs = ArrayList<UUID>()
        for (s in services) {
            val sh = BtUuid.label(s.uuid).let { if (it.length == 4) it.toInt(16) else -1 }
            if (sh >= 0) shorts += sh else longs += s.uuid
        }
        if (shorts.isNotEmpty()) ad(0x03, ByteArray(shorts.size * 2) { i -> (shorts[i / 2] ushr (8 * (i % 2))).toByte() })
        for (u in longs.take(1)) ad(0x07, ByteArray(16) { i -> val v = if (i < 8) u.leastSignificantBits else u.mostSignificantBits; (v ushr (8 * (i % 8))).toByte() })
        manufacturerId?.let { ad(0xFF, byteArrayOf(it.toByte(), (it ushr 8).toByte()) + manufacturerData) }
        return out.toByteArray()
    }

    /** Guest-visible clamps: no field can break the protocol (255-byte strings, 1 KiB records, valid address). */
    fun sanitized(): FakeDevice = copy(
        name = name.take(60),
        address = P.normalizeAddress(address) ?: address,
        rssi = rssi.coerceIn(-127, 20), rssiJitter = rssiJitter.coerceIn(0, 40),
        connectDelayMs = connectDelayMs.coerceIn(0, 30_000), maxMtu = maxMtu.coerceIn(23, 517),
        rawAdvertisement = rawAdvertisement?.let { if (it.size > 1024) it.copyOf(1024) else it },
    )
}

/**
 * The attribute ids a GATT client sees for a device: services, characteristics and descriptors numbered in order, exactly
 * like the host bridge numbers a real device. A characteristic that can notify or indicate gets a Client Characteristic
 * Configuration descriptor (0x2902) when it has none, as real stacks do.
 */
class GattIndex(device: FakeDevice) {
    class Char(val id: Int, val service: FakeService, val spec: FakeCharacteristic)
    class Desc(val id: Int, val char: Char, val uuid: UUID, val initial: ByteArray)

    val attrs = ArrayList<BtGattAttr>()
    val chars = LinkedHashMap<Int, Char>()
    val descs = LinkedHashMap<Int, Desc>()

    init {
        var next = 1
        for (s in device.services) {
            val sid = next++
            attrs += BtGattAttr(sid, P.ATTR_SERVICE, s.uuid, 0, 0)
            for (c in s.characteristics) {
                val cid = next++
                val ch = Char(cid, s, c)
                chars[cid] = ch
                attrs += BtGattAttr(cid, P.ATTR_CHARACTERISTIC, c.uuid, sid, c.props)
                val list = c.descriptors.toMutableList()
                val canNotify = c.props and (BtProps.NOTIFY or BtProps.INDICATE) != 0
                if (canNotify && list.none { BtUuid.label(it.uuid) == "2902" }) list += FakeDescriptor(BtUuid.short(BtUuid.CCCD), byteArrayOf(0, 0))
                for (d in list) {
                    val did = next++
                    descs[did] = Desc(did, ch, d.uuid, d.value)
                    attrs += BtGattAttr(did, P.ATTR_DESCRIPTOR, d.uuid, cid, 0)
                }
            }
        }
    }

    fun charByUuid(u: UUID) = chars.values.firstOrNull { it.spec.uuid == u }
}

/** Ready-made devices for the manager's "add" menu. */
object BtEmuTemplates {
    class Template(val key: String, val build: (id: String, address: String) -> FakeDevice)

    private fun c(short: Int, props: Int, value: ByteArray = ByteArray(0), pattern: NotifyPattern = NotifyPattern.NONE, interval: Int = 1000, size: Int = 2) =
        FakeCharacteristic(BtUuid.short(short), props, value, pattern = pattern, intervalMs = interval, patternSize = size)
    private fun s(short: Int, vararg chars: FakeCharacteristic) = FakeService(BtUuid.short(short), chars.toList())
    private fun text(t: String) = t.toByteArray(Charsets.UTF_8)

    val all: List<Template> = listOf(
        Template("heart_rate") { id, a -> FakeDevice(id, "Fake Heart Rate", a, BtEmuKind.LE, rssi = -55, services = listOf(
            s(0x180D, c(0x2A37, BtProps.NOTIFY, byteArrayOf(0, 72), NotifyPattern.RANDOM, 1000, 2), c(0x2A38, BtProps.READ, byteArrayOf(1))),
            s(0x180F, c(0x2A19, BtProps.READ or BtProps.NOTIFY, byteArrayOf(87))))) },
        Template("battery") { id, a -> FakeDevice(id, "Fake Battery Sensor", a, BtEmuKind.LE, rssi = -48, services = listOf(
            s(0x180F, c(0x2A19, BtProps.READ or BtProps.NOTIFY, byteArrayOf(100), NotifyPattern.COUNTER, 2000, 1)))) },
        Template("device_info") { id, a -> FakeDevice(id, "Fake Gadget", a, BtEmuKind.LE, rssi = -62, services = listOf(
            s(0x180A, c(0x2A29, BtProps.READ, text("AEmulator")), c(0x2A24, BtProps.READ, text("Model 1")),
                c(0x2A25, BtProps.READ, text("0001")), c(0x2A26, BtProps.READ, text("1.0.0"))))) },
        Template("uart") { id, a ->
            val svc = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
            val rx = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
            val tx = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
            FakeDevice(id, "Fake UART", a, BtEmuKind.LE, rssi = -58, services = listOf(FakeService(svc, listOf(
                FakeCharacteristic(rx, BtProps.WRITE or BtProps.WRITE_NO_RESPONSE, reactTo = tx),
                FakeCharacteristic(tx, BtProps.NOTIFY))))) },
        Template("serial") { id, a -> FakeDevice(id, "Fake Serial Device", a, BtEmuKind.CLASSIC, deviceClass = 0x001F00, rssi = -60,
            spp = listOf(FakeSpp(BtUuid.parse(BtUuid.SPP)!!, "Serial Port", SppMode.ECHO))) },
        Template("headset") { id, a -> FakeDevice(id, "Fake Headset", a, BtEmuKind.CLASSIC, deviceClass = 0x240404, rssi = -50, requirePairing = true) },
        Template("blank") { id, a -> FakeDevice(id, "Fake Device", a, BtEmuKind.DUAL) },
    )
}
