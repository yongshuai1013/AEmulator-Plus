package app.aemu.core

import org.junit.Assert.*
import org.junit.Test

/**
 * A full block OTA verifies the image it wrote with range_sha1 after block_image_update. That must not make the package look
 * like an incremental one that "does not say which build it is for" (LG G Watch, platina 6.0.1 MEC23G, build 2576000).
 */
class DeltaOtaFullBlockTest {
    /** updater-script of signed-platina-ota-2576000.zip, word for word */
    private val platina = """
(!less_than_int(1454364361, getprop("ro.build.date.utc"))) || abort("Can't install this package (Mon Feb  1 22:06:01 UTC 2016) over newer build (" + getprop("ro.build.date") + ").");
getprop("ro.product.device") == "dory" || abort("This package is for \"dory\" devices; this is a \"" + getprop("ro.product.device") + "\".");
ui_print("Target: lge/platina/dory:6.0.1/MEC23G/2576000:user/release-keys");
show_progress(0.750000, 0);
ui_print("Patching system image unconditionally...");
block_image_update("/dev/block/platform/msm_sdcc.1/by-name/system", package_extract_file("system.transfer.list"), "system.new.dat", "system.patch.dat");
ui_print("Verifying the updated system image...");
if range_sha1("/dev/block/platform/msm_sdcc.1/by-name/system", "2,0,43324") == "ebf4f67e3bdfb8d01bab4529afebe8a95e61572d" then
ui_print("Verified the updated system image.");
else
  abort("system partition has unexpected contents after OTA update");
endif;
show_progress(0.050000, 5);
package_extract_file("boot.img", "/dev/block/platform/msm_sdcc.1/by-name/boot");
show_progress(0.200000, 10);
ui_print("Writing bootloader...");
package_extract_file("bootloader-flag.txt", "/dev/block/platform/msm_sdcc.1/by-name/misc");
package_extract_file("bootloader.aboot.img", "/dev/block/platform/msm_sdcc.1/by-name/aboot");
package_extract_file("bootloader.rpm.img", "/dev/block/platform/msm_sdcc.1/by-name/rpm");
package_extract_file("bootloader.tz.img", "/dev/block/platform/msm_sdcc.1/by-name/tz");
package_extract_file("bootloader.sbl1.img", "/dev/block/platform/msm_sdcc.1/by-name/sbl1");
package_extract_file("bootloader.sdi.img", "/dev/block/platform/msm_sdcc.1/by-name/sdi");
package_extract_file("bootloader.imgdata.img", "/dev/block/platform/msm_sdcc.1/by-name/imgdata");
package_extract_file("bootloader-flag-clear.txt", "/dev/block/platform/msm_sdcc.1/by-name/misc");""".trimIndent()

    @Test fun aFullBlockOtaThatVerifiesItsResultIsStillFull() {
        assertFalse(DeltaOta.patchesExisting(platina))
        val m = DeltaOta.scriptMetadata(platina)
        assertTrue(m.full)
        assertEquals(listOf("dory"), m.preDevice)
    }

    @Test fun anIncrementalBlockOtaChecksTheSourceBeforeUpdating() {
        val script = """
            if range_sha1("/dev/block/by-name/system", "2,0,100") == "ebf4f67e3bdfb8d01bab4529afebe8a95e61572d" || block_image_verify("/dev/block/by-name/system", package_extract_file("system.transfer.list"), "system.new.dat", "system.patch.dat") then
            ui_print("Verified system image...");
            else
            abort("system partition has unexpected contents");
            endif;
            block_image_update("/dev/block/by-name/system", package_extract_file("system.transfer.list"), "system.new.dat", "system.patch.dat");
            range_sha1("/dev/block/by-name/system", "2,0,100") == "ebf4f67e3bdfb8d01bab4529afebe8a95e61572d" || abort("bad");
        """.trimIndent()
        assertTrue(DeltaOta.patchesExisting(script))
    }

    @Test fun severalPartitionsOfAFullOtaAreStillFull() {
        val script = """
            block_image_update("/dev/block/by-name/system", package_extract_file("system.transfer.list"), "system.new.dat", "system.patch.dat");
            range_sha1("/dev/block/by-name/system", "2,0,100") == "ebf4f67e3bdfb8d01bab4529afebe8a95e61572d" || abort("bad");
            block_image_update("/dev/block/by-name/vendor", package_extract_file("vendor.transfer.list"), "vendor.new.dat", "vendor.patch.dat");
            range_sha1("/dev/block/by-name/vendor", "2,0,100") == "ebf4f67e3bdfb8d01bab4529afebe8a95e61572d" || abort("bad");
        """.trimIndent()
        assertFalse(DeltaOta.patchesExisting(script))
    }

    @Test fun filePatchingStillMeansIncremental() {
        assertTrue(DeltaOta.patchesExisting("apply_patch_check(\"/system/app/A.apk\", \"ebf4f67e3bdfb8d01bab4529afebe8a95e61572d\");"))
        assertTrue(DeltaOta.patchesExisting("run_program PACKAGE:applypatch -c /system/app/A.apk"))
        // a script that checks an image and never updates it is not a full OTA either
        assertTrue(DeltaOta.patchesExisting("range_sha1(\"/dev/block/by-name/system\", \"2,0,100\") == \"ebf4f67e3bdfb8d01bab4529afebe8a95e61572d\" || abort(\"x\");"))
        assertFalse(DeltaOta.patchesExisting("ui_print(\"hello\"); package_extract_file(\"boot.img\", \"/dev/block/by-name/boot\");"))
    }
}
