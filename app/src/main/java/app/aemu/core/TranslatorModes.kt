/* Added for AEmulator Plus, 2026-12-03. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

/**
 * The ARM translator of the universal (KK) and 2.x (GB) engines used to be six builds: libqemu_kk / libqemu_gb, their
 * "xperiaplay" twins, libqemu_arm_1.0 and libqemu_arm_pre1.0. They were binary-patched copies of one another; which patch
 * sat in which build was checked byte by byte against the files themselves:
 *
 * | build                         | guest roots | thumb odd PC | 2-page fb0 | fetch from readable | binder EINTR | mmap base   |
 * |-------------------------------|-------------|--------------|------------|---------------------|--------------|-------------|
 * | libqemu_kk                    | yes         | yes          |            |                     |              | 0x40000000  |
 * | libqemu_kk_xperiaplay         | yes         | yes          |            |                     |              | 0x20000000  |
 * | libqemu_arm_1.0               | yes         |              | yes        |                     |              | 0x40000000  |
 * | libqemu_arm_pre1.0            | yes         |              | yes        | yes                 | yes          | 0x40000000  |
 * | libqemu_gb                    |             |              |            |                     |              | 0x40000000  |
 * | libqemu_gb_xperiaplay         |             |              |            |                     |              | 0x20000000  |
 *
 * There is one translator now (libqemu_aemuplus_arm.so) and each of those behaviours is a switch of it, off unless set here. The
 * choice of the old build was made in GuestRunner.qemu, in this order, and this function repeats that order:
 *   1. a pre-1.0 image                                  -> arm_pre1.0
 *   2. Android 1.x/2 (API 1..2) on the universal engine -> arm_1.0
 *   3. the image's play marker (QemuFallback)           -> the engine's xperiaplay build
 *   4. otherwise                                        -> the engine's build (kk or gb)
 */
object TranslatorModes {
    /** qemu-x86 patch 0109: any top-level directory of the tree is guest-rooted */
    const val PATH_TOPDIRS = "GUEST_PATH_TOPDIRS"
    /** qemu-x86 patch 0108: a Thumb translation at an odd PC clears bit 0 instead of aborting */
    const val THUMB_ODD_PC = "GUEST_THUMB_ODD_PC"
    /** qemu-x86 guest_fb.c: yres_virtual = 2 * yres (the answer of the former 1.0 builds) */
    const val FB_PAGES = "GUEST_FB_PAGES"
    /** qemu-x86 patch 0111: instruction fetch from readable memory (READ_IMPLIES_EXEC of pre-1.0 Android) */
    const val FETCH_READ_EXEC = "GUEST_FETCH_READ_EXEC"
    /** qemu-x86 guest_binder.c: a guest signal interrupts the binder work wait (JamVM of pre-1.0 Android) */
    const val BINDER_WAIT_EINTR = "GUEST_BINDER_WAIT_EINTR"
    /** qemu-x86 patch 0110: the guest mmap/stack base (the "xperiaplay" builds), see [QemuFallback] */
    const val MMAP_BASE = "GUEST_MMAP_BASE"

    /** The variables for an ARM guest on a non-native engine. Empty means "the stock behaviour of the translator". */
    fun forArm(engine: Engine, api: Int, release: String, playMode: Boolean): Map<String, String> {
        if (engine == Engine.N64) return emptyMap()           // the native engine runs libqemu_arm.so, which had none of this
        val kk = engine == Engine.KK
        val pre = LegacyFirmware.isPreRelease(release)
        val api1 = !pre && kk && api in 1..2
        val m = LinkedHashMap<String, String>()
        if (pre || kk) m[PATH_TOPDIRS] = "1"                  // all four builds of the kk family, none of the gb ones
        if (kk && !pre && !api1) m[THUMB_ODD_PC] = "1"        // kk and kk_xperiaplay only
        if (pre || api1) m[FB_PAGES] = "2"                    // arm_1.0 and arm_pre1.0
        if (pre) {                                            // arm_pre1.0 only
            m[FETCH_READ_EXEC] = "1"
            m[BINDER_WAIT_EINTR] = "1"
        }
        if (playMode && !pre && !api1) m[MMAP_BASE] = QemuFallback.MMAP_BASE   // kk_ and gb_xperiaplay
        return m
    }
}
