/* Added for AEmulator Plus, 2026-12-06: frames for a guest camera from an image, a video or the test pattern. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import java.io.File
import kotlin.math.max

/**
 * The picture source of a guest camera that is not fed by a phone camera. It makes NV21 frames of exactly the size the guest
 * asked for ([size], one of the sizes the camera reports), turned so that they come out upright when the guest rotates them by
 * [sensor] (the orientation it was told), and hands them to [publish]. [snapshot] renders the current picture at another size for stills.
 * A picture that cannot be read (missing or broken file, a video the phone cannot decode) is replaced by the test pattern and logged.
 */
internal class CamStaticFeed(
    private val route: CamRoute,
    private val file: File?,
    private val sensor: Int,
    private val size: CamSize,
    private val fps: () -> Int,
    private val publish: (nv21: ByteArray, width: Int, height: Int, timestampNs: Long) -> Unit,
    private val log: (String) -> Unit,
) {
    @Volatile private var closed = false
    @Volatile private var picture: YuvPicture? = null
    /** clockwise turn the file asks for (EXIF orientation, a video's rotation) before the person's own [CamRoute.rotation] */
    @Volatile private var baseTurn = 0
    private var thread: Thread? = null

    fun start() {
        val t = Thread({ run() }, "cam-static").apply { isDaemon = true }
        thread = t; t.start()
    }

    fun close() { closed = true; thread?.interrupt() }

    /** The current picture as NV21 of [w] x [h]; null while nothing is loaded yet. */
    fun snapshot(w: Int, h: Int): ByteArray? {
        val p = picture ?: return null
        return CamFrames.render(p, w, h, baseTurn + route.rotation, route.mirror, sensor, route.fit)
    }

    private fun frame(p: YuvPicture): ByteArray = CamFrames.render(p, size.w, size.h, baseTurn + route.rotation, route.mirror, sensor, route.fit)

    private fun emit(nv21: ByteArray) = publish(nv21, size.w, size.h, SystemClock.elapsedRealtimeNanos())

    private fun run() {
        try {
            when {
                route.origin == CamOrigin.IMAGE && file != null -> image(file)
                route.origin == CamOrigin.VIDEO && file != null -> video(file)
                route.origin == CamOrigin.PATTERN -> pattern()
                else -> { log("camera: the file of this picture is missing, showing the test pattern"); pattern() }
            }
        } catch (_: InterruptedException) {
        } catch (e: Throwable) {
            if (!closed) { log("camera: ${route.origin.name.lowercase()} source failed (${e.message}), showing the test pattern"); runCatching { pattern() } }
        }
    }

    private fun rate() = (1000 / fps().coerceIn(1, 30)).toLong()

    /** the same picture every frame, at the guest's frame rate (a frame is rendered once) */
    private fun image(f: File) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) error("not a picture")
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE) sample *= 2
        val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: error("not a picture")
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        val (w, h) = bmp.width to bmp.height
        bmp.recycle()
        val p = CamFrames.fromArgb(px, w, h)
        baseTurn = exifTurn(f)
        picture = p
        val out = frame(p)
        while (!closed) { emit(out); Thread.sleep(rate()) }
    }

    @Suppress("DEPRECATION")
    private fun exifTurn(f: File): Int = runCatching {
        when (android.media.ExifInterface(f.path).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
            6, 7 -> 90; 3, 4 -> 180; 5, 8 -> 270; else -> 0
        }
    }.getOrDefault(0)

    private fun pattern() {
        val base = CamPattern.base()
        picture = base
        var tick = 0
        while (!closed) {
            val p = CamPattern.withMarker(base, tick++)
            picture = p
            emit(frame(p))
            Thread.sleep(rate())
        }
    }

    /** decodes the first video track in a loop and plays it in real time; the sound is ignored */
    private fun video(f: File) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(f.path)
            val track = (0 until extractor.trackCount).firstOrNull { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                ?: error("no video track")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            baseTurn = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            val c = MediaCodec.createDecoderByType(mime)
            codec = c
            c.configure(format, null, null, 0)
            c.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var startNs = 0L; var firstUs = -1L
            while (!closed) {
                if (!inputDone) {
                    val i = c.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = extractor.readSampleData(c.getInputBuffer(i)!!, 0)
                        if (n < 0) { c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { c.queueInputBuffer(i, 0, n, extractor.sampleTime, 0); extractor.advance() }
                    }
                }
                val o = c.dequeueOutputBuffer(info, 10_000)
                if (o < 0) continue
                val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (info.size > 0 && !end) {
                    val image = c.getOutputImage(o) ?: error("the decoder gives no picture")
                    try {
                        val crop = image.cropRect
                        val p = CamFrames.fromPlanes(image.planes.map { YuvPlane(it.buffer, it.rowStride, it.pixelStride) }, crop.left, crop.top, crop.width(), crop.height())
                        if (firstUs < 0) { firstUs = info.presentationTimeUs; startNs = System.nanoTime() }
                        var due = startNs + (info.presentationTimeUs - firstUs) * 1000
                        // far behind (the phone was busy): restart the clock here instead of racing through the frames to catch up
                        if (System.nanoTime() - due > 500_000_000L) { startNs += System.nanoTime() - due; due = System.nanoTime() }
                        sleepUntil(due)
                        picture = p
                        emit(frame(p))
                    } finally { image.close() }
                }
                c.releaseOutputBuffer(o, false)
                if (end) {       // the end of the video: from the start again
                    c.flush(); extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    inputDone = false; firstUs = -1
                }
            }
        } finally {
            runCatching { codec?.stop() }; runCatching { codec?.release() }; runCatching { extractor.release() }
        }
    }

    /** sleeps until [dueNs] (System.nanoTime); a frame that is already late goes out at once */
    private fun sleepUntil(dueNs: Long) {
        var left = dueNs - System.nanoTime()
        while (left > 0 && !closed) {
            Thread.sleep(minOf(left / 1_000_000, 50L), (left % 1_000_000).toInt().coerceAtMost(999_999))
            left = dueNs - System.nanoTime()
        }
    }

    private companion object {
        /** a picture bigger than this is read at half, quarter... size: a still of any size is made from it by scaling */
        const val MAX_SIDE = 3072
    }
}
