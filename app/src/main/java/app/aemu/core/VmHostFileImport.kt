package app.aemu.core

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import app.aemu.R
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.FileVisitResult
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/** Copies picked host documents (and, from the built-in browser, whole folders) into the guest's conventional temporary-file directory. */
internal object VmHostFileImport {
    private val idPattern = Regex("[a-z0-9]{6}")

    fun install(ctx: Context, id: String, uris: List<Uri>, progress: (String) -> Unit = {}): Int {
        require(uris.isNotEmpty()) { "No files selected" }
        require(idPattern.matches(id)) { "Invalid VM" }
        return VmStorageLease(ctx.filesDir).use { lease ->
            lease.acquire()
            GuestStorageWriters.requireIdle(ctx)
            val paths = VmPaths(ctx, id)
            val old = ImageStore.get(ctx, id) ?: localizedError("VM no longer exists", R.string.err_vm_no_longer_exists)
            require(!Files.isSymbolicLink(paths.dir.toPath()) && paths.dir.isDirectory) { "Unsafe VM directory" }
            require(!Files.isSymbolicLink(paths.root.toPath()) && paths.root.isDirectory) { "Unsafe VM root" }

            // /data/local/tmp is present on essentially all supported Android guests and is writable for file transfers.
            var parent = paths.root
            for (part in listOf("data", "local", "tmp")) {
                parent = File(parent, part)
                require(!Files.isSymbolicLink(parent.toPath())) { "Unsafe guest directory" }
                if (!parent.exists()) check(parent.mkdir()) { "Cannot create guest directory" }
                require(parent.isDirectory && parent.canonicalFile.toPath().startsWith(paths.root.canonicalFile.toPath())) {
                    "Unsafe guest directory"
                }
            }

            val created = mutableListOf<File>()
            var files = 0
            try {
                for (uri in uris) {
                    val name = displayName(ctx, uri)
                    require(VmFileName.valid(name)) { "Invalid file name: $name" }
                    progress(name)
                    val dest = unique(parent, name)
                    if (isFolder(uri)) {
                        files += importFolder(File(uri.path!!), dest, progress)
                        created += dest
                        continue
                    }
                    val tempPath = Files.createTempFile(parent.toPath(), ".aemu-import-", ".tmp")
                    val temp = tempPath.toFile()
                    try {
                        val input = ctx.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open $name")
                        input.use { source -> temp.outputStream().use { output -> source.copyTo(output, 65536) } }
                        Os.chmod(temp.path, 0x1a4) // guest-readable regular file, mode 0644
                        try {
                            Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
                        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                            Files.move(temp.toPath(), dest.toPath())
                        }
                        created += dest
                        files++
                    } finally {
                        Files.deleteIfExists(temp.toPath())
                    }
                }
                ImageStore.save(ctx, old.copy(sizeBytes = ImageStore.du(paths.dir)))
                files
            } catch (t: Throwable) {
                created.asReversed().forEach { runCatching { deleteTree(it) } }
                throw t
            }
        }
    }

    /** A picked item that is a folder (only the built-in browser hands those out, as file: URIs). */
    internal fun isFolder(uri: Uri): Boolean = uri.scheme == "file" && uri.path?.let { File(it).isDirectory } == true

    /**
     * Copies the folder [src] to [dest] (a name that does not exist yet) with everything in it: files as mode 0644, folders as 0755.
     * It is built under a temporary name first and moved into place when complete, so a failure leaves nothing half-copied.
     * Links and special files are skipped, never followed. Returns the number of files copied.
     */
    internal fun importFolder(src: File, dest: File, progress: (String) -> Unit): Int {
        val parent = dest.parentFile ?: throw IOException("No destination folder")
        val temp = Files.createTempDirectory(parent.toPath(), ".aemu-import-")
        try {
            val count = copyTree(src, temp.toFile(), progress, 0)
            Os.chmod(temp.toString(), 0x1ed)
            try {
                Files.move(temp, dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp, dest.toPath())
            }
            return count
        } finally {
            deleteTree(temp.toFile())   // nothing left to remove once it has been moved
        }
    }

    private fun copyTree(src: File, into: File, progress: (String) -> Unit, depth: Int): Int {
        if (depth > 64) throw IOException("Folder is nested too deeply")
        val kids = src.listFiles() ?: throw IOException("Cannot read ${src.name}")
        var files = 0
        for (k in kids.sortedBy { it.name }) {
            val attrs = Files.readAttributes(k.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            val out = File(into, k.name)
            when {
                attrs.isDirectory -> {
                    Files.createDirectory(out.toPath())
                    files += copyTree(k, out, progress, depth + 1)
                    Os.chmod(out.path, 0x1ed)
                }
                attrs.isRegularFile -> {
                    progress(k.name)
                    k.inputStream().use { i -> out.outputStream().use { o -> i.copyTo(o, 65536) } }
                    Os.chmod(out.path, 0x1a4)
                    files++
                }
                else -> {}   // symbolic links and device files are not copied
            }
        }
        return files
    }

    /** Removes a file or a whole folder, never following links; nothing happens when it is not there. */
    internal fun deleteTree(root: File) {
        if (!Files.exists(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(root.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(p: Path, a: BasicFileAttributes): FileVisitResult { Files.delete(p); return FileVisitResult.CONTINUE }
            override fun postVisitDirectory(p: Path, e: IOException?): FileVisitResult {
                if (e != null) throw e
                Files.delete(p); return FileVisitResult.CONTINUE
            }
        })
    }

    /** The name of a picked host file (file: URIs and the system picker's content: URIs alike). */
    internal fun displayName(ctx: Context, uri: Uri): String {
        if (uri.scheme == "file") uri.path?.let { return File(it).name }
        return runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: throw IOException("Cannot determine the picked file name")
    }

    private fun unique(dir: File, name: String): File {
        val first = File(dir, name)
        if (!Files.exists(first.toPath(), LinkOption.NOFOLLOW_LINKS)) return first
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var index = 2
        while (true) {
            val candidate = File(dir, "$base ($index)$ext")
            if (!Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) return candidate
            index++
        }
    }
}

private object VmFileName {
    fun valid(name: String): Boolean = name.isNotEmpty() && name != "." && name != ".." &&
        '/' !in name && '\\' !in name && '\u0000' !in name && name.toByteArray(Charsets.UTF_8).size <= 255
}
