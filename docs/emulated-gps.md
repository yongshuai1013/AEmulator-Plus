# Emulated GPS

**Settings → Emulated GPS** (per VM, applies at the next full boot) gives the guest a **GPS receiver** and adds **GPS manager** to the ⋮ menu.
Android 1.0–17 guests (API 1–37), on the universal (qemu) engine and on the native engine (1.0–2.2: universal engine only, see below).

The guest does not know it is emulated. The receiver sits where a chip's driver would: the guest's own location service loads it, so apps get a real `gps` provider, a satellite list
(`GnssStatus` / `GpsStatus`), NMEA sentences, and locations that are **not** flagged as mock. There is no mock-location setting, app-op or developer option involved. It works like the
emulated modem: the guest's stack talks to what it takes for hardware, and the hardware is fed from the host.

Everything in the manager takes effect in the running guest at once:

| Control | What the guest sees |
|---|---|
| Latitude / longitude / altitude / accuracy + **Set position** | a fix at that place, every second |
| **Paste** | "37.42, -122.08", `37°25'19.2"N 122°05'02.8"W`, `N 37 25.32 W 122 5.05`, a `geo:` URI, a Google Maps or OpenStreetMap link |
| **Pick on map** | a full-screen map: tap to drop a pin, **Use this location** sends it (the map stays open, so you can move again) |
| **Places** | a list of ~40 cities and landmarks |
| **GPS signal** off | an empty sky and no fixes (a tunnel, a basement); on again, the fixes come back |
| **Move** | walks the position along a heading at walk / run / bike / city / highway / train pace; the guest gets speed and bearing too |

The last position is stored with the VM and is where the next boot starts (first boot: the Googleplex, like the Android SDK emulator).

## The map

The picker draws country outlines from Natural Earth (public domain, `assets/gps/world.bin`, made by `tools/gen-world-map.py`), so it works without a network.
With **Street map** on it also draws OpenStreetMap tiles (© OpenStreetMap contributors), cached in the app's cache folder, so places seen once show offline.
Tile use follows the OSM tile policy (identifying User-Agent, two connections, no bulk download, a week of caching). Switch the street map off to never contact it.

## How it works

`native/gnsshal/` is the receiver, in C, without libc headers or an NDK (built with Zig like the other guest HALs). `gnss_core.h` is what the three front-ends share:

* the **host link**: a client of the host bridge on `/dev/aemu_gps` (`GpsBridge.kt`, `GpsProtocol.kt`, the framing of the Bluetooth bridge: `HELLO`, `STATUS`; events `FIX`, `SIGNAL`). It reconnects by itself and
  reports what the receiver is doing, which the manager shows.
* a **sky**: twelve GPS satellites that drift across it, the ones above 15° (at most nine) used in the fix, with plausible C/N0, elevation and azimuth;
* the **NMEA** of a receiver with a 3D fix (`GGA`, `GSA`, `RMC`, `GSV`), checksummed, from the host's position.

Which hardware interface carries it depends on the release (`GpsEmu.path`):

| Android | Interface | File installed |
|---|---|---|
| 1.0 – 2.2 (API 1–8) | no receiver: `app.aemu.stub.GpsStub` (in `aemu-wifi.jar`) is a client of the same host bridge and feeds the `gps` test provider of LocationManagerService | – (a guest process started with the VM) |
| 2.3 – 7.1 (API 9–25, 3.x included) | libhardware GPS module (`hardware/gps.h`), loaded by `GpsLocationProvider` | `gps.default.so` in `lib/hw` (and `lib64/hw`) |
| 8 – 13 (API 26–33) | HIDL `android.hardware.gnss@2.1::IGnss` (also answers `@2.0`, `@1.1` and `@1.0` clients: the framework's callback generation decides which structs it gets) | `vendor/bin/hw/android.hardware.gnss@2.1-service.aemu` |
| 14+ (API 34–37) | AIDL `android.hardware.gnss.IGnss`, version 2 | `vendor/bin/hw/android.hardware.gnss-service.aemu` |

The services need a Treble tree with a 64-bit side and a vendor partition (as the radio HAL does); any other tree falls back to the module, which is also installed beside the HIDL service on 8–9, where the
stock `gnss@1.0` wrapper loads it.

`TreeFixer.prepareGps` installs them before the guest starts:

* the firmware's own GPS pieces go aside (`system/.aemu-parked`) and come back when the setting is switched off: `gps.<board>.so` modules (`hw_get_module` would find them before `gps.default.so`), its GNSS service program, the
  section of its init file that starts it, and its `android.hardware.gnss` declaration in the VINTF manifests (the manifest is kept as it was);
* an init file and a VINTF declaration for ours (a fragment from Android 10, the device manifest before);
* `android.hardware.location(.gps)` in `system/etc/permissions/aemu-gps.xml`;
* up to Android 11, where the secure settings are in settings.db, the guest's Location switch is turned on once. Later releases keep those settings in XML the guest owns: switch Location on in the guest's settings if apps report no GPS.

The services use the same plumbing as the radio HAL: the AIDL one libbinder_ndk's C API, the HIDL one raw hwbinder (`../radiohal/radio_binder.h`), one thread each polling binder and the host link together.

## Limits

* **No network location provider.** A "network" (Wi-Fi / cell) provider is not part of a GPS receiver, so it is not emulated, and the guest's firmware decides what an app asking for it gets. (The earlier mock-provider
  design had a switch for it; images saved with it still load.)
* The GNSS **extensions** (raw measurements, batching, geofencing, AGNSS, configuration, antenna info, visibility control) are not there: the services answer those calls as unsupported and the legacy module returns no extension,
  which the framework handles. Only GPS L1 satellites are modelled.
* The AIDL service implements interface version 2, the first one (Android 14); newer frameworks use what that version has. The HIDL one answers every callback generation up to 2.1.
* **Android 1.0–2.2 has a test provider, not a receiver.** Those releases get their chip from `gps_get_interface()` inside the firmware's own `libhardware_legacy.so` (five interface generations, and nothing the app installs can replace a function inside that library), so the position is handed to LocationManagerService as the `gps` test provider instead. Apps get fixes with speed, bearing and altitude, and cannot tell (`isFromMockProvider()` is API 18), but there is no satellite list (`GpsStatus`) and no NMEA there. Needs the guest to run `app_process` (not the pre-1.0 `system/bin/runtime` layout).
* Recovery and native-UI VMs and the old 2.x fallback engine are not offered. 32-bit-only Treble trees on 8+ and x86 guests of those releases use the module.
* **Not run on a booted guest.** What is tested (all with gcc, no Android):
  * `native/gnsshal/tests/run.sh`: the module through the real `GpsInterface` against a fake host bridge (callbacks, thread, NMEA checksums, intervals, signal loss, reconnect);
  * `tests/run-aidl.sh`: the AIDL service against a fake libbinder_ndk: every parcel it sends to the framework's callback is decoded against the AIDL (parcelable framing and sizes, field values, call order, synchronous calls),
    plus requests, the SV/NMEA switches, interval, restart and a dead callback;
  * `tests/run-hidl.sh`: the HIDL service against a fake hwbinder kernel: registration with the service manager, the interface chain, scatter-gather buffers with the driver's parent-pointer checks, the struct layouts of all four
    callback generations, and the same behaviour;
  * the host Kotlin (protocol, bridge, geometry, parsing, install rules) is covered by unit tests, but the Gradle build was not run here either.
  The binders were not run against a real servicemanager/kernel, the services' arm64/x86_64 builds and the module's four builds were only cross-compiled and inspected, how real framework releases treat the extensions answered as unsupported is
  from the AOSP source, not from observation, and the whole UI has not been exercised. Expect to adjust for firmware that differs from AOSP.

Rebuild: `sh native/gnsshal/build-hal-zig.sh` (the module, four ABIs) and `sh native/gnsshal/build-services-zig.sh` (HIDL and AIDL services, arm64 and x86_64); both need only Zig (`pip install ziglang`). Rebuild the map: `python3 tools/gen-world-map.py ne_50m_admin_0_countries.geojson`.
