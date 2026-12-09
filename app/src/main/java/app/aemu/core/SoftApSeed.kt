/* AEmulator Plus addition, 2026-12-05: keeps TCL (TCT) Android 12+ firmware from killing system_server. GPL-3.0; see NOTICE.md. */
package app.aemu.core

import java.io.File
import java.security.SecureRandom

/**
 * "Zygote dies a few minutes after boot" on TCL / TCT firmware (seen on a T810H, Android 12).
 *
 * The guest log shows the same chain every time, about 10 s after boot completion:
 *
 *   WifiApConfigStore: Fallback to use default AP configuration
 *   *** FATAL EXCEPTION IN SYSTEM PROCESS: WifiHandlerThread
 *   IllegalArgumentException  at Preconditions.checkStringNotEmpty
 *     at SoftApConfiguration$Builder.setPassphrase
 *     at tct.net.wifi.TctWifiManagerEx.getTctDefaultSoftApConfiguration
 *     at WifiApConfigStore.getApConfiguration
 *   Process: Sending signal. PID: <system_server> SIG: 9
 *   Zygote: Exit zygote because system server (pid N) has terminated      <- the "zygote exited, code 137"
 *
 * Stock WifiApConfigStore only builds the default hotspot configuration when no hotspot configuration was persisted.
 * TCT replaced the default with a builder that is given an empty passphrase here (it reads a value the emulated device does
 * not provide). The exception is thrown on the Wi-Fi handler thread, which is a thread of system_server, so the whole
 * system dies and the guest restarts in a loop.
 *
 * Fix: give the Wi-Fi service a persisted hotspot configuration before the guest starts. With one on disk the fallback
 * (and with it the TCT builder) is never reached.
 */
object SoftApSeed {
    /** The Wi-Fi mainline module keeps its stores here from Android 12 (API 31). */
    const val DIR = "data/misc/apexdata/com.android.wifi"
    const val FILE = "$DIR/WifiConfigStoreSoftAp.xml"
    const val MIN_API = 31
    const val SSID = "AndroidAP"

    /** Only firmware that ships TCT's framework is affected; everything else keeps its own default untouched. */
    fun needed(root: File, api: Int): Boolean {
        if (api < MIN_API) return false
        val fw = File(root, "system/framework")
        val tct = fw.listFiles { f -> f.isFile && f.name.startsWith("tct-") && f.name.endsWith(".jar") }
        return !tct.isNullOrEmpty()
    }

    fun xml(passphrase: String): String = buildString {
        append("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n")
        append("<WifiConfigStoreData>\n")
        append("<int name=\"Version\" value=\"1\" />\n")
        append("<SoftAp>\n")
        append("<string name=\"SSID\">").append(SSID).append("</string>\n")
        append("<int name=\"ApBand\" value=\"1\" />\n")          // SoftApConfiguration.BAND_2GHZ
        append("<boolean name=\"HiddenSSID\" value=\"false\" />\n")
        append("<int name=\"SecurityType\" value=\"1\" />\n")    // SECURITY_TYPE_WPA2_PSK
        append("<string name=\"Passphrase\">").append(passphrase).append("</string>\n")
        append("<int name=\"MaxNumberOfClients\" value=\"0\" />\n")
        append("<boolean name=\"AutoShutdownEnabled\" value=\"true\" />\n")
        append("<long name=\"ShutdownTimeoutMillis\" value=\"0\" />\n")
        append("<boolean name=\"ClientControlByUser\" value=\"false\" />\n")
        append("</SoftAp>\n")
        append("</WifiConfigStoreData>\n")
    }

    /** 12 hex characters: valid WPA2 passphrase (8..63), no characters that need XML escaping. */
    fun randomPassphrase(rnd: SecureRandom = SecureRandom()): String {
        val b = ByteArray(6).also { rnd.nextBytes(it) }
        return b.joinToString("") { "%02x".format(it) }
    }

    /**
     * Writes the file when the firmware needs it and the guest has not stored a hotspot configuration yet. Returns true
     * when the file was written. A guest-made file is never overwritten, so a configuration the user set up in the guest stays.
     */
    fun seed(root: File, api: Int): Boolean {
        if (!needed(root, api)) return false
        val f = File(root, FILE)
        if (f.isFile && f.length() > 0) return false
        val dir = f.parentFile ?: return false
        if (!dir.isDirectory && !dir.mkdirs()) return false
        val tmp = File(dir, f.name + ".tmp")
        tmp.writeText(xml(randomPassphrase()), Charsets.UTF_8)
        tmp.setReadable(true, true)
        tmp.setWritable(true, true)
        if (!tmp.renameTo(f)) { f.delete(); if (!tmp.renameTo(f)) { tmp.delete(); return false } }
        return true
    }
}
