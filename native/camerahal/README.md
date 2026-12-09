# Host camera HAL1

ARM32 standard HAL1 module, module/device version 1.0. Independent of Sony or
Samsung sensor drivers. `TreeFixer` installs it only with the per-ROM opt-in;
`ro.hardware.camera=oem` selects it on newer ROM loaders (installed as `camera.oem.so`; the asset keeps its build name; see `core/HalNames.kt`). Older API 14–20
loaders ignore that class property; a reversible `camera.default.so` fallback
is installed as well. Existing default files/symlinks are backed up and restored
when camera access is disabled. Firmware APKs/ODEX are never patched.

Transport: `/dev/aemu_camera` Unix socket, 16-byte little-endian `CAM1` request
(operation, lens index, JPEG quality). Operations: 0 metadata, 1 preview stream,
2 current-preview-frame JPEG. Replies: `INF1` count + facing/orientation pairs;
`FRM1` or `JPG1` + byte count + 64-bit timestamp + payload; `ERR1` + negative
errno. Preview is 640×480 NV21. HAL renders RGBA8888 through guest gralloc,
delivers preview/JPEG callbacks and writes EXIF orientation. No raw/flash.

Video (Super Plus, 2026-10-11): `start_recording` lends 640×480 frames to the recorder
in six shared-memory slots, as `yuv420p` (I420, converted from the host NV21) with
monotonic timestamps; `release_recording_frame` frees a slot, a frame is dropped
when all six are out. Frame-rate parameters are accepted as asked (the host delivers
what it can). While the camera is on, `CamcorderProfiles` points the ROM's
`media_profiles.xml` camcorder profiles at 640×480 (original parked and restored).
Video sound comes from the audio HAL input stream (host microphone or silence).

Host access requires explicit setting, runtime permission and a resumed VM
activity. Enumeration does not open the camera and stays stable in background;
capture sessions and client sockets close on pause, VM stop or boot failure.
Guest apps must reopen the camera after host backgrounding.

Build on the Linux server: `cd native/camerahal; NDK=/path/to/ndk sh build.sh`.
Native memory/protocol smoke: `sh native/camerahal/tests/run.sh` (cc, ASan/UBSan).
Optional real-ROM Bionic check:

```sh
NDK=/path/to/ndk AEMU_TEST_SYSTEM_DIR=/path/to/extracted/system \
  sh native/camerahal/tests/bionic-run.sh
```

Requires qemu-arm, unshare user/PID namespaces, bash, host cc and the supplied
ROM's bin/linker, lib/libc.so, lib/libdl.so. Files are copied into a temporary
fixture; no ROM binaries are distributed. Checks the actual HAL's dlopen and
ARM ABI, then preview/JPEG callbacks with a fake host transport. This does not
exercise Camera2 hardware, the AEmulator QEMU/Binder engine or stock camera UI.
If stock libhardware/libcutils/liblog (and their libstdc++/libm dependencies) are
supplied too, it first reproduces the legacy loader's failure with only the class
property, then verifies successful `hw_get_module` selection via the default
fallback. This caught the sunset.12 integration gap that dlopen alone missed.

The fixture needs a root-mapped read-only property area before Bionic startup.
The isolated PID namespace also avoids old recursive-mutex thread-ID overflow
on servers with high tids. These are harness requirements, not firmware fixes.

ABI references:
[AOSP HAL1 camera.h](https://raw.githubusercontent.com/aosp-mirror/platform_hardware_libhardware/android-4.4.2_r1/include/hardware/camera.h),
[camera_common.h](https://raw.githubusercontent.com/aosp-mirror/platform_hardware_libhardware/android-4.4.2_r1/include/hardware/camera_common.h).
Device/module/gralloc offsets are checked at ARM compilation. Xperia ZR's
decompiled CameraService uses count/info at 0x80/0x84 and device ops at 0x40.
Sony's separate extension service and proprietary commands are not implemented;
passing the core ABI tests does not prove the Sony/Samsung stock apps work.

### Sony default-mode compatibility (sunset.20)

The ZR app selects `SCENE_RECOGNITION` by default but only adds its settings
object to the mode map when `sony-scene-detect-supported` is true. Previously
that missing mode caused a null dereference in `ParameterManager.updateVideoOption`
at line 172, before opening preview. The HAL now exposes that automatic-mode
shell, backed by the existing host automatic preview/JPEG path. Scene-apply types
and the extension version remain empty: no proprietary scene classification,
face detection, enhancement or Sony extension service is provided. The empty
version can still produce Sony's caught, nonfatal version-parsing warning.

Sony caches capability discovery in its own app preferences. If an existing
installation still crashes at the same line after updating, clear **only the
guest Camera app's data** in guest Settings to rediscover capabilities; this
resets camera preferences, not the whole ROM. Sunset does not erase app data.
This is a targeted initialization fix; stock-app preview/capture needs device
testing and may expose further unsupported vendor assumptions.

Loader references: [KitKat hardware.c](https://raw.githubusercontent.com/aosp-mirror/platform_hardware_libhardware/android-4.4.2_r1/hardware.c)
uses global hardware/board/platform/arch variants followed by `default`;
[Lollipop hardware.c](https://raw.githubusercontent.com/aosp-mirror/platform_hardware_libhardware/android-5.0.0_r1/hardware.c)
adds the per-class `ro.hardware.camera` lookup. The ZR's stock libhardware
matches the old path, verified by the optional loader integration test.

## Host passthrough ("CAM2", AEmulator Plus 2026-12-03)

The guest camera is the phone's camera, not a fixed 640×480 one. `HostCameraBridge` reads the host's Camera2
characteristics (`HostCameraCaps`), optionally narrows them with the machine's *Custom camera specs*
(`CameraSpec`, never beyond what the host does), and gives the HAL a ready HAL1 parameter string (op 3). The HAL parses it,
accepts only values it lists, and forwards what the guest picks:

- preview/video size: any listed host size, streamed as NV21 `FRM2` frames (host default: up to 1080p; custom up to 4K);
  video frames are scaled to `video-size` when it differs from the preview
- frame rate: `preview-fps-range` is mapped to the closest Camera2 `AE_TARGET_FPS_RANGE` (host default list reaches 60 fps)
- zoom (`zoom-ratios`, CONTROL_ZOOM_RATIO or crop region), flash (torch live, on/auto at the still), focus mode,
  exposure compensation: changed while previewing via op 4; `autoFocus()` runs a real AF trigger (op 5)
- stills: a real Camera2 JPEG at the chosen `picture-size` (all host JPEG sizes incl. the sensor's high-resolution modes,
  e.g. 50 MP) over a second connection while the preview keeps running; EXIF orientation comes from the host (`JPEG_ORIENTATION`).
  If a phone cannot combine the preview and a full-size JPEG stream, stills fall back to the preview frame.

Request (60 bytes): `CAM2` + 14 int32: operation, camera, quality, preview w/h, picture w/h, fps lo/hi (x1000), zoom
(percent), flash, focus, exposure, rotation. Replies: `PRM2`, `FRM2`/`JPG2` (24-byte header), `ACK2`, `ERR1`.
The old 16-byte `CAM1` requests are still served (640×480), so a HAL built before this keeps working.

Known limits: ultra-high-resolution sensor modes that need `SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION` are not used;
multi-camera zoom lens switching is the host's logical camera's own; a big preview costs emulated-CPU time because the
HAL draws every frame (that is why the host default stops at 1080p). The native arm64 engine's old
`native/camerahal-n64` camera (`CameraFeed`, text protocol) stays 640×480 and is what runs with the setting off.

### Native arm64 engine and Android 2.3 (2026-12-05)

With *Host camera* on, the same bridge (`/dev/aemu_camera`) serves the native engine through other HAL builds, installed as
`camera.oem.so` (the assets are named `camera.aemu_host*.so`) and selected by `ro.hardware.camera=oem` (`core/CameraSupport.kt` has the table):
`build-zig.sh` (HAL1: arm64 module 1.0 / 2.4, arm32 module 2.4), `../camerahal-n64/build3-host-zig.sh` (HAL 3.2 / 3.3 / 3.4 for Android 8.0+: see the table below,
`camera_hal3_host.c`), `../camerahal-legacy/build.sh` (Android 2.3's `libcamera.so`, `camera_hal_gb.cpp`). All are built with zig against stand-in
libc/libdl, no NDK. Widths of HAL 3 preview streams are multiples of 16 (the engine's gralloc has no row padding then).
Parameter key `aemu-sensor-mm` (sensor size) is for HAL 3's characteristics. Untested on a device: see NOTICE.md.

### Camera device versions of the native engine (2026-12-05)

The native engine's HAL 3 is one source (`camera_hal3_host.c`) built for three declared camera device versions; they behave the
same (the structures the HAL touches have the same layout in 3.2, 3.3 and 3.4: physical-camera fields come with 3.5). Only the
version a release's camera provider can load differs (`core/CameraSupport.kt`):

| Android | engine HAL | file |
|---|---|---|
| 5.0 - 7.1 | HAL1 | `camera.aemu_host64.so`, `camera.aemu_host_24.so`, `camera.aemu_host.so` |
| 8.0 (26) | HAL 3.2 | `camera.aemu_host3_32.so` |
| 8.1 (27) | HAL 3.3 | `camera.aemu_host3_notags.so` |
| 9 - 17 (28 - 37) | HAL 3.4 | `camera.aemu_host3_34_notags.so` (9, 10, 17), `camera.aemu_host3_34.so` (11 - 16, MIUI vendor tags) |

**The 3.4 files are built and shipped but not selected yet.** No engine tree has `camera.device@3.4-impl.so` and the shipped
`camera.provider@2.4-impl.so` libraries only know the 3.2 and 3.3 devices (checked with `strings`), so a 3.4 HAL would show the guest
no camera. `TreeFixer` selects 3.4 only when the tree has that library; until then 9 and 10 keep HAL1 module 2.4 and 11 - 17 the 3.3 HAL.
Android 8.0 / 8.1 moved from HAL1 module 2.4 to HAL 3.2 / 3.3 (their providers load those devices): untested on a device.
