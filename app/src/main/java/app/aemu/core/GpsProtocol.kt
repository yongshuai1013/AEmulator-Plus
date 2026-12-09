/* Added for AEmulator Plus (2026-12-06): emulated GPS. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

/**
 * Wire protocol between the host GPS bridge and the guest's emulated GPS receiver (native/gnsshal: the gps.default.so HAL, or the
 * HIDL / AIDL GNSS service, all on gnss_core.h). The framing is the Bluetooth
 * bridge's ([BluetoothProtocol]): one stream connection on /dev/aemu_gps, frames in both directions
 *
 *   u32le length (= 5 + payload size)  u8 op  u32le id  payload
 *
 * Every guest request gets one [OP_RESP] with the same id (i32 status, then op-specific data); host events (op >= 0x80) arrive
 * at any time with id 0. Integers, floats (IEEE 754) and doubles are little-endian; a string is u16 length + UTF-8.
 * Full description: docs/emulated-gps.md.
 */
object GpsProtocol {
    const val VERSION = 1
    val MAGIC = byteArrayOf('G'.code.toByte(), 'P'.code.toByte(), 'S'.code.toByte(), '1'.code.toByte())

    // guest -> host requests
    const val OP_HELLO = 0x01     // "GPS1", u8 version, u8 guest API level  -> u8 provider mask (always PROV_GPS), u8 signal
    const val OP_STATUS = 0x02    // u8 state, string message                -> -
    const val OP_RESP = 0x7F

    // host -> guest events
    const val EV_FIX = 0x80       // f64 lat, f64 lon, f64 alt (NaN = none), f32 accuracy, f32 speed (<0 = none), f32 bearing (<0 = none)
    const val EV_SIGNAL = 0x81    // u8 on: satellites in view; off = no fixes are reported

    const val OK = 0
    const val ERR_INVALID = -8

    // what the guest reports in OP_STATUS
    const val ST_STARTING = 0
    const val ST_WAITING = 1
    const val ST_PREPARING = 2
    const val ST_ACTIVE = 3
    const val ST_ERROR = 4

    const val PROV_GPS = 1

    fun encodeFix(f: GpsFix): ByteArray = BtWriter().f64(f.lat).f64(f.lon).f64(f.alt).f32(f.accuracy).f32(f.speed).f32(f.bearing).build()

    fun decodeFix(payload: ByteArray): GpsFix {
        val r = BtReader(payload)
        return GpsFix(r.f64(), r.f64(), r.f64(), r.f32(), r.f32(), r.f32())
    }
}

fun BtWriter.f32(v: Float): BtWriter = i32(java.lang.Float.floatToRawIntBits(v))
fun BtWriter.f64(v: Double): BtWriter {
    val l = java.lang.Double.doubleToRawLongBits(v)
    i32(l.toInt())
    return i32((l ushr 32).toInt())
}
fun BtReader.f32(): Float = java.lang.Float.intBitsToFloat(i32())
fun BtReader.f64(): Double {
    val lo = u32()
    val hi = u32()
    return java.lang.Double.longBitsToDouble((hi shl 32) or lo)
}
