/* Added for AEmulator Plus, 2026-12-06: copies a picture or video into the camera manager's media folder. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File

object CameraEmuImport {
    class Failure(message: String) : Exception(message)

    /**
     * Copies the document at [uri] into [store]'s media folder and adds it to the list. Blocking (a video can be large): call it
     * off the main thread. A file that is neither a picture nor a video the phone can read is refused and nothing is left behind.
     */
    fun import(ctx: Context, store: CameraEmuStore, uri: Uri): Result<CamMedia> = runCatching {
        val dir = store.mediaDir ?: throw Failure("no folder")
        if (store.state().media.size >= CameraEmuStore.MAX_MEDIA) throw Failure("too many files")
        val resolver = ctx.contentResolver
        var name = ""; var declared = -1L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it).orEmpty() }
                c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { declared = c.getLong(it) }
            }
        }
        if (name.isEmpty()) name = uri.lastPathSegment?.substringAfterLast('/').orEmpty().ifEmpty { "file" }
        val kind = kindOf(resolver.getType(uri), name) ?: throw Failure("not a picture or a video")
        if (declared > CameraEmuStore.MAX_MEDIA_BYTES) throw Failure("the file is too big")
        dir.mkdirs()
        val id = CameraEmuStore.newId()
        val out = File(dir, id + "." + extensionOf(name, kind))
        try {
            var total = 0L
            (resolver.openInputStream(uri) ?: throw Failure("cannot read the file")).use { input ->
                out.outputStream().use { o ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        total += n
                        if (total > CameraEmuStore.MAX_MEDIA_BYTES) throw Failure("the file is too big")
                        o.write(buf, 0, n)
                    }
                }
            }
            if (total == 0L) throw Failure("the file is empty")
            if (!readable(out, kind)) throw Failure(if (kind == CamMediaKind.IMAGE) "not a picture this phone can read" else "not a video this phone can play")
            val media = CamMedia(id, name.take(80), kind, out.name, total)
            store.update { it.copy(media = it.media + media) }
            media
        } catch (e: Throwable) { runCatching { out.delete() }; throw e }
    }

    fun kindOf(mime: String?, name: String): CamMediaKind? = when {
        mime?.startsWith("image/") == true -> CamMediaKind.IMAGE
        mime?.startsWith("video/") == true -> CamMediaKind.VIDEO
        else -> when (name.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif" -> CamMediaKind.IMAGE
            "mp4", "m4v", "mov", "3gp", "mkv", "webm" -> CamMediaKind.VIDEO
            else -> null
        }
    }

    fun extensionOf(name: String, kind: CamMediaKind): String {
        val e = name.substringAfterLast('.', "").lowercase()
        return if (e.isNotEmpty() && e.length <= 5 && e.all { it.isLetterOrDigit() }) e else if (kind == CamMediaKind.IMAGE) "img" else "vid"
    }

    private fun readable(f: File, kind: CamMediaKind): Boolean = when (kind) {
        CamMediaKind.IMAGE -> BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeFile(f.path, it) }.let { it.outWidth > 0 && it.outHeight > 0 }
        CamMediaKind.VIDEO -> {
            val ex = MediaExtractor()
            try {
                ex.setDataSource(f.path)
                (0 until ex.trackCount).any { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            } catch (_: Exception) { false } finally { runCatching { ex.release() } }
        }
    }
}
