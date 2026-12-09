package app.aemu.importer

import net.lingala.zip4j.ZipFile as Zip4jFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.archivers.zip.UnsupportedZipFeatureException
import org.apache.commons.compress.archivers.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

class SamsungRomImportTest {
    @Test fun detectsSamsungFotaMetaZip() {
        for (path in listOf(
            "meta-data/fota.zip",
            "./meta-data/fota.zip",
            "AP_G930F/meta-data/fota.zip",
            "META-DATA/FOTA.ZIP",
            "fota.zip",
            "FOTA.ZIP",
            "meta-data/extra.zip",
        )) {
            assertTrue(path, FirmwareContainers.isSamsungFotaMetaZip(path))
        }
        for (path in listOf(
            "image-walleye.zip",
            "SM-G930F_ROM.zip",
            "AP_G930F.tar.md5",
            "fotakernel.sin",
            "meta-data/info.txt",
            "system/app/Fota.apk",
        )) {
            assertFalse(path, FirmwareContainers.isSamsungFotaMetaZip(path))
        }
    }

    @Test fun detectsEncryptedFotaZipWithFileContextsBin() {
        val dir = Files.createTempDirectory("samsung-fota-test").toFile()
        try {
            val fota = File(dir, "fota.zip")
            Zip4jFile(fota, "fotatest1234".toCharArray()).use { z4 ->
                val params = ZipParameters().apply {
                    isEncryptFiles = true
                    encryptionMethod = EncryptionMethod.ZIP_STANDARD
                    fileNameInZip = "META/file_contexts.bin"
                }
                z4.addStream(ByteArrayInputStream(ByteArray(2048) { 0x42 }), params)
            }

            ZipFile.builder().setFile(fota).get().use { zip ->
                val entries = zip.entries.toList()
                val fc = entries.single()
                assertEquals("META/file_contexts.bin", fc.name)
                assertTrue(FirmwareContainers.isEncryptedZip(entries))
                assertFalse(zip.canReadEntryData(fc))
                // Confirms this reproduces the exact Apache Commons Compress failure seen on Android 7+ Samsung ROMs
                val ex = assertThrows(UnsupportedZipFeatureException::class.java) {
                    zip.getInputStream(fc).use { it.readBytes() }
                }
                assertTrue(ex.message.orEmpty().contains("Unsupported feature encryption used in entry META/file_contexts.bin"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun mixedZipDistinguishesEncryptedFromReadableEntries() {
        val dir = Files.createTempDirectory("samsung-mixed-zip-test").toFile()
        try {
            val mixed = File(dir, "mixed.zip")
            Zip4jFile(mixed, "fotatest1234".toCharArray()).use { z4 ->
                z4.addStream(
                    ByteArrayInputStream(ByteArray(2048) { 0x42 }),
                    ZipParameters().apply {
                        isEncryptFiles = true
                        encryptionMethod = EncryptionMethod.ZIP_STANDARD
                        fileNameInZip = "META/file_contexts.bin"
                    },
                )
                z4.addStream(
                    ByteArrayInputStream("ro.build.version.sdk=24\n".toByteArray()),
                    ZipParameters().apply {
                        isEncryptFiles = false
                        fileNameInZip = "system/build.prop"
                    },
                )
            }

            ZipFile.builder().setFile(mixed).get().use { zip ->
                val entries = zip.entries.toList()
                assertFalse(FirmwareContainers.isEncryptedZip(entries))
                val fc = entries.first { it.name == "META/file_contexts.bin" }
                val prop = entries.first { it.name == "system/build.prop" }
                assertFalse(zip.canReadEntryData(fc))
                assertTrue(zip.canReadEntryData(prop))
                val text = zip.getInputStream(prop).use { String(it.readBytes(), Charsets.UTF_8) }
                assertEquals("ro.build.version.sdk=24\n", text)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun recognizesSamsungAndroid8To14TarPartitionNames() {
        assertTrue(PartitionNames.isSystem("system.img.ext4.lz4"))
        assertTrue(PartitionNames.isVendor("vendor.img.ext4.lz4"))
        assertTrue(PartitionNames.isSuper("super.img"))
        assertTrue(PartKinds.isVendorBoot("vendor_boot.img.lz4"))
        assertTrue(PartitionNames.isRecovery("recovery.img.lz4"))
    }
}
