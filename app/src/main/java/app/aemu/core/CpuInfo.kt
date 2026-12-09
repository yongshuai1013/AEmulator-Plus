package app.aemu.core

import android.os.Build
import java.io.File

object CpuInfo {
    /**
     * Checks if the host device CPU and kernel support 32-bit ARM (AArch32 EL0) execution.
     * On 64-bit-only devices (e.g. Snapdragon 8 Gen 3/4, 8 Elite, Dimensity 9300),
     * this will return false. On devices with AArch32 support, it returns true.
     */
    val hasAArch32: Boolean by lazy {
        Build.SUPPORTED_32_BIT_ABIS.isNotEmpty() || runCatching {
            val f = File("/proc/cpuinfo")
            if (f.canRead()) {
                val t = f.readText()
                t.contains("Features") && (t.contains("swp") || t.contains("half") || t.contains("thumb"))
            } else false
        }.getOrDefault(false)
    }

    /**
     * True if host is running on a 64-bit CPU.
     */
    val is64Bit: Boolean by lazy {
        Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
    }

    /**
     * Added for AEmulator Plus (2026-12-04). The ARMv8 extensions the phone's CPU has, from the "Features" line of the host's
     * /proc/cpuinfo ("atomics" = FEAT_LSE: cas / swp / ldadd, "lrcpc" = ldapr, "ilrcpc" = ldapur / stlur). Android 17 firmware
     * (HyperOS 4.0 for one) is built for ARMv8.2-A, its linker64 has them inline: the runner (native/guest64/isaemu.h) emulates
     * them on a CPU that stops at ARMv8.0 (Cortex-A53 / A73: Snapdragon 66x - 68x, Helio G8x, Exynos 9610 ...), which is slower.
     * null when the file cannot be read (then nothing is claimed either way).
     */
    val hostFeatures: Set<String>? by lazy {
        runCatching {
            File("/proc/cpuinfo").readLines().firstOrNull { it.startsWith("Features") }
                ?.substringAfter(':')?.trim()?.split(' ')?.filter { it.isNotEmpty() }?.toSet()
        }.getOrNull()
    }

    /** "lse=no lrcpc=no lrcpc2=no" for the log, or null when the host's features are unknown. */
    fun isaSummary(): String? = hostFeatures?.let { f ->
        fun yn(b: Boolean) = if (b) "yes" else "no"
        "lse=${yn("atomics" in f)} lrcpc=${yn("lrcpc" in f)} lrcpc2=${yn("ilrcpc" in f)}"
    }

    /** True when the host CPU lacks FEAT_LSE or FEAT_LRCPC (so an ARMv8.2-built guest needs the runner's instruction emulation). */
    fun lacksArmv82Atomics(): Boolean = hostFeatures?.let { "atomics" !in it || "lrcpc" !in it } ?: false
}

