/* AEmulator Plus, 2026-12-03: host camera passthrough specs. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A frame size in pixels. */
data class CamSize(val w: Int, val h: Int) {
    val px: Long get() = w.toLong() * h
    val mp: Double get() = px / 1_000_000.0
    override fun toString() = "${w}x$h"
    companion object {
        fun parse(s: String?): CamSize? {
            val p = s?.trim()?.split('x', 'X') ?: return null
            if (p.size != 2) return null
            val w = p[0].toIntOrNull() ?: return null
            val h = p[1].toIntOrNull() ?: return null
            return if (w in 2..16384 && h in 2..16384) CamSize(w, h) else null
        }
    }
}

/** A target frame-rate range in fps * 1000 (the HAL1 unit). */
data class FpsRange(val lo: Int, val hi: Int)

/**
 * What the phone's camera really offers, read from its Camera2 characteristics (no Android types here so it can be
 * unit-tested). Everything the guest is shown is derived from this: nothing is invented.
 */
data class HostLensCaps(
    val facing: Int,
    val orientation: Int,
    val yuvSizes: List<CamSize>,
    val jpegSizes: List<CamSize>,
    val fpsRanges: List<FpsRange>,
    /** biggest zoom factor the host lens reaches (digital crop or zoom ratio), 1.0 = no zoom */
    val maxZoom: Float,
    val focalLengthMm: Float,
    val sensorWidthMm: Float,
    val sensorHeightMm: Float,
    val flash: Boolean,
    val autofocus: Boolean,
    val evMin: Int,
    val evMax: Int,
    val evStep: Float,
    /** JPEG sizes the sensor only gives in its maximum-resolution mode (a 50 MP sensor's full array), apart from [jpegSizes] */
    val maxResSizes: List<CamSize> = emptyList(),
    /** f-number of the lens (0 = unknown) */
    val aperture: Float = 0f,
    /** ISO range (0 = unknown) */
    val isoMin: Int = 0, val isoMax: Int = 0,
    /** SENSOR_INFO_COLOR_FILTER_ARRANGEMENT: 0 RGGB, 1 GRBG, 2 GBRG, 3 BGGR, 4 RGB, -1 unknown */
    val colorFilter: Int = -1,
    /** bit set of [Focus] */
    val focusBits: Int = 0,
    /** INFO_SUPPORTED_HARDWARE_LEVEL of the host: 0 limited, 1 full, 2 legacy, 3 level 3 */
    val hwLevel: Int = 0,
    /** the image formats the host lens offers, as names (RAW_SENSOR, JPEG, YUV_420_888, RAW10, YCBCR_P010, JPEG_R) */
    val formats: List<String> = emptyList(),
    /** the biggest video the recorder can do on the host (8K...) */
    val maxVideo: CamSize? = null,
    /** the sensor's pixel array, for the pixel size */
    val pixelArray: CamSize? = null,
) {
    /** the biggest still the host takes, in megapixels (normal and maximum-resolution mode) */
    val maxPhotoMp: Double get() = (jpegSizes + maxResSizes).maxOfOrNull { it.mp } ?: 0.0
    /** the biggest still of the normal mode, in megapixels */
    val normalPhotoMp: Double get() = jpegSizes.maxOfOrNull { it.mp } ?: 0.0
}

/** Focus modes of a lens as bits, the names HAL1 and the guest's Camera2 know them by. */
object Focus {
    const val INFINITY = 1; const val AUTO = 2; const val MACRO = 4; const val CONTINUOUS_VIDEO = 8; const val CONTINUOUS_PICTURE = 16; const val EDOF = 32
    const val ALL = 63
    private val names = listOf(INFINITY to "infinity", AUTO to "auto", MACRO to "macro", CONTINUOUS_VIDEO to "continuous-video",
        CONTINUOUS_PICTURE to "continuous-picture", EDOF to "edof")
    fun name(bit: Int) = names.firstOrNull { it.first == bit }?.second
    fun names(bits: Int) = names.filter { bits and it.first != 0 }.map { it.second }
    /** Camera2 CONTROL_AF_MODE_* values (OFF 0, AUTO 1, MACRO 2, CONTINUOUS_VIDEO 3, CONTINUOUS_PICTURE 4, EDOF 5) of a lens with a focus motor */
    fun fromCamera2(modes: Set<Int>, hasMotor: Boolean): Int {
        var b = 0
        if (0 in modes && hasMotor) b = b or INFINITY
        if (1 in modes) b = b or AUTO
        if (2 in modes) b = b or MACRO
        if (3 in modes) b = b or CONTINUOUS_VIDEO
        if (4 in modes) b = b or CONTINUOUS_PICTURE
        if (5 in modes) b = b or EDOF
        return b
    }
}

/** What a lens is, worked out from what it reports: the numbers a device information app shows. */
object LensMath {
    private const val FULL_FRAME_DIAGONAL = 43.27
    fun diagonalMm(w: Float, h: Float) = Math.sqrt((w * w + h * h).toDouble())
    /** 35 mm equivalent focal length */
    fun equivalentMm(focal: Float, w: Float, h: Float): Double = focal * FULL_FRAME_DIAGONAL / diagonalMm(w, h).coerceAtLeast(0.01)
    fun cropFactor(w: Float, h: Float): Double = FULL_FRAME_DIAGONAL / diagonalMm(w, h).coerceAtLeast(0.01)
    fun fovDegrees(extentMm: Double, focal: Float): Double = Math.toDegrees(2 * atan(extentMm / (2.0 * focal.coerceAtLeast(0.1f)))).coerceIn(10.0, 170.0)
    fun diagonalFov(focal: Float, w: Float, h: Float) = fovDegrees(diagonalMm(w, h), focal)
    /** pixel pitch in micrometres */
    fun pixelUm(sensorWidthMm: Float, pixelsWide: Int): Double = if (pixelsWide > 0) sensorWidthMm * 1000.0 / pixelsWide else 0.0
}

/**
 * One lens's configuration. A zero, blank or -1 field means "the host's own value, passed through"; anything else is a
 * custom choice that is REPORTED to the guest as it is, whatever the host can do. What the guest then gets is limited by
 * the host: a smaller value gives less, a bigger one gives the most the host allows (see [CameraSpecResolver.hostStill],
 * [CameraSpecResolver.hostStream], [CameraSpecResolver.hostZoom]).
 */
data class LensSpec(
    /** biggest still, in megapixels (0 = the host's biggest normal-mode still) */
    val photoMp: Float = 0f,
    /** "WxH" of the live preview (blank = the host's best up to [CameraSpecResolver.AUTO_PREVIEW_PX]) */
    val preview: String = "",
    /** "WxH" the recorder gets (blank = like the preview) */
    val video: String = "",
    /** highest frame rate offered, in fps (0 = the host's best up to [CameraSpecResolver.MAX_FPS]) */
    val fps: Int = 0,
    /** biggest zoom factor offered (0 = the host's own maximum) */
    val zoom: Float = 0f,
    /** f-number (0 = the host's) */
    val aperture: Float = 0f,
    /** focal length in mm (0 = the host's) */
    val focalMm: Float = 0f,
    /** sensor width in mm, the height follows the host's aspect (0 = the host's) */
    val sensorWidthMm: Float = 0f,
    /** ISO range (0 = the host's) */
    val isoMin: Int = 0, val isoMax: Int = 0,
    /** colour filter arrangement 0..4 (-1 = the host's) */
    val colorFilter: Int = -1,
    /** sensor orientation 0/90/180/270 (-1 = the host's) */
    val orientation: Int = -1,
    /** flash unit: -1 the host's, 0 none, 1 present */
    val flash: Int = -1,
    /** focus modes as [Focus] bits (-1 = the host's) */
    val focus: Int = -1,
    /** Camera2 hardware level the guest is told: -1 = what this HAL honours (limited), else 0 limited, 1 full, 3 level 3 */
    val hwLevel: Int = -1,
) {
    val isHost get() = this == LensSpec()
}

/**
 * The settings of the host camera bridge for a machine: [custom] off = everything is the host's own. [back] and [front] are
 * the defaults of every lens of that facing; [lenses] overrides one lens by its guest camera index.
 */
data class CameraSpec(val custom: Boolean = false, val back: LensSpec = LensSpec(), val front: LensSpec = LensSpec(),
                      val lenses: Map<Int, LensSpec> = emptyMap()) {
    fun lens(facing: Int): LensSpec = if (!custom) LensSpec() else if (facing == 1) front else back
    /** The spec of guest camera [index] (facing [facing]): its own, else the facing's. */
    fun lens(index: Int, facing: Int): LensSpec = if (!custom) LensSpec() else lenses[index] ?: lens(facing)

    /** Compact text for VmSettings: "custom=1;b.photoMp=12;b.fps=30;f.preview=1280x720;l2.aperture=1.8", only non-default fields. */
    fun encode(): String {
        if (this == CameraSpec()) return ""
        val out = ArrayList<String>()
        if (custom) out += "custom=1"
        fun lens(prefix: String, l: LensSpec) {
            if (l.photoMp > 0f) out += "$prefix.photoMp=${trim(l.photoMp)}"
            if (l.preview.isNotBlank()) out += "$prefix.preview=${l.preview}"
            if (l.video.isNotBlank()) out += "$prefix.video=${l.video}"
            if (l.fps > 0) out += "$prefix.fps=${l.fps}"
            if (l.zoom > 0f) out += "$prefix.zoom=${trim(l.zoom)}"
            if (l.aperture > 0f) out += "$prefix.aperture=${trim(l.aperture)}"
            if (l.focalMm > 0f) out += "$prefix.focal=${trim(l.focalMm)}"
            if (l.sensorWidthMm > 0f) out += "$prefix.sensor=${trim(l.sensorWidthMm)}"
            if (l.isoMin > 0) out += "$prefix.isoMin=${l.isoMin}"
            if (l.isoMax > 0) out += "$prefix.isoMax=${l.isoMax}"
            if (l.colorFilter >= 0) out += "$prefix.cfa=${l.colorFilter}"
            if (l.orientation >= 0) out += "$prefix.orient=${l.orientation}"
            if (l.flash >= 0) out += "$prefix.flash=${l.flash}"
            if (l.focus >= 0) out += "$prefix.focus=${l.focus}"
            if (l.hwLevel >= 0) out += "$prefix.hw=${l.hwLevel}"
        }
        lens("b", back); lens("f", front)
        // an override that is all defaults still has to survive a round trip: it means "this lens is the host's, whatever the facing says"
        lenses.toSortedMap().forEach { (i, l) -> val n = out.size; lens("l$i", l); if (out.size == n) out += "l$i.host=1" }
        return out.joinToString(";")
    }

    companion object {
        const val MAX_LENSES = 8
        private fun trim(v: Float) = if (v == v.toInt().toFloat()) v.toInt().toString() else "%.2f".format(java.util.Locale.ROOT, v).trimEnd('0').trimEnd('.')
        fun parse(text: String?): CameraSpec {
            if (text.isNullOrBlank()) return CameraSpec()
            val kv = text.split(';').mapNotNull { e -> e.indexOf('=').takeIf { it > 0 }?.let { e.substring(0, it).trim() to e.substring(it + 1).trim() } }.toMap()
            fun lens(p: String) = LensSpec(
                photoMp = (kv["$p.photoMp"]?.toFloatOrNull() ?: 0f).coerceIn(0f, 1000f),
                preview = CamSize.parse(kv["$p.preview"])?.toString() ?: "",
                video = CamSize.parse(kv["$p.video"])?.toString() ?: "",
                fps = (kv["$p.fps"]?.toIntOrNull() ?: 0).coerceIn(0, 960),
                zoom = (kv["$p.zoom"]?.toFloatOrNull() ?: 0f).coerceIn(0f, CameraSpecResolver.MAX_REPORTED_ZOOM),
                aperture = (kv["$p.aperture"]?.toFloatOrNull() ?: 0f).coerceIn(0f, 64f),
                focalMm = (kv["$p.focal"]?.toFloatOrNull() ?: 0f).coerceIn(0f, 500f),
                sensorWidthMm = (kv["$p.sensor"]?.toFloatOrNull() ?: 0f).coerceIn(0f, 100f),
                isoMin = (kv["$p.isoMin"]?.toIntOrNull() ?: 0).coerceIn(0, 1_000_000),
                isoMax = (kv["$p.isoMax"]?.toIntOrNull() ?: 0).coerceIn(0, 10_000_000),
                colorFilter = (kv["$p.cfa"]?.toIntOrNull() ?: -1).let { if (it in 0..4) it else -1 },
                orientation = (kv["$p.orient"]?.toIntOrNull() ?: -1).let { if (it in listOf(0, 90, 180, 270)) it else -1 },
                flash = (kv["$p.flash"]?.toIntOrNull() ?: -1).let { if (it in 0..1) it else -1 },
                focus = (kv["$p.focus"]?.toIntOrNull() ?: -1).let { if (it in 0..Focus.ALL) it else -1 },
                hwLevel = (kv["$p.hw"]?.toIntOrNull() ?: -1).let { if (it in listOf(0, 1, 3)) it else -1 },
            )
            val ls = LinkedHashMap<Int, LensSpec>()
            for (i in 0 until MAX_LENSES) if (kv.keys.any { it.startsWith("l$i.") }) ls[i] = lens("l$i")
            return CameraSpec(kv["custom"] == "1", lens("b"), lens("f"), ls)
        }
    }
}

/** What the guest is told for one lens (a HAL1 parameter set, plus the extra keys the HAL 3 builds read) and what the bridge enforces. */
data class ResolvedLens(
    val previewSizes: List<CamSize>, val preview: CamSize,
    val pictureSizes: List<CamSize>, val picture: CamSize,
    val videoSizes: List<CamSize>, val video: CamSize,
    val fpsRanges: List<FpsRange>, val fps: FpsRange,
    val zoomRatios: List<Int>,
    val params: Map<String, String>,
    /** the sensor orientation the guest is told */
    val orientation: Int = 0,
) {
    /** "key=value;key=value" the HAL parses */
    fun paramString() = params.entries.joinToString(";") { "${it.key}=${it.value}" }
}

/** The still the host really takes for a size the guest asked for, and whether that needs the sensor's maximum-resolution mode. */
data class HostStill(val size: CamSize, val maxRes: Boolean)

object CameraSpecResolver {
    /** The "host" preview is the biggest frame up to 1080p: a bigger one is converted and shown by the emulated CPU. */
    const val AUTO_PREVIEW_PX = 1920L * 1080
    /** The biggest preview/video frame the bridge streams (4K NV21 = 12 MB a frame). */
    const val MAX_STREAM_PX = 3840L * 2160
    const val MIN_PHOTO_MP = 0.3
    const val MAX_FPS = 60
    const val MAX_SPEC_FPS = 960
    /** the biggest zoom a guest is told (the HALs and the bridge cap the percentage at 4000) */
    const val MAX_REPORTED_ZOOM = 40f
    const val MAX_DIMENSION = 16384
    private const val MAX_SIZES = 16
    private const val MAX_ZOOM_STEPS = 60

    private fun List<CamSize>.spread(limit: Int): List<CamSize> {
        val sorted = distinct().sortedByDescending { it.px }
        if (sorted.size <= limit) return sorted
        return (0 until limit).map { sorted[(it * (sorted.size - 1) + (limit - 1) / 2) / (limit - 1)] }.distinct()
    }
    /** a stream size the bridge and the frame converter take: within [MAX_STREAM_PX] and 3840 on a side */
    fun streamable(s: CamSize) = s.px <= MAX_STREAM_PX && s.w <= 3840 && s.h <= 3840
    private fun even(s: CamSize) = CamSize(s.w and -2, s.h and -2)
    private fun sameAspect(a: CamSize, b: CamSize) = kotlin.math.abs(a.w.toLong() * b.h - a.h.toLong() * b.w) * 100 <= a.w.toLong() * b.h
    private fun nearest(sizes: List<CamSize>, target: CamSize): CamSize? =
        sizes.minByOrNull { kotlin.math.abs(it.px - target.px) + if (it.w * target.h == it.h * target.w) 0 else target.px / 8 }

    /** The host's streamable (YUV) sizes between the smallest sensible and [cap] pixels. */
    private fun streamSizes(caps: HostLensCaps, cap: Long): List<CamSize> =
        caps.yuvSizes.filter { it.w % 2 == 0 && it.h % 2 == 0 && it.px in 76_800..cap }

    /** A size of about [mp] megapixels at the aspect of [like], even sides, none above [MAX_DIMENSION]. */
    fun sizeForMp(mp: Double, like: CamSize): CamSize {
        val aspect = like.w.toDouble() / like.h
        var w = Math.sqrt(mp * 1_000_000 * aspect); var h = w / aspect
        val k = max(w, h) / MAX_DIMENSION
        if (k > 1) { w /= k; h /= k }
        return CamSize(max(2, w.toInt() and -2), max(2, h.toInt() and -2))
    }

    fun resolve(caps: HostLensCaps, spec: LensSpec): ResolvedLens {
        // preview: a size asked for is reported as it is (bigger than the host's too); the bridge scales what the host gives
        val wantedPreview = CamSize.parse(spec.preview)?.let(::even)?.takeIf { streamable(it) }
        val previewCap = wantedPreview?.px ?: AUTO_PREVIEW_PX
        var previews = streamSizes(caps, previewCap)
        if (previews.isEmpty()) previews = streamSizes(caps, MAX_STREAM_PX).takeLast(1).ifEmpty { listOf(CamSize(640, 480)) }
        val preview = wantedPreview ?: previews.maxByOrNull { it.px }!!
        val previewList = previews.spread(MAX_SIZES).let { if (preview in it) it else (it + preview).sortedByDescending { s -> s.px } }

        // video: never bigger than the preview's cap unless asked for; the recorder gets exactly one of these
        val wantedVideo = CamSize.parse(spec.video)?.let(::even)?.takeIf { streamable(it) }
        val videoCap = wantedVideo?.px ?: max(previewCap, preview.px)
        var videos = streamSizes(caps, videoCap)
        if (videos.isEmpty()) videos = listOf(preview)
        val video = wantedVideo ?: videos.minByOrNull { kotlin.math.abs(it.px - preview.px) }!!
        val videoList = videos.spread(MAX_SIZES).let { if (video in it) it else (it + video).sortedByDescending { s -> s.px } }

        // stills: every host JPEG size (normal and maximum-resolution mode) between 0.3 MP and the wanted size ("up to"). Without a
        // wish all of them are listed and the biggest normal one is the default; a wish above what the host has adds a size of that many MP.
        val allJpeg = (caps.jpegSizes + caps.maxResSizes).distinct()
        val explicit = spec.photoMp > 0f
        val hostMax = caps.maxPhotoMp
        val photoCap = if (explicit) spec.photoMp.toDouble().coerceIn(MIN_PHOTO_MP, 1000.0) else hostMax
        val defaultCap = if (explicit) photoCap else caps.normalPhotoMp
        // a little tolerance: a "12 MP" slider position must accept a 12.19 MP sensor mode
        var pictures = allJpeg.filter { it.mp >= MIN_PHOTO_MP - 1e-9 && it.mp <= photoCap * 1.03 + 1e-9 }
        if (explicit && photoCap > hostMax * 1.03 && allJpeg.isNotEmpty()) {
            val top = allJpeg.maxByOrNull { it.px }!!
            pictures = pictures + sizeForMp(photoCap, top)
        }
        if (pictures.isEmpty()) pictures = allJpeg.sortedBy { it.px }.take(1).ifEmpty { listOf(CamSize(640, 480)) }
        val defaults = pictures.filter { it.mp <= defaultCap * 1.03 + 1e-9 }.ifEmpty { pictures.sortedBy { it.px }.take(1) }
        val topAspect = defaults.maxByOrNull { it.px }!!
        val picture = defaults.filter { it.w * topAspect.h == it.h * topAspect.w }.maxByOrNull { it.px } ?: topAspect
        val pictureList = pictures.spread(MAX_SIZES + 4).let { if (picture in it) it else (it + picture).sortedByDescending { s -> s.px } }

        // frame rates: the host's up to the wish, a wish above the host's best is reported as a steady rate (the host gives its best)
        val fpsCap = (if (spec.fps > 0) spec.fps else MAX_FPS).coerceIn(1, MAX_SPEC_FPS) * 1000
        var ranges = caps.fpsRanges.filter { it.hi <= fpsCap && it.lo >= 1000 }.distinct()
        if (ranges.isEmpty()) ranges = caps.fpsRanges.filter { it.lo >= 1000 }.minByOrNull { it.hi }?.let { listOf(it) } ?: listOf(FpsRange(15000, 30000))
        if (spec.fps > 0 && ranges.none { it.hi >= fpsCap }) ranges = ranges + FpsRange(fpsCap, fpsCap)
        ranges = ranges.distinct().sortedWith(compareBy({ it.lo }, { it.hi }))
        // The rate a guest app starts with (it may pick any listed range): a steady rate at the cap when one is set, else
        // the steady rate nearest 30 fps (the emulated CPU draws every frame), else the range with the highest top.
        val startCap = if (spec.fps > 0) fpsCap else 30_000
        val fps = ranges.filter { it.lo == it.hi && it.hi <= startCap }.maxByOrNull { it.hi }
            ?: ranges.filter { it.hi <= startCap }.maxWithOrNull(compareBy({ it.hi }, { it.lo }))
            ?: ranges.minWith(compareBy({ it.hi }, { it.lo }))

        // zoom: percentages, 100 = 1x; a wish above the host's maximum is reported, the host gives its own
        val hostZoom = max(1f, caps.maxZoom).coerceAtMost(MAX_REPORTED_ZOOM)
        val zoomMax = if (spec.zoom > 0f) spec.zoom.coerceIn(1f, MAX_REPORTED_ZOOM) else hostZoom
        val zoomRatios = zoomRatios((zoomMax * 100).roundToInt())

        // focus: HAL1 knows these three (and "fixed"); the HAL 3 builds read the whole list from aemu-focus-modes
        val hostFocus = if (caps.focusBits != 0) caps.focusBits else if (caps.autofocus) Focus.AUTO or Focus.CONTINUOUS_PICTURE or Focus.CONTINUOUS_VIDEO else 0
        val focusBits = if (spec.focus >= 0) spec.focus else hostFocus
        val focus = listOfNotNull(
            "continuous-picture".takeIf { focusBits and Focus.CONTINUOUS_PICTURE != 0 }, "auto".takeIf { focusBits and Focus.AUTO != 0 },
            "continuous-video".takeIf { focusBits and Focus.CONTINUOUS_VIDEO != 0 }).ifEmpty { listOf("fixed") }
        val hasFlash = when (spec.flash) { 0 -> false; 1 -> true; else -> caps.flash }
        val flash = if (hasFlash) listOf("off", "auto", "on", "torch") else listOf("off")

        val focal = if (spec.focalMm > 0f) spec.focalMm else caps.focalLengthMm
        val sensorW = if (spec.sensorWidthMm > 0f) spec.sensorWidthMm else caps.sensorWidthMm
        val sensorH = if (spec.sensorWidthMm > 0f && caps.sensorWidthMm > 0f) spec.sensorWidthMm * caps.sensorHeightMm / caps.sensorWidthMm else caps.sensorHeightMm
        val hfov = LensMath.fovDegrees(sensorW.toDouble(), focal)
        val vfov = LensMath.fovDegrees(sensorH.toDouble(), focal)
        fun sizes(l: List<CamSize>) = l.joinToString(",")
        fun f(v: Double) = "%.1f".format(java.util.Locale.ROOT, v)

        val p = LinkedHashMap<String, String>()
        p["preview-size"] = preview.toString(); p["preview-size-values"] = sizes(previewList)
        p["picture-size"] = picture.toString(); p["picture-size-values"] = sizes(pictureList)
        p["preview-format"] = "yuv420sp"; p["preview-format-values"] = "yuv420sp"
        p["picture-format"] = "jpeg"; p["picture-format-values"] = "jpeg"
        p["preview-frame-rate"] = (fps.hi / 1000).toString()
        p["preview-frame-rate-values"] = ranges.map { it.hi / 1000 }.distinct().sortedDescending().joinToString(",")
        p["preview-fps-range"] = "${fps.lo},${fps.hi}"
        p["preview-fps-range-values"] = ranges.joinToString(",") { "(${it.lo},${it.hi})" }
        p["jpeg-quality"] = "90"
        p["jpeg-thumbnail-width"] = "0"; p["jpeg-thumbnail-height"] = "0"; p["jpeg-thumbnail-size-values"] = "0x0"
        p["rotation"] = "0"
        p["focal-length"] = f(focal.toDouble())
        // the real sensor size, for the native engine's HAL 3 characteristics (SENSOR_INFO_PHYSICAL_SIZE); HAL1 ignores it
        p["aemu-sensor-mm"] = "%.2fx%.2f".format(java.util.Locale.ROOT, sensorW, sensorH)
        p["horizontal-view-angle"] = f(hfov); p["vertical-view-angle"] = f(vfov)
        p["focus-mode"] = focus[0]; p["focus-mode-values"] = focus.joinToString(",")
        p["flash-mode"] = "off"; p["flash-mode-values"] = flash.joinToString(",")
        p["zoom"] = "0"; p["max-zoom"] = (zoomRatios.size - 1).toString()
        p["zoom-ratios"] = zoomRatios.joinToString(",")
        p["zoom-supported"] = (zoomRatios.size > 1).toString(); p["smooth-zoom-supported"] = "false"
        p["video-size"] = video.toString(); p["video-size-values"] = sizes(videoList)
        p["preferred-preview-size-for-video"] = video.toString()
        p["video-frame-format"] = "yuv420p"; p["video-snapshot-supported"] = "false"; p["recording-hint"] = "false"
        p["whitebalance"] = "auto"; p["whitebalance-values"] = "auto"
        p["scene-mode"] = "auto"; p["scene-mode-values"] = "auto"
        p["effect"] = "none"; p["effect-values"] = "none"
        p["antibanding"] = "auto"; p["antibanding-values"] = "auto"
        p["exposure-compensation"] = "0"
        p["min-exposure-compensation"] = caps.evMin.toString(); p["max-exposure-compensation"] = caps.evMax.toString()
        p["exposure-compensation-step"] = if (caps.evStep > 0f) "%.4f".format(java.util.Locale.ROOT, caps.evStep) else "0"
        p["auto-exposure-lock-supported"] = "false"; p["auto-whitebalance-lock-supported"] = "false"
        p["max-num-detected-faces-hw"] = "0"; p["max-num-detected-faces-sw"] = "0"
        // Sony's launcher needs this shell (see native/camerahal/README.md)
        p["sony-scene-detect-supported"] = "true"; p["sony-scene-detect-apply-types"] = ""; p["sony-extension-version"] = ""
        // what only Camera2 can say (HAL 3: characteristics); a HAL1 has no place for these and ignores the keys
        val aperture = if (spec.aperture > 0f) spec.aperture else caps.aperture
        if (aperture > 0f) p["aemu-aperture"] = "%.2f".format(java.util.Locale.ROOT, aperture)
        val isoMin = if (spec.isoMin > 0) spec.isoMin else caps.isoMin
        val isoMax = max(if (spec.isoMax > 0) spec.isoMax else caps.isoMax, isoMin)
        if (isoMin > 0 && isoMax > 0) p["aemu-iso"] = "$isoMin-$isoMax"
        val cfa = if (spec.colorFilter >= 0) spec.colorFilter else caps.colorFilter
        if (cfa in 0..4) p["aemu-cfa"] = cfa.toString()
        if (spec.hwLevel >= 0) p["aemu-hwlevel"] = spec.hwLevel.toString()
        if (focusBits != 0) p["aemu-focus-modes"] = Focus.names(focusBits).joinToString(",")
        val maxRes = pictureList.filter { it in caps.maxResSizes && it !in caps.jpegSizes }
        if (maxRes.isNotEmpty()) p["aemu-maxres"] = sizes(maxRes)
        val orientation = if (spec.orientation >= 0) spec.orientation else caps.orientation
        return ResolvedLens(previewList, preview, pictureList, picture, videoList, video, ranges, fps, zoomRatios, p, orientation)
    }

    /** The host stream to open for a preview/video the guest asked for: the exact size if the host has it, else the smallest host
     *  size at least that big of about the same shape (so the bridge only ever scales down), else the host's biggest. */
    fun hostStream(caps: HostLensCaps, want: CamSize): CamSize {
        val pool = streamSizes(caps, MAX_STREAM_PX).ifEmpty { caps.yuvSizes }
        if (want in pool) return want
        val shaped = pool.filter { sameAspect(it, want) }.ifEmpty { pool }
        return shaped.filter { it.px >= want.px }.minByOrNull { it.px } ?: shaped.maxByOrNull { it.px } ?: want
    }

    /** The still the host takes for a size the guest asked for: that size if it has it, else the biggest not above it, else the smallest. */
    fun hostStill(caps: HostLensCaps, want: CamSize): HostStill {
        val pool = (caps.jpegSizes + caps.maxResSizes).distinct().ifEmpty { return HostStill(want, false) }
        val size = if (want in pool) want else {
            val shaped = pool.filter { sameAspect(it, want) }.ifEmpty { pool }
            shaped.filter { it.px <= want.px }.maxByOrNull { it.px } ?: shaped.minByOrNull { it.px }!!
        }
        return HostStill(size, size in caps.maxResSizes && size !in caps.jpegSizes)
    }

    /** The zoom (percent) the host can do for one the guest asked for. */
    fun hostZoom(caps: HostLensCaps, percent: Int): Int = min(percent, (max(1f, caps.maxZoom) * 100).roundToInt())

    /** 100 (1x) up to [maxPct], at most [MAX_ZOOM_STEPS] entries, the exact maximum last. */
    fun zoomRatios(maxPct: Int): List<Int> {
        val top = max(100, maxPct)
        if (top == 100) return listOf(100)
        val step = max(5, (ceil((top - 100) / (MAX_ZOOM_STEPS - 1).toDouble() / 5.0) * 5).toInt())
        val out = ArrayList<Int>()
        var z = 100
        while (z < top) { out += z; z += step }
        out += top
        return out
    }

    /** What the guest recorder's camcorder profiles must say: the resolved video size and rate (see [CamcorderProfiles]). */
    fun videoProfile(caps: HostLensCaps?, spec: LensSpec): Pair<CamSize, Int>? {
        caps ?: return null
        val r = resolve(caps, spec)
        return r.video to max(1, min(r.fps.hi / 1000, MAX_SPEC_FPS))
    }

    /** The cameras the guest gets from the host's cameras, [facings] in the host's order: the first rear, the first front, then the
     *  rest in order. The first two entries are what a HAL built before the multi-lens bridge sees (one of each facing). */
    fun order(facings: List<Int>): List<Int> {
        val back = facings.indexOfFirst { it == 0 }; val front = facings.indexOfFirst { it == 1 }
        val head = listOf(back, front).filter { it >= 0 }
        return (head + facings.indices.filter { it !in head }).take(CameraSpec.MAX_LENSES)
    }
    /** how many leading entries of a lens list of [facings] a one-camera-per-facing HAL can use */
    fun legacyCount(facings: List<Int>): Int = if (facings.size >= 2 && facings[0] != facings[1]) 2 else min(1, facings.size)
}
