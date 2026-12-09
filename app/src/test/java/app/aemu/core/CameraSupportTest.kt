/* AEmulator Plus, 2026-12-05. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraSupportTest {
    @Test fun universalEngineRanges() {
        assertTrue(CameraSupport.supported(Engine.KK, 14)); assertTrue(CameraSupport.supported(Engine.KK, 25))
        assertFalse(CameraSupport.supported(Engine.KK, 26))
        for (api in 5..8) assertTrue(CameraSupport.supported(Engine.KK, api, "AOSP"))   // Eclair / Froyo (openCameraHardware)
        assertFalse(CameraSupport.supported(Engine.KK, 8, "HTC Sense"))
        for (api in 1..4) assertTrue(CameraSupport.supported(Engine.KK, api, "AOSP"))   // Android 1.0 - 1.6 (callback style HAL)
        assertFalse(CameraSupport.supported(Engine.KK, 0))
        assertTrue(CameraSupport.supported(Engine.KK, 9, "AOSP")); assertTrue(CameraSupport.supported(Engine.KK, 10, "Sony"))
        assertFalse(CameraSupport.supported(Engine.KK, 10, "HTC Sense"))
        for (api in 11..13) assertTrue(CameraSupport.supported(Engine.KK, api, "AOSP"))   // Honeycomb (ANativeWindow preview)
        assertFalse(CameraSupport.supported(Engine.KK, 12, "HTC Sense"))
        assertFalse(CameraSupport.supported(Engine.GB, 10))
    }

    @Test fun nativeEngineRange() {
        assertTrue(CameraSupport.supported(Engine.N64, 21)); assertTrue(CameraSupport.supported(Engine.N64, 37))
        assertFalse(CameraSupport.supported(Engine.N64, 20)); assertFalse(CameraSupport.supported(Engine.N64, 38))
    }

    @Test fun legacyAssets() {
        assertEquals("engines/common/libcamera.aemu.so", CameraSupport.legacyAsset(9)); assertEquals("engines/common/libcamera.aemu.so", CameraSupport.legacyAsset(10))
        assertEquals("engines/common/libcamera.aemu22.so", CameraSupport.legacyAsset(8))
        for (api in 5..7) assertEquals("engines/common/libcamera.aemu21.so", CameraSupport.legacyAsset(api))
        for (api in 11..13) assertEquals("engines/common/libcamera.aemu32.so", CameraSupport.legacyAsset(api))
        assertTrue(CameraSupport.legacyApplies(12)); assertFalse(CameraSupport.legacyApplies(14)); assertTrue(CameraSupport.legacyApplies(1)); assertFalse(CameraSupport.legacyApplies(0))
        assertTrue(CameraSupport.legacyUsesCSymbol(8)); assertFalse(CameraSupport.legacyUsesCSymbol(9))
    }

    @Test fun classicGenerations() {
        // read from the firmware's libcameraservice.so: previewEnabled from the January 2009 drop, startRecording from February 2009
        assertEquals("engines/common/libcamera.aemu10.so", CameraSupport.classicAsset("openCameraHardware CameraService"))
        assertEquals("engines/common/libcamera.aemu11.so", CameraSupport.classicAsset("..Client14previewEnabledEv.."))
        assertEquals("engines/common/libcamera.aemu15.so", CameraSupport.classicAsset("previewEnabled startRecording"))
        assertEquals("engines/common/libcamera.aemu15.so", CameraSupport.classicAsset(null))
        assertEquals("engines/common/libcamera.aemu10.so", CameraSupport.legacyAsset(1, "plain"))
        assertEquals("engines/common/libcamera.aemu15.so", CameraSupport.legacyAsset(4, "previewEnabled startRecording"))
        assertEquals("engines/common/libcamera.aemu22.so", CameraSupport.legacyAsset(8, "startRecording"))   // only API 1 - 4 look at the service
    }

    private fun assets(api: Int, has32: Boolean, has34Impl: Boolean = false) =
        CameraSupport.nativePlacements(api, has32, has34Impl).map { it.asset.substringAfterLast('/') }

    @Test fun nativeHalPerRelease() {
        // HAL1 for 5.x - 7.x
        assertEquals(listOf("camera.aemu_host64.so"), assets(22, false))
        assertEquals(listOf("camera.aemu_host64.so", "camera.aemu_host.so"), assets(23, true))
        assertEquals(listOf("camera.aemu_host64.so", "camera.aemu_host_24.so"), assets(25, true))
        // HAL 3.2 for 8.0, 3.3 for 8.1
        assertEquals(listOf("camera.aemu_host3_32.so"), assets(26, false))
        assertEquals(listOf("camera.aemu_host3_32.so"), assets(26, true))
        assertEquals(listOf("camera.aemu_host3_notags.so"), assets(27, true))
        // 9 and 10 keep their HAL1 module 2.4 until the tree has a 3.4 device library; 11 - 17 keep the 3.3 HAL
        assertEquals(listOf("camera.aemu_host64_24.so"), assets(28, true))
        assertEquals(listOf("camera.aemu_host64_24.so"), assets(29, false))
        assertEquals(listOf("camera.aemu_host3.so"), assets(33, true))
        assertEquals(listOf("camera.aemu_host3_notags.so"), assets(37, false))
    }

    @Test fun halThreeFourOnlyWithItsDeviceLibrary() {
        // 9 - 17 with camera.device@3.4-impl.so: the 3.4 HAL, vendor tags only where the table is for (11 - 16)
        assertEquals(listOf("camera.aemu_host3_34_notags.so"), assets(28, true, true))
        assertEquals(listOf("camera.aemu_host3_34_notags.so"), assets(29, false, true))
        assertEquals(listOf("camera.aemu_host3_34.so"), assets(30, true, true))
        assertEquals(listOf("camera.aemu_host3_34.so"), assets(36, false, true))
        assertEquals(listOf("camera.aemu_host3_34_notags.so"), assets(37, false, true))
        // the library never changes 8.0 / 8.1 (their providers have no 3.4 device) or the HAL1 releases
        assertEquals(listOf("camera.aemu_host3_32.so"), assets(26, false, true))
        assertEquals(listOf("camera.aemu_host3_notags.so"), assets(27, false, true))
        assertEquals(listOf("camera.aemu_host64.so", "camera.aemu_host_24.so"), assets(25, true, true))
    }

    @Test fun deviceVersionPerRelease() {
        assertEquals(null, CameraSupport.nativeDeviceVersion(21)); assertEquals(null, CameraSupport.nativeDeviceVersion(25, true))
        assertEquals(0x302, CameraSupport.nativeDeviceVersion(26)); assertEquals(0x303, CameraSupport.nativeDeviceVersion(27))
        assertEquals(null, CameraSupport.nativeDeviceVersion(28)); assertEquals(0x304, CameraSupport.nativeDeviceVersion(28, true))
        assertEquals(0x303, CameraSupport.nativeDeviceVersion(30)); assertEquals(0x304, CameraSupport.nativeDeviceVersion(37, true))
    }

    @Test fun everyHalBuildIsAShippedAsset() {
        val dir = java.io.File("src/main/assets/engines/common")
        for (api in CameraSupport.N64_MIN_API..CameraSupport.N64_MAX_API) for (has34 in listOf(false, true)) for (has32 in listOf(false, true))
            for (p in CameraSupport.nativePlacements(api, has32, has34))
                assertTrue("${p.asset} (api $api) is not in the assets", java.io.File(dir, p.asset.substringAfterLast('/')).isFile)
    }

    @Test fun camera34StackIsShippedAndAppliesToAndroid9Up() {
        val dir = java.io.File("src/main/assets/engines/camera34")
        for (n in CameraSupport.STACK34_FILES) assertTrue("$n is not in the assets", java.io.File(dir, n).let { it.isFile && it.length() > 0 })
        assertEquals(5, CameraSupport.STACK34_FILES.size)
        assertTrue(CameraSupport.stack34Applies(Engine.N64, 28))
        assertTrue(CameraSupport.stack34Applies(Engine.N64, 37))
        assertTrue(!CameraSupport.stack34Applies(Engine.N64, 27))
        assertTrue(!CameraSupport.stack34Applies(Engine.N64, 38))
        assertTrue(!CameraSupport.stack34Applies(Engine.KK, 30))
    }

    @Test fun sensorSizeIsToldToTheGuest() {
        val caps = HostLensCaps(0, 90, listOf(CamSize(1920, 1080), CamSize(640, 480)), listOf(CamSize(4000, 3000)), listOf(FpsRange(15000, 30000)),
            4f, 4.2f, 6.4f, 4.8f, true, true, -4, 4, 0.5f)
        val p = CameraSpecResolver.resolve(caps, LensSpec()).params
        assertEquals("6.40x4.80", p["aemu-sensor-mm"])
    }

    @Test fun aidlProviderRange() {
        assertFalse(CameraSupport.aidlProviderApplies(Engine.N64, 32)); assertTrue(CameraSupport.aidlProviderApplies(Engine.N64, 33))
        assertTrue(CameraSupport.aidlProviderApplies(Engine.N64, 37)); assertFalse(CameraSupport.aidlProviderApplies(Engine.N64, 38))
        assertFalse(CameraSupport.aidlProviderApplies(Engine.KK, 34))
    }

    @Test fun fallbackForMissingBuilds() {
        assertEquals("engines/common/camera.aemu_host3.so", CameraSupport.fallbackAsset("engines/common/camera.aemu_host3_34.so"))
        assertEquals("engines/common/camera.aemu_host3_notags.so", CameraSupport.fallbackAsset("engines/common/camera.aemu_host3_34_notags.so"))
        assertEquals("engines/common/camera.aemu_host3_notags.so", CameraSupport.fallbackAsset("engines/common/camera.aemu_host3_32.so"))
        assertEquals(null, CameraSupport.fallbackAsset("engines/common/camera.aemu_host3.so"))
    }

    /** Every HAL build a release can select must be in the app: a missing one left the guest on the 640x480 camera (0.3 MP everywhere). */
    @Test fun everySelectableHalIsShipped() {
        val dir = java.io.File("src/main/assets")
        if (!dir.isDirectory) return
        for (api in 21..37) for (has34 in listOf(false, true)) for (has32 in listOf(false, true))
            for (p in CameraSupport.nativePlacements(api, has32, has34))
                assertTrue("${p.asset} (api $api) is missing from the assets", java.io.File(dir, p.asset).length() > 0)
    }
}
