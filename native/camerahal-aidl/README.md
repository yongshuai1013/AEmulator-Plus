# AIDL camera HAL (Android 13 and newer)

`camera_aidl_service.c` is `android.hardware.camera.provider-service.aemu`: the AIDL
`android.hardware.camera.provider.ICameraProvider/internal/0` (with `ICameraDevice` and `ICameraDeviceSession`) that cameraserver of
Android 13..17 asks for, backed by the same host passthrough as the HIDL/HAL 3 stack (CAM2 bridge, `/dev/aemu_camera`,
`HostCameraBridge`): the phone's real camera characteristics (narrowed by the machine's camera spec), streams at the size the
application configures, frame rate / zoom / flash / focus / exposure compensation of each request sent to the phone, real AF scans,
real Camera2 JPEGs for BLOB streams.

* No HIDL libraries, no hwservicemanager, no `camera.device@3.x-impl`: only libbinder_ndk (like `../powerhal/power_service.c`).
  Parcels are read/written by hand in the layout of the frozen AIDL versions 1..4 (fetched from the LineageOS mirror of AOSP
  `hardware/interfaces`, branch lineage-24.0; the method order is the same in all four versions).
* Buffers: AIDL NativeHandle -> `AHardwareBuffer_createFromHandle` -> `AHardwareBuffer_lockPlanes` (real plane addresses and strides),
  so it works with whatever mapper the guest has instead of the legacy `gralloc` module the HAL 3 build needs.
* Metadata always inline: the request/result FMQs are answered with an empty descriptor (cameraserver then uses `fmqSettingsSize 0`).
* Streams: IMPLEMENTATION_DEFINED -> RGBA_8888 (YCbCr_420_888 for video-encoder consumers), YCbCr_420_888, BLOB. No input/RAW/offline
  streams, no HAL buffer management, no physical cameras, no torch (the flash is a request's flash mode), no hot plug.
* Reports interface version 1 (`-DCAM_AIDL_VERSION=N` / second argument of the build script): every later version only appends.
* The host model, stream reader, stills, controls and templates are `../camerahal-n64/camera_hal3_host.c` verbatim:
  `sh sync-core.sh` regenerates `host_core_a.h` / `host_core_b.h` from it.

Build (arm64, only `python3 -m pip install ziglang`): `sh build-service-zig.sh` ->
`app/src/main/assets/engines/camera-aidl/vendor#bin#hw#android.hardware.camera.provider-service.aemu`.
Installed by `TreeFixer.installAidlCameraProvider` (API 33+, native engine): binary to `/vendor/bin/hw/`, `.rc`, VINTF fragment
`/vendor/etc/vintf/manifest/aemu-camera.xml`; the engine's HIDL provider init file is parked meanwhile. Roll back with
`CameraSupport.AIDL_PROVIDER_ENABLED = false`.

Test: `sh tests/run.sh` (gcc, plus a checkout of LineageOS/android_system_media for the real libcamera_metadata). Fake binder, fake
AHardwareBuffer with padded strides, fake CAM2 host; every parcel is decoded against the AIDL layout, pixels/JPEG trailer checked,
ASan + UBSan. It proves framing and behaviour; **it has not run in a guest**.

## Camera specs: what reaches which HAL

The bridge (`HostCameraBridge`) tells a guest what a machine's camera spec says and serves what the phone can do. Every phone lens is a
guest camera (the bridge's `INF2` lens list, up to 8; the first two are the first rear and the first front lens, which is all a HAL built
before it asks for: `INF1`). A value under the phone's is reported and gives less; a value over it is reported as set and gives the most
the phone allows (`CameraSpecResolver.hostStill / hostStream / hostZoom`; frame rates go to the nearest range the phone has).

| spec | HAL1 (parameters) | HAL 3 (legacy 3.2-3.4 and this AIDL service) |
|---|---|---|
| lenses (all host cameras) | first rear + first front | all, up to 8 |
| photo sizes, incl. the 50 MP maximum-resolution mode | yes, `picture-size-values` | yes, BLOB stream sizes; sizes only the sensor's maximum-resolution mode gives are taken in that mode (`aemu-maxres`) |
| preview / video size, frame rate, zoom, flash, exposure compensation | yes | yes (`CONTROL_ZOOM_RATIO` as well as the crop region; `CONTROL_ZOOM_RATIO_RANGE`) |
| focus modes | auto, continuous picture/video, fixed | + macro, EDOF, infinity (`aemu-focus-modes`; the bridge uses the nearest mode the phone has) |
| focal length, view angles | yes (`focal-length`, view angles) | yes |
| sensor size, pixel array | no place in HAL1 | yes (`SENSOR_INFO_PHYSICAL_SIZE`, pixel array = biggest still) |
| aperture, ISO range, colour filter, orientation | orientation only | yes (`aemu-aperture`, `aemu-iso`, `aemu-cfa`; orientation from the lens list) |
| Camera2 hardware level | no | told only when a machine asks (`aemu-hwlevel`); otherwise limited, which is what these HALs honour |
| 35 mm equivalent, angle of view, crop factor, pixel size | computed by the guest app from the above | computed by the guest app from the above |

Not passed (the phone has them, a guest cannot get them yet): RAW_SENSOR/RAW10 (needs the raw capability set and DNG metadata),
YCBCR_P010 (10-bit streams), JPEG_R (gain-map JPEGs with the matching dynamic-range keys), 8K live video (a stream is limited to 4K,
12 MB a frame), ultra-high-resolution as a capability (its sizes are offered as ordinary BLOB sizes), and a hardware level above limited
as anything but a claim. The settings screen shows them under "Only on the phone".
