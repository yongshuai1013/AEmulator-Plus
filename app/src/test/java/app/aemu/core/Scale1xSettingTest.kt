/* AEmulator Plus addition, 2026-12-06. GPL-3.0; see LICENSE. */
package app.aemu.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class Scale1xSettingTest {
    @Test fun offByDefaultAlsoForSavedVmsThatNeverHadIt() {
        assertFalse(VmSettings().scale1x)
        assertFalse(VmSettings.fromJson(JSONObject()).scale1x)
        assertFalse(VmSettings.fromJson(null).scale1x)
    }

    @Test fun survivesJsonRoundTrip() {
        assertFalse(VmSettings.fromJson(VmSettings(scale1x = false).toJson()).scale1x)
        assertTrue(VmSettings.fromJson(VmSettings(scale1x = true).toJson()).scale1x)
    }
}
