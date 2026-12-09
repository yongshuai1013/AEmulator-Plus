package app.aemu.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FingerprintSettingTest {
    @Test fun onByDefaultAndIndependentOfOtherHostBridges() {
        val d = VmSettings()
        assertTrue(d.fingerprint)
        assertFalse(d.camera)
        assertFalse(d.microphone)
        assertFalse(d.bluetooth)
        val off = d.copy(fingerprint = false)
        assertFalse(off.fingerprint)
        assertFalse(off.camera)
    }
}
