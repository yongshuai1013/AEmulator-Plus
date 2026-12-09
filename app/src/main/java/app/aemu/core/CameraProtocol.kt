package app.aemu.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** First camera bridge: HAL1, fixed 640x480 NV21 preview and JPEG snapshots. */
object CameraProtocol {
    const val WIDTH = 640
    const val HEIGHT = 480
    const val NV21_BYTES = WIDTH * HEIGHT * 3 / 2
    const val REQUEST_BYTES = 16
    const val MAX_JPEG_BYTES = 2 * 1024 * 1024
    data class Request(val operation: Int, val camera: Int, val quality: Int = 0)
    data class Info(val facing: Int, val orientation: Int)
    fun request(bytes: ByteArray): Request? {
        if (bytes.size != REQUEST_BYTES || !bytes.copyOfRange(0, 4).contentEquals("CAM1".toByteArray())) return null
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val operation = b.getInt(4); val camera = b.getInt(8)
        val quality = b.getInt(12)
        if (operation !in 0..2 || camera !in 0..1 || (operation == 0 && camera != 0)) return null
        if (if (operation == 2) quality !in 1..100 else quality != 0) return null
        return Request(operation, camera, quality)
    }
    /** INF1: at most one camera per facing (what the HALs built before the multi-lens bridge read); INF2: every lens, see [CameraProtocolV2.OP_LENSES]. */
    fun information(cameras: List<Info>, magic: String = "INF1"): ByteArray {
        require(magic == "INF1" || magic == "INF2")
        require(cameras.size <= (if (magic == "INF1") 2 else CameraSpec.MAX_LENSES) && cameras.all { it.facing in 0..1 && it.orientation in listOf(0, 90, 180, 270) })
        return ByteBuffer.allocate(8 + cameras.size * 8).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(magic.toByteArray()); putInt(cameras.size)
            cameras.forEach { putInt(it.facing); putInt(it.orientation) }
        }.array()
    }
    fun header(magic: String, value: Int, timestamp: Long = 0): ByteArray {
        require(magic in listOf("FRM1", "JPG1", "ERR1"))
        require(when (magic) { "FRM1" -> value == NV21_BYTES; "JPG1" -> value in 1..MAX_JPEG_BYTES; else -> value < 0 })
        return ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(magic.toByteArray()); putInt(value); putLong(timestamp)
        }.array()
    }
}

/**
 * Added for AEmulator Plus, 2026-12-03: second camera protocol ("CAM2"): any preview size, real stills, frame rate, zoom, flash
 * and focus. The 16-byte "CAM1" request above still works (fixed 640x480) for HALs built before this.
 *
 * Request, 60 bytes little-endian: "CAM2", then 14 int32: operation, camera, jpeg quality, preview width, preview height,
 * picture width, picture height, fps low (x1000), fps high (x1000), zoom (percent, 100 = 1x), flash, focus, exposure
 * compensation (steps), rotation (degrees, for the JPEG's EXIF orientation).
 * Operations: 0 metadata, 1 preview stream, 2 still, 3 parameter string, 4 set controls of the running preview, 5 autofocus,
 * 6 the lens list (INF2: every host lens, the first two being the first rear and the first front one; the "camera" field of every
 * other operation is an index into that list, and a HAL built before it only ever sends 0 or 1).
 * Focus: 0 fixed, 1 auto, 2 continuous picture, 3 continuous video, 4 macro, 5 EDOF, 6 infinity (the last three only after the HAL read them in aemu-focus-modes).
 * Replies: INF1 (as in v1); PRM2 + int32 length + text; FRM2/JPG2 header (24 bytes: magic, byte count, width, height,
 * int64 timestamp) + payload; ACK2 header (16 bytes: magic, status, int64 0); ERR1 as in v1.
 */
object CameraProtocolV2 {
    const val REQUEST_BYTES = 60
    const val MAX_JPEG_BYTES = 48 * 1024 * 1024
    const val MAX_PARAMS_BYTES = 16 * 1024
    const val OP_INFO = 0; const val OP_PREVIEW = 1; const val OP_STILL = 2; const val OP_PARAMS = 3; const val OP_CONTROL = 4; const val OP_FOCUS = 5; const val OP_LENSES = 6
    const val FLASH_OFF = 0; const val FLASH_AUTO = 1; const val FLASH_ON = 2; const val FLASH_TORCH = 3
    const val FOCUS_FIXED = 0; const val FOCUS_AUTO = 1; const val FOCUS_CONTINUOUS_PICTURE = 2; const val FOCUS_CONTINUOUS_VIDEO = 3
    const val FOCUS_MACRO = 4; const val FOCUS_EDOF = 5; const val FOCUS_INFINITY = 6

    data class Request(
        val operation: Int, val camera: Int, val quality: Int = 90,
        val width: Int = CameraProtocol.WIDTH, val height: Int = CameraProtocol.HEIGHT,
        val pictureWidth: Int = CameraProtocol.WIDTH, val pictureHeight: Int = CameraProtocol.HEIGHT,
        val fpsLo: Int = 15000, val fpsHi: Int = 30000, val zoom: Int = 100,
        val flash: Int = FLASH_OFF, val focus: Int = FOCUS_CONTINUOUS_PICTURE, val ev: Int = 0, val rotation: Int = 0,
    )

    fun isV2(first16: ByteArray) = first16.size >= 4 && first16.copyOfRange(0, 4).contentEquals("CAM2".toByteArray())

    fun request(bytes: ByteArray): Request? {
        if (bytes.size != REQUEST_BYTES || !isV2(bytes)) return null
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun i(n: Int) = b.getInt(4 + n * 4)
        val r = Request(i(0), i(1), i(2), i(3), i(4), i(5), i(6), i(7), i(8), i(9), i(10), i(11), i(12), i(13))
        if (r.operation !in OP_INFO..OP_LENSES || r.camera !in 0 until CameraSpec.MAX_LENSES || ((r.operation == OP_INFO || r.operation == OP_LENSES) && r.camera != 0)) return null
        if (r.quality !in 1..100 || r.rotation !in listOf(0, 90, 180, 270)) return null
        fun size(w: Int, h: Int) = w in 2..8192 && h in 2..8192 && w % 2 == 0 && h % 2 == 0
        val streams = r.operation == OP_PREVIEW || r.operation == OP_CONTROL
        if (r.operation == OP_PREVIEW && (!size(r.width, r.height) || r.width.toLong() * r.height > CameraSpecResolver.MAX_STREAM_PX)) return null
        if (r.operation == OP_STILL && !size(r.pictureWidth, r.pictureHeight)) return null
        if (streams && (r.fpsLo !in 1000..960_000 || r.fpsHi !in r.fpsLo..960_000)) return null
        if (r.zoom !in 100..4000 || r.flash !in FLASH_OFF..FLASH_TORCH || r.focus !in FOCUS_FIXED..FOCUS_INFINITY || r.ev !in -64..64) return null
        return r
    }

    fun encode(r: Request): ByteArray = ByteBuffer.allocate(REQUEST_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("CAM2".toByteArray())
        listOf(r.operation, r.camera, r.quality, r.width, r.height, r.pictureWidth, r.pictureHeight, r.fpsLo, r.fpsHi,
            r.zoom, r.flash, r.focus, r.ev, r.rotation).forEach { putInt(it) }
    }.array()

    /** FRM2 (NV21 of width x height) or JPG2 (JPEG, [size] bytes) */
    fun header(magic: String, size: Int, width: Int, height: Int, timestamp: Long): ByteArray {
        require(magic == "FRM2" || magic == "JPG2")
        require(if (magic == "FRM2") size == width * height * 3 / 2 && width % 2 == 0 && height % 2 == 0 else size in 1..MAX_JPEG_BYTES)
        return ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(magic.toByteArray()); putInt(size); putInt(width); putInt(height); putLong(timestamp)
        }.array()
    }

    fun params(text: String): ByteArray {
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size in 1..MAX_PARAMS_BYTES && !text.contains('\u0000'))
        return ByteBuffer.allocate(8 + bytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("PRM2".toByteArray()); putInt(bytes.size); put(bytes)
        }.array()
    }

    fun ack(status: Int): ByteArray = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("ACK2".toByteArray()); putInt(status); putLong(0)
    }.array()
}
