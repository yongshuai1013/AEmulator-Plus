/* AEmulator Plus, 2026-12-05: where the host camera works, and which HAL build each firmware gets. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

/**
 * The host camera (CAM2 passthrough, see native/camerahal/README.md) per engine and Android version.
 *  - universal engine (qemu): HAL1 `camera.oem.so` (built as camera.aemu_host.so, installed under HalNames.CAMERA), Android 4.0 - 7.1 (API 14-25)
 *  - universal engine, Android 2.3 (API 9-10, stock CameraService with the HAL_* libcamera interface): `libcamera.aemu.so`
 *    replaces system/lib/libcamera.so (the original is kept); not for HTC's own camera interface or the older/other 2.x ones
 *  - native arm64 engine: HAL1 for 5.0 - 7.1 (module API 1.0 up to 7.0, 2.4 for 7.1), then HAL 3 by release (same host passthrough,
 *    only the declared camera device version differs, see native/camerahal-n64/camera_hal3_host.c):
 *      Android 8.0 (26) device 3.2, Android 8.1 (27) device 3.3, Android 9 - 17 (28 - 37) device 3.4.
 *    A 3.4 device needs the guest's camera.device@3.4-impl.so and a camera provider that offers it as device@3.4. No engine
 *    tree ships those, so the app brings its own set (assets/engines/camera34, built from android-9.0.0_r1 by
 *    native/camera-device34, see [STACK34_FILES]) and TreeFixer installs it for Android 9 - 17 where the tree has the engine's
 *    own camera provider. [nativePlacements] only picks 3.4 when the tree has the library ([has34Impl]) and otherwise keeps
 *    what worked before: HAL1 module 2.4 for 9 and 10, the 3.3 HAL for 11 - 17.
 */
object CameraSupport {
    const val KK_MIN_API = 14
    const val KK_MAX_API = 25
    const val N64_MIN_API = 21
    const val N64_MAX_API = 37
    /** the last release whose camera service takes a module API 1.0 HAL */
    const val MODULE_1_0_MAX_API = 24
    /** first release with a HAL 3 only camera service (the 64-bit HAL 3.3 build) */
    const val HAL3_MIN_API = 30
    /** Android 8.0: camera device 3.2 (its provider knows no newer device) */
    const val HAL3_2_API = 26
    /** Android 8.1: camera device 3.3 */
    const val HAL3_3_API = 27
    /** Android 9 and later: camera device 3.4, where the tree has the library for it */
    const val HAL3_4_MIN_API = 28
    /** this release's camera application chokes on vendor tags it cannot look up: HAL 3 without the tag table */
    const val HAL3_NO_TAGS_API = 37

    /** the 3.4 camera device stack (asset in engines/camera34 -> guest paths, '#' stands for '/') */
    val STACK34_FILES = listOf(
        "vendor#lib64#camera.device@3.2-impl.so",
        "vendor#lib64#camera.device@3.3-impl.so",
        "vendor#lib64#camera.device@3.4-impl.so",
        "vendor#lib64#android.hardware.camera.device@3.4.so",
        "vendor#lib64#hw#android.hardware.camera.provider@2.4-impl.so")

    /** the tree must have the engine's own HIDL camera provider (a firmware's own camera stack is never replaced) */
    fun stack34Applies(engine: Engine, api: Int): Boolean = engine == Engine.N64 && api in HAL3_4_MIN_API..N64_MAX_API

    /**
     * Added for AEmulator Plus, 2026-12-05. Android 13 (API 33) and newer: the AIDL camera provider (native/camerahal-aidl,
     * android.hardware.camera.provider.ICameraProvider/internal/0), the same CAM2 host passthrough without the HIDL camera libraries.
     * Used where the tree has the engine's own HIDL camera provider (which it then replaces: its init service is parked) and the
     * firmware does not declare an AIDL camera provider itself. Set to false to keep the HIDL 3.4 stack for these releases.
     */
    const val AIDL_PROVIDER_ENABLED = true
    const val AIDL_MIN_API = 33
    const val AIDL_ASSET = "engines/camera-aidl/vendor#bin#hw#android.hardware.camera.provider-service.aemu"
    const val AIDL_BIN = "android.hardware.camera.provider-service.aemu"
    fun aidlProviderApplies(engine: Engine, api: Int): Boolean = AIDL_PROVIDER_ENABLED && engine == Engine.N64 && api in AIDL_MIN_API..N64_MAX_API

    /**
     * Added for AEmulator Plus, 2026-12-07. Android 2.0 - 2.2 (API 5 - 8) join 2.3 (API 9-10) in the legacy range: their stock
     * CameraService links the C function openCameraHardware() of libcamera.so (no id, one camera) and a CameraHardwareInterface
     * with the same virtual functions as 2.3.7 (diffed against android-2.1_r2 / android-2.2.3_r2), so the same HAL source is built
     * three times (native/camerahal-legacy/build.sh gb | froyo | eclair). Honeycomb 3.x (API 11 - 13) is built from its own source. Android 1.0 - 1.6
     * (API 1 - 4: CameraHardwareInterface with per-call callbacks, camera_hal_cs.cpp, headers from CyanogenMod's history) has three interface
     * generations, told apart by what the firmware's libcameraservice.so names ([classicAsset]).
     */
    const val CLASSIC_MIN_API = 1
    const val CLASSIC_MAX_API = 4
    const val LEGACY_MIN_API = 5
    const val LEGACY_MAX_API = 10
    const val FROYO_API = 8
    const val GINGERBREAD_MIN_API = 9
    /** Honeycomb 3.0 - 3.2: the same libcamera.so HAL_* functions as 2.3, but the preview is an ANativeWindow (camera_hal_hc.cpp, 3.2.4 headers) */
    const val HONEYCOMB_MIN_API = 11
    const val HONEYCOMB_MAX_API = 13

    /** the releases whose CameraService links a libcamera.so of the firmware directly (2.0 - 2.3, 3.x); 4.0+ use a HAL module */
    fun legacyApplies(api: Int): Boolean = api in CLASSIC_MIN_API..LEGACY_MAX_API || api in HONEYCOMB_MIN_API..HONEYCOMB_MAX_API

    /**
     * Android 1.x: the generation of CameraHardwareInterface the firmware's CameraService was built for, from the symbols it names (the
     * service has a Client::previewEnabled from the January 2009 drop on and startRecording from February 2009: Android 1.5 / 1.6 have both):
     * 1.0 -> libcamera.aemu10.so, previewEnabled only -> aemu11, recording too -> aemu15
     */
    fun classicAsset(serviceText: String?): String = when {
        serviceText == null -> "engines/common/libcamera.aemu15.so"
        serviceText.contains("startRecording") -> "engines/common/libcamera.aemu15.so"
        serviceText.contains("previewEnabled") -> "engines/common/libcamera.aemu11.so"
        else -> "engines/common/libcamera.aemu10.so"
    }

    /** the libcamera.so replacement for [api] (2.3: HAL_* functions; 2.2: openCameraHardware with libcamera_client; 2.0/2.1: with libui) */
    fun legacyAsset(api: Int, serviceText: String? = null): String = when {
        api <= CLASSIC_MAX_API -> classicAsset(serviceText)
        api >= HONEYCOMB_MIN_API -> "engines/common/libcamera.aemu32.so"
        api >= GINGERBREAD_MIN_API -> "engines/common/libcamera.aemu.so"
        api == FROYO_API -> "engines/common/libcamera.aemu22.so"
        else -> "engines/common/libcamera.aemu21.so"
    }

    /** 2.0 - 2.2: the firmware's CameraService must call the C symbol openCameraHardware; 2.3: it must not (HAL_openCameraHardware) */
    fun legacyUsesCSymbol(api: Int): Boolean = api < GINGERBREAD_MIN_API

    /** [skin]: the firmware's skin name; HTC's 2.3 has a camera interface of its own (engines/gb/libcamera.so) */
    fun supported(engine: Engine, api: Int, skin: String = ""): Boolean = when (engine) {
        Engine.KK -> api in KK_MIN_API..KK_MAX_API || (legacyApplies(api) && !skin.contains("HTC", true))
        Engine.N64 -> api in N64_MIN_API..N64_MAX_API
        else -> false
    }

    /**
     * AEmulator Plus, 2026-12-06. A HAL 3 build the app does not carry (the 3.2 / 3.4 files were missing from the assets of one
     * build: the install failed quietly and the guest fell back to the engine's own 640x480 camera.default.so, so every camera
     * showed 0.3 MP and Google Camera crashed on keys that HAL never had) is replaced by the 3.3 build with the same vendor tags.
     * Null when [asset] has no such stand-in.
     */
    fun fallbackAsset(asset: String): String? = when (asset.substringAfterLast('/')) {
        "camera.aemu_host3_34.so" -> "engines/common/camera.aemu_host3.so"
        "camera.aemu_host3_34_notags.so", "camera.aemu_host3_32.so" -> "engines/common/camera.aemu_host3_notags.so"
        else -> null
    }

    /** one HAL file for one library directory of the tree */
    data class Placement(val asset: String, val dirs: List<String>)

    /**
     * The camera device version the native engine's HAL declares for [api] (0x302, 0x303, 0x304), or null for a HAL1 module.
     * [has34Impl]: the guest tree has camera.device@3.4-impl.so; without it Android 9 and later keep their previous HAL.
     */
    fun nativeDeviceVersion(api: Int, has34Impl: Boolean = false): Int? = when {
        api >= HAL3_4_MIN_API && has34Impl -> 0x304
        api == HAL3_2_API -> 0x302
        api == HAL3_3_API -> 0x303
        api >= HAL3_MIN_API -> 0x303
        else -> null
    }

    /**
     * the files the native engine installs as camera.oem.so (HalNames.CAMERA) for [api] (64-bit tree; [has32] adds the 32-bit camera
     * service's one; [has34Impl] see [nativeDeviceVersion])
     */
    fun nativePlacements(api: Int, has32: Boolean, has34Impl: Boolean = false): List<Placement> {
        val out = ArrayList<Placement>()
        val hal64 = when (nativeDeviceVersion(api, has34Impl)) {
            // vendor tags (MIUI's table) only for the releases that table was made for; 3.2/3.3 on 8.x and 3.4 on 9/10 go without
            0x304 -> if (api in HAL3_MIN_API until HAL3_NO_TAGS_API) "camera.aemu_host3_34.so" else "camera.aemu_host3_34_notags.so"
            0x302 -> "camera.aemu_host3_32.so"
            0x303 -> if (api in HAL3_MIN_API until HAL3_NO_TAGS_API) "camera.aemu_host3.so" else "camera.aemu_host3_notags.so"
            else -> if (api > MODULE_1_0_MAX_API && api != 25) "camera.aemu_host64_24.so" else "camera.aemu_host64.so"
        }
        out += Placement("engines/common/$hal64", listOf("system/lib64/hw", "vendor/lib64/hw"))
        // a 32-bit camera service (6.0 mediaserver, the vendor one of 7.1): the HAL1 module of its API level
        if (has32 && api < HAL3_MIN_API) {
            val hal32 = if (api == 25) "camera.aemu_host_24.so" else if (api <= MODULE_1_0_MAX_API) "camera.aemu_host.so" else null
            if (hal32 != null) out += Placement("engines/common/$hal32", listOf("system/lib/hw", "vendor/lib/hw"))
        }
        return out
    }
}
