/* AEmulator Super Plus, 2026-10-13: device skins for VM screen themes. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/** A rectangle on a skin picture, in fractions of the picture's width and height (0..1), so it survives any scaling. */
data class SkinRect(val l: Float, val t: Float, val r: Float, val b: Float) {
    val width get() = r - l
    val height get() = b - t
    fun contains(x: Float, y: Float) = x in l..r && y in t..b
    fun normalized(): SkinRect {
        val x0 = minOf(l, r).coerceIn(0f, 1f); val x1 = maxOf(l, r).coerceIn(0f, 1f)
        val y0 = minOf(t, b).coerceIn(0f, 1f); val y1 = maxOf(t, b).coerceIn(0f, 1f)
        return SkinRect(x0, y0, maxOf(x1, x0 + MIN), maxOf(y1, y0 + MIN))
    }
    fun moved(dx: Float, dy: Float): SkinRect {
        val x = (l + dx).coerceIn(0f, 1f - width); val y = (t + dy).coerceIn(0f, 1f - height)
        return SkinRect(x, y, x + width, y + height)
    }
    fun toJson(): JSONArray = JSONArray().put(l.toDouble()).put(t.toDouble()).put(r.toDouble()).put(b.toDouble())

    companion object {
        const val MIN = 0.02f
        /** where a new screen area starts: a typical phone screen inside a typical phone picture */
        val DEFAULT_SCREEN = SkinRect(0.12f, 0.14f, 0.88f, 0.84f)
        fun fromJson(a: JSONArray?): SkinRect? = a?.takeIf { it.length() == 4 }?.let {
            SkinRect(it.optDouble(0).toFloat(), it.optDouble(1).toFloat(), it.optDouble(2).toFloat(), it.optDouble(3).toFloat())
                .takeIf { r -> listOf(r.l, r.t, r.r, r.b).all { v -> !v.isNaN() } }?.normalized()
        }
    }
}

/** A point on a skin picture, in fractions of the picture's width and height (0..1): where the emulated LED sits. */
data class SkinPoint(val x: Float, val y: Float) {
    fun moved(dx: Float, dy: Float) = SkinPoint((x + dx).coerceIn(0f, 1f), (y + dy).coerceIn(0f, 1f))
    fun toJson(): JSONArray = JSONArray().put(x.toDouble()).put(y.toDouble())

    companion object {
        /** how far above the screen's top edge the LED starts (fraction of the picture's height) */
        const val LED_GAP = 0.012f
        /** the LED's home: centred right above the screen, where it has always been shown */
        fun aboveScreen(screen: SkinRect) = SkinPoint((screen.l + screen.r) / 2f, (screen.t - LED_GAP).coerceAtLeast(0.01f))
        fun fromJson(a: JSONArray?): SkinPoint? = a?.takeIf { it.length() == 2 }?.let {
            val x = it.optDouble(0).toFloat(); val y = it.optDouble(1).toFloat()
            if (x.isNaN() || y.isNaN()) null else SkinPoint(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
        }
    }
}

/** The floating windows whose keys a skin can draw on its own picture instead. */
enum class PadGroup(val prefix: String) { KEYBOARD("kbd"), KEYPAD("keypad"), GAMEPAD("gamepad") }

/**
 * What touching a key zone of a skin does. [id] is what the skin file stores: the id of a [NavButton] ("back", "home"...), or
 * "kbd:30" / "keypad:2" / "gamepad:307" (a key of the floating keyboard, keypad or Xperia Play gamepad: group and scan code),
 * "spen" (the S-Pen switch), "spen_button" (the pen's side button) or "mode" (the skin's other display mode).
 */
sealed class SkinAction {
    abstract val id: String
    data class Nav(val button: NavButton) : SkinAction() { override val id get() = button.id }
    /** A key of a floating window, drawn on the picture: it works like a bar key, but no window shows up. */
    data class Pad(val group: PadGroup, val code: Int) : SkinAction() { override val id get() = "${group.prefix}:$code" }
    object SPen : SkinAction() { override val id get() = "spen" }
    object SPenButton : SkinAction() { override val id get() = "spen_button" }
    object Mode : SkinAction() { override val id get() = "mode" }

    companion object {
        fun parse(id: String): SkinAction? {
            when (id) { "spen" -> return SPen; "spen_button" -> return SPenButton; "mode" -> return Mode }
            NavButton.entries.firstOrNull { it.id == id }?.let { return Nav(it) }
            val group = PadGroup.entries.firstOrNull { id.startsWith(it.prefix + ":") } ?: return null
            val code = id.substring(group.prefix.length + 1).toIntOrNull()?.takeIf { it in 1..767 } ?: return null
            return Pad(group, code)
        }
    }
}

/** The keys the three floating windows have, so a skin can name them and the editor can list them. */
object SkinPads {
    fun keys(group: PadGroup): List<PadKey> = when (group) {
        PadGroup.KEYBOARD -> VirtualKeyboardLayout.rows.flatten().distinctBy { it.code }.map { PadKey(it.label, it.code) }
        PadGroup.KEYPAD -> listOf(Keypad.softLeft, Keypad.softRight, Keypad.call, Keypad.end, Keypad.up, Keypad.down, Keypad.left,
            Keypad.right, Keypad.ok) + Keypad.digits
        PadGroup.GAMEPAD -> XperiaPlayPad.all
    }

    fun label(group: PadGroup, code: Int): String = keys(group).firstOrNull { it.code == code }?.label ?: code.toString()
}

/** A key drawn on the skin (Back, Home, Menu, a keyboard key, the S-Pen switch...): touching that part of the picture does it. */
data class SkinKey(val action: SkinAction, val area: SkinRect) {
    constructor(button: NavButton, area: SkinRect) : this(SkinAction.Nav(button), area)

    fun toJson(): JSONObject = JSONObject().put("key", action.id).put("area", area.toJson())

    companion object {
        fun fromJson(o: JSONObject): SkinKey? {
            val action = SkinAction.parse(o.optString("key")) ?: return null
            return SkinRect.fromJson(o.optJSONArray("area"))?.let { SkinKey(action, it) }
        }
    }
}

/**
 * One look of a skin: the part of a [VmTheme] that differs between its two display modes (see [VmTheme.skinAlt]). The picture
 * names are files in the themes folder (or assets of the skin pack), like [VmTheme.frameImage].
 */
data class SkinMode(
    val frameImage: String? = null,
    val skinScreen: SkinRect? = null,
    /** the shape the screen area keeps in the editor; the guest's own size is the skin's first look's */
    val skinWidth: Int = 0,
    val skinHeight: Int = 0,
    val skinKeys: List<SkinKey> = emptyList(),
    val skinLed: SkinPoint? = null,
    val skinCutout: SkinCutout = SkinCutout.NONE,
    val skinOverlay: String? = null,
    /** the screen is a circle (a watch): the guest shows through a round window, the corners stay picture */
    val skinRound: Boolean = false,
    /** how far the guest's display is turned on the picture, clockwise degrees: 0, 90, 180 or 270. Only a drawing, the guest never knows. */
    val skinRotation: Int = 0,
    /** the look shows no LED */
    val skinLedHidden: Boolean = false,
) {
    val isSkin get() = frameImage != null && skinScreen != null
    /** [skinRotation] in quarter turns, 0..3 */
    val skinTurns get() = SkinTurns.of(skinRotation)

    /** [t] wearing this look. */
    fun applyTo(t: VmTheme): VmTheme = t.copy(frameImage = frameImage, skinScreen = skinScreen, skinWidth = skinWidth, skinHeight = skinHeight,
        skinKeys = skinKeys, skinLed = skinLed ?: skinScreen?.let(SkinPoint::aboveScreen), skinCutout = skinCutout, skinOverlay = skinOverlay,
        skinRound = skinRound, skinRotation = skinRotation, skinLedHidden = skinLedHidden)

    fun toJson(): JSONObject = JSONObject().put("frameImage", frameImage ?: JSONObject.NULL)
        .put("skinScreen", skinScreen?.toJson() ?: JSONObject.NULL).put("skinWidth", skinWidth).put("skinHeight", skinHeight)
        .put("skinKeys", JSONArray(skinKeys.map { it.toJson() })).put("skinLed", skinLed?.toJson() ?: JSONObject.NULL)
        .apply {
            if (skinCutout != SkinCutout.NONE) put("skinCutout", skinCutout.name)
            if (skinOverlay != null) put("skinOverlay", skinOverlay)
            if (skinLedHidden) put("skinLedHidden", true)
            if (skinRound) put("skinRound", true)
            if (skinRotation != 0) put("skinRotation", skinRotation)
        }

    companion object {
        fun fromJson(o: JSONObject): SkinMode = SkinMode(
            frameImage = if (o.isNull("frameImage")) null else o.optString("frameImage").takeIf { VmTheme.safeFileName(it) },
            skinScreen = SkinRect.fromJson(o.optJSONArray("skinScreen")),
            skinWidth = o.optInt("skinWidth").coerceIn(0, 8192), skinHeight = o.optInt("skinHeight").coerceIn(0, 8192),
            skinKeys = o.optJSONArray("skinKeys")?.let { a -> List(a.length()) { a.optJSONObject(it)?.let(SkinKey::fromJson) }.filterNotNull().take(VmTheme.MAX_KEYS) } ?: emptyList(),
            skinLed = SkinPoint.fromJson(o.optJSONArray("skinLed")),
            skinCutout = SkinCutout.parse(o.optString("skinCutout")),
            skinOverlay = if (o.isNull("skinOverlay")) null else o.optString("skinOverlay").takeIf { VmTheme.safeFileName(it) },
            skinRound = o.optBoolean("skinRound"),
            skinRotation = SkinTurns.degrees(o.optInt("skinRotation")),
            skinLedHidden = o.optBoolean("skinLedHidden"),
        )
    }
}

/** The display rotation of a skin: quarter turns, clockwise. A drawing on the host only; the guest's framebuffer and touch axes are never changed. */
object SkinTurns {
    /** any angle as quarter turns 0..3 (rounded to the nearest quarter) */
    fun of(degrees: Int): Int = Math.floorMod(Math.round(degrees / 90f), 4)
    /** any angle as 0, 90, 180 or 270 */
    fun degrees(angle: Int): Int = of(angle) * 90
    /** the next rotation in a click-through list: 0 -> 90 -> 180 -> 270 -> 0 */
    fun next(degrees: Int): Int = degrees((degrees) + 90)
    /** the size the guest has on the skin's screen: its own, with width and height swapped when the display is turned a quarter or three */
    fun seen(w: Int, h: Int, degrees: Int): Pair<Int, Int> = if (of(degrees) % 2 == 1) h to w else w to h
}

object DeviceSkin {
    /** Screen sizes offered by "Pick resolution": what real phones of each Android era shipped with. */
    val RESOLUTIONS = listOf(240 to 320, 320 to 480, 480 to 800, 480 to 854, 540 to 960, 720 to 1280, 768 to 1280, 800 to 1280, 1080 to 1920)

    /** Pixel rectangles of one layout, in the coordinates of the area the skin is drawn in. */
    data class Layout(val image: Box, val screen: Box, val guest: Box, val keys: List<Pair<SkinAction, Box>>,
                      /** centre of the LED in pixels, null = the skin gives none (the LED stays at the top centre) */
                      val led: Pair<Int, Int>? = null,
                      /** quarter turns clockwise the guest's display is turned on the picture; [guest] is where it is SEEN (already turned) */
                      val turns: Int = 0) {
        /**
         * The box the guest's own view takes before it is turned by [turns]: the same centre as [guest], width and height swapped for a
         * quarter or three-quarter turn. Rotating that view by turns * 90 degrees around its centre fills [guest] exactly.
         */
        val guestView: Box get() = if (turns % 2 == 0) guest else {
            val cx = guest.left + guest.width / 2f; val cy = guest.top + guest.height / 2f
            Box((cx - guest.height / 2f).roundToInt(), (cy - guest.width / 2f).roundToInt(), guest.height, guest.width)
        }
    }
    data class Box(val left: Int, val top: Int, val width: Int, val height: Int) {
        val right get() = left + width
        val bottom get() = top + height
    }

    /**
     * Fits the skin picture ([imageW] x [imageH]) into [areaW] x [areaH] without cropping, then fits the guest screen
     * ([guestW] x [guestH], aspect kept) into the skin's [screen] rectangle. [offsetX]/[offsetY] shift everything (room
     * kept for the on-screen bar).
     */
    fun layout(areaW: Int, areaH: Int, imageW: Int, imageH: Int, screen: SkinRect, keys: List<SkinKey>,
               guestW: Int, guestH: Int, offsetX: Int = 0, offsetY: Int = 0, led: SkinPoint? = null, guestTurns: Int = 0): Layout {
        val scale = minOf(areaW.toFloat() / imageW.coerceAtLeast(1), areaH.toFloat() / imageH.coerceAtLeast(1))
        val iw = imageW * scale; val ih = imageH * scale
        val ix = offsetX + (areaW - iw) / 2f; val iy = offsetY + (areaH - ih) / 2f
        fun box(r: SkinRect) = Box((ix + r.l * iw).roundToInt(), (iy + r.t * ih).roundToInt(),
            (r.width * iw).roundToInt().coerceAtLeast(1), (r.height * ih).roundToInt().coerceAtLeast(1))
        val s = box(screen)
        // a display turned a quarter shows the guest sideways: it is the turned shape that has to fit the screen area
        val turns = Math.floorMod(guestTurns, 4)
        val (seenW, seenH) = if (turns % 2 == 1) guestH to guestW else guestW to guestH
        val g = minOf(s.width.toFloat() / seenW.coerceAtLeast(1), s.height.toFloat() / seenH.coerceAtLeast(1))
        val gw = (seenW * g).roundToInt().coerceAtLeast(1); val gh = (seenH * g).roundToInt().coerceAtLeast(1)
        return Layout(Box(ix.roundToInt(), iy.roundToInt(), iw.roundToInt(), ih.roundToInt()), s,
            Box(s.left + (s.width - gw) / 2, s.top + (s.height - gh) / 2, gw, gh), keys.map { it.action to box(it.area) },
            led?.let { (ix + it.x * iw).roundToInt() to (iy + it.y * ih).roundToInt() }, turns)
    }

    /**
     * Finds the screen of a phone picture: the region connected to the picture's centre that is see-through (most
     * emulator skins cut the screen out) or else one flat colour (a dark glass screen). [pixels] are ARGB, row by row;
     * pass a downscaled copy, a few hundred pixels wide is plenty. Returns null when no such region covers at least
     * 5% of the picture.
     */
    fun findScreen(pixels: IntArray, width: Int, height: Int): SkinRect? {
        if (width < 8 || height < 8 || pixels.size < width * height) return null
        val center = pixels[(height / 2) * width + width / 2]
        val transparent = (center ushr 24) < 48
        fun inside(p: Int): Boolean =
            if (transparent) (p ushr 24) < 48
            else (p ushr 24) > 200 && abs(((p shr 16) and 255) - ((center shr 16) and 255)) +
                abs(((p shr 8) and 255) - ((center shr 8) and 255)) + abs((p and 255) - (center and 255)) < 48
        val seen = BooleanArray(width * height)
        val stack = IntArray(width * height)
        var top = 0
        stack[top++] = (height / 2) * width + width / 2
        seen[stack[0]] = true
        var minX = width; var minY = height; var maxX = -1; var maxY = -1; var count = 0
        while (top > 0) {
            val i = stack[--top]
            val x = i % width; val y = i / width
            count++
            if (x < minX) minX = x; if (x > maxX) maxX = x
            if (y < minY) minY = y; if (y > maxY) maxY = y
            fun visit(j: Int) { if (!seen[j] && inside(pixels[j])) { seen[j] = true; stack[top++] = j } }
            if (x > 0) visit(i - 1); if (x < width - 1) visit(i + 1)
            if (y > 0) visit(i - width); if (y < height - 1) visit(i + width)
        }
        if (count < width * height / 20) return null
        // the flood reached the picture's edge: that's the background around the phone, not its screen
        if (minX == 0 && maxX == width - 1 || minY == 0 && maxY == height - 1) return null
        return SkinRect(minX.toFloat() / width, minY.toFloat() / height, (maxX + 1f) / width, (maxY + 1f) / height)
    }

    /** Keeps [rect]'s centre and width, changes its height so the screen has the aspect of [w] x [h] on this picture. */
    fun withAspect(rect: SkinRect, w: Int, h: Int, imageW: Int, imageH: Int): SkinRect {
        if (w <= 0 || h <= 0 || imageW <= 0 || imageH <= 0) return rect
        val height = (rect.width * imageW * h / w / imageH).coerceAtMost(1f)
        val cy = (rect.t + rect.b) / 2
        val t = (cy - height / 2).coerceIn(0f, 1f - height)
        return SkinRect(rect.l, t, rect.r, t + height)
    }
}
