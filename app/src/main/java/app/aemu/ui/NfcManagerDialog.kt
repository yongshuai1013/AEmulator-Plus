/* Added for AEmulator Plus (2026-12-05): emulated NFC manager. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import app.aemu.R
import app.aemu.core.ApduScript
import app.aemu.core.GuestVm
import app.aemu.core.HostNfcState
import app.aemu.core.NdefTools
import app.aemu.core.NfcBridge
import app.aemu.core.NfcLogEntry
import app.aemu.core.NfcMode
import app.aemu.core.NfcTagSource
import app.aemu.core.VirtualKind
import app.aemu.core.VirtualTag
import app.aemu.core.parseHex
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

private enum class Content { TEXT, URL, MIME, HEX }

/**
 * The NFC manager (VM menu, shown while "Emulated NFC" is on). Two modes: Emulated - compose a virtual tag, put it in front of
 * the guest and watch what the guest does with it; Phone NFC - the phone's own reader supplies the tags and the guest talks to
 * the real tag. Either way the log shows the guest's output: NDEF it wrote, commands it sent, messages it pushed.
 */
@Composable
fun NfcManagerDialog(vm: GuestVm, onDone: () -> Unit) {
    val nfc = vm.nfc
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    DisposableEffect(nfc) {
        val l: () -> Unit = { tick++ }
        nfc.addListener(l)
        onDispose { nfc.removeListener(l) }
    }

    var kind by remember { mutableStateOf(VirtualKind.NTAG) }
    var content by remember { mutableStateOf(Content.TEXT) }
    var text by remember { mutableStateOf("Hello from AEmulator") }
    var url by remember { mutableStateOf("https://example.com") }
    var mime by remember { mutableStateOf("text/plain") }
    var mimeBody by remember { mutableStateOf("") }
    var hex by remember { mutableStateOf("") }
    var aar by remember { mutableStateOf("") }
    var uid by remember { mutableStateOf("") }
    var script by remember { mutableStateOf("00A40400 = 9000\n* = 6A82") }
    var error by remember { mutableStateOf<String?>(null) }

    fun buildTag(): NfcTagSource? {
        error = null
        val recs = ArrayList<NdefTools.Rec>()
        var raw: ByteArray? = null
        if (kind == VirtualKind.NTAG || kind == VirtualKind.TYPE4) {
            when (content) {
                Content.TEXT -> recs += NdefTools.text(text)
                Content.URL -> recs += NdefTools.uri(url.trim())
                Content.MIME -> recs += NdefTools.mime(mime.trim(), mimeBody.toByteArray(Charsets.UTF_8))
                Content.HEX -> { raw = parseHex(hex); if (raw == null || NdefTools.parse(raw) == null) { error = ctx.getString(R.string.nfc_err_hex); return null } }
            }
            if (aar.isNotBlank() && raw == null) recs += NdefTools.aar(aar.trim())
        }
        val ndef = if (kind == VirtualKind.NTAG || kind == VirtualKind.TYPE4) (raw ?: NdefTools.message(recs)) else null
        val want = if (kind == VirtualKind.NTAG || kind == VirtualKind.BLANK) 7 else 4
        val id = if (uid.isBlank()) ByteArray(want).also { Random.nextBytes(it); it[0] = if (want == 7) 0x04 else 0x08 }
        else parseHex(uid)?.takeIf { it.size == want } ?: run { error = ctx.getString(R.string.nfc_err_uid, want); return null }
        return VirtualTag(kind, id, ndef, ApduScript(script))
    }

    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    val entries = remember(tick) {   // reading tick here is what makes every bridge change recompose the dialog
        nfc.entries.takeLast(60).reversed() }

    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(stringResource(R.string.m_nfc)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(nfc.mode == NfcMode.EMULATED, { nfc.setMode(NfcMode.EMULATED) }, { Text(stringResource(R.string.nfc_mode_emulated)) })
                    FilterChip(nfc.mode == NfcMode.HOST, { nfc.setMode(NfcMode.HOST) }, { Text(stringResource(R.string.nfc_mode_host)) })
                }
                Text(stringResource(if (nfc.mode == NfcMode.EMULATED) R.string.nfc_mode_emulated_hint else R.string.nfc_mode_host_hint),
                    style = MaterialTheme.typography.bodySmall)

                Text(stringResource(if (nfc.guestLinked) R.string.nfc_guest_linked else R.string.nfc_guest_waiting), style = MaterialTheme.typography.bodySmall)
                if (nfc.guestLinked) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.nfc_guest_adapter))
                    Switch(nfc.guestEnabled ?: true, { nfc.setGuestAdapter(it) })
                }
                HorizontalDivider()

                if (nfc.mode == NfcMode.HOST) {
                    val hs = nfc.hostState
                    Text(stringResource(when (hs) {
                        HostNfcState.NO_HARDWARE -> R.string.nfc_host_none
                        HostNfcState.OFF -> R.string.nfc_host_off
                        HostNfcState.ON -> R.string.nfc_host_on
                    }))
                    if (hs == HostNfcState.OFF) OutlinedButton(onClick = { ctx.startActivity(Intent(Settings.ACTION_NFC_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }) {
                        Text(stringResource(R.string.nfc_open_settings))
                    }
                    if (hs == HostNfcState.OFF) TextButton(onClick = { nfc.refreshHost() }) { Text(stringResource(R.string.retry)) }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.nfc_allow_writes))
                            Text(stringResource(R.string.nfc_allow_writes_sub), style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(nfc.allowHostWrites, { nfc.allowHostWrites = it; tick++ })
                    }
                } else {
                    Text(stringResource(R.string.nfc_tag_type), style = MaterialTheme.typography.labelLarge)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((k, label) in listOf(VirtualKind.NTAG to R.string.nfc_kind_ntag, VirtualKind.TYPE4 to R.string.nfc_kind_type4,
                            VirtualKind.ISODEP to R.string.nfc_kind_isodep, VirtualKind.BLANK to R.string.nfc_kind_blank))
                            FilterChip(kind == k, { kind = k }, { Text(stringResource(label)) })
                    }
                    if (kind == VirtualKind.NTAG || kind == VirtualKind.TYPE4) {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for ((c, label) in listOf(Content.TEXT to R.string.nfc_c_text, Content.URL to R.string.nfc_c_url,
                                Content.MIME to R.string.nfc_c_mime, Content.HEX to R.string.nfc_c_hex))
                                FilterChip(content == c, { content = c }, { Text(stringResource(label)) })
                        }
                        when (content) {
                            Content.TEXT -> OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.nfc_c_text)) })
                            Content.URL -> OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.nfc_c_url)) }, singleLine = true)
                            Content.MIME -> {
                                OutlinedTextField(mime, { mime = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.nfc_c_mime)) }, singleLine = true)
                                OutlinedTextField(mimeBody, { mimeBody = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.nfc_c_payload)) })
                            }
                            Content.HEX -> OutlinedTextField(hex, { hex = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.nfc_c_hex)) },
                                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                        }
                        if (content != Content.HEX) OutlinedTextField(aar, { aar = it }, Modifier.fillMaxWidth(), singleLine = true,
                            label = { Text(stringResource(R.string.nfc_aar)) }, supportingText = { Text(stringResource(R.string.nfc_aar_hint)) })
                    }
                    if (kind == VirtualKind.TYPE4 || kind == VirtualKind.ISODEP) OutlinedTextField(script, { script = it }, Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.nfc_script)) }, supportingText = { Text(stringResource(R.string.nfc_script_hint)) },
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                    OutlinedTextField(uid, { uid = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(R.string.nfc_uid)) },
                        supportingText = { Text(stringResource(R.string.nfc_uid_hint)) })
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { buildTag()?.let { nfc.tap(it) } }, enabled = nfc.guestLinked) { Text(stringResource(R.string.nfc_tap)) }
                        OutlinedButton(onClick = { buildTag()?.let { nfc.presentTag(it) } }, enabled = nfc.guestLinked) { Text(stringResource(R.string.nfc_hold)) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { nfc.beamPeer() }, enabled = nfc.guestLinked) { Text(stringResource(R.string.nfc_beam_out)) }
                        OutlinedButton(onClick = {
                            val recs = when (content) { Content.URL -> NdefTools.uri(url.trim()); Content.MIME -> NdefTools.mime(mime.trim(), mimeBody.toByteArray()); else -> NdefTools.text(text) }
                            nfc.beamReceive(NdefTools.message(listOf(recs)))
                        }, enabled = nfc.guestLinked) { Text(stringResource(R.string.nfc_beam_in)) }
                    }
                }

                nfc.tag?.let { t ->
                    Text(stringResource(R.string.nfc_in_range, t.label, t.uid.joinToString("") { "%02x".format(it) }), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { nfc.removeTag() }) { Text(stringResource(R.string.nfc_remove)) }
                }

                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.nfc_log), style = MaterialTheme.typography.labelLarge)
                    Row {
                        TextButton(onClick = {
                            val all = nfc.entries.joinToString("\n") { "${fmt.format(Date(it.time))} ${arrow(it.kind)} ${it.text}" }
                            ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("NFC log", all))
                        }) { Text(stringResource(R.string.nfc_copy)) }
                        TextButton(onClick = { nfc.clearLog() }) { Text(stringResource(R.string.nfc_clear)) }
                    }
                }
                if (entries.isEmpty()) Text(stringResource(R.string.nfc_log_empty), style = MaterialTheme.typography.bodySmall)
                for (e in entries) Text("${fmt.format(Date(e.time))} ${arrow(e.kind)} ${e.text}", fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                    color = if (e.kind == NfcLogEntry.Kind.FROM_GUEST) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text(stringResource(R.string.close)) } },
    )
}

/** guest -> host (the guest's output) is an arrow to the left, host -> guest (input) to the right */
private fun arrow(k: NfcLogEntry.Kind) = when (k) { NfcLogEntry.Kind.FROM_GUEST -> "<-"; NfcLogEntry.Kind.TO_GUEST -> "->"; NfcLogEntry.Kind.INFO -> "::" }
