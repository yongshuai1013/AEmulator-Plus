/* AEmulator Super Plus, 2026-10-11: Wi-Fi signal level and neighbouring networks. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.Properties

class WifiNeighborsTest {
    private fun props(s: VmSettings) = Properties().apply { load(ByteArrayInputStream(WifiEmu.encode(WifiEmu.properties(s)))) }

    @Test fun signalBarsMapToRssi() {
        assertEquals("-48", props(VmSettings()).getProperty("rssi"))     // the old fixed value stays the default
        assertEquals("-84", props(VmSettings(wifiSignal = 1)).getProperty("rssi"))
        // Android's calculateSignalLevel(rssi, 5): (rssi + 100) * 4 / 45
        for (bars in 1..4) assertEquals(bars, (WifiEmu.rssiFor(bars) + 100) * 4 / 45)
    }

    @Test fun extraNetworksAreFormattedAndFiltered() {
        val extra1 = WifiNetworkDef("NeighborNet", "secret1234", signal = 3, security = WifiSecurity.WPA2)
        val extraDup = WifiNetworkDef("NeighborNet", "secret1234") // duplicate SSID
        val extraInvalidSec = WifiNetworkDef("ShortPassNet", "short", security = WifiSecurity.WPA2) // short password
        val s = VmSettings(wifiSsid = "Home", wifiExtra = listOf(extra1, extraDup, extraInvalidSec))

        val usable = WifiEmu.usableExtras(s)
        assertEquals(1, usable.size)
        assertEquals("NeighborNet", usable[0].ssid)

        val p = props(s)
        assertTrue(p.containsKey("extras"))
        val extrasLine = p.getProperty("extras")!!
        assertTrue(extrasLine.contains(WifiEmu.bssid("NeighborNet")))
        assertTrue(extrasLine.contains("-63")) // rssi for signal 3

        assertFalse(props(VmSettings(wifiExtra = emptyList())).containsKey("extras"))
    }
}
