/* Added for AEmulator Plus (2026-12-05): emulated NFC. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

/**
 * Wire protocol between the host NFC bridge and the guest-side NFC service (guest-nfc, aemu-nfc.jar). The framing is the
 * Bluetooth bridge's ([BluetoothProtocol]): one stream connection on /dev/aemu_nfc, frames in both directions
 *
 *   u32le length (= 5 + payload size)  u8 op  u32le id  payload
 *
 * Every guest request gets one [OP_RESP] with the same id (i32 status, then op-specific data); host events (op >= 0x80)
 * arrive at any time with id 0. Integers are little-endian; "blob32" is an i32 length followed by that many bytes
 * (-1 = none), "blob8" a u8 length and bytes. Full description: docs/emulated-nfc.md.
 */
object NfcProtocol {
    const val VERSION = 1
    val MAGIC = byteArrayOf('N'.code.toByte(), 'F'.code.toByte(), 'P'.code.toByte(), '1'.code.toByte())

    // guest -> host requests
    const val OP_HELLO = 0x01        // "NFP1", u8 version        -> u8 emulated, u8 hostNfcPresent
    const val OP_STATE = 0x02        // u8 adapter on             -> -
    const val OP_PUSH = 0x03         // blob32 NDEF message the guest pushes (Beam) -> -
    const val OP_TAG_CONNECT = 0x10  // i32 handle, u8 tech (0 = reconnect)        -> -
    const val OP_TAG_CLOSE = 0x11    // i32 handle                -> -
    const val OP_TRANSCEIVE = 0x12   // i32 handle, u8 raw, blob32 data            -> blob32 response
    const val OP_NDEF_READ = 0x13    // i32 handle                -> blob32 message (-1 = none)
    const val OP_NDEF_WRITE = 0x14   // i32 handle, blob32 message                 -> -
    const val OP_NDEF_READONLY = 0x15 // i32 handle               -> -
    const val OP_NDEF_FORMAT = 0x16  // i32 handle, blob32 key    -> -
    const val OP_PRESENT = 0x17      // i32 handle                -> - (status OK = still there)

    /** host -> guest reply to a request */
    const val OP_RESP = 0x7F

    // host -> guest events
    const val EV_TAG = 0x80          // i32 handle, blob8 uid, u8 n, n x (u8 tech, u16 len, extras)
    const val EV_TAG_LOST = 0x81     // i32 handle
    const val EV_ENABLE = 0x82       // u8 on: switch the guest's adapter
    const val EV_BEAM_PEER = 0x83    // a Beam peer is in range: the guest pushes the foreground app's message
    const val EV_BEAM_RX = 0x84      // blob32 NDEF message arriving from a peer

    // technologies (android.nfc.tech.TagTechnology)
    const val T_NFC_A = 1
    const val T_NFC_B = 2
    const val T_ISO_DEP = 3
    const val T_NFC_F = 4
    const val T_NFC_V = 5
    const val T_NDEF = 6
    const val T_NDEF_FORMATABLE = 7
    const val T_MIFARE_CLASSIC = 8
    const val T_MIFARE_ULTRALIGHT = 9
    const val T_NFC_BARCODE = 10

    // statuses: 0 or the guest NFC stack's own (negative) error codes, plus two transceive outcomes
    const val OK = 0
    const val ERR_IO = -1
    const val ERR_CONNECT = -5
    const val ERR_WRITE = -7
    const val ERR_INVALID = -8
    const val ERR_NOT_SUPPORTED = -16
    const val ERR_TAGLOST = -20
    const val ERR_TOO_LONG = -21

    // NDEF card states / types as the guest's Ndef technology reports them
    const val NDEF_READ_ONLY = 1
    const val NDEF_READ_WRITE = 2
    const val NDEF_TYPE_1 = 1
    const val NDEF_TYPE_2 = 2
    const val NDEF_TYPE_3 = 3
    const val NDEF_TYPE_4 = 4
    const val NDEF_MIFARE_CLASSIC = 101
    const val NDEF_ICODE_SLI = 102

    fun techName(t: Int) = when (t) {
        T_NFC_A -> "NfcA"; T_NFC_B -> "NfcB"; T_ISO_DEP -> "IsoDep"; T_NFC_F -> "NfcF"; T_NFC_V -> "NfcV"
        T_NDEF -> "Ndef"; T_NDEF_FORMATABLE -> "NdefFormatable"; T_MIFARE_CLASSIC -> "MifareClassic"
        T_MIFARE_ULTRALIGHT -> "MifareUltralight"; T_NFC_BARCODE -> "NfcBarcode"; else -> "tech$t"
    }
}

/** blob32 / blob8 helpers on the Bluetooth bridge's payload classes. */
fun BtWriter.blob32(b: ByteArray?): BtWriter = if (b == null) i32(-1) else i32(b.size).bytes(b)
fun BtWriter.blob8(b: ByteArray): BtWriter = u8(b.size).bytes(b)
fun BtReader.blob32(): ByteArray? { val n = i32(); return if (n < 0) null else bytes(n) }
fun BtReader.blob8(): ByteArray = bytes(u8())
