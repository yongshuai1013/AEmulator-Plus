# Emulated NFC

**Settings → Emulated NFC** (per VM, applies at the next full boot) gives the guest an NFC adapter and adds **NFC manager** to the ⋮ menu.
Android 4.4–13 guests, on the universal (qemu) engine and on the native arm64 engine.

## The two modes (switch inside the manager)

| Mode | Tags come from | The guest's reads, writes and commands go to |
|---|---|---|
| **Emulated** | a virtual tag you compose in the manager | that virtual tag; everything the guest does shows in the log |
| **Phone NFC** | the phone's own reader (window must be open) | the real tag. Writes need the manager's switch (off every boot); "make read-only" is never allowed |

Virtual tags: NTAG215 (Type 2: NfcA + MifareUltralight + Ndef, READ / FAST_READ / WRITE / GET_VERSION served from 540 bytes of memory),
Type 4 (NfcA + IsoDep + Ndef, the NFC Forum Type 4 application plus an optional APDU script), bare ISO-DEP card (APDU script only),
blank tag (NdefFormatable until the guest formats it). Content: text, URL, MIME, raw NDEF hex, optional Android Application Record.
*Tap* presents the tag for 1.5 s, *Hold* keeps it until removed. Beam (NDEF push) works both ways: "ask the guest to send" shows the foreground
app's push message as output; "send to the guest" delivers a message like a peer would.

## How it works

`guest-nfc/` builds `aemu-nfc.jar`, which the host starts in the guest before zygote (like `aemu-wifi`). It registers the guest's `nfc` service
by extending the guest's *own* `INfcAdapter.Stub` / `INfcTag.Stub`, so one jar fits every release; the firmware's NFC app is parked while the
setting is on and `android.hardware.nfc` is declared. The service builds `Tag` objects, does reader mode, foreground dispatch,
NDEF/TECH/TAG intents (incl. AARs) and Beam, and asks the host (`/dev/aemu_nfc`, framing as the Bluetooth bridge, see `NfcProtocol.kt`)
for everything that touches a tag. `NfcBridge.kt` answers from the current tag.

## Limits

* No host card emulation: the guest cannot act as a card/wallet (INfcCardEmulation is not served).
* No Android 14+ (NFC moved into a mainline module), no recovery or native-UI VMs.
* Tag dispatch does not show the platform's "tag detected" sound/UI and ignores the screen lock.
* No Mifare Classic virtual tag (needs Crypto1).
* `build.sh` compiles the service against the real interfaces of Android 4.4, 5, 7, 8, 10, 12 and 13; it has **not** been run on a booted guest.
  `ActivityThread.systemMain()` is used for a system Context; if a firmware refuses it, only NDEF URL/MIME tags reach apps (via `am start`).

Rebuild the jar: `ANDROID_JARS=/dir ./app/guest-nfc/build.sh` (needs `aidl`, `dalvik-exchange` or d8, JDK 8+; `/dir/android-<api>.jar` for 19 21 24 26 29 31 33).
