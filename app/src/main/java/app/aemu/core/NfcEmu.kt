/* Added for AEmulator Plus (2026-12-05): emulated NFC. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

/**
 * Emulated NFC: the guest gets an NFC adapter ("nfc" service, guest-nfc/aemu-nfc.jar) whose tags come from the NFC manager in
 * the VM menu ([NfcBridge]). Guests of Android 4.4 - 13 on both the universal (qemu) and the native arm64 engine; the one jar
 * works on all of them because it extends the guest's own INfcAdapter / INfcTag (see guest-nfc/build.sh).
 * Not offered: host card emulation (the guest cannot act as a card), Android 14+ (NFC moved into a mainline module).
 */
object NfcEmu {
    const val JAR_NAME = "aemu-nfc.jar"
    const val JAR_PATH = "system/framework/$JAR_NAME"
    const val MIN_API = 19
    const val MAX_API = 33
    const val FEATURE_FILE = "system/etc/permissions/android.hardware.nfc.xml"

    fun supported(engine: Engine, api: Int, recovery: Boolean, nativeUi: Boolean) =
        (engine == Engine.KK || engine == Engine.N64) && api in MIN_API..MAX_API && !recovery && !nativeUi

    /** Whether the settings screen offers the switch for [img] (asks the engine the VM will really run on, like [WifiEmu.offered]). */
    fun offered(img: GuestImage, binder64: Boolean = false) =
        supported(img.effective(binder64).engine, img.api, recovery = false, nativeUi = false)

    /** The guest's hardware-feature declaration; without it NfcAdapter.getDefaultAdapter() answers null whatever "nfc" serves. */
    const val FEATURE_XML = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<permissions>\n    <feature name=\"android.hardware.nfc\" />\n</permissions>\n"
}
