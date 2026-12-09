/* AEmulator Plus, 2026-12-05: host camera passthrough specs in the machine settings (every lens, every spec). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import app.aemu.R
import app.aemu.core.CameraSpec
import app.aemu.core.CameraSpecResolver
import app.aemu.core.CamSize
import app.aemu.core.Focus
import app.aemu.core.HostCameraCaps
import app.aemu.core.HostLens
import app.aemu.core.LensMath
import app.aemu.core.LensSpec
import kotlin.math.roundToInt

/**
 * What the guest's cameras offer. Off: everything the phone's cameras report is passed through. On: every camera has its own
 * values below. A value smaller than the phone's is reported and gives less; a bigger one is reported as set and gives the most
 * the phone allows. Empty = the phone's own value.
 */
@Composable
fun CameraSpecPicker(spec: CameraSpec, set: (CameraSpec) -> Unit) {
    val ctx = LocalContext.current
    val lenses: List<HostLens> = remember { HostCameraCaps.lenses(ctx) }
    Toggle(stringResource(R.string.vs_camera_custom), stringResource(R.string.vs_camera_custom_sub), spec.custom) { set(spec.copy(custom = it)) }
    if (lenses.isEmpty()) {
        ListItem(headlineContent = { Text(stringResource(R.string.vs_camera_none)) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent))
        return
    }
    ListItem(
        headlineContent = { Text(stringResource(R.string.vs_camera_modules)) },
        supportingContent = { Text(HostCameraCaps.moduleSummary(lenses)) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
    lenses.forEachIndexed { index, lens -> key(index) {
        val front = lens.caps.facing == 1
        val current = spec.lens(index, lens.caps.facing)
        val resolved = CameraSpecResolver.resolve(lens.caps, current)
        val name = stringResource(R.string.vs_camera_lens, index, stringResource(if (front) R.string.vs_camera_front else R.string.vs_camera_rear), lens.id)
        ListItem(
            headlineContent = { Text(name) },
            supportingContent = {
                Text(stringResource(R.string.vs_camera_summary, "%.1f".format(resolved.picture.mp), resolved.picture.toString(),
                    resolved.preview.toString(), resolved.video.toString(), resolved.fps.hi / 1000, resolved.zoomRatios.last() / 100f))
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        )
        HostDetails(lens)
        if (spec.custom) LensControls(lens, index, current, spec, set)
    } }
}

/** The host lens as a device information app shows it: what the phone really has, and which of it a guest can be given. */
@Composable
private fun HostDetails(lens: HostLens) {
    val c = lens.caps
    val eq = LensMath.equivalentMm(c.focalLengthMm, c.sensorWidthMm, c.sensorHeightMm)
    val pixels = c.pixelArray ?: (c.jpegSizes + c.maxResSizes).maxByOrNull { it.px }
    val lines = ArrayList<String>()
    lines += stringResource(R.string.vs_camera_d_res, "%.1f".format(c.normalPhotoMp), if (c.maxResSizes.isNotEmpty()) "%.1f".format(c.maxPhotoMp) else "-")
    if (c.aperture > 0f) lines += stringResource(R.string.vs_camera_d_aperture, "%.2f".format(c.aperture))
    lines += stringResource(R.string.vs_camera_d_focal, "%.2f".format(c.focalLengthMm), "%.1f".format(eq))
    lines += stringResource(R.string.vs_camera_d_sensor, "%.2f".format(c.sensorWidthMm), "%.2f".format(c.sensorHeightMm),
        "%.2f".format(LensMath.diagonalMm(c.sensorWidthMm, c.sensorHeightMm)), pixels?.let { "%.2f".format(LensMath.pixelUm(c.sensorWidthMm, it.w)) } ?: "-")
    lines += stringResource(R.string.vs_camera_d_view, "%.1f".format(LensMath.diagonalFov(c.focalLengthMm, c.sensorWidthMm, c.sensorHeightMm)),
        "%.1f".format(LensMath.fovDegrees(c.sensorWidthMm.toDouble(), c.focalLengthMm)), "%.1f".format(LensMath.cropFactor(c.sensorWidthMm, c.sensorHeightMm)))
    lines += stringResource(R.string.vs_camera_d_focus, Focus.names(c.focusBits).joinToString(", ").ifEmpty { "fixed" })
    lines += stringResource(R.string.vs_camera_d_zoom, "%.1f".format(c.maxZoom))
    if (c.isoMax > 0) lines += stringResource(R.string.vs_camera_d_iso, c.isoMin, c.isoMax)
    lines += stringResource(R.string.vs_camera_d_misc, if (c.colorFilter in 0..4) listOf("RGGB", "GRBG", "GBRG", "BGGR", "RGB")[c.colorFilter] else "-",
        c.orientation, stringResource(if (c.flash) R.string.vs_camera_yes else R.string.vs_camera_no))
    c.maxVideo?.let { lines += stringResource(R.string.vs_camera_d_video, it.toString()) }
    lines += stringResource(R.string.vs_camera_d_level, listOf("limited", "full", "legacy", "level 3", "external").getOrElse(c.hwLevel) { "?" })
    // formats: JPEG and YUV_420_888 reach the guest; the others exist on the phone but the bridge has no way to carry them yet
    val given = c.formats.filter { it == "JPEG" || it == "YUV_420_888" }
    val kept = c.formats - given.toSet()
    lines += stringResource(R.string.vs_camera_d_formats, given.joinToString(", "))
    if (kept.isNotEmpty()) lines += stringResource(R.string.vs_camera_d_formats_host, kept.joinToString(", "))
    ListItem(
        headlineContent = { Text(stringResource(R.string.vs_camera_host_details)) },
        supportingContent = { Text(lines.joinToString("\n")) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/** The values of one lens, only composed while the custom spec is on. Edits are stored per lens (see [CameraSpec.lenses]). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LensControls(lens: HostLens, index: Int, current: LensSpec, spec: CameraSpec, set: (CameraSpec) -> Unit) {
    fun update(l: LensSpec) = set(spec.copy(lenses = spec.lenses + (index to l)))
    val c = lens.caps

    // photo megapixels: 0.3 .. 200, the host's own default at the position of its biggest normal-mode still
    run {
        val hostMp = c.normalPhotoMp.toFloat().coerceIn(0.3f, 200f)
        val shown = if (current.photoMp > 0f) current.photoMp.coerceIn(0.3f, 200f) else hostMp
        val beyond = current.photoMp > c.maxPhotoMp.toFloat() * 1.03f
        ListItem(
            headlineContent = { Text(stringResource(R.string.vs_camera_photo)) },
            supportingContent = {
                Column {
                    Text(if (current.photoMp > 0f) "%.1f MP".format(shown) + (if (beyond) " " + stringResource(R.string.vs_camera_gives, "%.1f MP".format(c.maxPhotoMp)) else "")
                        else hostText("%.1f MP".format(hostMp)))
                    Slider(value = shown, valueRange = 0.3f..200f, onValueChange = { v ->
                        val r = (v * 10).roundToInt() / 10f
                        update(current.copy(photoMp = if (kotlin.math.abs(r - hostMp) < 0.05f) 0f else r.coerceAtLeast(0.3f)))
                    })
                }
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        )
    }
    SizeField(stringResource(R.string.vs_camera_preview), current.preview, c.yuvSizes.filter { it.px <= CameraSpecResolver.AUTO_PREVIEW_PX }.maxByOrNull { it.px }?.toString() ?: "") { update(current.copy(preview = it)) }
    SizeField(stringResource(R.string.vs_camera_video), current.video, stringResource(R.string.vs_camera_same_preview)) { update(current.copy(video = it)) }
    NumberField(stringResource(R.string.vs_camera_fps), if (current.fps > 0) current.fps.toString() else "",
        c.fpsRanges.maxOfOrNull { it.hi / 1000 }?.coerceAtMost(CameraSpecResolver.MAX_FPS)?.toString() ?: "", false) { update(current.copy(fps = it.toIntOrNull()?.coerceIn(0, CameraSpecResolver.MAX_SPEC_FPS) ?: 0)) }
    // zoom: any value up to 40x
    run {
        val top = c.maxZoom.coerceAtMost(CameraSpecResolver.MAX_REPORTED_ZOOM).coerceAtLeast(1f)
        val shown = if (current.zoom > 0f) current.zoom.coerceIn(1f, CameraSpecResolver.MAX_REPORTED_ZOOM) else top
        ListItem(
            headlineContent = { Text(stringResource(R.string.vs_camera_zoom)) },
            supportingContent = {
                Column {
                    Text(if (current.zoom > 0f) "%.1f×".format(shown) + (if (current.zoom > c.maxZoom * 1.03f) " " + stringResource(R.string.vs_camera_gives, "%.1f×".format(c.maxZoom)) else "")
                        else hostText("%.1f×".format(top)))
                    Slider(value = shown, valueRange = 1f..CameraSpecResolver.MAX_REPORTED_ZOOM, onValueChange = { v ->
                        val r = (v * 10).roundToInt() / 10f
                        update(current.copy(zoom = if (kotlin.math.abs(r - top) < 0.05f) 0f else r.coerceAtLeast(1f)))
                    })
                }
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        )
    }
    // the lens: what a guest's Camera2 reports (HAL 3); a HAL1 guest has no place for these and keeps its own parameters
    NumberField(stringResource(R.string.vs_camera_aperture), if (current.aperture > 0f) current.aperture.toString() else "", if (c.aperture > 0f) "%.2f".format(c.aperture) else "", true) { update(current.copy(aperture = it.toFloatOrNull()?.coerceIn(0f, 64f) ?: 0f)) }
    NumberField(stringResource(R.string.vs_camera_focal), if (current.focalMm > 0f) current.focalMm.toString() else "", "%.2f".format(c.focalLengthMm), true) { update(current.copy(focalMm = it.toFloatOrNull()?.coerceIn(0f, 500f) ?: 0f)) }
    NumberField(stringResource(R.string.vs_camera_sensor_w), if (current.sensorWidthMm > 0f) current.sensorWidthMm.toString() else "", "%.2f".format(c.sensorWidthMm), true) { update(current.copy(sensorWidthMm = it.toFloatOrNull()?.coerceIn(0f, 100f) ?: 0f)) }
    NumberField(stringResource(R.string.vs_camera_iso_min), if (current.isoMin > 0) current.isoMin.toString() else "", if (c.isoMin > 0) c.isoMin.toString() else "", false) { update(current.copy(isoMin = it.toIntOrNull()?.coerceIn(0, 1_000_000) ?: 0)) }
    NumberField(stringResource(R.string.vs_camera_iso_max), if (current.isoMax > 0) current.isoMax.toString() else "", if (c.isoMax > 0) c.isoMax.toString() else "", false) { update(current.copy(isoMax = it.toIntOrNull()?.coerceIn(0, 10_000_000) ?: 0)) }
    ChoiceField(stringResource(R.string.vs_camera_cfa), current.colorFilter, listOf("RGGB", "GRBG", "GBRG", "BGGR", "RGB").mapIndexed { i, n -> i to n }) { update(current.copy(colorFilter = it)) }
    ChoiceField(stringResource(R.string.vs_camera_orientation), current.orientation, listOf(0, 90, 180, 270).map { it to "$it°" }) { update(current.copy(orientation = it)) }
    ChoiceField(stringResource(R.string.vs_camera_flash), current.flash, listOf(0 to stringResource(R.string.vs_camera_no), 1 to stringResource(R.string.vs_camera_yes))) { update(current.copy(flash = it)) }
    ChoiceField(stringResource(R.string.vs_camera_level), current.hwLevel, listOf(0 to "limited", 1 to "full", 3 to "level 3"), auto = stringResource(R.string.vs_camera_level_auto)) { update(current.copy(hwLevel = it)) }
    // focus modes: a set of chips; untouched = the phone's own set
    val bits = if (current.focus >= 0) current.focus else c.focusBits
    ListItem(
        headlineContent = { Text(stringResource(R.string.vs_camera_focus_modes)) },
        supportingContent = {
            Column {
                Text(if (current.focus >= 0) stringResource(R.string.vs_camera_custom_value) else hostText(Focus.names(c.focusBits).joinToString(", ").ifEmpty { "fixed" }))
                FlowRow {
                    listOf(Focus.INFINITY, Focus.AUTO, Focus.MACRO, Focus.CONTINUOUS_VIDEO, Focus.CONTINUOUS_PICTURE, Focus.EDOF).forEach { bit ->
                        FilterChip(selected = bits and bit != 0, onClick = { update(current.copy(focus = (bits xor bit).let { if (it == c.focusBits) -1 else it })) },
                            label = { Text(Focus.name(bit) ?: "") })
                    }
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/** "Host: x", for the places that show what the phone's own value is (composable: it reads a string resource) */
@Composable
private fun hostText(v: String): String = stringResource(R.string.vs_camera_host_value, v)

/** "WxH" typed in, empty = the host's; [hint] is what the host gives when empty. */
@Composable
private fun SizeField(title: String, value: String, hint: String, set: (String) -> Unit) {
    var text by remember(title, value) { mutableStateOf(value) }
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = {
            OutlinedTextField(value = text, singleLine = true, modifier = Modifier.fillMaxWidth(),
                onValueChange = { t -> text = t; set(CamSize.parse(t)?.takeIf { CameraSpecResolver.streamable(it) }?.toString() ?: if (t.isBlank()) "" else value) },
                placeholder = { Text(stringResource(R.string.vs_camera_host_value, hint)) })
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/** A number typed in, empty = the host's; [hint] is the host's value. */
@Composable
private fun NumberField(title: String, value: String, hint: String, decimal: Boolean, set: (String) -> Unit) {
    var text by remember(title, value) { mutableStateOf(value) }
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = {
            OutlinedTextField(value = text, singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = if (decimal) KeyboardType.Decimal else KeyboardType.Number),
                onValueChange = { t -> text = t; set(t.trim()) },
                placeholder = { Text(if (hint.isEmpty()) "" else stringResource(R.string.vs_camera_host_value, hint)) })
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/** A short list of choices; -1 = the host's. */
@Composable
private fun ChoiceField(title: String, value: Int, choices: List<Pair<Int, String>>, auto: String = stringResource(R.string.vs_camera_host_auto), set: (Int) -> Unit) {
    var open by remember(title) { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text(title) },
        trailingContent = {
            Box {
                TextButton(onClick = { open = true }) { Text(choices.firstOrNull { it.first == value }?.second ?: auto) }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    DropdownMenuItem(text = { Text(auto) }, onClick = { open = false; set(-1) })
                    choices.forEach { (v, n) -> DropdownMenuItem(text = { Text(n) }, onClick = { open = false; set(v) }) }
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    )
}
