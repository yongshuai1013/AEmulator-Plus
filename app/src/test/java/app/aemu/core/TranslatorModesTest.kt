package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** Which behaviours of the former translator builds apply where: the table in TranslatorModes, one row per build. */
class TranslatorModesTest {
    private fun m(engine: Engine, api: Int, release: String = "4.4", play: Boolean = false) = TranslatorModes.forArm(engine, api, release, play)
    private val roots = TranslatorModes.PATH_TOPDIRS to "1"
    private val thumb = TranslatorModes.THUMB_ODD_PC to "1"
    private val pages = TranslatorModes.FB_PAGES to "2"

    @Test fun kk() = assertEquals(mapOf(roots, thumb), m(Engine.KK, 19))
    @Test fun kkXperiaPlay() = assertEquals(mapOf(roots, thumb, TranslatorModes.MMAP_BASE to "0x20000000"), m(Engine.KK, 10, play = true))
    @Test fun api1() = assertEquals(mapOf(roots, pages), m(Engine.KK, 1, "1.0"))
    @Test fun api2() = assertEquals(mapOf(roots, pages), m(Engine.KK, 2, "1.1"))
    @Test fun api1WithPlayMarkerStaysApi1() = assertEquals(mapOf(roots, pages), m(Engine.KK, 1, "1.0", play = true))
    @Test fun preRelease() = assertEquals(
        mapOf(roots, pages, TranslatorModes.FETCH_READ_EXEC to "1", TranslatorModes.BINDER_WAIT_EINTR to "1"),
        m(Engine.KK, LegacyFirmware.PRE_RELEASE_API, LegacyFirmware.PRE_RELEASE_RELEASE))
    @Test fun preReleaseWithPlayMarkerStaysPreRelease() =
        assertEquals(false, m(Engine.KK, 1, "0.9", play = true).containsKey(TranslatorModes.MMAP_BASE))
    @Test fun nativeEngineHasNone() = assertEquals(emptyMap<String, String>(), m(Engine.N64, 21, play = true))
    @Test fun gbHasNoneOfThem() = assertEquals(emptyMap<String, String>(), m(Engine.GB, 10))
    @Test fun gbXperiaPlayIsOnlyTheBase() = assertEquals(mapOf(TranslatorModes.MMAP_BASE to "0x20000000"), m(Engine.GB, 10, play = true))
    @Test fun gbApi1IsStillGb() = assertEquals(emptyMap<String, String>(), m(Engine.GB, 1, "1.0"))
    @Test fun kkApi3AndUpHasNoPages() = assertEquals(false, m(Engine.KK, 3, "1.5").containsKey(TranslatorModes.FB_PAGES))
}
