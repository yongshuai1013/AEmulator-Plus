/* AEmulator Plus, 2026-12-03: reads what the phone's cameras really offer (Camera2 characteristics). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build

/** One host camera: its Camera2 id, its capabilities and the characteristics the bridge needs to build requests. */
class HostLens(val id: String, val chars: CameraCharacteristics, val caps: HostLensCaps)

object HostCameraCaps {
    /**
     * The guest's cameras: every usable host camera (rear and front, external ones are not offered), in the order
     * [CameraSpecResolver.order] gives: the first rear one, the first front one, then the others. No camera is opened.
     */
    fun lenses(ctx: Context): List<HostLens> = runCatching {
        val m = ctx.getSystemService(CameraManager::class.java) ?: return emptyList()
        val all = m.cameraIdList.mapNotNull { id -> m.getCameraCharacteristics(id).let { c -> read(id, c)?.let { HostLens(id, c, it) } } }
        CameraSpecResolver.order(all.map { it.caps.facing }).map { all[it] }
    }.getOrDefault(emptyList())

    /** [lenses] as a HAL built before the multi-lens bridge sees them: at most one rear and one front camera. */
    fun legacyView(lenses: List<HostLens>): List<HostLens> = lenses.take(CameraSpecResolver.legacyCount(lenses.map { it.caps.facing }))

    /** A short description of the lens set for a settings screen: "DUAL: 12.6 + 8.0 MP" for the rear cameras. */
    fun moduleSummary(lenses: List<HostLens>): String {
        val rear = lenses.filter { it.caps.facing == 0 }.map { it.caps.pixelArray?.mp ?: it.caps.normalPhotoMp }
            .let { mp -> mp.filter { it > 0 }.distinct() }
        val type = when (rear.size) { 0 -> "NONE"; 1 -> "SINGLE"; 2 -> "DUAL"; 3 -> "TRIPLE"; else -> "QUAD" }
        return type + (if (rear.isEmpty()) "" else ": " + rear.joinToString(" + ") { "%.1f".format(java.util.Locale.ROOT, it) } + " MP")
    }

    fun read(id: String, c: CameraCharacteristics): HostLensCaps? {
        val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_BACK -> 0
            CameraCharacteristics.LENS_FACING_FRONT -> 1
            else -> return null
        }
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        fun sizes(format: Int): List<CamSize> {
            val normal = map.getOutputSizes(format)?.toList().orEmpty()
            // the sensor's full-resolution modes (50 MP...) are listed apart, only for stills and slow streams
            val high = if (Build.VERSION.SDK_INT >= 23) map.getHighResolutionOutputSizes(format)?.toList().orEmpty() else emptyList()
            return (normal + high).map { CamSize(it.width, it.height) }.distinct()
        }
        val yuv = sizes(ImageFormat.YUV_420_888).filter { it.w % 2 == 0 && it.h % 2 == 0 }
        // high-resolution sizes are not offered as a live stream: the YUV list is the normal sizes only
        val yuvLive = map.getOutputSizes(ImageFormat.YUV_420_888)?.map { CamSize(it.width, it.height) }.orEmpty()
            .filter { it.w % 2 == 0 && it.h % 2 == 0 }.ifEmpty { yuv }
        val jpeg = sizes(ImageFormat.JPEG).filter { it.w % 2 == 0 && it.h % 2 == 0 }
        if (yuvLive.isEmpty()) return null
        // Android 12: the sensor's maximum-resolution mode (a 50 MP sensor's full array) has a stream map of its own
        val maxMap = if (Build.VERSION.SDK_INT >= 31) c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION) else null
        val maxRes = (maxMap?.let { mm ->
            (mm.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty() + (if (Build.VERSION.SDK_INT >= 23) mm.getHighResolutionOutputSizes(ImageFormat.JPEG)?.toList().orEmpty() else emptyList()))
                .map { CamSize(it.width, it.height) }
        } ?: emptyList()).filter { it.w % 2 == 0 && it.h % 2 == 0 && it !in jpeg }.distinct()
        val fps = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
            .map { FpsRange(it.lower * 1000, it.upper * 1000) }.distinct()
        val zoom = if (Build.VERSION.SDK_INT >= 30) c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper else null
        val digital = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
        val physical = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val af = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toSet().orEmpty()
        val ev = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        val motor = (c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) > 0f
        val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
        val formats = ArrayList<String>()
        // as a device information app lists them: only formats the host lens offers as outputs
        if (CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps) formats += "RAW_SENSOR"
        if (map.getOutputSizes(ImageFormat.JPEG)?.isNotEmpty() == true) formats += "JPEG"
        formats += "YUV_420_888"
        if (map.outputFormats.contains(ImageFormat.RAW10)) formats += "RAW10"
        if (Build.VERSION.SDK_INT >= 33 && map.outputFormats.contains(ImageFormat.YCBCR_P010)) formats += "YCBCR_P010"
        if (Build.VERSION.SDK_INT >= 34 && map.outputFormats.contains(ImageFormat.JPEG_R)) formats += "JPEG_R"
        val video = runCatching { map.getOutputSizes(android.media.MediaRecorder::class.java)?.maxByOrNull { it.width.toLong() * it.height }?.let { CamSize(it.width, it.height) } }.getOrNull()
        val array = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.let { CamSize(it.width, it.height) }
        return HostLensCaps(
            facing = facing,
            orientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0,
            yuvSizes = yuvLive,
            jpegSizes = jpeg.ifEmpty { yuvLive },
            fpsRanges = fps,
            maxZoom = (zoom ?: digital ?: 1f).coerceIn(1f, 100f),
            focalLengthMm = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4.0f,
            sensorWidthMm = physical?.width ?: 6.4f,
            sensorHeightMm = physical?.height ?: 4.8f,
            flash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
            autofocus = motor && (CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE in af || CameraCharacteristics.CONTROL_AF_MODE_AUTO in af),
            evMin = ev?.lower ?: 0, evMax = ev?.upper ?: 0,
            evStep = step?.let { it.numerator.toFloat() / it.denominator } ?: 0f,
            maxResSizes = maxRes,
            aperture = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f,
            isoMin = iso?.lower ?: 0, isoMax = iso?.upper ?: 0,
            colorFilter = c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: -1,
            focusBits = Focus.fromCamera2(af, motor),
            hwLevel = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: 0,
            formats = formats,
            maxVideo = video,
            pixelArray = array,
        )
    }
}
