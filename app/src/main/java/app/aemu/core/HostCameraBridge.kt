package app.aemu.core

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.media.ImageReader
import android.net.LocalSocket
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Opt-in, visible-activity-only camera source. Nothing opens a camera during enumeration.
 *
 * Changed for AEmulator Plus, 2026-12-03: real passthrough. The guest is told what the phone's camera really offers
 * ([CameraSpecResolver], optionally narrowed by the machine's [CameraSpec]) and gets exactly what it asks for within that:
 * any preview/video size, the frame rate, zoom, flash and focus, and stills as real Camera2 JPEGs at the sensor's own
 * resolution. The old 640x480 "CAM1" requests are still served.
 *
 * Changed for AEmulator Plus, 2026-12-05: every host lens is a guest camera (the first two are what a HAL built before this
 * sees), and a machine's custom spec may report more than the host does: a bigger still, stream, frame rate or zoom is told
 * to the guest as asked and served with the most the host allows ([CameraSpecResolver.hostStill], [CameraSpecResolver.hostStream],
 * [CameraSpecResolver.hostZoom]). Stills the sensor only gives in its maximum-resolution mode (50 MP) are taken in that mode.
 *
 * Changed for AEmulator Plus, 2026-12-06: the camera manager ([CameraEmuStore], [routes]) decides what each guest camera is fed with:
 * the phone camera it was built from (the default, nothing changes), another phone camera (front and back swapped...), an image, a
 * video or a test pattern. What the guest is told about the camera (sizes, frame rates, zoom, orientation) is never touched: only the
 * pixels come from elsewhere, scaled to the size the guest asked for. A route changed in the manager takes effect in a running
 * preview at once; the guest's connection stays open.
 */
class HostCameraBridge(private val ctx: Context, paths: VmPaths, private val enabled: () -> Boolean,
                       private val log: (String) -> Unit, private val spec: () -> CameraSpec = { CameraSpec() },
                       private val routes: CameraEmuStore? = null) {
    private class Frame(val nv21: ByteArray, val timestamp: Long, val width: Int, val height: Int)
    /** What the guest can change while the preview runs. */
    private data class Controls(val fpsLo: Int, val fpsHi: Int, val zoom: Int, val flash: Int, val focus: Int, val ev: Int)
    private class StillResult(val bytes: ByteArray, val width: Int, val height: Int, val timestamp: Long)

    private val manager: CameraManager? = ctx.getSystemService(CameraManager::class.java)
    @Volatile private var active = false
    @Volatile private var foreground = false
    private val clients = ConcurrentHashMap.newKeySet<LocalSocket>()
    private val sources = ConcurrentHashMap<Int, Source>()
    private val lenses by lazy { discover() }
    @Volatile private var resolved: List<ResolvedLens> = emptyList()
    private fun resolveAll() = lenses.mapIndexed { i, l -> CameraSpecResolver.resolve(l.caps, spec().lens(i, l.caps.facing)) }
    /** what the INF1/INF2 replies say of [list]: facing and the orientation the guest is told (the spec may turn the sensor) */
    private fun infos(list: List<HostLens>) = list.map { l ->
        val i = lenses.indexOf(l)
        CameraProtocol.Info(l.caps.facing, resolvedFor(i)?.orientation?.takeIf { it in listOf(0, 90, 180, 270) } ?: l.caps.orientation)
    }
    // Metadata does not open a camera: keep it stable during a background VM boot.
    private fun hostPermission() = ctx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    /** The phone's camera permission is only needed while some guest camera takes its picture from a phone camera. */
    private fun needsHostCamera() = routes?.state()?.usesHostCamera(lenses.size) ?: true
    private fun exposed() = active && enabled() && (hostPermission() || !needsHostCamera())
    private fun permitted() = foreground && exposed()
    private val server = UnixServer(File(paths.root, "dev/aemu_camera"), "camera") { client ->
        clients.add(client)
        try { serveClient(client) }
        catch (e: Exception) { if (permitted()) log("camera: client failed: ${e.message}") }
        finally { clients.remove(client) }
    }

    fun serve(): Boolean {
        active = true
        resolved = resolveAll()
        val ok = server.start(log)
        if (!ok) active = false
        log("camera: bridge ${if (ok) "ready" else "unavailable"}; permission ${hostPermission()}; enabled ${enabled()}")
        lenses.forEachIndexed { i, l ->
            val r = resolved.getOrNull(i) ?: return@forEachIndexed
            log("camera: guest camera $i = ${if (l.caps.facing == 0) "rear" else "front"} host lens ${l.id}: stills ${r.picture} (${"%.1f".format(r.picture.mp)} MP, host ${"%.1f".format(l.caps.maxPhotoMp)}), " +
                "preview ${r.preview}, video ${r.video}, ${r.fps.hi / 1000} fps, zoom to ${r.zoomRatios.last() / 100f}x${if (spec().custom) " (custom spec)" else ""}")
        }
        return ok
    }
    fun visible(value: Boolean) { foreground = value; if (!value) closeCapture() }
    fun stop() { active = false; closeCapture(); server.stop() }
    private fun closeCapture() {
        clients.toList().forEach { runCatching { it.close() } }
        sources.values.toList().forEach { it.close() }
    }

    private fun discover(): List<HostLens> = HostCameraCaps.lenses(ctx)
        .also { if (it.isEmpty()) log("camera: enumeration found no usable camera") }

    private fun resolvedFor(index: Int): ResolvedLens? {
        if (resolved.size != lenses.size) resolved = resolveAll()
        return resolved.getOrNull(index)
    }

    /** What the camera manager shows of a guest camera: what the guest is told about it, never what it is fed with. */
    class GuestCameraInfo(val index: Int, val facing: Int, val orientation: Int, val picture: CamSize, val preview: CamSize, val fps: Int)
    /** A phone camera a guest camera can be fed from. */
    class HostLensInfo(val index: Int, val id: String, val facing: Int, val megapixels: Double)

    fun guestCameras(): List<GuestCameraInfo> = lenses.mapIndexedNotNull { i, l ->
        resolvedFor(i)?.let { r -> GuestCameraInfo(i, l.caps.facing, r.orientation.takeIf { it in listOf(0, 90, 180, 270) } ?: l.caps.orientation, r.picture, r.preview, r.fps.hi / 1000) }
    }
    fun hostLenses(): List<HostLensInfo> = lenses.mapIndexed { i, l -> HostLensInfo(i, l.id, l.caps.facing, l.caps.maxPhotoMp) }
    /** True while the guest has this camera's preview open. */
    fun streaming(camera: Int) = sources[camera]?.closed?.get() == false

    private fun route(camera: Int): CamRoute = routes?.state()?.route(camera) ?: CamRoute()

    /** The phone camera that serves guest camera [camera]: its own, or the one its route names (a file or the pattern leaves it its own). */
    private fun servingLens(camera: Int): HostLens? {
        val own = lenses.getOrNull(camera) ?: return null
        val r = route(camera)
        return if (r.origin == CamOrigin.HOST && r.hostLens in lenses.indices) lenses[r.hostLens] else own
    }

    private fun describe(camera: Int): String {
        val r = route(camera)
        return when (r.origin) {
            CamOrigin.HOST -> if (r.hostLens in lenses.indices && r.hostLens != camera) "phone camera ${r.hostLens} (${if (lenses[r.hostLens].caps.facing == 0) "rear" else "front"})" else "its own phone camera"
            CamOrigin.IMAGE -> "image " + (routes?.state()?.media(r.mediaId)?.name ?: "(missing)")
            CamOrigin.VIDEO -> "video " + (routes?.state()?.media(r.mediaId)?.name ?: "(missing)")
            CamOrigin.PATTERN -> "the test pattern"
        } + if (r.mirror) ", mirrored" else ""
    }

    /** What a Camera2 picture needs to look like the guest camera's own: turned from the serving lens's mounting to the guest camera's, and/or mirrored. */
    private class Remap(val from: Int, val to: Int, val mirror: Boolean)
    /** A guest camera fed from a file or the test pattern: [sensor] is the orientation the guest was told. */
    private class StaticSpec(val route: CamRoute, val file: java.io.File?, val sensor: Int)

    /** A fresh source for guest camera [camera] on its current route. */
    private fun buildSource(camera: Int, deliver: CamSize, v2: Boolean, controls: Controls, picture: CamSize?, minIntervalMs: Int): Source {
        val own = lenses[camera]
        val r = route(camera)
        if (r.isStatic) {
            val told = resolvedFor(camera)?.orientation?.takeIf { it in listOf(0, 90, 180, 270) } ?: own.caps.orientation
            val media = routes?.state()?.media(r.mediaId)
            val file = if (r.origin == CamOrigin.PATTERN) null else media?.let { routes?.mediaFile(it) }
            return Source(own, deliver, v2, controls, picture?.let { CameraSpecResolver.hostStill(own.caps, it) }, minIntervalMs, null, StaticSpec(r, file, told))
        }
        val lens = servingLens(camera) ?: own
        val remap = Remap(lens.caps.orientation, own.caps.orientation, r.mirror).takeUnless { !it.mirror && CamGeometry.mod360(it.from + 360 - it.to) == 0 }
        // a turned or mirrored picture cannot come out of the sensor's own JPEG: its stills are the (remapped) preview frame
        return Source(lens, deliver, v2, controls, if (remap == null) picture?.let { CameraSpecResolver.hostStill(lens.caps, it) } else null, minIntervalMs, remap, null)
    }

    /**
     * The route of a running preview changed: [old] is closed (a phone camera it used is free for another guest camera that
     * is swapping at the same moment) and the new source opened, retried for a moment while the phone camera is still busy.
     * Returns the last source tried; it is closed when nothing worked.
     */
    private fun swapSource(camera: Int, old: Source, make: (Controls) -> Source): Source {
        val controls = old.currentControls()
        old.close()
        var current = old
        repeat(SWAP_TRIES) {
            val next = make(controls)
            if (!sources.replace(camera, current, next)) { next.close(); return current }
            current = next
            if (!permitted()) { next.close(); return next }
            next.open()
            if (next.first.await(5, TimeUnit.SECONDS) && !next.closed.get() && next.latest.get() != null) return next
            next.close()
            Thread.sleep(300)
        }
        return current
    }

    private fun serveClient(client: LocalSocket) {
        client.soTimeout = 5000
        val input = DataInputStream(client.inputStream)
        val first = ByteArray(CameraProtocol.REQUEST_BYTES)
        input.readFully(first)
        val output = client.outputStream
        fun error(code: Int) { output.write(CameraProtocol.header("ERR1", code)); output.flush() }
        if (CameraProtocolV2.isV2(first)) {
            val full = first.copyOf(CameraProtocolV2.REQUEST_BYTES)
            input.readFully(full, first.size, full.size - first.size)
            val r = CameraProtocolV2.request(full) ?: return
            serveV2(client, r, ::error)
            return
        }
        val command = CameraProtocol.request(first) ?: return
        if (command.operation == 0) {
            output.write(CameraProtocol.information(if (exposed()) infos(HostCameraCaps.legacyView(lenses)) else emptyList()))
            output.flush(); return
        }
        if (!permitted()) { error(-13); return }
        if (lenses.getOrNull(command.camera) == null) { error(-19); return }
        if (command.operation == 2) {
            val frame = sources[command.camera]?.latest?.get() ?: run { error(-19); return }
            if (!permitted()) { error(-13); return }
            val jpeg = ByteArrayOutputStream()
            if (!YuvImage(frame.nv21, ImageFormat.NV21, frame.width, frame.height, null)
                    .compressToJpeg(Rect(0, 0, frame.width, frame.height), command.quality, jpeg)) { error(-5); return }
            val bytes = jpeg.toByteArray()
            if (bytes.size !in 1..CameraProtocol.MAX_JPEG_BYTES) { error(-5); return }
            output.write(CameraProtocol.header("JPG1", bytes.size, frame.timestamp)); output.write(bytes); output.flush()
            return
        }
        val vga = CamSize(CameraProtocol.WIDTH, CameraProtocol.HEIGHT)
        val vgaControls = Controls(15000, 30000, 100, 0, CameraProtocolV2.FOCUS_FIXED, 0)
        streamPreview(command.camera, vgaControls, { c -> buildSource(command.camera, vga, false, c, null, 60) }, client) { frame ->
            output.write(CameraProtocol.header("FRM1", frame.nv21.size, frame.timestamp)); output.write(frame.nv21)
        }
    }

    private fun serveV2(client: LocalSocket, r: CameraProtocolV2.Request, error: (Int) -> Unit) {
        val output = client.outputStream
        if (r.operation == CameraProtocolV2.OP_INFO) {
            output.write(CameraProtocol.information(if (exposed()) infos(HostCameraCaps.legacyView(lenses)) else emptyList()))
            output.flush(); return
        }
        if (r.operation == CameraProtocolV2.OP_LENSES) {
            output.write(CameraProtocol.information(if (exposed()) infos(lenses) else emptyList(), "INF2"))
            output.flush(); return
        }
        if (lenses.getOrNull(r.camera) == null) { error(-19); return }
        val lens = servingLens(r.camera) ?: run { error(-19); return }
        val res = resolvedFor(r.camera) ?: run { error(-19); return }
        if (r.operation == CameraProtocolV2.OP_PARAMS) {
            if (!exposed()) { error(-13); return }
            output.write(CameraProtocolV2.params(res.paramString())); output.flush(); return
        }
        if (!permitted()) { error(-13); return }
        val running = sources[r.camera]
        val controls = Controls(r.fpsLo, r.fpsHi, CameraSpecResolver.hostZoom(lens.caps, r.zoom.coerceAtMost(res.zoomRatios.last())), r.flash, r.focus, r.ev)
        when (r.operation) {
            CameraProtocolV2.OP_CONTROL -> {
                if (running == null) { error(-19); return }
                running.update(controls); output.write(CameraProtocolV2.ack(0)); output.flush(); return
            }
            CameraProtocolV2.OP_FOCUS -> {
                if (running == null) { error(-19); return }
                output.write(CameraProtocolV2.ack(running.autofocus())); output.flush(); return
            }
            CameraProtocolV2.OP_STILL -> {
                if (running == null) { error(-19); return }
                val picture = res.pictureSizes.firstOrNull { it.w == r.pictureWidth && it.h == r.pictureHeight } ?: res.picture
                val shot = running.still(CameraSpecResolver.hostStill(lens.caps, picture), r.quality, r.rotation, r.flash) ?: run { error(-5); return }
                if (!permitted()) { error(-13); return }
                output.write(CameraProtocolV2.header("JPG2", shot.bytes.size, shot.width, shot.height, shot.timestamp))
                output.write(shot.bytes); output.flush(); return
            }
        }
        // preview: only sizes the guest was told about
        val size = (res.previewSizes + res.videoSizes).firstOrNull { it.w == r.width && it.h == r.height } ?: run { error(-22); return }
        val picture = res.pictureSizes.firstOrNull { it.w == r.pictureWidth && it.h == r.pictureHeight } ?: res.picture
        streamPreview(r.camera, controls, { c -> buildSource(r.camera, size, true, c, picture, 0) }, client) { frame ->
            output.write(CameraProtocolV2.header("FRM2", frame.nv21.size, frame.width, frame.height, frame.timestamp)); output.write(frame.nv21)
        }
    }

    /**
     * Opens a source made by [make] for [camera] and writes every new frame with [write] until the guest or the host stops it.
     * When the camera's route is changed in the manager meanwhile, the source is replaced and the stream goes on.
     */
    private fun streamPreview(camera: Int, initial: Controls, make: (Controls) -> Source, client: LocalSocket, write: (Frame) -> Unit) {
        val output = client.outputStream
        fun error(code: Int) { output.write(CameraProtocol.header("ERR1", code)); output.flush() }
        var seenVersion = routes?.version ?: 0
        var seenRoute = route(camera)      // read before the source is made, so a change in between is noticed by the loop
        var source = make(initial)
        if (sources.putIfAbsent(camera, source) != null) { source.close(); error(-16); return }
        try {
            // Recheck after registration so pause/stop cannot miss a newly registered camera.
            if (!permitted()) { error(-13); return }
            source.open()
            if (!source.first.await(5, TimeUnit.SECONDS) || source.latest.get() == null || !permitted()) { error(-5); return }
            val l = lenses[camera]
            log("camera: ${if (l.caps.facing == 0) "rear" else "front"} preview connected (${source.deliver}${if (source.v2) "" else ", compatibility mode"})" +
                if (seenRoute.isDefault) "" else ", fed by ${describe(camera)}")
            client.soTimeout = 0
            var timestamp = -1L
            var lastSent = 0L
            while (permitted() && !source.closed.get()) {
                val version = routes?.version ?: 0
                if (version != seenVersion) {
                    seenVersion = version
                    val now = route(camera)
                    if (now != seenRoute) {
                        seenRoute = now
                        source = swapSource(camera, source, make)
                        val ok = !source.closed.get()
                        routes?.log("camera $camera: ${if (ok) "now fed by ${describe(camera)}" else "could not switch to ${describe(camera)}"}")
                        log("camera: guest camera $camera ${if (ok) "now fed by ${describe(camera)}" else "switch failed"}")
                        timestamp = -1L
                        continue
                    }
                }
                val seq = source.seq
                val frame = source.latest.get()
                if (frame != null && frame.timestamp != timestamp &&
                    (source.minIntervalMs == 0 || android.os.SystemClock.elapsedRealtime() - lastSent >= source.minIntervalMs)) {
                    write(frame); output.flush(); timestamp = frame.timestamp; lastSent = android.os.SystemClock.elapsedRealtime()
                } else synchronized(source.signal) { if (source.seq == seq) source.signal.wait(if (source.minIntervalMs > 0) 20 else 100) }
            }
        } finally { sources.remove(camera, source); source.close() }
    }

    private inner class Source(private val lens: HostLens, val deliver: CamSize, val v2: Boolean,
                               initial: Controls, private val initialPicture: HostStill?, val minIntervalMs: Int,
                               private val remap: Remap? = null, private val staticSpec: StaticSpec? = null) {
        val latest = AtomicReference<Frame?>()
        val first = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        val signal = Object()
        @Volatile var seq = 0
        @Volatile private var controls = initial
        @Volatile private var staticFeed: CamStaticFeed? = null
        fun currentControls() = controls
        private val thread = HandlerThread("host-camera").apply { start() }
        private val handler = Handler(thread.looper)
        @Volatile private var reader: ImageReader? = null
        @Volatile private var jpegReader: ImageReader? = null
        @Volatile private var jpegSize: CamSize? = null
        @Volatile private var jpegMaxRes = false
        /** the still this session was last configured for (a fallback may have given another size) */
        @Volatile private var stillWanted: HostStill? = null
        @Volatile private var stillViaPreview = !v2
        @Volatile private var device: CameraDevice? = null
        @Volatile private var session: CameraCaptureSession? = null
        @Volatile private var ready = CountDownLatch(1)
        @Volatile private var opening = false
        @Volatile private var afState = -1
        private val stills = LinkedBlockingQueue<StillResult>(1)

        // the stream the camera produces: v2 the host's size nearest the one the guest chose (scaled to it, so a size the host lacks works
        // too), v1 the host size nearest 640x480 (scaled to 640x480)
        private val readerSize: CamSize = if (v2) CameraSpecResolver.hostStream(lens.caps, deliver) else
            lens.caps.yuvSizes.filter { it.w in 2..1920 && it.h in 2..1080 }.minByOrNull { kotlin.math.abs(it.px - deliver.px) }
                ?: lens.caps.yuvSizes.first()

        @SuppressLint("MissingPermission")
        @Synchronized
        fun open() {
            if (closed.get() || !permitted()) return
            staticSpec?.let { sp ->
                // a file or the test pattern: no phone camera is opened
                val feed = CamStaticFeed(sp.route, sp.file, sp.sensor, deliver, { controls.fpsHi / 1000 }, { nv21, w, h, ts ->
                    if (!closed.get()) { latest.set(Frame(nv21, ts, w, h)); first.countDown(); synchronized(signal) { seq++; signal.notifyAll() } }
                }, log)
                staticFeed = feed; feed.start()
                return
            }
            val service = manager ?: error("Host camera service unavailable")
            val images = ImageReader.newInstance(readerSize.w, readerSize.h, ImageFormat.YUV_420_888, 3)
            reader = images
            if (closed.get()) { images.close(); return }
            images.setOnImageAvailableListener({ input ->
                val image = runCatching { input.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    if (closed.get() || !permitted()) return@setOnImageAvailableListener
                    val crop = image.cropRect
                    val nv21 = Yuv420Converter.nv21(image.width, image.height,
                        image.planes.map { Yuv420Converter.Plane(it.buffer, it.rowStride, it.pixelStride) },
                        crop.left and -2, crop.top and -2, crop.width() and -2, crop.height() and -2, deliver.w, deliver.h)
                        .let { f -> if (remap == null) f else CamFrames.render(CamFrames.fromNv21(f, deliver.w, deliver.h), deliver.w, deliver.h, remap.from, remap.mirror, remap.to, CamFit.FILL) }
                    latest.set(Frame(nv21, image.timestamp, deliver.w, deliver.h)); first.countDown()
                    synchronized(signal) { seq++; signal.notifyAll() }
                } catch (e: Exception) { log("camera: frame conversion failed: ${e.message}"); close() }
                finally { image.close() }
            }, handler)
            opening = true
            try { service.openCamera(lens.id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera; opening = false
                    if (closed.get() || !permitted()) { close(); return }
                    configure(initialPicture)
                }
                override fun onDisconnected(camera: CameraDevice) { device = camera; opening = false; camera.close(); close() }
                override fun onError(camera: CameraDevice, error: Int) { device = camera; opening = false; log("camera: host error $error"); camera.close(); close() }
                override fun onClosed(camera: CameraDevice) { thread.quitSafely() }
            }, handler) } catch (e: Exception) { opening = false; close(); throw e }
        }

        /** (Re)creates the capture session: the preview stream plus, for real stills, a JPEG stream of [picture]. */
        @Suppress("DEPRECATION")
        private fun configure(picture: HostStill?) {
            val camera = device ?: return
            val images = reader ?: return
            ready = CountDownLatch(1)
            stillWanted = picture
            runCatching { session?.close() }; session = null
            runCatching { jpegReader?.close() }; jpegReader = null; jpegSize = null; jpegMaxRes = false
            val targets = arrayListOf<Surface>(images.surface)
            if (v2 && picture != null) {
                runCatching {
                    val size = picture.size
                    val jr = ImageReader.newInstance(size.w, size.h, ImageFormat.JPEG, 1)
                    jr.setOnImageAvailableListener({ r ->
                        val image = runCatching { r.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                        try {
                            val b = image.planes[0].buffer; val bytes = ByteArray(b.remaining()); b.get(bytes)
                            stills.clear(); stills.offer(StillResult(bytes, size.w, size.h, image.timestamp))
                        } finally { image.close() }
                    }, handler)
                    jpegReader = jr; jpegSize = size; jpegMaxRes = picture.maxRes; targets += jr.surface
                }.onFailure { log("camera: no still stream: ${it.message}") }
            }
            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(capture: CameraCaptureSession) {
                    session = capture
                    if (closed.get() || !permitted()) { close(); return }
                    stillViaPreview = jpegReader == null
                    startRepeating()
                    ready.countDown()
                }
                override fun onConfigureFailed(capture: CameraCaptureSession) {
                    runCatching { capture.close() }
                    if (jpegReader != null) {
                        // this phone does not allow the preview and that still together: the biggest normal-mode still, else the preview frame
                        val next = if (jpegMaxRes) lens.caps.jpegSizes.maxByOrNull { it.px }?.let { HostStill(it, false) } else null
                        log("camera: still stream ${jpegSize}${if (jpegMaxRes) " (maximum-resolution mode)" else ""} not combinable with the preview, " +
                            if (next != null) "stills use ${next.size}" else "stills use the preview frame")
                        configure(next)
                    } else close()
                }
            }
            try {
                val jr = jpegReader
                if (jr != null && jpegMaxRes && Build.VERSION.SDK_INT >= 32) {
                    // the sensor's full array is its own pixel mode: the still stream says so, the preview stays in the default mode
                    val still = OutputConfiguration(jr.surface).apply { addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION) }
                    camera.createCaptureSessionByOutputConfigurations(listOf(OutputConfiguration(images.surface), still), callback, handler)
                } else camera.createCaptureSession(targets, callback, handler)
            } catch (e: Exception) { log("camera: session failed: ${e.message}"); close() }
        }

        private fun applyCommon(b: CaptureRequest.Builder, c: Controls, maxRes: Boolean = false) {
            val caps = lens.caps
            if (maxRes) {
                // the full-array mode: no zoom or rate to set (the crop would be in the other mode's coordinates), focus as asked
                if (Build.VERSION.SDK_INT >= 31) b.set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                applyFocus(b, c); return
            }
            val want = Range(c.fpsLo / 1000, c.fpsHi / 1000)
            val ranges = lens.chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
            val fps = ranges.firstOrNull { it == want } ?: ranges.minByOrNull { kotlin.math.abs(it.upper - want.upper) * 4 + kotlin.math.abs(it.lower - want.lower) }
            if (fps != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
            val zoom = c.zoom / 100f
            if (zoom > 1f) {
                if (Build.VERSION.SDK_INT >= 30 && lens.chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null) {
                    b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
                } else lens.chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { a ->
                    val w = (a.width() / zoom).toInt() and -2; val h = (a.height() / zoom).toInt() and -2
                    b.set(CaptureRequest.SCALER_CROP_REGION, Rect(a.centerX() - w / 2, a.centerY() - h / 2, a.centerX() + w / 2, a.centerY() + h / 2))
                }
            } else if (Build.VERSION.SDK_INT >= 30 && lens.chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null) {
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f)
            }
            applyFocus(b, c)
            if (caps.evStep > 0f) b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, c.ev.coerceIn(caps.evMin, caps.evMax))
        }

        /** The guest's focus mode on this lens: the mode itself when the host has it, else the nearest it has, else fixed focus. */
        private fun applyFocus(b: CaptureRequest.Builder, c: Controls) {
            val caps = lens.caps
            fun has(bit: Int) = caps.focusBits and bit != 0
            val legacy = caps.focusBits == 0 && caps.autofocus     // caps built without the focus set: the three modes of the first bridge
            val auto = has(Focus.AUTO) || legacy; val cp = has(Focus.CONTINUOUS_PICTURE) || legacy; val cv = has(Focus.CONTINUOUS_VIDEO) || legacy
            val mode = when (c.focus) {
                CameraProtocolV2.FOCUS_AUTO -> if (auto) CaptureRequest.CONTROL_AF_MODE_AUTO else CaptureRequest.CONTROL_AF_MODE_OFF
                CameraProtocolV2.FOCUS_CONTINUOUS_VIDEO -> if (cv) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO else if (cp) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE else CaptureRequest.CONTROL_AF_MODE_OFF
                CameraProtocolV2.FOCUS_CONTINUOUS_PICTURE -> if (cp) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE else if (cv) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CaptureRequest.CONTROL_AF_MODE_OFF
                CameraProtocolV2.FOCUS_MACRO -> if (has(Focus.MACRO)) CaptureRequest.CONTROL_AF_MODE_MACRO else if (auto) CaptureRequest.CONTROL_AF_MODE_AUTO else CaptureRequest.CONTROL_AF_MODE_OFF
                CameraProtocolV2.FOCUS_EDOF -> if (has(Focus.EDOF)) CaptureRequest.CONTROL_AF_MODE_EDOF else if (cp) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE else CaptureRequest.CONTROL_AF_MODE_OFF
                else -> CaptureRequest.CONTROL_AF_MODE_OFF
            }
            b.set(CaptureRequest.CONTROL_AF_MODE, mode)
            // infinity: focus off and the lens at its far end (only a lens with a focus motor can be told)
            if (c.focus == CameraProtocolV2.FOCUS_INFINITY && mode == CaptureRequest.CONTROL_AF_MODE_OFF && has(Focus.INFINITY)) b.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
        }

        private fun startRepeating() {
            val camera = device ?: return; val capture = session ?: return; val images = reader ?: return
            runCatching {
                val c = controls
                val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(images.surface) }
                applyCommon(b, c)
                if (lens.caps.flash) b.set(CaptureRequest.FLASH_MODE,
                    if (c.flash == CameraProtocolV2.FLASH_TORCH) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
                capture.setRepeatingRequest(b.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                        afState = result.get(CaptureResult.CONTROL_AF_STATE) ?: -1
                    }
                }, handler)
            }.onFailure { log("camera: request failed: ${it.message}"); close() }
        }

        /** zoom, frame rate, flash, focus and exposure while the preview runs */
        fun update(c: Controls) {
            if (c == controls) return
            controls = c
            handler.post { if (!closed.get()) startRepeating() }
        }

        /** Real autofocus: 1 focused, 0 not, negative errno. */
        fun autofocus(): Int {
            if (staticFeed != null) return 1      // a picture from a file is always in focus
            val camera = device ?: return -19; val capture = session ?: return -19; val images = reader ?: return -19
            if (!lens.caps.autofocus) return 1
            return runCatching {
                afState = -1
                val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(images.surface) }
                applyCommon(b, controls)
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                capture.capture(b.build(), null, handler)
                var result = 0
                val end = System.nanoTime() + 3_000_000_000L
                while (System.nanoTime() < end && !closed.get()) {
                    val s = afState
                    if (s == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || s == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED) { result = 1; break }
                    if (s == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) break
                    Thread.sleep(40)
                }
                val cancel = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(images.surface) }
                applyCommon(cancel, controls)
                cancel.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                runCatching { capture.capture(cancel.build(), null, handler) }
                result
            }.getOrElse { -5 }
        }

        /** A still: a real full-size Camera2 JPEG when the phone allows it next to the preview, else the preview frame as JPEG. */
        fun still(picture: HostStill, quality: Int, rotation: Int, flash: Int): StillResult? {
            staticFeed?.let { feed ->
                // the current picture at the size of the still: an image or the video's last frame, scaled as the preview is
                val w = picture.size.w; val h = picture.size.h
                val nv21 = feed.snapshot(w, h) ?: return null
                val out = ByteArrayOutputStream(nv21.size / 4)
                if (!YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), quality, out)) return null
                return StillResult(withOrientation(out.toByteArray(), rotation), w, h, android.os.SystemClock.elapsedRealtimeNanos())
            }
            if (!stillViaPreview && stillWanted != picture) {
                handler.post { if (!closed.get()) configure(picture) }
                if (!ready.await(6, TimeUnit.SECONDS)) return null
            }
            val camera = device; val capture = session; val jr = jpegReader
            if (!stillViaPreview && camera != null && capture != null && jr != null) {
                val shot = runCatching {
                    val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply { addTarget(jr.surface) }
                    applyCommon(b, controls, jpegMaxRes)
                    b.set(CaptureRequest.JPEG_QUALITY, quality.toByte())
                    b.set(CaptureRequest.JPEG_ORIENTATION, rotation)
                    if (lens.caps.flash) when (flash) {
                        CameraProtocolV2.FLASH_AUTO -> b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
                        CameraProtocolV2.FLASH_ON -> b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
                        CameraProtocolV2.FLASH_TORCH -> b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                    }
                    stills.clear()
                    capture.capture(b.build(), null, handler)
                    stills.poll(10, TimeUnit.SECONDS)
                }.onFailure { log("camera: still failed: ${it.message}") }.getOrNull()
                if (shot != null && shot.bytes.size in 1..CameraProtocolV2.MAX_JPEG_BYTES) return shot
                log("camera: full-size still failed, using the preview frame")
            }
            val frame = latest.get() ?: return null
            val out = ByteArrayOutputStream(frame.nv21.size / 4)
            if (!YuvImage(frame.nv21, ImageFormat.NV21, frame.width, frame.height, null)
                    .compressToJpeg(Rect(0, 0, frame.width, frame.height), quality, out)) return null
            return StillResult(withOrientation(out.toByteArray(), rotation), frame.width, frame.height, frame.timestamp)
        }

        @Synchronized
        fun close() {
            closed.set(true); first.countDown(); latest.set(null); ready.countDown()
            staticFeed?.close()
            synchronized(signal) { signal.notifyAll() }
            runCatching { session?.close() }; runCatching { device?.close() }; runCatching { reader?.close() }; runCatching { jpegReader?.close() }
            // An in-flight open must deliver onOpened so its CameraDevice can be closed.
            if (device == null && !opening) thread.quitSafely()
        }
    }

    /** the same EXIF orientation segment the HAL used to add, for a JPEG made from a preview frame */
    private fun withOrientation(jpeg: ByteArray, rotation: Int): ByteArray {
        if (jpeg.size < 2 || jpeg[0] != 0xff.toByte() || jpeg[1] != 0xd8.toByte()) return jpeg
        val exif = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe1.toByte(), 0, 0x22, 'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0,
            'I'.code.toByte(), 'I'.code.toByte(), 42, 0, 8, 0, 0, 0, 1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0)
        exif[30] = when (rotation) { 90 -> 6; 180 -> 3; 270 -> 8; else -> 1 }
        return exif + jpeg.copyOfRange(2, jpeg.size)
    }

    private companion object {
        /** how often a route change retries a phone camera that another guest camera still holds */
        const val SWAP_TRIES = 10
    }
}
