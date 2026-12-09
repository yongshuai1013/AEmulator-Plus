/* Added for AEmulator Plus, 2026-11-21. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

/**
 * The kind of memory the guest says it has (VM settings > device identity > RAM type). [id] is what VmSettings.ramType holds
 * ("" = the guest's default: nothing is reported). Only the name changes; the amount is the "Guest RAM" setting.
 */
enum class RamType(val id: String, val label: String, val ddr: Int) {
    LPDDR2("lpddr2", "LPDDR2", 2),
    LPDDR3("lpddr3", "LPDDR3", 3),
    LPDDR4("lpddr4", "LPDDR4", 4),
    LPDDR4X("lpddr4x", "LPDDR4X", 4),
    LPDDR5("lpddr5", "LPDDR5", 5),
    LPDDR5X("lpddr5x", "LPDDR5X", 5);

    companion object {
        fun parse(id: String): RamType? = entries.firstOrNull { it.id == id }
    }
}

object RamSpoof {
    /**
     * Properties that tell the guest which memory it has (there is no standard one: vendors and info apps read different names).
     * Modified 2026-12-03: more names (the boot-loader style, the vendor style and the DDR generation number), and
     * [GuestVm] pins them: init scripts and the firmware's own prop files set ro.boot.* / ro.vendor.* again and the app's
     * value was lost, so apps saw the firmware's default instead of the chosen type.
     */
    fun props(type: RamType?, ramMb: Int = 0): Map<String, String> = if (type == null) emptyMap() else linkedMapOf(
        // Added 2026-12-06: ro.boot.hardware.ddr is "<size>,<maker>,<type>" on phones that report it (Inware and similar apps read
        // exactly this one and show "<maker> <size> <type>"). Without a known amount only the type is left out of the string.
        *(if (ramMb > 0) arrayOf("ro.boot.hardware.ddr" to "${(ramMb + 1023) / 1024}GB,Samsung,${type.label}") else emptyArray()),
        "ro.boot.ddr_type" to type.label,
        "ro.boot.ddrtype" to type.label,
        "ro.boot.dram_type" to type.label,
        "ro.boot.ram_type" to type.label,
        "ro.boot.ddr_generation" to type.ddr.toString(),
        "ro.vendor.ddr_type" to type.label,
        "ro.vendor.dram_type" to type.label,
        "ro.vendor.ram_type" to type.label,
        "ro.hardware.ram_type" to type.label,
        "ro.config.ram_type" to type.label,
    )
}
