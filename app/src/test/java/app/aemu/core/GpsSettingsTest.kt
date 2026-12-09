package app.aemu.core

import org.junit.Assert.*
import org.junit.Test

class GpsSettingsTest {
    @Test fun gpsIsOffByDefaultAndSurvivesJson() {
        assertFalse(VmSettings().gps)
        val s = VmSettings(gps = true, gpsFix = "1.5000000,2.5000000,,10.0")
        val back = VmSettings.fromJson(s.toJson())
        assertTrue(back.gps); assertEquals("1.5000000,2.5000000,,10.0", back.gpsFix)
        assertFalse(VmSettings.fromJson(null).gps)
        // images saved while there was a network-location switch still load
        assertTrue(VmSettings.fromJson(org.json.JSONObject("{\"gps\":true,\"gpsNetwork\":false}")).gps)
    }

    @Test fun supportRules() {
        assertTrue(GpsEmu.supported(Engine.KK, 19, recovery = false, nativeUi = false))
        assertTrue(GpsEmu.supported(Engine.N64, 36, recovery = false, nativeUi = false))
        assertFalse(GpsEmu.supported(Engine.GB, 10, recovery = false, nativeUi = false))
        for (api in 1..8) assertTrue("api $api", GpsEmu.supported(Engine.KK, api, recovery = false, nativeUi = false))   // test provider process
        assertFalse(GpsEmu.supported(Engine.N64, 8, recovery = false, nativeUi = false))
        assertFalse(GpsEmu.supported(Engine.KK, 0, recovery = false, nativeUi = false))
        for (api in 11..13) assertTrue("api $api", GpsEmu.supported(Engine.KK, api, recovery = false, nativeUi = false))   // Honeycomb: the libhardware module
        assertFalse(GpsEmu.supported(Engine.KK, 19, recovery = true, nativeUi = false))
        assertTrue(GpsEmu.settingsInDb(30)); assertFalse(GpsEmu.settingsInDb(31))
        assertTrue(GpsEmu.FEATURE_XML.contains("android.hardware.location.gps"))
        assertFalse(GpsEmu.FEATURE_XML.contains("location.network"))
    }

    @Test fun everyReleaseHasAHardwareInterface() {
        // 2.3 - 7.1: the libhardware module; 8 - 13: HIDL gnss; 14 and later: AIDL gnss, where a service can run
        for (api in 1..8) assertEquals("api $api", GpsEmu.Path.STUB, GpsEmu.path(api, serviceable = false))
        assertTrue(GpsEmu.stubApplies(Engine.KK, 5)); assertFalse(GpsEmu.stubApplies(Engine.KK, 9)); assertFalse(GpsEmu.stubApplies(Engine.N64, 5))
        for (api in GpsEmu.MIN_API..25) assertEquals("api $api", GpsEmu.Path.LEGACY, GpsEmu.path(api, serviceable = true))
        for (api in 26..33) assertEquals("api $api", GpsEmu.Path.HIDL, GpsEmu.path(api, serviceable = true))
        for (api in 34..GpsEmu.MAX_API) assertEquals("api $api", GpsEmu.Path.AIDL, GpsEmu.path(api, serviceable = true))
        // a tree that cannot run a service (32-bit only, no vendor partition) falls back to the module
        for (api in GpsEmu.MIN_API..GpsEmu.MAX_API) assertEquals("api $api", GpsEmu.Path.LEGACY, GpsEmu.path(api, serviceable = false))
    }
}
