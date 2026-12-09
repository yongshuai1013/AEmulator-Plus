package app.aemu.core

import java.io.File
import java.nio.file.Files

/**
 * Added for AEmulator Plus (2026-12-08): the names the guest's HAL loaders are told. ro.hardware.egl, ro.hardware.camera and
 * ro.hardware.sensors used to say "aemu" / "aemu_host", which names the emulator to anything that reads the properties.
 *
 *  - camera and sensors: the variant is "oem" (camera.oem.so, sensors.oem.so), a name any vendor might use. Our files of the old
 *    names are removed when found (by content: a firmware's own file of that name is never touched).
 *  - the GPU: the name of the driver a phone has, the spoofed SoC's (adreno, mali...) or else the host's own. libEGL loads
 *    libGLES_<name>.so, so the bridge gets a copy under that name next to libGLES_aemu.so (which stays: the tree fixer and the
 *    start-up checks look for it). The copy is made at every start and taken out again by the tree fixer before it runs, so it is
 *    never mistaken for a firmware driver.
 */
object HalNames {
    const val VARIANT = "oem"
    const val CAMERA = "camera.$VARIANT.so"
    const val SENSORS = "sensors.$VARIANT.so"
    /** the names earlier builds installed */
    const val CAMERA_LEGACY = "camera.aemu_host.so"
    const val SENSORS_LEGACY = "sensors.aemu_host.so"

    private const val BRIDGE = "libGLES_aemu.so"
    private val EGL_DIRS = listOf("system/lib/egl", "vendor/lib/egl", "system/vendor/lib/egl",
        "system/lib64/egl", "vendor/lib64/egl", "system/vendor/lib64/egl")
    /** names that already mean something to libEGL or to this app */
    private val RESERVED = setOf("aemu", "android", "swiftshader", "emulation", "ranchu", "goldfish", "hyperv", "ss", "bridge", "route", "split")
    private val VALID = Regex("[a-z][a-z0-9]{1,15}")

    /** the driver name to tell the guest: the first usable of [spoofed] and [host], or null (then the guest keeps "aemu") */
    fun eglName(spoofed: String?, host: String?): String? {
        for (c in listOf(spoofed, host)) {
            val n = c?.trim()?.lowercase().orEmpty()
            if (VALID.matches(n) && n !in RESERVED) return n
        }
        return null
    }

    private fun sameBytes(a: File, b: File) = a.length() == b.length() && a.readBytes().contentEquals(b.readBytes())
    private fun isLink(f: File) = Files.isSymbolicLink(f.toPath())

    /** takes out the copies of the bridge made under a driver name (see [installEglAlias]); a firmware's own file is not one */
    fun removeEglAliases(root: File) {
        for (d in EGL_DIRS) {
            val bridge = File(root, "$d/$BRIDGE").takeIf { it.isFile } ?: continue
            File(root, d).listFiles()?.forEach { f ->
                if (f.isFile && !isLink(f) && f.name != BRIDGE && f.name.startsWith("libGLES_") && f.name.endsWith(".so") &&
                    runCatching { sameBytes(f, bridge) }.getOrDefault(false)) f.delete()
            }
        }
    }

    /** libGLES_[name].so next to every bridge copy in the tree; false (nothing is left behind) when one cannot be made */
    fun installEglAlias(root: File, name: String): Boolean {
        val made = ArrayList<File>()
        var any = false
        val ok = runCatching {
            for (d in EGL_DIRS) {
                val bridge = File(root, "$d/$BRIDGE").takeIf { it.isFile } ?: continue
                any = true
                val to = File(root, "$d/libGLES_$name.so")
                if (to.exists() || isLink(to)) {
                    if (isLink(to) || !sameBytes(to, bridge)) return@runCatching false     // a firmware's own file under that name
                    continue
                }
                bridge.copyTo(to)
                to.setReadable(true, false); to.setExecutable(true, false)
                made.add(to)
            }
            any
        }.getOrDefault(false)
        if (!ok) made.forEach { it.delete() }
        return ok
    }
}
