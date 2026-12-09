# Camera manager

Added 2026-12-06. With the VM setting **Camera** on, the ⋮ menu has a **Camera manager**. For every camera the guest sees you choose what it is fed with:

- **Its own phone camera** (default; nothing changes)
- **Another phone camera**, e.g. front and rear swapped (one-tap *Swap front and rear*)
- **An image** or **a video** (played in a loop, no sound), imported into the app
- **A test pattern** (colour bars with a moving marker)

The reported specs never change: photo/preview/video sizes, frame rates, zoom, orientation and flash/focus capabilities still come from the camera's own spec. Frames are scaled (fill/crop or fit/black bars), turned and optionally mirrored to the size the guest asks for. Changes apply immediately, even while a camera app is open.

Notes
- Pictures from another phone camera are turned to match the guest camera's mounting; mirror is "left to right as you see it".
- Stills from a swapped/mirrored phone camera use the preview-size frame (the sensor's own JPEG cannot be turned or mirrored); image/video stills are rendered at the full still size.
- The host camera permission is only requested while some guest camera uses a phone camera.
- Routes and imported media are stored per VM in `files/cameraemu/` and removed with the VM.

Files: `core/CameraEmuStore.kt`, `CameraEmuFrames.kt`, `CameraEmuFeed.kt`, `CameraEmuImport.kt`, `ui/CameraManagerDialog.kt`, `res/values/camera_emu.xml`, `test/.../CameraEmuTest.kt`; modified `HostCameraBridge.kt`, `GuestVm.kt`, `ImageStore.kt`, `VmActivity.kt`.

## Android 1.0 - 3.x (added 2026-12-08)

The universal engine's host camera used to start at Android 4.0 (a HAL module) plus 2.3 (`libcamera.so`). Releases before 4.0 have no HAL module: the
firmware's CameraService links the vendor's `libcamera.so` directly and talks to a C++ `CameraHardwareInterface`. The app replaces that library
(the firmware's own goes aside in `system/.aemu-parked` and comes back when the setting is switched off), and only when the firmware's
`libcameraservice.so` asks for exactly what the replacement offers (a service that also needs Samsung's or Qualcomm's own symbols is left alone, with a log line).
The sources are in `native/camerahal-legacy/` (`build.sh [out] gb|froyo|eclair|honeycomb|classic10|classic11|classic15`, headers fetched by `fetch-headers.py`):

| Android | API | Asset | Interface it implements | Headers |
|---|---|---|---|---|
| 1.0 | 1 | `libcamera.aemu10.so` | `openCameraHardware()`, `startPreview(cb, user)`, no `previewEnabled` | CyanogenMod `frameworks/base` history, Initial Contribution |
| January 2009 builds | 1-2 | `libcamera.aemu11.so` | + `previewEnabled` | same history, 2009-01-09 |
| 1.5, 1.6 | 3-4 | `libcamera.aemu15.so` | + `getRawHeap`, overlay, recording with timestamps | same history, 2009-03-03 (identical to the `donut` branch) |
| 2.0 - 2.1 | 5-7 | `libcamera.aemu21.so` | `openCameraHardware()` + message-type callbacks (the 2.3 class) | AOSP `android-2.1_r2` |
| 2.2 | 8 | `libcamera.aemu22.so` | same, `libcamera_client` | AOSP `android-2.2.3_r2` |
| 2.3 | 9-10 | `libcamera.aemu.so` | `HAL_*` functions | AOSP `android-2.3.7_r1` |
| 3.0 - 3.2 | 11-13 | `libcamera.aemu32.so` | `HAL_*` + preview into an `ANativeWindow` through the guest's gralloc | AOSP `android-3.2.4_r1` |

For 1.x the generation is read from the firmware's `libcameraservice.so` (it names `previewEnabled` from the January 2009 drop on and `startRecording` from February 2009),
because 1.0 and 1.1 share API numbers with builds that differ in the interface. Each `CameraHardwareInterface` copy in the sources is checked against the real header's
order of virtual functions (a mismatch would call the wrong function). 1.x apps have no list of supported sizes to choose from, so a size the host does not offer is
replaced by the nearest one it does, and the guest is told so. The focus and still callbacks run on helper threads.

Not run on a booted guest: the libraries compile and link against the real headers of each release; the C++ imports match what those releases' libraries
export only by their headers (checked against the 1.6 / 2.x / 3.2 sources, not against firmware). Honeycomb 3.0 / 3.1 are assumed to have 3.2's interface. HTC firmware is not offered on 2.0 - 3.x.
