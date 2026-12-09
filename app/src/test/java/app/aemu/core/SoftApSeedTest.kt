package app.aemu.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SoftApSeedTest {
    private fun root(tct: Boolean): File {
        val r = createTempDir("softap")
        File(r, "system/framework").mkdirs()
        if (tct) File(r, "system/framework/tct-framework.jar").writeText("x")
        return r
    }

    @Test fun onlyTctFirmwareApi31Plus() {
        assertTrue(SoftApSeed.needed(root(true), 31))
        assertFalse(SoftApSeed.needed(root(true), 30))
        assertFalse(SoftApSeed.needed(root(false), 31))
    }

    @Test fun seedsOnceAndKeepsGuestFile() {
        val r = root(true)
        assertTrue(SoftApSeed.seed(r, 31))
        val f = File(r, SoftApSeed.FILE)
        val first = f.readText()
        assertTrue(first.contains("<SoftAp>") && first.contains("name=\"Passphrase\""))
        f.writeText("guest")
        assertFalse(SoftApSeed.seed(r, 31))
        assertEquals("guest", f.readText())
    }

    @Test fun passphraseIsValidWpa2() {
        val p = SoftApSeed.randomPassphrase()
        assertTrue(p.length in 8..63)
    }
}
