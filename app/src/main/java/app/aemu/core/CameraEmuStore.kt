/* Added for AEmulator Plus, 2026-12-06: emulated camera manager (map guest cameras to other host cameras, or feed an image / video). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** What a guest camera is fed with. The camera's reported specs (sizes, frame rates, zoom, orientation...) never depend on this. */
enum class CamOrigin {
    /** A camera of the phone: the guest camera's own one (the default) or another one, see [CamRoute.hostLens]. */
    HOST,
    /** A still picture from the manager's media list. */
    IMAGE,
    /** A video from the manager's media list, played in a loop. */
    VIDEO,
    /** Colour bars with a moving marker, nothing to import. */
    PATTERN,
}

/** How a picture that does not have the camera's aspect ratio is placed in the frame. */
enum class CamFit { FILL, FIT }

/**
 * The route of one guest camera.
 * [hostLens] (only for [CamOrigin.HOST]): [OWN] = the host lens the guest camera was built from, else an index into the host lens list
 * ([HostCameraCaps.lenses]: the first rear lens, the first front lens, then the others), so 1 on a phone with one rear and one
 * front camera gives the rear guest camera the front camera's picture.
 * [mediaId] (images and videos): an entry of [CameraEmuState.media].
 * [rotation] turns the picture clockwise as the person sees it (static pictures and videos only: a host camera is already upright),
 * [mirror] flips it left to right as the person sees it.
 */
data class CamRoute(
    val origin: CamOrigin = CamOrigin.HOST,
    val hostLens: Int = OWN,
    val mediaId: String = "",
    val fit: CamFit = CamFit.FILL,
    val rotation: Int = 0,
    val mirror: Boolean = false,
) {
    /** True when the guest camera shows its own host lens untouched: the bridge then behaves exactly as without a manager. */
    val isDefault get() = origin == CamOrigin.HOST && hostLens == OWN && !mirror
    val isStatic get() = origin != CamOrigin.HOST

    companion object { const val OWN = -1 }
}

enum class CamMediaKind { IMAGE, VIDEO }

/** A file the person imported into the manager; [file] is a name inside the VM's media folder. */
data class CamMedia(val id: String, val name: String, val kind: CamMediaKind, val file: String, val bytes: Long)

/** Everything the person configures in the camera manager of one VM. */
class CameraEmuState(
    /** guest camera index to its route; a camera without an entry is on its default route */
    val routes: Map<Int, CamRoute> = emptyMap(),
    val media: List<CamMedia> = emptyList(),
) {
    fun route(camera: Int): CamRoute = routes[camera] ?: CamRoute()
    fun media(id: String): CamMedia? = media.firstOrNull { it.id == id }
    /** True when some guest camera takes its picture from the phone, so the host camera permission is needed. */
    fun usesHostCamera(cameras: Int): Boolean = (0 until cameras).any { route(it).origin == CamOrigin.HOST }
    fun copy(routes: Map<Int, CamRoute> = this.routes, media: List<CamMedia> = this.media) = CameraEmuState(routes, media)
    fun withRoute(camera: Int, route: CamRoute) = copy(routes = if (route == CamRoute()) routes - camera else routes + (camera to route))
}

/** Pure helpers for turning pictures so that they come out upright in the guest. */
object CamGeometry {
    fun mod360(v: Int) = ((v % 360) + 360) % 360
    fun validRotation(v: Int) = v in listOf(0, 90, 180, 270)
}

/**
 * The manager's data: thread-safe, saved to [file] after every change (null = memory only), with change listeners for the UI,
 * a [version] the running streams compare to notice a new route, and a short activity log.
 */
class CameraEmuStore(private val file: File?, val mediaDir: File? = null) {
    private val lock = Any()
    private var state: CameraEmuState = load()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val activity = ArrayDeque<String>()
    @Volatile var version = 0
        private set

    fun state(): CameraEmuState = synchronized(lock) { state }

    fun update(block: (CameraEmuState) -> CameraEmuState) {
        synchronized(lock) { state = sanitize(block(state)); save(); version++ }
        listeners.forEach { runCatching { it() } }
    }

    fun addListener(l: () -> Unit): AutoCloseable { listeners += l; return AutoCloseable { listeners -= l } }

    fun log(line: String) {
        synchronized(lock) { activity.addLast(line); while (activity.size > MAX_LOG) activity.removeFirst() }
        listeners.forEach { runCatching { it() } }
    }

    fun logLines(): List<String> = synchronized(lock) { activity.toList() }
    fun clearLog() { synchronized(lock) { activity.clear() }; listeners.forEach { runCatching { it() } } }

    /** The file of an imported media entry, or null when it is missing. */
    fun mediaFile(m: CamMedia): File? = mediaDir?.let { File(it, m.file) }?.takeIf { it.isFile }

    /** Removes the entry and its file, and puts every camera that used it back on its default route. */
    fun removeMedia(id: String) {
        val m = state().media(id) ?: return
        update { s -> s.copy(media = s.media.filter { it.id != id }, routes = s.routes.filterValues { it.mediaId != id }) }
        mediaDir?.let { runCatching { File(it, m.file).delete() } }
    }

    private fun sanitize(s: CameraEmuState): CameraEmuState {
        val routes = s.routes.filterKeys { it in 0 until CameraSpec.MAX_LENSES }.mapValues { (_, r) ->
            r.copy(rotation = if (CamGeometry.validRotation(r.rotation)) r.rotation else 0, hostLens = r.hostLens.coerceIn(CamRoute.OWN, CameraSpec.MAX_LENSES - 1))
        }
        return CameraEmuState(routes, s.media.take(MAX_MEDIA))
    }

    private fun load(): CameraEmuState {
        val f = file ?: return CameraEmuState()
        return try { if (f.isFile) CameraEmuJson.decode(f.readText()) else CameraEmuState() } catch (_: Exception) { CameraEmuState() }
    }

    private fun save() {
        val f = file ?: return
        try {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(CameraEmuJson.encode(state))
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        } catch (_: Exception) { /* the manager keeps working from memory */ }
    }

    companion object {
        const val MAX_LOG = 200
        const val MAX_MEDIA = 64
        /** the biggest file the manager imports (a video this size already plays for a long time at phone quality) */
        const val MAX_MEDIA_BYTES = 1L shl 30
        fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(12)
        private fun safe(imageId: String) = imageId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.ifEmpty { "default" }
        fun fileFor(filesDir: File, imageId: String) = File(File(filesDir, "cameraemu"), safe(imageId) + ".json")
        fun mediaDirFor(filesDir: File, imageId: String) = File(File(filesDir, "cameraemu"), safe(imageId) + "-media")
        /** Removes the routes and imported media of a VM that is being deleted. */
        fun deleteFiles(filesDir: File, imageId: String) {
            runCatching { mediaDirFor(filesDir, imageId).deleteRecursively() }
            runCatching { fileFor(filesDir, imageId).delete() }
        }
    }
}

/** JSON form of [CameraEmuState]; unknown or broken fields fall back to defaults so an old file never blocks the VM. */
object CameraEmuJson {
    private const val VERSION = 1

    fun encode(s: CameraEmuState): String = JSONObject()
        .put("v", VERSION)
        .put("routes", JSONArray().also { a -> s.routes.toSortedMap().forEach { (i, r) -> a.put(route(i, r)) } })
        .put("media", JSONArray().also { a -> s.media.forEach { a.put(media(it)) } })
        .toString()

    fun decode(text: String): CameraEmuState {
        val o = JSONObject(text)
        val media = ArrayList<CamMedia>()
        o.optJSONArray("media")?.let { a -> for (i in 0 until minOf(a.length(), CameraEmuStore.MAX_MEDIA)) runCatching { media += readMedia(a.getJSONObject(i)) } }
        val routes = LinkedHashMap<Int, CamRoute>()
        o.optJSONArray("routes")?.let { a -> for (i in 0 until a.length()) runCatching {
            val e = a.getJSONObject(i); val cam = e.getInt("camera")
            if (cam in 0 until CameraSpec.MAX_LENSES) routes[cam] = readRoute(e)
        } }
        return CameraEmuState(routes, media)
    }

    private fun route(camera: Int, r: CamRoute) = JSONObject().put("camera", camera).put("origin", r.origin.name).put("hostLens", r.hostLens)
        .put("media", r.mediaId).put("fit", r.fit.name).put("rotation", r.rotation).put("mirror", r.mirror)

    private fun readRoute(o: JSONObject): CamRoute {
        val d = CamRoute()
        return CamRoute(enumOr(o.optString("origin"), d.origin), o.optInt("hostLens", d.hostLens).coerceIn(CamRoute.OWN, CameraSpec.MAX_LENSES - 1),
            o.optString("media", ""), enumOr(o.optString("fit"), d.fit), o.optInt("rotation", 0).let { if (CamGeometry.validRotation(it)) it else 0 }, o.optBoolean("mirror", false))
    }

    private fun media(m: CamMedia) = JSONObject().put("id", m.id).put("name", m.name).put("kind", m.kind.name).put("file", m.file).put("bytes", m.bytes)

    private fun readMedia(o: JSONObject) = CamMedia(o.getString("id"), o.optString("name", ""), enumOr(o.optString("kind"), CamMediaKind.IMAGE),
        o.getString("file").also { require(it.isNotEmpty() && '/' !in it && '\\' !in it && it != "." && it != "..") }, o.optLong("bytes", 0))

    private inline fun <reified E : Enum<E>> enumOr(name: String, fallback: E): E = enumValues<E>().firstOrNull { it.name == name } ?: fallback
}
