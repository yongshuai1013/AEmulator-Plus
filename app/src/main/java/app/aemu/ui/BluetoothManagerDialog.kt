/* Added for AEmulator Plus, 2026-12-05: Bluetooth manager of the emulated adapter. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.aemu.R
import app.aemu.core.BtDevice
import app.aemu.core.BtEmuAddress
import app.aemu.core.BtEmuBackend
import app.aemu.core.BtEmuKind
import app.aemu.core.BtEmuState
import app.aemu.core.BtEmuStore
import app.aemu.core.BtEmuTemplates
import app.aemu.core.BtHex
import app.aemu.core.BtHostStatus
import app.aemu.core.BtProps
import app.aemu.core.BtUuid
import app.aemu.core.FakeCharacteristic
import app.aemu.core.FakeDevice
import app.aemu.core.FakeService
import app.aemu.core.FakeSpp
import app.aemu.core.NotifyPattern
import app.aemu.core.SppMode
import app.aemu.core.SppRule
import java.util.UUID

/** The Bluetooth manager: fake devices, other VMs, and the phone devices handed to the guest. */
@Composable
internal fun BluetoothManagerDialog(emu: BtEmuBackend, requestHostPermission: () -> Unit, onDone: () -> Unit) {
    val store = emu.store
    var rev by remember { mutableIntStateOf(0) }
    DisposableEffect(emu) {
        val a = store.addListener { rev += 1 }
        val b = emu.addPeerListener { rev += 1 }
        onDispose { a.close(); b.close() }
    }
    val revision = rev      // read, so every change recomposes
    check(revision >= 0)
    val state = store.state()
    var tab by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf<FakeDevice?>(null) }

    Dialog(onDismissRequest = onDone, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().padding(8.dp), shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.btm_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = onDone) { Text(stringResource(R.string.btm_close)) }
                }
                TabRow(selectedTabIndex = tab) {
                    listOf(R.string.btm_tab_devices, R.string.btm_tab_vms, R.string.btm_tab_phone, R.string.btm_tab_log).forEachIndexed { i, t ->
                        Tab(selected = tab == i, onClick = { tab = i }, text = { Text(stringResource(t)) })
                    }
                }
                Column(Modifier.weight(1f).padding(top = 8.dp)) {
                    when (tab) {
                        0 -> DevicesTab(emu, state) { editing = it }
                        1 -> VmsTab(emu, state)
                        2 -> PhoneTab(emu, state, requestHostPermission)
                        else -> LogTab(store)
                    }
                }
            }
        }
    }
    editing?.let { d ->
        DeviceEditor(d, isNew = state.device(d.id) == null, onCancel = { editing = null }) { saved ->
            store.update { s ->
                val clean = saved.sanitized()
                s.copy(devices = if (s.device(clean.id) != null) s.devices.map { if (it.id == clean.id) clean else it } else s.devices + clean)
            }
            editing = null
        }
    }
}

@Composable
private fun DevicesTab(emu: BtEmuBackend, state: BtEmuState, edit: (FakeDevice) -> Unit) {
    val store = emu.store
    var menu by remember { mutableStateOf(false) }
    Box1 {
        Button(onClick = { menu = true }, enabled = state.devices.size < BtEmuStore.MAX_DEVICES) { Text(stringResource(R.string.btm_add)) }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            for (t in BtEmuTemplates.all) DropdownMenuItem(text = { Text(stringResource(templateLabel(t.key))) }, onClick = {
                menu = false
                edit(t.build(BtEmuStore.newId(), BtEmuAddress.random()))
            })
        }
    }
    if (state.devices.isEmpty()) Text(stringResource(R.string.btm_empty_devices), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodyMedium)
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
        items(state.devices, key = { it.id }) { d ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(d.name.ifEmpty { "(no name)" }, style = MaterialTheme.typography.titleMedium)
                    Text("${d.address} · ${d.kind.name.lowercase()} · ${d.rssi} dBm", style = MaterialTheme.typography.bodySmall)
                    val n = emu.connectionCount(d.id)
                    if (n > 0) Text(stringResource(R.string.btm_connections, n), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    SwitchRow(R.string.btm_in_range, d.present) { v -> store.update { s -> s.copy(devices = s.devices.map { if (it.id == d.id) it.copy(present = v) else it }) } }
                    SwitchRow(R.string.btm_bonded, d.bonded) { v -> store.update { s -> s.copy(devices = s.devices.map { if (it.id == d.id) it.copy(bonded = v) else it }) } }
                    SwitchRow(R.string.btm_shared, d.shareWithVms) { v -> store.update { s -> s.copy(devices = s.devices.map { if (it.id == d.id) it.copy(shareWithVms = v) else it }) } }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { edit(d) }) { Text(stringResource(R.string.btm_edit)) }
                        TextButton(onClick = { emu.disconnectDevice(d.id) }, enabled = n > 0) { Text(stringResource(R.string.btm_disconnect)) }
                        TextButton(onClick = { store.update { s -> s.copy(devices = s.devices.filter { it.id != d.id }) } }) { Text(stringResource(R.string.btm_delete)) }
                    }
                    PushRow(emu, d)
                }
            }
        }
    }
}

/** Send bytes into the guest's open connections to the device: a GATT notification on the first notifying characteristic, and serial data. */
@Composable
private fun PushRow(emu: BtEmuBackend, d: FakeDevice) {
    if (emu.connectionCount(d.id) == 0) return
    var hex by remember { mutableStateOf("") }
    val bytes = BtHex.parse(hex)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(hex, { hex = it }, Modifier.weight(1f), label = { Text(stringResource(R.string.btm_push)) }, singleLine = true, isError = bytes == null)
        Button(enabled = bytes != null && bytes.isNotEmpty(), onClick = {
            val b = bytes ?: return@Button
            d.services.flatMap { it.characteristics }.filter { it.props and (BtProps.NOTIFY or BtProps.INDICATE) != 0 }.forEach { emu.pushNotification(d.id, it.uuid, b) }
            emu.pushSerial(d.id, null, b)
        }) { Text(">") }
    }
}

@Composable
private fun Box1(content: @Composable () -> Unit) = androidx.compose.foundation.layout.Box { content() }

@Composable
private fun VmsTab(emu: BtEmuBackend, state: BtEmuState) {
    val store = emu.store
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SwitchRow(R.string.btm_vms_visible, state.peersEnabled) { v -> store.update { it.copy(peersEnabled = v) } }
        var name by remember(state.adapterName) { mutableStateOf(state.adapterName) }
        OutlinedTextField(name, { name = it; if (it.isNotBlank()) store.update { s -> s.copy(adapterName = it.take(60)) } }, Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.btm_adapter_name)) }, singleLine = true)
        Text(stringResource(R.string.btm_vms_note), style = MaterialTheme.typography.bodySmall)
        val peers = emu.peerList()
        if (peers.isEmpty()) Text(stringResource(R.string.btm_vms_empty))
        for (p in peers) Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Text("${p.catalog.label} · ${stringResource(R.string.btm_peer_slot, p.slot)}", style = MaterialTheme.typography.titleMedium)
                Text("${p.catalog.adapterName} · ${p.catalog.adapterAddress}", style = MaterialTheme.typography.bodySmall)
                for (d in p.catalog.devices) Text("• ${d.name} (${d.address})", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun PhoneTab(emu: BtEmuBackend, state: BtEmuState, requestPermission: () -> Unit) {
    val status = emu.hostStatus()
    val found = remember { mutableStateMapOf<String, Pair<BtDevice, Int>>() }
    DisposableEffect(status) {
        val h = if (status == BtHostStatus.READY) emu.discoverHost { d, rssi -> found[d.address.uppercase()] = d to rssi } else AutoCloseable { }
        onDispose { h.close() }
    }
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.btm_phone_note), style = MaterialTheme.typography.bodySmall)
        when (status) {
            BtHostStatus.NO_ADAPTER -> Text(stringResource(R.string.btm_phone_no_adapter))
            BtHostStatus.NO_PERMISSION -> { Text(stringResource(R.string.btm_phone_no_permission)); Button(onClick = requestPermission) { Text(stringResource(R.string.btm_grant)) } }
            BtHostStatus.ADAPTER_OFF -> Text(stringResource(R.string.btm_phone_off))
            BtHostStatus.READY -> {
                val paired = emu.hostBonded()
                val pairedAddr = paired.map { it.address.uppercase() }.toSet()
                Text(stringResource(R.string.btm_phone_paired), style = MaterialTheme.typography.titleSmall)
                for (d in paired) HostRow(emu, state, d)
                HorizontalDivider()
                Text(stringResource(R.string.btm_phone_nearby), style = MaterialTheme.typography.titleSmall)
                for ((addr, v) in found.entries.sortedByDescending { it.value.second }) if (addr !in pairedAddr) HostRow(emu, state, v.first, v.second)
            }
        }
    }
}

@Composable
private fun HostRow(emu: BtEmuBackend, state: BtEmuState, d: BtDevice, rssi: Int? = null) {
    val addr = d.address.uppercase()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(addr in state.exposedHost, { on -> emu.store.update { s -> s.copy(exposedHost = if (on) s.exposedHost + addr else s.exposedHost - addr) } })
        Column(Modifier.weight(1f)) {
            Text(d.name.ifEmpty { "(no name)" })
            Text(addr + (rssi?.let { " · $it dBm" } ?: ""), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun LogTab(store: BtEmuStore) {
    val lines = store.logLines()
    Column {
        TextButton(onClick = { store.clearLog() }) { Text(stringResource(R.string.btm_clear)) }
        LazyColumn(reverseLayout = true) { items(lines.reversed()) { Text(it, style = MaterialTheme.typography.bodySmall) } }
    }
}

@Composable
private fun SwitchRow(label: Int, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(label), Modifier.weight(1f)); Switch(value, onChange)
    }
}

private fun templateLabel(key: String) = when (key) {
    "heart_rate" -> R.string.btm_template_heart_rate
    "battery" -> R.string.btm_template_battery
    "device_info" -> R.string.btm_template_device_info
    "uart" -> R.string.btm_template_uart
    "serial" -> R.string.btm_template_serial
    "headset" -> R.string.btm_template_headset
    else -> R.string.btm_template_blank
}

// ---- editor -------------------------------------------------------------------------------------------------------

/** A text field that keeps what was typed and only passes on values that parse; an unparsable one is shown in red. */
@Composable
private fun <T> ParsedField(label: Int, initial: String, parse: (String) -> T?, modifier: Modifier = Modifier.fillMaxWidth(), onValue: (T) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    val ok = parse(text) != null
    OutlinedTextField(text, { text = it; parse(it)?.let(onValue) }, modifier, label = { Text(stringResource(label)) }, singleLine = true, isError = !ok,
        supportingText = if (ok) null else ({ Text(stringResource(R.string.btm_bad_value)) }))
}

private fun hexOpt(s: String): ByteArray? = BtHex.parse(s)
private fun intOpt(s: String): Int? = s.trim().toIntOrNull()

private fun rulesText(r: List<SppRule>) = r.joinToString("\n") { BtHex.format(it.match) + " = " + BtHex.format(it.reply) }
private fun parseRules(t: String): List<SppRule>? {
    val out = ArrayList<SppRule>()
    for (line in t.lines().filter { it.isNotBlank() }) {
        val parts = line.split("=", limit = 2)
        if (parts.size != 2) return null
        out += SppRule(BtHex.parse(parts[0]) ?: return null, BtHex.parse(parts[1]) ?: return null)
    }
    return out
}

@Composable
private fun DeviceEditor(initial: FakeDevice, isNew: Boolean, onCancel: () -> Unit, onSave: (FakeDevice) -> Unit) {
    var d by remember { mutableStateOf(initial) }
    var addressText by remember { mutableStateOf(initial.address) }
    val addressOk = app.aemu.core.BluetoothProtocol.normalizeAddress(addressText) != null
    AlertDialog(onDismissRequest = onCancel,
        title = { Text(d.name.ifEmpty { stringResource(R.string.btm_title) }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(d.name, { d = d.copy(name = it) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.btm_name)) }, singleLine = true)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(addressText, { addressText = it; app.aemu.core.BluetoothProtocol.normalizeAddress(it)?.let { a -> d = d.copy(address = a) } },
                        Modifier.weight(1f), label = { Text(stringResource(R.string.btm_address)) }, singleLine = true, isError = !addressOk)
                    OutlinedButton(onClick = { addressText = BtEmuAddress.random().also { a -> d = d.copy(address = a) } }) { Text(stringResource(R.string.btm_random)) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((k, l) in listOf(BtEmuKind.CLASSIC to R.string.btm_kind_classic, BtEmuKind.LE to R.string.btm_kind_le, BtEmuKind.DUAL to R.string.btm_kind_dual))
                        FilterChip(selected = d.kind == k, onClick = { d = d.copy(kind = k) }, label = { Text(stringResource(l)) })
                }
                ParsedField(R.string.btm_class, "%06X".format(d.deviceClass), { it.trim().removePrefix("0x").toIntOrNull(16) }) { d = d.copy(deviceClass = it) }
                ParsedField(R.string.btm_rssi, d.rssi.toString(), ::intOpt) { d = d.copy(rssi = it) }
                ParsedField(R.string.btm_jitter, d.rssiJitter.toString(), ::intOpt) { d = d.copy(rssiJitter = it) }
                ParsedField(R.string.btm_delay, d.connectDelayMs.toString(), ::intOpt) { d = d.copy(connectDelayMs = it) }
                ParsedField(R.string.btm_mtu, d.maxMtu.toString(), ::intOpt) { d = d.copy(maxMtu = it) }
                SwitchRow(R.string.btm_fail, d.failConnect) { d = d.copy(failConnect = it) }
                SwitchRow(R.string.btm_pairing, d.requirePairing) { d = d.copy(requirePairing = it) }
                SwitchRow(R.string.btm_bonded, d.bonded) { d = d.copy(bonded = it) }
                SwitchRow(R.string.btm_shared, d.shareWithVms) { d = d.copy(shareWithVms = it) }

                HorizontalDivider()
                Text(stringResource(R.string.btm_adv_title), style = MaterialTheme.typography.titleSmall)
                ParsedField(R.string.btm_mfr_id, d.manufacturerId?.toString() ?: "", { if (it.isBlank()) -1 else intOpt(it) }) { d = d.copy(manufacturerId = it.takeIf { v -> v >= 0 }) }
                ParsedField(R.string.btm_mfr_data, BtHex.format(d.manufacturerData), ::hexOpt) { d = d.copy(manufacturerData = it) }
                ParsedField(R.string.btm_tx, d.txPower?.toString() ?: "", { if (it.isBlank()) Int.MIN_VALUE else intOpt(it) }) { d = d.copy(txPower = it.takeIf { v -> v != Int.MIN_VALUE }) }
                ParsedField(R.string.btm_raw_adv, d.rawAdvertisement?.let { BtHex.format(it) } ?: "", ::hexOpt) { d = d.copy(rawAdvertisement = it.takeIf { b -> b.isNotEmpty() }) }

                HorizontalDivider()
                Text(stringResource(R.string.btm_gatt_title), style = MaterialTheme.typography.titleSmall)
                d.services.forEachIndexed { si, svc ->
                    ServiceEditor(svc, { upd -> d = d.copy(services = d.services.toMutableList().also { l -> if (upd == null) l.removeAt(si) else l[si] = upd }) })
                }
                OutlinedButton(onClick = { d = d.copy(services = d.services + FakeService(BtUuid.short(0x1800))) }) { Text(stringResource(R.string.btm_add_service)) }

                HorizontalDivider()
                Text(stringResource(R.string.btm_spp_title), style = MaterialTheme.typography.titleSmall)
                d.spp.forEachIndexed { i, sp ->
                    SppEditor(sp) { upd -> d = d.copy(spp = d.spp.toMutableList().also { l -> if (upd == null) l.removeAt(i) else l[i] = upd }) }
                }
                OutlinedButton(onClick = { d = d.copy(spp = d.spp + FakeSpp(BtUuid.parse(BtUuid.SPP)!!)) }) { Text(stringResource(R.string.btm_add_spp)) }
            }
        },
        confirmButton = { Button(enabled = addressOk, onClick = { onSave(d) }) { Text(stringResource(R.string.btm_save)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.btm_cancel)) } })
}

@Composable
private fun ServiceEditor(svc: FakeService, change: (FakeService?) -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ParsedField(R.string.btm_uuid, svc.uuid.let(BtUuid::label), BtUuid::parse, Modifier.weight(1f)) { change(FakeService(it, svc.characteristics)) }
                TextButton(onClick = { change(null) }) { Text(stringResource(R.string.btm_remove)) }
            }
            svc.characteristics.forEachIndexed { ci, ch ->
                CharEditor(ch) { upd -> change(FakeService(svc.uuid, svc.characteristics.toMutableList().also { l -> if (upd == null) l.removeAt(ci) else l[ci] = upd })) }
            }
            OutlinedButton(onClick = { change(FakeService(svc.uuid, svc.characteristics + FakeCharacteristic(BtUuid.short(0x2A00), BtProps.READ))) }) { Text(stringResource(R.string.btm_add_char)) }
        }
    }
}

@Composable
private fun CharEditor(ch: FakeCharacteristic, change: (FakeCharacteristic?) -> Unit) {
    fun with(props: Int = ch.props, value: ByteArray = ch.value, pattern: NotifyPattern = ch.pattern, interval: Int = ch.intervalMs, size: Int = ch.patternSize,
             react: UUID? = ch.reactTo, rules: List<SppRule> = ch.rules) =
        FakeCharacteristic(ch.uuid, props, value, ch.descriptors, pattern, interval, size, react, rules)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(top = 4.dp)) {
        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            ParsedField(R.string.btm_uuid, BtUuid.label(ch.uuid), BtUuid::parse, Modifier.weight(1f)) { u ->
                change(FakeCharacteristic(u, ch.props, ch.value, ch.descriptors, ch.pattern, ch.intervalMs, ch.patternSize, ch.reactTo, ch.rules)) }
            TextButton(onClick = { change(null) }) { Text(stringResource(R.string.btm_remove)) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((bit, name) in listOf(BtProps.READ to "R", BtProps.WRITE to "W", BtProps.WRITE_NO_RESPONSE to "WNR", BtProps.NOTIFY to "N", BtProps.INDICATE to "I"))
                FilterChip(selected = ch.props and bit != 0, onClick = { change(with(props = ch.props xor bit)) }, label = { Text(name) })
        }
        ParsedField(R.string.btm_value, BtHex.format(ch.value), ::hexOpt) { change(with(value = it)) }
        if (ch.props and (BtProps.NOTIFY or BtProps.INDICATE) != 0) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for ((p, l) in listOf(NotifyPattern.NONE to R.string.btm_pattern_none, NotifyPattern.FIXED to R.string.btm_pattern_fixed,
                    NotifyPattern.COUNTER to R.string.btm_pattern_counter, NotifyPattern.RANDOM to R.string.btm_pattern_random))
                    FilterChip(selected = ch.pattern == p, onClick = { change(with(pattern = p)) }, label = { Text(stringResource(l)) })
            }
            if (ch.pattern != NotifyPattern.NONE) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ParsedField(R.string.btm_interval, ch.intervalMs.toString(), { intOpt(it)?.takeIf { v -> v >= 50 } }, Modifier.weight(1f)) { change(with(interval = it)) }
                ParsedField(R.string.btm_size, ch.patternSize.toString(), { intOpt(it)?.takeIf { v -> v in 1..512 } }, Modifier.weight(1f)) { change(with(size = it)) }
            }
        }
        if (ch.props and (BtProps.WRITE or BtProps.WRITE_NO_RESPONSE) != 0) {
            ParsedField(R.string.btm_react_to, ch.reactTo?.let(BtUuid::label) ?: "", { if (it.isBlank()) UUID(0, 0) else BtUuid.parse(it) }) { change(with(react = it.takeIf { u -> u != UUID(0, 0) })) }
            if (ch.reactTo != null) ParsedField(R.string.btm_rules, rulesText(ch.rules), ::parseRules) { change(with(rules = it)) }
        }
    }
}

@Composable
private fun SppEditor(sp: FakeSpp, change: (FakeSpp?) -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ParsedField(R.string.btm_uuid, sp.uuid.toString(), BtUuid::parse, Modifier.weight(1f)) { change(FakeSpp(it, sp.name, sp.mode, sp.rules, sp.stream, sp.intervalMs)) }
                TextButton(onClick = { change(null) }) { Text(stringResource(R.string.btm_remove)) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for ((m, l) in listOf(SppMode.ECHO to R.string.btm_spp_echo, SppMode.RULES to R.string.btm_spp_rules, SppMode.STREAM to R.string.btm_spp_stream, SppMode.SILENT to R.string.btm_spp_silent))
                    FilterChip(selected = sp.mode == m, onClick = { change(FakeSpp(sp.uuid, sp.name, m, sp.rules, sp.stream, sp.intervalMs)) }, label = { Text(stringResource(l)) })
            }
            if (sp.mode == SppMode.RULES) ParsedField(R.string.btm_rules, rulesText(sp.rules), ::parseRules) { change(FakeSpp(sp.uuid, sp.name, sp.mode, it, sp.stream, sp.intervalMs)) }
            if (sp.mode == SppMode.STREAM) {
                ParsedField(R.string.btm_spp_stream_data, BtHex.format(sp.stream), ::hexOpt) { change(FakeSpp(sp.uuid, sp.name, sp.mode, sp.rules, it, sp.intervalMs)) }
                ParsedField(R.string.btm_interval, sp.intervalMs.toString(), { intOpt(it)?.takeIf { v -> v >= 50 } }) { change(FakeSpp(sp.uuid, sp.name, sp.mode, sp.rules, sp.stream, it)) }
            }
        }
    }
}
