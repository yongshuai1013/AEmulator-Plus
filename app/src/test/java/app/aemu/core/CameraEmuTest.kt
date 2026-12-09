package app.aemu.core

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** The camera manager's routes and store, and the geometry that makes a swapped or static picture come out upright. */
class CameraEmuTest {
    private fun tmp(): File = File.createTempFile("cameraemu", "").apply { delete(); mkdirs(); deleteOnExit() }

    // ---- store -------------------------------------------------------------------------------------------------------

    @Test fun defaultRouteIsTheCamerasOwnAndIsNotStored() {
        val s = CameraEmuState().withRoute(0, CamRoute(hostLens = 1)).withRoute(0, CamRoute())
        assertTrue(s.routes.isEmpty())
        assertTrue(CamRoute().isDefault)
        assertFalse(CamRoute(mirror = true).isDefault)
        assertFalse(CamRoute(hostLens = 1).isDefault)
        assertTrue(CamRoute(origin = CamOrigin.PATTERN).isStatic)
    }

    @Test fun jsonRoundTrip() {
        val state = CameraEmuState(
            routes = mapOf(0 to CamRoute(hostLens = 1), 1 to CamRoute(CamOrigin.VIDEO, mediaId = "abc", fit = CamFit.FIT, rotation = 90, mirror = true)),
            media = listOf(CamMedia("abc", "clip.mp4", CamMediaKind.VIDEO, "abc.mp4", 1234)),
        )
        val back = CameraEmuJson.decode(CameraEmuJson.encode(state))
        assertEquals(state.routes, back.routes)
        assertEquals(state.media, back.media)
    }

    @Test fun brokenJsonFallsBackToDefaults() {
        val text = """{"v":1,"routes":[{"camera":0,"origin":"NOPE","hostLens":99,"rotation":45,"fit":"X"},{"camera":99,"origin":"IMAGE"},{"x":1}],
            "media":[{"id":"a","file":"../evil"},{"id":"b","name":"ok","kind":"IMAGE","file":"b.jpg","bytes":5},{"nofile":true}]}"""
        val s = CameraEmuJson.decode(text)
        assertEquals(1, s.routes.size)
        val r = s.route(0)
        assertEquals(CamOrigin.HOST, r.origin); assertEquals(0, r.rotation); assertEquals(CamFit.FILL, r.fit)
        assertTrue(r.hostLens < CameraSpec.MAX_LENSES)
        assertEquals(listOf("b"), s.media.map { it.id })     // a path outside the media folder is never accepted
    }

    @Test fun storePersistsAndNotifies() {
        val dir = tmp(); val file = File(dir, "vm.json")
        val a = CameraEmuStore(file, File(dir, "media"))
        var calls = 0
        a.addListener { calls++ }
        val v0 = a.version
        a.update { it.withRoute(1, CamRoute(hostLens = 0)) }
        assertEquals(1, calls); assertTrue(a.version > v0)
        val b = CameraEmuStore(file, File(dir, "media"))
        assertEquals(CamRoute(hostLens = 0), b.state().route(1))
        file.writeText("not json")
        assertTrue(CameraEmuStore(file).state().routes.isEmpty())    // a damaged file never blocks the VM
    }

    @Test fun updateSanitizesWhatTheUiCouldSend() {
        val s = CameraEmuStore(null)
        s.update { it.withRoute(0, CamRoute(rotation = 33, hostLens = 500)).withRoute(40, CamRoute(origin = CamOrigin.PATTERN)) }
        assertEquals(0, s.state().route(0).rotation)
        assertTrue(s.state().route(0).hostLens < CameraSpec.MAX_LENSES)
        assertFalse(s.state().routes.containsKey(40))
    }

    @Test fun removingMediaFreesTheCamerasUsingIt() {
        val dir = tmp(); val media = File(dir, "media").apply { mkdirs() }
        File(media, "a.jpg").writeText("x"); File(media, "b.jpg").writeText("x")
        val s = CameraEmuStore(File(dir, "vm.json"), media)
        s.update { CameraEmuState(
            mapOf(0 to CamRoute(CamOrigin.IMAGE, mediaId = "a", rotation = 90), 1 to CamRoute(CamOrigin.IMAGE, mediaId = "b")),
            listOf(CamMedia("a", "a.jpg", CamMediaKind.IMAGE, "a.jpg", 1), CamMedia("b", "b.jpg", CamMediaKind.IMAGE, "b.jpg", 1))) }
        assertNotNull(s.mediaFile(s.state().media("a")!!))
        s.removeMedia("a")
        assertNull(s.state().media("a")); assertTrue(s.state().route(0).isDefault)
        assertEquals("b", s.state().route(1).mediaId)
        assertFalse(File(media, "a.jpg").exists()); assertTrue(File(media, "b.jpg").exists())
    }

    @Test fun deleteFilesRemovesEverythingOfAVm() {
        val dir = tmp()
        val s = CameraEmuStore(CameraEmuStore.fileFor(dir, "vm1"), CameraEmuStore.mediaDirFor(dir, "vm1"))
        s.update { it.withRoute(0, CamRoute(hostLens = 1)) }
        File(CameraEmuStore.mediaDirFor(dir, "vm1"), "x.mp4").apply { parentFile.mkdirs(); writeText("x") }
        CameraEmuStore.deleteFiles(dir, "vm1")
        assertFalse(CameraEmuStore.fileFor(dir, "vm1").exists()); assertFalse(CameraEmuStore.mediaDirFor(dir, "vm1").exists())
    }

    @Test fun hostCameraPermissionIsOnlyNeededWhileAPhoneCameraIsUsed() {
        val allStatic = CameraEmuState().withRoute(0, CamRoute(origin = CamOrigin.PATTERN)).withRoute(1, CamRoute(origin = CamOrigin.IMAGE, mediaId = "a"))
        assertFalse(allStatic.usesHostCamera(2))
        assertTrue(allStatic.usesHostCamera(3))                  // a third camera is still on its own phone camera
        assertTrue(CameraEmuState().usesHostCamera(1))
        assertFalse(CameraEmuState().usesHostCamera(0))
    }

    // ---- frames ------------------------------------------------------------------------------------------------------

    private fun pic(w: Int, h: Int, f: (Int, Int) -> Int): YuvPicture =
        YuvPicture(w, h, ByteArray(w * h) { f(it % w, it / w).toByte() }, ByteArray(w * h / 4) { 128.toByte() }, ByteArray(w * h / 4) { 128.toByte() })
    private fun y(nv: ByteArray, w: Int, x: Int, row: Int) = nv[row * w + x].toInt() and 255
    /** 10 20 30 40 / 50 60 70 80 */
    private val grid = pic(4, 2) { x, r -> 10 * (r * 4 + x) + 10 }

    @Test fun unchangedPictureComesOutUnchanged() {
        val o = CamFrames.render(grid, 4, 2, 0, false, 0, CamFit.FILL)
        for (i in 0 until 8) assertEquals(grid.y[i], o[i])
        assertTrue(CamFrames.isIdentity(grid, 4, 2, 0, false, 0))
        assertTrue(CamFrames.isIdentity(grid, 4, 2, 90, false, 90))     // a sensor frame needs the same turn the guest applies
        assertFalse(CamFrames.isIdentity(grid, 4, 2, 0, true, 0))
        assertFalse(CamFrames.isIdentity(grid, 8, 2, 0, false, 0))
    }

    @Test fun frontAndRearMountedOppositeWaysAreTurnedHalfWay() {
        // a rear lens (90) feeding a front camera (270): the frame must be turned by 180
        val o = CamFrames.render(grid, 4, 2, 90, false, 270, CamFit.FILL)
        for (i in 0 until 8) assertEquals(grid.y[7 - i], o[i])
    }

    @Test fun mirrorIsLeftToRightAsThePersonSeesIt() {
        // guest turns by 0: the frame's own columns are mirrored
        var o = CamFrames.render(grid, 4, 2, 0, true, 0, CamFit.FILL)
        assertEquals(40, y(o, 4, 0, 0)); assertEquals(10, y(o, 4, 3, 0)); assertEquals(80, y(o, 4, 0, 1))
        // guest turns by 90: left to right on its screen is up-down in the sensor's frame
        o = CamFrames.render(grid, 4, 2, 90, true, 90, CamFit.FILL)
        assertEquals(50, y(o, 4, 0, 0)); assertEquals(40, y(o, 4, 3, 1))
    }

    @Test fun uprightPictureIsTurnedForTheSensorsMounting() {
        // an upright 4x2 picture for a camera mounted at 90: the guest turns the frame by 90 itself, so it must arrive turned by 270
        val o = CamFrames.render(grid, 2, 4, 0, false, 90, CamFit.FILL)
        // 270 clockwise of [[10 20 30 40],[50 60 70 80]] = [[40 80],[30 70],[20 60],[10 50]]
        assertEquals(40, y(o, 2, 0, 0)); assertEquals(80, y(o, 2, 1, 0)); assertEquals(10, y(o, 2, 0, 3)); assertEquals(50, y(o, 2, 1, 3))
    }

    @Test fun clockwiseQuarterTurn() {
        val o = CamFrames.render(grid, 2, 4, 90, false, 0, CamFit.FILL)
        assertEquals(50, y(o, 2, 0, 0)); assertEquals(10, y(o, 2, 1, 0)); assertEquals(80, y(o, 2, 0, 3)); assertEquals(40, y(o, 2, 1, 3))
    }

    @Test fun fitLeavesBlackBarsAndFillCrops() {
        var o = CamFrames.render(grid, 4, 4, 0, false, 0, CamFit.FIT)
        assertEquals(0, y(o, 4, 0, 0)); assertEquals(10, y(o, 4, 0, 1)); assertEquals(80, y(o, 4, 3, 2)); assertEquals(0, y(o, 4, 3, 3))
        assertEquals(128, o[16].toInt() and 255)                       // the bars have no colour
        o = CamFrames.render(grid, 2, 2, 0, false, 0, CamFit.FILL)
        assertEquals(20, y(o, 2, 0, 0)); assertEquals(30, y(o, 2, 1, 0)); assertEquals(60, y(o, 2, 0, 1)); assertEquals(70, y(o, 2, 1, 1))
    }

    @Test fun scalesToAnySizeTheGuestAsks() {
        val o = CamFrames.render(grid, 8, 4, 0, false, 0, CamFit.FILL)
        assertEquals(10, y(o, 8, 0, 0)); assertEquals(10, y(o, 8, 1, 1)); assertEquals(80, y(o, 8, 7, 3))
        assertEquals(8 * 4 * 3 / 2, o.size)
    }

    @Test fun nv21RoundTripAndColours() {
        val p = CamPattern.base(64, 48)
        val nv = CamFrames.render(p, 64, 48, 0, false, 0, CamFit.FILL)
        assertArrayEquals(nv, CamFrames.render(CamFrames.fromNv21(nv, 64, 48), 64, 48, 0, false, 0, CamFit.FILL))
        val white = CamFrames.fromArgb(IntArray(16) { 0xFFFFFFFF.toInt() }, 4, 4)
        assertTrue((white.y[0].toInt() and 255) >= 254); assertEquals(128, white.u[0].toInt() and 255); assertEquals(128, white.v[0].toInt() and 255)
        val red = CamFrames.fromArgb(IntArray(16) { 0xFFFF0000.toInt() }, 4, 4)
        assertTrue((red.v[0].toInt() and 255) > 240); assertTrue((red.u[0].toInt() and 255) < 100)
    }

    @Test fun patternHasBarsAndAMovingMarker() {
        val base = CamPattern.base(640, 480)
        assertTrue((base.y[10].toInt() and 255) > 230)       // white bar first
        assertTrue((base.y[630].toInt() and 255) < 20)       // black bar last
        assertFalse(CamPattern.withMarker(base, 0).y.contentEquals(CamPattern.withMarker(base, 30).y))
        assertArrayEquals(CamPattern.base(640, 480).y, base.y)    // the marker never changes the base
    }
}
