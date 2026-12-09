/* Added for AEmulator Plus, 2026-12-07. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.File
import java.io.RandomAccessFile

/** Where the guest's SD card keeps its files. [id] is what VmSettings.sdSource holds ("" = off: the shared folder as before). */
enum class SdSource(val id: String) {
    DIRECTORY("dir"),
    IMAGE("img");

    companion object {
        fun parse(id: String): SdSource? = entries.firstOrNull { it.id == id }
    }
}

/** The card class the guest is told (CSD / SCR "type" files). [AUTO] picks the class a card of that size really is. */
enum class SdKind(val id: String, val label: String) {
    AUTO("", "Automatic"),
    SD("sd", "SD"),
    SDHC("sdhc", "SDHC"),
    SDXC("sdxc", "SDXC");

    /** The class this choice means for a card of [mb] MB: SD up to 2 GB, SDHC up to 32 GB, SDXC above (the SD Association's limits). */
    fun resolve(mb: Int): SdKind = if (this != AUTO) this else if (mb <= 2000) SD else if (mb <= 32000) SDHC else SDXC

    companion object {
        fun parse(id: String): SdKind? = entries.firstOrNull { it.id == id }
    }
}

/**
 * The maker the card says it comes from: the one-byte manufacturer id (CID MID), the two-letter OEM id and the five-letter product
 * name prefix. [id] is what VmSettings.sdBrand holds ("" = the first one, [DEFAULT]).
 */
enum class SdBrand(val id: String, val label: String, val manfid: Int, val oemid: String, val product: String) {
    SANDISK("sandisk", "SanDisk", 0x03, "SD", "SU"),
    SAMSUNG("samsung", "Samsung", 0x1b, "SM", "EE"),
    KINGSTON("kingston", "Kingston", 0x41, "42", "SD"),
    LEXAR("lexar", "Lexar", 0x28, "PR", "BR"),
    TRANSCEND("transcend", "Transcend", 0x74, "JE", "SD"),
    TOSHIBA("toshiba", "Toshiba", 0x02, "TM", "SD"),
    SONY("sony", "Sony", 0x1d, "AD", "SD"),
    PANASONIC("panasonic", "Panasonic", 0x01, "PA", "SD");

    companion object {
        val DEFAULT = SANDISK
        fun parse(id: String): SdBrand? = entries.firstOrNull { it.id == id }
    }
}

/** One resolved SD card choice (what VmSettings holds, with every blank filled in). */
data class SdConfig(val source: SdSource, val sizeMb: Int, val dir: String, val image: String, val brand: SdBrand, val kind: SdKind)

/**
 * "SD card" setting (VmSettings.sdSource / sdSizeMb / sdDir / sdImage / sdBrand / sdKind). Off: the shared folder works as it always did.
 *
 * The guest sees a card of the chosen size. What it is told is free is never more than the phone really has:
 *  - folder card: the phone's own free space of that folder, capped at the card size; used = size - free. (Phone 254/256 GB full,
 *    16 GB card: 2 GB free, 14/16 GB used.)
 *  - image card: the free space inside the image, capped the same way; used = size - free. (A 16 GB card whose 4 GB image holds
 *    500 MB: 3.5 GB free, 12.5/16 GB used.)
 * The native side (aemushim.c for the 32-bit guests, run64.c for the 64-bit engines) takes the numbers at every statfs.
 */
object SdCardSpoof {
    /** Slider stops in MB (decimal, as the card is sold: 1 GB = 1000 MB). The stop after the last one is "custom". */
    val STEPS_MB = listOf(512, 1000, 2000, 4000, 8000, 16000, 32000, 64000, 128000, 256000, 512000)
    const val MIN_MB = 8
    const val MAX_MB = 4_000_000
    const val DEFAULT_MB = 16000
    const val DEFAULT_DIR_NAME = "AEmuPlus-SD"

    /**
     * Whether the guest can read and write the files inside a card image. The guest cannot mount an image (no root, no loop device),
     * so that needs the image's filesystem to be written from the host side; until it exists an image card is not offered and a
     * saved one is ignored (the shared folder keeps working), rather than showing a card whose files would never reach the image.
     */
    const val IMAGE_CONTENT = false

    /** The size file of the native 64-bit engines (<root>/dev/.aemu-sdcard): line 1 = the card's size in bytes, then one guest path per line. */
    const val NODE = "dev/.aemu-sdcard"

    /** The free-space file (<root>/dev/.aemu-sdfree): free bytes inside a card image. Absent for a folder card. */
    const val FREE_NODE = "dev/.aemu-sdfree"

    /** The guest paths that are the card besides the ones of the image profile (Sdcard puts a placeholder at each). */
    private val EXTRA_GUEST_PATHS = listOf("storage/self/primary", "mnt/user/0/primary")

    fun sanitizeMb(mb: Int): Int = if (mb in MIN_MB..MAX_MB) mb else DEFAULT_MB

    fun isCustom(mb: Int): Boolean = mb !in STEPS_MB

    /** Slider position of [mb]: its stop, or the last position (custom). */
    fun stepIndex(mb: Int): Int = STEPS_MB.indexOf(mb).let { if (it < 0) STEPS_MB.size else it }

    /** "512 MB", "16 GB", "1 TB", "1.5 GB". */
    fun text(mb: Int): String = when {
        mb < 1000 -> "$mb MB"
        mb % 1_000_000 == 0 -> "${mb / 1_000_000} TB"
        mb % 1000 == 0 -> "${mb / 1000} GB"
        else -> "%d.%d GB".format(mb / 1000, (mb % 1000) / 100)
    }

    /** Parses "16", "1.5", "1,5" (GB) typed in the custom box into MB; null = not a usable number. */
    fun parseGb(s: String): Int? {
        val t = s.trim().replace(',', '.')
        if (t.isEmpty() || t.count { it == '.' } > 1 || !t.all { it.isDigit() || it == '.' }) return null
        val whole = t.substringBefore('.').ifEmpty { "0" }.toLongOrNull() ?: return null
        val frac = t.substringAfter('.', "").take(3).padEnd(3, '0').toLongOrNull() ?: return null
        val mb = whole * 1000 + frac
        return if (mb in MIN_MB..MAX_MB) mb.toInt() else null
    }

    /** What the guest's statfs reports as the size of the card: a card holds about 97% of its marketing size once formatted. */
    fun fsBytes(mb: Int): Long = sanitizeMb(mb).toLong() * 1_000_000L / 100L * 97L

    /** The size of the block device (sysfs size x 512): a little under the marketing size, a little over the formatted one. */
    fun deviceBytes(mb: Int): Long = sanitizeMb(mb).toLong() * 1_000_000L / 1000L * 995L

    /** The free space to report: never more than the phone really has ([hostFree]), never more than the card, and inside an image never more than it holds ([imageFree]). */
    fun freeBytes(total: Long, hostFree: Long, imageFree: Long? = null): Long {
        var f = hostFree.coerceAtLeast(0L)
        if (imageFree != null) f = minOf(f, imageFree.coerceAtLeast(0L))
        return minOf(f, total.coerceAtLeast(0L))
    }

    fun usedBytes(total: Long, free: Long): Long = (total - free).coerceAtLeast(0L)

    /** The card this VM was given, or null when the setting is off. */
    fun config(s: VmSettings): SdConfig? {
        val source = SdSource.parse(s.sdSource) ?: return null
        if (source == SdSource.IMAGE && !IMAGE_CONTENT) return null
        return SdConfig(source, sanitizeMb(s.sdSizeMb), s.sdDir.trim(), s.sdImage.trim(),
            SdBrand.parse(s.sdBrand) ?: SdBrand.DEFAULT, SdKind.parse(s.sdKind) ?: SdKind.AUTO)
    }

    /** Guest paths (without the leading /) that are the card. */
    fun guestPaths(img: GuestImage): List<String> = (Sdcard.guestPaths(img) + EXTRA_GUEST_PATHS).distinct()

    /** Environment of the 32-bit guests (libaemushim): the card's size and the paths it answers for. */
    fun env(cfg: SdConfig, img: GuestImage): Map<String, String> = linkedMapOf(
        "AEMU_SD_BYTES" to fsBytes(cfg.sizeMb).toString(),
        "AEMU_SD_PATHS" to guestPaths(img).joinToString(":") { "/" + it.trim('/') },
    ).also { if (cfg.source == SdSource.IMAGE) it["AEMU_SD_FREE"] = "/$FREE_NODE" }

    /** Writes (or, for null, removes) the size file of the native 64-bit engines. */
    fun writeNode(root: File, cfg: SdConfig?, img: GuestImage) = runCatching {
        val f = File(root, NODE)
        if (cfg == null) { f.delete(); File(root, FREE_NODE).delete(); return@runCatching }
        f.parentFile?.mkdirs()
        f.writeText(fsBytes(cfg.sizeMb).toString() + "\n" + guestPaths(img).joinToString("\n") { "/" + it.trim('/') } + "\n")
        f.setReadable(true, false)
        if (cfg.source != SdSource.IMAGE) File(root, FREE_NODE).delete()
    }

    /** Free bytes inside a card image, for the native side to read at every statfs. */
    fun writeFree(root: File, bytes: Long) = runCatching {
        val f = File(root, FREE_NODE)
        f.parentFile?.mkdirs()
        f.writeText(bytes.coerceAtLeast(0L).toString())
        f.setReadable(true, false)
    }

    /** The product name the card reports (CID PNM, five characters): the brand's two letters + the size, e.g. "SU16G". */
    fun productName(cfg: SdConfig): String {
        val mb = cfg.sizeMb
        val size = if (mb < 1000) "${mb}M" else if (mb % 1_000_000 == 0) "${mb / 1_000_000}T" else "${mb / 1000}G"
        return (cfg.brand.product + size).take(5).padEnd(5, '0')
    }

    /** The files of the card the guest can read in sysfs: path under the tree root -> text. */
    fun sysfs(cfg: SdConfig?, seed: Int = 0): Map<String, String> {
        if (cfg == null) return emptyMap()
        val kind = cfg.kind.resolve(cfg.sizeMb)
        val d = "sys/class/mmc_host/mmc1/mmc1:aaaa"
        val sectors = (deviceBytes(cfg.sizeMb) / 512L).toString()
        val serial = "0x%08x".format((cfg.brand.manfid.toLong() shl 24 xor (cfg.sizeMb.toLong() * 2654435761L) xor seed.toLong()) and 0xffffffffL)
        val m = linkedMapOf<String, String>()
        m["sys/block/mmcblk1/size"] = sectors
        m["sys/block/mmcblk1/removable"] = "1"
        m["sys/block/mmcblk1/ro"] = "0"
        for (p in listOf("sys/block/mmcblk1/device", d)) {
            m["$p/type"] = "SD"
            m["$p/name"] = productName(cfg)
            m["$p/manfid"] = "0x%06x".format(cfg.brand.manfid)
            m["$p/oemid"] = "0x" + cfg.brand.oemid.map { "%02x".format(it.code) }.joinToString("")
            m["$p/serial"] = serial
            m["$p/hwrev"] = "0x8"
            m["$p/fwrev"] = "0x0"
            m["$p/date"] = "03/2024"
            m["$p/rca"] = "0xaaaa"
            m["$p/scr"] = if (kind == SdKind.SD) "0225800000000000" else "0235800000000000"
            m["$p/csd"] = if (kind == SdKind.SD) "004f01325b5900003b377f800a404000" else "400e00325b5900007edb7f800a404000"
        }
        m["sys/class/mmc_host/mmc1/uevent"] = "DEVTYPE=mmc_host\n"
        m["$d/uevent"] = "DRIVER=mmcblk\nMMC_TYPE=SD\nMMC_NAME=${productName(cfg)}\n"
        m["$d/card_class"] = kind.label
        return m
    }

    /** Directories whose contents [sysfs] owns; a changed choice clears them first. */
    val OWNED_DIRS = listOf("sys/block/mmcblk1", "sys/class/mmc_host/mmc1")

    /**
     * The free bytes inside the filesystem of a card image: FAT12/16/32 (counted from the FAT) or ext2/3/4 (from the superblock), on
     * the whole image or on its first MBR partition. Null when the filesystem is not one of these (exFAT, NTFS, empty file ...).
     */
    object ImageFree {
        fun read(file: File): Long? = runCatching {
            RandomAccessFile(file, "r").use { f ->
                val base = partitionStart(f)
                fat(f, base) ?: ext(f, base)
            }
        }.getOrNull()

        private fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xFF
        private fun u16(b: ByteArray, o: Int) = u8(b, o) or (u8(b, o + 1) shl 8)
        private fun u32(b: ByteArray, o: Int) = u16(b, o).toLong() or (u16(b, o + 2).toLong() shl 16)

        private fun sector0(f: RandomAccessFile, base: Long): ByteArray? {
            val b = ByteArray(512)
            f.seek(base)
            return if (f.read(b) == 512 && u8(b, 510) == 0x55 && u8(b, 511) == 0xAA) b else null
        }

        private fun looksFat(b: ByteArray): Boolean {
            val bps = u16(b, 11)
            val spc = u8(b, 13)
            return (u8(b, 0) == 0xEB || u8(b, 0) == 0xE9) && bps in listOf(512, 1024, 2048, 4096) &&
                spc != 0 && spc and (spc - 1) == 0 && u16(b, 14) > 0 && u8(b, 16) in 1..2
        }

        /** 0 for a bare filesystem; the first partition's start for an MBR disk. */
        private fun partitionStart(f: RandomAccessFile): Long {
            val b = sector0(f, 0) ?: return 0L
            if (looksFat(b)) return 0L
            val type = u8(b, 446 + 4)
            val lba = u32(b, 446 + 8)
            return if (type != 0 && lba in 1..(f.length() / 512)) lba * 512L else 0L
        }

        private fun fat(f: RandomAccessFile, base: Long): Long? {
            val b = sector0(f, base)?.takeIf(::looksFat) ?: return null
            val bps = u16(b, 11)
            val spc = u8(b, 13)
            val rsvd = u16(b, 14)
            val nFats = u8(b, 16)
            val rootEnt = u16(b, 17)
            val fatSz = u16(b, 22).takeIf { it != 0 }?.toLong() ?: u32(b, 36)
            val total = u16(b, 19).takeIf { it != 0 }?.toLong() ?: u32(b, 32)
            if (fatSz == 0L || total == 0L) return null
            val rootSectors = (rootEnt * 32L + bps - 1) / bps
            val data = total - (rsvd + nFats * fatSz + rootSectors)
            if (data <= 0) return null
            val clusters = data / spc
            val bits = if (clusters < 4085) 12 else if (clusters < 65525) 16 else 32
            val fatBytes = fatSz * bps
            val need = when (bits) { 12 -> (clusters + 2) * 3 / 2 + 2; 16 -> (clusters + 2) * 2; else -> (clusters + 2) * 4 }
            if (need > fatBytes || need > 256L * 1024 * 1024) return null
            f.seek(base + rsvd.toLong() * bps)
            val fat = ByteArray(need.toInt())
            f.readFully(fat)
            var free = 0L
            for (c in 2L until clusters + 2) {
                val v = when (bits) {
                    12 -> { val o = (c * 3 / 2).toInt(); val w = u16(fat, o); if (c % 2 == 0L) w and 0xFFF else w ushr 4 }
                    16 -> u16(fat, (c * 2).toInt())
                    else -> (u32(fat, (c * 4).toInt()) and 0x0FFFFFFFL).toInt()
                }
                if (v == 0) free++
            }
            return free * spc * bps
        }

        private fun ext(f: RandomAccessFile, base: Long): Long? {
            val sb = ByteArray(1024)
            f.seek(base + 1024)
            if (f.read(sb) != 1024 || u16(sb, 56) != 0xEF53) return null
            val blockSize = 1024L shl u32(sb, 24).toInt().coerceIn(0, 6)
            val sixtyFour = u32(sb, 96) and 0x80L != 0L && u16(sb, 254) >= 64
            val freeBlocks = u32(sb, 12) or (if (sixtyFour) u32(sb, 344) shl 32 else 0L)
            return freeBlocks * blockSize
        }
    }
}
