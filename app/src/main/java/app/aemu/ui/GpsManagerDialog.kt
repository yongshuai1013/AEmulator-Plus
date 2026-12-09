/* Added for AEmulator Plus (2026-12-06): emulated GPS manager. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.aemu.R
import app.aemu.core.GpsEmu
import app.aemu.core.GpsFix
import app.aemu.core.GpsGeo
import app.aemu.core.GpsPlaces
import app.aemu.core.GpsProtocol
import app.aemu.core.GuestVm
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun num(v: Double) = String.format(Locale.US, "%.6f", v)

private fun paceLabel(p: GpsEmu.Pace) = when (p) {
    GpsEmu.Pace.WALK -> R.string.gps_pace_walk; GpsEmu.Pace.RUN -> R.string.gps_pace_run; GpsEmu.Pace.BIKE -> R.string.gps_pace_bike
    GpsEmu.Pace.CITY -> R.string.gps_pace_city; GpsEmu.Pace.HIGHWAY -> R.string.gps_pace_highway; GpsEmu.Pace.TRAIN -> R.string.gps_pace_train
}

/**
 * The GPS manager (VM menu, shown while "Emulated GPS" is on). Everything here takes effect in the running guest at once: type
 * coordinates (or paste "lat, lon" or a map link), pick a point on the map, jump to a place, switch the signal off, or let the
 * position move along a heading at a walking, cycling or driving pace.
 */
@Composable
fun GpsManagerDialog(vm: GuestVm, onDone: () -> Unit) {
    val gps = vm.gps
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    DisposableEffect(gps) {
        val l: () -> Unit = { tick++ }
        gps.addListener(l)
        onDispose { gps.removeListener(l) }
    }
    val fix = remember(tick) { gps.fix }
    var latText by remember { mutableStateOf(num(fix.lat)) }
    var lonText by remember { mutableStateOf(num(fix.lon)) }
    var altText by remember { mutableStateOf(if (fix.alt.isNaN()) "" else "%.1f".format(Locale.US, fix.alt)) }
    var accText by remember { mutableStateOf("%.0f".format(Locale.US, fix.accuracy)) }
    var dirty by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var showMap by remember { mutableStateOf(false) }
    var places by remember { mutableStateOf(false) }
    var pace by remember { mutableStateOf(GpsEmu.Pace.WALK) }
    var headingText by remember { mutableStateOf("%.0f".format(Locale.US, gps.heading)) }

    // the fields follow the position (a map pick, a movement) unless the user is typing
    LaunchedEffect(fix.lat, fix.lon, fix.alt, fix.accuracy) {
        if (!dirty) {
            latText = num(fix.lat); lonText = num(fix.lon)
            altText = if (fix.alt.isNaN()) "" else "%.1f".format(Locale.US, fix.alt)
            accText = "%.0f".format(Locale.US, fix.accuracy)
        }
    }

    fun apply() {
        val lat = latText.trim().toDoubleOrNull()
        val lon = lonText.trim().toDoubleOrNull()
        val alt = if (altText.isBlank()) Double.NaN else altText.trim().toDoubleOrNull()
        val acc = accText.trim().toFloatOrNull()
        if (lat == null || lon == null || alt == null || acc == null || abs(lat) > 90.0 || abs(lon) > 180.0 || acc < 0f || acc > 5000f) {
            error = ctx.getString(R.string.gps_err_range); return
        }
        error = null; dirty = false
        gps.setFix(GpsFix(lat, lon, alt, acc), ctx.getString(R.string.gps_log_typed))
    }

    /** a pair pasted into one field fills both */
    fun fromText(text: String): Boolean {
        val p = GpsGeo.parse(text) ?: return false
        latText = num(p.first); lonText = num(p.second); dirty = true; error = null
        return true
    }

    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    val entries = remember(tick) { gps.entries.takeLast(40).reversed() }

    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(stringResource(R.string.m_gps)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(if (gps.guestLinked) R.string.gps_guest_linked else R.string.gps_guest_waiting), style = MaterialTheme.typography.bodySmall)
                if (gps.guestLinked && gps.guestMessage.isNotBlank()) Text(gps.guestMessage, style = MaterialTheme.typography.bodySmall,
                    color = if (gps.guestState == GpsProtocol.ST_ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(R.string.gps_now, GpsGeo.format(fix.lat, fix.lon)), style = MaterialTheme.typography.titleSmall)
                Text(GpsGeo.dms(fix.lat, fix.lon), style = MaterialTheme.typography.bodySmall)
                HorizontalDivider()

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(latText, { if (!fromText(it)) { latText = it; dirty = true } }, Modifier.weight(1f), singleLine = true,
                        label = { Text(stringResource(R.string.gps_lat)) })
                    OutlinedTextField(lonText, { if (!fromText(it)) { lonText = it; dirty = true } }, Modifier.weight(1f), singleLine = true,
                        label = { Text(stringResource(R.string.gps_lon)) })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(altText, { altText = it; dirty = true }, Modifier.weight(1f), singleLine = true, label = { Text(stringResource(R.string.gps_alt)) })
                    OutlinedTextField(accText, { accText = it; dirty = true }, Modifier.weight(1f), singleLine = true, label = { Text(stringResource(R.string.gps_acc)) })
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { apply() }) { Text(stringResource(R.string.gps_apply)) }
                    OutlinedButton(onClick = { showMap = true }) { Text(stringResource(R.string.gps_map)) }
                    OutlinedButton(onClick = {
                        val clip = ctx.getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
                        if (fromText(clip)) apply() else error = ctx.getString(R.string.gps_paste_bad)
                    }) { Text(stringResource(R.string.gps_paste)) }
                    Box {
                        OutlinedButton(onClick = { places = true }) { Text(stringResource(R.string.gps_places)) }
                        DropdownMenu(places, { places = false }) {
                            for (p in GpsPlaces.ALL) DropdownMenuItem(text = { Text(p.name) }, onClick = {
                                places = false; dirty = false; error = null
                                gps.setFix(GpsFix(p.lat, p.lon, Double.NaN, fix.accuracy), p.name)
                            })
                        }
                    }
                }
                HorizontalDivider()

                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.gps_signal))
                        Text(stringResource(R.string.gps_signal_sub), style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(gps.signal, { gps.setSignal(it) })
                }
                HorizontalDivider()

                Text(stringResource(R.string.gps_move), style = MaterialTheme.typography.labelLarge)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (p in GpsEmu.Pace.entries) FilterChip(pace == p, { pace = p },
                        { Text(stringResource(paceLabel(p)) + " · " + "%.0f".format(Locale.US, p.kmh)) })
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(headingText, { headingText = it }, Modifier.weight(1f), singleLine = true, label = { Text(stringResource(R.string.gps_heading)) })
                    if (!gps.moving) Button(onClick = {
                        val h = headingText.trim().toFloatOrNull()
                        if (h == null || h < 0f || h > 360f) error = ctx.getString(R.string.gps_err_heading)
                        else { error = null; dirty = false; gps.startMoving(h, pace.mps) }
                    }) { Text(stringResource(R.string.gps_start)) }
                    else Button(onClick = { gps.stopMoving() }) { Text(stringResource(R.string.gps_stop)) }
                }
                if (gps.moving) Text(stringResource(R.string.gps_moving, gps.heading.toInt(), "%.1f".format(Locale.US, gps.speed * 3.6f)), style = MaterialTheme.typography.bodySmall)

                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.gps_log), style = MaterialTheme.typography.labelLarge)
                    Row {
                        TextButton(onClick = {
                            val all = gps.entries.joinToString("\n") { "${fmt.format(Date(it.time))} ${it.text}" }
                            ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("GPS log", all))
                        }) { Text(stringResource(R.string.gps_copy)) }
                        TextButton(onClick = { gps.clearLog() }) { Text(stringResource(R.string.gps_clear)) }
                    }
                }
                if (entries.isEmpty()) Text(stringResource(R.string.gps_log_empty), style = MaterialTheme.typography.bodySmall)
                for (e in entries) Text("${fmt.format(Date(e.time))} ${e.text}", fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text(stringResource(R.string.close)) } },
    )

    if (showMap) GpsMapDialog(
        here = fix.lat to fix.lon,
        onUse = { lat, lon -> dirty = false; error = null; gps.setFix(GpsFix(lat, lon, Double.NaN, fix.accuracy), ctx.getString(R.string.gps_log_map)) },
        onDone = { showMap = false },
    )
}

private fun abs(v: Double) = kotlin.math.abs(v)

/**
 * Full-screen map: tap to drop a pin, "Use this location" sends it to the guest at once (the dialog stays open, so the position can be
 * moved again). The blue pin is where the guest is, the red one the point just chosen.
 */
@Composable
private fun GpsMapDialog(here: Pair<Double, Double>, onUse: (Double, Double) -> Unit, onDone: () -> Unit) {
    val state = remember { GpsMapState(here.first, here.second, 4f) }
    var pick by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    var online by remember { mutableStateOf(true) }
    Dialog(onDismissRequest = onDone, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize()) {
                GpsMapView(state, here, pick, online, { lat, lon -> pick = lat to lon })
                Row(Modifier.align(Alignment.TopStart).fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalIconButton(onClick = onDone) { Icon(Icons.Rounded.Close, null) }
                    Text(stringResource(R.string.gps_map_title), Modifier.padding(start = 12.dp), style = MaterialTheme.typography.titleMedium)
                }
                Column(Modifier.align(Alignment.CenterEnd).padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalIconButton(onClick = { state.zoom = (state.zoom + 1f).coerceAtMost(GpsMapState.MAX_ZOOM) }) { Icon(Icons.Rounded.Add, null) }
                    FilledTonalIconButton(onClick = { state.zoom = (state.zoom - 1f).coerceAtLeast(GpsMapState.MIN_ZOOM) }) { Icon(Icons.Rounded.Remove, null) }
                    FilledTonalIconButton(onClick = { state.centerOn(here.first, here.second) }) { Icon(Icons.Rounded.MyLocation, null) }
                }
                Surface(Modifier.align(Alignment.BottomCenter).fillMaxWidth(), tonalElevation = 3.dp) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(pick?.let { stringResource(R.string.gps_map_picked, GpsGeo.format(it.first, it.second)) } ?: stringResource(R.string.gps_map_hint),
                            style = MaterialTheme.typography.bodyMedium)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Button(onClick = { pick?.let { onUse(it.first, it.second) } }, enabled = pick != null) { Text(stringResource(R.string.gps_map_use)) }
                            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.gps_map_online), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(end = 8.dp))
                                Switch(online, { online = it })
                            }
                        }
                        Text(stringResource(if (online) R.string.gps_map_attr_online else R.string.gps_map_attr_offline), fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
