package app.aemu.core

import java.io.File
import java.nio.file.Files
import org.junit.Test
import org.junit.Assert.*

class VendorDataDirsTest {
    @Test fun readsDataVendorMkdirLinesFromVendorRc() {
        val root = Files.createTempDirectory("aess-vendor-dirs").toFile()
        try {
            File(root, "vendor/etc/init").mkdirs()
            File(root, "vendor/etc/init/hal.rc").writeText(
                "on post-fs-data\n    mkdir /data/vendor/hal_neuralnetworks_darwinn 0770 system system\n" +
                "    mkdir /data/vendor/hal_neuralnetworks_darwinn/ 0770 system system\n" +
                "    mkdir /data/other 0770 system system\n    mkdir /data/vendor/x_\${ro.board} 0770\n    mkdir /data/vendor/../etc\n")
            assertEquals(listOf("data/vendor/hal_neuralnetworks_darwinn"), TreeFixer.vendorDataDirs(root))
        } finally { root.deleteRecursively() }
    }
}
