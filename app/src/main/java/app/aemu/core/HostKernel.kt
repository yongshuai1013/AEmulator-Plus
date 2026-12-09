package app.aemu.core

/**
 * Added for AEmulator Plus (2026-12-04). The release of the phone's own kernel ("4.19.157-..."), which the 64-bit guest reads with
 * uname(): Android 17's netd (libnetd_updatable_init) aborts on one older than 5.4; see kf_release_floor in native/guest64/kfeat.h.
 */
object HostKernel {
    /** os.version is the kernel release on Android; null when it cannot be read. */
    fun version(): String? = runCatching { System.getProperty("os.version") }.getOrNull()?.takeIf { it.isNotBlank() }

    /**
     * Added for AEmulator Plus (2026-12-07): the release the 64-bit runner shows a guest when the phone's kernel is older, per Android
     * release (the Android common kernel of it; KF_FLOOR in native/guest64/<api>/run64.c). Null where the runner does not do it (below 12).
     */
    fun floorFor(api: Int): String? = when {
        api >= 37 -> "6.1.100-master"
        api == 36 -> "5.10.100-master"
        api >= 34 -> "5.4.100-master"
        api >= 31 -> "4.19.100-master"
        else -> null
    }

    /** True when [release] parses as major.minor[.patch] and is lower than [floor] (same form); false when either cannot be told. */
    fun olderThan(release: String, floor: String): Boolean {
        fun parse(v: String): List<Int>? {
            val m = Regex("""^(\d+)\.(\d+)(?:\.(\d+))?""").find(v) ?: return null
            return listOf(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].ifEmpty { "0" }.toInt())
        }
        val a = parse(release) ?: return false
        val b = parse(floor) ?: return false
        for (i in 0..2) if (a[i] != b[i]) return a[i] < b[i]
        return false
    }

    /** True when the kernel release parses as major.minor and is below the given one; false when it cannot be told. */
    fun below(major: Int, minor: Int): Boolean {
        val m = Regex("""^(\d+)\.(\d+)""").find(version() ?: return false) ?: return false
        val a = m.groupValues[1].toInt(); val b = m.groupValues[2].toInt()
        return a < major || (a == major && b < minor)
    }
}
