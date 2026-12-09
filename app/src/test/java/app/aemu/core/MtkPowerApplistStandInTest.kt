package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-05: HyperOS 4.0 (Android 17) on a MediaTek board. libpowerhalwrap, called by system_server with the ActivityManagerService lock
 * held, waits for IMtkpower_applist/default, whose service the engine skips. Each call stalled the lock and the Watchdog fired.
 */
class MtkPowerApplistStandInTest {
    private val name = "vendor.mediatek.hardware.mtkpower_applist.IMtkpower_applist/default"

    @Test fun everyReleaseFrom12GetsAStandInForTheApplistService() {
        for (api in listOf(31, 32, 33, 34, 35, 36, 37)) {
            val m = Kernel64.standInServices(api)
            assertTrue("api $api", m.containsKey(name))
            assertEquals("system_ext/lib64/libpowerhalwrap.so", m.getValue(name).substringBefore('#'))
            assertEquals("mtkpower_applist", m.getValue(name).substringAfter('#'))
        }
    }

    @Test fun olderReleasesAreUntouched() {
        assertFalse(Kernel64.standInServices(30).containsKey(name))
        assertFalse(Kernel64.standInServices(29).containsKey(name))
    }

    @Test fun kernelsOwnStandInsAreKept() {
        assertEquals(Kernel64.forApi(22).standInServices, Kernel64.standInServices(22))
    }
}
