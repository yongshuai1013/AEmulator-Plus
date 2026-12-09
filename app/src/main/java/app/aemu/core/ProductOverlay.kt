/* Added for AEmulator Plus (2026-12-04). GPL-3.0; see LICENSE. */
package app.aemu.core

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Xiaomi (HyperOS / MIUI) keeps part of the "product" partition somewhere else and lets the phone's init lay it over
 * /product when it mounts the partitions:
 *
 *  - `/mi_ext/product`      the region / carrier extras (privapp-permissions-*.xml, rustruntime_cfg_*.xml, overlays and
 *                           priv-apps of the Google / carrier packages, miext_removable_apk_info.xml, cust_features ...);
 *  - `/product/{codename}`  the device's own variant of the same tree (codename = ro.product.device, "dew").
 *
 * The VM has no such mount: it sees /product as imported, so the framework asks for files that are only in the other
 * two places. Seen in a HyperOS 3 (Android 17) log of a Redmi 15C ("dew"): the priv-app allowlist did not hold the
 * permissions of the /product/priv-app packages ("Signature|privileged permissions not in privileged permission
 * allowlist": the privapp-permissions-miext.xml of /mi_ext/product/etc/permissions was never read) and system_server
 * died in a loop, and idmap2 failed on the .apk files of /product/overlay.
 *
 * [apply] merges both sources into the product directory of the tree, in this order (the later one wins):
 *  1. `<product>` as imported,
 *  2. `/mi_ext/product`,
 *  3. `/product/{codename}`.
 * A file that exists in a source replaces the original; everything else is left as it is. Directories are merged, never
 * replaced as a whole. Files are hard-linked when the file system allows it (the AI models of mi_ext are tens of MB)
 * and copied otherwise. It is repeatable: a file that is already the source's (same inode, or same size and time) is
 * skipped, so running it on every boot costs a walk of the sources only.
 */
object ProductOverlay {
    /** Directories every product partition has; a directory of this name is never taken for a device codename. */
    private val RESERVED = setOf(
        "app", "priv-app", "data-app", "etc", "overlay", "framework", "lib", "lib64", "bin", "media", "usr", "fonts",
        "apex", "opcust", "pangu", "prebuilts", "ai", "vendor_overlay", "lost+found", ".aemu-parked",
    )

    /** Properties that name the device, in the order they are tried. */
    private val CODENAME_KEYS = listOf(
        "ro.product.device", "ro.product.vendor.device", "ro.product.odm.device", "ro.product.system.device",
        "ro.build.product", "ro.product.board", "ro.product.name", "ro.product.mod_device",
    )

    private val PROP_FILES = listOf(
        "system/build.prop", "vendor/build.prop", "system/vendor/build.prop", "odm/etc/build.prop", "vendor/odm/etc/build.prop",
        "product/etc/build.prop", "system/product/etc/build.prop", "mi_ext/etc/build.prop", "system_ext/etc/build.prop",
        "system/system_ext/etc/build.prop", "system/etc/prop.default", "vendor/default.prop",
    )

    class Result(
        val product: String,
        val codename: String?,
        val fromMiExt: Int,
        val fromCodename: Int,
        val replaced: Int,
        val failed: Int,
    ) {
        val merged get() = fromMiExt + fromCodename
        fun report(): String = when {
            merged == 0 && failed == 0 -> "product overlay: nothing to merge"
            else -> "product overlay: /$product <- ${fromMiExt} file(s) of /mi_ext/product, ${fromCodename} of /$product/${codename ?: "-"}" +
                " ($replaced replaced an original" + (if (failed > 0) ", $failed failed" else "") + ")"
        }
    }

    /** The product directory of the tree, relative to [root]: "product", or "system/product" in the older layout. */
    fun productDir(root: File): String? {
        val rootReal = runCatching { root.toPath().toRealPath() }.getOrNull() ?: return null
        for (rel in listOf("product", "system/product")) {
            val p = File(root, rel).toPath()
            if (!Files.isDirectory(p)) continue
            // a link that leaves the tree is not ours to write into
            if (!runCatching { p.toRealPath().startsWith(rootReal) }.getOrDefault(false)) continue
            return rel
        }
        return null
    }

    /** The device codename of the tree: the first of the device properties for which `<product>/<name>` is a directory. */
    fun codename(root: File, productRel: String, extra: List<String> = emptyList()): String? {
        val product = File(root, productRel)
        val props = HashMap<String, String>()
        for (rel in PROP_FILES) {
            val f = File(root, rel).takeIf { it.isFile } ?: continue
            runCatching {
                f.useLines(Charsets.UTF_8) { lines ->
                    for (raw in lines) {
                        val ln = raw.trim()
                        if (ln.isEmpty() || ln.startsWith("#") || ln.startsWith("import ")) continue
                        val eq = ln.indexOf('=')
                        if (eq <= 0) continue
                        props.putIfAbsent(ln.substring(0, eq).trim(), ln.substring(eq + 1).trim())
                    }
                }
            }
        }
        val names = extra + CODENAME_KEYS.mapNotNull { props[it] }
        return names.map { it.trim() }
            .filter { it.isNotEmpty() && it !in RESERVED && !it.contains('/') && !it.startsWith(".") }
            .firstOrNull { File(product, it).let { d -> Files.isDirectory(d.toPath(), NOFOLLOW_LINKS) } }
    }

    /**
     * Merges the sources into the product directory of [root] (the guest's "/"). [extraCodenames] are tried before the
     * names found in the build.prop files (for example the device name of the VM settings).
     * Returns null when the tree has no product directory.
     */
    fun apply(root: File, extraCodenames: List<String> = emptyList(), log: (String) -> Unit = {}): Result? {
        val productRel = productDir(root) ?: return null
        val product = File(root, productRel).toPath()
        val rootReal = root.toPath().toRealPath()
        val productReal = product.toRealPath()
        val counters = Counters()

        // 1. /mi_ext/product
        val miExt = File(root, "mi_ext/product").toPath()
        if (Files.isDirectory(miExt, NOFOLLOW_LINKS) && miExt.toRealPath().startsWith(rootReal)) {
            mergeTree(miExt, productReal, rootReal, counters, fromCodename = false, log = log)
        }
        // 2. /product/{codename}: the most specific one, so it goes last
        val code = codename(root, productRel, extraCodenames)
        if (code != null) {
            val src = product.resolve(code)
            mergeTree(src, productReal, rootReal, counters, fromCodename = true, log = log)
        }
        return Result(productRel, code, counters.miExt, counters.codename, counters.replaced, counters.failed)
    }

    private class Counters { var miExt = 0; var codename = 0; var replaced = 0; var failed = 0 }

    private fun mergeTree(src: Path, dstRoot: Path, rootReal: Path, c: Counters, fromCodename: Boolean, log: (String) -> Unit) {
        val srcReal = runCatching { src.toRealPath() }.getOrNull() ?: return
        if (!srcReal.startsWith(rootReal)) return
        Files.walkFileTree(src, emptySet(), Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(d: Path, a: BasicFileAttributes): FileVisitResult {
                if (d.fileName?.toString() == ".aemu-parked") return FileVisitResult.SKIP_SUBTREE
                if (d == src) return FileVisitResult.CONTINUE
                val target = dstRoot.resolve(src.relativize(d).toString())
                return try {
                    ensureDir(target, rootReal)
                    FileVisitResult.CONTINUE
                } catch (e: IOException) {
                    c.failed++
                    log("product overlay: ${src.relativize(d)}: ${e.message}")
                    FileVisitResult.SKIP_SUBTREE
                }
            }

            override fun visitFile(f: Path, a: BasicFileAttributes): FileVisitResult {
                val rel = src.relativize(f).toString()
                val target = dstRoot.resolve(rel)
                try {
                    when (place(f, a, target)) {
                        Placed.SAME -> { if (fromCodename) c.codename++ else c.miExt++ }
                        Placed.NEW -> { if (fromCodename) c.codename++ else c.miExt++ }
                        Placed.REPLACED -> { if (fromCodename) c.codename++ else c.miExt++; c.replaced++ }
                    }
                } catch (e: Exception) {
                    c.failed++
                    if (c.failed <= 8) log("product overlay: $rel: ${e.message}")
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(f: Path, e: IOException): FileVisitResult { c.failed++; return FileVisitResult.CONTINUE }
        })
    }

    /** A directory at [target]: created; a file or a link in the way of a directory is replaced, a link to a directory inside the tree is kept. */
    private fun ensureDir(target: Path, rootReal: Path) {
        if (Files.isDirectory(target, NOFOLLOW_LINKS)) return
        if (Files.isSymbolicLink(target)) {
            val real = runCatching { target.toRealPath() }.getOrNull()
            if (real != null && Files.isDirectory(real) && real.startsWith(rootReal)) return
        }
        if (Files.exists(target, NOFOLLOW_LINKS)) Files.delete(target)
        Files.createDirectories(target)
        target.toFile().let { it.setReadable(true, false); it.setExecutable(true, false) }
    }

    private enum class Placed { NEW, REPLACED, SAME }

    private fun place(f: Path, a: BasicFileAttributes, target: Path): Placed {
        val exists = Files.exists(target, NOFOLLOW_LINKS)
        if (a.isSymbolicLink) {
            val want = Files.readSymbolicLink(f)
            if (exists) {
                if (Files.isSymbolicLink(target) && Files.readSymbolicLink(target) == want) return Placed.SAME
                deleteTarget(target)
            }
            Files.createSymbolicLink(target, want)
            return if (exists) Placed.REPLACED else Placed.NEW
        }
        if (!a.isRegularFile) return Placed.SAME
        if (exists) {
            val ta = Files.readAttributes(target, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (ta.isRegularFile) {
                if (runCatching { Files.isSameFile(f, target) }.getOrDefault(false)) return Placed.SAME
                if (ta.size() == a.size() && ta.lastModifiedTime() == a.lastModifiedTime()) return Placed.SAME
            }
        }
        // write beside the target and rename over it: a file that is being read keeps its inode, a failed copy leaves the original
        val tmp = target.resolveSibling(".aemu-ovl-" + target.fileName)
        Files.deleteIfExists(tmp)
        try {
            try {
                Files.createLink(tmp, f)
            } catch (e: Exception) {
                Files.copy(f, tmp, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS)
            }
            if (exists && Files.isDirectory(target, NOFOLLOW_LINKS)) deleteTarget(target)
            else if (exists && Files.isSymbolicLink(target)) Files.delete(target)
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(tmp)
        }
        return if (exists) Placed.REPLACED else Placed.NEW
    }

    private fun deleteTarget(p: Path) {
        if (Files.isDirectory(p, NOFOLLOW_LINKS)) p.toFile().deleteRecursively() else Files.delete(p)
    }
}
