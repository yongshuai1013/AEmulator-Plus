/* Modified for AEmulator Super Plus, 2026-10-11: configurable SIM card, empty SIM slot.
 * Modified for AEmulator Super Plus, 2026-10-23: CDMA modem mode.
 * Modified for AEmulator Plus, 2026-10-25: wireless emergency alerts.
 * Modified for AEmulator Plus, 2026-12-07: second SIM slot on Android 8-13 (second radio HAL instance, slot2; HIDL and AIDL). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import android.net.LocalSocket
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.DataInputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections

/**
 * Fake modem behind /dev/socket/rild — the same idea as the SDK emulator's reference RIL.
 *
 * Telephony sees a ready SIM, a registered UMTS network and one data connection (rmnet0). That is what
 * makes ConnectivityService report "mobile: CONNECTED": the guest's sockets already reach the internet
 * through the phone (qemu user mode), but apps check the active network first and refuse to go online.
 * The operator is taken from the firmware's own apns-conf.xml so the framework finds an APN for it.
 *
 * Response layouts follow the guest's RIL.java: RIL v6 parcels for 4.x, the string lists of 2.3.
 * Extra trailing fields are harmless — Parcel reads past the end as zero/null.
 *
 * With [cdma] the same modem speaks CDMA (see [CdmaMode]): 1x / EV-DO registration with the CDMA state layout, CDMA
 * signal levels, MEID / ESN, the CDMA subscription (MDN / MIN / SID / NID) and CDMA short messages. [lteOnCdma] says
 * that the firmware is an LTE-on-CDMA device: voice stays 1x, data may be LTE, the SIM carries the subscription.
 */
class RilStub(
    private val paths: VmPaths,
    private val log: (String) -> Unit,
    private val imei: String = VmSettings.DEFAULT_IMEI,
    private val api: Int = 19,
    private val baseband: String = VmSettings.defaultBaseband(api),
    networkType: Int = NetworkType.DEFAULT,
    private val sim: SimCard = SimCard(),
    /** CDMA modem instead of GSM */
    val cdma: Boolean = false,
    /** CDMA on an LTE-on-CDMA firmware (voice 1x, data up to LTE, subscription from the SIM) */
    val lteOnCdma: Boolean = false,
    val modernHal: Boolean = false,
    private val slot: Int = 0,
) {
    @Volatile var answered = 0L
        private set

    private val socketName = if (slot == 0) "rild" else "rild${slot + 1}"
    private val server = UnixServer(paths.socket(socketName), socketName) { c -> serveOne(c) }
    private val radioStateFile = File(paths.bin, if (slot == 0) "radio-on-state" else "radio-on-state-${slot + 1}")
    /** the SIM as the modem reports it; blank settings resolve to the firmware's APN operator */
    private val card: SimCards.Resolved by lazy { SimCards.resolve(sim, SimApns.automaticOperator(paths.root), slot) }
    private val operator: Pair<String, String> get() = card.mcc to card.mnc
    private val simFiles: LegacySimIo.Files by lazy {
        LegacySimIo.Files(SimCards.efIccid(card.iccid), SimCards.efSpn(card.operator), SimCards.efMsisdn(card.number), SimCards.efAd(card.mnc))
    }
    /** Samsung's RIL.java reads an extra call type int (CallDetails) around isVoicePrivacy, on 2.3.6 and 4.x alike */
    private val samsung: Boolean by lazy {
        runCatching { File(paths.root, "system/build.prop").readText().lowercase().contains("ro.product.manufacturer=samsung") }
            .getOrDefault(false)
    }

    /**
     * Modified for AEmulator Plus, 2026-11-26: a custom RIL class (CyanogenMod's SamsungExynos4RIL, set by ro.telephony.ril_class)
     * parses the call list with the stock AOSP RIL.responseCallList, which has no Samsung call type int. With the extra int
     * every field after isVoicePrivacy shifted by one: the number was read as an empty string, the presentation came out as
     * the first characters of the real number ("illegal presentation 3211307") and GET_CURRENT_CALLS failed on every poll,
     * so a ringing call never reached the phone app. Stock Samsung firmware has no such property and keeps the extra int.
     */
    private val aospCallList: Boolean by lazy {
        listOf("system/build.prop", "default.prop", "system/default.prop", "system/system.prop", "system/etc/system.prop", "vendor/build.prop")
            .any { f ->
                runCatching { File(paths.root, f).readLines() }.getOrDefault(emptyList())
                    .any { it.trim().startsWith("ro.telephony.ril_class=") && it.substringAfter('=').trim().isNotEmpty() }
            }
    }

    /** radio technology reported in the voice/data registration state (ServiceState.RIL_RADIO_TECHNOLOGY_*) */
    @Volatile var networkType: Int = NetworkType.sanitize(networkType, api, cdma, lteOnCdma, modernHal)
        private set

    /** Changes the reported network on the fly: telephony is told to poll the registration state again. False when telephony is not up. */
    fun setNetworkType(tech: Int): Boolean {
        val next = NetworkType.sanitize(tech, api, cdma, lteOnCdma, modernHal)
        val legacy = out

        networkType = next
        preferredNetwork = if (cdma) if (next == NetworkType.LTE) 8 else 4 else NetworkType.preferredMode(next)
        if (modernHal && halSend("rat $next")) return true
        if (legacy == null) return false
        unsol(legacy, UNSOL_RESPONSE_VOICE_NETWORK_STATE_CHANGED, ByteArray(0))
        return true
    }

    /** [second]: the modem of the second SIM slot; the radio config HAL answers its slot queries (slots=2, the second card) from this file */
    fun halConfig(secbridge: Boolean, second: RilStub? = null): String {
        fun hex(b: ByteArray?) = b?.joinToString("") { "%02x".format(it) }.orEmpty()
        val numeric = card.mcc + card.mnc
        return buildString {
            append("sim=").append(if (sim.present) 1 else 0).append('\n')
            append("up=").append(if (registered) 1 else 0).append('\n')
            append("rat=").append(networkType).append('\n')
            append("imsi=").append(card.imsi).append('\n')
            append("iccid=").append(card.iccid).append('\n')
            append("mcc=").append(card.mcc).append('\n')
            append("mnc=").append(card.mnc).append('\n')
            append("numeric=").append(numeric).append('\n')
            append("operator=").append(card.operator).append('\n')
            append("short=").append(card.operator.take(8)).append('\n')
            append("imei=").append(imei).append('\n')
            append("imeisv=").append(IMEISV).append('\n')
            append("baseband=").append(baseband).append('\n')
            append("ef_iccid=").append(hex(simFiles.iccid)).append('\n')
            append("ef_spn=").append(hex(simFiles.spn)).append('\n')
            append("ef_msisdn=").append(hex(simFiles.msisdn)).append('\n')
            append("ef_ad=").append(hex(simFiles.ad)).append('\n')
            append("secbridge=").append(if (secbridge) 1 else 0).append('\n')
            if (second != null) {
                append("slots=2\n")
                append("sim2=").append(if (second.sim.present) 1 else 0).append('\n')
                append("iccid2=").append(second.card.iccid).append('\n')
                append("ef_iccid2=").append(hex(second.simFiles.iccid)).append('\n')
            }
        }
    }

    /** technology of the voice registration: with LTE on CDMA voice is always 1x, data follows [networkType]; a plain CDMA or GSM modem has one */
    private val voiceTech: Int get() = if (cdma && lteOnCdma) NetworkType.ONE_X_RTT else networkType

    /** a plain CDMA phone registers on the network with no card (its subscription is in the modem's NV) */
    private val registered: Boolean get() = sim.present || (cdma && !lteOnCdma)

    /** operator of the SIM as the guest sees it (MCC+MNC, name): the home operator of a plain CDMA phone */
    val operatorNumeric: String get() = card.mcc + card.mnc
    val operatorName: String get() = card.operator
    internal val simIccid: String get() = card.iccid

    fun ensureDataApn() {
        if (sim.present) SimApns.ensureDefault(paths.root, api, card.mcc, card.mnc, log)
    }

    private val meid: String by lazy { CdmaMode.meid(imei) }
    private val esn: String by lazy { CdmaMode.esn(meid) }
    /** RIL_REQUEST_CDMA_GET_SUBSCRIPTION_SOURCE: 0 = RUIM / SIM, 1 = modem NV. An LTE-on-CDMA phone takes the SIM, a plain one needs no card. */
    private val cdmaSubscriptionSource: Int get() = if (lteOnCdma) 0 else 1
    @Volatile private var preferredNetwork: Int = if (cdma) {
        if (this.networkType == NetworkType.LTE) 8 else 4
    } else NetworkType.preferredMode(this.networkType)
    private val smsIds = java.util.concurrent.atomic.AtomicInteger((System.nanoTime() and 0x7fff).toInt())
    /** serial number of the next alert: every alert needs a new one or the guest drops it as a repeat */
    private val alertIds = java.util.concurrent.atomic.AtomicInteger((System.nanoTime() and 0x3ff).toInt())

    // the radio HAL service of the second slot (a second instance of the same program, started with the argument 2) has its own socket
    private val halSocketName = if (slot == 0) "aemu-radio" else "aemu-radio${slot + 1}"
    private val halServer = UnixServer(paths.socket(halSocketName), halSocketName) { c -> serveHal(c) }
    @Volatile private var halOut: OutputStream? = null

    private fun serveHal(c: LocalSocket) {
        val o = c.outputStream
        val buf = ByteArray(256)
        val ins = c.inputStream

        halOut = o
        log("radio: HAL service connected" + if (slot == 0) "" else " (SIM slot ${slot + 1})")
        try {
            if (modernHal) halSend("rat $networkType")
            while (true) {
                val n = try { ins.read(buf) } catch (e: Exception) { -1 }
                if (n < 0) break
            }
        } finally {
            if (halOut === o) halOut = null
        }
    }

    private fun halSend(line: String): Boolean {
        val o = halOut ?: return false
        return runCatching { synchronized(o) { o.write((line + "\n").toByteArray()); o.flush() } }.isSuccess
    }

    fun serve(): Boolean {
        if (api >= 26) halServer.start(log)
        return server.start(log)
    }
    fun stop() {
        if (api >= 26) halServer.stop()
        server.stop()
    }


    /**
     * RIL_RadioState for "radio on". AOSP 4.0+ has ON = 10, but Samsung's 4.0.x RIL.java stops at the 2.3 list and throws
     * "Unrecognized RIL_RadioState: 10" (GT-I9300 4.0.4: com.android.phone restarted in a loop until the modem was
     * switched to "radio unavailable", so fake calls failed). Those builds take SIM_READY (4) as "on".
     */
    private val radioOnState: Int get() = onStates[onIdx % onStates.size]

    /**
     * Modified for AEmulator Plus, 2026-11-17: the value is learned. MediaTek's 4.2 RIL.java (Gionee, MT6582) also throws
     * "Unrecognized RIL_RadioState: 10": telephony dropped the socket after every "radio on", reconnected five times in
     * three seconds and the modem fell back to "radio unavailable", after which the phone app polled the SIM state in a
     * loop. When the guest drops the connection right after the state was sent, the next candidate is used; the one that
     * keeps the connection is remembered in run/radio-on-state.
     */
    private val onStates: IntArray = if (api < 14 || (samsung && api <= 15)) intArrayOf(4, 10, 2) else intArrayOf(10, 4, 2)
    @Volatile private var onIdx: Int = runCatching { radioStateFile.readText().trim().toInt() }
        .getOrNull()?.takeIf { it in onStates.indices } ?: 0
    @Volatile private var onSentAt = 0L
    @Volatile private var onConfirmed = false

    private fun radioOnRejected(c: LocalSocket, o: OutputStream) {
        val sent = onSentAt
        onSentAt = 0L
        if (sent == 0L || out !== o && out != null) return
        if (System.currentTimeMillis() - sent > 4000) return
        val was = radioOnState
        onIdx = (onIdx + 1) % onStates.size
        log("radio: telephony dropped the connection right after radio state $was, next time state $radioOnState")
    }

    private fun radioOnAccepted() {
        if (onConfirmed || onSentAt == 0L) return
        if (System.currentTimeMillis() - onSentAt < 4000) return
        onConfirmed = true
        runCatching { radioStateFile.writeText(onIdx.toString()) }
        log("radio: radio state $radioOnState accepted by telephony")
    }

    @Volatile private var out: OutputStream? = null
    /** fake call: number and CallState (4 incoming, 0 active); null when idle */
    @Volatile private var call: Pair<String, Int>? = null
    /** the fake call was placed by the guest (mobile originated); the call list reports it so the dialer shows "calling" */
    @Volatile private var callOutgoing = false
    /** bumped by every dial and hang-up so a pending dialing -> alerting -> active timeline of an ended call stops */
    private val callGen = java.util.concurrent.atomic.AtomicInteger()

    /** Incoming call from [number], like "gsm call" in the SDK emulator console. False when telephony is not up. */
    fun ring(number: String): Boolean {
        val dial = number.filter { it.isDigit() || it == '+' }.ifEmpty { "0" }
        val legacy = out

        if (!sim.present && !cdma) return false
        if (halSend("ring $dial")) return true
        if (legacy == null) return false
        callGen.incrementAndGet()
        callOutgoing = false
        call = dial to CALL_INCOMING
        unsol(legacy, UNSOL_RESPONSE_CALL_STATE_CHANGED, ByteArray(0))
        unsol(legacy, UNSOL_CALL_RING, ByteArray(0))
        return true
    }

    /**
     * Incoming SMS from [from], like "sms send" in the SDK emulator console: an SMS-DELIVER PDU goes to the guest's
     * telephony as RIL_UNSOL_RESPONSE_NEW_SMS, so the stock messaging app (TouchWiz included) gets it the normal way,
     * with no shell and no `content` tool. A CDMA modem delivers it as a CDMA message (see [CdmaSms]). False when telephony is not up.
     */
    fun deliverSms(from: String, body: String): Boolean {
        val o = out
        val pdu: String

        if (cdma) {
            if (o == null || from.any { it !in '0'..'9' && it !in "+-*#(). " }) return false
            unsol(o, UNSOL_RESPONSE_CDMA_NEW_SMS, CdmaSms.deliverParcel(from, body, smsIds.incrementAndGet()))
            return true
        }
        pdu = smsDeliverPdu(from, body) ?: return false
        if (o == null) return halSend("sms " + pdu)
        unsol(o, UNSOL_RESPONSE_NEW_SMS, str(pdu))
        return true
    }

    /**
     * Wireless Emergency Alert (CMAS) with the given [text], like the cell broadcast a carrier sends: the guest's cell
     * broadcast receiver shows it full screen with the alert sound. A GSM / UMTS modem sends it as RIL_UNSOL_RESPONSE_NEW_
     * BROADCAST_SMS, one 88-byte page after the other (see [WirelessAlert]); a CDMA modem as a broadcast CDMA message
     * (see [CdmaSms.cmasParcel]). False when telephony is not up. Needs Android 4.2 (API 17) or newer.
     */
    fun deliverAlert(type: AlertType, text: String): Boolean {
        val id = alertIds.incrementAndGet()
        val o = out ?: return !cdma && WirelessAlert.gsmPages(type, text, id).map { halSend("cb " + hex(it)) }.all { it }
        if (cdma) unsol(o, UNSOL_RESPONSE_CDMA_NEW_SMS, CdmaSms.cmasParcel(type, text, id))
        else for (page in WirelessAlert.gsmPages(type, text, id)) unsol(o, UNSOL_RESPONSE_NEW_BROADCAST_SMS, raw(page))
        log("radio: wireless alert ${type.name.lowercase()} (${text.length} chars)")
        return true
    }

    private fun smsDeliverPdu(from: String, body: String): String? {
        val sb = StringBuilder("0004")
        val num = from.trim()
        val digits = num.filter { it in '0'..'9' }
        val numeric = digits.isNotEmpty() && num.all { it in '0'..'9' || it in "+- " }
        val name = if (numeric) "" else gsm7SenderSeptets(num) ?: return null
        val text = body.ifEmpty { " " }
        val gsm = text.all { it in GSM7_SAFE }
        val now = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        val gsmText = if (gsm) text.take(160) else ""
        val unicodeData = if (gsm) ByteArray(0) else text.take(70).toByteArray(Charsets.UTF_16BE)

        if (numeric) {
            sb.append("%02X".format(digits.length.coerceAtMost(20)))
            sb.append(if (num.startsWith("+")) "91" else "81")
            sb.append(bcd(digits.take(20)))
        } else {
            sb.append("%02X".format((name.length * 7 + 3) / 4)).append("D0").append(hex(gsm7Pack(name)))
        }
        sb.append("00")
        sb.append(if (gsm) "00" else "08")
        sb.append(bcd("%02d%02d%02d%02d%02d%02d".format(now.get(java.util.Calendar.YEAR) % 100,
            now.get(java.util.Calendar.MONTH) + 1, now.get(java.util.Calendar.DAY_OF_MONTH),
            now.get(java.util.Calendar.HOUR_OF_DAY), now.get(java.util.Calendar.MINUTE), now.get(java.util.Calendar.SECOND))))
        sb.append("00")
        if (gsm) {
            sb.append("%02X".format(gsmText.length)).append(hex(gsm7Pack(gsmText)))
        } else {
            sb.append("%02X".format(unicodeData.size)).append(hex(unicodeData))
        }
        return sb.toString()
    }

    private fun gsm7SenderSeptets(sender: String): String? {
        val septets = StringBuilder()
        var code: Int
        var extension: Int?

        if (sender.isEmpty()) return null
        for (character in sender) {
            code = GSM7_ALPHABET.indexOf(character)
            extension = GSM7_EXTENSIONS[character]
            when {
                code >= 0 && code != GSM7_ESCAPE -> septets.append(code.toChar())
                extension != null -> septets.append(GSM7_ESCAPE.toChar()).append(extension.toChar())
                else -> return null
            }
            if (septets.length > 11) return null
        }
        return septets.toString()
    }

    /** semi-octet BCD, nibbles swapped, padded with F */
    private fun bcd(d: String): String {
        val s = if (d.length % 2 == 1) d + "F" else d
        return s.chunked(2).joinToString("") { it.reversed() }
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02X".format(it.toInt() and 0xff) }

    private fun gsm7Pack(s: String): ByteArray {
        val out = ByteArray((s.length * 7 + 7) / 8)
        s.forEachIndexed { i, c ->
            val bit = i * 7
            val v = c.code and 0x7f
            val idx = bit / 8
            val sh = bit % 8
            out[idx] = (out[idx].toInt() or (v shl sh)).toByte()
            if (sh > 1) out[idx + 1] = (out[idx + 1].toInt() or (v shr (8 - sh))).toByte()
        }
        return out
    }

    private val connects = ArrayDeque<Long>()
    /** set when telephony keeps crashing against the fake modem: fall back to "radio unavailable" */
    @Volatile private var safeMode = false

    private fun serveOne(c: LocalSocket) {
        val o = c.outputStream
        val now = System.currentTimeMillis()
        synchronized(connects) {
            connects.addLast(now)
            while (connects.isNotEmpty() && now - connects.first() > 60_000) connects.removeFirst()
            if (!safeMode && connects.size > onStates.size + 4) {
                safeMode = true
                log("radio: telephony keeps restarting, modem switched to \"radio unavailable\"")
            }
        }
        if (safeMode) { serveUnavailable(c); return }
        out = o
        if (api >= 14) unsol(o, UNSOL_RIL_CONNECTED, ints(RIL_VERSION))
        unsol(o, UNSOL_RADIO_STATE_CHANGED, le(0))
        if (cdma) log("radio: CDMA modem (${if (lteOnCdma) "LTE on CDMA" else "CDMA only"}), ${NetworkType.label(networkType)}, MEID $meid")
        log(if (sim.present) "radio: telephony connected, SIM \"${card.operator}\" ${card.mcc}-${card.mnc}" +
            (if (card.number.isNotEmpty()) ", number ${card.number}" else "") else "radio: telephony connected, no SIM card")
        val din = DataInputStream(c.inputStream)
        while (true) {
            val len = try { din.readInt() } catch (e: Exception) { break }
            if (len <= 0 || len > 1 shl 20) break
            val body = ByteArray(len)
            din.readFully(body)
            if (len < 8) continue
            val b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
            val request = b.getInt()
            val serial = b.getInt()
            // Qualcomm's own requests travel as OEM_HOOK_RAW with a "QOEMHOOK" header. The telephony of CAF
            // builds treats a failure as "this modem has no such request" and goes on; a success with a
            // made-up payload is parsed and crashes com.android.phone (MIUI 7 on 5.0: modem capability)
            val (err, payload) = runCatching {
                if (request == RIL_REQUEST_OEM_HOOK_RAW && isQcomHook(body)) E_GENERIC_FAILURE to ByteArray(0) else handle(request, b)
            }.getOrElse { E_GENERIC_FAILURE to ByteArray(0) }
            val resp = ByteArrayOutputStream()
            resp.write(le(0)); resp.write(le(serial)); resp.write(le(err)); resp.write(payload)
            frame(o, resp.toByteArray())
            answered++
            radioOnAccepted()
            if (request == RIL_REQUEST_RADIO_POWER) afterPower(o, b)
            if (request == RIL_REQUEST_ANSWER || request == RIL_REQUEST_DIAL || request in HANGUPS) unsol(o, UNSOL_RESPONSE_CALL_STATE_CHANGED, ByteArray(0))
        }
        radioOnRejected(c, o)
        if (out === o) { out = null; call = null; callOutgoing = false; callGen.incrementAndGet() }
    }

    /** the old stub: radio off, identifiers only — keeps a firmware alive that cannot use the modem */
    private fun serveUnavailable(c: LocalSocket) {
        val o = c.outputStream
        unsol(o, UNSOL_RADIO_STATE_CHANGED, le(0))
        val din = DataInputStream(c.inputStream)
        while (true) {
            val len = try { din.readInt() } catch (e: Exception) { break }
            if (len <= 0 || len > 1 shl 20) break
            val body = ByteArray(len)
            din.readFully(body)
            if (len < 8) continue
            val b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
            val request = b.getInt()
            val serial = b.getInt()
            val data = when (request) {
                RIL_REQUEST_GET_IMEI -> str(imei)
                RIL_REQUEST_GET_IMEISV -> str(IMEISV)
                RIL_REQUEST_BASEBAND_VERSION -> str(baseband)
                RIL_REQUEST_DEVICE_IDENTITY -> deviceIdentity()
                else -> null
            }
            val err = if (request == RIL_REQUEST_RADIO_POWER || data != null) 0 else E_RADIO_NOT_AVAILABLE
            frame(o, le(0) + le(serial) + le(err) + (data ?: ByteArray(0)))
        }
    }

    private fun isQcomHook(body: ByteArray): Boolean {
        val tag = "QOEMHOOK".toByteArray()
        return body.size >= 12 + tag.size && tag.indices.all { body[12 + it] == tag[it] }
    }

    private fun handle(req: Int, args: ByteBuffer): Pair<Int, ByteArray> {
        val (mcc, mnc) = operator
        val present = sim.present
        val up = registered
        if (cdma) handleCdma(req, args)?.let { return it }
        return when (req) {
            RIL_REQUEST_GET_SIM_STATUS -> 0 to simStatus()
            RIL_REQUEST_GET_CURRENT_CALLS -> 0 to callList()
            RIL_REQUEST_ANSWER -> { call = call?.let { it.first to CALL_ACTIVE }; 0 to ByteArray(0) }
            in HANGUPS -> { callGen.incrementAndGet(); call = null; callOutgoing = false; 0 to ByteArray(0) }
            RIL_REQUEST_LAST_CALL_FAIL_CAUSE -> 0 to ints(16)   // normal clearing
            RIL_REQUEST_GET_IMSI -> if (present) 0 to str(card.imsi) else E_GENERIC_FAILURE to ByteArray(0)
            RIL_REQUEST_SIGNAL_STRENGTH -> 0 to (if (cdma) cdmaSignal() else ints(20, 99, -1, -1, -1, -1, -1, 99, -1, -1, -1, -1, -1))
            // no SIM: the network still answers (emergency calls only), but there is no data registration
            RIL_REQUEST_VOICE_REGISTRATION_STATE -> 0 to (if (cdma) cdmaVoiceRegistration(up) else strs(if (up) "1" else "0", "0001", "00000001", voiceTech.toString()))
            RIL_REQUEST_DATA_REGISTRATION_STATE -> 0 to strs(if (up) "1" else "0", "0001", "00000001", networkType.toString(), "0", "1")
            RIL_REQUEST_OPERATOR -> 0 to (if (up) strs(card.operator, card.operator.take(8), mcc + mnc) else nullStrs(3))
            RIL_REQUEST_SETUP_DATA_CALL -> if (up) 0 to dataCall(single = true) else E_GENERIC_FAILURE to ByteArray(0)
            RIL_REQUEST_DATA_CALL_LIST -> 0 to (if (up) dataCall(single = false) else noDataCalls())
            RIL_REQUEST_SIM_IO -> if (!present) E_GENERIC_FAILURE to ByteArray(0)
                else LegacySimIo.handle(args, simFiles).let { 0 to (le(it.sw1) + le(it.sw2) + str(it.hex)) }
            RIL_REQUEST_GET_IMEI -> 0 to str(imei)
            RIL_REQUEST_GET_IMEISV -> 0 to str(IMEISV)
            RIL_REQUEST_BASEBAND_VERSION -> 0 to str(baseband)
            RIL_REQUEST_DEVICE_IDENTITY -> 0 to deviceIdentity()
            RIL_REQUEST_QUERY_NETWORK_SELECTION_MODE -> 0 to ints(0)
            RIL_REQUEST_SET_PREFERRED_NETWORK_TYPE -> {
                if (args.remaining() >= 8) preferredNetwork = args.getInt(args.position() + 4)
                0 to ByteArray(0)
            }
            RIL_REQUEST_GET_PREFERRED_NETWORK_TYPE -> 0 to ints(preferredNetwork)
            RIL_REQUEST_GET_NEIGHBORING_CELL_IDS -> 0 to le(0)
            RIL_REQUEST_VOICE_RADIO_TECH -> 0 to ints(voiceTech)
            RIL_REQUEST_SMS_ACKNOWLEDGE -> 0 to ByteArray(0)
            RIL_REQUEST_GET_SMSC_ADDRESS -> 0 to str("+10000000000")
            RIL_REQUEST_QUERY_FACILITY_LOCK -> 0 to ints(0)
            RIL_REQUEST_SEND_SMS, RIL_REQUEST_SEND_SMS_EXPECT_MORE -> 0 to (le(1) + str(null) + le(-1))
            RIL_REQUEST_DIAL -> dial(args)
            // 5.0+ SIM logical channels (carrier privilege rules): a "success" with channel 0 crashes com.android.phone
            in 114..117 -> E_GENERIC_FAILURE to ByteArray(0)
            // unknown request: four elements that parse both as int[4] of zeros and String[4] of "" —
            // shorter payloads crash com.android.phone (Samsung reads [0], Qualcomm IMS state reads [1])
            else -> { log("radio: unhandled request $req"); 0 to (le(4) + ByteArray(32)) }
        }
    }

    /** IMEI, IMEISV, ESN, MEID: a CDMA modem knows its ESN and MEID (GsmCdmaPhone.getDeviceId() shows the MEID) */
    private fun deviceIdentity(): ByteArray = if (cdma) strs(imei, IMEISV, esn, meid) else strs(imei, IMEISV, "", "")

    /** requests only a CDMA modem answers differently; null = the common handler decides */
    private fun handleCdma(req: Int, args: ByteBuffer): Pair<Int, ByteArray>? = when (req) {
        RIL_REQUEST_CDMA_SET_SUBSCRIPTION_SOURCE -> 0 to ByteArray(0)           // the answer to the next query stays our own
        RIL_REQUEST_CDMA_GET_SUBSCRIPTION_SOURCE -> 0 to ints(cdmaSubscriptionSource)
        RIL_REQUEST_CDMA_SUBSCRIPTION -> 0 to cdmaSubscription()
        RIL_REQUEST_CDMA_SET_ROAMING_PREFERENCE -> 0 to ByteArray(0)
        RIL_REQUEST_CDMA_QUERY_ROAMING_PREFERENCE -> 0 to ints(2)               // any system
        RIL_REQUEST_CDMA_SET_PREFERRED_VOICE_PRIVACY_MODE -> 0 to ByteArray(0)
        RIL_REQUEST_CDMA_QUERY_PREFERRED_VOICE_PRIVACY_MODE -> 0 to ints(0)
        RIL_REQUEST_CDMA_FLASH, RIL_REQUEST_CDMA_BURST_DTMF, RIL_REQUEST_EXIT_EMERGENCY_CALLBACK_MODE -> 0 to ByteArray(0)
        RIL_REQUEST_CDMA_SEND_SMS -> 0 to (le(1) + str(null) + le(-1))
        RIL_REQUEST_CDMA_SMS_ACKNOWLEDGE -> 0 to ByteArray(0)
        RIL_REQUEST_SET_PREFERRED_NETWORK_TYPE -> {
            runCatching { args.position(12); preferredNetwork = args.getInt() }
            0 to ByteArray(0)
        }
        RIL_REQUEST_GET_PREFERRED_NETWORK_TYPE -> 0 to ints(preferredNetwork)
        else -> null
    }

    /**
     * CDMA voice registration, RIL v6 layout: state, two unused, radio technology, base station id and position, concurrent
     * services, SID, NID, roaming indicator (1 = home), in PRL, default roaming indicator, denial reason, one spare.
     */
    private fun cdmaVoiceRegistration(up: Boolean): ByteArray = strs(
        if (up) "1" else "0", "0", "0", voiceTech.toString(), "1", "0", "0", "0", CDMA_SID, CDMA_NID, "1", "1", "1", "0", "0")

    /** MDN, SID, NID, MIN, PRL version. A MIN of zeros (or the factory 1111110111) would start the OTASP activation wizard. */
    private fun cdmaSubscription(): ByteArray {
        val min = card.imsi.filter(Char::isDigit).takeLast(10).takeIf { it.length == 10 && !it.startsWith("000000") && it != "1111110111" } ?: "5555550100"
        return strs(card.number.filter(Char::isDigit), CDMA_SID, CDMA_NID, min, "1")
    }

    /** gsm, ber, CDMA dBm and Ec/Io, EV-DO dBm, Ec/Io and SNR, LTE signal, RSRP, RSRQ, RSSNR, CQI, TD-SCDMA; the technologies the modem is not on stay unknown */
    private fun cdmaSignal(): ByteArray {
        val t = networkType
        val evdo = t == NetworkType.EVDO_0 || t == NetworkType.EVDO_A || t == NetworkType.EVDO_B || t == NetworkType.EHRPD || t == NetworkType.LTE
        val e = if (evdo) intArrayOf(85, 100, 6) else intArrayOf(-1, -1, -1)
        return if (t == NetworkType.LTE) ints(99, -1, 85, 100, e[0], e[1], e[2], 20, 90, 10, 100, 10, -1)
        else ints(99, -1, 85, 100, e[0], e[1], e[2], 99, -1, -1, -1, -1, -1)
    }

    private fun afterPower(o: OutputStream, args: ByteBuffer) {
        val on = runCatching { args.position(12); args.getInt() != 0 }.getOrDefault(true)
        // 4.0+ knows only OFF/UNAVAILABLE/ON(10); 2.3 has "SIM ready" (4) instead of ON
        if (on && !onConfirmed) onSentAt = System.currentTimeMillis()
        unsol(o, UNSOL_RADIO_STATE_CHANGED, le(if (!on) 0 else radioOnState))
        if (on) {
            if (api > 4) unsol(o, UNSOL_RESPONSE_SIM_STATUS_CHANGED, ByteArray(0))   // Cupcake RIL does not know 1019
            unsol(o, UNSOL_RESPONSE_VOICE_NETWORK_STATE_CHANGED, ByteArray(0))
        }
    }

    /**
     * RIL_REQUEST_DIAL: string address, int clir, int uusPresent (+ UUS). The modem accepts it, reports the call as dialing,
     * then alerting after a second and active after three, each with CALL_STATE_CHANGED so the phone app polls the list.
     * A hang-up (or a new dial / ring) ends the timeline. No network behind it: this is the same fake call as [ring].
     */
    private fun dial(args: ByteBuffer): Pair<Int, ByteArray> {
        val o = out ?: return E_RADIO_NOT_AVAILABLE to ByteArray(0)
        if (!sim.present && !cdma) return E_GENERIC_FAILURE to ByteArray(0)
        val raw = runCatching {
            val n = args.getInt()
            if (n <= 0 || n > 128) "" else CharArray(n) { args.getChar() }.concatToString()
        }.getOrDefault("")
        val number = raw.filter { it.isDigit() || it in "+*#" }.ifEmpty { "0" }
        val gen = callGen.incrementAndGet()
        callOutgoing = true
        call = number to CALL_DIALING
        log("radio: dialing $number")
        Thread {
            for ((delay, state) in listOf(1000L to CALL_ALERTING, 2000L to CALL_ACTIVE)) {
                try { Thread.sleep(delay) } catch (e: InterruptedException) { return@Thread }
                if (callGen.get() != gen || out !== o) return@Thread
                call = number to state
                unsol(o, UNSOL_RESPONSE_CALL_STATE_CHANGED, ByteArray(0))
            }
        }.apply { isDaemon = true; name = "aemu-fake-call" }.start()
        return 0 to ByteArray(0)
    }

    private fun callList(): ByteArray {
        val (number, state) = call ?: return le(0)
        val b = ByteArrayOutputStream()
        b.write(le(1))
        if (api <= 4) {   // Cupcake DriverCall: state, index, TOA, mpty, MT, als, voice, number, presentation - nothing else
            b.write(le(state)); b.write(le(1)); b.write(le(129))
            b.write(le(0)); b.write(le(if (callOutgoing) 0 else 1)); b.write(le(0)); b.write(le(1))
            b.write(str(number)); b.write(le(0))
            return b.toByteArray()
        }
        b.write(le(state)); b.write(le(1)); b.write(le(129))   // state, index, type of address
        b.write(le(0)); b.write(le(if (callOutgoing) 0 else 1)); b.write(le(0))   // not multiparty, mobile terminated (0 when the guest dialed), als
        b.write(le(1))                                         // voice
        b.write(le(0))                                         // no voice privacy
        if (samsung && !aospCallList) b.write(le(0))           // stock Samsung (2.3.6, 4.0.4, 4.3 alike): extra call type int before the number; custom RIL classes (CM) parse the AOSP layout
        b.write(str(number)); b.write(le(0))                   // number, presentation allowed
        b.write(str(null)); b.write(le(2))                     // no name, presentation unknown
        b.write(le(0))                                         // no UUS info
        return b.toByteArray()
    }

    private fun simStatus(): ByteArray {
        // Cupcake RIL.responseSimStatus: one int, RIL_SIM_ABSENT 0 / NOT_READY 1 / READY 2 / PIN 3 / PUK 4 (no card-status struct)
        if (api <= 4) return ints(if (sim.present) 2 else 0)
        val b = ByteArrayOutputStream()
        if (!sim.present) {                               // empty slot: "No SIM card"
            b.write(le(0)); b.write(le(0))                // CARDSTATE_ABSENT, universal PIN unknown
            b.write(le(-1)); b.write(le(-1))              // no GSM/UMTS app, no CDMA app
            if (api >= 16) b.write(le(-1))                // no IMS app
            b.write(le(0))                                // no applications
            return b.toByteArray()
        }
        b.write(le(1)); b.write(le(0))                    // card present, universal PIN unknown
        // GSM/UMTS app 0. CDMA modem: a second application, CSIM, is the CDMA subscription. IccCardProxy of a CDMA phone only
        // takes the 3GPP2 application (the 1xRTT voice tech is forced on LTE-on-CDMA builds) and UiccCard refuses any index
        // that is not a CSIM / RUIM, so without it the card stays "not ready" although SIMRecords loaded. Its files are not
        // emulated (reads fail, which the records tolerate); the phone's IMSI, number and operator come from the USIM.
        b.write(le(0)); b.write(le(if (cdma) 1 else -1))
        if (api >= 16) b.write(le(-1))                    // no IMS app (field added in 4.1)
        b.write(le(if (cdma) 2 else 1))                   // applications
        b.write(le(if (api >= 14) 2 else 1))              // USIM (SIM on 2.3)
        b.write(le(5))                                    // APPSTATE_READY
        b.write(le(0))                                    // perso substate
        b.write(str(null)); b.write(str(null))            // aid, label
        b.write(le(0)); b.write(le(0)); b.write(le(0))    // pin1 replaced, pin1, pin2
        if (cdma) {
            b.write(le(if (api >= 14) 4 else 3))          // CSIM (RUIM before 4.0)
            b.write(le(5)); b.write(le(0))                // ready, no perso substate
            b.write(str(CSIM_AID)); b.write(str(null))
            b.write(le(0)); b.write(le(0)); b.write(le(0))
        }
        return b.toByteArray()
    }

    /** RIL_REQUEST_DATA_CALL_LIST with no connection (2.3: plain count; 4.x: version + count) */
    private fun noDataCalls(): ByteArray = if (api < 14) le(0) else le(RIL_VERSION) + le(0)

    private fun nullStrs(n: Int) = le(n) + (1..n).fold(ByteArray(0)) { acc, _ -> acc + str(null) }

    private fun dataCall(single: Boolean): ByteArray {
        if (api < 14) {   // 2.3: cid, interface, address
            if (!single && api <= 4) return le(1) + le(1) + le(2) + str("IP") + str("internet") + str("10.0.2.15")   // Cupcake PDPContextState: cid, active, type, apn, address
            return if (single) strs("1", IFACE, "10.0.2.15") else (le(1) + le(1) + le(2) + str("IP") + str("10.0.2.15"))
        }
        val b = ByteArrayOutputStream()
        b.write(le(RIL_VERSION)); b.write(le(1))
        b.write(le(0)); b.write(le(-1))                   // status OK, no retry
        b.write(le(1)); b.write(le(2))                    // cid, active + link up
        b.write(str("IP")); b.write(str(IFACE)); b.write(str("10.0.2.15/24"))
        b.write(str("8.8.8.8 1.1.1.1")); b.write(str("10.0.2.2"))
        return b.toByteArray()
    }

    private fun unsol(o: OutputStream, code: Int, data: ByteArray) = runCatching { frame(o, le(1) + le(code) + data) }

    @Synchronized
    private fun frame(out: OutputStream, payload: ByteArray) {
        out.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(payload.size).array())
        out.write(payload)
        out.flush()
    }

    private fun le(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
    private fun ints(vararg v: Int) = le(v.size) + v.fold(ByteArray(0)) { acc, x -> acc + le(x) }
    private fun strs(vararg v: String) = le(v.size) + v.fold(ByteArray(0)) { acc, x -> acc + str(x) }

    /** Parcel.writeByteArray: length, then the bytes padded to 4 (what the guest's RIL.responseRaw reads) */
    private fun raw(b: ByteArray): ByteArray = le(b.size) + b + ByteArray((4 - b.size % 4) % 4)

    /** Parcel.writeString: length (-1 for null), UTF-16 with a terminator, padded to 4 bytes */
    private fun str(s: String?): ByteArray {
        if (s == null) return le(-1)
        val chars = (s.length + 1) * 2
        val b = ByteBuffer.allocate(4 + (chars + 3) / 4 * 4).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(s.length)
        s.forEach { b.putChar(it) }
        return b.array()
    }

    companion object {
        /**
         * Added for AEmulator Plus (2026-12-07): Android versions that can have a second SIM slot. 4.4-7.1 get a second RIL socket
         * (rild2), 8 and newer a second instance of the radio HAL service (HIDL IRadio/slot2, from 14 the AIDL per-slot services, slot2).
         * Before 4.4 the framework has no second SIM; vendors did their own (MediaTek, Samsung, Qualcomm), which a generic modem does not fit.
         */
        fun secondSlotSupported(api: Int): Boolean = api >= 19

        private const val RIL_VERSION = 6
        private const val IFACE = "rmnet0"
        private const val UNSOL_RADIO_STATE_CHANGED = 1000
        private const val UNSOL_RESPONSE_CALL_STATE_CHANGED = 1001
        private const val UNSOL_RESPONSE_NEW_SMS = 1003
        private const val UNSOL_CALL_RING = 1018
        private const val RIL_REQUEST_SMS_ACKNOWLEDGE = 37
        /** characters whose GSM 03.38 code equals ASCII, so packing needs no lookup table */
        private val GSM7_SAFE: Set<Char> = (('A'..'Z') + ('a'..'z') + ('0'..'9') + " \n\r!\"#%&'()*+,-./:;<=>?".toList()).toSet()
        private const val GSM7_ESCAPE = 0x1b
        private const val GSM7_ALPHABET = "@£\$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞ\u001bÆæßÉ" +
            " !\"#¤%&'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§" +
            "¿abcdefghijklmnopqrstuvwxyzäöñüà"
        private val GSM7_EXTENSIONS = mapOf(
            '\u000c' to 0x0a, '^' to 0x14, '{' to 0x28, '}' to 0x29, '\\' to 0x2f,
            '[' to 0x3c, '~' to 0x3d, ']' to 0x3e, '|' to 0x40, '€' to 0x65,
        )
        private const val CALL_ACTIVE = 0
        private const val CALL_DIALING = 2
        private const val CALL_ALERTING = 3
        private const val CALL_INCOMING = 4
        private const val RIL_REQUEST_LAST_CALL_FAIL_CAUSE = 18
        private const val RIL_REQUEST_ANSWER = 40
        private val HANGUPS = setOf(12, 13, 14, 17)   // hangup, waiting, foreground, reject (UDUB)
        private const val UNSOL_RESPONSE_VOICE_NETWORK_STATE_CHANGED = 1002
        private const val UNSOL_RESPONSE_SIM_STATUS_CHANGED = 1019
        private const val UNSOL_RESPONSE_CDMA_NEW_SMS = 1020
        private const val UNSOL_RESPONSE_NEW_BROADCAST_SMS = 1021
        private const val CSIM_AID = "A0000003431002F310FFFF89020000FF"
        private const val CDMA_SID = "1"
        private const val CDMA_NID = "65535"
        private const val UNSOL_RIL_CONNECTED = 1034
        private const val E_GENERIC_FAILURE = 2
        private const val E_RADIO_NOT_AVAILABLE = 1
        private const val RIL_REQUEST_GET_SIM_STATUS = 1
        private const val RIL_REQUEST_GET_CURRENT_CALLS = 9
        private const val RIL_REQUEST_DIAL = 10
        private const val RIL_REQUEST_GET_IMSI = 11
        private const val RIL_REQUEST_SIGNAL_STRENGTH = 19
        private const val RIL_REQUEST_VOICE_REGISTRATION_STATE = 20
        private const val RIL_REQUEST_DATA_REGISTRATION_STATE = 21
        private const val RIL_REQUEST_OPERATOR = 22
        private const val RIL_REQUEST_RADIO_POWER = 23
        private const val RIL_REQUEST_SEND_SMS = 25
        private const val RIL_REQUEST_SEND_SMS_EXPECT_MORE = 26
        private const val RIL_REQUEST_SETUP_DATA_CALL = 27
        private const val RIL_REQUEST_SIM_IO = 28
        private const val RIL_REQUEST_OEM_HOOK_RAW = 59
        private const val RIL_REQUEST_GET_IMEI = 38
        private const val RIL_REQUEST_GET_IMEISV = 39
        private const val RIL_REQUEST_QUERY_FACILITY_LOCK = 42
        private const val RIL_REQUEST_QUERY_NETWORK_SELECTION_MODE = 45
        private const val RIL_REQUEST_BASEBAND_VERSION = 51
        private const val RIL_REQUEST_DATA_CALL_LIST = 57
        private const val RIL_REQUEST_SET_PREFERRED_NETWORK_TYPE = 73
        private const val RIL_REQUEST_GET_PREFERRED_NETWORK_TYPE = 74
        private const val RIL_REQUEST_CDMA_SET_SUBSCRIPTION_SOURCE = 77
        private const val RIL_REQUEST_CDMA_SET_ROAMING_PREFERENCE = 78
        private const val RIL_REQUEST_CDMA_QUERY_ROAMING_PREFERENCE = 79
        private const val RIL_REQUEST_CDMA_SET_PREFERRED_VOICE_PRIVACY_MODE = 82
        private const val RIL_REQUEST_CDMA_QUERY_PREFERRED_VOICE_PRIVACY_MODE = 83
        private const val RIL_REQUEST_CDMA_FLASH = 84
        private const val RIL_REQUEST_CDMA_BURST_DTMF = 85
        private const val RIL_REQUEST_CDMA_SEND_SMS = 87
        private const val RIL_REQUEST_CDMA_SMS_ACKNOWLEDGE = 88
        private const val RIL_REQUEST_CDMA_SUBSCRIPTION = 95
        private const val RIL_REQUEST_EXIT_EMERGENCY_CALLBACK_MODE = 99
        private const val RIL_REQUEST_CDMA_GET_SUBSCRIPTION_SOURCE = 104
        private const val RIL_REQUEST_GET_NEIGHBORING_CELL_IDS = 75
        private const val RIL_REQUEST_DEVICE_IDENTITY = 98
        private const val RIL_REQUEST_GET_SMSC_ADDRESS = 100
        private const val RIL_REQUEST_VOICE_RADIO_TECH = 108
        private const val IMEISV = "01"
    }
}

/**
 * Заглушка vold: MountService видит одну «вставленную» карту по пути из прошивки.
 * Сама карта — каталог на хосте, qemu подменяет гостевой путь (DHD_SDCARD).
 */
class VoldStub(
    private val paths: VmPaths,
    private val mountPoint: String,
    private val log: (String) -> Unit,
    sockName: String = "vold",
    /** остальные тома прошивки (съёмные карты, USB): сообщаем о них как о «нет носителя» */
    private val others: List<String> = emptyList(),
    private val api: Int = 19,
    /** Called with the Environment state string ("mounted", "unmounted"…) whenever the card state changes. Android up to
     *  2.1 (API <= 7) has no MountService<->vold state query: Environment.getExternalStorageState() reads the
     *  EXTERNAL_STORAGE_STATE property, which the real mountd / vold sets (the emulator runs neither, so it must). */
    private val onStorageState: ((String) -> Unit)? = null,
) {
    /** 1.0-2.1: plain "command[:argument]\0" lines instead of vold2's numbered replies. mountd (1.0-1.5, socket
     *  "mountd") speaks media_* events, the old vold (1.6-2.1) volume_* ones. */
    private val legacy = api in 1..7
    private val legacyMountd = legacy && sockName == "mountd"
    private val evtPrefix = if (legacyMountd) "media_" else "volume_"
    @Volatile var state = MOUNTED
    private val label = mountPoint.substringAfterLast('/').ifEmpty { "sdcard" }
    private val clients = Collections.synchronizedList(ArrayList<LocalSocket>())

    private val server = UnixServer(paths.socket(sockName), sockName) { c -> serveOne(c) }

    fun serve() = server.start(log)
    fun stop() { server.stop(); clients.clear() }

    private fun serveOne(c: LocalSocket) {
        clients.add(c)
        try {
            // mountd tells the framework the card is mounted as soon as it connects (the event the daemon sent at boot
            // went nowhere: nobody was listening yet)
            if (legacyMountd && state == MOUNTED) {
                publish(MOUNTED_PROP)
                runCatching { send(c.outputStream, listOf("${evtPrefix}mounted:$mountPoint")) }
            }
            val out = c.outputStream
            val ins = c.inputStream
            val buf = ByteArray(4096)
            val acc = StringBuilder()
            while (true) {
                val n = try { ins.read(buf) } catch (e: Exception) { -1 }
                if (n <= 0) break
                for (i in 0 until n) {
                    val b = buf[i].toInt() and 0xff
                    if (b == 0) {
                        val cmd = acc.toString(); acc.setLength(0)
                        if (cmd.isNotEmpty()) answer(cmd, out)
                    } else acc.append(b.toChar())
                }
            }
        } finally {
            clients.remove(c)
        }
    }

    /** the old (API 1-7) protocol: the command is "name" or "name:path", the events are "name:path" */
    private fun answerLegacy(cmd: String, out: OutputStream) {
        val name = cmd.substringBefore(':').trim()
        when (name) {
            "mount_volume", "mount_media" -> {
                state = MOUNTED
                publish(MOUNTED_PROP)
                send(out, listOf("${evtPrefix}mounted:$mountPoint"))
            }
            "eject_media" -> {
                state = IDLE
                publish(UNMOUNTED_PROP)
                send(out, listOf("${evtPrefix}unmounted:$mountPoint"))
            }
            // no USB cable, no mass storage
            "send_ums_status", "send_status" -> send(out, listOf("ums_disconnected", "ums_disabled"))
            "enable_ums", "disable_ums" -> send(out, listOf("ums_disabled"))
            "format_media" -> {
                // nothing to format: the card is a host folder; report it mounted again
                state = MOUNTED
                publish(MOUNTED_PROP)
                send(out, listOf("${evtPrefix}unmounted:$mountPoint", "${evtPrefix}mounted:$mountPoint"))
            }
            else -> log("vold: legacy command ignored: $cmd")
        }
    }

    private fun publish(envState: String) { runCatching { onStorageState?.invoke(envState) } }

    private fun answer(cmd: String, out: OutputStream) {
        if (legacy) { answerLegacy(cmd, out); return }
        val parts = cmd.trim().split(Regex("\\s+"))
        val seq = parts.getOrNull(0)?.toIntOrNull()
        val args = if (seq != null) parts.drop(1) else parts
        val head = args.getOrElse(0) { "" }
        val sub = args.getOrElse(1) { "" }
        var after: (() -> Unit)? = null
        val reply: List<String> = when {
            // 6.0 vold: volumes are announced as events. One emulated volume over the shared folder; MountService
            // asks to mount it and gets its paths (/storage/emulated/<user>, kept in /data/media).
            api >= 23 && head == "volume" && sub == "reset" -> {
                after = { event("650 emulated 2 \"\" \"\"", "651 emulated 0") }
                listOf("200 Command succeeded")
            }
            api >= 23 && head == "volume" && sub == "mount" -> {
                val id = args.getOrElse(2) { "emulated" }
                after = { event("651 $id 1", "656 $id /data/media", "655 $id /storage/emulated", "651 $id 2") }
                listOf("200 Command succeeded")
            }
            api >= 23 && head == "volume" && sub == "unmount" -> {
                val id = args.getOrElse(2) { "emulated" }
                after = { event("651 $id 5", "651 $id 0") }
                listOf("200 Command succeeded")
            }
            // с томами из storage_list (4.x) сообщаем только о них: основное хранилище там эмулируемое,
            // а незнакомый путь MountService Samsung считает ошибкой и обрывает список
            head == "volume" && sub == "list" -> (if (others.isEmpty()) listOf("110 $label $mountPoint $state")
                else others.mapIndexed { i, v -> "110 ${v.substringAfterLast('/')} $v ${if (i == 0 && v == mountPoint) state else 0}" }) +
                "200 Volumes listed."
            head == "volume" && sub == "mount" -> { state = MOUNTED; after = { announce(IDLE, MOUNTED) }; listOf("200 Volume mounted.") }
            head == "volume" && sub == "unmount" -> { state = IDLE; after = { announce(MOUNTED, IDLE) }; listOf("200 Volume unmounted.") }
            head == "volume" && sub == "format" -> listOf("200 Volume formatted.")
            head == "share" && sub == "status" -> listOf("210 ${args.getOrElse(2) { "ums" }} unavailable")
            head == "share" || head == "unshare" -> listOf("200 Share operation succeeded.")
            head == "storage" && sub == "users" -> listOf("200 Storage user list.")
            head == "asec" -> asec(sub, args.drop(2))
            head == "obb" && sub == "list" -> listOf("200 Obb listed.")
            // MountService parses most cryptfs replies with Integer.parseInt(event.getMessage()): the old "200 0 0"
            // made Samsung's DirEncryptService (moveDumpstates, run on BOOT_COMPLETED) throw NumberFormatException
            // ("Invalid int: \"0 0\"") in system_server, which killed zygote ~25 s after boot. Only getfield keeps two fields.
            head == "cryptfs" -> { log("vold: cryptfs ${args.drop(1).joinToString(" ")}"); if (sub == "getfield") listOf("200 0 0") else listOf("200 0") }
            else -> listOf("200 ok")
        }
        send(out, reply.map { withSeq(it, seq) })
        after?.invoke()
    }

    /**
     * Secure containers (ASEC, Android 2.2 - 7.x). The real vold keeps each one in an encrypted image on a loop device; there
     * is no block device here, so a container is a plain directory /mnt/asec/<id> of the guest tree. That is all the package
     * manager and the DefaultContainerService need: they copy pkg.apk into it and read it from there. Without it the install
     * of an app that prefers the card (or any install while the location is "auto") failed with "Failed to copy ... to
     * /mnt/asec/<id>/pkg.apk". The ids come from the guest, so only plain names are accepted.
     */
    private val asecDir: File get() = File(paths.root, "mnt/asec")

    private fun asecOf(id: String?): File? =
        if (id != null && Regex("[A-Za-z0-9][A-Za-z0-9._-]*").matches(id)) File(asecDir, id) else null

    private fun asec(sub: String, a: List<String>): List<String> {
        val ok = listOf("200 asec operation succeeded")
        val dir = asecOf(a.getOrNull(0))
        return when (sub) {
            "list" -> (asecDir.listFiles { f -> f.isDirectory }?.map { it.name }?.sorted() ?: emptyList())
                .map { "111 $it" } + ok
            // create <id> <sizeMb> <fstype> <key> <ownerUid>: an existing one is a leftover of an install that died, start clean
            "create" -> {
                if (dir == null) return listOf("500 Invalid container id")
                dir.deleteRecursively()
                if (!dir.mkdirs() && !dir.isDirectory) { log("vold: asec create ${dir.name}: cannot make the directory"); return listOf("400 Cannot create the container") }
                dir.setReadable(true, false); dir.setWritable(true, false); dir.setExecutable(true, false)
                ok
            }
            "path" -> if (dir != null && dir.isDirectory) listOf("211 /mnt/asec/${dir.name}") else listOf("406 Container not found")
            "mountstatus" -> if (dir != null && dir.isDirectory) listOf("211 1") else listOf("406 Container not found")
            // mounted for as long as it exists: nothing to mount, unmount or finalize
            "mount", "unmount", "finalize", "fixperms" -> if (dir != null && dir.isDirectory) ok else listOf("406 Container not found")
            "destroy" -> { dir?.deleteRecursively(); ok }
            "rename" -> {
                val to = asecOf(a.getOrNull(1))
                if (dir == null || to == null || !dir.isDirectory) listOf("406 Container not found")
                else { to.deleteRecursively(); if (dir.renameTo(to)) ok else listOf("400 Cannot rename the container") }
            }
            else -> ok
        }
    }

    private fun withSeq(line: String, seq: Int?): String {
        if (seq == null) return line
        val sp = line.indexOf(' ')
        if (sp <= 0) return line
        val code = line.substring(0, sp).toIntOrNull() ?: return line
        if (code in 600..699) return line
        return "$code $seq${line.substring(sp)}"
    }

    private fun event(vararg msgs: String) {
        val list = synchronized(clients) { ArrayList(clients) }
        for (c in list) runCatching { send(c.outputStream, msgs.toList()) }
    }

    fun announce(from: Int, to: Int) {
        if (api >= 23) return
        val msg = "605 Volume $label $mountPoint state changed from $from (${name(from)}) to $to (${name(to)})"
        val list = synchronized(clients) { ArrayList(clients) }
        for (c in list) runCatching { send(c.outputStream, listOf(msg)) }
    }

    fun rescan() {
        state = MOUNTED
        if (legacy) {
            publish(MOUNTED_PROP)
            val list = synchronized(clients) { ArrayList(clients) }
            for (c in list) runCatching { send(c.outputStream, listOf("${evtPrefix}mounted:$mountPoint")) }
            return
        }
        announce(IDLE, MOUNTED)
    }

    private fun name(s: Int) = when (s) {
        0 -> "No-Media"; 1 -> "Idle-Unmounted"; 2 -> "Pending"; 3 -> "Checking"; 4 -> "Mounted"
        5 -> "Unmounting"; 6 -> "Formatting"; 7 -> "Shared-Unmounted"; else -> "Unknown"
    }

    @Synchronized
    private fun send(out: OutputStream, msgs: List<String>) {
        val b = ByteArrayOutputStream()
        for (s in msgs) { b.write(s.toByteArray()); b.write(0) }
        out.write(b.toByteArray())
        out.flush()
    }

    companion object {
        const val IDLE = 1
        const val MOUNTED = 4
        const val MOUNTED_PROP = "mounted"
        const val UNMOUNTED_PROP = "unmounted"
        /** the property Environment.getExternalStorageState() reads on Android 1.0-2.1 */
        const val STATE_PROP = "EXTERNAL_STORAGE_STATE"
    }
}

/** «Звонок кадра»: GL-сервер сообщает о новом кадре — будим отрисовку. */
class FrameBell(paths: VmPaths, private val log: (String) -> Unit, private val onFrame: () -> Unit) {
    @Volatile var rings = 0L
        private set
    private val server = UnixServer(paths.frameSock, "frame") { c ->
        val ins = c.inputStream
        val b = ByteArray(64)
        while (true) {
            val n = try { ins.read(b) } catch (e: Exception) { -1 }
            if (n <= 0) break
            rings += n
            onFrame()
        }
    }
    fun serve() = server.start(log)
    fun stop() = server.stop()
}

/**
 * /dev/log/events — канал (FIFO), который хост держит открытым и вычитывает.
 * Обычным файлом его делать нельзя: часть служб (MIUI Whetstone и др.) читает журнал событий как
 * устройство logger — на обычном файле чтение сразу упирается в конец, и служба крутит цикл
 * «read error», забивая процессор и журнал (миллионы строк за минуту). Из канала читатель ждёт данных.
 * Сами события эмулятору не нужны — выбрасываем.
 */
class EventsSink(paths: VmPaths, private val log: (String) -> Unit) {
    private val fifo = File(paths.root, "dev/log/events")
    @Volatile private var raf: java.io.RandomAccessFile? = null

    fun start() {
        runCatching {
            val mode = runCatching { android.system.Os.stat(fifo.absolutePath).st_mode and android.system.OsConstants.S_IFMT }.getOrDefault(0)
            if (mode != android.system.OsConstants.S_IFIFO) {
                fifo.parentFile?.mkdirs(); fifo.delete()
                android.system.Os.mkfifo(fifo.absolutePath, "666".toInt(8))
            }
            // O_RDWR: открытие не ждёт второй стороны, а писатели гостя никогда не упираются в «нет читателя»
            val r = java.io.RandomAccessFile(fifo, "rw").also { raf = it }
            Thread({
                val buf = ByteArray(1 shl 16)
                while (true) { if (runCatching { r.read(buf) }.getOrDefault(-1) < 0) break }
            }, "aemu-events").apply { isDaemon = true; start() }
        }.onFailure { log("event log: channel failed: ${it.message}") }
    }

    fun stop() { runCatching { raf?.close() }; raf = null }
}

/**
 * logd (Android 5+): liblog sends every record as a datagram to /dev/socket/logdw instead of writing the /dev/log files.
 * Without a receiver all guest logging is lost. The host binds that socket and appends each record to
 * dev/log/<buffer> in the same "[prio][tag]\0[msg]\0" form older guests write, so GuestLog reads both alike.
 * Datagram: log_id:u8, tid:u16, realtime:8 bytes, then the payload (prio, tag\0, msg\0); events are dropped.
 */
class LogdSink(paths: VmPaths, private val log: (String) -> Unit) {
    private val sock = File(paths.root, "dev/socket/logdw")
    private val dir = File(paths.root, "dev/log")
    @Volatile private var s: android.net.LocalSocket? = null

    fun start() {
        runCatching {
            sock.parentFile?.mkdirs(); sock.delete()
            val ls = android.net.LocalSocket(android.net.LocalSocket.SOCKET_DGRAM)
            ls.bind(android.net.LocalSocketAddress(sock.absolutePath, android.net.LocalSocketAddress.Namespace.FILESYSTEM))
            sock.setWritable(true, false)
            s = ls
            val outs = HashMap<Int, java.io.FileOutputStream>()
            Thread({
                val buf = ByteArray(5 * 1024 + 64)
                val inp = ls.inputStream
                while (true) {
                    val n = runCatching { inp.read(buf) }.getOrDefault(-1)
                    if (n < 0) break
                    if (n <= 12) continue
                    val id = buf[0].toInt() and 0xff
                    // Modified for AEmulator Plus (2026-10-30): the other buffers (events 2, stats 5, security 6, kernel 7) were dropped
                    // here; a record a dying process sends to one of them (liblog picks the buffer, not the caller) never
                    // reached the export. They go to files of their own now, the export's raw tail shows them.
                    val name = when (id) { 0 -> "main"; 1 -> "radio"; 2 -> "events"; 3 -> "system"; 4 -> "main"; 5 -> "stats"; 6 -> "security"; 7 -> "kernel"; else -> continue }
                    val o = outs.getOrPut(id) { java.io.FileOutputStream(File(dir, name), true) }
                    runCatching { o.write(buf, 11, n - 11); if (buf[n - 1].toInt() != 0) o.write(0) }
                }
                outs.values.forEach { runCatching { it.close() } }
            }, "aemu-logd").apply { isDaemon = true; start() }
        }.onFailure { log("logd: socket failed: ${it.message}") }
    }

    fun stop() { runCatching { s?.close() }; s = null; sock.delete() }
}
