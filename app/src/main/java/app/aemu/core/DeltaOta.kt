/* AEmulator Sunset addition: delta OTA support. GPL-3.0; see LICENSE. */
package app.aemu.core

import app.aemu.R
import app.aemu.archive.ArcStreams
import android.content.Context
import android.net.Uri
import android.system.Os
import android.system.OsConstants
import app.aemu.importer.Analyzer
import app.aemu.importer.BootImage
import app.aemu.importer.ChannelSource
import app.aemu.importer.AbLayout
import app.aemu.importer.Ext4Reader
import app.aemu.importer.ErofsReader
import app.aemu.importer.PartitionChoice
import app.aemu.importer.tools.FirmwareToolset
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.DigestOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.zip.ZipFile

/** A reason the OTA cannot be applied; the message is meant for the person using the app. */
class OtaException(message: String, @param:androidx.annotation.StringRes override val resId: Int = 0, vararg args: Any?) :
    Exception(message), LocalizedError {
    override val resArgs: Array<out Any?> = args
}

/** META-INF/com/android/metadata of an OTA package. */
class OtaMetadata(
    val preBuild: List<String>,
    val postBuild: String?,
    val preDevice: List<String>,
    val postTimestamp: Long?,
) {
    /** A full OTA names no build it goes over (no pre-build): it replaces the partitions whatever they hold. */
    val full: Boolean get() = preBuild.isEmpty()
}

/**
 * Applies an OTA zip, as made by ota_from_target_files, to one VM. A FULL OTA (no pre-build in its metadata) does not depend on
 * what the VM holds: its updater-script is not read, the package goes through the importer and the result replaces the
 * VM's system side, keeping the data ([installFull]). An incremental (delta) OTA is applied on top of the VM's /system tree:
 *  1. the zip's metadata (pre-build / pre-device / post-timestamp) is compared with the VM's system/build.prop;
 *  2. every file the updater-script patches is checked against the SHA-1 the script expects (no change is made
 *     unless all of them match, like apply_patch_check);
 *  3. all patches are applied into a staging folder and their results checked against the expected SHA-1;
 *  4. only then the files are swapped in (with a rollback if anything fails): deletes, patched files, the
 *     boot image and its ramdisk, new files, symlinks;
 *  5. the script's closing assert(sha1_check(read_file(...))) lines are run against the swapped-in files, and
 *     the whole change is rolled back if one of them does not match.
 * Afterwards the image profile and the property template are rebuilt from the new build.prop.
 *
 * A block-based OTA (block_image_update / range_sha1, Android 5.0+) updates a partition image instead of files. The
 * VM has no image, so the stock one is rebuilt from the layout recorded at import ([SystemLayout]) and the files of
 * the VM; the script's range_sha1 checks run on it, the transfer list is executed on it ([BlockOta]), and the files
 * of the VM are then brought in line with the updated image: changed and new files are written, files and links
 * the image dropped are removed, everything else is left as it is. The layout is replaced by the one of the new image.
 * An OTA may update several partitions (system, vendor, product, system_ext, odm): each block_image_update is done on
 * the layout recorded for ITS partition ("<partition>.layout"), the files of that partition are brought in line, and
 * all of it is swapped in together or not at all.
 * A SquashFS system is rebuilt the same way from the layout recorded at import ([SquashLayout]: the metadata of the image,
 * and for every data block a note that it is compressed again from the file's bytes, checked at import, or the block
 * itself if it does not come out identical). A VM imported before that keeps the image of the full OTA ([StockImage]),
 * the transfer list runs on a copy of it, and the updated image replaces it, so delta OTAs can be stacked on top of a
 * full block OTA (and of each other) the same way.
 *
 * Before block_image_update a block OTA checks the image with range_sha1 and, if that differs, block_image_verify, and
 * only then tries block_image_recover; that if / ifelse block is understood in its standard form ([findGates]).
 *
 * Only the updater-script commands such an OTA uses are understood; anything else (run_program, format,
 * write_raw_image, other conditionals…) is refused instead of being silently skipped.
 */
object DeltaOta {
    private const val METADATA = "META-INF/com/android/metadata"
    private const val SCRIPT = "META-INF/com/google/android/updater-script"
    /** An A/B OTA has no updater-script: update_engine applies this payload (see [PayloadOta]). */
    private const val PAYLOAD = "payload.bin"
    private const val PAYLOAD_PROPERTIES = "payload_properties.txt"
    /** Android 1.x-2.2 OTAs have a line-based "update-script" instead of the edify updater-script. */
    private const val LEGACY = "META-INF/com/google/android/update-script"

    /** An OTA that passed the metadata check, held until the person confirms. Close it to drop the copy. */
    class Prepared internal constructor(
        internal val zip: File,
        internal val meta: OtaMetadata,
        val fromBuild: String,
        val toBuild: String,
        /** True when the build was matched on a thumbprint only (no brand/product/device), so it is not a full fingerprint check. */
        val partial: Boolean = false,
        /** Set for an A/B OTA (payload.bin): what it updates and what the VM lacks to apply it. */
        internal val payload: PayloadInfo? = null,
    ) : AutoCloseable {
        /** The partitions of this VM whose old image has to come from the firmware the VM was imported from (see [base]). */
        val needsBase: List<String> get() = payload?.needsBase.orEmpty()
        /** The full firmware of the build the VM was imported from (an OTA zip, payload.bin or an image archive); set when [needsBase] is not empty. */
        @Volatile var base: Uri? = null
        override fun close() { zip.delete(); payload?.extracted?.delete() }
    }

    class Result(
        val fromBuild: String,
        val toBuild: String,
        val patched: Int,
        val alreadyCurrent: Int,
        val added: Int,
        val removed: Int,
        val bootUpdated: Boolean,
        val notes: List<Msg>,
    )

    // ------------------------------------------------------------------ step 1: metadata vs build.prop

    /** Copies the OTA out of [uri] and checks its metadata against this VM's build.prop. Changes nothing in the VM. */
    fun prepare(ctx: Context, id: String, uri: Uri): Prepared {
        val paths = VmPaths(ctx, id)
        checkTree(paths)
        val props = readBuildProp(paths)
        ctx.cacheDir.listFiles()?.filter { it.name.startsWith("ota-") && (it.name.endsWith(".zip") || it.name.startsWith("ota-payload-")) }?.forEach { it.delete() }
        val tmp = File.createTempFile("ota-", ".zip", ctx.cacheDir)
        try {
            (ctx.contentResolver.openInputStream(uri) ?: throw OtaException("cannot open the file", R.string.ota_cannot_open_the_file))
                .use { i -> tmp.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
            val meta = try {
                ZipFile(tmp).use { z -> readMetadata(z).let { withTarget(z, it) } }
            } catch (e: java.util.zip.ZipException) { throw OtaException("not a zip file", R.string.ota_not_a_zip_file) }
            val v = verifyBuild(props, meta)
            // a full OTA is imported whole: no script to read, no old image to find
            if (meta.full) return Prepared(tmp, meta, v.current, meta.postBuild ?: "?", false, null)
            var payload: PayloadInfo? = null
            ZipFile(tmp).use { z ->
                val script = scriptText(z).orEmpty()
                if (script.isEmpty() && z.getEntry(PAYLOAD) != null) payload = preparePayload(ctx, paths, tmp, z)
                else if (BLOCK_ANY.containsMatchIn(script)) {
                    val devs = BLOCK_UPDATE.findAll(script).map { it.groupValues[1] }.toList()
                    // a device that is no known partition is the system when it is the only update (see parsePlan)
                    val parts = if (devs.isEmpty()) listOf("system") else devs.mapNotNull { blockPartition(it) ?: if (devs.size == 1) "system" else null }
                    for (part in parts.distinct()) if (!hasBase(paths, part)) throw OtaException(noLayout(part))
                }
            }
            return Prepared(tmp, meta, v.current, meta.postBuild ?: "?", v.partial, payload)
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    /**
     * A full file-based OTA carries the new /system: its build.prop says which build and when. (A block or A/B one is only known
     * once it is imported, so its target stays "?".)
     */
    private fun withTarget(zip: ZipFile, m: OtaMetadata): OtaMetadata {
        if (!m.full || (m.postBuild != null && m.postTimestamp != null)) return m
        val props = runCatching {
            zip.getEntry("system/build.prop")?.let { e -> PropArea.parseProps(zip.getInputStream(e).use { it.readBytes() }.toString(Charsets.UTF_8)) }
        }.getOrNull() ?: return m
        val build = m.postBuild ?: props["ro.build.fingerprint"]?.takeIf { it.isNotBlank() } ?: props["ro.build.display.id"]?.takeIf { it.isNotBlank() }
        return OtaMetadata(m.preBuild, build, m.preDevice, m.postTimestamp ?: props["ro.build.date.utc"]?.toLongOrNull())
    }

    /** The devices a full OTA's script asserts at its top (before it mounts or writes anything). */
    private fun scriptDevices(text: String): List<String> {
        val body = text.lineSequence().filter { !it.trimStart().startsWith("#") }.joinToString("\n")
        val cut = listOf("mount(", "format(", "block_image_update(", "package_extract_", "copy_dir").map { body.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: body.length
        return LEGACY_DEV.findAll(body.substring(0, cut)).map { it.groupValues[1] }.toSortedSet().toList()
    }

    /**
     * An incremental script patches files or blocks that exist already; a full one only writes. range_sha1 does not tell them
     * apart by itself: an incremental block OTA checks the source image with it BEFORE block_image_update, but a full one (for
     * example the Wear 6.0.1 "Patching system image unconditionally" packages) only verifies the image it wrote, AFTER it
     * ("Verifying the updated system image..."). So a range_sha1 counts only when it comes before the first block_image_update.
     */
    internal fun patchesExisting(text: String): Boolean {
        if (text.contains("apply_patch") || text.contains("applypatch")) return true
        val check = RANGE_ANY.find(text) ?: return false
        val update = text.indexOf("block_image_update")
        return update < 0 || check.range.first < update
    }

    private fun checkTree(paths: VmPaths) {
        val sys = File(paths.root, "system")
        val st = runCatching { Os.lstat(sys.path) }.getOrNull() ?: throw OtaException("this VM has no /system", R.string.ota_this_vm_has_no_system)
        if (OsConstants.S_ISLNK(st.st_mode))
            throw OtaException("this VM shares /system with another VM; clone it into its own VM first", R.string.ota_this_vm_shares_system_with_another)
        if (!sys.isDirectory) throw OtaException("this VM has no /system", R.string.ota_this_vm_has_no_system)
    }

    /**
     * Where a system's own build.prop may sit in the VM tree, most usual first. A system-as-root image whose top level was not
     * recognised as the root file system (no init, a GSI, a re-packed dump) keeps it as system/system/build.prop, a raw
     * partition dump as build.prop at the top, and some builds carry it in system/etc.
     */
    private val BUILD_PROP_PLACES = listOf("system/build.prop", "system/system/build.prop", "build.prop", "system/etc/build.prop",
        "system/system/etc/build.prop")

    private fun readBuildProp(paths: VmPaths): Map<String, String> {
        val found = BUILD_PROP_PLACES.map { File(paths.root, it) }.filter { it.isFile }
        if (found.isEmpty()) throw OtaException("this system has no build.prop", R.string.ota_this_system_has_no_build_prop)
        // the first file is the system's build.prop; the others only fill in what it lacks (never override it)
        val props = LinkedHashMap<String, String>()
        for (f in found) runCatching { PropArea.parseProps(f.readText(Charsets.UTF_8)).forEach { (k, v) -> props.putIfAbsent(k, v) } }
        // 10+ system images split the identity per partition: when the plain keys are missing, the system's own are the same build
        for ((plain, system) in listOf("ro.build.fingerprint" to "ro.system.build.fingerprint",
            "ro.product.device" to "ro.product.system.device", "ro.build.date.utc" to "ro.system.build.date.utc"))
            if (props[plain].isNullOrBlank()) props[system]?.takeIf { it.isNotBlank() }?.let { props[plain] = it }
        return props
    }

    /** The text of the OTA's script; a legacy update-script is translated to the edify commands the rest of the parser knows. */
    private fun scriptText(zip: ZipFile): String? {
        zip.getEntry(SCRIPT)?.let { e -> return EdifyCompat.normalize(zip.getInputStream(e).use { it.readBytes() }.toString(Charsets.UTF_8)) }
        zip.getEntry(LEGACY)?.let { e -> return legacyToEdify(zip.getInputStream(e).use { it.readBytes() }.toString(Charsets.UTF_8)) }
        return null
    }

    private val SHA40 = Regex("[0-9a-fA-F]{40}")
    private val LEGACY_FP = Regex("""ro\.build\.fingerprint=([^"]+)""")
    private val LEGACY_DEV = Regex("""getprop\(\s*"ro\.(?:product\.device|build\.product)"\s*\)\s*==\s*"([^"]+)"""")

    /** The first assert of an update-script lists the build it is for, and the one it leads to when run again. */
    private fun legacyMetadata(text: String): OtaMetadata {
        val fps = LEGACY_FP.findAll(text.lineSequence().firstOrNull { it.contains("ro.build.fingerprint") }.orEmpty()).map { it.groupValues[1] }.toList()
        val devices = LEGACY_DEV.findAll(text).map { it.groupValues[1] }.toSortedSet().toList()
        if (fps.isEmpty()) {
            if (patchesExisting(text)) throw OtaException("this OTA's update-script does not say which build it is for", R.string.ota_this_ota_s_update_script_does)
            return OtaMetadata(emptyList(), null, devices, null) // a full OTA
        }
        val prereq = Regex("""(?m)^\s*run_program\s+PACKAGE:check_prereq\s+(\d+)""").find(text)?.groupValues?.get(1)?.toLongOrNull()
        return OtaMetadata(listOf(fps.first()), fps.drop(1).lastOrNull(), devices, prereq)
    }

    // (a system-as-root OTA asks for "/system/system/build.prop": the real /system is a folder of the root partition)
    private val SCRIPT_FP = Regex("""file_getprop\(\s*"(?:/[^"/]+)*/build\.prop"\s*,\s*"ro\.build\.fingerprint"\s*\)\s*==\s*"([^"]+)\"""")

    /**
     * The same for an edify script: "assert(file_getprop(build.prop, fingerprint) == A || file_getprop(...) == B)" lists the
     * build the OTA is for and, second, the one it leads to (so that it can be run again).
     */
    internal fun scriptMetadata(text: String): OtaMetadata {
        val head = text.lineSequence().filter { !it.trimStart().startsWith("#") }.joinToString("\n").substringBefore("apply_patch_check")
        val fps = SCRIPT_FP.findAll(head).map { it.groupValues[1] }.distinct().toList()
        if (fps.isEmpty()) {
            if (patchesExisting(text)) throw OtaException("this OTA's update-script does not say which build it is for", R.string.ota_this_ota_s_update_script_does)
            return OtaMetadata(emptyList(), null, scriptDevices(text), null) // a full OTA
        }
        val devices = LEGACY_DEV.findAll(head).map { it.groupValues[1] }.toSortedSet().toList()
        return OtaMetadata(listOf(fps.first()), fps.drop(1).lastOrNull(), devices, null)
    }

    /** "SYSTEM:bin/x" → "/system/bin/x", "DATA:x" → "/data/x". */
    private fun legacyPath(p: String): String = when {
        p.startsWith("SYSTEM:") -> "/system" + p.removePrefix("SYSTEM:").let { if (it.isEmpty()) "" else "/" + it.trimStart('/') }
        p.startsWith("DATA:") -> "/data/" + p.removePrefix("DATA:").trimStart('/')
        else -> p
    }

    /**
     * Translates a legacy update-script (one command per line: run_program PACKAGE:applypatch …, set_perm …,
     * write_raw_image …) into the edify commands [parsePlan] understands. The asserts (build, device, bootloader) are
     * not run here: the build and device are checked from the metadata, the bootloader is the phone's. A command that
     * is not known is passed on as it is, so that it is reported as one this app cannot run.
     */
    internal fun legacyToEdify(text: String): String {
        val out = StringBuilder()
        fun q(x: String) = "\"" + x.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val t = line.split(Regex("\\s+"))
            when (t[0]) {
                "assert", "show_progress", "format", "mount", "unmount" -> {}
                "run_program" -> {
                    // check_prereq <build date of the new build>: refuses a package over a newer build; see legacyMetadata
                    if (t.getOrNull(1) == "PACKAGE:check_prereq") continue
                    if (t.getOrNull(1) != "PACKAGE:applypatch") { out.append("run_program(").append(q(line)).append(");\n"); continue }
                    when {
                        t.getOrNull(2) == "-c" || t.getOrNull(2) == "-s" -> {} // checks: the files are checked before anything is changed
                        // applypatch <target-file> <target-sha1> <target-size> <source-sha1>:<patch>: the hash next to the size is
                        // the one of the NEW file, the one in front of the patch is the file as it is now. (The edify
                        // apply_patch below takes the new file's hash and size first, then the old file's hash.)
                        // Android 1.0: applypatch <file> <target sha1> <source sha1> <patch> [<source sha1> <patch>]... (no size, the
                        // patches are xdelta3; the package's own applypatch prints "<file> <tgt-sha1> [<src-sha1> <patch> ...]")
                        t.size >= 6 && t.size % 2 == 0 && t[2].startsWith("/") && t[3].matches(SHA40) && !t[4].matches(Regex("\\d+")) &&
                            (4..t.size - 2 step 2).all { t[it].matches(SHA40) && t[it + 1].startsWith("/tmp/patchtmp/") } -> {
                            out.append("apply_patch_v1(").append(q(t[2])).append(", ").append(t[3])
                            for (k in 4..t.size - 2 step 2)
                                out.append(", ").append(t[k]).append(", ").append(q("patch/" + t[k + 1].removePrefix("/tmp/patchtmp/")))
                            out.append(");\n")
                        }
                        t.size == 6 && t[2].startsWith("/") && t[5].contains(':') -> {
                            val tgtSha = t[3]
                            val srcSha = t[5].substringBefore(':')
                            val patch = t[5].substringAfter(':').removePrefix("/tmp/patchtmp/").let { "patch/$it" }
                            out.append("apply_patch(").append(q(t[2])).append(", \"-\", ").append(tgtSha).append(", ").append(t[4])
                                .append(", ").append(srcSha).append(", package_extract_file(").append(q(patch)).append("));\n")
                        }
                        else -> out.append("applypatch_unreadable(").append(q(line)).append(");\n")
                    }
                }
                // copy_dir PACKAGE:<dir> SYSTEM:<path>: the files of the package folder are copied into the tree (CACHE: is the
                // patch staging folder, which is not needed here)
                "copy_dir" ->
                    if (t.size == 3 && t[1].startsWith("PACKAGE:") && (t[2].startsWith("SYSTEM:") || t[2].startsWith("DATA:")))
                        out.append("package_extract_dir(").append(q(t[1].removePrefix("PACKAGE:"))).append(", ").append(q(legacyPath(t[2]))).append(");\n")
                // symlink <target> <link>...
                "symlink" -> if (t.size >= 3) out.append("symlink(").append(q(t[1])).append(", ").append(t.drop(2).joinToString(", ") { q(legacyPath(it)) }).append(");\n")
                "set_perm" -> if (t.size >= 5) out.append("set_perm(${t[1]}, ${t[2]}, ${t[3]}, ").append(t.drop(4).joinToString(", ") { q(legacyPath(it)) }).append(");\n")
                "set_perm_recursive" -> if (t.size >= 6) out.append("set_perm_recursive(${t[1]}, ${t[2]}, ${t[3]}, ${t[4]}, ").append(t.drop(5).joinToString(", ") { q(legacyPath(it)) }).append(");\n")
                "delete" -> t.drop(1).filter { !it.startsWith("CACHE:") }.let { gone ->
                    if (gone.isNotEmpty()) out.append("delete(").append(gone.joinToString(", ") { q(legacyPath(it)) }).append(");\n")
                }
                // write_radio_image PACKAGE:radio.img: the baseband of the phone, a VM has none
                "write_radio_image" -> out.append(EdifyCompat.SKIP_FIRMWARE).append("();\n")
                "write_raw_image" ->
                    if (t.size == 3 && t[1].startsWith("PACKAGE:") && t[2] == "BOOT:") out.append("boot_image(").append(q(t[1].removePrefix("PACKAGE:"))).append(");\n")
                    else out.append("write_raw_image(").append(q(line)).append(");\n")
                else -> out.append(t[0].replace(Regex("[^A-Za-z0-9_]"), "_")).append("(").append(q(line)).append(");\n")
            }
        }
        return out.toString()
    }

    private fun readMetadata(zip: ZipFile): OtaMetadata {
        zip.getEntry(LEGACY)?.takeIf { zip.getEntry(SCRIPT) == null }?.let { le ->
            return legacyMetadata(zip.getInputStream(le).use { it.readBytes() }.toString(Charsets.UTF_8))
        }
        if (zip.getEntry(METADATA) == null) zip.getEntry(SCRIPT)?.let { se ->
            // Android 2.x edify OTAs (e.g. Droid ESD56 -> ESE81) have no META-INF/com/android/metadata: the builds and the
            // device are taken from the asserts at the top of the script instead
            return scriptMetadata(zip.getInputStream(se).use { it.readBytes() }.toString(Charsets.UTF_8))
        }
        val e = zip.getEntry(METADATA) ?: throw OtaException("not an OTA package (no $METADATA)", R.string.ota_not_an_ota_package_no, METADATA)
        if (zip.getEntry(SCRIPT) == null && zip.getEntry(PAYLOAD) == null) throw OtaException("not an OTA package (no updater-script)", R.string.ota_not_an_ota_package_no_updater)
        val kv = LinkedHashMap<String, String>()
        for (line in zip.getInputStream(e).use { it.readBytes() }.toString(Charsets.UTF_8).lineSequence()) {
            val i = line.indexOf('=')
            if (i > 0) kv[line.substring(0, i).trim()] = line.substring(i + 1).trim()
        }
        fun list(k: String) = kv[k]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        val pre = list("pre-build")
        // an incremental script whose metadata names no pre-build must not pass for a full OTA: its builds are in the script
        if (pre.isEmpty()) zip.getEntry(SCRIPT)?.let { se ->
            val raw = zip.getInputStream(se).use { it.readBytes() }.toString(Charsets.UTF_8)
            if (patchesExisting(raw)) return scriptMetadata(raw)
        }
        var devices = list("pre-device")
        // a full OTA's metadata may not name the device: the script's own assert does
        if (pre.isEmpty() && devices.isEmpty()) scriptText(zip)?.let { devices = scriptDevices(it) }
        return OtaMetadata(pre, kv["post-build"]?.takeIf { it.isNotEmpty() }, devices,
            kv["post-timestamp"]?.toLongOrNull())
    }

    /** The build this system is at, and whether the match was only a thumbprint one. */
    private class Verified(val current: String, val partial: Boolean)

    /**
     * A build id split into its parts. A fingerprint is "brand/product/device:release/id/incremental:type/tags";
     * a thumbprint is the same without the first part ("6.0.1/M1D63M/3129099:user/release-keys").
     */
    private class BuildId(val head: String?, val release: String, val id: String, val incremental: String,
                          val type: String, val tags: String) {
        fun sameCore(o: BuildId) = release == o.release && id == o.id && incremental == o.incremental &&
            type == o.type && tags == o.tags
    }

    private fun parseBuild(s: String): BuildId? {
        val parts = s.trim().split(':')
        if (parts.size !in 2..3) return null
        val head = if (parts.size == 3) parts[0].takeIf { it.split('/').size in 3..4 && it.isNotBlank() } ?: return null else null
        val mid = parts[parts.size - 2].split('/')
        val tail = parts[parts.size - 1].split('/')
        if (mid.size != 3 || tail.size != 2 || (mid + tail).any { it.isBlank() }) return null
        return BuildId(head, mid[0], mid[1], mid[2], tail[0], tail[1])
    }

    private enum class Match { NONE, EXACT, PARTIAL }

    /** Two full fingerprints must be identical; if either is a thumbprint only the parts both have are compared. */
    private fun matchBuild(current: String, other: String): Match {
        if (current == other) return Match.EXACT
        val a = parseBuild(current) ?: return Match.NONE
        val b = parseBuild(other) ?: return Match.NONE
        if (!a.sameCore(b)) return Match.NONE
        return if (a.head != null && b.head != null) Match.NONE else Match.PARTIAL
    }

    private fun verifyBuild(props: Map<String, String>, m: OtaMetadata): Verified {
        val fingerprint = props["ro.build.fingerprint"]?.trim()?.takeIf { it.isNotEmpty() }
        val thumbprint = props["ro.build.thumbprint"]?.trim()?.takeIf { it.isNotEmpty() }
        val device = props["ro.product.device"].orEmpty()
        if (m.full) {
            // a full OTA goes over any build (a downgrade excepted): there is no build of this system to match, only the device
            val now = fingerprint ?: thumbprint ?: props["ro.build.display.id"]?.takeIf { it.isNotBlank() } ?: "unknown build"
            if (m.preDevice.isNotEmpty() && device.isNotEmpty() && device !in m.preDevice)
                throw OtaException("this OTA is for device ${m.preDevice.joinToString("/")}, this system is \"$device\"", R.string.ota_this_ota_is_for_device_this, m.preDevice.joinToString("/"), device)
            val have = props["ro.build.date.utc"]?.toLongOrNull()
            if (have != null && m.postTimestamp != null && have > m.postTimestamp)
                throw OtaException("this OTA is older than the installed system (downgrade)", R.string.ota_this_ota_is_older_than_the)
            return Verified(now, false)
        }
        val cur = fingerprint ?: thumbprint
            ?: throw OtaException("this system's build.prop has neither ro.build.fingerprint nor ro.build.thumbprint", R.string.ota_this_system_s_build_prop_has)
        if (fingerprint == null && parseBuild(cur) == null)
            throw OtaException("this system's ro.build.thumbprint is not in the expected form: $cur", R.string.ota_this_system_s_ro_build_thumbprint, cur)
        // without a fingerprint the device is the one thing still known to be checkable, so it is checked when present
        if (m.preDevice.isNotEmpty() && (fingerprint != null || device.isNotEmpty())) {
            if (device !in m.preDevice)
                throw OtaException("this OTA is for device ${m.preDevice.joinToString("/")}, this system is \"$device\"", R.string.ota_this_ota_is_for_device_this, m.preDevice.joinToString("/"), device)
        }
        if (m.postBuild != null && matchBuild(cur, m.postBuild) != Match.NONE)
            throw OtaException("this system is already at the build this OTA updates to", R.string.ota_this_system_is_already_at_the)
        val matches = m.preBuild.map { matchBuild(cur, it) }
        if (matches.all { it == Match.NONE }) {
            val pre = m.preBuild.joinToString(" or ")
            if (fingerprint == null)
                throw OtaException("this OTA updates $pre, but this system is thumbprint $cur", R.string.ota_updates_but_thumbprint, m.preBuild.joinToString(" / "), cur)
            throw OtaException("this OTA updates $pre, but this system is $cur", R.string.ota_updates_but_system, m.preBuild.joinToString(" / "), cur)
        }
        val built = props["ro.build.date.utc"]?.toLongOrNull()
        if (built != null && m.postTimestamp != null && built > m.postTimestamp)
            throw OtaException("this OTA is older than the installed system (downgrade)", R.string.ota_this_ota_is_older_than_the)
        return Verified(cur, matches.none { it == Match.EXACT })
    }

    // ------------------------------------------------------------------ step 2: reading the updater-script

    /**
     * [tgtSize] is -1 when the script does not give it (Android 1.0). [alt]: further (source SHA-1, patch entry) pairs; the
     * Android 1.0 applypatch takes several and uses the one whose source SHA-1 is the file's ("applypatch file tgt-sha src-sha patch [src-sha patch]...").
     */
    private class PatchStep(val path: String, val tgtSha: String, val tgtSize: Long, val srcSha: String, val entry: String,
                            val alt: List<Pair<String, String>> = emptyList()) {
        val sources: List<Pair<String, String>> get() = listOf(srcSha to entry) + alt
        fun entryFor(sha: String): String? = sources.firstOrNull { it.first == sha }?.second
    }
    private class Rule(val path: String, val recursive: Boolean, val mode: Int)
    private class Extract(val src: String, val dest: String, val dir: Boolean)
    /** assert(sha1_check(read_file(path), sha…)): the file must hash to one of [shas] once the OTA is applied. */
    private class Verify(val path: String, val shas: Set<String>)
    /** [partition]: which recorded layout the update works on: system, vendor, product, system_ext or odm (see [blockPartition]). */
    private class BlockStep(val device: String, val transfer: String, val newData: String, val patchData: String, val partition: String)
    /** range_sha1(device, ranges) == sha; [after] if the script makes the check after block_image_update. */
    private class RangeCheck(val device: String, val ranges: String, val sha: String, val after: Boolean,
                             /** Set when the script goes on to block_image_verify if the hash differs; holds the abort message it ends with. */
                             val orVerify: String? = null) {
        /** the partition of [device], set once the plan knows the updates */
        var partition: String = "system"
    }
    /** The standard "verify, else recover, else abort" block in front of block_image_update, see [findGates]. */
    private class Gate(val range: IntRange, val check: RangeCheck)

    /**
     * The partition a block device name stands for ("/dev/block/by-name/vendor_a" -> "vendor", "/dev/block/mapper/system_ext"
     * -> "system_ext"), null for anything else (mmcblk0p25...).
     */
    private fun blockPartition(device: String): String? {
        val n = device.substringAfterLast('/').lowercase().removeSuffix("_a").removeSuffix("_b")
        return n.takeIf { it in SystemLayout.PARTITIONS }
    }
    private class Plan(
        val steps: List<PatchStep>,
        val boot: PatchStep?,
        val deletes: List<Pair<String, Boolean>>,
        val extracts: List<Extract>,
        val links: List<Pair<String, String>>,
        val rules: List<Rule>,
        val verifies: List<Verify>,
        /** one per partition the script updates, in script order */
        val blocks: List<BlockStep>,
        val rangeChecks: List<RangeCheck>,
        /** patches of partitions other than "boot" (partition name, step) */
        val others: List<Pair<String, PatchStep>>,
        val notes: List<Msg>,
        /** zip entry of a complete boot image (legacy write_raw_image) */
        val bootFull: String? = null,
        /** rename(from, to), in script order */
        val renames: List<Pair<String, String>> = emptyList(),
    ) {
        val block: BlockStep? get() = blocks.firstOrNull()
    }

    /** What an A/B OTA has in place of an updater-script: nothing; its work is the payload. */
    private val EMPTY_PLAN = Plan(emptyList(), null, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
        emptyList(), emptyList(), emptyList(), emptyList())

    private const val Q = "\"(?:\\\\.|[^\"\\\\])*\""
    private val APPLY = Regex("""\bapply_patch\s*\(\s*"([^"]+)"\s*,\s*"-"\s*,\s*"?([0-9a-fA-F]{40})"?\s*,\s*(\d+)\s*,\s*"?([0-9a-fA-F]{40})"?\s*,\s*package_extract_file\s*\(\s*"([^"]+)"\s*\)\s*\)\s*(?:\|\|\s*abort\s*\(\s*$Q\s*\)\s*)?;""")
    // Android 2.x: the patches are unpacked to /tmp/patchtmp first and named as "<source sha>:/tmp/patchtmp/<zip path below patch/>"
    private val APPLY_OLD = Regex("""\bapply_patch\s*\(\s*"([^"]+)"\s*,\s*"-"\s*,\s*"?([0-9a-fA-F]{40})"?\s*,\s*(\d+)\s*,\s*"([0-9a-fA-F]{40}):/tmp/patchtmp/([^"]+)"\s*\)\s*(?:\|\|\s*abort\s*\(\s*$Q\s*\)\s*)?;""")
    private val APPLY_ANY = Regex("""\bapply_patch\s*\(""")
    // Android 1.0 (legacyToEdify): apply_patch_v1("file", <tgt sha>, <src sha>, "patch entry"[, <src sha>, "patch entry"]...);
    private val APPLY_V1 = Regex("""\bapply_patch_v1\s*\(\s*"([^"]+)"\s*,\s*([0-9a-fA-F]{40})((?:\s*,\s*[0-9a-fA-F]{40}\s*,\s*"[^"]+")+)\s*\)\s*;""")
    private val APPLY_V1_ANY = Regex("""\bapply_patch_v1\s*\(""")
    private val APPLY_V1_PAIR = Regex("""([0-9a-fA-F]{40})\s*,\s*"([^"]+)"""")
    // raw writes of radio / modem / bootloader partitions (the Droid's "mbm", the CDMA baseband); the boot partition is not among them
    private val RAW_OTHER = Regex("""\bwrite_raw_image\s*\(\s*$Q\s*,\s*"(?!boot")[^"]*"\s*\)""")
    private val BASEBAND = Regex("""\b[A-Za-z0-9_]+\.update_cdma_bp\s*\(\s*$Q\s*,\s*$Q\s*\)""")
    // HTC (Nexus One / Desire, Android 2.x): assert(htc.install_radio(package_extract_file("radio.img"), 480, 800, 16,
    // package_extract_file("install.565"), package_extract_file("error.565"))); flashes the baseband and shows its progress
    // pictures on the phone's screen; a VM has neither, so the call is cut out like the other baseband writes
    private const val RADIO_ARG = "(?:package_extract_file\\s*\\(\\s*$Q\\s*\\)|\\d+|$Q)"
    private val INSTALL_RADIO = Regex("\\b[A-Za-z0-9_]+\\.install_radio\\s*\\(\\s*$RADIO_ARG(?:\\s*,\\s*$RADIO_ARG)*\\s*\\)")
    private val VERIFY = Regex("""\bassert\s*\(\s*sha1_check\s*\(\s*read_file\s*\(\s*"([^"]+)"\s*\)\s*((?:,\s*"[0-9a-fA-F]{40}"\s*)+)\)\s*\)\s*;""")
    private val SHA1_ANY = Regex("""\bsha1_check\s*\(""")
    private val READ_ANY = Regex("""\bread_file\s*\(""")
    private val SHA1_HEX = Regex("[0-9a-fA-F]{40}")
    private val BLOCK_UPDATE = Regex("""\bblock_image_update\s*\(\s*"([^"]+)"\s*,\s*package_extract_file\s*\(\s*"([^"]+)"\s*\)\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"\s*\)""")
    private val BLOCK_ANY = Regex("""\bblock_image_update\s*\(""")
    private val RANGE_CHECK = Regex("""\brange_sha1\s*\(\s*"([^"]+)"\s*,\s*"([^"]+)"\s*\)\s*==\s*"([0-9a-fA-F]{40})\x22""")
    private val RANGE_ANY = Regex("""\brange_sha1\s*\(""")
    private const val VERIFY_CALL = """block_image_verify\s*\(\s*"[^"]+"\s*,\s*package_extract_file\s*\(\s*"[^"]+"\s*\)\s*,\s*"[^"]+"\s*,\s*"[^"]+"\s*\)"""
    private val BLOCK_VERIFY = Regex("""block_image_verify\s*\(\s*"([^"]+)"\s*,\s*package_extract_file\s*\(\s*"([^"]+)"\s*\)\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"\s*\)""")
    private val BLOCK_RECOVER = Regex("""block_image_recover\s*\(\s*"([^"]+)"\s*,\s*"([^"]+)"\s*\)""")
    // groups: 1 range check, 2 first verify, 3/4 bodies of then / else, 5 recover, 6 second verify, 7 abort message
    private val GATE = Regex(
        """\bif\s*\(\s*(range_sha1\s*\(\s*"[^"]+"\s*,\s*"[^"]+"\s*\)\s*==\s*"[0-9a-fA-F]{40}\x22)\s*\|\|\s*($VERIFY_CALL)\s*\)\s*then""" +
        """((?:\s*ui_print\s*\($Q\)\s*;)*)\s*else((?:\s*(?:ui_print|check_first_block)\s*\($Q\)\s*;)*)""" +
        """\s*ifelse\s*\(\s*(block_image_recover\s*\(\s*"[^"]+"\s*,\s*"[^"]+"\s*\))\s*&&\s*($VERIFY_CALL)\s*,\s*ui_print\s*\($Q\)\s*,""" +
        """\s*abort\s*\(\s*($Q)\s*\)\s*\)\s*;\s*endif\s*;""")
    // Android 5.1 / 6.0: the same check without the recover step, the else branch is just the abort:
    //   if (range_sha1(dev, ranges) == sha || block_image_verify(…)) then ui_print(…); else abort("…"); endif;
    // (the parentheses around the condition are optional). groups: 1 range check, 2 verify, 3/4 bodies of then / else, 5 abort message
    private val GATE_PLAIN = Regex(
        """\bif\s*\(?\s*(range_sha1\s*\(\s*"[^"]+"\s*,\s*"[^"]+"\s*\)\s*==\s*"[0-9a-fA-F]{40}\x22)\s*\|\|\s*($VERIFY_CALL)\s*\)?\s*then""" +
        """((?:\s*ui_print\s*\($Q\)\s*;)*)\s*else((?:\s*(?:ui_print|check_first_block)\s*\($Q\)\s*;)*)""" +
        """\s*abort\s*\(\s*($Q)\s*\)\s*;\s*endif\s*;""")
    private const val NO_LAYOUT = "This OTA updates the whole system partition as a disk image. The app can only apply that to a VM " +
        "whose system layout (ext4) or stock image (SquashFS) it recorded while the firmware was imported; this VM has " +
        "neither (it was imported before this was supported, imported from something other than a full block OTA, or its " +
        "system was changed by a file-based OTA). Import the stock firmware again."

    private val BOOTLOADER = Regex("""\bifelse\s*\(\s*msm\.boot_update\s*\(\s*"[a-z]+"\s*\)\s*,\s*\((?:\s*package_extract_file\s*\($Q\s*,\s*$Q\s*\)\s*;)*\s*\)\s*,\s*""\s*\)\s*;""")
    private val BOOTLOADER_END = Regex("""\bmsm\.boot_update\s*\(\s*"finalize"\s*\)\s*;""")

    // Android 10/11: set_bootloader_env("upgrade_step", "3") records how far the install got, for the bootloader to resume
    // an interrupted one; a VM has no bootloader environment, so the call is cut out
    private val BOOTLOADER_ENV = Regex("""\bset_bootloader_env\s*\(\s*$Q\s*,\s*$Q\s*\)\s*;""")
    // format("ext4", "EMMC", "/dev/block/metadata", "0", "/metadata"): the /metadata partition (the OTA's own bookkeeping, the
    // device's encryption state) is not part of a VM, so only that one is cut out; format of any other partition stays refused
    private val METADATA_FORMAT = Regex("""\bformat\s*\(\s*$Q\s*,\s*$Q\s*,\s*"[^"]*/metadata"\s*,\s*$Q\s*,\s*"/metadata"\s*\)\s*;""")
    // package_extract_file(image, "/dev/block/<logo, recovery, vbmeta, dtbo...>"): raw writes of partitions a VM does not have
    // (the boot partition is the one that is not among them)
    private val RAW_DEV_EXTRACT = Regex("""\bpackage_extract_file\s*\(\s*$Q\s*,\s*"/dev/block/(?:[^"/]+/)*(?!boot(?:_[ab])?")[^"]*"\s*\)""")

    // Android 5.0 Android TV: the bootloader is staged by serial number; a VM has no bootloader partition, so the whole if / else is cut out
    private const val SERIAL_TERM = "\\(\\s*is_substring\\s*\\(\\s*$Q\\s*,\\s*getprop\\s*\\(\\s*$Q\\s*\\)\\s*\\)\\s*\\)"
    private const val BL_STMT = "(?:ui_print\\s*\\($Q\\s*\\)|package_extract_file\\s*\\($Q\\s*,\\s*$Q\\s*\\))\\s*;"
    private val BOOTLOADER_IF = Regex("\\bif\\s*\\(\\s*$SERIAL_TERM(?:\\s*\\|\\|\\s*$SERIAL_TERM)*\\s*\\)\\s*then(?:\\s*$BL_STMT)*\\s*else(?:\\s*$BL_STMT)*\\s*endif\\s*;")
    // "sha1_check(read_file(new place), sha) ||" in front of a patch: the file may already have been moved there by an earlier run
    private val SHA_GUARD = Regex("""\bsha1_check\s*\(\s*read_file\s*\(\s*"[^"]+"\s*\)\s*,\s*"?[0-9a-fA-F]{40}"?\s*\)\s*\|\|\s*""")

    private val CALL = Regex("""([A-Za-z_][A-Za-z0-9_]*)\s*\(""")

    private val HANDLED = setOf("apply_patch", "apply_patch_check", "apply_patch_space", "delete", "delete_recursive",
        "package_extract_dir", "package_extract_file", "symlink", "set_metadata", "set_metadata_recursive",
        "set_perm", "set_perm_recursive", "read_file", "sha1_check", "block_image_update", "range_sha1", "boot_image", "rename",
        "apply_patch_v1")
    // tune2fs changes ext4 features (e.g. drops the journal) of the system partition so that the OTA can write to
    // it; the VM's /system is a plain folder, so there is nothing to tune.
    private val IGNORED = setOf("mount", "unmount", "ui_print", "show_progress", "set_progress", "getprop", "abort",
        "assert", "file_getprop", "is_mounted", "sleep", "tune2fs", "version_update", "check_first_block",
        // dynamic partitions (Android 10+): the VM has no partition table; the images are updated one by one
        "map_partition", "unmap_partition", "update_dynamic_partitions",
        // Huawei: bootloader / modem partitions and the version records of the device; nothing of that is in a VM
        "huawei_bootloader_update", "huawei_save_soft_version", "huawei_save_product_name",
        // firmware partitions of an Android 10+ OTA (patch_partition of recovery / modem / vbmeta...), see EdifyCompat
        EdifyCompat.SKIP_FIRMWARE)

    private fun splitArgs(inner: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quoted = false
        var inQ = false
        var i = 0
        fun flush() { out.add(cur.toString().trim()); cur.setLength(0); quoted = false }
        while (i < inner.length) {
            val c = inner[i]
            when {
                inQ && c == '\\' && i + 1 < inner.length -> { cur.append(inner[i + 1]); i++ }
                c == '"' -> { inQ = !inQ; quoted = true }
                inQ -> cur.append(c)
                c == ',' -> flush()
                else -> if (!c.isWhitespace()) cur.append(c)
            }
            i++
        }
        if (cur.isNotEmpty() || quoted || out.isNotEmpty()) flush()
        return out
    }

    private fun statements(text: String, name: String): List<List<String>> =
        Regex("""\b$name\s*\(((?:$Q|[^")])*)\)\s*;""").findAll(text).map { splitArgs(it.groupValues[1]) }.toList()

    private fun octal(s: String?): Int? = s?.toIntOrNull(8)

    private fun parsePlan(zip: ZipFile): Plan {
        val raw = scriptText(zip) ?: throw OtaException("not an OTA package (no updater-script)", R.string.ota_not_an_ota_package_no_updater)
        val stripped = raw.replace(Regex("(?m)^\\s*#.*$"), "").replace(SHA_GUARD, "")
        val gateNotes = ArrayList<Msg>()
        val gates = findGates(stripped)
        var afterGate = stripped
        for (g in gates.sortedByDescending { it.range.first }) afterGate = afterGate.removeRange(g.range)
        if (Regex("""\bupdate_dynamic_partitions\s*\(""").containsMatchIn(afterGate))
            gateNotes.add(Msg("the dynamic partition table changes of this OTA are not part of a VM and were skipped"))
        // "Writing bootloader...": msm.boot_update + package_extract_file(image, "/dev/block/...") write raw partitions
        // (sbl1, tz, rpm, aboot...) that a VM does not have; the whole section is cut out like the other partitions
        val bootloaders = BOOTLOADER.findAll(afterGate).count()
        val stagedBootloaders = BOOTLOADER_IF.findAll(afterGate).count()
        val rawImages = RAW_OTHER.findAll(afterGate).count() + BASEBAND.findAll(afterGate).count() +
            INSTALL_RADIO.findAll(afterGate).count() + EdifyCompat.skippedFirmware(afterGate)
        val formatsMetadata = METADATA_FORMAT.containsMatchIn(afterGate)
        val text = afterGate.replace(BOOTLOADER, "").replace(BOOTLOADER_END, "").replace(BOOTLOADER_IF, "")
            .replace(RAW_OTHER, "").replace(BASEBAND, "").replace(INSTALL_RADIO, "").replace(BOOTLOADER_ENV, "").replace(METADATA_FORMAT, "")
        val devImages = RAW_DEV_EXTRACT.findAll(text).count()
        val bare = text.replace(Regex(Q), "\"\"")

        val unknown = CALL.findAll(bare).map { it.groupValues[1] }.filter { it !in HANDLED && it !in IGNORED }.toSortedSet()
        if (unknown.isNotEmpty()) throw OtaException("the updater-script uses commands this app cannot run: ${unknown.joinToString(", ")}", R.string.ota_the_updater_script_uses_commands_this, unknown.joinToString(", "))

        val steps = ArrayList<PatchStep>()
        val others = ArrayList<Pair<String, PatchStep>>()
        var boot: PatchStep? = null
        val notes = ArrayList<Msg>(gateNotes)
        if (text.contains("huawei_bootloader_update")) notes.add(Msg("the bootloader / modem images of this OTA are not part of a VM and were skipped", R.string.ota_the_bootloader_modem_images_of_this))
        if (formatsMetadata) notes.add(Msg("the /metadata partition of this OTA is not part of a VM and was not reformatted"))
        if (rawImages + devImages > 0) notes.add(Msg("the modem / baseband / bootloader images of this OTA are not part of a VM and were skipped", R.string.ota_the_bootloader_modem_images_of_this))
        if (bootloaders > 0 || stagedBootloaders > 0) notes.add(Msg("the bootloader images (sbl1, tz, rpm, aboot...) are not part of a VM and were skipped", R.string.ota_the_bootloader_images_sbl_tz_rpm))
        val matches = APPLY.findAll(text).toList()
        val oldMatches = APPLY_OLD.findAll(text).toList()
        val v1Matches = APPLY_V1.findAll(text).toList()
        if (matches.size + oldMatches.size != APPLY_ANY.findAll(text).count() || v1Matches.size != APPLY_V1_ANY.findAll(text).count())
            throw OtaException("the updater-script has apply_patch calls this app cannot read", R.string.ota_the_updater_script_has_apply_patch)
        val applies = (matches.map { m -> val g = m.groupValues; m.range.first to PatchStep(g[1], g[2].lowercase(), g[3].toLong(), g[4].lowercase(), g[5]) } +
            oldMatches.map { m -> val g = m.groupValues; m.range.first to PatchStep(g[1], g[2].lowercase(), g[3].toLong(), g[4].lowercase(), "patch/" + g[5]) } +
            v1Matches.map { m ->
                val g = m.groupValues
                val pairs = APPLY_V1_PAIR.findAll(g[3]).map { it.groupValues[1].lowercase() to it.groupValues[2] }.toList()
                m.range.first to PatchStep(g[1], g[2].lowercase(), -1L, pairs[0].first, pairs[0].second, pairs.drop(1))
            })
            .sortedBy { it.first }.map { it.second }
        for (step in applies) {
            when {
                step.path.startsWith("/") -> steps.add(step)
                // EMMC:<device>:<size>:<sha>[:<size>:<sha>…] (MTD:<name>:… on Android 2.x), the partition name is the last path segment of <device>
                step.path.startsWith("EMMC:") || step.path.startsWith("MTD:") -> {
                    val part = step.path.split(':').getOrNull(1)?.substringAfterLast('/')
                    if (part == "boot") boot = step else others.add((part ?: "?") to step)
                }
                else -> throw OtaException("unsupported patch target ${step.path}", R.string.ota_unsupported_patch_target, step.path)
            }
        }

        // a path with a trailing slash is a folder
        val deletes = statements(text, "delete").flatMap { a -> a.map { it to it.endsWith("/") } } +
            statements(text, "delete_recursive").flatMap { a -> a.map { it to true } }
        val extracts = statements(text, "package_extract_dir").filter { it.size == 2 && !it[1].startsWith("/tmp/") }.map { Extract(it[0], it[1], true) } +
            statements(text, "package_extract_file").filter { it.size == 2 && !it[1].startsWith("/dev/") && !it[1].startsWith("/tmp/") && it[1] !in RECOVERY_ONLY }.map { Extract(it[0], it[1], false) }
        val renames = statements(text, "rename").filter { it.size == 2 }.map { ("/" + it[0].trimStart('/')) to ("/" + it[1].trimStart('/')) }
        val links = statements(text, "symlink").filter { it.size >= 2 }.flatMap { a -> a.drop(1).map { a[0] to it } }

        val rules = ArrayList<Rule>()
        for (a in statements(text, "set_metadata")) {
            val kv = a.drop(1).chunked(2).filter { it.size == 2 }.associate { it[0] to it[1] }
            octal(kv["mode"])?.let { rules.add(Rule(a[0], false, it)) }
        }
        for (a in statements(text, "set_metadata_recursive")) {
            val kv = a.drop(1).chunked(2).filter { it.size == 2 }.associate { it[0] to it[1] }
            octal(kv["fmode"])?.let { rules.add(Rule(a[0], true, it)) }
        }
        for (a in statements(text, "set_perm")) if (a.size >= 4) octal(a[2])?.let { m -> a.drop(3).forEach { rules.add(Rule(it, false, m)) } }
        for (a in statements(text, "set_perm_recursive")) if (a.size >= 5) octal(a[3])?.let { m -> a.drop(4).forEach { rules.add(Rule(it, true, m)) } }

        // the closing "verify the updated system" lines; any other use of read_file / sha1_check is refused
        val verifies = ArrayList<Verify>()
        val vm = VERIFY.findAll(text).toList()
        if (vm.size != SHA1_ANY.findAll(text).count() || vm.size != READ_ANY.findAll(text).count())
            throw OtaException("the updater-script uses read_file / sha1_check in a way this app cannot read", R.string.ota_the_updater_script_uses_read_file)
        for (m in vm) {
            val shas = SHA1_HEX.findAll(m.groupValues[2]).map { it.value.lowercase() }.toSet()
            val p = m.groupValues[1]
            when {
                p.startsWith("EMMC:") || p.startsWith("MTD:") -> {
                    val part = p.split(':').getOrNull(1)?.substringAfterLast('/')
                    // the boot image is already checked against the SHA-1 of its patch result
                    if (part != "boot") notes.add(Msg("partition \"$part\" is not part of a VM and was not verified", R.string.ota_partition_is_not_part_of_a, part))
                }
                p.startsWith("SYSTEM:") -> verifies.add(Verify("/system/" + p.removePrefix("SYSTEM:").trimStart('/'), shas))
                p.startsWith("/") -> verifies.add(Verify(p, shas))
                else -> verifies.add(Verify("/$p", shas)) // "system/app/X.apk" is relative to the root, like the other paths
            }
        }

        // block_image_update and the range_sha1 checks around it
        val bm = BLOCK_UPDATE.findAll(text).toList()
        if (bm.size != BLOCK_ANY.findAll(text).count()) throw OtaException("the updater-script has block_image_update calls this app cannot read", R.string.ota_the_updater_script_has_block_image)
        // one update per partition; a device name that is not a known partition is only accepted when it is the only update
        // (older OTAs name the system partition mmcblk0pN), it is then the system
        val blocks = bm.map { m ->
            val dev = m.groupValues[1]
            val part = blockPartition(dev) ?: if (bm.size == 1) "system" else
                throw OtaException("the updater-script updates the block device $dev, which is not one of system / vendor / product / system_ext / odm")
            BlockStep(dev, m.groupValues[2], m.groupValues[3], m.groupValues[4], part)
        }
        if (blocks.map { it.partition }.toSet().size != blocks.size)
            throw OtaException("the updater-script updates the same partition image more than once, which this app cannot do")
        val updateAt = bm.associate { it.groupValues[1] to it.range.first }
        val partOf = blocks.associate { it.device to it.partition }
        val rm = RANGE_CHECK.findAll(text).toList()
        if (rm.size != RANGE_ANY.findAll(text).count()) throw OtaException("the updater-script uses range_sha1 in a way this app cannot read", R.string.ota_the_updater_script_uses_range_sha)
        if (rm.any { it.groupValues[1] !in partOf }) throw OtaException("the updater-script checks block ranges but does not update them", R.string.ota_the_updater_script_checks_block_ranges)
        val rangeChecks = gates.map { it.check } + rm.map { RangeCheck(it.groupValues[1], it.groupValues[2], it.groupValues[3].lowercase(), it.range.first > updateAt.getValue(it.groupValues[1])) }
        for (c in rangeChecks) c.partition = partOf[c.device] ?: throw OtaException("the updater-script checks block ranges but does not update them", R.string.ota_the_updater_script_checks_block_ranges)
        val bootFull = statements(text, "boot_image").firstOrNull()?.firstOrNull()
        return Plan(steps, boot, deletes, extracts, links, rules, verifies, blocks, rangeChecks, others, notes, bootFull, renames)
    }

    /**
     * The check AOSP puts in front of block_image_update:
     *   if (range_sha1(dev, ranges) == sha || block_image_verify(dev, transfer list, new data, patch data)) then
     *     ui_print(…);
     *   else
     *     ifelse (block_image_recover(dev, ranges) && block_image_verify(…), ui_print(…), abort("E1004: …"));
     *   endif;
     * i.e. the image is the expected one if the hash of the ranges matches or, failing that, if every block the transfer
     * list reads has the hash it expects; otherwise the script tries to repair the image from its error-correction data
     * and aborts if that fails. A VM's image is rebuilt from files and has no such data, so "recover" is taken to fail.
     * Android 5.1 / 6.0 scripts have the same check with a plain "else abort(…)" and no recover step ([GATE_PLAIN]).
     * Only these exact shapes, about the one partition the script updates, are accepted; any other if / ifelse stays refused
     * (the whole block is cut out of the text, so whatever is left of them is reported as an unknown command).
     */
    private fun findGates(text: String): List<Gate> {
        val ms = (GATE.findAll(text).map { it to false } + GATE_PLAIN.findAll(text).map { it to true })
            .sortedBy { it.first.range.first }.toList()
        if (ms.isEmpty()) return emptyList()
        val updates = BLOCK_UPDATE.findAll(text).toList()
        val out = ArrayList<Gate>()
        val seen = HashSet<String>()
        for ((m, plain) in ms) {
            val g = m.groupValues
            val rc = RANGE_CHECK.find(g[1])
            val v1 = BLOCK_VERIFY.find(g[2])
            // the plain form has no recover step and no second verify
            val rec = if (plain) null else BLOCK_RECOVER.find(g[5])
            val v2 = if (plain) null else BLOCK_VERIFY.find(g[6])
            if (rc == null || v1 == null || (!plain && (rec == null || v2 == null))) throw OtaException("the updater-script verifies the system image in a way this app cannot read", R.string.ota_the_updater_script_verifies_the_system_2)
            val upd = updates.firstOrNull { it.groupValues[1] == rc.groupValues[1] } ?: throw OtaException("the updater-script verifies a partition image it never updates", R.string.ota_the_updater_script_verifies_a_partition)
            if (m.range.last > upd.range.first) throw OtaException("the updater-script verifies the partition image after updating it", R.string.ota_the_updater_script_verifies_the_partition)
            if (!seen.add(rc.groupValues[1])) throw OtaException("the updater-script verifies the system image more than once, which this app cannot read", R.string.ota_the_updater_script_verifies_the_system)
            val want = upd.groupValues.drop(1) // device, transfer list, new data, patch data
            if (v1.groupValues.drop(1) != want || rc.groupValues[1] != want[0] ||
                (rec != null && v2 != null && (v2.groupValues.drop(1) != want || rec.groupValues[1] != want[0])))
                throw OtaException("the updater-script verifies something other than the partition image it updates", R.string.ota_the_updater_script_verifies_something_other)
            if (rec != null && !BlockOta.ranges(rc.groupValues[2]).contentEquals(BlockOta.ranges(rec.groupValues[2])))
                throw OtaException("the updater-script recovers other blocks than it checks", R.string.ota_the_updater_script_recovers_other_blocks)
            val msg = (if (plain) g[5] else g[7]).trim().removeSurrounding("\"").replace("\\\"", "\"")
            out.add(Gate(m.range, RangeCheck(rc.groupValues[1], rc.groupValues[2], rc.groupValues[3].lowercase(), false, msg)))
        }
        return out
    }

    /** Files that only the stock recovery uses; when the VM lacks them their patches are skipped instead of refusing the OTA. */
    private val RECOVERY_ONLY = setOf("/system/bin/install-recovery.sh", "/system/bin/uncrypt", "/system/etc/install-recovery.sh",
        "/system/etc/recovery-resource.dat", "/system/recovery-from-boot.p", "/system/recovery.img")

    private fun modeFor(plan: Plan, path: String): Int? {
        var m: Int? = null
        for (r in plan.rules) if (r.path == path || (r.recursive && path.startsWith(r.path.trimEnd('/') + "/"))) m = r.mode
        return m
    }

    // ------------------------------------------------------------------ step 3: what is on disk right now

    private val HEX = "0123456789abcdef".toCharArray()
    private fun sha1(b: ByteArray): String {
        val d = MessageDigest.getInstance("SHA-1").digest(b)
        val sb = StringBuilder(40)
        for (x in d) { sb.append(HEX[(x.toInt() shr 4) and 15]); sb.append(HEX[x.toInt() and 15]) }
        return sb.toString()
    }

    /** A guest path ("/system/lib/libc.so") inside this VM's root. */
    private fun guestFile(paths: VmPaths, p: String): File {
        val parts = p.split('/').filter { it.isNotEmpty() }
        if (!p.startsWith("/") || parts.isEmpty() || parts.any { it == ".." || it == "." || it.contains('\u0000') })
            throw OtaException("unsafe path in the OTA: $p", R.string.ota_unsafe_path_in_the_ota, p)
        val f = File(paths.root, parts.joinToString("/"))
        val parent = f.parentFile!!
        if (parent.exists() && !parent.canonicalFile.toPath().startsWith(paths.root.canonicalFile.toPath()))
            throw OtaException("path leaves the VM: $p", R.string.ota_path_leaves_the_vm, p)
        return f
    }

    /** Where the app set a vendor file aside after the import (TreeFixer.sanitize and friends). */
    private fun parkedFile(paths: VmPaths, p: String): File = asideFile(paths, "system/.aemu-parked", p)

    /**
     * The folders in which TreeFixer keeps the stock bytes of files it edited in place (the vendor / odm / system HAL
     * manifests it trims, the libraries and manifests it replaces with the engine's): system/.aemu-parked and
     * system/.aemu-vintf-orig. Files in them are named after the path they came from, with "#" for "/".
     */
    private val BACKUP_DIRS = listOf("system/.aemu-parked", "system/.aemu-vintf-orig")
    private val BACKUP_SUFFIXES = listOf("", ".stock", ".orig")

    /** Every place the app may have kept the stock bytes of the guest file [p] (they are only used if their SHA-1 is the stock one). */
    private fun backupFiles(paths: VmPaths, p: String): List<File> {
        val out = LinkedHashSet<File>()
        for (d in BACKUP_DIRS) {
            val f = asideFile(paths, d, p)
            for (sfx in BACKUP_SUFFIXES) out.add(if (sfx.isEmpty()) f else File(f.path + sfx))
        }
        return out.toList()
    }

    private fun asideFile(paths: VmPaths, dirName: String, p: String): File {
        val parts = p.split('/').filter { it.isNotEmpty() }
        val dir = File(paths.root, dirName)
        val primary = File(dir, parts.joinToString("#"))
        // TreeFixer names a parked item after the path it found it under, and it parks whole folders too
        // (system/app/NfcNci moves with its apk and oat folder as "system#app#NfcNci"). /vendor is an alias of
        // /system/vendor and is listed first, so vendor HALs are parked as "vendor#lib#hw#x.so".
        val variants = ArrayList<List<String>>()
        variants.add(parts)
        if (parts.size > 2 && parts[0] == "system" && parts[1] in setOf("vendor", "odm", "product", "system_ext")) variants.add(parts.drop(1))
        for (v in variants) {
            for (k in v.size downTo 1) {
                val item = File(dir, v.subList(0, k).joinToString("#"))
                if (k == v.size) { if (exists(item)) return item; continue }
                if (item.isDirectory) {
                    val f = File(item, v.subList(k, v.size).joinToString("/"))
                    if (exists(f)) return f
                }
            }
        }
        return primary
    }

    /**
     * Edits the app itself makes to imported files, undone on a copy so the OTA's SHA-1 of the stock file can
     * still be matched: libc's /proc/self/task/%d/maps string (5.0+), the personality() no-op in ELF files
     * (6.0+), the shebang added to shell scripts, and the /proc/net/if_inet6 string of the Dalvik core dex. The OTA's result is stock again; TreeFixer redoes its edits
     * at the next start.
     */
    private class Fix(val strip: Boolean = false, val pers: Boolean = false, val maps: Int = -1,
                      /** keylayout/Generic.kl, qwerty.kl: 3 / 1 = "key 102   MOVE_HOME" / "key 102 MOVE_HOME" that keyLayout() changed to HOME */
                      val klHome: Int = 0,
                      /** ...and the "AEmulator navigation recents keys" block it appended */
                      val klTail: Boolean = false,
                      /** wrapper scripts (am, input, monkey...): "exec app_process" that scriptShebangs made absolute; (what it wrote, what the stock file has) */
                      val exec: Pair<String, String>? = null,
                      /** libselinux: entries (file offset, bit 40 = Thumb) that ElfPatch.returnZero overwrote */
                      val rets: List<Long> = emptyList(),
                      /** Dalvik core odex/dex: the /proc/net/if_inet6 string that DexStringPatch swapped */
                      val ifinet: Boolean = false) {
        val identity get() = !strip && !pers && maps < 0 && rets.isEmpty() && !ifinet && exec == null && klHome == 0 && !klTail
        fun revert(b: ByteArray): ByteArray {
            if (identity) return b
            var d = if (strip) b.copyOfRange(SHEBANG.size, b.size) else b.copyOf()
            if (klHome != 0 || klTail) {
                var t = String(d, Charsets.ISO_8859_1)
                if (klTail && t.endsWith(KL_TAIL)) t = t.removeSuffix(KL_TAIL)
                if (klHome == 3) t = t.replace("key 102   HOME", "key 102   MOVE_HOME")
                if (klHome == 1) t = t.replace("key 102 HOME", "key 102 MOVE_HOME")
                d = t.toByteArray(Charsets.ISO_8859_1)
            }
            if (exec != null) {
                val (written, stock) = exec
                val re = Regex("(?m)^(\\s*)exec " + Regex.escape(written) + "(?![A-Za-z0-9_])")
                d = re.replace(String(d, Charsets.ISO_8859_1)) { it.groupValues[1] + "exec " + stock }.toByteArray(Charsets.ISO_8859_1)
            }
            if (pers) personalitySites(d, true)
            if (ifinet) DexStringPatch.undo(d)
            if (maps >= 0) for (k in ORIG_MAPS.indices) d[maps + k] = ORIG_MAPS[k]
            // returnZero() destroyed the first instructions of is_selinux_enabled() / is_selinux_mls_enabled(); AOSP's
            // versions just "return 1" ("movs r0, #1; bx lr" in Thumb, "mov r0, #1; bx lr" in ARM)
            for (v in rets) {
                val off = (v and 0xffffffffffL).toInt()
                val thumb = (v shr 40) and 1L == 1L
                val w = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
                    if (thumb) putInt(0x47702001) else { putInt(0xE3A00001.toInt()); putInt(0xE12FFF1E.toInt()) }
                }.array()
                System.arraycopy(w, 0, d, off, if (thumb) 4 else 8)
            }
            return d
        }
    }

    private val SHEBANG = "#!/system/bin/sh\n".toByteArray()
    private val MAPS = "/proc/self/maps".toByteArray()
    private val ORIG_MAPS = "/proc/self/task/%d/maps".toByteArray()

    /** Counts the sites where "swi #0" of a personality() stub was replaced by "mov r0, #0"; restores them when [revert]. */
    private fun personalitySites(d: ByteArray, revert: Boolean): Int {
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        var n = 0
        var i = 0
        while (i + 12 <= d.size) {
            if (b.getInt(i) == 0xe1a0c007.toInt() && b.getInt(i + 8) == 0xe3a00000.toInt()) {
                val w = b.getInt(i + 4)
                val nr = when {
                    w == 0xe3a07088.toInt() -> 136
                    (w and 0xfffff000.toInt()) == 0xe59f7000.toInt() ->
                        (i + 4 + 8 + (w and 0xfff)).takeIf { it + 4 <= d.size }?.let { b.getInt(it) } ?: -1
                    else -> -1
                }
                if (nr == 136) { n++; if (revert) b.putInt(i + 8, 0xef000000.toInt()) }
            }
            i += 4
        }
        return n
    }

    private fun mapsSites(d: ByteArray): List<Int> {
        val out = ArrayList<Int>()
        var i = 0
        while (i + ORIG_MAPS.size <= d.size && out.size < 16) {
            var hit = true
            for (k in MAPS.indices) if (d[i + k] != MAPS[k]) { hit = false; break }
            if (hit) for (k in MAPS.size until ORIG_MAPS.size) if (d[i + k] != 0.toByte()) { hit = false; break }
            if (hit) out.add(i)
            i++
        }
        return out
    }

    private const val KL_TAIL = "\n# AEmulator navigation recents keys\nkey 580 APP_SWITCH\nkey 187 APP_SWITCH\nkey 254 APP_SWITCH\n"
    private val EXEC_WRITTEN = listOf("/system/bin/app_process", "/system/bin/app_process32")

    private fun fixes(b: ByteArray): Sequence<Fix> = sequence {
        yield(Fix())
        val shebang = b.size > SHEBANG.size && SHEBANG.indices.all { b[it] == SHEBANG[it] }
        if (shebang) yield(Fix(strip = true))
        // key layouts (Generic.kl, qwerty.kl): keyLayout() makes 102 a HOME key and adds the recents keys when there are none
        if (b.isNotEmpty() && b.size <= 64_000) {
            val kt = String(b, Charsets.ISO_8859_1)
            if (kt.contains("key ")) {
                val tail = kt.endsWith(KL_TAIL)
                val homes = listOfNotNull(0, if (kt.contains("key 102   HOME")) 3 else null, if (kt.contains("key 102 HOME")) 1 else null)
                for (h in homes) for (t in (if (tail) listOf(true, false) else listOf(false)))
                    if (h != 0 || t) yield(Fix(klHome = h, klTail = t))
            }
        }
        // wrapper scripts (am, input, monkey...): scriptShebangs wrote the full path after "exec"; the stock script has
        // "exec app_process" (or the full path itself, in which case the file was not changed and matches as it is)
        if (b.isNotEmpty() && b.size <= 64_000 && b[0] == '#'.code.toByte()) {
            val text = String(b, Charsets.ISO_8859_1)
            for (w in EXEC_WRITTEN) if (text.contains("exec $w")) {
                for (stock in listOf("app_process", "/system/bin/app_process").filter { it != w }) {
                    yield(Fix(exec = w to stock))
                    if (shebang) yield(Fix(strip = true, exec = w to stock))
                }
            }
        }
        val pers = b.size > 1000 && b[0] == 0x7f.toByte() && personalitySites(b, false) > 0
        if (pers) yield(Fix(pers = true))
        for (m in mapsSites(b)) {
            yield(Fix(maps = m))
            if (pers) yield(Fix(pers = true, maps = m))
        }
        if (b.size > 1000 && b[0] == 'd'.code.toByte() && b[1] == 'e'.code.toByte() && DexStringPatch.apply(b.copyOf()) == 0) yield(Fix(ifinet = true))
        val sel = selinuxSites(b)
        if (sel.isNotEmpty()) for (mask in 1 until (1 shl sel.size)) yield(Fix(rets = sel.filterIndexed { i, _ -> mask and (1 shl i) != 0 }))
    }

    /** Entries of is_selinux_enabled / is_selinux_mls_enabled in [b] that hold the app's "return 0" patch. */
    private fun selinuxSites(b: ByteArray): List<Long> {
        if (b.size < 1000 || b[0] != 0x7f.toByte() || b.size > (4 shl 20)) return emptyList()
        val syms = ElfPatch.symbolsIn(b, setOf("is_selinux_enabled", "is_selinux_mls_enabled")) ?: return emptyList()
        val out = ArrayList<Long>()
        for ((_, v) in syms.toSortedMap()) {
            val want = ElfPatch.retZeroBytes(v)
            val off = (v and 0xffffffffffL).toInt()
            if (off + want.size <= b.size && want.indices.all { b[off + it] == want[it] }) out.add(v)
        }
        return out
    }

    private sealed class Loc {
        object Done : Loc()
        class Need(val src: File, val fix: Fix, val entry: String) : Loc()
        class Bad(val why: String) : Loc()
    }

    private fun locate(paths: VmPaths, s: PatchStep, renames: List<Pair<String, String>> = emptyList()): Loc {
        var seen = false
        // the script patches a file where it is now and renames it afterwards; it may have been moved already
        val places = arrayListOf(s.path)
        var cur = s.path
        for ((a, b) in renames) if (a == cur) { cur = b; places.add(b) }
        for (f in places.flatMap { listOf(guestFile(paths, it), parkedFile(paths, it)) }) {
            if (!f.isFile) continue
            seen = true
            val b = f.readBytes()
            val h = sha1(b)
            if (h == s.tgtSha) return Loc.Done
            s.entryFor(h)?.let { return Loc.Need(f, Fix(), it) }
            for (fix in fixes(b)) if (!fix.identity) s.entryFor(sha1(fix.revert(b)))?.let { return Loc.Need(f, fix, it) }
        }
        // The app rewrites some files (audio_policy.conf, libGLES_android.so...) and keeps the stock original next to
        // them as ".rom" / ".sw". If the live file was edited, the OTA is checked against and applied to that original.
        for (f in places.flatMap { p -> guestFile(paths, p).let { g -> SIDECARS.map { File(g.path + it) } } }) {
            if (!f.isFile) continue
            seen = true
            val b = f.readBytes()
            val h = sha1(b)
            if (h == s.tgtSha) return Loc.Done
            s.entryFor(h)?.let { return Loc.Need(f, Fix(), it) }
            for (fix in fixes(b)) if (!fix.identity) s.entryFor(sha1(fix.revert(b)))?.let { return Loc.Need(f, fix, it) }
        }
        return Loc.Bad(if (seen) "modified" else "missing")
    }

    private val SIDECARS = listOf(".rom", ".sw")

    /** What [matchBootImage] found: the boot image as the OTA sees it, and whether that is already the updated one. */
    internal class BootMatch(val image: ByteArray, val isTarget: Boolean)

    /**
     * Compares the boot image a VM keeps with what an incremental OTA expects of the boot partition.
     *
     * The OTA names the partition as "EMMC:<device>:<size>:<sha1>[:<size>:<sha1>...]" (MTD: on Android 2.x), and
     * applypatch hashes the first <size> bytes of the partition, not the whole of it. A boot image the VM keeps may be
     * longer than that (a raw partition dump, or an image padded to the partition size) or shorter (the zero padding
     * was dropped), so the image is cut or zero-padded to every size the OTA lists before it is hashed. The image as
     * it is also counts, for OTAs whose partition name carries no sizes.
     */
    internal fun matchBootImage(b: ByteArray, spec: String, srcSha: String, tgtSha: String): BootMatch? {
        fun probe(v: ByteArray): BootMatch? {
            val h = sha1(v)
            return when (h) {
                srcSha -> BootMatch(v, false)
                tgtSha -> BootMatch(v, true)
                else -> null
            }
        }
        probe(b)?.let { return it }
        val sizes = spec.split(':').drop(2).chunked(2).mapNotNull { it.firstOrNull()?.toIntOrNull() }
            .filter { it > 0 && it <= (64 shl 20) && it != b.size }.distinct()
        for (n in sizes) probe(b.copyOf(n))?.let { return it }
        return null
    }

    /** True if [path] (or its parked copy) hashes to one of [shas], also with the app's own edits undone. */
    private fun hashesTo(paths: VmPaths, path: String, shas: Set<String>): Boolean {
        val g = guestFile(paths, path)
        for (f in listOf(g, parkedFile(paths, path)) + SIDECARS.map { File(g.path + it) }) {
            if (!f.isFile) continue
            val b = f.readBytes()
            if (sha1(b) in shas) return true
            for (fix in fixes(b)) if (!fix.identity && sha1(fix.revert(b)) in shas) return true
        }
        return false
    }

    // ------------------------------------------------------------------ step 4: swapping files in, undoably

    private fun exists(f: File) = runCatching { Os.lstat(f.path) }.isSuccess

    private class Txn(private val backups: File) {
        private val undo = ArrayList<() -> Unit>()
        private val unlocked = LinkedHashMap<File, Boolean>()
        private var n = 0

        /** protectOat() takes the write bit from oat/odex folders; they are opened for the swap and closed again. */
        fun unlock(dir: File) {
            if (unlocked.containsKey(dir)) return
            val was = dir.canWrite()
            unlocked[dir] = was
            if (!was) dir.setWritable(true, true)
        }

        fun relock() { for ((d, was) in unlocked) if (!was) d.setWritable(false, false) }

        fun ensureDir(d: File) {
            if (d.isDirectory) return
            d.parentFile?.let { ensureDir(it); unlock(it) }
            if (!d.mkdir() && !d.isDirectory) throw IOException("cannot create folder ${d.name}")
        }

        /** Moves whatever is at [f] (file or link) out of the way; [rollback] puts it back. */
        fun stash(f: File) {
            if (!exists(f)) return
            val parent = f.parentFile!!
            unlock(parent)
            val b = File(backups, (n++).toString())
            Os.rename(f.path, b.path)
            undo.add { runCatching { unlock(parent); Os.rename(b.path, f.path) } }
        }

        fun put(staged: File, dest: File, mode: Int?, keepExec: Boolean) {
            val wasLocked = exists(dest) && !dest.canWrite()
            ensureDir(dest.parentFile!!)
            unlock(dest.parentFile!!)
            stash(dest)
            Os.rename(staged.path, dest.path)
            undo.add { runCatching { Os.remove(dest.path) } }
            dest.setReadable(true, false)
            if (if (mode != null) (mode and 0x49) != 0 else keepExec) dest.setExecutable(true, false)
            if (wasLocked) dest.setWritable(false, false)
        }

        fun link(target: String, dest: File) {
            ensureDir(dest.parentFile!!)
            unlock(dest.parentFile!!)
            stash(dest)
            Os.symlink(target, dest.path)
            undo.add { runCatching { Os.remove(dest.path) } }
        }

        /** Number of steps that could not be undone. */
        fun rollback(): Int {
            var failed = 0
            for (u in undo.asReversed()) try { u() } catch (e: Throwable) { failed++ }
            undo.clear()
            return failed
        }
    }

    private class Staged(val file: File, val dest: File, val mode: Int?, val keepExec: Boolean)

    private fun relTarget(linkGuestPath: String, target: String): String {
        if (!target.startsWith("/")) return target
        val dir = Paths.get(linkGuestPath).parent ?: return target
        return dir.relativize(Paths.get(target)).toString().ifEmpty { "." }
    }

    private fun readEntry(zip: ZipFile, name: String): ByteArray {
        val e = zip.getEntry(name) ?: throw OtaException("the OTA zip lacks $name", R.string.ota_the_ota_zip_lacks, name)
        if (e.size > (1L shl 30)) throw OtaException("$name is too large", R.string.ota_is_too_large, name)
        return zip.getInputStream(e).use { it.readBytes() }
    }

    private fun patch(old: ByteArray, patch: ByteArray, what: String, sha: String, size: Long): ByteArray {
        val out = try {
            ImgPatch.apply(old, patch)
        } catch (e: OutOfMemoryError) {
            throw OtaException("not enough memory to patch $what", R.string.ota_not_enough_memory_to_patch, what)
        } catch (e: Exception) {
            throw OtaException("$what: ${e.message ?: e.javaClass.simpleName}", R.string.ota_detail_with_name, what, e.message ?: e.javaClass.simpleName)
        }
        if ((size >= 0 && out.size.toLong() != size) || sha1(out) != sha) throw OtaException("$what: the patch did not produce the expected file", R.string.ota_the_patch_did_not_produce_the, what)
        return out
    }

    // ------------------------------------------------------------------ block-based OTAs

    private class BlockSync(
        val partition: String,
        val staged: List<Staged>,
        val deletes: List<Pair<String, Boolean>>,
        val links: List<Pair<String, String>>,
        val dirs: List<String>,
        /** the new system.layout (ext4) or the updated system image (SquashFS)... */
        val layout: File?,
        /** ...and where it goes in the VM folder (an old layout that is not replaced is dropped) */
        val layoutDest: File?,
        val patched: Int,
        val added: Int,
        /** files of the VM the app had changed (no stock bytes to rebuild them from) that the OTA does not touch */
        val kept: List<String> = emptyList(),
    )

    /** The stock content of [f]: the file in the VM (or its parked copy) with the app's own edits undone; null if it differs. */
    private fun stockBytes(paths: VmPaths, prefix: String, f: SystemLayout.LFile): ByteArray? {
        val gp = "/" + prefix + f.path
        val g = guestFile(paths, gp)
        // the app keeps the original next to files it rewrites: egl.cfg.rom, audio_policy.conf.rom, libGLES_android.so.sw, dex2oat.real
        // dex2oat is replaced by a wrapper script (Dex2oatArgSplit, Lpw39Dex2oat) that keeps the firmware's binary as dex2oat.real
        for (file in listOf(g) + backupFiles(paths, gp) + listOf(File(g.path + ".rom"), File(g.path + ".sw"), File(g.path + ".real"))) {
            if (!file.isFile) continue
            val b = file.readBytes()
            if (b.size.toLong() == f.size && sha1(b) == f.sha1) return b
            for (fix in fixes(b)) {
                if (fix.identity) continue
                val r = fix.revert(b)
                if (r.size.toLong() == f.size && sha1(r) == f.sha1) return r
            }
            // the system WebView apk: WebView64 rewrote its manifest in place and left the original bytes in an undo record
            if (f.path.endsWith(".apk") && file === g) for (d in BACKUP_DIRS) {
                val rec = File(asideFile(paths, d, gp).path + WebView64.UNDO_SUFFIX)
                if (!rec.isFile) continue
                val r = WebView64.undo(b, rec.readBytes()) ?: continue
                if (r.size.toLong() == f.size && sha1(r) == f.sha1) return r
            }
        }
        return null
    }

    /** Copies of [tmp] for the ".rom" / ".sw" originals the app keeps next to [gp], so that they follow the new build too. */
    private fun sidecarCopies(paths: VmPaths, gp: String, tmp: File, mode: Int?, except: File? = null, mk: () -> File): List<Staged> {
        val g = guestFile(paths, gp)
        val out = ArrayList<Staged>()
        val seen = HashSet<String>()
        // the stock originals the app keeps next to / away from files it edited follow the new build too; otherwise the
        // next delta OTA would find the old build's bytes there
        for (sc in listOf(File(g.path + ".rom"), File(g.path + ".sw")) + backupFiles(paths, gp)) {
            if (!sc.isFile || sc.path == g.path || sc.path == except?.path || !seen.add(sc.path)) continue
            val c = mk()
            tmp.copyTo(c, overwrite = true)
            out.add(Staged(c, sc, mode, sc.canExecute()))
        }
        return out
    }

    private fun checkRange(image: File, c: RangeCheck) {
        if (BlockOta.rangeSha1(image, BlockOta.ranges(c.ranges)) == c.sha) return
        if (c.after) throw OtaException("the updated system image does not have the contents this OTA promises (blocks ${c.ranges}). Nothing was changed.",
            R.string.ota_updated_image_contents_differ, c.ranges)
        throw OtaException("the system image of this VM is not the one this OTA was made for (blocks ${c.ranges} differ). Nothing was changed.",
            R.string.ota_image_blocks_differ, c.ranges)
    }

    /**
     * The range_sha1 checks that come before block_image_update. A check the script backs up with block_image_verify
     * falls back to the block-by-block check of the transfer list when its hash differs; if that fails too, the script
     * would try block_image_recover, which a VM cannot do, and ends in its abort.
     */
    private fun preChecks(zip: ZipFile, step: BlockStep, prog: BlockOta.Program, plan: Plan, image: File, staging: File, progress: (Msg) -> Unit,
                          modified: List<String> = emptyList()) {
        val why = if (modified.isEmpty()) "" else " ${modified.size} files of /system were changed by the app or by you and cannot be rebuilt, e.g. ${modified.take(12).joinToString(", ")}; the OTA reads them."
        val modifiedList = modified.take(12).joinToString(", ")
        for (c in plan.rangeChecks) {
            if (c.partition != step.partition) continue
            if (c.after) continue
            if (c.orVerify == null) {
                if (modified.isNotEmpty() && BlockOta.rangeSha1(image, BlockOta.ranges(c.ranges)) != c.sha)
                    throw OtaException("the system image of this VM is not the one this OTA was made for." + why + " Nothing was changed.",
                        R.string.ota_image_differs_modified, modified.size, modifiedList)
                checkRange(image, c); continue
            }
            if (BlockOta.rangeSha1(image, BlockOta.ranges(c.ranges)) == c.sha) continue
            progress(Msg("Checking the system image block by block", R.string.ota_checking_the_system_image_block_by))
            try {
                BlockOta.verify(image, prog, zip.getEntry(step.patchData)?.size?.coerceAtLeast(0) ?: 0L, staging, progress)
            } catch (e: OtaException) {
                val recovery = "the system image of this VM is not the one this OTA was made for (${e.message}). " +
                    "The OTA would try to recover it, which a VM cannot do, and stop with \"${c.orVerify}\"." + why + " Nothing was changed."
                if (modified.isEmpty()) throw OtaException(recovery, R.string.ota_image_differs_recover, e.message, c.orVerify)
                throw OtaException(recovery, R.string.ota_image_differs_recover_modified, e.message, c.orVerify, modified.size, modifiedList)
            }
        }
    }

    /**
     * Everything of a block-based OTA that can be done without touching the VM: rebuilds the stock image, checks it,
     * runs the transfer list on it, and works out which files, links and folders of the tree have to change.
     */
    private fun blockUpdates(paths: VmPaths, zip: ZipFile, plan: Plan, staging: File, progress: (Msg) -> Unit): List<BlockSync> =
        plan.blocks.map { blockUpdate(paths, zip, plan, it, staging, progress) }

    private fun blockUpdate(paths: VmPaths, zip: ZipFile, plan: Plan, step: BlockStep, staging: File, progress: (Msg) -> Unit): BlockSync =
        when {
            SystemLayout.file(paths.dir, step.partition).isFile -> blockUpdateExt4(paths, zip, plan, step, staging, progress)
            step.partition == "system" && SquashLayout.file(paths.dir).isFile -> blockUpdateSquashLayout(paths, zip, plan, step, staging, progress)
            step.partition == "system" && StockImage.file(paths.dir).isFile -> blockUpdateSquash(paths, zip, plan, step, staging, progress)
            else -> throw OtaException(noLayout(step.partition))
        }

    /** True if the VM has what a block update of [partition] is made from: its recorded layout (or, for system, the SquashFS layout or the kept SquashFS image). */
    private fun hasBase(paths: VmPaths, partition: String) =
        SystemLayout.file(paths.dir, partition).isFile ||
            (partition == "system" && (SquashLayout.file(paths.dir).isFile || StockImage.file(paths.dir).isFile))

    private fun noLayout(partition: String) = if (partition == "system") NO_LAYOUT else
        "This OTA updates the $partition partition as a disk image. The app can only apply that to a VM whose $partition layout it " +
            "recorded while the firmware was imported; this VM has none (it was imported before this was supported, the $partition " +
            "partition was not part of the import, or it was changed by a file-based OTA). Import the stock firmware again."

    /** Runs the transfer list of [step] on [image] in place. */
    private fun runTransfer(zip: ZipFile, step: BlockStep, prog: BlockOta.Program, image: File, staging: File, progress: (Msg) -> Unit) {
        val patchEntry = zip.getEntry(step.patchData)
        val patchFile = File(staging, "patch.dat")
        if (patchEntry != null) zip.getInputStream(patchEntry).use { i -> patchFile.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
        else patchFile.writeBytes(ByteArray(0))
        val newEntry = zip.getEntry(step.newData)
        var newData: InputStream = if (newEntry != null) zip.getInputStream(newEntry) else ByteArray(0).inputStream()
        if (step.newData.endsWith(".br")) newData = ArcStreams.brotli(newData)
        try {
            BlockOta.apply(image, prog, newData.buffered(1 shl 20), patchFile, staging, progress)
        } finally {
            runCatching { newData.close() }
            patchFile.delete()
        }
    }

    /** SHA-1 of the content of the given files as the ext4 [image] holds them right now (path → hex). */
    private fun digestsOf(image: File, paths: Set<String>): Map<String, String> {
        val out = HashMap<String, String>()
        val sink = object : java.io.OutputStream() {
            override fun write(b: Int) {}
            override fun write(b: ByteArray, off: Int, len: Int) {}
        }
        FileChannel.open(image.toPath(), StandardOpenOption.READ).use { ch ->
            val src = ChannelSource(ch)
            if (!Ext4Reader.probe(src)) throw OtaException("the rebuilt system image is not an ext4 filesystem. Nothing was changed.", R.string.ota_the_rebuilt_system_image_is_not)
            val fs = Ext4Reader(src)
            fs.walk { path, node ->
                if (node.isFile && path in paths) {
                    val md = MessageDigest.getInstance("SHA-1")
                    fs.copy(node, DigestOutputStream(sink, md))
                    out[path] = SystemLayout.hex(md.digest())
                }
            }
        }
        return out
    }

    private fun blockUpdateExt4(paths: VmPaths, zip: ZipFile, plan: Plan, step: BlockStep, staging: File, progress: (Msg) -> Unit): BlockSync {
        val lf = SystemLayout.file(paths.dir, step.partition)
        if (!lf.isFile) throw OtaException(noLayout(step.partition))
        val old = try {
            SystemLayout.load(lf)
        } catch (e: IOException) {
            throw OtaException("the system layout recorded for this VM cannot be read (${e.message}). Import the stock firmware again.", R.string.ota_the_system_layout_recorded_for_this, e.message)
        }
        val prog = BlockOta.parse(readEntry(zip, step.transfer).toString(Charsets.UTF_8))
        val patchEntry = zip.getEntry(step.patchData)
        val need = 3L * maxOf(old.blockCount, BlockOta.imageBlocks(prog)) * BlockOta.BLOCK + (patchEntry?.size?.coerceAtLeast(0) ?: 0L) + (96L shl 20)
        if (paths.dir.usableSpace < need) throw OtaException("not enough free space: ${need shr 20} MB are needed", R.string.ota_not_enough_free_space_mb_are, need shr 20)

        // ---- the stock image, as the OTA expects it
        val image = File(staging, "${step.partition}.img")
        progress(Msg("Rebuilding the stock system image", R.string.ota_rebuilding_the_stock_system_image))
        // A file the app edited (libselinux, egl.cfg, audio_policy.conf, GL / audio / sensor HALs...) has no stock bytes to
        // rebuild from. It is left empty in the image: the OTA only fails if it actually reads such a file (the
        // block-by-block check says so), otherwise the file is simply left as it is in the VM.
        val bad = SystemLayout.rebuild(lf, image, { f -> stockBytes(paths, old.prefix, f) }, progress).toSet()
        val before = if (bad.isEmpty()) emptyMap() else digestsOf(image, bad)
        preChecks(zip, step, prog, plan, image, staging, progress, bad.toList().sorted())

        // ---- the transfer list
        runTransfer(zip, step, prog, image, staging, progress)
        for (c in plan.rangeChecks) if (c.after && c.partition == step.partition) checkRange(image, c)

        // ---- what the tree has to do to match the new image
        progress(Msg("Reading the updated system image", R.string.ota_reading_the_updated_system_image))
        val newLayout = File(staging, SystemLayout.nameOf(step.partition) + ".new")
        val staged = ArrayList<Staged>()
        val links = ArrayList<Pair<String, String>>()
        val dirs = ArrayList<String>()
        val present = HashSet<String>()
        var patched = 0
        var added = 0
        var n = 0
        val kept = ArrayList<String>()
        FileChannel.open(image.toPath(), StandardOpenOption.READ).use { ch ->
            val src = ChannelSource(ch)
            if (!Ext4Reader.probe(src)) throw OtaException("the updated system image is not an ext4 filesystem. Nothing was changed.", R.string.ota_the_updated_system_image_is_not)
            val fs = Ext4Reader(src)
            val cap = SystemLayout.Capture(fs, src, old.prefix)
            val gpre = "/" + old.prefix
            fs.walk { path, node ->
                // a system-as-root partition: what the importer leaves out of the guest root stays out (init, adbd, ueventd)
                if (old.prefix.isEmpty() && AbLayout.skipRootEntry(path, node.isFile, node.isLink)) return@walk
                present.add(path)
                if (node.isDir) {
                    cap.dir(path, node.perm)
                    if (path !in old.dirs) dirs.add("$gpre$path")
                } else if (node.isLink) {
                    val t = fs.linkTarget(node)
                    cap.link(path, t)
                    if (old.links[path] != t) links.add(t to "$gpre$path")
                } else if (node.isFile) {
                    val md = MessageDigest.getInstance("SHA-1")
                    val tmp = File(staging, "${step.partition}-b${n++}")
                    tmp.outputStream().buffered(1 shl 20).use { o -> fs.copy(node, DigestOutputStream(o, md)) }
                    val digest = md.digest()
                    val prev = old.files[path]
                    // a file that could not be rebuilt and that the OTA did not write: keep the VM's file and the old hash
                    val untouched = prev != null && path in bad && before[path] == SystemLayout.hex(digest)
                    cap.file(path, node, if (untouched) SystemLayout.unhex(prev!!.sha1) else digest)
                    if (untouched) {
                        tmp.delete()
                        kept.add(path)
                    } else if (prev != null && prev.size == node.size && prev.sha1 == SystemLayout.hex(digest)) {
                        tmp.delete()
                    } else {
                        val gp = "$gpre$path"
                        val g = guestFile(paths, gp)
                        val pk = parkedFile(paths, gp)
                        val dest = if (!exists(g) && pk.isFile) pk else g
                        staged.add(Staged(tmp, dest, node.perm, dest.canExecute()))
                        staged.addAll(sidecarCopies(paths, gp, tmp, node.perm, dest) { File(staging, "${step.partition}-b${n++}") })
                        if (prev != null) patched++ else added++
                    }
                }
            }
            cap.finish(newLayout)
        }
        image.delete() // only the layout and the staged files are kept; the next partition needs the room
        val deletes = ArrayList<Pair<String, Boolean>>()
        for (f in old.files.keys) if (f !in present) deletes.add("/${old.prefix}$f" to false)
        for (l in old.links.keys) if (l !in present) deletes.add("/${old.prefix}$l" to false)
        return BlockSync(step.partition, staged, deletes, links, dirs, newLayout, lf, patched, added, kept)
    }

    /**
     * The same for a VM whose /system is SquashFS: the stock image kept at import ([StockImage]) is copied, the
     * transfer list is run on the copy, and the files that differ between the kept image and the updated one are
     * what the tree has to change. The updated image replaces the kept one when the swap is made.
     */
    private fun blockUpdateSquash(paths: VmPaths, zip: ZipFile, plan: Plan, step: BlockStep, staging: File, progress: (Msg) -> Unit): BlockSync {
        val base = StockImage.file(paths.dir)
        if (!base.isFile) throw OtaException(NO_LAYOUT)
        if (!StockImage.isSquash(base)) throw OtaException("the stock system image kept for this VM is not readable. Import the stock firmware again.", R.string.ota_the_stock_system_image_kept_for)
        val prog = BlockOta.parse(readEntry(zip, step.transfer).toString(Charsets.UTF_8))
        val patchEntry = zip.getEntry(step.patchData)
        val need = 3L * maxOf(base.length(), BlockOta.imageBlocks(prog) * BlockOta.BLOCK) + (patchEntry?.size?.coerceAtLeast(0) ?: 0L) + (96L shl 20)
        if (paths.dir.usableSpace < need) throw OtaException("not enough free space: ${need shr 20} MB are needed", R.string.ota_not_enough_free_space_mb_are, need shr 20)

        // ---- the stock image, as the OTA expects it
        val image = File(staging, "system.img")
        progress(Msg("Copying the stock system image", R.string.ota_copying_the_stock_system_image))
        base.inputStream().use { i -> image.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }
        preChecks(zip, step, prog, plan, image, staging, progress)

        // ---- the transfer list
        runTransfer(zip, step, prog, image, staging, progress)
        for (c in plan.rangeChecks) if (c.after && c.partition == step.partition) checkRange(image, c)
        if (!StockImage.isSquash(image)) throw OtaException("the updated system image is not a SquashFS image, which is all this app can apply on top of a SquashFS system. Nothing was changed.", R.string.ota_the_updated_system_image_is_not_2)

        // ---- what the kept image holds
        val oldFiles = HashMap<String, StockImage.Entry>()
        val oldLinks = HashMap<String, String>()
        val oldDirs = HashSet<String>()
        try {
            progress(Msg("Reading the stock system image", R.string.ota_reading_the_stock_system_image))
            StockImage.scan(base, null, progress,
                onFile = { path, _, size, sha, _ -> oldFiles[path] = StockImage.Entry(size, sha) },
                onLink = { path, target -> oldLinks[path] = target },
                onDir = { path, _ -> oldDirs.add(path) })
        } catch (e: OtaException) { throw e } catch (e: Exception) {
            throw OtaException("the stock system image kept for this VM cannot be read (${e.message}). Import the stock firmware again.", R.string.ota_the_stock_system_image_kept_for_2, e.message)
        }

        // ---- what the tree has to do to match the new image
        progress(Msg("Reading the updated system image", R.string.ota_reading_the_updated_system_image))
        val staged = ArrayList<Staged>()
        val links = ArrayList<Pair<String, String>>()
        val dirs = ArrayList<String>()
        val present = HashSet<String>()
        val newDirs = HashSet<String>()
        var patched = 0
        var added = 0
        var n = 0
        try {
            StockImage.scan(image, { File(staging, "b${n++}") }, progress,
                onFile = { path, mode, size, sha, tmp ->
                    present.add(path)
                    val prev = oldFiles[path]
                    if (prev != null && prev.size == size && prev.sha1 == sha) {
                        tmp?.delete()
                    } else {
                        val gp = "/system/$path"
                        val g = guestFile(paths, gp)
                        val pk = parkedFile(paths, gp)
                        val dest = if (!exists(g) && pk.isFile) pk else g
                        staged.add(Staged(tmp ?: throw OtaException("internal error: no staged copy of $path"), dest, mode, dest.canExecute()))
                        if (prev != null) patched++ else added++
                    }
                },
                onLink = { path, target ->
                    present.add(path)
                    if (oldLinks[path] != target) links.add(target to "/system/$path")
                },
                onDir = { path, _ ->
                    present.add(path)
                    newDirs.add(path)
                    if (path !in oldDirs) dirs.add("/system/$path")
                })
        } catch (e: OtaException) { throw e } catch (e: Exception) {
            throw OtaException("the updated system image cannot be read (${e.message}). Nothing was changed.", R.string.ota_the_updated_system_image_cannot_be, e.message)
        }
        val deletes = ArrayList<Pair<String, Boolean>>()
        // a name that is a folder now must not be left behind as a file or a link
        for (f in oldFiles.keys) if (f !in present || f in newDirs) deletes.add("/system/$f" to false)
        for (l in oldLinks.keys) if (l !in present || l in newDirs) deletes.add("/system/$l" to false)
        return BlockSync(step.partition, staged, deletes, links, dirs, image, base, patched, added)
    }

    /**
     * The same for a VM whose /system is SquashFS and that recorded a [SquashLayout] at import: the stock image is
     * rebuilt from the layout and the (unmodified) files of the VM, the transfer list is run on it, and the files that
     * differ between the layout's file list and the updated image are what the tree has to change. The updated image is
     * read once: it gives the changes and, in the same pass, the layout that replaces the recorded one. A file the app
     * or the person changed has no stock bytes, and a compressed block cannot be rebuilt without them: unlike an ext4
     * image (where the file's blocks can simply be left empty) the OTA is not applied then, and nothing is changed.
     */
    private fun blockUpdateSquashLayout(paths: VmPaths, zip: ZipFile, plan: Plan, step: BlockStep, staging: File, progress: (Msg) -> Unit): BlockSync {
        val lf = SquashLayout.file(paths.dir)
        val old = try {
            SquashLayout.load(lf)
        } catch (e: IOException) {
            throw OtaException("the system layout recorded for this VM cannot be read (${e.message}). Import the stock firmware again.", R.string.ota_the_system_layout_recorded_for_this, e.message)
        }
        val prog = BlockOta.parse(readEntry(zip, step.transfer).toString(Charsets.UTF_8))
        val patchEntry = zip.getEntry(step.patchData)
        val need = 3L * maxOf(old.imageLength, BlockOta.imageBlocks(prog) * BlockOta.BLOCK) + (patchEntry?.size?.coerceAtLeast(0) ?: 0L) + (96L shl 20)
        if (paths.dir.usableSpace < need) throw OtaException("not enough free space: ${need shr 20} MB are needed", R.string.ota_not_enough_free_space_mb_are, need shr 20)

        // ---- the stock image, as the OTA expects it
        val image = File(staging, "system.img")
        progress(Msg("Rebuilding the stock system image", R.string.ota_rebuilding_the_stock_system_image))
        val bad = try {
            SquashLayout.rebuild(lf, image, { path ->
                old.files[path]?.let { i -> stockBytes(paths, SquashLayout.PREFIX, SystemLayout.LFile(path, i.size, i.sha1, i.mode, LongArray(0))) }
            }, { done, total ->
                progress(Msg("Rebuilding the stock system image $done/$total", R.string.ota_rebuilding_the_stock_system_image_2, done, total))
            })
        } catch (e: IOException) {
            throw OtaException("the system layout recorded for this VM cannot be read (${e.message}). Import the stock firmware again.", R.string.ota_the_system_layout_recorded_for_this, e.message)
        }
        if (bad.isNotEmpty()) {
            val list = bad.sorted().take(12).joinToString(", ")
            throw OtaException("${bad.size} files of /system were changed by the app or by you and cannot be rebuilt, e.g. $list. " +
                "A SquashFS system image can only be rebuilt from unmodified files. Nothing was changed.",
                R.string.ota_squash_files_modified, bad.size, list)
        }
        preChecks(zip, step, prog, plan, image, staging, progress)

        // ---- the transfer list
        runTransfer(zip, step, prog, image, staging, progress)
        for (c in plan.rangeChecks) if (c.after && c.partition == step.partition) checkRange(image, c)
        if (!StockImage.isSquash(image)) throw OtaException("the updated system image is not a SquashFS image, which is all this app can apply on top of a SquashFS system. Nothing was changed.", R.string.ota_the_updated_system_image_is_not_2)

        // ---- what the tree has to do to match the new image, and the layout of the new image
        progress(Msg("Reading the updated system image", R.string.ota_reading_the_updated_system_image))
        val newLayout = File(staging, SquashLayout.NAME + ".new")
        val staged = ArrayList<Staged>()
        val links = ArrayList<Pair<String, String>>()
        val dirs = ArrayList<String>()
        val present = HashSet<String>()
        val newDirs = HashSet<String>()
        var patched = 0
        var added = 0
        var n = 0
        try {
            val visitor = StockImage.visitor({ File(staging, "b${n++}") }, progress,
                onFile = { path, mode, size, sha, tmp ->
                    present.add(path)
                    val prev = old.files[path]
                    if (prev != null && prev.size == size && prev.sha1 == sha) {
                        tmp?.delete()
                    } else {
                        val gp = "/system/$path"
                        val g = guestFile(paths, gp)
                        val pk = parkedFile(paths, gp)
                        val dest = if (!exists(g) && pk.isFile) pk else g
                        val t = tmp ?: throw OtaException("internal error: no staged copy of $path")
                        staged.add(Staged(t, dest, mode, dest.canExecute()))
                        staged.addAll(sidecarCopies(paths, gp, t, mode, dest) { File(staging, "b${n++}") })
                        if (prev != null) patched++ else added++
                    }
                },
                onLink = { path, target ->
                    present.add(path)
                    if (old.links[path] != target) links.add(target to "/system/$path")
                },
                onDir = { path, _ ->
                    present.add(path)
                    newDirs.add(path)
                    if (path !in old.dirs) dirs.add("/system/$path")
                })
            SquashLayout.capture(image, newLayout, { }, { false }, visitor)
        } catch (e: OtaException) { throw e } catch (e: Exception) {
            throw OtaException("the updated system image cannot be read (${e.message}). Nothing was changed.", R.string.ota_the_updated_system_image_cannot_be, e.message)
        }
        image.delete() // only the layout and the staged files are kept; the next partition needs the room
        val deletes = ArrayList<Pair<String, Boolean>>()
        // a name that is a folder now must not be left behind as a file or a link
        for (f in old.files.keys) if (f !in present || f in newDirs) deletes.add("/system/$f" to false)
        for (l in old.links.keys) if (l !in present || l in newDirs) deletes.add("/system/$l" to false)
        return BlockSync(step.partition, staged, deletes, links, dirs, newLayout, lf, patched, added)
    }

    // ------------------------------------------------------------------ the whole installation

    /**
     * Applies [prepared] to VM [id]. The VM must be stopped. Either the whole OTA is applied or the VM is left as it was.
     * [progress] receives short status lines (English text plus its string resource).
     */
    // ------------------------------------------------------------------ A/B payload OTAs (Xiaomi MIUI / HyperOS, Pixel, ...)

    /** A partition of the OTA that this VM has, and the folder of the VM it fills ("system", "system/product", "mi_ext"...). */
    internal class PartTarget(val name: String, val mount: String)

    /** What [prepare] found out about an A/B OTA. */
    internal class PayloadInfo(
        /** payload.bin as a window of the copy of the OTA zip (a stored entry is read in place) or, if [extracted] is set, of that file */
        val offset: Long,
        val length: Long,
        val extracted: File?,
        val manifest: PayloadOta.Manifest,
        /** the partitions of the OTA that this VM has, in payload order */
        val parts: List<PartTarget>,
        /** of those: the ones whose old image the VM cannot rebuild by itself (no recorded ext4 layout) */
        val needsBase: List<String>,
    )

    /** The partitions of a payload that can be part of a VM (the importer's own list: see PartitionNames). */
    private val PAYLOAD_PARTITION = Regex("system|vendor|product|system_ext|odm|oem|mi_ext|vgc|prism|optics|custpack|my_[a-z0-9]+|(?:system|vendor|odm)_dlkm")

    private fun hasLayout(paths: VmPaths, partition: String) =
        partition in SystemLayout.PARTITIONS && SystemLayout.file(paths.dir, partition).isFile

    /** Where payload.bin lies in [zip] if the entry is stored (as in every real OTA), so it is read in place. */
    private fun storedWindow(zip: File): Pair<Long, Long>? = runCatching {
        org.apache.commons.compress.archivers.zip.ZipFile.builder().setFile(zip).get().use { z ->
            val e = z.getEntry(PAYLOAD) ?: return@use null
            if (e.method != org.apache.commons.compress.archivers.zip.ZipArchiveEntry.STORED) return@use null
            runCatching { z.getRawInputStream(e).close() }
            if (e.dataOffset > 0 && e.size >= 0 && e.dataOffset + e.size <= zip.length()) e.dataOffset to e.size else null
        }
    }.getOrNull()

    /** Checks the payload (its checksum, the operations it uses) and finds what of this VM it updates. Changes nothing. */
    private fun preparePayload(ctx: Context, paths: VmPaths, zipFile: File, zip: ZipFile): PayloadInfo {
        val entry = zip.getEntry(PAYLOAD) ?: throw OtaException("not an OTA package (no $PAYLOAD)")
        var extracted: File? = null
        try {
            val window: Pair<Long, Long> = storedWindow(zipFile) ?: run {
                // a compressed payload.bin is unpacked first
                val f = File.createTempFile("ota-payload-", ".bin", ctx.cacheDir)
                extracted = f
                zip.getInputStream(entry).use { i -> f.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
                0L to f.length()
            }
            val file = PayloadOta.Payload(extracted ?: zipFile, window.first, window.second)
            val props = zip.getEntry(PAYLOAD_PROPERTIES)?.let { e -> zip.getInputStream(e).use { it.readBytes() }.toString(Charsets.UTF_8) }
            val m = try {
                PayloadOta.verifyFile(file, props)
                PayloadOta.readManifest(file)
            } catch (e: PayloadException) { throw OtaException(e.message ?: "the payload cannot be read") }
            if (!m.incremental) throw OtaException("this is a full OTA, not an update on top of a build")
            val parts = m.partitions.filter { PAYLOAD_PARTITION.matches(it.name) }
                .map { PartTarget(it.name, PartitionChoice.mountOf(it.name)) }
                .filter { File(paths.root, it.mount).isDirectory }
            if (parts.isEmpty()) throw OtaException("this OTA updates no partition that this VM has")
            val bad = PayloadOta.unsupported(m, parts.map { it.name })
            if (bad.isNotEmpty())
                throw OtaException("this OTA uses ${bad.joinToString()} operations (patches of compressed files), which this app cannot apply yet")
            val needsBase = parts.filter { m.partition(it.name)!!.needsSource && !hasLayout(paths, it.name) }.map { it.name }
            return PayloadInfo(window.first, window.second, extracted, m, parts, needsBase)
        } catch (t: Throwable) {
            extracted?.delete()
            throw t
        }
    }

    /**
     * Applies an A/B incremental OTA, one partition at a time: the old image of the partition (rebuilt from the layout
     * recorded at import for an ext4 one, or taken from the firmware the person pointed at for the others - EROFS images
     * are not kept) plus the payload make the new image; the files of the VM are then brought in line with it by
     * [payloadSync]. The result goes through the same swap-or-roll-back as every other OTA.
     */
    private fun payloadUpdates(ctx: Context, paths: VmPaths, prep: Prepared, info: PayloadInfo, staging: File,
                               progress: (Msg) -> Unit, notes: MutableList<Msg>): List<BlockSync> {
        val m = info.manifest
        val work = File(staging, "payload").apply { mkdirs() }
        val payload = PayloadOta.Payload(info.extracted ?: prep.zip, info.offset, info.length)
        progress(Msg("Checking the update file", 0))
        val baseFiles: Map<String, File> = if (info.needsBase.isEmpty()) emptyMap() else {
            val uri = prep.base ?: throw OtaException("This update needs the firmware this VM was imported from, to rebuild the old " +
                "${info.needsBase.joinToString()} image${if (info.needsBase.size > 1) "s" else ""}: choose it first.")
            extractBases(ctx, uri, info.needsBase, File(work, "base"), progress)
        }
        val out = ArrayList<BlockSync>()
        for ((i, t) in info.parts.withIndex()) {
            val pu = m.partition(t.name)!!
            progress(Msg("Updating ${t.name} (${i + 1}/${info.parts.size})", 0))
            val need = 2L * pu.newSize + (256L shl 20)
            if (paths.dir.usableSpace < need) throw OtaException("not enough free space: ${need shr 20} MB are needed", R.string.ota_not_enough_free_space_mb_are, need shr 20)
            val newImg = File(work, "${t.name}.new.img")
            var oldImg: File? = null
            var layoutFile: File? = null
            if (pu.needsSource) {
                val given = baseFiles[t.name]
                if (given != null) oldImg = given
                else {
                    val lf = SystemLayout.file(paths.dir, t.name)
                    val lay = try { SystemLayout.load(lf) } catch (e: IOException) {
                        throw OtaException("the layout recorded for ${t.name} cannot be read (${e.message}). Choose the firmware this VM was imported from.")
                    }
                    layoutFile = lf
                    progress(Msg("Rebuilding the stock ${t.name} image", 0))
                    val img = File(work, "${t.name}.old.img")
                    SystemLayout.rebuild(lf, img, { f -> stockBytes(paths, lay.prefix, f) }, progress)
                    oldImg = img
                }
            }
            try {
                try {
                    PayloadOta.apply(payload, m, pu, oldImg, newImg, { done, total ->
                        progress(Msg("Updating ${t.name}: ${if (total > 0) done * 100 / total else 100}%", 0))
                    })
                } catch (e: PayloadException) {
                    throw OtaException(e.message ?: "the payload cannot be applied")
                }
                oldImg?.takeIf { layoutFile != null }?.delete() // the rebuilt image is not needed any more; room for the next steps
                out.add(payloadSync(paths, t, oldImg?.takeIf { it.isFile }, layoutFile, newImg, staging, progress))
            } finally {
                newImg.delete()
                oldImg?.delete()
            }
        }
        val others = m.partitions.map { it.name }.filter { n -> PAYLOAD_PARTITION.matches(n) && info.parts.none { it.name == n } }
        if (others.isNotEmpty()) notes.add(Msg("Partitions this VM does not have were skipped: ${others.joinToString()}", 0))
        notes.add(Msg("The boot, vendor_boot, init_boot, firmware and bootloader partitions of the OTA are not part of a VM and were not updated: " +
            "the VM keeps the kernel and ramdisk it was imported with.", 0))
        return out
    }

    /**
     * The old partition images from the full firmware of the build this VM is at: a payload.bin (also inside an OTA zip),
     * or anything the firmware toolset can open. Only the partitions in [names] are unpacked.
     */
    private fun extractBases(ctx: Context, uri: Uri, names: List<String>, dir: File, progress: (Msg) -> Unit): Map<String, File> {
        dir.mkdirs()
        progress(Msg("Reading the base firmware", 0))
        val want = names.toSet()
        fun <T> withChannel(body: (FileChannel) -> T): T {
            val pfd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw OtaException("cannot open the firmware file")
            // closing the stream closes the descriptor (and only once)
            return android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).channel.use(body)
        }
        val log = java.util.function.Consumer<String> { }
        val only = java.util.function.Predicate<String> { it in want }
        // where a payload starts in the file, if the file is one or a zip holding one
        val window: Pair<Long, Long>? = withChannel { ch ->
            val head = ByteBuffer.allocate(4)
            ch.read(head, 0)
            val h = head.array()
            when {
                h[0] == 'C'.code.toByte() && h[1] == 'r'.code.toByte() && h[2] == 'A'.code.toByte() && h[3] == 'U'.code.toByte() -> 0L to ch.size()
                h[0] == 'P'.code.toByte() && h[1] == 'K'.code.toByte() -> runCatching {
                    org.apache.commons.compress.archivers.zip.ZipFile.builder().setSeekableByteChannel(ch).get().use { z ->
                        val e = z.getEntry(PAYLOAD) ?: return@use null
                        if (e.method != org.apache.commons.compress.archivers.zip.ZipArchiveEntry.STORED) return@use null
                        runCatching { z.getRawInputStream(e).close() }
                        if (e.dataOffset > 0 && e.size > 0) e.dataOffset to e.size else null
                    }
                }.getOrNull()
                else -> null
            }
        }
        val artifacts: List<FirmwareToolset.Artifact> = try {
            if (window != null) withChannel { ch -> FirmwareToolset.extractWindow(ch, window.first, window.second, dir, only, log) }
            else {
                // anything else (a zip with the payload compressed, a fastboot package, images): copied, then opened by the toolset
                File(dir, "unpacked").mkdirs()
                val copy = File(dir, "base.bin")
                ctx.contentResolver.openInputStream(uri)!!.use { i -> copy.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
                try { FirmwareToolset.extract(copy, File(dir, "unpacked"), log) } finally { copy.delete() }
            }
        } catch (e: OtaException) { throw e } catch (e: Exception) {
            throw OtaException("the firmware cannot be read: ${e.message ?: e.javaClass.simpleName}")
        }
        val found = LinkedHashMap<String, File>()
        for (a in artifacts) {
            if (!a.file.isFile) continue
            val stem = a.file.name.substringBeforeLast('.').lowercase().removeSuffix("_a").removeSuffix("_b")
            if (stem in want && stem !in found) found[stem] = a.file else if (a.cleanup) a.file.delete()
        }
        val missing = names.filter { it !in found }
        if (missing.isNotEmpty())
            throw OtaException("the firmware you chose does not contain the ${missing.joinToString()} partition${if (missing.size > 1) "s" else ""} of this VM's build")
        return found
    }

    /** A filesystem image as [payloadSync] reads it: EROFS (current MIUI / HyperOS) or ext4. */
    private class ImgFs(val erofs: ErofsReader?, val ext4: Ext4Reader?) {
        /** [kind]: 1 file, 2 symlink, 3 folder */
        class Item(val path: String, val kind: Int, val perm: Int, val size: Long, val target: String,
                   val node: Ext4Reader.Node?, val enode: ErofsReader.Node?)

        fun walk(visit: (Item) -> Unit) {
            if (erofs != null) erofs.walk { path, n ->
                if (n.type in 1..3) visit(Item(path, n.type, erofs.fileMode(n) and 0xfff, n.size, n.target, null, n))
            } else ext4!!.walk { path, n ->
                val kind = if (n.isDir) 3 else if (n.isLink) 2 else if (n.isFile) 1 else 0
                if (kind != 0) visit(Item(path, kind, n.perm, n.size, if (kind == 2) ext4.linkTarget(n) else "", n, null))
            }
        }

        fun copy(i: Item, out: OutputStream) { if (erofs != null) erofs.copy(i.enode!!, out) else ext4!!.copy(i.node!!, out) }

        fun systemAsRoot(): Boolean =
            if (erofs != null) AbLayout.isSystemAsRoot(erofs.lookup("init")?.type, erofs.lookup("system")?.type,
                erofs.lookup("system/build.prop") != null, erofs.lookup("system/framework") != null)
            else AbLayout.isSystemAsRoot(ext4!!)
    }

    private fun openFs(src: ChannelSource): ImgFs = when {
        ErofsReader.probe(src) -> ImgFs(ErofsReader(src), null)
        Ext4Reader.probe(src) -> ImgFs(null, Ext4Reader(src))
        else -> throw OtaException("the updated partition is neither EROFS nor ext4. Nothing was changed.")
    }

    private class OldFile(val size: Long, val sha1: String)

    /**
     * What the VM's tree has to do to match the new image of a payload partition: the files whose content differs
     * between the old and the new image are written (the VM's own copy of an unchanged file, which the app may have
     * edited, is left alone), new folders and links are made, and what the new image dropped is removed. The old image
     * is described by the recorded layout or, without one, by reading the old image. An ext4 result gets its layout
     * recorded, so that block OTAs and later payloads can use it; any older layout is dropped.
     */
    private fun payloadSync(paths: VmPaths, t: PartTarget, oldImage: File?, oldLayout: File?, newImage: File,
                            staging: File, progress: (Msg) -> Unit): BlockSync {
        val oldFiles = HashMap<String, OldFile>()
        val oldLinks = HashMap<String, String>()
        val oldDirs = HashSet<String>()
        var known = false
        var prefix: String? = null
        if (oldLayout != null) {
            val lay = SystemLayout.load(oldLayout)
            for ((p, f) in lay.files) oldFiles[p] = OldFile(f.size, f.sha1)
            oldLinks.putAll(lay.links); oldDirs.addAll(lay.dirs.keys)
            prefix = lay.prefix; known = true
        } else if (oldImage != null) {
            progress(Msg("Reading the old ${t.name} image", 0))
            FileChannel.open(oldImage.toPath(), StandardOpenOption.READ).use { ch ->
                val fs = openFs(ChannelSource(ch))
                val asRoot = t.name == "system" && fs.systemAsRoot()
                prefix = if (asRoot) "" else "${t.mount}/"
                val discard = object : OutputStream() {
                    override fun write(b: Int) {}
                    override fun write(b: ByteArray, off: Int, len: Int) {}
                }
                var k = 0
                fs.walk { it ->
                    if (asRoot && AbLayout.skipRootEntry(it.path, it.kind == 1, it.kind == 2)) return@walk
                    when (it.kind) {
                        3 -> oldDirs.add(it.path)
                        2 -> oldLinks[it.path] = it.target
                        1 -> {
                            val md = MessageDigest.getInstance("SHA-1")
                            fs.copy(it, DigestOutputStream(discard, md))
                            oldFiles[it.path] = OldFile(it.size, SystemLayout.hex(md.digest()))
                        }
                    }
                    if (++k % 400 == 0) progress(Msg("Reading the old ${t.name} image: ${it.path.substringAfterLast('/')}", 0))
                }
            }
            known = true
        }

        val staged = ArrayList<Staged>()
        val links = ArrayList<Pair<String, String>>()
        val dirs = ArrayList<String>()
        val present = HashSet<String>()
        var patched = 0
        var added = 0
        var n = 0
        val newLayout = File(staging, SystemLayout.nameOf(t.name) + ".new")
        var layoutOk = false
        FileChannel.open(newImage.toPath(), StandardOpenOption.READ).use { ch ->
            val src = ChannelSource(ch)
            val fs = openFs(src)
            val asRoot = prefix?.let { it.isEmpty() } ?: (t.name == "system" && fs.systemAsRoot())
            val pre = prefix ?: if (asRoot) "" else "${t.mount}/"
            val gpre = "/$pre"
            val cap = if (fs.ext4 != null && t.name in SystemLayout.PARTITIONS) SystemLayout.Capture(fs.ext4, src, pre) else null
            var k = 0
            fs.walk { it ->
                if (asRoot && AbLayout.skipRootEntry(it.path, it.kind == 1, it.kind == 2)) return@walk
                present.add(it.path)
                val gp = "$gpre${it.path}"
                when (it.kind) {
                    3 -> {
                        cap?.dir(it.path, it.perm)
                        if (if (known) it.path !in oldDirs else !guestFile(paths, gp).isDirectory) dirs.add(gp)
                    }
                    2 -> {
                        cap?.link(it.path, it.target)
                        if (it.target.isNotEmpty() && (if (known) oldLinks[it.path] != it.target else !exists(guestFile(paths, gp)))) links.add(it.target to gp)
                    }
                    1 -> {
                        val md = MessageDigest.getInstance("SHA-1")
                        val tmp = File(staging, "${t.name}-b${n++}")
                        tmp.outputStream().buffered(1 shl 20).use { o -> fs.copy(it, DigestOutputStream(o, md)) }
                        val digest = md.digest()
                        val hex = SystemLayout.hex(digest)
                        cap?.file(it.path, it.node!!, digest)
                        val prev = oldFiles[it.path]
                        val g = guestFile(paths, gp)
                        val same = if (known) prev != null && prev.size == it.size && prev.sha1 == hex
                            else g.isFile && g.length() == it.size && runCatching { sha1(g.readBytes()) == hex }.getOrDefault(false)
                        if (same) tmp.delete()
                        else {
                            val pk = parkedFile(paths, gp)
                            val dest = if (!exists(g) && pk.isFile) pk else g
                            staged.add(Staged(tmp, dest, it.perm, dest.canExecute()))
                            staged.addAll(sidecarCopies(paths, gp, tmp, it.perm, dest) { File(staging, "${t.name}-b${n++}") })
                            if (prev != null || g.isFile) patched++ else added++
                        }
                    }
                }
                if (++k % 150 == 0) progress(Msg("${t.name}: ${it.path.substringAfterLast('/')}", 0))
            }
            if (cap != null) layoutOk = runCatching { cap.finish(newLayout) }.isSuccess
        }
        val deletes = ArrayList<Pair<String, Boolean>>()
        if (known) {
            val dpre = prefix ?: ""
            for (f in oldFiles.keys) if (f !in present) deletes.add("/$dpre$f" to false)
            for (l in oldLinks.keys) if (l !in present) deletes.add("/$dpre$l" to false)
        }
        val layoutDest = if (t.name in SystemLayout.PARTITIONS) SystemLayout.file(paths.dir, t.name) else null
        return BlockSync(t.name, staged, deletes, links, dirs, if (layoutOk) newLayout else null, layoutDest, patched, added, emptyList())
    }

    fun install(ctx: Context, id: String, prepared: Prepared, progress: (Msg) -> Unit = {}): Result {
        VmStorageLease(ctx.filesDir).use { lease ->
            lease.acquire()
            GuestStorageWriters.requireIdle(ctx)
            return run(ctx, id, prepared, progress)
        }
    }

    /** What a full OTA leaves as the VM has it: its data, the memory card, the device nodes (everything else in the tree is the firmware). */
    private val KEEP_IN_ROOT = setOf("data", "cache", "dev", "proc", "sys", "mnt", "storage", "sdcard", "dhd.owners", "dhd.owners.seeded")

    /** The files of the VM folder that describe the firmware (kept settings flags such as "glmode" are not among them). */
    private fun firmwareFiles(): List<String> =
        listOf("boot.img", "recovery", "props.base", "boot-rootfs.sqfs", StockImage.NAME, SquashLayout.NAME) + SystemLayout.ALL_NAMES

    /**
     * A FULL OTA: nothing in it depends on the build the VM is at, so its updater-script is not run (and the commands it uses do
     * not matter). The package goes through the importer like any firmware (system.new.dat, payload.bin, a system/ folder with
     * boot.img ...: the same unpacking, ramdisk, fixes and analysis), into a scratch machine, and the firmware side of that machine
     * replaces this VM's: every top-level entry of the tree except [KEEP_IN_ROOT], and the firmware files of the VM folder
     * ([firmwareFiles]: boot image, recovery, layouts of the new image, property template). The data, the apps and the memory card stay, so
     * this is an upgrade and not a reset. The old entries are moved aside first and put back if anything fails.
     */
    private fun installFull(ctx: Context, id: String, prep: Prepared, old: GuestImage, paths: VmPaths, progress: (Msg) -> Unit): Result {
        progress(Msg("Importing the OTA", 0))
        val importer = app.aemu.importer.Importer(ctx, { text, _ -> progress(Msg(text, 0)) }) { android.util.Log.i("aemu-ota", it) }
        val fresh = importer.import(Uri.fromFile(prep.zip), prep.zip.name)
        val scratch = VmPaths(ctx, fresh.id)
        val aside = File(paths.dir, "ota-full-old")
        val notes = ArrayList<Msg>()
        val undo = ArrayList<() -> Unit>()
        var done = false
        try {
            ImageStore.wipe(aside)
            if (!aside.mkdirs()) throw OtaException("cannot create a working folder", R.string.ota_cannot_create_a_working_folder)
            progress(Msg("Applying changes", R.string.ota_applying_changes))
            fun swap(from: File, to: File, backup: File) {
                val had = runCatching { Os.lstat(to.path) }.isSuccess
                if (had) { Os.rename(to.path, backup.path); undo.add { runCatching { Os.rename(backup.path, to.path) } } }
                if (runCatching { Os.lstat(from.path) }.isSuccess) {
                    Os.rename(from.path, to.path)
                    undo.add { runCatching { Os.rename(to.path, from.path) } }
                }
            }
            // the tree
            val names = (paths.root.list().orEmpty().toSet() + scratch.root.list().orEmpty().toSet()) - KEEP_IN_ROOT
            val treeAside = File(aside, "root").apply { mkdirs() }
            for (n in names.sorted()) swap(File(scratch.root, n), File(paths.root, n), File(treeAside, n))
            // the firmware files of the VM folder
            val fileAside = File(aside, "files").apply { mkdirs() }
            for (n in firmwareFiles()) swap(File(scratch.dir, n), File(paths.dir, n), File(fileAside, n))
            done = true
        } catch (t: Throwable) {
            if (!done) undo.asReversed().forEach { it() }
            ImageStore.delete(ctx, fresh.id)
            if (t is OtaException) throw t
            throw OtaException(t.message ?: t.javaClass.simpleName)
        }
        // the files are in place
        ImageStore.delete(ctx, fresh.id)
        ImageStore.wipe(aside)
        File(paths.root, ".aemu-personality").delete()
        runCatching {
            val cache = File(paths.root, "data/dalvik-cache")
            if (cache.isDirectory && !runCatching { OsConstants.S_ISLNK(Os.lstat(cache.path).st_mode) }.getOrDefault(false))
                cache.listFiles()?.forEach { ImageStore.wipe(it) }
        }.onFailure { notes.add(Msg("could not clear the dalvik cache: ${it.message}", R.string.ota_could_not_clear_the_dalvik_cache, it.message)) }
        progress(Msg("Updating the VM profile", R.string.ota_updating_the_vm_profile))
        // the profile is the new firmware's; what belongs to this VM (name, settings, history) is kept
        runCatching {
            ImageStore.save(ctx, fresh.copy(
                id = id, name = old.name, sourceName = old.sourceName, settings = old.settings, createdAt = old.createdAt, lastBootMs = old.lastBootMs,
                bootCount = old.bootCount, baseId = old.baseId, sizeBytes = ImageStore.du(paths.dir),
            ))
        }.onFailure { notes.add(Msg("the VM profile could not be refreshed: ${it.message}", R.string.ota_the_vm_profile_could_not_be, it.message)) }
        return Result(prep.fromBuild, prep.toBuild, 0, 0, 0, 0, File(paths.dir, "boot.img").isFile, notes)
    }

    private fun run(ctx: Context, id: String, prep: Prepared, progress: (Msg) -> Unit): Result {
        val old = ImageStore.get(ctx, id) ?: throw OtaException("this VM no longer exists", R.string.ota_this_vm_no_longer_exists)
        val paths = VmPaths(ctx, id)
        checkTree(paths)
        verifyBuild(readBuildProp(paths), prep.meta)
        if (prep.meta.full) return installFull(ctx, id, prep, old, paths, progress)

        val staging = File(paths.dir, "ota-staging")
        ImageStore.wipe(staging)
        if (!staging.mkdirs()) throw OtaException("cannot create a working folder", R.string.ota_cannot_create_a_working_folder)
        val backups = File(staging, "old").apply { mkdirs() }
        val txn = Txn(backups)
        var keepStaging = false
        val notes = ArrayList<Msg>()
        var patched = 0; var already = 0; var added = 0; var removed = 0; var bootUpdated = false
        var usedBlock = false
        try {
            ZipFile(prep.zip).use { zip ->
                progress(Msg("Reading the OTA", R.string.ota_reading_the_ota))
                val payload = prep.payload
                val plan = if (payload != null) EMPTY_PLAN else parsePlan(zip)
                notes += plan.notes

                // ---- everything the script patches must be what it expects
                val needs = ArrayList<Pair<PatchStep, Loc.Need>>()
                val skippedRecovery = ArrayList<String>()
                val bad = ArrayList<String>()
                for ((i, s) in plan.steps.withIndex()) {
                    progress(Msg("Verifying files ${i + 1}/${plan.steps.size}", R.string.ota_verifying_files, i + 1, plan.steps.size))
                    when (val l = locate(paths, s, plan.renames)) {
                        Loc.Done -> already++
                        is Loc.Need -> needs.add(s to l)
                        is Loc.Bad ->
                            // files of the stock recovery: an imported system does not keep them, a VM has no recovery to update
                            if (l.why == "missing" && s.path in RECOVERY_ONLY) skippedRecovery.add(s.path)
                            else bad.add("${s.path} (${l.why})")
                    }
                }
                if (skippedRecovery.isNotEmpty())
                    notes.add(Msg("${skippedRecovery.size} recovery files this VM does not have were skipped (${skippedRecovery.joinToString { it.substringAfterLast('/') }})", R.string.ota_recovery_files_this_vm_does_not, skippedRecovery.size, skippedRecovery.joinToString { it.substringAfterLast('/') }))
                val bootFile = File(paths.dir, "boot.img")
                // block devices are named mmcblk0p9 and the like: then the boot partition is the one whose image this VM keeps
                val bootGuess = if (plan.boot == null && plan.others.isNotEmpty() && bootFile.isFile) {
                    val bytes = bootFile.readBytes()
                    plan.others.firstOrNull { matchBootImage(bytes, it.second.path, it.second.srcSha, it.second.tgtSha) != null }
                } else null
                val bootStep = plan.boot ?: bootGuess?.second
                for ((part, _) in plan.others) if (bootGuess == null || part != bootGuess.first) notes.add(Msg("partition \"$part\" is not part of a VM and was skipped", R.string.ota_partition_is_not_part_of_a_2, part))
                var bootOld: ByteArray? = null
                if (bootStep != null) {
                    if (bootFile.isFile) {
                        val b = bootFile.readBytes()
                        val m = matchBootImage(b, bootStep.path, bootStep.srcSha, bootStep.tgtSha)
                        when {
                            m == null -> bad.add("boot.img (modified: SHA-1 ${sha1(b)}, ${b.size} bytes; the OTA expects ${bootStep.srcSha})")
                            m.isTarget -> already++
                            else -> bootOld = m.image
                        }
                    } else notes.add(Msg("This VM keeps no boot image, so the boot ramdisk was not updated.", R.string.ota_this_vm_keeps_no_boot_image))
                }
                var fullBoot: ByteArray? = null
                if (bootStep == null && plan.bootFull != null) {
                    if (bootFile.isFile) { bootOld = bootFile.readBytes(); fullBoot = readEntry(zip, plan.bootFull) }
                    else notes.add(Msg("This VM keeps no boot image, so the boot ramdisk was not updated.", R.string.ota_this_vm_keeps_no_boot_image))
                }
                if (bad.isNotEmpty()) {
                    throw OtaException("${bad.size} of ${plan.steps.size + (if (bootStep != null) 1 else 0)} files differ from what this OTA " +
                        "was made for, e.g. ${bad.take(4).joinToString(", ")}. Nothing was changed.", R.string.ota_of_files_differ_from_what_this, bad.size, plan.steps.size + (if (bootStep != null) 1 else 0), bad.take(4).joinToString(", "))
                }

                // ---- room for the new files
                val prefixes = plan.extracts.filter { it.dir }.map { it.src.trimEnd('/') + "/" }
                val extractBytes = zip.entries().asSequence().filter { e -> !e.isDirectory && prefixes.any { e.name.startsWith(it) } }.sumOf { it.size.coerceAtLeast(0) }
                val need = needs.sumOf { maxOf(it.first.tgtSize, it.second.src.length()) } + extractBytes + (bootStep?.tgtSize ?: 0L) + (96L shl 20)
                if (paths.dir.usableSpace < need) throw OtaException("not enough free space: ${need shr 20} MB are needed", R.string.ota_not_enough_free_space_mb_are, need shr 20)

                // ---- a block-based OTA: rebuild the stock image, run the transfer list on it, compare the result with the tree
                val blocks = when {
                    payload != null -> payloadUpdates(ctx, paths, prep, payload, staging, progress, notes)
                    plan.blocks.isNotEmpty() -> blockUpdates(paths, zip, plan, staging, progress)
                    else -> emptyList()
                }
                usedBlock = plan.blocks.isNotEmpty() || payload != null

                // ---- patch into the staging folder
                val staged = ArrayList<Staged>()
                for ((i, p) in needs.withIndex()) {
                    val (s, l) = p
                    progress(Msg("Patching ${i + 1}/${needs.size}: ${s.path.substringAfterLast('/')}", R.string.ota_patching, i + 1, needs.size, s.path.substringAfterLast('/')))
                    val out = patch(l.fix.revert(l.src.readBytes()), readEntry(zip, l.entry), s.path, s.tgtSha, s.tgtSize)
                    val f = File(staging, "p$i")
                    f.writeBytes(out)
                    staged.add(Staged(f, l.src, modeFor(plan, s.path), l.src.canExecute()))
                }

                // boot image and the ramdisk files it changes
                var newBoot: Staged? = null
                val ramdisk = ArrayList<() -> Unit>()
                if ((bootStep != null || fullBoot != null) && bootOld != null) {
                    progress(Msg("Patching the boot image", R.string.ota_patching_the_boot_image))
                    val nb = fullBoot ?: patch(bootOld, readEntry(zip, bootStep!!.entry), "boot image", bootStep.tgtSha, bootStep.tgtSize)
                    val f = File(staging, "boot.img")
                    f.writeBytes(nb)
                    newBoot = Staged(f, bootFile, null, false)
                    val oldRd = runCatching { BootPartitionImport.validate(BootImage.ramdisk(bootOld) ?: emptyList()) }.getOrDefault(emptyList())
                    // a kernel-only (GKI) boot image has no ramdisk before or after: only boot.img itself is replaced
                    val keepsNoRamdisk = oldRd.isEmpty() && BootImage.isKernelOnly(nb)
                    val newRd = if (keepsNoRamdisk) emptyList<BootImage.CpioEntry>() else try {
                        BootPartitionImport.validate(BootImage.ramdisk(nb) ?: throw OtaException("the patched boot image has no ramdisk", R.string.ota_the_patched_boot_image_has_no))
                    } catch (e: IllegalArgumentException) { throw OtaException("the patched boot ramdisk was rejected: ${e.message}", R.string.ota_the_patched_boot_ramdisk_was_rejected, e.message) }
                    if (!keepsNoRamdisk && newRd.none { it.name == "init.rc" }) throw OtaException("the patched boot ramdisk has no init.rc", R.string.ota_the_patched_boot_ramdisk_has_no)
                    val oldBy = oldRd.associateBy { it.name.trimEnd('/') }
                    val newBy = newRd.associateBy { it.name.trimEnd('/') }
                    var k = 0
                    for ((name, e) in newBy) {
                        val dest = File(paths.root, name)
                        val o = oldBy[name]
                        when (e.mode and 0xf000) {
                            0x4000 -> ramdisk.add { txn.ensureDir(dest) }
                            0x8000 -> if (o == null || o.mode != e.mode || !o.data.contentEquals(e.data) || !dest.isFile) {
                                val sf = File(staging, "r${k++}")
                                sf.writeBytes(e.data)
                                ramdisk.add { txn.put(sf, dest, e.mode and 0xfff, false) }
                            }
                            0xa000 -> {
                                val target = relTarget("/$name", e.data.toString(Charsets.UTF_8))
                                if (o == null || !o.data.contentEquals(e.data) || runCatching { Os.readlink(dest.path) }.getOrNull() != target)
                                    ramdisk.add { txn.link(target, dest) }
                            }
                        }
                    }
                    // files the new ramdisk dropped, if nobody changed them since the import
                    for ((name, o) in oldBy) {
                        if (name in newBy) continue
                        val dest = File(paths.root, name)
                        when (o.mode and 0xf000) {
                            0x8000 -> if (dest.isFile && runCatching { dest.readBytes().contentEquals(o.data) }.getOrDefault(false)) ramdisk.add { txn.stash(dest) }
                            0xa000 -> if (runCatching { Os.readlink(dest.path) }.getOrNull() != null) ramdisk.add { txn.stash(dest) }
                        }
                    }
                }

                // new files from package_extract_dir / package_extract_file
                val fresh = ArrayList<Staged>()
                var x = 0
                for (ex in plan.extracts) {
                    if (ex.dir) {
                        val prefix = ex.src.trimEnd('/') + "/"
                        for (e in zip.entries()) {
                            if (e.isDirectory || !e.name.startsWith(prefix)) continue
                            val guest = ex.dest.trimEnd('/') + "/" + e.name.removePrefix(prefix)
                            if (guest in RECOVERY_ONLY) continue
                            val sf = File(staging, "x${x++}")
                            zip.getInputStream(e).use { i -> sf.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
                            val dest = guestFile(paths, guest)
                            fresh.add(Staged(sf, dest, modeFor(plan, guest), dest.canExecute()))
                        }
                    } else {
                        val e = zip.getEntry(ex.src) ?: throw OtaException("the OTA zip lacks ${ex.src}", R.string.ota_the_ota_zip_lacks, ex.src)
                        val sf = File(staging, "x${x++}")
                        zip.getInputStream(e).use { i -> sf.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
                        val dest = guestFile(paths, ex.dest)
                        fresh.add(Staged(sf, dest, modeFor(plan, ex.dest), dest.canExecute()))
                    }
                }

                // rename(from, to): patched or extracted files go to the new place at once, other files are moved
                val renamedAway = ArrayList<File>()
                var mv = 0
                for ((from, to) in plan.renames) {
                    val src = guestFile(paths, from)
                    val dst = guestFile(paths, to)
                    val si = staged.indexOfFirst { it.dest == src }
                    val fi = fresh.indexOfFirst { it.dest == src }
                    when {
                        si >= 0 -> { val o = staged[si]; staged[si] = Staged(o.file, dst, modeFor(plan, to) ?: o.mode, o.keepExec); renamedAway.add(src) }
                        fi >= 0 -> { val o = fresh[fi]; fresh[fi] = Staged(o.file, dst, modeFor(plan, to) ?: o.mode, o.keepExec); renamedAway.add(src) }
                        src.isFile -> {
                            val cp = File(staging, "m${mv++}")
                            src.copyTo(cp)
                            fresh.add(Staged(cp, dst, modeFor(plan, to), src.canExecute()))
                            renamedAway.add(src)
                        }
                    }
                }

                // ---- swap in, in the order of the script
                progress(Msg("Applying changes", R.string.ota_applying_changes))
                for ((p, recursive) in plan.deletes + blocks.flatMap { it.deletes }) {
                    val f = guestFile(paths, p)
                    val isDir = f.isDirectory && !runCatching { OsConstants.S_ISLNK(Os.lstat(f.path).st_mode) }.getOrDefault(false)
                    if (exists(f) && (recursive || !isDir)) { txn.stash(f); removed++ }
                    parkedFile(paths, p).let { if (exists(it)) txn.stash(it) }
                }
                for (f in renamedAway) { txn.stash(f) }
                for (s in staged) { txn.put(s.file, s.dest, s.mode, s.keepExec); patched++ }
                if (newBoot != null) { txn.put(newBoot.file, newBoot.dest, null, false); bootUpdated = true }
                for (a in ramdisk) a()
                for (s in fresh) { txn.put(s.file, s.dest, s.mode, s.keepExec); added++ }
                for (block in blocks) {
                    for (d in block.dirs) txn.ensureDir(guestFile(paths, d))
                    for (s in block.staged) txn.put(s.file, s.dest, s.mode, s.keepExec)
                    patched += block.patched
                    added += block.added
                    if (block.kept.isNotEmpty())
                        notes.add(Msg("${block.kept.size} files of ${block.partition} that were changed by the app or by you were left as they are (e.g. ${block.kept.take(3).joinToString(", ")}): the OTA does not change them", R.string.ota_files_that_were_changed_by_the, block.kept.size, block.kept.take(3).joinToString(", ")))
                }
                for ((target, link) in plan.links + blocks.flatMap { it.links }) {
                    val dest = guestFile(paths, link)
                    txn.link(relTarget(link, target), dest)
                    added++
                }
                for (block in blocks) {
                    val l = block.layout; val d = block.layoutDest
                    if (l != null && d != null) txn.put(l, d, null, false) else if (d != null && exists(d)) txn.stash(d)
                }

                // ---- the script's own final check of the result; a mismatch undoes everything
                val wrong = ArrayList<String>()
                for ((i, v) in plan.verifies.withIndex()) {
                    if (i % 8 == 0) progress(Msg("Verifying the result ${i + 1}/${plan.verifies.size}", R.string.ota_verifying_the_result, i + 1, plan.verifies.size))
                    if (!hashesTo(paths, v.path, v.shas)) wrong.add(v.path)
                }
                if (wrong.isNotEmpty())
                    throw OtaException("${wrong.size} of ${plan.verifies.size} files do not have the expected contents after the update, " +
                        "e.g. ${wrong.take(4).joinToString(", ")}. Nothing was changed.", R.string.ota_of_files_do_not_have_the, wrong.size, plan.verifies.size, wrong.take(4).joinToString(", "))
            }
        } catch (t: Throwable) {
            if (txn.rollback() > 0) {
                keepStaging = true
                throw OtaException("${t.message ?: t.javaClass.simpleName}; the changes could not be fully undone, " +
                    "the previous files are kept in ${staging.name} inside the VM folder", R.string.ota_the_changes_could_not_be_fully, t.message ?: t.javaClass.simpleName, staging.name)
            }
            if (t is OtaException) throw t
            throw OtaException(t.message ?: t.javaClass.simpleName)
        } finally {
            txn.relock()
            if (!keepStaging) ImageStore.wipe(staging)
        }

        // ---- the files are in place: caches and the image profile follow the new build
        // a file-based OTA changes the tree: the recorded layout of the old image no longer describes it
        if (!usedBlock) runCatching { SystemLayout.ALL_NAMES.forEach { File(paths.dir, it).delete() }; StockImage.file(paths.dir).delete(); SquashLayout.file(paths.dir).delete() }
        progress(Msg("Updating the VM profile", R.string.ota_updating_the_vm_profile))
        // personalityNoop() runs once per image; the stock libc and binaries need it again
        File(paths.root, ".aemu-personality").delete()
        runCatching {
            val cache = File(paths.root, "data/dalvik-cache")
            if (cache.isDirectory && !runCatching { OsConstants.S_ISLNK(Os.lstat(cache.path).st_mode) }.getOrDefault(false))
                cache.listFiles()?.forEach { ImageStore.wipe(it) }
        }.onFailure { notes.add(Msg("could not clear the dalvik cache: ${it.message}", R.string.ota_could_not_clear_the_dalvik_cache, it.message)) }
        runCatching {
            val profile = Analyzer(ctx, paths, null).analyze(id, old.sourceName)
            ImageStore.save(ctx, profile.copy(
                name = old.name, settings = old.settings, createdAt = old.createdAt, lastBootMs = old.lastBootMs,
                bootCount = old.bootCount, baseId = old.baseId, sizeBytes = ImageStore.du(paths.dir),
            ))
        }.onFailure { notes.add(Msg("the VM profile could not be refreshed: ${it.message}", R.string.ota_the_vm_profile_could_not_be, it.message)) }

        return Result(prep.fromBuild, prep.toBuild, patched, already, added, removed, bootUpdated, notes)
    }
}
