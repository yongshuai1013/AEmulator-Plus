/* AEmulator Plus, 2026-12-03: host camera passthrough specs and the CAM2 protocol. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class CameraSpecTest {
    /** a 50 MP phone: 8160x6120 full-resolution stills, 4K/1080p/720p/VGA streams, 15-60 fps, 10x zoom, autofocus, flash */
    private val host = HostLensCaps(0, 90,
        yuvSizes = listOf(CamSize(4000, 3000), CamSize(3840, 2160), CamSize(1920, 1080), CamSize(1280, 720), CamSize(640, 480), CamSize(320, 240)),
        jpegSizes = listOf(CamSize(8160, 6120), CamSize(4000, 3000), CamSize(4000, 2250), CamSize(2592, 1944), CamSize(1920, 1080), CamSize(640, 480), CamSize(320, 240)),
        fpsRanges = listOf(FpsRange(15000, 15000), FpsRange(15000, 30000), FpsRange(30000, 30000), FpsRange(60000, 60000), FpsRange(120000, 120000)),
        maxZoom = 10f, focalLengthMm = 5.6f, sensorWidthMm = 9.8f, sensorHeightMm = 7.3f, flash = true, autofocus = true,
        evMin = -12, evMax = 12, evStep = 1f / 6)

    @Test fun hostModePassesTheHostThrough() {
        val r = CameraSpecResolver.resolve(host, LensSpec())
        assertEquals(CamSize(8160, 6120), r.picture)                  // the sensor's own biggest still
        assertTrue(r.pictureSizes.contains(CamSize(8160, 6120)) && r.pictureSizes.contains(CamSize(640, 480)))
        assertEquals(CamSize(1920, 1080), r.preview)                  // the live stream is capped at 1080p for the emulated CPU
        assertEquals(1000, r.zoomRatios.last())                       // the exact host maximum, 10x
        assertTrue(r.fpsRanges.any { it.hi == 60000 } && r.fpsRanges.none { it.hi > 60000 })
        assertEquals(FpsRange(30000, 30000), r.fps)                   // a guest starts at a steady 30, 60 is listed
        assertEquals("auto", r.params["focus-mode-values"]!!.split(',')[1])
        assertEquals("off,auto,on,torch", r.params["flash-mode-values"])
        assertEquals((r.zoomRatios.size - 1).toString(), r.params["max-zoom"])
    }

    @Test fun photoSliderMeansUpTo() {
        val low = CameraSpecResolver.resolve(host, LensSpec(photoMp = 0.3f))
        assertEquals(listOf(CamSize(640, 480)), low.pictureSizes)     // 0.3 MP: only 0.307 MP and 0.077 MP exist, the latter is below 0.3
        val mid = CameraSpecResolver.resolve(host, LensSpec(photoMp = 12f))
        assertEquals(CamSize(4000, 3000), mid.picture)
        assertTrue(mid.pictureSizes.none { it.mp > 12.4 })
        val over = CameraSpecResolver.resolve(host, LensSpec(photoMp = 100f))   // above the host: reported as asked, the host gives its best
        assertTrue(over.picture.mp in 99.0..100.1)
        assertEquals(CamSize(8160, 6120), CameraSpecResolver.hostStill(host, over.picture).size)
    }

    @Test fun lowerThanTheHostGivesLessHigherIsReportedAndGivesTheHostsBest() {
        val r = CameraSpecResolver.resolve(host, LensSpec(preview = "1280x720", video = "640x480", fps = 30, zoom = 4f))
        assertEquals(CamSize(1280, 720), r.preview); assertEquals(CamSize(640, 480), r.video)
        assertTrue(r.fpsRanges.all { it.hi <= 30000 }); assertEquals(400, r.zoomRatios.last())
        // zoom: 25x is told, the host does 10x
        val zoomOver = CameraSpecResolver.resolve(host, LensSpec(zoom = 25f))
        assertEquals(2500, zoomOver.zoomRatios.last()); assertEquals(1000, CameraSpecResolver.hostZoom(host, 2500)); assertEquals(300, CameraSpecResolver.hostZoom(host, 300))
        // fps: 240 is told (steady), the host's best is 120
        val fpsOver = CameraSpecResolver.resolve(host, LensSpec(fps = 240))
        assertTrue(fpsOver.fpsRanges.any { it == FpsRange(240000, 240000) }); assertEquals(FpsRange(240000, 240000), fpsOver.fps)
        // a stream size the host lacks is told as asked and fed from the smallest host size that is not smaller, of the same shape
        val odd = CameraSpecResolver.resolve(host, LensSpec(preview = "1000x700"))
        assertEquals(CamSize(1000, 700), odd.preview); assertTrue(odd.previewSizes.contains(CamSize(1000, 700)))
        assertEquals(CamSize(1280, 720), CameraSpecResolver.hostStream(host, CamSize(1000, 700)))
        assertEquals(CamSize(3840, 2160), CameraSpecResolver.hostStream(host, CamSize(3840, 2160)))
        // bigger than the host's biggest: the host's biggest
        val big = host.copy(yuvSizes = listOf(CamSize(1280, 720), CamSize(640, 480)))
        assertEquals(CamSize(1280, 720), CameraSpecResolver.hostStream(big, CamSize(3840, 2160)))
        // a still: the biggest not above it, of its shape
        assertEquals(CamSize(4000, 3000), CameraSpecResolver.hostStill(host, CamSize(5000, 3750)).size)
        assertEquals(CamSize(4000, 2250), CameraSpecResolver.hostStill(host, CamSize(4096, 2304)).size)
    }

    @Test fun maximumResolutionStillsAreListedAndMarked() {
        val h = host.copy(jpegSizes = host.jpegSizes.filter { it.w <= 4000 }, maxResSizes = listOf(CamSize(8192, 6144)))
        val r = CameraSpecResolver.resolve(h, LensSpec())
        assertTrue(r.pictureSizes.contains(CamSize(8192, 6144)))               // mirrored in the list
        assertEquals(CamSize(4000, 3000), r.picture)                            // the default stays a normal-mode still
        assertEquals("8192x6144", r.params["aemu-maxres"])
        val st = CameraSpecResolver.hostStill(h, CamSize(8192, 6144)); assertEquals(CamSize(8192, 6144), st.size); assertTrue(st.maxRes)
        assertFalse(CameraSpecResolver.hostStill(h, CamSize(4000, 3000)).maxRes)
        assertEquals(CamSize(8192, 6144), CameraSpecResolver.resolve(h, LensSpec(photoMp = 50f)).picture)
        assertEquals(CamSize(4000, 3000), CameraSpecResolver.resolve(h, LensSpec(photoMp = 12.5f)).picture)
    }

    @Test fun lensDetailsAreReportedAsAskedAndPassedAsHostValues() {
        val h = host.copy(aperture = 1.88f, isoMin = 100, isoMax = 6400, colorFilter = 3, hwLevel = 3,
            focusBits = Focus.INFINITY or Focus.AUTO or Focus.MACRO or Focus.CONTINUOUS_VIDEO or Focus.CONTINUOUS_PICTURE or Focus.EDOF)
        val r = CameraSpecResolver.resolve(h, LensSpec())
        assertEquals("1.88", r.params["aemu-aperture"]); assertEquals("100-6400", r.params["aemu-iso"]); assertEquals("3", r.params["aemu-cfa"])
        assertEquals("infinity,auto,macro,continuous-video,continuous-picture,edof", r.params["aemu-focus-modes"])
        assertEquals("continuous-picture,auto,continuous-video", r.params["focus-mode-values"])      // HAL1 keeps the three it can drive
        assertNull(r.params["aemu-hwlevel"])                                                          // the level the HAL honours unless told
        val c = CameraSpecResolver.resolve(h, LensSpec(aperture = 1.2f, isoMax = 25600, colorFilter = 0, focalMm = 8f, sensorWidthMm = 12f, hwLevel = 3,
            flash = 0, focus = Focus.AUTO or Focus.MACRO, orientation = 270))
        assertEquals("1.20", c.params["aemu-aperture"]); assertEquals("100-25600", c.params["aemu-iso"]); assertEquals("0", c.params["aemu-cfa"])
        assertEquals("8.0", c.params["focal-length"]); assertEquals("12.00x8.94", c.params["aemu-sensor-mm"]); assertEquals("3", c.params["aemu-hwlevel"])
        assertEquals("off", c.params["flash-mode-values"]); assertEquals("auto", c.params["focus-mode-values"]); assertEquals("auto,macro", c.params["aemu-focus-modes"])
        assertEquals(270, c.orientation)
        val noFocus = CameraSpecResolver.resolve(h, LensSpec(focus = 0)); assertEquals("fixed", noFocus.params["focus-mode-values"]); assertNull(noFocus.params["aemu-focus-modes"])
        // the numbers a device information app shows
        assertEquals(23.6, LensMath.equivalentMm(5.59f, 8.19f, 6.14f), 0.2)
        assertEquals(4.2, LensMath.cropFactor(8.19f, 6.14f), 0.05)
        assertEquals(1.0, LensMath.pixelUm(8.19f, 8192), 0.05)
        assertEquals(85.0, LensMath.diagonalFov(5.59f, 8.19f, 6.14f), 1.0)
        assertEquals(Focus.AUTO or Focus.MACRO or Focus.CONTINUOUS_PICTURE or Focus.INFINITY, Focus.fromCamera2(setOf(0, 1, 2, 4), true))
        assertEquals(Focus.AUTO, Focus.fromCamera2(setOf(0, 1), false))
    }

    @Test fun lensesOrderAndLegacyView() {
        assertEquals(listOf(0, 1, 2, 3), CameraSpecResolver.order(listOf(0, 1, 0, 0)))
        assertEquals(listOf(2, 0, 1), CameraSpecResolver.order(listOf(1, 1, 0)))             // host indices: the rear one first, then the first front one, then the rest
        assertEquals(listOf(0, 1), CameraSpecResolver.order(listOf(1, 1)))
        assertEquals(2, CameraSpecResolver.legacyCount(listOf(0, 1, 0, 0))); assertEquals(1, CameraSpecResolver.legacyCount(listOf(0, 0, 1)))
        assertEquals(1, CameraSpecResolver.legacyCount(listOf(1))); assertEquals(0, CameraSpecResolver.legacyCount(emptyList()))
        assertEquals(CameraSpec.MAX_LENSES, CameraSpecResolver.order(List(20) { it % 2 }).size)
    }

    @Test fun fixedFocusNoFlashNoZoomHost() {
        val plain = host.copy(autofocus = false, flash = false, maxZoom = 1f, fpsRanges = listOf(FpsRange(15000, 30000)))
        val r = CameraSpecResolver.resolve(plain, LensSpec())
        assertEquals("fixed", r.params["focus-mode-values"]); assertEquals("off", r.params["flash-mode-values"])
        assertEquals("false", r.params["zoom-supported"]); assertEquals(listOf(100), r.zoomRatios)
        assertEquals(FpsRange(15000, 30000), r.fps)
    }

    @Test fun zoomRatiosAreBoundedAndEndExactly() {
        assertEquals(listOf(100), CameraSpecResolver.zoomRatios(100))
        val big = CameraSpecResolver.zoomRatios(3000)
        assertTrue(big.size <= 61); assertEquals(100, big.first()); assertEquals(3000, big.last())
        assertEquals(big, big.sorted().distinct())
    }

    @Test fun parameterStringIsHal1Safe() {
        val r = CameraSpecResolver.resolve(host, LensSpec())
        r.params.forEach { (k, v) -> assertFalse("$k has a separator", v.contains(';') || k.contains('=') || v.contains('\n')) }
        assertTrue(r.paramString().length < CameraProtocolV2.MAX_PARAMS_BYTES)
        assertEquals(r.preview.toString(), r.params["preview-size"])
    }

    @Test fun specRoundTripsAndKeepsOnlyChanges() {
        assertEquals("", CameraSpec().encode())
        val s = CameraSpec(true, LensSpec(photoMp = 12.5f, fps = 30, zoom = 4f), LensSpec(preview = "640x480", video = "320x240"))
        assertEquals(s, CameraSpec.parse(s.encode()))
        assertEquals(CameraSpec(), CameraSpec.parse("custom=0;b.photoMp=junk;f.preview=3x"))   // garbage is ignored
        val full = CameraSpec(true, LensSpec(aperture = 1.88f, focalMm = 5.59f, sensorWidthMm = 8.19f, isoMin = 100, isoMax = 6400, colorFilter = 3,
            orientation = 90, flash = 1, focus = Focus.AUTO or Focus.MACRO, hwLevel = 3), LensSpec(),
            mapOf(2 to LensSpec(photoMp = 50.3f, zoom = 20f), 3 to LensSpec()))
        assertEquals(full, CameraSpec.parse(full.encode()))
        assertEquals(LensSpec(photoMp = 50.3f, zoom = 20f), full.lens(2, 0)); assertEquals(LensSpec(), full.lens(3, 0))   // an override that is all defaults still overrides
        assertEquals(full.back, full.lens(1, 0)); assertEquals(full.front, full.lens(1, 1))
        assertEquals(LensSpec(), CameraSpec.parse("custom=1;b.cfa=9;b.orient=45;b.hw=2;b.flash=5;b.focus=999;b.zoom=900").back.copy(zoom = 0f))   // out-of-range values are dropped
        assertEquals(CameraSpecResolver.MAX_REPORTED_ZOOM, CameraSpec.parse("custom=1;b.zoom=900").back.zoom)
        assertTrue(CameraSpec(false, LensSpec(photoMp = 5f)).lens(0).isHost)                      // custom off: everything is the host's
    }

    private fun v2(vararg f: Pair<Int, Int>): ByteArray {
        val r = CameraProtocolV2.Request(CameraProtocolV2.OP_PREVIEW, 0, 90, 1280, 720, 4000, 3000, 30000, 30000, 250, 0, 2, 0, 90)
        val b = ByteBuffer.wrap(CameraProtocolV2.encode(r)).order(ByteOrder.LITTLE_ENDIAN)
        f.forEach { (index, value) -> b.putInt(4 + index * 4, value) }
        return b.array()
    }

    @Test fun v2RequestRoundTripsAndValidates() {
        val r = CameraProtocolV2.request(v2())!!
        assertEquals(1280, r.width); assertEquals(250, r.zoom); assertEquals(90, r.rotation)
        assertArrayEquals(v2(), CameraProtocolV2.encode(r))
        assertNull(CameraProtocolV2.request(v2(3 to 1281)))                 // odd width
        assertNull(CameraProtocolV2.request(v2(3 to 8000, 4 to 6000)))      // above the 4K stream limit
        assertNull(CameraProtocolV2.request(v2(9 to 99)))                   // zoom under 1x
        assertNull(CameraProtocolV2.request(v2(7 to 40000, 8 to 30000)))    // fps low above high
        assertNull(CameraProtocolV2.request(v2(13 to 45)))                  // rotation
        assertNull(CameraProtocolV2.request(v2(0 to 9)))                    // operation
        assertNull(CameraProtocolV2.request(v2().copyOf(40)))
        assertTrue(CameraProtocolV2.isV2(v2())); assertFalse(CameraProtocolV2.isV2("CAM1".toByteArray() + ByteArray(12)))
    }

    @Test fun v2RepliesAreFramedAsTheHalReadsThem() {
        val f = ByteBuffer.wrap(CameraProtocolV2.header("FRM2", 1280 * 720 * 3 / 2, 1280, 720, 99L)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(24, f.capacity()); assertEquals(1280, f.getInt(8)); assertEquals(720, f.getInt(12)); assertEquals(99L, f.getLong(16))
        assertEquals(24, CameraProtocolV2.header("JPG2", 25_000_000, 8160, 6120, 1L).size)    // a 50 MP JPEG fits
        val p = ByteBuffer.wrap(CameraProtocolV2.params("zoom=0")).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(6, p.getInt(4)); assertEquals(14, p.capacity())
        assertEquals(16, CameraProtocolV2.ack(1).size)
    }

    @Test(expected = IllegalArgumentException::class) fun rejectsWrongFrameSize() { CameraProtocolV2.header("FRM2", 100, 1280, 720, 0) }
    @Test(expected = IllegalArgumentException::class) fun rejectsHugeJpeg() { CameraProtocolV2.header("JPG2", CameraProtocolV2.MAX_JPEG_BYTES + 1, 8160, 6120, 0) }
}
