package app.aemu.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SdCardSpoofTest {
    private val gb = 1_000_000_000L

    /** StorageManager.roundStorageSize of Android: the next 1, 2, 4 ... 512 x 10^n bytes at or above the size. */
    private fun round(size: Long): Long {
        var v = 1L; var pow = 1L
        while (v * pow < size) { v = v shl 1; if (v > 512) { v = 1; pow *= 1000 } }
        return v * pow
    }

    @Test fun everyStopIsNamedByItsOwnSize() {
        for (mb in SdCardSpoof.STEPS_MB) {
            assertEquals(mb * 1_000_000L, round(SdCardSpoof.fsBytes(mb)), SdCardSpoof.text(mb))
            assertTrue(SdCardSpoof.fsBytes(mb) < SdCardSpoof.deviceBytes(mb), SdCardSpoof.text(mb))
        }
    }

    @Test fun sliderStopsAndCustom() {
        assertEquals(listOf("512 MB", "1 GB", "2 GB", "4 GB", "8 GB", "16 GB", "32 GB", "64 GB", "128 GB", "256 GB", "512 GB"),
            SdCardSpoof.STEPS_MB.map(SdCardSpoof::text))
        assertEquals(11, SdCardSpoof.stepIndex(1234))
        assertTrue(SdCardSpoof.isCustom(1234))
        assertEquals(1500, SdCardSpoof.parseGb("1,5"))
        assertEquals(24000, SdCardSpoof.parseGb("24"))
        assertNull(SdCardSpoof.parseGb("abc"))
        assertNull(SdCardSpoof.parseGb("0"))
        assertNull(SdCardSpoof.parseGb("1.2.3"))
    }

    @Test fun folderCardFreeSpaceFollowsThePhone() {
        // the phone is 254 of 256 GB full, a 16 GB card: 14 of 16 GB used
        val free = SdCardSpoof.freeBytes(16 * gb, hostFree = 2 * gb)
        assertEquals(14 * gb, SdCardSpoof.usedBytes(16 * gb, free))
        // a roomy phone never reports more than the card holds
        assertEquals(16 * gb, SdCardSpoof.freeBytes(16 * gb, hostFree = 200 * gb))
    }

    @Test fun imageCardFreeSpaceIsTheImagesOwn() {
        // a 4 GB image with 500 MB in it, a 16 GB card: 3.5 GB free, 12.5 of 16 GB used
        val free = SdCardSpoof.freeBytes(16 * gb, hostFree = 200 * gb, imageFree = 3_500_000_000L)
        assertEquals(12_500_000_000L, SdCardSpoof.usedBytes(16 * gb, free))
        // ... but not more than the phone has either
        assertEquals(1 * gb, SdCardSpoof.freeBytes(16 * gb, hostFree = 1 * gb, imageFree = 3 * gb))
    }

    @Test fun kindFollowsTheSize() {
        assertEquals(SdKind.SD, SdKind.AUTO.resolve(2000))
        assertEquals(SdKind.SDHC, SdKind.AUTO.resolve(16000))
        assertEquals(SdKind.SDXC, SdKind.AUTO.resolve(64000))
        assertEquals(SdKind.SDXC, SdKind.SDXC.resolve(512))
    }

    @Test fun offAndUnavailableImageGiveNoCard() {
        assertNull(SdCardSpoof.config(VmSettings()))
        assertNull(SdCardSpoof.sysfs(null))
        if (!SdCardSpoof.IMAGE_CONTENT) assertNull(SdCardSpoof.config(VmSettings(sdSource = SdSource.IMAGE.id)))
        assertEquals(SdSource.DIRECTORY, SdCardSpoof.config(VmSettings(sdSource = SdSource.DIRECTORY.id))?.source)
    }

    @Test fun sysfsDescribesTheCard() {
        val cfg = SdCardSpoof.config(VmSettings(sdSource = "dir", sdSizeMb = 16000, sdBrand = "samsung"))!!
        val m = SdCardSpoof.sysfs(cfg, 7)
        assertEquals("SD", m["sys/block/mmcblk1/device/type"])
        assertEquals("0x00001b", m["sys/block/mmcblk1/device/manfid"])
        assertEquals("EE16G", m["sys/block/mmcblk1/device/name"])
        assertEquals((SdCardSpoof.deviceBytes(16000) / 512).toString(), m["sys/block/mmcblk1/size"])
        assertTrue(m.keys.all { k -> SdCardSpoof.OWNED_DIRS.any { k.startsWith(it) } })
    }

    @Test fun settingsSurviveTheJsonRoundTrip() {
        val s = VmSettings(sdSource = "dir", sdSizeMb = 24000, sdDir = "/storage/emulated/0/Card", sdBrand = "kingston", sdKind = "sdxc")
        val back = VmSettings.fromJson(s.toJson())
        assertEquals(s.sdSource, back.sdSource); assertEquals(24000, back.sdSizeMb); assertEquals(s.sdDir, back.sdDir)
        assertEquals("kingston", back.sdBrand); assertEquals("sdxc", back.sdKind)
    }

    @Test fun ext4ImageFreeSpaceComesFromTheSuperblock() {
        val f = File.createTempFile("card", ".img")
        try {
            val b = ByteArray(4096)
            fun p16(o: Int, v: Int) { b[o] = v.toByte(); b[o + 1] = (v shr 8).toByte() }
            fun p32(o: Int, v: Long) { for (i in 0..3) b[o + i] = (v shr (8 * i)).toByte() }
            p16(1024 + 56, 0xEF53); p32(1024 + 4, 1000); p32(1024 + 12, 250); p32(1024 + 24, 2)   // 4 KiB blocks
            f.writeBytes(b)
            assertEquals(250L * 4096, SdCardSpoof.ImageFree.read(f))
            f.writeBytes(ByteArray(4096))
            assertNull(SdCardSpoof.ImageFree.read(f))
        } finally { f.delete() }
    }
}
