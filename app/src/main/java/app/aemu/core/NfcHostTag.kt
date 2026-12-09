/* Added for AEmulator Plus (2026-12-05): emulated NFC. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import android.nfc.FormatException
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.Tag
import android.nfc.TagLostException
import android.nfc.tech.IsoDep
import android.nfc.tech.MifareClassic
import android.nfc.tech.MifareUltralight
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.nfc.tech.NfcA
import android.nfc.tech.NfcB
import android.nfc.tech.NfcBarcode
import android.nfc.tech.NfcF
import android.nfc.tech.NfcV
import android.nfc.tech.TagTechnology
import app.aemu.core.NfcProtocol as N
import java.io.IOException

/**
 * A tag the phone's own NFC reader found, handed to the guest. The guest's operations go to the real tag: connect, transceive
 * and NDEF reads always, NDEF writes only while [allowWrites] says so (the manager's switch, off by default: a guest app is
 * free to overwrite a real card). Making a real tag read-only is never done: it cannot be undone.
 */
class HostTag(
    private val tag: Tag,
    private val allowWrites: () -> Boolean,
    private val note: (String) -> Unit,
) : NfcTagSource {
    override val uid: ByteArray = tag.id ?: ByteArray(0)
    override val techs: List<Int> = tag.techList.mapNotNull { techId(it) }
    override val label: String get() = "Phone tag " + uid.hex()

    private var current: TagTechnology? = null
    private var currentId = 0
    private val ndefAtDiscovery: Triple<ByteArray?, Int, Boolean>? = readNdefInfo()

    private fun techId(name: String) = when (name) {
        NfcA::class.java.name -> N.T_NFC_A; NfcB::class.java.name -> N.T_NFC_B; IsoDep::class.java.name -> N.T_ISO_DEP
        NfcF::class.java.name -> N.T_NFC_F; NfcV::class.java.name -> N.T_NFC_V; Ndef::class.java.name -> N.T_NDEF
        NdefFormatable::class.java.name -> N.T_NDEF_FORMATABLE; MifareClassic::class.java.name -> N.T_MIFARE_CLASSIC
        MifareUltralight::class.java.name -> N.T_MIFARE_ULTRALIGHT; NfcBarcode::class.java.name -> N.T_NFC_BARCODE
        else -> null
    }

    private fun techFor(id: Int): TagTechnology? = when (id) {
        N.T_NFC_A -> NfcA.get(tag); N.T_NFC_B -> NfcB.get(tag); N.T_ISO_DEP -> IsoDep.get(tag); N.T_NFC_F -> NfcF.get(tag)
        N.T_NFC_V -> NfcV.get(tag); N.T_NDEF -> Ndef.get(tag); N.T_NDEF_FORMATABLE -> NdefFormatable.get(tag)
        N.T_MIFARE_CLASSIC -> MifareClassic.get(tag); N.T_MIFARE_ULTRALIGHT -> MifareUltralight.get(tag); N.T_NFC_BARCODE -> NfcBarcode.get(tag)
        else -> null
    }

    /** NDEF message (as read once, at discovery), the tag type and whether it can be written - what Ndef reports. */
    private fun readNdefInfo(): Triple<ByteArray?, Int, Boolean>? {
        val n = Ndef.get(tag) ?: return null
        return try {
            val msg = n.cachedNdefMessage?.toByteArray()
            Triple(msg, ndefType(n.type), n.isWritable)
        } catch (_: Exception) { Triple(null, N.NDEF_TYPE_2, false) }
    }

    private fun ndefType(t: String?) = when (t) {
        Ndef.NFC_FORUM_TYPE_1 -> N.NDEF_TYPE_1; Ndef.NFC_FORUM_TYPE_2 -> N.NDEF_TYPE_2; Ndef.NFC_FORUM_TYPE_3 -> N.NDEF_TYPE_3
        Ndef.NFC_FORUM_TYPE_4 -> N.NDEF_TYPE_4; Ndef.MIFARE_CLASSIC -> N.NDEF_MIFARE_CLASSIC; "com.nxp.ndef.icodesli" -> N.NDEF_ICODE_SLI
        else -> N.NDEF_TYPE_2
    }

    override fun extras(tech: Int): ByteArray = try {
        when (tech) {
            N.T_NFC_A -> NfcA.get(tag).let { BtWriter().bytes((it.atqa ?: ByteArray(2)).copyOf(2)).u8(it.sak.toInt()).build() }
            N.T_NFC_B -> NfcB.get(tag).let { BtWriter().bytes((it.applicationData ?: ByteArray(4)).copyOf(4)).bytes((it.protocolInfo ?: ByteArray(3)).copyOf(3)).build() }
            N.T_ISO_DEP -> IsoDep.get(tag).let { BtWriter().blob8(it.historicalBytes ?: ByteArray(0)).blob8(it.hiLayerResponse ?: ByteArray(0)).build() }
            N.T_NFC_F -> NfcF.get(tag).let { BtWriter().bytes((it.manufacturer ?: ByteArray(8)).copyOf(8)).bytes((it.systemCode ?: ByteArray(2)).copyOf(2)).build() }
            N.T_NFC_V -> NfcV.get(tag).let { BtWriter().u8(it.responseFlags.toInt()).u8(it.dsfId.toInt()).build() }
            N.T_NFC_BARCODE -> BtWriter().i32(NfcBarcode.get(tag).type).build()
            N.T_NDEF -> {
                val info = ndefAtDiscovery
                val max = runCatching { Ndef.get(tag).maxSize }.getOrDefault(0)
                BtWriter().u8(info?.second ?: N.NDEF_TYPE_2).i32(max).u8(if (info?.third == true) N.NDEF_READ_WRITE else N.NDEF_READ_ONLY).blob32(info?.first).build()
            }
            else -> ByteArray(0)
        }
    } catch (e: Exception) { note("tag extras for ${N.techName(tech)}: ${e.message}"); ByteArray(0) }

    @Synchronized private fun ensureConnected(id: Int): TagTechnology? {
        if (current != null && currentId == id && current!!.isConnected) return current
        runCatching { current?.close() }
        val t = techFor(id) ?: return null
        t.connect()
        current = t; currentId = id
        return t
    }

    @Synchronized override fun connect(tech: Int): Int {
        return try {
            if (tech == 0) {
                // reconnect: the technology in use, or the first one the tag offers
                val c = current
                if (c != null) { c.close(); c.connect() } else ensureConnected(techs.firstOrNull() ?: return N.ERR_CONNECT)
            } else ensureConnected(tech) ?: return N.ERR_CONNECT
            N.OK
        } catch (_: TagLostException) { N.ERR_TAGLOST } catch (_: IOException) { N.ERR_CONNECT }
    }

    @Synchronized override fun transceive(data: ByteArray): Pair<Int, ByteArray> {
        val t = current ?: return N.ERR_IO to ByteArray(0)
        return try {
            val out = when (t) {
                is NfcA -> t.transceive(data); is NfcB -> t.transceive(data); is IsoDep -> t.transceive(data); is NfcF -> t.transceive(data)
                is NfcV -> t.transceive(data); is MifareClassic -> t.transceive(data); is MifareUltralight -> t.transceive(data)
                else -> return N.ERR_NOT_SUPPORTED to ByteArray(0)
            }
            N.OK to out
        } catch (_: TagLostException) { N.ERR_TAGLOST to ByteArray(0) }
        catch (e: IllegalArgumentException) { N.ERR_TOO_LONG to ByteArray(0) }
        catch (_: IOException) { N.ERR_IO to ByteArray(0) }
    }

    @Synchronized override fun ndefRead(): ByteArray? = try {
        val n = Ndef.get(tag)
        if (n == null) null else {
            val wasOther = current != null && current !is Ndef
            if (!n.isConnected) n.connect()
            val m = n.ndefMessage?.toByteArray()
            n.close()
            if (wasOther) current = null
            m
        }
    } catch (_: Exception) { ndefAtDiscovery?.first }

    @Synchronized override fun ndefWrite(msg: ByteArray): Int {
        if (!allowWrites()) { note("write to the phone's tag refused (switch it on in the NFC manager)"); return N.ERR_NOT_SUPPORTED }
        return try {
            val n = Ndef.get(tag) ?: return N.ERR_NOT_SUPPORTED
            runCatching { current?.close() }; current = null
            n.connect(); n.writeNdefMessage(NdefMessage(msg)); n.close()
            N.OK
        } catch (_: FormatException) { N.ERR_INVALID } catch (_: TagLostException) { N.ERR_TAGLOST } catch (_: IOException) { N.ERR_WRITE }
    }

    override fun makeReadOnly(): Int { note("making the phone's tag read-only is never done (it cannot be undone)"); return N.ERR_NOT_SUPPORTED }

    @Synchronized override fun format(): Int {
        if (!allowWrites()) { note("format of the phone's tag refused (switch writes on in the NFC manager)"); return N.ERR_NOT_SUPPORTED }
        return try {
            val f = NdefFormatable.get(tag) ?: return N.ERR_NOT_SUPPORTED
            runCatching { current?.close() }; current = null
            f.connect()
            f.format(NdefMessage(NdefRecord(NdefRecord.TNF_EMPTY, null, null, null)))
            f.close()
            N.OK
        } catch (_: IOException) { N.ERR_WRITE } catch (_: FormatException) { N.ERR_INVALID }
    }

    /** Presence check: a connected technology asks the controller whether the tag still answers. */
    @Synchronized override fun present(): Boolean {
        return try {
            var t = current
            if (t == null) {
                val id = techs.firstOrNull { it != N.T_NDEF && it != N.T_NDEF_FORMATABLE } ?: return false
                t = techFor(id) ?: return false
                t.connect()
                current = t; currentId = id
            }
            t.isConnected
        } catch (_: Exception) { false }
    }

    @Synchronized override fun close() { runCatching { current?.close() }; current = null }
}
