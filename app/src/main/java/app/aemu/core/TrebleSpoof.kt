/* Added for AEmulator Plus, 2026-12-08. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

/**
 * Optional properties that make apps see a Project Treble and/or system-as-root device. Spoofed, not emulated: no vendor
 * partition is split off and nothing is remounted.
 *
 * The Treble set is written only after boot completion (and taken back before a zygote restart): the engine boots these
 * images with ro.treble.enabled=false on purpose, and the linker and HAL lookup of the booting system must keep seeing that.
 */
object TrebleSpoof {
    const val MIN_API = 27

    fun supported(api: Int): Boolean = api >= MIN_API

    /** A VNDK version the image already has is kept. */
    fun trebleProps(api: Int, enabled: Boolean, current: (String) -> String?): Map<String, String> {
        if (!enabled || !supported(api)) return emptyMap()
        val vndk = current("ro.vndk.version")?.takeIf { it.isNotEmpty() } ?: api.toString()
        return linkedMapOf("ro.treble.enabled" to "true", "ro.vndk.version" to vndk, "ro.vndk.lite" to "false")
    }

    fun sarProps(api: Int, enabled: Boolean): Map<String, String> =
        if (enabled && supported(api)) mapOf("ro.build.system_root_image" to "true") else emptyMap()

    /** System-as-root mount table: "/" is the system image and /system is not a mount point of its own. */
    fun sarMounts(mounts: LinkedHashMap<String, String>) {
        mounts["/"] = "/dev/root / ext4 ro,relatime 0 0"
        mounts.remove("/system")
    }
}
