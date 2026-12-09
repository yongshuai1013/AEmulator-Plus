/* Added for AEmulator Plus (2026-12-06): emulated GPS map picker. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import app.aemu.core.GpsGeo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The offline base map: country outlines from Natural Earth (public domain), assets/gps/world.bin, made by
 * tools/gen-world-map.py. Always there, so the map picker works without a network; street detail comes from the tile layer.
 */
object WorldMap {
    /** one closed ring per entry, as Web Mercator x,y (0..1) pairs, with its bounding box for culling */
    class Ring(val xy: FloatArray, val minX: Float, val minY: Float, val maxX: Float, val maxY: Float)

    @Volatile private var rings: List<Ring>? = null

    fun load(ctx: Context): List<Ring> {
        rings?.let { return it }
        val list = ArrayList<Ring>()
        runCatching {
            val bytes = ctx.assets.open("gps/world.bin").use { it.readBytes() }
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (b.getInt() != 0x31574541) return@runCatching        // "AEW1"
            val n = b.getInt()
            repeat(n) {
                val pts = b.getShort().toInt() and 0xffff
                val xy = FloatArray(pts * 2)
                var minX = 1f; var minY = 1f; var maxX = 0f; var maxY = 0f
                for (i in 0 until pts) {
                    val lon = b.getShort() / 100.0
                    val lat = b.getShort() / 100.0
                    val x = GpsGeo.mercX(lon).toFloat()
                    val y = GpsGeo.mercY(lat).toFloat()
                    xy[i * 2] = x; xy[i * 2 + 1] = y
                    minX = min(minX, x); maxX = max(maxX, x); minY = min(minY, y); maxY = max(maxY, y)
                }
                list += Ring(xy, minX, minY, maxX, maxY)
            }
        }
        rings = list
        return list
    }
}

/**
 * Slippy-map tiles from OpenStreetMap (https://tile.openstreetmap.org/z/x/y.png, (c) OpenStreetMap contributors), cached on disk so
 * what was seen once shows offline. Follows the tile usage policy: an identifying User-Agent, at most two connections, no bulk
 * download, a week of caching. Failures are silent: the offline outline stays underneath.
 */
class TileCache(private val ctx: Context) {
    private val dir = File(ctx.cacheDir, "gps-tiles")
    private val pool = Executors.newFixedThreadPool(2) { r -> Thread(r, "gps-tiles").apply { isDaemon = true } }
    private val memory = object : LinkedHashMap<Long, ImageBitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Long, ImageBitmap>?) = size > 96
    }
    private val failed = HashMap<Long, Long>()
    private val userAgent: String = runCatching {
        "AEmulatorPlus/" + ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName + " (Android emulator GPS picker; +https://github.com/somerandomusernam2/AEmulator-Plus)"
    }.getOrDefault("AEmulatorPlus (Android emulator GPS picker)")

    private fun key(z: Int, x: Int, y: Int) = (z.toLong() shl 56) or (x.toLong() shl 28) or y.toLong()

    @Synchronized fun peek(z: Int, x: Int, y: Int): ImageBitmap? = memory[key(z, x, y)]

    /** The tile, from memory, from disk or from the network (in that order); null when it cannot be had. */
    suspend fun get(z: Int, x: Int, y: Int, online: Boolean): ImageBitmap? {
        peek(z, x, y)?.let { return it }
        val k = key(z, x, y)
        synchronized(this) { failed[k]?.let { if (System.currentTimeMillis() - it < 30_000) return null } }
        return withContext(Dispatchers.IO) {
            val f = File(dir, "$z/$x/$y.png")
            var bytes: ByteArray? = if (f.isFile) runCatching { f.readBytes() }.getOrNull() else null
            val stale = f.isFile && System.currentTimeMillis() - f.lastModified() > WEEK_MS
            if (online && (bytes == null || stale)) {
                val fetched = runCatching { pool.submit(java.util.concurrent.Callable { download(z, x, y) }).get() }.getOrNull()
                if (fetched != null) {
                    bytes = fetched
                    runCatching { f.parentFile?.mkdirs(); f.writeBytes(fetched) }
                }
            }
            val bmp = bytes?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }.getOrNull() }
            synchronized(this@TileCache) { if (bmp != null) memory[k] = bmp else failed[k] = System.currentTimeMillis() }
            bmp
        }
    }

    private fun download(z: Int, x: Int, y: Int): ByteArray? {
        val c = URL("https://tile.openstreetmap.org/$z/$x/$y.png").openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 8000; c.readTimeout = 8000
            c.setRequestProperty("User-Agent", userAgent)
            if (c.responseCode != 200) null else c.inputStream.use { it.readBytes() }
        } catch (_: Exception) { null } finally { c.disconnect() }
    }

    /** Forgets what failed (the network came back) so the next frame asks again. */
    @Synchronized fun retry() { failed.clear() }

    companion object { private const val WEEK_MS = 7L * 24 * 3600 * 1000 }
}

/** What the map shows: the middle of the view and the zoom (the OpenStreetMap zoom: the world is 2^zoom tiles wide), shared with the dialog's buttons. */
class GpsMapState(lat: Double, lon: Double, zoom: Float) {
    var centerX by mutableStateOf(GpsGeo.mercX(lon))
    var centerY by mutableStateOf(GpsGeo.mercY(lat))
    var zoom by mutableStateOf(zoom)

    fun centerOn(lat: Double, lon: Double, z: Float? = null) {
        centerX = GpsGeo.mercX(lon); centerY = GpsGeo.mercY(lat)
        if (z != null) zoom = z.coerceIn(MIN_ZOOM, MAX_ZOOM)
    }

    companion object { const val MIN_ZOOM = 1f; const val MAX_ZOOM = 19f }
}

/**
 * The map picker: drag to pan, pinch or double-tap to zoom, tap to choose a point ([onPick]). [marker] is where the guest is now,
 * [pick] the point just chosen (both drawn as pins). Offline outlines first, tiles on top as they arrive.
 */
@Composable
fun GpsMapView(
    state: GpsMapState,
    marker: Pair<Double, Double>?,
    pick: Pair<Double, Double>?,
    online: Boolean,
    onPick: (Double, Double) -> Unit,
    modifier: Modifier = Modifier,
    land: Color = Color(0xFFE8E4D8),
    sea: Color = Color(0xFFAAD3DF),
    line: Color = Color(0xFF9A9A8A),
) {
    val ctx = LocalContext.current
    val density = ctx.resources.displayMetrics.density
    val tiles = remember { TileCache(ctx) }
    val rings = remember { WorldMap.load(ctx) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    var arrivals by remember { mutableIntStateOf(0) }       // a tile arrived: draw again
    val tilePx = 256f * density

    fun worldPx(z: Float) = tilePx * 2.0.pow(z.toDouble()).toFloat()

    // tiles wanted by the current view
    val z = floor(state.zoom + 0.0001f).toInt().coerceIn(1, 19)
    val scale = 2.0.pow((state.zoom - z).toDouble()).toFloat()    // 1..2: the picture's stretch
    val tileN = 1 shl z
    val tileScreen = tilePx * scale
    val x0 = state.centerX * tileN - viewSize.width / 2f / tileScreen
    val x1 = state.centerX * tileN + viewSize.width / 2f / tileScreen
    val y0 = state.centerY * tileN - viewSize.height / 2f / tileScreen
    val y1 = state.centerY * tileN + viewSize.height / 2f / tileScreen
    val wanted = ArrayList<Triple<Int, Int, Int>>()
    if (viewSize.width > 0) for (ty in floor(y0).toInt().coerceAtLeast(0)..floor(y1).toInt().coerceAtMost(tileN - 1))
        for (tx in floor(x0).toInt()..floor(x1).toInt()) wanted += Triple(z, ((tx % tileN) + tileN) % tileN, ty)

    LaunchedEffect(wanted.joinToString(), online) {
        coroutineScope {
            wanted.filter { (tz, tx, ty) -> tiles.peek(tz, tx, ty) == null }
                .map { (tz, tx, ty) -> async { val got = tiles.get(tz, tx, ty, online) != null; if (got) arrivals += 1 } }.awaitAll()
        }
    }

    Box(modifier.fillMaxSize()) {
        Canvas(
            Modifier.fillMaxSize().onSizeChanged { viewSize = it }
                .pointerInput(Unit) {
                    detectTransformGestures { centroid, pan, zoomChange, _ ->
                        val w = viewSize.width; val h = viewSize.height
                        if (w == 0) return@detectTransformGestures
                        // keep the point under the fingers where it is while zooming
                        val before = worldPx(state.zoom)
                        val wx = state.centerX + (centroid.x - w / 2f) / before
                        val wy = state.centerY + (centroid.y - h / 2f) / before
                        val nz = (state.zoom + kotlin.math.log2(zoomChange.toDouble()).toFloat()).coerceIn(GpsMapState.MIN_ZOOM, GpsMapState.MAX_ZOOM)
                        val after = worldPx(nz)
                        state.zoom = nz
                        state.centerX = wx - (centroid.x - w / 2f) / after - pan.x / after
                        state.centerY = (wy - (centroid.y - h / 2f) / after - pan.y / after).coerceIn(0.0, 1.0)
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onDoubleTap = { state.zoom = (state.zoom + 1f).coerceAtMost(GpsMapState.MAX_ZOOM) },
                        onTap = { at ->
                            val wp = worldPx(state.zoom)
                            val x = state.centerX + (at.x - size.width / 2f) / wp
                            val y = state.centerY + (at.y - size.height / 2f) / wp
                            if (y in 0.0..1.0) onPick(GpsGeo.latOfY(y), GpsGeo.normalizeLon(GpsGeo.lonOfX(x)))
                        },
                    )
                },
        ) {
            arrivals.let { }   // read: a new tile redraws
            drawRect(sea)
            val wp = worldPx(state.zoom)
            val ox = this.size.width / 2f - state.centerX.toFloat() * wp     // screen x of world x = 0
            val oy = this.size.height / 2f - state.centerY.toFloat() * wp
            drawOutlines(rings, wp, ox, oy, land, line)
            // tiles
            for ((tz, tx, ty) in wanted) {
                val bmp = tiles.peek(tz, tx, ty) ?: continue
                val per = wp / tileN
                // the tile may appear in several world copies; draw it where it is visible
                var copy = -1
                while (copy <= 1) {
                    val sx = ox + (tx + copy * tileN) * per
                    if (sx < this.size.width && sx + per > 0) drawImage(bmp, dstOffset = IntOffset(sx.toInt(), (oy + ty * per).toInt()),
                        dstSize = IntSize(kotlin.math.ceil(per).toInt() + 1, kotlin.math.ceil(per).toInt() + 1))
                    copy++
                }
            }
            for (copy in -1..1) {
                marker?.let { drawPin(it, wp, ox + copy * wp, oy, Color(0xFF1E88E5), false) }
                pick?.let { drawPin(it, wp, ox + copy * wp, oy, Color(0xFFE53935), true) }
            }
        }
    }
}

private fun DrawScope.drawOutlines(rings: List<WorldMap.Ring>, wp: Float, ox: Float, oy: Float, land: Color, line: Color) {
    val w = size.width; val h = size.height
    val path = Path().apply { fillType = PathFillType.EvenOdd }
    for (copy in -1..1) {
        val cx = ox + copy * wp
        for (r in rings) {
            if (cx + r.maxX * wp < 0 || cx + r.minX * wp > w || oy + r.maxY * wp < 0 || oy + r.minY * wp > h) continue
            val p = r.xy
            path.moveTo(cx + p[0] * wp, oy + p[1] * wp)
            var i = 2
            while (i < p.size) { path.lineTo(cx + p[i] * wp, oy + p[i + 1] * wp); i += 2 }
            path.close()
        }
    }
    drawPath(path, land)
    drawPath(path, line, style = Stroke(width = 1f))
}

private fun DrawScope.drawPin(at: Pair<Double, Double>, wp: Float, ox: Float, oy: Float, color: Color, big: Boolean) {
    val x = ox + GpsGeo.mercX(at.second).toFloat() * wp
    val y = oy + GpsGeo.mercY(at.first).toFloat() * wp
    if (x < -40 || x > size.width + 40 || y < -80 || y > size.height + 40) return
    val r = if (big) 11f else 8f
    val d = this.density
    drawCircle(Color.White, (r + 3) * d, Offset(x, y))
    drawCircle(color, r * d, Offset(x, y))
    drawCircle(Color.White, (r / 3) * d, Offset(x, y))
}
