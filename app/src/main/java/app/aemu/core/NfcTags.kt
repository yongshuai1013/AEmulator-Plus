/* Added for AEmulator Plus (2026-12-05): emulated NFC. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import app.aemu.core.NfcProtocol as N
import java.io.ByteArrayOutputStream

/** NDEF building and a one-line summary for the manager's log. Records follow the NFC Forum NDEF 1.0 layout. */
object NdefTools {
    private val URI_PREFIXES = listOf(
        "", "http://www.", "https://www.", "http://", "https://", "tel:", "mailto:", "ftp://anonymous:anonymous@", "ftp://ftp.",
        "ftps://", "sftp://", "smb://", "nfs://", "ftp://", "dav://", "news:", "telnet://", "imap:", "rtsp://", "urn:", "pop:",
        "sip:", "sips:", "tftp:", "btspp://", "btl2cap://", "btgoep://", "tcpobex://", "irdaobex://", "file://",
        "urn:epc:id:", "urn:epc:tag:", "urn:epc:pat:", "urn:epc:raw:", "urn:epc:", "urn:nfc:",
    )
    const val TNF_EMPTY = 0
    const val TNF_WELL_KNOWN = 1
    const val TNF_MIME = 2
    const val TNF_ABSOLUTE_URI = 3
    const val TNF_EXTERNAL = 4

    class Rec(val tnf: Int, val type: ByteArray, val payload: ByteArray, val id: ByteArray = ByteArray(0))

    fun text(text: String, lang: String = "en"): Rec {
        val l = lang.toByteArray(Charsets.US_ASCII).take(63).toByteArray()
        return Rec(TNF_WELL_KNOWN, byteArrayOf('T'.code.toByte()), byteArrayOf(l.size.toByte()) + l + text.toByteArray(Charsets.UTF_8))
    }

    fun uri(uri: String): Rec {
        // longest matching abbreviation, as the NDEF URI record type defines
        var best = 0
        for (i in 1 until URI_PREFIXES.size) if (uri.startsWith(URI_PREFIXES[i]) && URI_PREFIXES[i].length > URI_PREFIXES[best].length) best = i
        return Rec(TNF_WELL_KNOWN, byteArrayOf('U'.code.toByte()), byteArrayOf(best.toByte()) + uri.substring(URI_PREFIXES[best].length).toByteArray(Charsets.UTF_8))
    }

    fun mime(type: String, payload: ByteArray) = Rec(TNF_MIME, type.toByteArray(Charsets.US_ASCII), payload)
    fun external(domainType: String, payload: ByteArray) = Rec(TNF_EXTERNAL, domainType.toByteArray(Charsets.US_ASCII), payload)
    /** Android Application Record: makes Android start (or offer to install) the package. */
    fun aar(pkg: String) = external("android.com:pkg", pkg.toByteArray(Charsets.UTF_8))

    fun message(recs: List<Rec>): ByteArray {
        if (recs.isEmpty()) return message(listOf(Rec(TNF_EMPTY, ByteArray(0), ByteArray(0))))
        val out = ByteArrayOutputStream()
        recs.forEachIndexed { i, r ->
            val short = r.payload.size < 256
            var flags = r.tnf and 7
            if (i == 0) flags = flags or 0x80
            if (i == recs.lastIndex) flags = flags or 0x40
            if (short) flags = flags or 0x10
            if (r.id.isNotEmpty()) flags = flags or 0x08
            out.write(flags)
            out.write(r.type.size)
            if (short) out.write(r.payload.size) else for (s in 3 downTo 0) out.write(r.payload.size ushr (8 * s))
            if (r.id.isNotEmpty()) out.write(r.id.size)
            out.write(r.type); out.write(r.id); out.write(r.payload)
        }
        return out.toByteArray()
    }

    /** Records of a message, or null when the bytes are not well-formed NDEF. */
    fun parse(raw: ByteArray): List<Rec>? {
        val recs = ArrayList<Rec>()
        var p = 0
        try {
            while (p < raw.size) {
                val f = raw[p++].toInt() and 255
                val typeLen = raw[p++].toInt() and 255
                val payLen: Int
                if (f and 0x10 != 0) payLen = raw[p++].toInt() and 255
                else { payLen = ((raw[p].toInt() and 255) shl 24) or ((raw[p + 1].toInt() and 255) shl 16) or ((raw[p + 2].toInt() and 255) shl 8) or (raw[p + 3].toInt() and 255); p += 4 }
                val idLen = if (f and 0x08 != 0) raw[p++].toInt() and 255 else 0
                if (payLen < 0 || p + typeLen + idLen + payLen > raw.size) return null
                val type = raw.copyOfRange(p, p + typeLen); p += typeLen
                val id = raw.copyOfRange(p, p + idLen); p += idLen
                val pay = raw.copyOfRange(p, p + payLen); p += payLen
                recs += Rec(f and 7, type, pay, id)
                if (f and 0x40 != 0) break
            }
        } catch (_: IndexOutOfBoundsException) { return null }
        return if (recs.isEmpty()) null else recs
    }

    fun describe(raw: ByteArray?): String {
        if (raw == null) return "(none)"
        val recs = parse(raw) ?: return "${raw.size} bytes, not valid NDEF"
        return recs.joinToString("; ") { describe(it) }
    }

    fun describe(r: Rec): String = when {
        r.tnf == TNF_EMPTY -> "empty record"
        r.tnf == TNF_WELL_KNOWN && r.type.contentEquals(byteArrayOf('T'.code.toByte())) && r.payload.isNotEmpty() -> {
            val ll = r.payload[0].toInt() and 0x3f
            "text \"" + String(r.payload, 1 + ll, (r.payload.size - 1 - ll).coerceAtLeast(0), Charsets.UTF_8) + "\""
        }
        r.tnf == TNF_WELL_KNOWN && r.type.contentEquals(byteArrayOf('U'.code.toByte())) && r.payload.isNotEmpty() -> {
            val pre = URI_PREFIXES.getOrElse(r.payload[0].toInt() and 255) { "" }
            "uri " + pre + String(r.payload, 1, r.payload.size - 1, Charsets.UTF_8)
        }
        r.tnf == TNF_MIME -> "mime ${String(r.type, Charsets.US_ASCII)} (${r.payload.size} B)"
        r.tnf == TNF_EXTERNAL && String(r.type, Charsets.US_ASCII) == "android.com:pkg" -> "AAR " + String(r.payload, Charsets.UTF_8)
        r.tnf == TNF_EXTERNAL -> "external ${String(r.type, Charsets.US_ASCII)} (${r.payload.size} B)"
        else -> "tnf ${r.tnf} (${r.payload.size} B)"
    }
}

fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 255) }

/** Lenient hex text -> bytes (spaces, colons and 0x prefixes are ignored); null when it is not whole bytes of hex. */
fun parseHex(text: String): ByteArray? {
    val clean = text.replace("0x", "", ignoreCase = true).filter { !it.isWhitespace() && it != ':' && it != ',' && it != '-' }
    if (clean.length % 2 != 0 || clean.any { Character.digit(it, 16) < 0 }) return null
    return ByteArray(clean.length / 2) { ((Character.digit(clean[2 * it], 16) shl 4) or Character.digit(clean[2 * it + 1], 16)).toByte() }
}

/**
 * A tag as the guest sees it. The bridge keeps one at a time (like a phone with a tag held against it); the virtual ones
 * live in the app, the physical one is whatever the phone's own reader found.
 */
interface NfcTagSource {
    val uid: ByteArray
    val label: String
    val techs: List<Int>
    /** the technology's extras, in the layout the guest service decodes (NfcProtocol / guest NfcCore.extrasFor) */
    fun extras(tech: Int): ByteArray
    fun connect(tech: Int): Int
    fun transceive(data: ByteArray): Pair<Int, ByteArray>
    fun ndefRead(): ByteArray?
    fun ndefWrite(msg: ByteArray): Int
    fun makeReadOnly(): Int
    fun format(): Int
    fun present(): Boolean
    fun close()
}

/** EV_TAG payload for [src] under [handle]. */
fun encodeTag(handle: Int, src: NfcTagSource): ByteArray {
    val w = BtWriter().i32(handle).blob8(src.uid).u8(src.techs.size)
    for (t in src.techs) { val e = src.extras(t); w.u8(t).u16(e.size).bytes(e) }
    return w.build()
}

/** What a virtual tag is made of; the manager's tag editor produces one of these. */
enum class VirtualKind(val id: String) {
    /** NTAG215-style Type 2 tag: NfcA + MifareUltralight + Ndef, 540 bytes of memory served through READ / WRITE / FAST_READ / GET_VERSION. */
    NTAG("ntag"),
    /** Type 4 tag: NfcA + IsoDep + Ndef, the NFC Forum Type 4 application (SELECT, READ BINARY, UPDATE BINARY) plus an optional APDU script. */
    TYPE4("type4"),
    /** Bare ISO-DEP card: NfcA + IsoDep, every command answered from the APDU script. */
    ISODEP("isodep"),
    /** Blank Type 2 tag: NfcA + MifareUltralight + NdefFormatable until the guest formats it. */
    BLANK("blank");

    companion object { fun byId(id: String?) = entries.firstOrNull { it.id == id } ?: NTAG }
}

/** APDU script: one "command-hex-prefix = response-hex" per line; the first line whose prefix starts the command answers it. */
class ApduScript(text: String) {
    private val rules = text.lines().mapNotNull { line ->
        val l = line.substringBefore('#').trim()
        val eq = l.indexOf('=')
        if (eq < 0) null else {
            val cmd = if (l.substring(0, eq).trim() == "*") ByteArray(0) else parseHex(l.substring(0, eq))
            val rsp = parseHex(l.substring(eq + 1))
            if (cmd != null && rsp != null) cmd to rsp else null
        }
    }
    fun answer(cmd: ByteArray): ByteArray? = rules.firstOrNull { (p, _) -> cmd.size >= p.size && p.indices.all { cmd[it] == p[it] } }?.second
}

/** A tag that exists only in the app. */
class VirtualTag(
    val kind: VirtualKind,
    uid: ByteArray,
    ndef: ByteArray?,
    private val script: ApduScript = ApduScript(""),
    private val onWrite: (ByteArray) -> Unit = {},
) : NfcTagSource {
    override val uid: ByteArray = uid
    @Volatile private var readOnly = false
    @Volatile private var connected = false

    // Type 2: 135 pages of 4 bytes (NTAG215); Type 4: the NDEF file (2-byte NLEN + message)
    private val mem = ByteArray(540)
    private val t4file = ByteArray(T4_FILE_SIZE)
    private var t4selected = 0           // 0 none, 1 NDEF application, 2 CC file, 3 NDEF file

    init {
        when (kind) {
            VirtualKind.NTAG, VirtualKind.BLANK -> {
                mem[0] = uid[0]; mem[1] = uid[1]; mem[2] = uid[2]
                mem[3] = (0x88 xor uid[0].toInt() xor uid[1].toInt() xor uid[2].toInt()).toByte()
                for (i in 0..3) mem[4 + i] = uid[3 + i]
                mem[8] = (uid[3].toInt() xor uid[4].toInt() xor uid[5].toInt() xor uid[6].toInt()).toByte()
                mem[9] = 0x48
                if (kind == VirtualKind.NTAG) { writeCc(); t2Store(ndef ?: ByteArray(0)) }
            }
            VirtualKind.TYPE4 -> { val m = ndef ?: ByteArray(0); t4file[0] = (m.size ushr 8).toByte(); t4file[1] = m.size.toByte(); m.copyInto(t4file, 2) }
            VirtualKind.ISODEP -> {}
        }
    }

    override val label: String get() = when (kind) {
        VirtualKind.NTAG -> "NTAG215 (Type 2)"; VirtualKind.TYPE4 -> "Type 4 tag"; VirtualKind.ISODEP -> "ISO-DEP card"; VirtualKind.BLANK -> "Blank tag"
    }

    private fun writeCc() { mem[12] = 0xE1.toByte(); mem[13] = 0x10; mem[14] = 0x3E; mem[15] = if (readOnly) 0x0F else 0x00 }
    private val formatted get() = (mem[12].toInt() and 255) == 0xE1

    override val techs: List<Int> get() = when (kind) {
        VirtualKind.NTAG -> listOf(N.T_NFC_A, N.T_MIFARE_ULTRALIGHT, N.T_NDEF)
        VirtualKind.BLANK -> if (formatted) listOf(N.T_NFC_A, N.T_MIFARE_ULTRALIGHT, N.T_NDEF) else listOf(N.T_NFC_A, N.T_MIFARE_ULTRALIGHT, N.T_NDEF_FORMATABLE)
        VirtualKind.TYPE4 -> listOf(N.T_NFC_A, N.T_ISO_DEP, N.T_NDEF)
        VirtualKind.ISODEP -> listOf(N.T_NFC_A, N.T_ISO_DEP)
    }

    override fun extras(tech: Int): ByteArray = when (tech) {
        N.T_NFC_A -> BtWriter().bytes(if (kind == VirtualKind.TYPE4 || kind == VirtualKind.ISODEP) byteArrayOf(0x03, 0x44) else byteArrayOf(0x00, 0x44))
            .u8(if (kind == VirtualKind.TYPE4 || kind == VirtualKind.ISODEP) 0x20 else 0x00).build()
        N.T_ISO_DEP -> BtWriter().blob8(byteArrayOf(0x80.toByte())).blob8(ByteArray(0)).build()
        N.T_NDEF -> {
            val m = ndefRead()
            BtWriter().u8(if (kind == VirtualKind.TYPE4) N.NDEF_TYPE_4 else N.NDEF_TYPE_2)
                .i32(if (kind == VirtualKind.TYPE4) T4_FILE_SIZE - 2 else 492)
                .u8(if (readOnly) N.NDEF_READ_ONLY else N.NDEF_READ_WRITE).blob32(m).build()
        }
        else -> ByteArray(0)
    }

    override fun connect(tech: Int): Int { connected = true; return N.OK }
    override fun present(): Boolean = true
    override fun close() { connected = false }

    // ---- NDEF ------------------------------------------------------------------------------------------------

    override fun ndefRead(): ByteArray? = when (kind) {
        VirtualKind.TYPE4 -> { val n = ((t4file[0].toInt() and 255) shl 8) or (t4file[1].toInt() and 255); if (n in 0..(T4_FILE_SIZE - 2)) t4file.copyOfRange(2, 2 + n) else null }
        VirtualKind.NTAG, VirtualKind.BLANK -> if (formatted) t2Load() else null
        VirtualKind.ISODEP -> null
    }

    override fun ndefWrite(msg: ByteArray): Int {
        if (readOnly) return N.ERR_WRITE
        return when (kind) {
            VirtualKind.TYPE4 -> if (msg.size > T4_FILE_SIZE - 2) N.ERR_INVALID else {
                t4file.fill(0); t4file[0] = (msg.size ushr 8).toByte(); t4file[1] = msg.size.toByte(); msg.copyInto(t4file, 2); onWrite(msg); N.OK
            }
            VirtualKind.NTAG, VirtualKind.BLANK -> if (!formatted) N.ERR_IO else if (!t2Store(msg)) N.ERR_INVALID else { onWrite(msg); N.OK }
            VirtualKind.ISODEP -> N.ERR_NOT_SUPPORTED
        }
    }

    override fun makeReadOnly(): Int {
        if (kind == VirtualKind.ISODEP) return N.ERR_NOT_SUPPORTED
        readOnly = true
        if (kind != VirtualKind.TYPE4) { mem[10] = 0xFF.toByte(); mem[11] = 0xFF.toByte(); writeCc() }
        return N.OK
    }

    override fun format(): Int {
        if (kind != VirtualKind.BLANK) return N.ERR_NOT_SUPPORTED
        if (readOnly) return N.ERR_WRITE
        if (!formatted) { writeCc(); t2Store(ByteArray(0)) }
        return N.OK
    }

    private fun t2Load(): ByteArray? {
        var p = 16
        while (p < mem.size) {
            when (mem[p].toInt() and 255) {
                0x00 -> p++
                0xFE -> return null
                else -> {
                    val tag = mem[p].toInt() and 255
                    var len = mem[p + 1].toInt() and 255
                    var at = p + 2
                    if (len == 0xFF) { len = ((mem[p + 2].toInt() and 255) shl 8) or (mem[p + 3].toInt() and 255); at = p + 4 }
                    if (at + len > mem.size) return null
                    if (tag == 0x03) return mem.copyOfRange(at, at + len)
                    p = at + len
                }
            }
        }
        return null
    }

    private fun t2Store(msg: ByteArray): Boolean {
        val header = if (msg.size < 0xFF) 2 else 4
        if (16 + header + msg.size + 1 > 16 + 496) return false
        mem.fill(0, 16, 16 + 496)
        mem[16] = 0x03
        if (msg.size < 0xFF) mem[17] = msg.size.toByte() else { mem[17] = 0xFF.toByte(); mem[18] = (msg.size ushr 8).toByte(); mem[19] = msg.size.toByte() }
        msg.copyInto(mem, 16 + header)
        mem[16 + header + msg.size] = 0xFE.toByte()
        return true
    }

    // ---- raw commands ----------------------------------------------------------------------------------------

    override fun transceive(data: ByteArray): Pair<Int, ByteArray> {
        if (!connected) return N.ERR_IO to ByteArray(0)
        return when (kind) {
            VirtualKind.NTAG, VirtualKind.BLANK -> type2(data)
            VirtualKind.TYPE4 -> script.answer(data)?.let { N.OK to it } ?: type4(data)
            VirtualKind.ISODEP -> N.OK to (script.answer(data) ?: byteArrayOf(0x6D, 0x00))
        }
    }

    private val pages get() = mem.size / 4

    private fun type2(c: ByteArray): Pair<Int, ByteArray> {
        if (c.isEmpty()) return N.ERR_IO to ByteArray(0)
        val fail = N.ERR_IO to ByteArray(0)
        return when (c[0].toInt() and 255) {
            0x30 -> {                                           // READ: four pages from a page, wrapping at the end
                if (c.size != 2) return fail
                val pg = c[1].toInt() and 255
                if (pg >= pages) return fail
                N.OK to ByteArray(16) { mem[((pg * 4) + it) % mem.size] }
            }
            0x3A -> {                                           // FAST_READ start..end
                if (c.size != 3) return fail
                val s = c[1].toInt() and 255; val e = c[2].toInt() and 255
                if (e < s || e >= pages) return fail
                N.OK to mem.copyOfRange(s * 4, (e + 1) * 4)
            }
            0xA2 -> {                                           // WRITE one page
                if (c.size != 6) return fail
                val pg = c[1].toInt() and 255
                val locked = readOnly && pg >= 3
                if (pg < 2 || pg >= pages - 5 || locked) return fail
                if (pg == 3) for (i in 0..3) mem[12 + i] = (mem[12 + i].toInt() or c[2 + i].toInt()).toByte()   // the capability container is one-time programmable
                else for (i in 0..3) mem[pg * 4 + i] = c[2 + i]
                if (pg >= 4) t2Load()?.let(onWrite)
                N.OK to byteArrayOf(0x0A)
            }
            0x60 -> N.OK to byteArrayOf(0x00, 0x04, 0x04, 0x02, 0x01, 0x00, 0x11, 0x03)      // GET_VERSION: NTAG215
            0x39 -> N.OK to ByteArray(3)                                                     // READ_CNT
            0x3C -> N.OK to ByteArray(32)                                                    // READ_SIG
            0x50 -> N.ERR_TAGLOST to ByteArray(0)                                            // HLTA
            else -> fail
        }
    }

    private fun type4(c: ByteArray): Pair<Int, ByteArray> {
        val ok = byteArrayOf(0x90.toByte(), 0x00)
        fun sw(a: Int, b: Int) = N.OK to byteArrayOf(a.toByte(), b.toByte())
        if (c.size < 4) return sw(0x67, 0x00)
        val ins = c[1].toInt() and 255
        val p1 = c[2].toInt() and 255; val p2 = c[3].toInt() and 255
        return when (ins) {
            0xA4 -> {                                           // SELECT
                val lc = if (c.size > 5) c[4].toInt() and 255 else 0
                val body = if (c.size >= 5 + lc) c.copyOfRange(5, 5 + lc) else ByteArray(0)
                when {
                    p1 == 0x04 && body.contentEquals(T4_AID) -> { t4selected = 1; N.OK to ok }
                    p1 == 0x00 && t4selected >= 1 && body.contentEquals(byteArrayOf(0xE1.toByte(), 0x03)) -> { t4selected = 2; N.OK to ok }
                    p1 == 0x00 && t4selected >= 1 && body.contentEquals(byteArrayOf(0xE1.toByte(), 0x04)) -> { t4selected = 3; N.OK to ok }
                    else -> sw(0x6A, 0x82)
                }
            }
            0xB0 -> {                                           // READ BINARY
                val off = (p1 shl 8) or p2
                val le = (if (c.size > 4) c[4].toInt() and 255 else 0).let { if (it == 0) 256 else it }
                val file = when (t4selected) { 2 -> t4cc(); 3 -> t4file; else -> return sw(0x69, 0x86) }
                if (off > file.size) return sw(0x6B, 0x00)
                N.OK to (file.copyOfRange(off, minOf(file.size, off + le)) + ok)
            }
            0xD6 -> {                                           // UPDATE BINARY
                if (t4selected != 3) return sw(0x69, 0x86)
                if (readOnly) return sw(0x69, 0x82)
                val off = (p1 shl 8) or p2
                val lc = c[4].toInt() and 255
                if (c.size < 5 + lc || off + lc > t4file.size) return sw(0x6B, 0x00)
                c.copyOfRange(5, 5 + lc).copyInto(t4file, off)
                ndefRead()?.let(onWrite)
                N.OK to ok
            }
            else -> sw(0x6D, 0x00)
        }
    }

    private fun t4cc() = byteArrayOf(0x00, 0x0F, 0x20, 0x00, 0x3B, 0x00, 0x34, 0x04, 0x06, 0xE1.toByte(), 0x04,
        (T4_FILE_SIZE ushr 8).toByte(), T4_FILE_SIZE.toByte(), 0x00, if (readOnly) 0xFF.toByte() else 0x00)

    companion object {
        private const val T4_FILE_SIZE = 2048
        private val T4_AID = byteArrayOf(0xD2.toByte(), 0x76, 0x00, 0x00, 0x85.toByte(), 0x01, 0x01)
    }
}
