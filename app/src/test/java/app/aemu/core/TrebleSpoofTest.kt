package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrebleSpoofTest {
    @Test fun offOrBelow81ChangesNothing() {
        assertTrue(TrebleSpoof.trebleProps(26, true) { null }.isEmpty())
        assertTrue(TrebleSpoof.trebleProps(30, false) { null }.isEmpty())
        assertTrue(TrebleSpoof.sarProps(26, true).isEmpty())
        assertTrue(TrebleSpoof.sarProps(30, false).isEmpty())
    }

    @Test fun keepsTheImagesVndkVersion() {
        assertEquals("27", TrebleSpoof.trebleProps(27, true) { null }["ro.vndk.version"])
        assertEquals("28", TrebleSpoof.trebleProps(30, true) { "28" }["ro.vndk.version"])
    }

    @Test fun sarMountTableHasNoSystemMount() {
        val m = linkedMapOf("/" to "rootfs / rootfs ro 0 0", "/system" to "x /system ext4 ro 0 0")
        TrebleSpoof.sarMounts(m)
        assertEquals(setOf("/"), m.keys)
        assertEquals(6, m.getValue("/").split(" ").size)
    }
}
