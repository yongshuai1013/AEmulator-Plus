/* Added for AEmulator Plus (2026-12-04). GPL-3.0; see LICENSE. */
package app.aemu.core

import java.io.File

/**
 * Diagnostics: every privileged-permission allowlist of the tree (the files with a privapp-permissions element) and
 * the packages each one names, so a log shows which partition's file covers which app, and which priv-apps of
 * product, system_ext and system have no entry anywhere ("not in privileged permission allowlist" kills system_server).
 */
internal object PrivappCoverage {
    private val DIRS = listOf(
        "product/etc/permissions", "system/product/etc/permissions", "system_ext/etc/permissions", "system/system_ext/etc/permissions",
        "system/etc/permissions", "vendor/etc/permissions", "odm/etc/permissions", "mi_ext/product/etc/permissions",
        "mi_ext/system/etc/permissions", "mi_ext/system_ext/etc/permissions", "product/pangu/system/etc/permissions",
    )
    private val PKG = Regex("""<privapp-permissions\s+package="([^"]+)"[^>]*>(.*?)</privapp-permissions>""", RegexOption.DOT_MATCHES_ALL)
    private val PERM = Regex("""<(?:permission|deny-permission)\s+name="([^"]+)"""")
    private val APP_DIRS = listOf("product/priv-app", "system_ext/priv-app", "system/priv-app", "mi_ext/product/priv-app")

    fun report(root: File): String = StringBuilder().apply {
        val covered = HashSet<String>()
        val files = ArrayList<File>()
        for (d in DIRS) File(root, d).listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".xml") }.sortedBy { it.name }.forEach { files += it }
        val apexes = File(root, "apex").listFiles().orEmpty().sortedBy { it.name }
        for (a in apexes) File(a, "etc/permissions").listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".xml") }.sortedBy { it.name }.forEach { files += it }
        for (f in files) {
            val xml = runCatching { f.readText() }.getOrNull() ?: continue
            if (!xml.contains("<privapp-permissions")) continue
            val entries = PKG.findAll(xml).map { it.groupValues[1] to PERM.findAll(it.groupValues[2]).count() }.toList()
            appendLine("== ${f.relativeTo(root).path} (${f.length()} bytes, ${entries.size} package(s))")
            if (entries.isNotEmpty()) appendLine("  " + entries.joinToString(", ") { "${it.first}:${it.second}" })
            entries.forEach { covered += it.first }
        }
        appendLine("-- priv-app directories without an allowlist entry in any file above (package name taken from the directory name; approximate) --")
        for (d in APP_DIRS) {
            val missing = File(root, d).listFiles().orEmpty().filter { it.isDirectory }.map { it.name }.sorted()
                .filter { n -> covered.none { c -> c.endsWith(n, true) || n.contains(c.substringAfterLast('.'), true) } }
            appendLine("$d: ${missing.size} of ${File(root, d).listFiles().orEmpty().count { it.isDirectory }}" + (if (missing.isEmpty()) "" else " - " + missing.joinToString(", ")))
        }
    }.toString()
}
