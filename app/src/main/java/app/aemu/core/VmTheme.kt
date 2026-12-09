/* AEmulator Super Plus, 2026-10-12: VM screen themes; 2026-10-13: device skins (merged from Super Plus); 2026-11-02: three theme lists, bundled skin pack. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import app.aemu.R
import android.content.Context
import android.util.AtomicFile
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Shapes of the navigation keys: the app's own sets and one per Android era. */
enum class GlyphSet { MATERIAL, SUNSET, GINGERBREAD, HONEYCOMB, HOLO, LOLLIPOP }

/** The three lists of the theme picker: the app's plain looks, the device skins that come with it, and the person's own themes. */
enum class ThemeGroup { PLAIN, SKIN, CUSTOM }

/**
 * Look of the VM screen around the guest: the navigation bar (key shapes, colours, press feedback, size) and the
 * frame (colour or picture behind the guest screen, rounded screen corners). Colours are ARGB; a null bar or icon
 * colour means the app theme's own colour (the "Original" look). Never changes anything inside the guest.
 */
data class VmTheme(
    val id: String,
    val name: String,
    val glyphs: GlyphSet = GlyphSet.SUNSET,
    val barColor: Int? = 0xF20B0B0B.toInt(),
    val iconColor: Int? = 0xFFFFFFFF.toInt(),
    val pressColor: Int = 0x2EFFFFFF,
    /** pressed key: a radial glow (Honeycomb/Holo/Lollipop) instead of a filled rounded box */
    val pressGlow: Boolean = false,
    /** soft halo under each key line (Honeycomb/Holo) */
    val halo: Boolean = false,
    /** floating rounded bar (Original) instead of a flat edge-to-edge one */
    val roundedBar: Boolean = false,
    /** key size, 0.7..1.5 of the normal */
    val iconScale: Float = 1f,
    val frameColor: Int = 0xFF000000.toInt(),
    /** picture behind the guest screen: file name in [VmThemes.dir], null = plain [frameColor] */
    val frameImage: String? = null,
    /** rounded corners of the guest screen, dp */
    val screenCorner: Int = 0,
    /** Device skin: where the screen is on [frameImage]. Set = the whole picture is shown and the guest sits in this area. */
    val skinScreen: SkinRect? = null,
    /** the screen resolution the skin was drawn for (0 = any): keeps the screen area's shape while it is resized */
    val skinWidth: Int = 0,
    val skinHeight: Int = 0,
    /** the skin's own hardware keys; with any, the on-screen bar is hidden while the skin is shown */
    val skinKeys: List<SkinKey> = emptyList(),
    /** the density the guest screen starts with on this skin (0 = from the real device's table, see [VmThemes.guestDensity]) */
    val skinDensity: Int = 0,
    /** a camera cutout drawn on top of the guest screen of the skin */
    val skinCutout: SkinCutout = SkinCutout.NONE,
    /** a picture (PNG with transparency) laid over the guest screen of the skin: file name in [VmThemes.dir], null = none */
    val skinOverlay: String? = null,
    /** where the emulated LED sits on the skin picture; a skin saved without it gets the spot above its screen when read */
    val skinLed: SkinPoint? = null,
    /** the skin shows no LED at all: it is not drawn on the skin and the editor has no dot to place ([skinLed] is kept for when it comes back) */
    val skinLedHidden: Boolean = false,
    /** the screen of the skin is a circle (a watch): the guest shows through a round window */
    val skinRound: Boolean = false,
    /** the guest's display is turned on the skin picture, clockwise degrees (0, 90, 180, 270): the ROM is not touched, only the way it is drawn */
    val skinRotation: Int = 0,
    /**
     * "Software buttons" mode: the skin carries no keys of the app's own (no Back / Home / Menu zones on its picture) and the
     * on-screen navigation bar is always shown while the skin is, whatever the VM's navigation bar setting says.
     */
    val skinSoftButtons: Boolean = false,
    /**
     * The skin's second display mode, or null (the usual case: a skin has one look). A key zone "mode" on either look switches
     * to the other: a phone with a slide-out keyboard open or shut, a foldable folded or unfolded. It has its own picture, screen,
     * keys, LED, cutout and overlay; everything else (bar, colours, corners, density) is shared.
     */
    val skinAlt: SkinMode? = null,
    val builtIn: Boolean = false,
    /** one of the device skins bundled with the app: [frameImage] is then an asset of the APK, not a file in [VmThemes.dir] */
    val fromSkinPack: Boolean = false,
    /** Device skins only: the maker the skin is listed under in the picker (Samsung, Xiaomi, Sony...); null = no brand given. */
    val brand: String? = null,
) {
    val isSkin get() = frameImage != null && skinScreen != null
    /** [skinRotation] in quarter turns, 0..3 */
    val skinTurns get() = SkinTurns.of(skinRotation)

    /** The picker list the theme is in. Only [ThemeGroup.CUSTOM] themes can be edited, deleted or added to. */
    val group get() = when {
        !builtIn -> ThemeGroup.CUSTOM
        fromSkinPack -> ThemeGroup.SKIN
        else -> ThemeGroup.PLAIN
    }

    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("glyphs", glyphs.name)
        .put("barColor", barColor ?: JSONObject.NULL).put("iconColor", iconColor ?: JSONObject.NULL)
        .put("pressColor", pressColor).put("pressGlow", pressGlow).put("halo", halo).put("roundedBar", roundedBar)
        .put("iconScale", iconScale.toDouble()).put("frameColor", frameColor)
        .put("frameImage", frameImage ?: JSONObject.NULL).put("screenCorner", screenCorner)
        .put("skinScreen", skinScreen?.toJson() ?: JSONObject.NULL).put("skinWidth", skinWidth).put("skinHeight", skinHeight)
        .put("skinKeys", JSONArray(skinKeys.map { it.toJson() }))
        .put("skinLed", skinLed?.toJson() ?: JSONObject.NULL)
        .apply {
            if (brand != null) put("brand", brand)
            if (skinDensity > 0) put("skinDensity", skinDensity)
            if (skinCutout != SkinCutout.NONE) put("skinCutout", skinCutout.name)
            if (skinOverlay != null) put("skinOverlay", skinOverlay)
            if (skinLedHidden) put("skinLedHidden", true)
            if (skinRound) put("skinRound", true)
            if (skinRotation != 0) put("skinRotation", skinRotation)
            if (skinSoftButtons) put("skinSoftButtons", true)
            if (skinAlt != null) put("skinAlt", skinAlt.toJson())
        }

    /** What this theme wears in display mode [mode] (0 = the first look, 1 = the second): the theme itself, or with the second look's picture, screen, keys... */
    fun inMode(mode: Int): VmTheme {
        val a = skinAlt ?: return this
        return if (mode == 1 && a.isSkin) a.applyTo(this).copy(skinAlt = null) else this
    }

    /** This theme with the first-look fields of [m] (picture, screen, size, keys, LED, cutout, overlay) in place of its own. */
    fun withLook(m: SkinMode): VmTheme = m.applyTo(this)

    /** The part of this theme that differs between the two display modes. */
    fun look(): SkinMode = SkinMode(frameImage, skinScreen, skinWidth, skinHeight, skinKeys, skinLed, skinCutout, skinOverlay, skinRound, skinRotation, skinLedHidden)

    /** This theme in software buttons mode: the app's own navigation key zones are taken off both looks and nothing is added. */
    fun withSoftButtons(): VmTheme = copy(skinSoftButtons = true, skinKeys = skinKeys.filter { it.action !is SkinAction.Nav },
        skinAlt = skinAlt?.let { a -> a.copy(skinKeys = a.skinKeys.filter { it.action !is SkinAction.Nav }) })

    /** The key zones of both looks: what the skin can do whichever look is showing. */
    fun allKeys(): List<SkinKey> = skinKeys + skinAlt?.skinKeys.orEmpty()

    /** Every picture file the theme uses, both looks. */
    fun pictures(): List<String> = listOfNotNull(frameImage, skinOverlay, skinAlt?.frameImage, skinAlt?.skinOverlay)

    /** This theme with its LED position set: as it is, or (skin without one) right above the screen. */
    fun withLed(): VmTheme = if (skinLed != null || skinScreen == null) this else copy(skinLed = SkinPoint.aboveScreen(skinScreen))

    companion object {
        const val NAME_MAX = 32
        /** a skin may draw a whole keyboard on its picture */
        const val MAX_KEYS = 128
        const val BRAND_MAX = 24
        /** A brand label: no control characters, at most [BRAND_MAX] long, null when empty. */
        fun cleanBrand(v: String?): String? = v?.filter { !it.isISOControl() }?.trim()?.take(BRAND_MAX)?.takeIf { it.isNotEmpty() }
        fun cleanName(v: String) = v.filter { !it.isISOControl() }.trim().take(NAME_MAX)

        fun fromJson(o: JSONObject): VmTheme {
            fun color(k: String): Int? = if (o.isNull(k) || !o.has(k)) null else o.optLong(k).toInt()
            return VmTheme(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                name = cleanName(o.optString("name")).ifBlank { "Theme" },
                glyphs = runCatching { GlyphSet.valueOf(o.optString("glyphs")) }.getOrDefault(GlyphSet.SUNSET),
                barColor = color("barColor"), iconColor = color("iconColor"),
                pressColor = o.optLong("pressColor", 0x2EFFFFFF).toInt(),
                pressGlow = o.optBoolean("pressGlow"), halo = o.optBoolean("halo"), roundedBar = o.optBoolean("roundedBar"),
                iconScale = o.optDouble("iconScale", 1.0).toFloat().coerceIn(0.7f, 1.5f),
                frameColor = o.optLong("frameColor", 0xFF000000).toInt(),
                frameImage = if (o.isNull("frameImage")) null else o.optString("frameImage").takeIf { safeFileName(it) },
                screenCorner = o.optInt("screenCorner").coerceIn(0, 40),
                skinScreen = SkinRect.fromJson(o.optJSONArray("skinScreen")),
                skinWidth = o.optInt("skinWidth").coerceIn(0, 8192), skinHeight = o.optInt("skinHeight").coerceIn(0, 8192),
                skinKeys = o.optJSONArray("skinKeys")?.let { a -> List(a.length()) { a.optJSONObject(it)?.let(SkinKey::fromJson) }.filterNotNull().take(MAX_KEYS) } ?: emptyList(),
                skinLed = SkinPoint.fromJson(o.optJSONArray("skinLed")),
                skinLedHidden = o.optBoolean("skinLedHidden"),
                skinDensity = o.optInt("skinDensity").takeIf { it in 80..1000 } ?: 0,
                skinCutout = SkinCutout.parse(o.optString("skinCutout")),
                skinOverlay = if (o.isNull("skinOverlay")) null else o.optString("skinOverlay").takeIf { safeFileName(it) },
                skinRound = o.optBoolean("skinRound"),
                skinRotation = SkinTurns.degrees(o.optInt("skinRotation")),
                skinSoftButtons = o.optBoolean("skinSoftButtons"),
                skinAlt = o.optJSONObject("skinAlt")?.let(SkinMode::fromJson)?.takeIf { it.isSkin },
                brand = cleanBrand(o.optString("brand")),
            ).withLed()
        }

        /** only names this app wrote ("<id>.img"): never a path */
        fun safeFileName(n: String) = n.isNotEmpty() && n.length <= 64 && n.all { it.isLetterOrDigit() || it == '-' || it == '.' } && !n.startsWith(".")
    }
}

object VmThemes {
    private const val FILE = "themes.json"
    const val EXTENSION = "aetheme"
    private const val FORMAT = "aemu-theme"
    private const val SKIN_ASSETS = "skins"
    private const val SKIN_CACHE = "skin-pack"

    /** The plain themes: one per Android era plus the app's two own looks. Fixed, nothing can be added to this list. */
    val BUILT_IN = listOf(
        VmTheme("original", "Original", GlyphSet.MATERIAL, barColor = null, iconColor = null, pressColor = 0x2EFFFFFF, roundedBar = true, builtIn = true),
        VmTheme("sunset", "Sunset", GlyphSet.SUNSET, builtIn = true),
        VmTheme("gingerbread", "Gingerbread 2.x", GlyphSet.GINGERBREAD, barColor = 0xFF262626.toInt(), iconColor = 0xFFE6E6E6.toInt(),
            pressColor = 0xCCFF9900.toInt(), frameColor = 0xFF101010.toInt(), builtIn = true),
        VmTheme("honeycomb", "Honeycomb 3.x", GlyphSet.HONEYCOMB, barColor = 0xFF000000.toInt(), iconColor = 0xFFBFE9FA.toInt(),
            pressColor = 0xCC33B5E5.toInt(), pressGlow = true, halo = true, frameColor = 0xFF03141C.toInt(), builtIn = true),
        VmTheme("holo", "Holo 4.x", GlyphSet.HOLO, barColor = 0xFF000000.toInt(), iconColor = 0xFFFFFFFF.toInt(),
            pressColor = 0xA633B5E5.toInt(), pressGlow = true, halo = true, builtIn = true),
        VmTheme("lollipop", "Lollipop 5.x", GlyphSet.LOLLIPOP, barColor = 0xFF000000.toInt(), iconColor = 0xFFFFFFFF.toInt(),
            pressColor = 0x40FFFFFF, pressGlow = true, builtIn = true),
    )

    /** Name to show: the two built-in looks that carry the app's own words are translated, everything else is as saved. */
    fun displayName(ctx: Context, t: VmTheme): String = when {
        !t.builtIn -> t.name
        t.id == "original" -> ctx.getString(R.string.theme_original)
        t.id == "sunset" -> ctx.getString(R.string.theme_sunset)
        else -> t.name
    }

    fun dir(ctx: Context) = File(ctx.filesDir, "themes").apply { mkdirs() }
    private fun store(ctx: Context) = AtomicFile(File(dir(ctx), FILE))

    fun custom(ctx: Context): List<VmTheme> = runCatching {
        val a = JSONArray(store(ctx).openRead().bufferedReader().use { it.readText() })
        List(a.length()) { VmTheme.fromJson(a.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    @Volatile private var skinCache: List<VmTheme>? = null

    /**
     * The device skins that come with the app (by @regectt), read from assets/skins/skins.json, then the ones added later in
     * assets/skins/skins-extra.json (a skin id found twice is taken once). Fixed like [BUILT_IN]: to change one, duplicate
     * it into the custom themes. Each pack file is read on its own, so a broken one does not hide the other.
     */
    fun skins(ctx: Context): List<VmTheme> = skinCache ?: SKIN_PACKS.flatMap { readSkinPack(ctx, it) }.distinctBy { it.id }
        .also { if (it.isNotEmpty()) skinCache = it }

    private val SKIN_PACKS = listOf("skins.json", "skins-extra.json")

    private fun readSkinPack(ctx: Context, file: String): List<VmTheme> = runCatching {
        val a = JSONArray(ctx.assets.open("$SKIN_ASSETS/$file").bufferedReader(Charsets.UTF_8).use { it.readText() })
        List(a.length()) { VmTheme.fromJson(a.getJSONObject(it)).copy(builtIn = true, fromSkinPack = true) }
    }.getOrDefault(emptyList())

    fun all(ctx: Context) = BUILT_IN + skins(ctx) + custom(ctx)

    /**
     * The device skins as the picker shows them: one entry per brand, brands A to Z, the skins of a brand in natural name
     * order (Galaxy S4 before Galaxy S10). Skins that name no brand come last under a null key.
     */
    fun skinsByBrand(list: List<VmTheme>): List<Pair<String?, List<VmTheme>>> {
        val byBrand = list.groupBy { it.brand?.takeIf { b -> b.isNotBlank() } }
        val keys: List<String?> = byBrand.keys.filterNotNull().sortedWith(String.CASE_INSENSITIVE_ORDER) +
            (if (null in byBrand) listOf(null) else emptyList())
        return keys.map { it to sortedSkins(byBrand.getValue(it)) }
    }

    private fun sortedSkins(l: List<VmTheme>) = l.sortedWith { a, b -> naturalCompare(a.name, b.name) }

    /** Compares names with runs of digits as numbers, ignoring case. */
    internal fun naturalCompare(a: String, b: String): Int {
        var i = 0; var j = 0
        while (i < a.length && j < b.length) {
            if (a[i].isDigit() && b[j].isDigit()) {
                var ie = i; while (ie < a.length && a[ie].isDigit()) ie++
                var je = j; while (je < b.length && b[je].isDigit()) je++
                val x = a.substring(i, ie).trimStart('0'); val y = b.substring(j, je).trimStart('0')
                val c = if (x.length != y.length) x.length.compareTo(y.length) else x.compareTo(y)
                if (c != 0) return c
                i = ie; j = je
            } else {
                val c = a[i].lowercaseChar().compareTo(b[j].lowercaseChar())
                if (c != 0) return c
                i++; j++
            }
        }
        return (a.length - i).compareTo(b.length - j)
    }

    /**
     * The choice lives in its own file: the VM runs in another process (read on resume, like host-ui.json), and the
     * settings screen rewrites host-ui.json from its own copy, which would otherwise undo a theme picked meanwhile.
     */
    private fun choice(ctx: Context) = AtomicFile(File(dir(ctx), "selected"))

    /** The selected theme; before any choice, the old navigation bar setting decides (Original / Sunset / Holo). */
    fun selected(ctx: Context): VmTheme {
        val id = runCatching { String(choice(ctx).readFully()).trim() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: run {
            val ui = app.aemu.AppPrefs.hostUiOptions(ctx)
            if (ui.holoNavbar) "holo" else if (ui.sunsetNavbar) "sunset" else "original"
        }
        return all(ctx).firstOrNull { it.id == id } ?: BUILT_IN[1]
    }

    /**
     * The skin a machine wears: its own choice ([VmSettings.skinId]) when it has one and that theme still exists, otherwise the
     * theme chosen in the app settings ([selected]), which is therefore the default of every machine.
     */
    fun forVm(ctx: Context, s: VmSettings?): VmTheme {
        val own = s?.skinId?.takeIf { it.isNotBlank() } ?: return selected(ctx)
        return all(ctx).firstOrNull { it.id == own } ?: selected(ctx)
    }

    /** A skin's default guest screen size: the resolution of the phone or tablet it shows; null when the theme names none. */
    fun guestSize(t: VmTheme): Pair<Int, Int>? =
        if (t.skinWidth > 0 && t.skinHeight > 0) (t.skinWidth and -2) to (t.skinHeight and -2) else null

    /**
     * A skin's default screen density: the one the skin names, else what the real device of that name runs at ([SkinDensity]),
     * else an estimate from the screen size. Null when the skin gives no size (then nothing is known about its screen).
     */
    fun guestDensity(t: VmTheme): Int? {
        val (w, h) = guestSize(t) ?: return null
        return t.skinDensity.takeIf { it > 0 } ?: SkinDensity.forDevice(t.name, w, h)
    }

    /**
     * [s] with the guest screen size and density of the skin it wears (see [forVm]). The density is the skin's ([guestDensity]): the
     * firmware's own ([firmwareDensity]) was made for the screen of its old phone and would be wrong at the resolution of the skin;
     * it, or else the density already in the settings, is used only for a skin that gives none. Unchanged when the skin gives no size.
     */
    fun withSkinResolution(ctx: Context, s: VmSettings, firmwareDensity: Int?): VmSettings {
        val skin = forVm(ctx, s)
        val (w, h) = guestSize(skin) ?: return s
        return s.copy(width = w, height = h, density = guestDensity(skin) ?: firmwareDensity ?: s.density, hostResolution = false)
    }

    fun select(ctx: Context, id: String) {
        val f = choice(ctx)
        val out = f.startWrite()
        try { out.write(id.toByteArray()); f.finishWrite(out) } catch (e: Exception) { f.failWrite(out); throw e }
    }

    private fun write(ctx: Context, list: List<VmTheme>) {
        val f = store(ctx)
        val out = f.startWrite()
        try {
            out.write(JSONArray().apply { list.forEach { put(it.toJson()) } }.toString().toByteArray())
            f.finishWrite(out)
        } catch (e: Exception) { f.failWrite(out); throw e }
    }

    /**
     * A custom copy of [t] under a new id, for "duplicate" and "new theme". The copy gets its own file of the picture, so
     * deleting one theme never takes the picture of another; that is also how a skin of the pack (whose picture is an
     * asset) becomes an editable theme.
     */
    fun detach(ctx: Context, t: VmTheme, name: String = t.name): VmTheme {
        val picture = imageFile(ctx, t)?.let { f -> runCatching { importImage(ctx, f.readBytes()) }.getOrNull() }
        val lost = t.frameImage != null && picture == null
        val overlay = overlayFile(ctx, t)?.let { f -> runCatching { importImage(ctx, f.readBytes()) }.getOrNull() }
        // the second display mode's pictures are copied too; without its picture it is dropped
        val alt = t.skinAlt?.let { a ->
            val pic = pictureFile(ctx, t, a.frameImage)?.let { f -> runCatching { importImage(ctx, f.readBytes()) }.getOrNull() }
            val ov = pictureFile(ctx, t, a.skinOverlay)?.let { f -> runCatching { importImage(ctx, f.readBytes()) }.getOrNull() }
            if (pic == null) null else a.copy(frameImage = pic, skinOverlay = ov)
        }
        return t.copy(id = UUID.randomUUID().toString(), name = name, builtIn = false, fromSkinPack = false, brand = null, frameImage = picture,
            skinOverlay = overlay, skinAlt = alt,
            // a skin of the pack carries its density in its table entry: keep it when it becomes a custom skin
            skinDensity = if (t.skinDensity > 0) t.skinDensity else guestDensity(t) ?: 0,
            skinScreen = if (lost) null else t.skinScreen, skinKeys = if (lost) emptyList() else t.skinKeys,
            skinLed = if (lost) null else t.skinLed)
    }

    /**
     * Adds or replaces a custom theme. The plain themes and the skin pack are never overwritten and never grow: whatever
     * is saved from them becomes a new custom theme.
     */
    fun save(ctx: Context, t: VmTheme): VmTheme {
        val theme = if (t.builtIn || BUILT_IN.any { it.id == t.id } || skins(ctx).any { it.id == t.id }) detach(ctx, t) else t
        val list = custom(ctx).filter { it.id != theme.id } + theme.copy(name = VmTheme.cleanName(theme.name).ifBlank { "Theme" })
        write(ctx, list)
        // pictures no theme uses any more
        val used = list.flatMap { it.pictures() }.toSet()
        dir(ctx).listFiles()?.filter { it.name.endsWith(".img") && it.name !in used }?.forEach { it.delete() }
        return theme
    }

    fun delete(ctx: Context, id: String) {
        val list = custom(ctx)
        val gone = list.firstOrNull { it.id == id } ?: return
        write(ctx, list.filter { it.id != id })
        gone.pictures().forEach { File(dir(ctx), it).delete() }
        if (runCatching { String(choice(ctx).readFully()).trim() }.getOrNull() == id) select(ctx, "sunset")
    }

    /** Copies a picked picture into the themes folder; returns its file name. */
    fun importImage(ctx: Context, bytes: ByteArray): String {
        require(bytes.size in 1..(8 shl 20)) { "picture too large" }
        val name = UUID.randomUUID().toString() + ".img"
        File(dir(ctx), name).writeBytes(bytes)
        return name
    }

    fun imageFile(ctx: Context, t: VmTheme): File? {
        val name = t.frameImage ?: return null
        if (t.fromSkinPack) return skinPicture(ctx, name)
        return File(dir(ctx), name).takeIf { it.isFile }
    }

    /** A picture of [t] by file name (same places as [imageFile]): its second look's too. */
    private fun pictureFile(ctx: Context, t: VmTheme, name: String?): File? {
        if (name == null) return null
        if (t.fromSkinPack) return skinPicture(ctx, name)
        return File(dir(ctx), name).takeIf { it.isFile }
    }

    /** The picture of [t]'s second display mode, or null. */
    fun altImageFile(ctx: Context, t: VmTheme): File? = pictureFile(ctx, t, t.skinAlt?.frameImage)

    /** The overlay picture of [t]'s second display mode, or null. */
    fun altOverlayFile(ctx: Context, t: VmTheme): File? = pictureFile(ctx, t, t.skinAlt?.skinOverlay)

    /** The overlay picture of a skin (same places as [imageFile]). */
    fun overlayFile(ctx: Context, t: VmTheme): File? {
        val name = t.skinOverlay ?: return null
        if (t.fromSkinPack) return skinPicture(ctx, name)
        return File(dir(ctx), name).takeIf { it.isFile }
    }

    /** A picture of the skin pack, copied out of the assets once (and again if its size differs after an update) so it reads like any file. */
    private fun skinPicture(ctx: Context, name: String): File? {
        if (!VmTheme.safeFileName(name)) return null
        val asset = "$SKIN_ASSETS/$name"
        return runCatching {
            val size = ctx.assets.open(asset).use { it.available().toLong() }
            val folder = File(dir(ctx), SKIN_CACHE).apply { mkdirs() }
            val dest = File(folder, name)
            if (!(dest.isFile && dest.length() == size)) {
                // the VM and the settings screen are two processes: write aside, then move into place
                val tmp = File(folder, "$name.${android.os.Process.myPid()}.tmp")
                try {
                    ctx.assets.open(asset).use { input -> tmp.outputStream().use { input.copyTo(it) } }
                    tmp.renameTo(dest)
                } finally { tmp.delete() }
            }
            dest.takeIf { it.isFile }
        }.getOrNull()
    }

    /** A shareable .aetheme file: the theme as JSON, its frame picture embedded. */
    fun export(ctx: Context, t: VmTheme): ByteArray {
        val o = JSONObject().put("format", FORMAT).put("version", 1).put("theme", t.copy(builtIn = false).toJson())
        imageFile(ctx, t)?.let { o.put("image", Base64.encodeToString(it.readBytes(), Base64.NO_WRAP)) }
        overlayFile(ctx, t)?.let { o.put("overlay", Base64.encodeToString(it.readBytes(), Base64.NO_WRAP)) }
        altImageFile(ctx, t)?.let { o.put("altImage", Base64.encodeToString(it.readBytes(), Base64.NO_WRAP)) }
        altOverlayFile(ctx, t)?.let { o.put("altOverlay", Base64.encodeToString(it.readBytes(), Base64.NO_WRAP)) }
        return o.toString(2).toByteArray()
    }

    /** Reads a shared theme; it becomes a new custom theme (new id, so it never replaces one already here). */
    fun import(ctx: Context, bytes: ByteArray): VmTheme {
        require(bytes.size <= (24 shl 20)) { "file too large" }
        val o = JSONObject(String(bytes, Charsets.UTF_8))
        require(o.optString("format") == FORMAT) { "not an AEmulator theme" }
        var t = VmTheme.fromJson(o.getJSONObject("theme")).copy(id = UUID.randomUUID().toString(), builtIn = false, brand = null, frameImage = null, skinOverlay = null,
            skinAlt = VmTheme.fromJson(o.getJSONObject("theme")).skinAlt?.copy(frameImage = null, skinOverlay = null))
        if (o.has("image")) t = t.copy(frameImage = importImage(ctx, Base64.decode(o.getString("image"), Base64.DEFAULT)))
        if (o.has("overlay")) t = t.copy(skinOverlay = importImage(ctx, Base64.decode(o.getString("overlay"), Base64.DEFAULT)))
        // the second display mode needs its picture: without it the theme has one look
        t = t.copy(skinAlt = if (o.has("altImage")) t.skinAlt?.copy(
            frameImage = importImage(ctx, Base64.decode(o.getString("altImage"), Base64.DEFAULT)),
            skinOverlay = if (o.has("altOverlay")) importImage(ctx, Base64.decode(o.getString("altOverlay"), Base64.DEFAULT)) else null) else null)
        return save(ctx, t)
    }
}
