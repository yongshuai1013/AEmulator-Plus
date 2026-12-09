/* Added for AEmulator Plus, 2026-12-06: frames for the emulated camera manager. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/** A planar YUV 4:2:0 picture (full-range BT.601): [y] is w x h, [u] and [v] are (w/2) x (h/2); w and h are even. */
class YuvPicture(val w: Int, val h: Int, val y: ByteArray, val u: ByteArray, val v: ByteArray) {
    init { require(w >= 2 && h >= 2 && w % 2 == 0 && h % 2 == 0 && y.size == w * h && u.size == w * h / 4 && v.size == w * h / 4) }
    fun copy() = YuvPicture(w, h, y.copyOf(), u.copyOf(), v.copyOf())
}

/** A plane of a camera or decoder image: [buffer] read at row * [rowStride] + column * [pixelStride]. */
class YuvPlane(val buffer: ByteBuffer, val rowStride: Int, val pixelStride: Int)

object CamFrames {
    /** The 4:2:0 picture inside an NV21 array (Y plane, then V and U interleaved). */
    fun fromNv21(nv21: ByteArray, w: Int, h: Int): YuvPicture {
        val n = w * h
        val u = ByteArray(n / 4); val v = ByteArray(n / 4)
        for (i in 0 until n / 4) { v[i] = nv21[n + i * 2]; u[i] = nv21[n + i * 2 + 1] }
        return YuvPicture(w, h, nv21.copyOf(n), u, v)
    }

    /** ARGB pixels (as Bitmap.getPixels gives them) to YUV; an odd last row or column is dropped. */
    fun fromArgb(px: IntArray, width: Int, height: Int): YuvPicture {
        val w = width and -2; val h = height and -2
        val y = ByteArray(w * h); val u = ByteArray(w * h / 4); val v = ByteArray(w * h / 4)
        for (row in 0 until h) for (col in 0 until w) {
            val p = px[row * width + col]
            val r = (p shr 16) and 255; val g = (p shr 8) and 255; val b = p and 255
            y[row * w + col] = clamp((77 * r + 150 * g + 29 * b + 128) shr 8).toByte()
        }
        for (row in 0 until h / 2) for (col in 0 until w / 2) {
            var r = 0; var g = 0; var b = 0
            for (dy in 0..1) for (dx in 0..1) {
                val p = px[(row * 2 + dy) * width + col * 2 + dx]
                r += (p shr 16) and 255; g += (p shr 8) and 255; b += p and 255
            }
            r = (r + 2) shr 2; g = (g + 2) shr 2; b = (b + 2) shr 2
            val i = row * (w / 2) + col
            u[i] = clamp(((-43 * r - 85 * g + 128 * b + 128) shr 8) + 128).toByte()
            v[i] = clamp(((128 * r - 107 * g - 21 * b + 128) shr 8) + 128).toByte()
        }
        return YuvPicture(w, h, y, u, v)
    }

    /** The crop rectangle of a YUV_420_888 style image (any row and pixel stride) as a packed picture. */
    fun fromPlanes(planes: List<YuvPlane>, cropLeft: Int, cropTop: Int, cropWidth: Int, cropHeight: Int): YuvPicture {
        require(planes.size == 3)
        val left = cropLeft and -2; val top = cropTop and -2
        val w = (cropWidth - (cropLeft - left)) and -2; val h = (cropHeight - (cropTop - top)) and -2
        val y = ByteArray(w * h); val u = ByteArray(w * h / 4); val v = ByteArray(w * h / 4)
        val yp = planes[0]; val y0 = yp.buffer.position()
        for (row in 0 until h) {
            val base = y0 + (top + row) * yp.rowStride + left * yp.pixelStride
            if (yp.pixelStride == 1) { val b = yp.buffer.duplicate(); b.position(base); b.get(y, row * w, w) }
            else for (col in 0 until w) y[row * w + col] = yp.buffer.get(base + col * yp.pixelStride)
        }
        for ((plane, out) in listOf(planes[1] to u, planes[2] to v)) {
            val p0 = plane.buffer.position()
            for (row in 0 until h / 2) for (col in 0 until w / 2) {
                out[row * (w / 2) + col] = plane.buffer.get(p0 + (top / 2 + row) * plane.rowStride + (left / 2 + col) * plane.pixelStride)
            }
        }
        return YuvPicture(w, h, y, u, v)
    }

    /** True when [render] would give [src] back unchanged for a frame of [outW] x [outH]. */
    fun isIdentity(src: YuvPicture, outW: Int, outH: Int, rotation: Int, mirror: Boolean, sensor: Int) =
        !mirror && src.w == outW && src.h == outH && CamGeometry.mod360(rotation + 360 - sensor) == 0

    /**
     * Makes an [outW] x [outH] NV21 frame from [src], the way a sensor mounted at [sensor] degrees would deliver it:
     * [src] is first turned clockwise by [rotation] (so it is upright, as the person sees it), flipped left to right if [mirror],
     * then turned clockwise by 360 - [sensor] (the guest turns the frame back by [sensor] when it shows it), and scaled into the frame
     * ([CamFit.FILL] crops the overflow, [CamFit.FIT] leaves black bars).
     */
    fun render(src: YuvPicture, outW: Int, outH: Int, rotation: Int, mirror: Boolean, sensor: Int, fit: CamFit): ByteArray {
        require(outW >= 2 && outH >= 2 && outW % 2 == 0 && outH % 2 == 0)
        val rot = CamGeometry.mod360(rotation); val k = CamGeometry.mod360(360 - sensor)
        require(rot % 90 == 0 && k % 90 == 0)
        val sw = src.w.toDouble(); val sh = src.h.toDouble()
        val uw = if (rot % 180 == 0) sw else sh; val uh = if (rot % 180 == 0) sh else sw
        val vw = if (k % 180 == 0) uw else uh; val vh = if (k % 180 == 0) uh else uw
        val scale = if (fit == CamFit.FILL) max(outW / vw, outH / vh) else min(outW / vw, outH / vh)
        // output point -> source point; every step is a flip, a quarter turn, a scale or a shift, so the whole map is affine
        fun map(px: Double, py: Double): DoubleArray {
            val vx = (px - outW / 2.0) / scale + vw / 2; val vy = (py - outH / 2.0) / scale + vh / 2
            val (ux0, uy0) = invRot(k, vx, vy, uw, uh)
            val ux = if (mirror) uw - ux0 else ux0
            val (sx, sy) = invRot(rot, ux, uy0, sw, sh)
            return doubleArrayOf(sx, sy)
        }
        val o = map(0.0, 0.0); val ex = map(1.0, 0.0); val ey = map(0.0, 1.0)
        val ax = (ex[0] - o[0]).toFloat(); val ay = (ex[1] - o[1]).toFloat()     // source step for one output pixel right
        val bx = (ey[0] - o[0]).toFloat(); val by = (ey[1] - o[1]).toFloat()     // ... and one down
        val out = ByteArray(outW * outH * 3 / 2)
        val w = src.w; val h = src.h; val cw = w / 2; val ch = h / 2
        val inf = fit == CamFit.FIT
        for (row in 0 until outH) {
            var sx = o[0].toFloat() + ax * 0.5f + bx * (row + 0.5f)
            var sy = o[1].toFloat() + ay * 0.5f + by * (row + 0.5f)
            val base = row * outW
            for (col in 0 until outW) {
                if (inf && (sx < 0f || sy < 0f || sx >= w || sy >= h)) out[base + col] = 0
                else {
                    val ix = if (sx < 0f) 0 else min(sx.toInt(), w - 1); val iy = if (sy < 0f) 0 else min(sy.toInt(), h - 1)
                    out[base + col] = src.y[iy * w + ix]
                }
                sx += ax; sy += ay
            }
        }
        var p = outW * outH
        for (row in 0 until outH / 2) {
            for (col in 0 until outW / 2) {
                val px = 2.0 * col + 1; val py = 2.0 * row + 1
                val sx = (o[0] + (ex[0] - o[0]) * px + (ey[0] - o[0]) * py).toFloat()
                val sy = (o[1] + (ex[1] - o[1]) * px + (ey[1] - o[1]) * py).toFloat()
                if (inf && (sx < 0f || sy < 0f || sx >= w || sy >= h)) { out[p++] = 128.toByte(); out[p++] = 128.toByte() }
                else {
                    val ix = (if (sx < 0f) 0 else min(sx.toInt(), w - 1)) shr 1; val iy = (if (sy < 0f) 0 else min(sy.toInt(), h - 1)) shr 1
                    val i = min(iy, ch - 1) * cw + min(ix, cw - 1)
                    out[p++] = src.v[i]; out[p++] = src.u[i]
                }
            }
        }
        return out
    }

    /** The point of a (w x h) picture that a clockwise quarter-turn [r] moved to (vx, vy). */
    private fun invRot(r: Int, vx: Double, vy: Double, w: Double, h: Double): Pair<Double, Double> = when (r) {
        90 -> vy to h - vx
        180 -> w - vx to h - vy
        270 -> w - vy to vx
        else -> vx to vy
    }

    private fun clamp(v: Int) = if (v < 0) 0 else if (v > 255) 255 else v
}

/** The built-in test picture: eight colour bars over a grey ramp, and a marker that moves along the bottom so a stuck frame is easy to see. */
object CamPattern {
    private val BARS = intArrayOf(0xFFFFFF, 0xFFFF00, 0x00FFFF, 0x00FF00, 0xFF00FF, 0xFF0000, 0x0000FF, 0x000000)

    fun base(w: Int = 640, h: Int = 480): YuvPicture {
        val px = IntArray(w * h)
        for (row in 0 until h) for (col in 0 until w) {
            px[row * w + col] = when {
                row < h * 3 / 4 -> 0xFF000000.toInt() or BARS[col * BARS.size / w]
                else -> { val g = col * 255 / (w - 1); 0xFF000000.toInt() or (g shl 16) or (g shl 8) or g }
            }
        }
        return CamFrames.fromArgb(px, w, h)
    }

    /** [base] with a white block at step [tick] of its run along the bottom row; the picture itself is not changed. */
    fun withMarker(base: YuvPicture, tick: Int): YuvPicture {
        val p = base.copy()
        val bw = max(2, (p.w / 16) and -2); val bh = max(2, (p.h / 12) and -2)
        val x0 = ((tick % 64) * (p.w - bw) / 63) and -2; val y0 = p.h - bh
        for (r in y0 until p.h) for (c in x0 until x0 + bw) p.y[r * p.w + c] = 235.toByte()
        for (r in y0 / 2 until p.h / 2) for (c in x0 / 2 until (x0 + bw) / 2) { p.u[r * (p.w / 2) + c] = 128.toByte(); p.v[r * (p.w / 2) + c] = 128.toByte() }
        return p
    }
}
