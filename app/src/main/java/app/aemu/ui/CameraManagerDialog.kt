/* Added for AEmulator Plus, 2026-12-06: camera manager (what each guest camera is fed with). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.aemu.R
import app.aemu.core.CamFit
import app.aemu.core.CamMedia
import app.aemu.core.CamMediaKind
import app.aemu.core.CamOrigin
import app.aemu.core.CamRoute
import app.aemu.core.CameraEmuImport
import app.aemu.core.CameraEmuState
import app.aemu.core.CameraEmuStore
import app.aemu.core.GuestVm
import app.aemu.core.HostCameraBridge
import kotlinx.coroutines.delay

/** One thing a guest camera can be fed with, as the picker lists it. */
private class SourceOption(val label: String, val route: CamRoute)

/**
 * The camera manager: for each camera the guest sees, pick another phone camera (front and rear swapped...), a picture, a video
 * or the test pattern. What the guest is told about its cameras never changes; see [HostCameraBridge].
 */
@Composable
internal fun CameraManagerDialog(vm: GuestVm, requestHostPermission: () -> Unit, onDone: () -> Unit) {
    val store = vm.cameraEmu
    val ctx = LocalContext.current
    var rev by remember { mutableIntStateOf(0) }
    DisposableEffect(store) {
        val a = store.addListener { rev += 1 }
        onDispose { a.close() }
    }
    // the "in use" marks and the permission follow what the guest and the person do meanwhile
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1000); tick += 1 } }
    check(rev >= 0 && tick >= 0)
    val state = store.state()
    val hasPermission = ctx.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    var tab by remember { mutableIntStateOf(0) }

    var importing by remember { mutableStateOf(false) }
    var importError by remember { mutableStateOf<String?>(null) }
    // the camera that gets the file once it has been added (picked from a camera's source list), null from the Media tab
    var pendingCamera by remember { mutableStateOf<Int?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = pendingCamera; pendingCamera = null
        if (uri != null) {
            importing = true; importError = null
            Thread {
                val result = CameraEmuImport.import(ctx.applicationContext, store, uri)
                Handler(Looper.getMainLooper()).post {
                    importing = false
                    result.onSuccess { m ->
                        store.log("added ${m.name}")
                        if (target != null) store.update { s -> s.withRoute(target, s.route(target).copy(origin = if (m.kind == CamMediaKind.IMAGE) CamOrigin.IMAGE else CamOrigin.VIDEO, mediaId = m.id, hostLens = CamRoute.OWN)) }
                    }.onFailure { e -> importError = e.message ?: e.toString(); store.log("could not add the file: ${e.message}") }
                }
            }.start()
        }
    }
    val pick = { camera: Int? -> pendingCamera = camera; picker.launch(arrayOf("image/*", "video/*")) }

    Dialog(onDismissRequest = onDone, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().padding(8.dp), shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.cm_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = onDone) { Text(stringResource(R.string.cm_close)) }
                }
                TabRow(selectedTabIndex = tab) {
                    listOf(R.string.cm_tab_cameras, R.string.cm_tab_media, R.string.cm_tab_log).forEachIndexed { i, t ->
                        Tab(selected = tab == i, onClick = { tab = i }, text = { Text(stringResource(t)) })
                    }
                }
                Column(Modifier.weight(1f).padding(top = 8.dp)) {
                    when (tab) {
                        0 -> CamerasTab(vm, state, hasPermission, tick, requestHostPermission, pick)
                        1 -> MediaTab(store, state, importing, importError, pick)
                        else -> LogTab(store)
                    }
                }
            }
        }
    }
}

@Composable
private fun CamerasTab(vm: GuestVm, state: CameraEmuState, hasPermission: Boolean, refresh: Int, requestHostPermission: () -> Unit, pick: (Int?) -> Unit) {
    val store = vm.cameraEmu
    val guest = vm.guestCameras()
    val host = vm.hostCameraLenses()
    check(refresh >= 0)
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.cm_note), style = MaterialTheme.typography.bodySmall)
        if (guest.isEmpty()) { Text(stringResource(R.string.cm_no_cameras)); return@Column }
        val rear = guest.firstOrNull { it.facing == 0 }; val front = guest.firstOrNull { it.facing == 1 }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = rear != null && front != null, onClick = {
                if (rear == null || front == null) return@Button
                if (!hasPermission) requestHostPermission()
                store.update { s -> s.withRoute(rear.index, CamRoute(hostLens = front.index)).withRoute(front.index, CamRoute(hostLens = rear.index)) }
                store.log("swapped the front and rear cameras")
            }) { Text(stringResource(R.string.cm_swap)) }
            OutlinedButton(enabled = state.routes.isNotEmpty(), onClick = { store.update { it.copy(routes = emptyMap()) }; store.log("all cameras back to their own") }) { Text(stringResource(R.string.cm_reset)) }
        }
        for (cam in guest) CameraCard(cam, vm.cameraStreaming(cam.index), state, host, hasPermission, store, requestHostPermission, pick)
        if (state.routes.values.any { it.origin == CamOrigin.HOST && (it.hostLens != CamRoute.OWN || it.mirror) })
            Text(stringResource(R.string.cm_swapped_note), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun CameraCard(cam: HostCameraBridge.GuestCameraInfo, streaming: Boolean, state: CameraEmuState, host: List<HostCameraBridge.HostLensInfo>,
                       hasPermission: Boolean, store: CameraEmuStore, requestHostPermission: () -> Unit, pick: (Int?) -> Unit) {
    val route = state.route(cam.index)
    val facing = stringResource(if (cam.facing == 0) R.string.cm_rear else R.string.cm_front)
    val options = buildList {
        add(SourceOption(stringResource(R.string.cm_source_own), CamRoute()))
        for (h in host) if (h.index != cam.index) add(SourceOption(
            stringResource(R.string.cm_source_lens, h.index, stringResource(if (h.facing == 0) R.string.cm_rear else R.string.cm_front), "%.1f".format(java.util.Locale.ROOT, h.megapixels)),
            CamRoute(hostLens = h.index)))
        for (m in state.media) add(SourceOption(
            stringResource(if (m.kind == CamMediaKind.IMAGE) R.string.cm_source_image else R.string.cm_source_video, m.name),
            CamRoute(origin = if (m.kind == CamMediaKind.IMAGE) CamOrigin.IMAGE else CamOrigin.VIDEO, mediaId = m.id)))
        add(SourceOption(stringResource(R.string.cm_source_pattern), CamRoute(origin = CamOrigin.PATTERN)))
    }
    fun same(o: CamRoute) = o.origin == route.origin && o.mediaId == route.mediaId &&
        (route.origin != CamOrigin.HOST || o.hostLens == (if (route.hostLens == cam.index) CamRoute.OWN else route.hostLens))
    val current = options.firstOrNull { same(it.route) }?.label ?: stringResource(R.string.cm_source_missing)
    var menu by remember { mutableStateOf(false) }
    fun set(r: CamRoute) = store.update { it.withRoute(cam.index, r) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.cm_camera_title, cam.index, facing), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.cm_reports, cam.picture.toString(), cam.preview.toString(), cam.fps, cam.orientation), style = MaterialTheme.typography.bodySmall)
            if (streaming) Text(stringResource(R.string.cm_streaming), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            Text(stringResource(R.string.cm_source), style = MaterialTheme.typography.labelMedium)
            androidx.compose.foundation.layout.Box {
                OutlinedButton(onClick = { menu = true }, modifier = Modifier.fillMaxWidth()) { Text(current, maxLines = 1) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    for (o in options) DropdownMenuItem(text = { Text(o.label) }, onClick = {
                        menu = false
                        if (o.route.origin == CamOrigin.HOST && !hasPermission) requestHostPermission()
                        // the placement settings stay with the camera (a phone camera is upright already, so they are reset for it)
                        set(if (o.route.origin == CamOrigin.HOST) o.route.copy(mirror = route.mirror) else o.route.copy(fit = route.fit, rotation = route.rotation, mirror = route.mirror))
                    })
                    DropdownMenuItem(text = { Text(stringResource(R.string.cm_source_import)) }, onClick = { menu = false; pick(cam.index) })
                }
            }
            if (route.origin == CamOrigin.HOST && !hasPermission) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.cm_perm_note), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = requestHostPermission) { Text(stringResource(R.string.cm_grant)) }
                }
            }
            if (route.isStatic) {
                Text(stringResource(R.string.cm_fit), style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = route.fit == CamFit.FILL, onClick = { set(route.copy(fit = CamFit.FILL)) }, label = { Text(stringResource(R.string.cm_fit_fill)) })
                    FilterChip(selected = route.fit == CamFit.FIT, onClick = { set(route.copy(fit = CamFit.FIT)) }, label = { Text(stringResource(R.string.cm_fit_fit)) })
                }
                Text(stringResource(R.string.cm_rotation), style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (deg in listOf(0, 90, 180, 270)) FilterChip(selected = route.rotation == deg, onClick = { set(route.copy(rotation = deg)) }, label = { Text("$deg°") })
                }
            }
            SwitchRow(R.string.cm_mirror, route.mirror) { set(route.copy(mirror = it)) }
        }
    }
}

@Composable
private fun MediaTab(store: CameraEmuStore, state: CameraEmuState, importing: Boolean, error: String?, pick: (Int?) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.cm_media_note), style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { pick(null) }, enabled = !importing && state.media.size < CameraEmuStore.MAX_MEDIA) { Text(stringResource(R.string.cm_add_media)) }
            if (importing) Text(stringResource(R.string.cm_import_busy))
        }
        error?.let { Text(stringResource(R.string.cm_import_fail, it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        if (state.media.isEmpty()) Text(stringResource(R.string.cm_empty_media), style = MaterialTheme.typography.bodyMedium)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(state.media, key = { it.id }) { m -> MediaCard(store, state, m) }
        }
    }
}

@Composable
private fun MediaCard(store: CameraEmuStore, state: CameraEmuState, m: CamMedia) {
    val users = state.routes.filterValues { it.mediaId == m.id }.keys.sorted()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(m.name.ifEmpty { "(no name)" }, style = MaterialTheme.typography.titleMedium)
            Text("${stringResource(if (m.kind == CamMediaKind.IMAGE) R.string.cm_kind_image else R.string.cm_kind_video)} · ${"%.1f".format(java.util.Locale.ROOT, m.bytes / 1048576.0)} MB", style = MaterialTheme.typography.bodySmall)
            if (users.isNotEmpty()) Text(stringResource(R.string.cm_used_by, users.joinToString(", ")), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            TextButton(onClick = { store.removeMedia(m.id); store.log("removed ${m.name}") }) { Text(stringResource(R.string.cm_delete)) }
        }
    }
}

@Composable
private fun LogTab(store: CameraEmuStore) {
    val lines = store.logLines()
    Column {
        TextButton(onClick = { store.clearLog() }) { Text(stringResource(R.string.cm_clear)) }
        LazyColumn(reverseLayout = true) { items(lines.reversed()) { Text(it, style = MaterialTheme.typography.bodySmall) } }
    }
}

@Composable
private fun SwitchRow(label: Int, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(label), Modifier.weight(1f)); Switch(value, onChange)
    }
}
