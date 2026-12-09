/* Modified for AEmulator Plus, 2026-11-25: Xperia Play gamepad scan codes in the emulated key layout.
 * Modified for AEmulator Sunset, 2026-10-03: source-backed host motion HAL.
 * Modified for AEmulator Super Plus, 2026-10-11: camcorder profiles for video.
 * Modified for AEmulator Plus, 2026-10-28: optional system_server watchdog patch (Android 14+).
 * Modified for AEmulator Plus, 2026-11-22: Google ExtServices config overlay without a Google ExtServices module.
 * GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.system.Os
import android.system.OsConstants
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile

/**
 * Подгонка дерева прошивки под запуск без ядра и железа.
 *  - [sanitize] выполняется один раз после импорта: убирает вендорские драйверы, которые полезли бы
 *    в несуществующее железо (GPU, композитор, OMX, датчики, камера…). Файлы не удаляются —
 *    переносятся в /system/.aemu-parked, чтобы можно было вернуть.
 *  - [fixup] выполняется перед каждым запуском: кладёт файлы движка, создаёт узлы /dev и /sys,
 *    каталоги, которые создаёт init, восстанавливает владельцев и т.п.
 */
class TreeFixer(
    private val ctx: Context,
    private val paths: VmPaths,
    private val img: GuestImage,
    private val log: (String) -> Unit,
) {
    private val root get() = paths.root
    private val engine get() = img.engine
    private val kernel get() = Kernel64.forApi(img.api)

    /** The GPU option as this boot uses it: off for a Broadcom V3D firmware, whose SurfaceFlinger never goes through EGL (see [BroadcomGpu.v3dFirmware]). */
    private val gpuOn: Boolean by lazy { img.settings.gpu && !(img.arch == GuestArch.ARM && BroadcomGpu.v3dFirmware(root)) }

    /** 6.0+ userland by the firmware's own libc, not by the API number (a Marshmallow preview reports 22). */
    private val mPlus: Boolean by lazy { BionicProbe.isMarshmallowPlus(root, img.api) }

    // ---------------------------------------------------------------- однократно после импорта

    /** android.hardware.graphics.allocator@2.0-impl.so / android.hardware.graphics.composer@2.1-impl.so (HIDL passthrough impls) */
    private fun isGraphicsHidlImpl(name: String) =
        Regex("^android\\.hardware\\.graphics\\.(allocator|composer)@[0-9.]+-impl\\.so$").matches(name)

    /**
     * Any HIDL passthrough implementation of the firmware (android.hardware.audio@4.0-impl.so, ...keymaster@3.0-impl.so,
     * ...light@2.0-impl.so, ...camera.provider@2.4-impl.so and so on). They are not hardware modules: the HAL service
     * dlopen()s them by name, and without one it dies with "Could not get passthrough implementation".
     * Android Things (and Pixel) boards put the keymaster in a vendor.google.* package (vendor.google.iot.keymaster@3.1-impl.so,
     * served by vendor.google.iot.keymaster@3.1-service): the "android." prefix alone parked it as "not a default module",
     * keymaster-3-1 found no impl, keystore waited for IKeymasterDevice for ever (exit 255, restarting) and system_server
     * died on a null IKeystoreService (the "zygote crash": the system zygote exits with it).
     *
     * Modified for AEmulator Plus (2026-11-23): an OEM's own HAL package (<oem>.hardware.<x>@V-impl.so) counts too. Motorola's
     * audio service (motorola.hardware.audio@2.0-service) registers android.hardware.audio@2.0 and then
     * motorola.hardware.audio@2.0::IMotDevicesFactory, and the second is loaded from motorola.hardware.audio@2.0-impl.so. That
     * file was parked as "not a default module" (and sanitize()'s restore of a 32-bit tree skipped it for the same reason):
     * "Could not get passthrough implementation for motorola.hardware.audio@2.0::IMotDevicesFactory/default", "Error while
     * registering IMotDevicesFactory service: 1", exit 134, restarted 12 times, audioserver never found its HAL.
     */
    private fun isHidlImpl(name: String) =
        Regex("^(android\\.(hardware|hidl)|vendor\\.google|[a-z][a-z0-9_]*\\.hardware)\\.[A-Za-z0-9_.]+@[0-9.]+-impl[A-Za-z0-9_.-]*\\.so$").matches(name)

    /**
     * Added for AEmulator Plus (2026-11-30). Windows 10 Mobile "Project A" (ArcadiaArm / AoW, Android 4.4): its SurfaceFlinger
     * is plain AOSP 4.4 but has no framebuffer fallback; with no composer it logs "hwcomposer module not found" and aborts
     * (exit 134, restarted for ever). The firmware's own composer, hwcomposer.hyperv.so (HostConnection from
     * libOpenglSystemCommonHyperv.so, i.e. the ADSS "GLRender" channel), is made to work by the guest shim, so on this
     * firmware it is kept as it is: not parked, and the engine's stand-in composer is not given to it (see [framebufferComposer]).
     */
    private fun hypervComposerKept(): Boolean = HyperVGraphics.isTree(root)

    /**
     * Added for AEmulator Plus (2026-11-30). sanitize() runs once, at import, so an image imported by an earlier build keeps
     * Astoria's graphics files (composer, gralloc, EGL / GLES) in system/.aemu-parked for ever: the restore has to run at every
     * start, from fixup(), before eglConfig() and the HAL passes look at the tree.
     */
    private fun restoreHypervGraphics() {
        if (!hypervComposerKept()) return
        runCatching {
            val parked = File(root, "system/.aemu-parked")
            for (rel in HyperVGraphics.KEPT) {
                val aside = File(parked, rel.replace('/', '#'))
                val live = File(root, rel)
                if (aside.isFile && !live.exists()) {
                    live.parentFile?.mkdirs()
                    if (aside.renameTo(live)) log("${live.name}: the firmware's own file is back (Windows 10 Mobile keeps its Hyper-V graphics)")
                    else log("${live.name}: could not be taken out of system/.aemu-parked")
                }
            }
        }.onFailure { log("hyperv graphics restore: ${it.message}") }
    }

    /**
     * Added for AEmulator Plus, 2026-11-30. Rockchip firmware (RCA RCT6103W46 and other rk30 tablets) ships a "gpu"
     * hardware module (gpu.rk30board.so, a small clock-governor HAL, no GL code) and libperformance_runtime.so, the JNI
     * library behind com.android.server.am.DevicePerformanceTool, which system_server uses while it starts the activity
     * manager. The library's gpuInit() does hw_get_module("gpu") and keeps the device it opens; getGpuLevels() has a path
     * for "no device" that hands its own jobject argument to String16(const char*). With the module set aside
     * (the "gpu" class is in sanitize()'s park list) that path ran on every boot: strlen() on a local reference
     * (SIGSEGV at 0x26500001 in libc, thread ServerThread), system_server died, zygote exited with 137. On the tablet
     * the module is always there, so the path is never taken. The module is therefore left in place, exactly as the
     * firmware has it, whenever the library that needs it is in the tree. Nothing of the firmware is modified.
     */
    private fun gpuPerformanceHalWanted(): Boolean =
        listOf("system/lib", "vendor/lib", "system/vendor/lib").any { File(root, "$it/libperformance_runtime.so").isFile }

    /** Puts the "gpu" module back for a tree that was imported while it was still being set aside; true if one was restored. */
    private fun restoreGpuPerformanceHal(): Boolean {
        if (!gpuPerformanceHalWanted()) return false
        var restored = false
        File(root, "system/.aemu-parked").listFiles().orEmpty()
            .filter { it.name.matches(Regex("(system|vendor|system#vendor)#lib#hw#gpu\\.[^#]+\\.so")) }
            .forEach { parked ->
                val dst = File(root, parked.name.replace('#', '/'))
                if (dst.exists() || isLink(dst)) return@forEach            // something already stands there: keep it
                dst.parentFile?.mkdirs()
                if (parked.renameTo(dst)) { restored = true; log("gpu HAL: ${dst.name} put back (libperformance_runtime.so needs it, system_server crashed in strlen without it)") }
            }
        return restored
    }

    fun sanitize() {
        val parked = File(root, "system/.aemu-parked").apply { mkdirs() }
        var n = 0
        restoreHypervGraphics()
        fun park(f: File) {
            if (!f.exists() && !isLink(f)) return
            val rel = f.relativeTo(root).path.replace('/', '#')
            val dst = File(parked, rel)
            dst.delete()
            if (f.renameTo(dst)) n++
        }
        // 1. HAL-модули: оставляем только нейтральные *.default.so и безвредные классы
        val keepClasses = setOf("audio_policy", "local_time", "power", "keystore", "consumerir", "vibrator", "memtrack")
        val parkClasses = setOf(
            "gralloc", "hwcomposer", "copybit", "overlay", "sensors", "camera", "gps", "nfc", "nfc_nci",
            "lights", "audio", "fm", "bluetooth", "hdmi", "tv", "display", "ir", "wlan", "gpu", "fingerprint",
        )
        for (dir in listOf("system/lib/hw", "vendor/lib/hw", "system/vendor/lib/hw")) {
            File(root, dir).listFiles()?.forEach { f ->
                val name = f.name
                if (!name.endsWith(".so")) return@forEach
                val cls = name.substringBefore('.')
                val variant = name.removeSuffix(".so").substringAfter('.', "")
                val isDefault = variant == "default" || variant == "goldfish"
                when {
                    // Added for AEmulator Plus (2026-11-04): an x86 / x86-64 firmware runs its own HAL services in the translators and
                    // nothing of the engine's (arm) HAL set is installed for it, so the firmware's own HIDL passthrough impls and
                    // audio modules are the only ones there will ever be. Set aside, the 32-bit audio service (Android 10 x86-64 runs
                    // android.hardware.audio@2.0-service as a 32-bit program) found no android.hardware.audio@4.0-impl.so in
                    // /vendor/lib/hw: "Could not get passthrough implementation for android.hardware.audio@4.0::IDevicesFactory/default",
                    // "Could not register audio core API 2, 4 nor 5", exit 134, and audioserver waited for the factory for ever.
                    img.arch.foreign && (isHidlImpl(name) || cls == "audio") -> {}
                    // HIDL passthrough implementations (android.hidl.memory@1.0-impl.so: 32-bit audioserver maps its
                    // effect buffers through it) are not hardware modules
                    name.contains('@') && dir == "system/lib/hw" -> {}
                    // A firmware with no 64-bit side: the engine's arm64 graphics impls cannot replace these, so the
                    // firmware's own 32-bit allocator/composer impls are the only ones there will ever be
                    // (the same goes for every other impl: audio, keymaster, gatekeeper, light, power, memtrack, thermal,
                    // sensors, camera provider... the engine ships its arm64 impls only, and a 32-bit HAL service
                    // cannot load those; parked, the services found no impl at all and system_server/audioserver/
                    // cameraserver/keystore waited for them forever)
                    isPure32Tree(root) && (isGraphicsHidlImpl(name) || isHidlImpl(name)) -> {}
                    // The board's memtrack and boot control modules are not named "default" (Android Things: memtrack.dummy.so,
                    // selected by ro.hardware.memtrack=dummy; bootctrl.default.so is a link to bootctrl.bcb.so) and touch no
                    // hardware the engine replaces. Set aside, the memtrack and boot HAL services die at start ("hw_get_module
                    // ... failed: -2"), the boot control one through a link left dangling.
                    isPure32Tree(root) && (cls == "memtrack" || cls == "bootctrl") -> {}
                    // Windows 10 Mobile (Astoria): its own composer is the only one its SurfaceFlinger will run with
                    (cls == "hwcomposer" || cls == "gralloc") && variant == "hyperv" && hypervComposerKept() -> {}
                    // родной gralloc.default прошивки работает с fb0, который эмулирует qemu, — оставляем
                    // Added for AEmulator Plus, 2026-11-30: see gpuPerformanceHalWanted
                    cls == "gpu" && gpuPerformanceHalWanted() -> {}
                    cls == "gralloc" && isDefault -> {}
                    // звук даёт движок
                    cls == "gralloc" || (cls == "audio" && variant == "primary.default") -> park(f)
                    cls == "audio" && (variant.startsWith("a2dp") || variant.startsWith("usb") || variant.startsWith("r_submix")) -> {}
                    // Android Things: the board's pin map (peripheral_io.<board>.so) is plain user-space code that tells the
                    // peripheral manager daemon which GPIO/I2C/SPI/UART names exist; set aside, every app that opens
                    // a peripheral dies with "Unknown I/O name"
                    cls == "peripheral_io" -> {}
                    cls in keepClasses && isDefault -> {}
                    cls == "audio_policy" -> if (!isDefault) park(f)
                    cls in parkClasses -> park(f)
                    !isDefault && cls !in keepClasses -> park(f)
                    !isDefault -> park(f)
                }
            }
        }
        // 2. вендорские драйверы OpenGL: их место займёт GL-мост
        for (dir in listOf("system/lib/egl", "vendor/lib/egl", "system/vendor/lib/egl")) {
            File(root, dir).listFiles()?.forEach { f ->
                val nm = f.name
                val vendorGl = (nm.startsWith("libEGL_") || nm.startsWith("libGLESv1_CM_") || nm.startsWith("libGLESv2_") ||
                    nm.startsWith("libGLESv3_") || (nm.startsWith("libGLES_") && nm != "libGLES_android.so" && nm != X86SoftwareGles.ALIAS) ||
                    nm.startsWith("libq3dtools") || nm.startsWith("eglsubAndroid") || nm.startsWith("libRBEGL") || nm.startsWith("libRBGLES"))
                if (vendorGl && !(HyperVGraphics.isKeptName(nm) && hypervComposerKept())) park(f)
            }
        }
        // 3. аппаратные кодеки OMX переполняют стек OMXMaster и роняют mediaserver
        for (rel in listOf("system/lib/libstagefrighthw.so", "vendor/lib/libstagefrighthw.so", "system/vendor/lib/libstagefrighthw.so")) park(File(root, rel))
        // 3c. (2026-11-21) another firmware library may still list the parked plugin in DT_NEEDED: LG's libimsmmpf.so -> libstagefrighthw.so.
        // Without the file com.lge.ims dies in System.loadLibrary("ims") (UnsatisfiedLinkError, "Unfortunately, IMS has stopped").
        runCatching { installStagefrightStub() }.onFailure { log("stagefrighthw stub: ${it.message}") }
        // 3d. (2026-11-21) LG /cust carrier overlays: see parkCustOverlays
        runCatching { parkCustOverlays() }.onFailure { log("cust overlay: ${it.message}") }
        // 2026-11-22: a Google ExtServices config overlay on an AOSP ExtServices module: see parkExtServicesOverlayMismatch
        runCatching { parkExtServicesOverlayMismatch() }.onFailure { log("ext services overlay: ${it.message}") }
        // 3a. with the vendor OMX plugin gone, a board list that names only its own audio decoders leaves nothing to decode with
        runCatching { MediaCodecsPolicy.ensureSoftwareAudio(root) }.getOrDefault(emptyList()).takeIf { it.isNotEmpty() }
            ?.let { log("media codecs: software audio decoders added: ${it.joinToString()}") }
        // 3b. Qualcomm libavenhancements.so (/vendor/lib): libmedia/libstagefright/libmedia_jni dlopen() it by name, so zygote and every
        // app_process helper load it, and it drags in libmediaplayerservice, libstagefright_wfd, libExtendedExtractor and libdashplayer
        // (strace: openat chain in zygote). DashPlayer's weak symbols then override the real ones and every ART process dies with
        // SIGSEGV at a heap address, lr = libdashplayer+0xc003 (Razer Forge, API 23). The callers treat a failed dlopen as "no
        // extensions" and use the stock code paths; mediaserver does not need it either.
        for (rel in listOf("system/lib/libavenhancements.so", "vendor/lib/libavenhancements.so", "system/vendor/lib/libavenhancements.so")) park(File(root, rel))
        // 4. заслонки ядра: /dev/binder как каталог, группы планировщика
        File(root, "dev/binder").takeIf { it.isDirectory }?.let { wipe(it) }
        File(root, "dev/cpuctl").takeIf { it.exists() }?.let { wipe(it) }
        log("firmware prep: vendor modules set aside: $n")
    }

    // ---------------------------------------------------------------- перед каждым запуском

    /**
     * Precompiled code of 5.0+ system apps and of the framework (the odex files in oat/arm and framework/arm) is the only copy: the jars
     * and apks are stripped. installd's dexopt on a fresh /data replaced or unlinked those files inside /system
     * (a real /system is read-only), and the next boot died in system_server with "No original dex files found".
     * Taking the write bit away makes such writes fail harmlessly; ImageStore.wipe gives it back before deleting.
     */
    /**
     * Added for AEmulator Plus (2026-12-08). Dalvik (Android 4.x and older) MediaTek firmware: [MtkNativeCheckPatch] makes
     * com.mediatek.common.jpe.NativeCheck.checkMtk() return at once. Its native half (libnativecheck-jni.so, MediaTek's "DRVB" pattern
     * check) can only pass on a real MediaTek chip: it logs "CRE_PATTER_2 verify fail", poisons the heap with 0xddeeaadd and checkMtk() throws
     * "error - not mtk", so the settings provider never starts and system_server ends with zygote (exit 137). Reporting the right chip
     * (see [SocProfiles.firmwareChipId]) does not help: the check is not a property test. Runs at every start (idempotent). The stock jar
     * is kept once as system/.aemu-parked/system#framework#<jar>.orig and a patched jar is only ever derived from it; the dalvik-cache copy
     * of the jar's dex is dropped when the jar changes (the runtime optimizes it again on the next start).
     */
    private fun mtkNativeCheckGuard() = runCatching {
        if (img.api > 20) return@runCatching
        for (name in MtkNativeCheckPatch.JAR_NAMES) {
            val jar = listOf("system/framework/$name", "system/system/framework/$name").map { File(root, it) }.firstOrNull { it.isFile } ?: continue
            val backup = File(root, "system/.aemu-parked/system#framework#$name.orig")
            val cache = File(root, "data/dalvik-cache/system@framework@$name@classes.dex")
            if (backup.isFile && !MtkNativeCheckPatch.isStockPlusPatch(jar, backup)) {
                backup.copyTo(jar, overwrite = true)
                Os.chmod(jar.path, 0b110_100_100)
                cache.delete()
                log("mtk: $name was edited by something else, restored to the stock one")
            }
            val r = MtkNativeCheckPatch.patchJar(jar, backup)
            when (r.outcome) {
                WatchdogPatch.Outcome.PATCHED -> {
                    Os.chmod(jar.path, 0b110_100_100)
                    cache.delete()
                    log("mtk: $name patched, NativeCheck.checkMtk() returns at once (MediaTek's DRVB chip check cannot pass here)")
                }
                WatchdogPatch.Outcome.ALREADY -> log("mtk: $name is already patched")
                WatchdogPatch.Outcome.ABSENT -> {}
                WatchdogPatch.Outcome.UNEXPECTED -> log("mtk: $name has NativeCheck, but not the code this patch knows (${r.detail}), left as is")
            }
        }
    }.onFailure { log("mtk: NativeCheck patch failed: ${it.message}") }

    /**
     * The framework's precompiled code has no other copy (the jars are stripped), and on the native engine of a release
     * before 10 it disappears from a container after a day, a week: system/framework/oat/arm is found empty while the boot
     * images next to it are intact, and system_server dies in the class loader ("No original dex files found"). Whatever
     * removes the files (it needed the folder writable, so it is not the guest at its start), a second name for each of them
     * is kept in system/.aemu-oat (a hard link: no space; a copy where the link is refused), and a file that is gone from
     * its folder is put back at the next start. What is there and not yet kept, or kept at another size (a firmware update),
     * is kept. A file changed in place, to the same size, changes its kept name too: the write bit is what stops that.
     */
    private fun keepOatCopies() = runCatching {
        val sys = File(root, "system")
        val store = File(sys, ".aemu-oat")
        fun walk(d: File, out: MutableList<File>) {
            d.listFiles()?.forEach { f -> if (f.isDirectory) walk(f, out) else if (f.isFile) out.add(f) }
        }
        fun open(d: File) {
            d.listFiles()?.forEach { if (it.isDirectory) open(it) }
            d.setWritable(true, false)
        }
        fun link(from: File, to: File): Boolean {
            to.parentFile?.mkdirs()
            if (runCatching { Os.link(from.absolutePath, to.absolutePath) }.isSuccess) return true
            return runCatching { from.copyTo(to, overwrite = true) }.isSuccess
        }
        var saved = 0
        var back = 0
        val fw = File(sys, "framework")
        for (name in listOf("oat", "arm", "arm64")) {
            val live = File(fw, name)
            val keep = File(store, "framework/$name")
            if (!live.isDirectory && !keep.isDirectory) continue
            if (live.isDirectory) open(live) else live.mkdirs()
            // 1. what is kept and gone from its folder comes back
            val kept = ArrayList<File>()
            walk(keep, kept)
            for (k in kept) {
                val f = File(live, k.relativeTo(keep).path)
                if (f.exists()) continue
                f.parentFile?.mkdirs()
                if (link(k, f)) { f.setReadable(true, false); back++ }
            }
            // 2. what is there and not yet kept (or kept at another size) is kept
            val now = ArrayList<File>()
            walk(live, now)
            for (f in now) {
                val k = File(keep, f.relativeTo(live).path)
                if (k.isFile && k.length() == f.length()) continue
                k.delete()
                if (link(f, k)) saved++
            }
        }
        if (back > 0) log("framework oat: $back files of the firmware's precompiled code were gone and are put back from system/.aemu-oat")
        if (saved > 0) log("framework oat: $saved files kept in system/.aemu-oat")
    }.onFailure { log("framework oat: copies not kept: ${it.message}") }

    private fun protectOat() {
        keepOatCopies()
        val sys = File(root, "system")
        var n = 0
        fun lock(d: File) {
            d.listFiles()?.forEach { f -> if (f.isFile) { if (f.canWrite()) { f.setWritable(false, false); n++ } } else if (f.isDirectory) lock(f) }
            d.setWritable(false, false)
        }
        File(sys, "framework").listFiles()?.filter { it.isDirectory && (it.name == "oat" || it.name == "arm" || it.name == "arm64" || it.name == "x86") }?.forEach { lock(it) }
        for (top in listOf("app", "priv-app")) File(sys, top).listFiles()?.forEach { app ->
            File(app, "oat").takeIf { it.isDirectory }?.let { lock(it) }
        }
        if (n > 0) log("oat files write-protected: $n")
    }

    fun fixup(owners: Boolean = true) {
        // (2026-12-08) the bridge's copy under a driver name (HalNames) is made by GuestVm at every start: it must not reach the vendor-GL parking below
        runCatching { HalNames.removeEglAliases(root) }
        if (owners) seedOwners()
        // 2026-12-04: before anything reads /product: the phone's init lays /mi_ext/product and /product/{codename} over it
        runCatching { ProductOverlay.apply(root, emptyList(), log)?.takeIf { it.merged > 0 || it.failed > 0 }?.let { log(it.report()) } }
            .onFailure { log("product overlay: ${it.message}") }
        runCatching { sweepCgroupAccounting() }.onFailure { log("cgroup sweep: ${it.message}") }
        restoreHypervGraphics()
        restoreGpuPerformanceHal()
        installEngineFiles()
        installSensorHal()
        File(root, "system/framework/aemu-setup.jar").let { dst ->
            dst.parentFile?.mkdirs()
            eaOpen("engines/common/aemu-setup.jar").use { src -> dst.outputStream().use { src.copyTo(it) } }
            dst.setReadable(true, false)
        }
        installCameraHal()
        protectOat()
        fixThemeXml()
        parkWhetstone()
        parkPlayReady()
        yamahaCodecGuard()
        mediaserverCameraSize()
        disableTegraRmInit()
        parkQcomServices()
        // 2026-11-21: also on every start, so a tree imported before these two existed is repaired without a re-import
        runCatching { installStagefrightStub() }.onFailure { log("stagefrighthw stub: ${it.message}") }
        runCatching { parkCustOverlays() }.onFailure { log("cust overlay: ${it.message}") }
        // 2026-11-22: a Google ExtServices config overlay on an AOSP ExtServices module: see parkExtServicesOverlayMismatch
        runCatching { parkExtServicesOverlayMismatch() }.onFailure { log("ext services overlay: ${it.message}") }
        parkUnreadableVintfLinks()
        swapMtkAudioHal()
        // Modified for AEmulator Plus (2026-11-06): say which jars the VM gets beyond the firmware's own list, or why none
        BootClasspathRepair.forget(root)
        runCatching { log(BootClasspathRepair.repair(root, img.bootclasspath).report()) }
        // glibc (Google TV) firmware: the engine's GL shims are bionic libraries (NEEDED libdl.so / libc.so) and cannot
        // be loaded by a glibc userland ("load_driver(libGLES_android.so): libdl.so: cannot open shared object file",
        // then no EGL display, SurfaceFlinger cannot pick a config and system_server dies with SIGSEGV).
        // They also replace the firmware's own libGLES_android.so, so use the firmware's software renderer instead.
        // ⚠ the GPU bridge/shim of the KK engine exists for ARM guests only until the x86 build of it does (GuestVm.settings turns the
        // GPU off for such a guest): with the stored setting this would put ARM libraries into an x86 tree (libEGL: "unexpected e_machine: 40").
        val gpuForArch = img.arch == GuestArch.ARM || EngineAssets.exists(ctx, "engines/${Engine.KK.id}${img.arch.assetSuffix}/libGLES.so") ||
            EngineAssets.kkX86OpenBridge(ctx, img.engine, img.arch) ||
            (img.engine == Engine.N64 && img.arch == GuestArch.X86_64 && EngineAssets.exists(ctx, EngineAssets.X86_64_GPU_BRIDGE))
        eglConfig(gpuOn && gpuForArch && !GuestPreload.isGlibcFirmware(root))
        makeDataDirs()
        fixDataRootAccess()
        runCatching {
            if (GuestRootAliases.ensureEtc(root)) log("init: restored /etc -> /system/etc alias")
        }.onFailure { log("init: could not prepare /etc alias: ${it.message}") }
        ProjectAFramework.enableWallpaperService(root, log)   // 2026-11-30
        miuiSdkFiles()
        parkRustRuntimeConfig()
        makeUserZeroLink()
        makeDevNodes()
        rootLinks()
        fixApex()
        scudoStub()
        guestOverlay()
        bpfMapNotes()
        aconfigStorage()
        kernelPolicyUnread()
        makeSysNodes()
        ThermalSysfs.apply(root, img.settings, log)
        makeProcMounts()
        vendorAudioPolicy()
        resolvConf()
        caCerts()
        audioPolicy()
        audioOpenSlot()
        seedSamsungCsc()
        qemuAudioPolicy()
        engineAudioEffects()
        qtaguid()
        if (engine == Engine.N64 && kernel.webView64) for (dir in listOf("product/app", "system/app", "system/product/app", "system_ext/app"))
            File(root, dir).listFiles().orEmpty().filter { it.isDirectory && it.name.contains("webview", true) }
                .flatMap { it.listFiles().orEmpty().filter { f -> f.isFile && f.name.endsWith(".apk") } }
                .forEach { apk ->
                    // the stock manifest it overwrites is kept for a later delta OTA (see DeltaOta.stockBytes)
                    val undo = File(root, "system/.aemu-parked/" + apk.relativeTo(root).path.replace('/', '#') + WebView64.UNDO_SUFFIX)
                    WebView64.prefer64(apk, log, undo)
                }
        vendorChecks()
        flattenedLinks()
        shellLink()
        fontsLink()
        custpackLinks()
        pldHints()
        berlinOsalGuard()
        intelCeShims()
        hdmiRxGuard()
        appProcessLink()
        scriptShebangs()
        samsungEfs()
        samsungTlcGuard()
        selinuxOff()
        surfaceGuard()
        surfaceFlingerGuard()
        framebufferComposer()
        btiGuard()
        executableCodeCache()
        binderAttemptAcquire()
        mspaceHooks()
        iwmmxtToNeon()
        glassGestureGuard()
        glassBluetoothPark()
        disableStallingPackages()
        m3AccountProviderGuard()
        glassLocationProvider()
        seedDefaultIme()
        lockWearRotation()
        keyLayout()
        for (n in LOGS) File(root, "dev/log/$n").let { if (!it.isFile) { it.parentFile?.mkdirs(); it.createNewFile() } }
        makeFb()
        // 6.0 preview: its libc leaves nearly every symbol unversioned and its linker still checks the version tag of
        // a reference, so the engine's libraries (built against versioned "@LIBC" symbols) must not carry the tag
        if (mPlus) {
            val n = LibcVersions.relaxEngineLibs(root)
            if (n > 0) log("libc: version tags removed from $n engine librar${if (n == 1) "y" else "ies"} (libc.so defines the symbols unversioned)")
        }
    }

    /**
     * Скрипты am/pm/input/monkey… в старых прошивках начинаются с «# Script…» без #!. Ядро на такой
     * execve отвечает ENOEXEC и mksh запускает файл сам, а qemu вместо этого падает «Exec format error».
     */
    /** Only app_process32 shipped: add the app_process link the pm/am/input scripts and our helper services expect. */
    private fun appProcessLink() {
        if (AppProcess.ensureLink(root)) log("app_process: only app_process32 present, linked system/bin/app_process -> app_process32")
    }

    private fun scriptShebangs() {
        val ap = AppProcess.path(root)
        var fixed = 0
        val failed = ArrayList<String>()
        // the commands (system/bin, system/xbin) plus the *.sh helpers the framework runs itself (WifiHW runs
        // system/etc/wifi/wifi_device_detect.sh: "Error while loading ...: Exec format error" in logcat)
        val files = ArrayList<File>()
        for (dir in listOf("system/bin", "system/xbin")) File(root, dir).listFiles()?.let { files += it }
        File(root, "system/etc").walkTopDown().maxDepth(3).filter { it.isFile && it.name.endsWith(".sh") }.forEach { files += it }
        run {
            for (f in files) {
                if (!f.isFile || f.length() > 64_000 || java.nio.file.Files.isSymbolicLink(f.toPath())) continue
                val head = runCatching { f.inputStream().use { s -> ByteArray(2).also { s.read(it) } } }.getOrNull() ?: continue
                // am/pm/input/monkey…: "exec app_process" is looked up through PATH, and the default PATH of 2.2–4.x/Google TV
                // starts with /sbin:/vendor/bin:/system/sbin, so run from a plain shell (adb shell) it fails where the same
                // command with /system/bin first works. These scripts all set base=/system: call it by its full path.
                if (head[0] == '#'.code.toByte() && head[1] == '!'.code.toByte()) {
                    runCatching {
                        val t = f.readText(Charsets.ISO_8859_1)
                        val u = AppProcess.fixExec(t, ap)
                        if (u != t) { f.writeText(u, Charsets.ISO_8859_1); fixed++ }
                    }
                    continue
                }
                if (head[0] != '#'.code.toByte()) continue
                // a read-only or odd-owner file made writeBytes() fail silently and left "pm: Exec format error" behind:
                // retry through a temp file that replaces the original, keeping the mode bits
                val ok = runCatching {
                    val body = ("#!/system/bin/sh\n" + AppProcess.fixExec(String(f.readBytes(), Charsets.ISO_8859_1), ap)).toByteArray(Charsets.ISO_8859_1)
                    val exec = f.canExecute()
                    try { f.writeBytes(body) } catch (_: Exception) {
                        f.setWritable(true, true)
                        val tmp = File(f.parentFile, f.name + ".aemu-tmp")
                        tmp.writeBytes(body)
                        if (!tmp.renameTo(f)) { f.delete(); if (!tmp.renameTo(f)) { tmp.delete(); error("cannot replace") } }
                    }
                    f.setReadable(true, false)
                    f.setExecutable(true, false)
                    if (exec) f.setExecutable(true, false)
                }.isSuccess
                if (ok) fixed++ else failed += f.name
            }
        }
        if (fixed > 0) log("scripts: #! added to $fixed shell script(s) and \"exec app_process\" made absolute (system/bin, system/xbin, system/etc/*.sh)")
        if (failed.isNotEmpty()) log("scripts: could not add #! to ${failed.joinToString()}")
    }

    /**
     * Samsung: без /efs/FactoryApp/factorymode = ON прошивка считает себя заводской и поверх всего
     * рисует таблицу «PDA / CSC / RF Cal Date…», а часть служб работает в режиме заводского теста.
     */
    private fun samsungEfs() {
        val efs = File(root, "efs")
        if (!efs.isDirectory) return
        val dir = File(efs, "FactoryApp").apply { mkdirs() }
        for (n in listOf("factorymode", "keystr")) {
            val f = File(dir, n)
            if (runCatching { f.readText().trim() }.getOrNull() != "ON") runCatching { f.writeText("ON") }
        }
    }

    private fun qcomAudioFlinger(): Boolean = runCatching {
        val af = File(root, "system/lib/libaudioflinger.so")
        af.isFile && String(af.readBytes(), Charsets.ISO_8859_1).contains("setFmVolume")
    }.getOrDefault(false)

    /**
     * Samsung 4.0 AudioFlinger (AudioPolicyService::getParamFromPolicy) calls an extra slot (+108) of the audio_policy
     * struct that only Samsung's own policy library (audio_policy.<board>.so) fills in. The generic
     * audio_policy.default.so leaves it null, so the first getParameters("situationVolume") from the framework killed
     * mediaserver with PC=0. When the firmware ships that library (sanitize parked it) it is installed as the
     * default policy module; the generic one is kept aside.
     */
    private fun vendorAudioPolicy() {
        // Modified for AEmulator Plus (2026-10-30): Samsung 4.1/4.2 too. Their generic audio_policy.default.so is the
        // AOSP-derived fallback whose sVolumeProfiles table fills only 10 streams, while the firmware's AudioFlinger and
        // policy loop over 13 (applyStreamVolumes: 0..12): streams 10..12 get NULL volume curves and the constructor's
        // setOutputDevice -> computeVolume -> volIndexToAmpl dereferences one (SIGSEGV +0x9d98, r4=0, every start; Samsung
        // GT-I8260 4.1.2). The board's own audio_policy.<board>.so (audio_policy.msm7627a.so, on libaudiopolicy_sec.so)
        // carries the complete table; the device loads it by ro.board.platform, the emulator's guest loads "default".
        val samsungJb = img.api in 16..17 && (img.skin.contains("TouchWiz", true) || img.skin.contains("Samsung", true))
        if (img.api >= 16 && !samsungJb) return
        runCatching {
            val af = File(root, "system/lib/libaudioflinger.so")
            val marker = "getParamFromPolicy".toByteArray(Charsets.ISO_8859_1)
            fun has(b: ByteArray): Boolean {
                outer@ for (i in 0..b.size - marker.size) {
                    for (k in marker.indices) if (b[i + k] != marker[k]) continue@outer
                    return true
                }
                return false
            }
            if (!samsungJb && (!af.isFile || !has(af.readBytes()))) return
            val parkedDir = File(root, "system/.aemu-parked")
            val hw = File(root, "system/lib/hw")
            val candidates = (parkedDir.listFiles()?.filter { it.name.startsWith("system#lib#hw#audio_policy.") && it.name.endsWith(".so") && !it.name.endsWith("#audio_policy.default.so") } ?: emptyList()) +
                (hw.listFiles()?.filter { it.name.startsWith("audio_policy.") && it.name.endsWith(".so") && it.name != "audio_policy.default.so" } ?: emptyList())
            val vendor = candidates.firstOrNull { has(it.readBytes()) } ?: return
            val dst = File(hw, "audio_policy.default.so")
            val bytes = vendor.readBytes()
            if (dst.isFile && dst.length() == bytes.size.toLong() && dst.readBytes().contentEquals(bytes)) return
            val keep = File(parkedDir, "audio_policy.default.so.generic")
            if (!keep.isFile && dst.isFile) { parkedDir.mkdirs(); dst.copyTo(keep) }
            dst.writeBytes(bytes)
            dst.setReadable(true, false)
            dst.setExecutable(true, false)
            if (samsungJb) { // forget the stand-ins that were tried instead: GuestVm.swapAudioPolicy must not put the generic policy back
                for (n in listOf("system#lib#hw#audio_policy.default.so", "audio-aosp-failed", "audio-rom-wrap", "audio-rom-failed", "audio_policy.aosp-bad"))
                    File(parkedDir, n).delete()
                for (n in listOf("libaemu_apaosp.so", "libaemu_approm.so")) File(root, "system/lib/$n").delete()
            }
            log("audio: Samsung audio policy (${vendor.name.substringAfterLast('#')}) installed as the default policy")
        }.onFailure { log("audio: Samsung audio policy install failed: ${it.message}") }
    }

    /**
     * Samsung firmware reads /system/csc/customer.xml (carrier customisation), normally supplied by the CSC partition,
     * which the importer skips. Without it Messaging (com.android.mms.csc.CscParser.search, "File didn't exist") dies with
     * a NullPointerException in Application.onCreate, instantly on every launch. An empty but well-formed file is enough
     * for the parser to find "no carrier overrides".
     */
    private fun seedSamsungCsc() {
        runCatching {
            val samsung = isSamsungFirmware()
            val f = File(root, "system/csc/customer.xml")
            if (!samsung || f.exists() || !File(root, "system/app").isDirectory) return
            f.parentFile?.mkdirs()
            f.writeText("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<CustomerData>\n  <GeneralInfo>\n  </GeneralInfo>\n  <Settings>\n  </Settings>\n</CustomerData>\n")
            f.setReadable(true, false)
            f.parentFile?.setReadable(true, false); f.parentFile?.setExecutable(true, false)
            log("csc: wrote an empty /system/csc/customer.xml (Samsung Messaging needs the file)")
        }.onFailure { log("csc: cannot write customer.xml: ${it.message}") }
    }

    /**
     * Samsung KitKat AudioFlinger calls open_output_stream at another offset of audio_hw_device than AOSP does (108):
     * on SM-C115M 4.4.2 the call landed on a stub of the stand HAL, "Failed to open primary output" followed and every
     * audio policy (Samsung's, then the AOSP stand-in) died in mediaserver with no output to work with. The offset is
     * read from the firmware's own libaudioflinger and handed to the HAL in /aemu.audio.slot; the HAL moves the end of
     * its device structure accordingly. No file means the AOSP layout.
     */
    private fun audioOpenSlot() {
        val f = File(root, "aemu.audio.slot")
        runCatching {
            val samsung = isSamsungFirmware()
            val af = File(root, "system/lib/libaudioflinger.so")
            val slot = if (img.api >= 16 && samsung && af.isFile) AudioHalAbi.openOutputSlot(af.readBytes()) else null
            if (slot != null && slot > 108 && slot <= 172 && slot % 4 == 0) {
                if (!f.isFile || f.readText().trim() != slot.toString()) f.writeText("$slot\n")
                f.setReadable(true, false)
                log("audio: AudioFlinger opens the output at device slot $slot (AOSP 108), HAL layout shifted")
            } else {
                if (f.exists()) f.delete()
                if (img.api >= 16 && samsung) log("audio: AudioFlinger open_output_stream slot: ${slot ?: "unknown"}")
            }
        }.onFailure { log("audio: cannot write aemu.audio.slot: ${it.message}") }
    }

    /**
     * The mediaserver runs with ro.kernel.qemu=1 (emulator audio output). Samsung 2.x AudioPolicyService() skips
     * createAudioPolicyManager() in that mode and then calls setSystemProperty() on the NULL policy manager:
     * mediaserver died with SIGSEGV at the first start, every start (see ElfPatch.policyBranchIn).
     * The firmware's libaudioflinger is patched to always create its policy; the stock file is kept aside.
     */
    private fun qemuAudioPolicy() = runCatching {
        val lib = File(root, "system/lib/libaudioflinger.so")
        if (!lib.isFile) return@runCatching
        val keep = File(root, "system/.aemu-parked/system#lib#libaudioflinger.so")
        val d = lib.readBytes()
        if (ElfPatch.policyBranchOffsets(d).isEmpty()) { // not this firmware, or already patched
            log("audio: libaudioflinger policy branch not found (already patched or different build)")
            return@runCatching
        }
        backupOnce(lib, keep)
        if (ElfPatch.policyManagerAlways(lib) > 0) log("audio: AudioPolicyService creates its policy in emulator mode (libaudioflinger patched)")
        else log("audio: libaudioflinger policy patch was not written")
    }.onFailure { log("audio: libaudioflinger policy patch failed: ${it.message}") }

    /** hw device version the firmware's libaudioflinger compares the primary HAL against, null when it cannot be read */
    private fun expectedHalVersion(): Int? = runCatching {
        val af = File(root, "system/lib/libaudioflinger.so")
        if (af.isFile) AudioHalAbi.expectedDeviceVersion(af.readBytes()) else null
    }.getOrNull()

    /**
     * Added for AEmulator Plus, 2026-10-30. Samsung firmware is recognised by more than the skin label: a GT-I9100 4.1.1
     * image whose skin came out as "AOSP" (no TouchWiz marker found) was treated as non-Samsung, so the Samsung audio HAL
     * rules never ran and the plain AOSP-layout HAL was installed. This AudioFlinger calls open_output_stream at device
     * slot +104 (ICS-style), the AOSP HAL has another method there, and mediaserver died with SIGSEGV (code 139) at
     * AudioFlinger::openOutput on every start. Skin, brand, model, image name and ro.product.manufacturer are all checked.
     */
    private fun isSamsungFirmware(): Boolean {
        if (img.skin.contains("TouchWiz", true) || img.skin.contains("Samsung", true)) return true
        if (img.brand.contains("samsung", true) || img.name.contains("samsung", true)) return true
        if (Regex("^(GT|SM|SGH|SCH|SHV|SPH|SHW|YP)-", RegexOption.IGNORE_CASE).containsMatchIn(img.model.trim())) return true
        return runCatching {
            File(root, "system/build.prop").readText().lowercase().let {
                it.contains("ro.product.manufacturer=samsung") || it.contains("ro.product.brand=samsung")
            }
        }.getOrDefault(false)
    }

    private fun samsungDeviceSlots(): Boolean = runCatching {
        val af = File(root, "system/lib/libaudioflinger.so")
        af.isFile && AudioHalAbi.openOutputSlot(af.readBytes()) == 116
    }.getOrDefault(false)

    private fun openOutputSlotIs(slot: Int): Boolean = runCatching {
        val af = File(root, "system/lib/libaudioflinger.so")
        af.isFile && AudioHalAbi.openOutputSlot(af.readBytes()) == slot
    }.getOrDefault(false)

    private fun afHasFmVolumeSlot(): Boolean = runCatching {
        val af = File(root, "system/lib/libaudioflinger.so")
        af.isFile && AudioHalAbi.hasFmVolumeAfterMasterVolume(af.readBytes())
    }.getOrDefault(false)

    private fun directTrackAudio(): Boolean = AudioHalAbi.directTrackApi(img.api) && runCatching {
        AudioHalAbi.usesDirectTrackTail(File(root, "system/lib/libnbaio.so").readBytes())
    }.getOrDefault(false)

    /**
     * MediaTek 4.x: libaudioflinger loads the primary HAL from /system/lib/libaudio.primary.default.so
     * (AudioMTKHardware, which needs the MTK sound driver — silent here). Park it as libaudio.mtk.so and put
     * our HAL there; it forwards the DcRemove filter AudioFlinger links from that library to the original.
     */
    private fun swapMtkAudioHal() {
        swapMtkAudioHalImpl()
        redirectMtkAudioDeps()
    }

    /**
     * Other MediaTek libraries link symbols that only MTK's own HAL has (libmtkplayer.so needs
     * AudioResourceManager::getInstance(); libmtkplayer is pulled in by libmediaplayerservice and, through
     * libandroid_servers, by system_server — both died at link time). The stand-in exports just the DcRemove filter,
     * so those libraries are pointed at the parked original instead; the path has exactly the length of the old
     * name and is the one the stand-in itself uses, so the library is loaded once per process.
     * libaudioflinger is left alone: it is the one that must see the stand-in.
     */
    private fun redirectMtkAudioDeps() = runCatching {
        if (!File(root, "system/lib/libaudio.mtk.so").isFile) return@runCatching
        var n = 0
        for (dir in listOf("system/lib", "system/lib/hw", "vendor/lib", "vendor/lib/hw")) {
            File(root, dir).listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".so") && f.name != "libaudioflinger.so" && f.name != "libaudio.mtk.so" &&
                    f.name != "libaudio.primary.default.so" && !isLink(f))
                    n += ElfPatch.redirectNeeded(f, "libaudio.primary.default.so", "/system/lib/libaudio.mtk.so")
            }
        }
        if (n > 0) log("audio: $n MediaTek librar${if (n == 1) "y" else "ies"} linked to the original HAL (libaudio.mtk.so)")
    }.onFailure { log("audio: HAL link redirect failed: ${it.message}") }

    private fun swapMtkAudioHalImpl() {
        if (engine != Engine.KK || img.api < 17) return
        val lib = File(root, "system/lib/libaudio.primary.default.so")
        val orig = File(root, "system/lib/libaudio.mtk.so")
        if (!orig.isFile) {
            if (!lib.isFile || !isMtkAudio(root)) return
            if (!lib.renameTo(orig)) return
        }
        val asset = "engines/kk/audio.primary.mtk.so"
        runCatching {
            // AudioFlinger asks libhardware for module class "libaudio"/"primary" here, and libhardware rejects a module
            // whose id differs ("load: id=libaudio != hmi->id=audio"). The same asset serves the AOSP-style loader
            // (hw/audio.primary.default.so, id "audio"), so only this copy gets the id changed.
            val raw = eaOpen(asset).use { it.readBytes() }
            val hal = HalModuleId.retarget(raw, MTK_HAL_MODULE_ID)
            if (hal == null) log("audio: cannot set the HAL module id to $MTK_HAL_MODULE_ID, AudioFlinger will refuse it")
            val bytes = hal ?: raw
            if (lib.isFile && lib.length() == bytes.size.toLong() && lib.readBytes().contentEquals(bytes)) return
            lib.outputStream().use { it.write(bytes) }
            lib.setReadable(true, false)
            log("audio: MediaTek HAL replaced with the emulator HAL (module id $MTK_HAL_MODULE_ID)")
        }.onFailure { log("audio: MediaTek HAL swap failed: ${it.message}") }
    }

    /**
     * MIUI 8 reads system/media/theme/theme_compatibility.xml while zygote preloads classes. Some builds ship it with
     * nested comments ("<!-- <!-- ...") that Android's strict XML parser rejects; ThemeCompatibility and MiuiResources
     * then fail to initialise in every process and the system never finishes booting (black screen). Double hyphens
     * inside comments are separated so the file parses.
     */
    /**
     * Added for AEmulator Plus (2026-11-19): see the call site. Copies the Oplus multimedia / GPU / pre-cache configs the
     * firmware ships read-only into the place RomUpdate would have put them (data/oplus/multimedia), when missing.
     */
    private fun seedOplusMultimedia() {
        val names = listOf("oplus_gpu_feature_config.xml", "oplus_precache_configs.xml",
            "multimedia_display_feature_config.xml", "oplus_screen_effect_features_config.xml")
        val srcDirs = listOf("my_product/vendor/etc", "my_product/etc", "system_ext/etc", "system/system_ext/etc", "odm/etc", "vendor/etc",
            "system/my_product/vendor/etc", "system/my_product/etc").map { File(root, it) }
        // only an Oplus firmware has the GPU extension: no need to touch any other tree
        if (!File(root, "system_ext/lib64/libgpuserviceextimpl.so").isFile && !File(root, "system/system_ext/lib64/libgpuserviceextimpl.so").isFile) return
        val dstDir = File(root, "data/oplus/multimedia")
        var seeded = 0
        for (n in names) {
            val dst = File(dstDir, n)
            if (dst.isFile && dst.length() > 0) continue
            val src = srcDirs.map { File(it, n) }.firstOrNull { it.isFile && it.length() > 0 } ?: continue
            runCatching {
                dstDir.mkdirs()
                src.copyTo(dst, overwrite = true)
                dst.setReadable(true, false)
                seeded++
            }
        }
        if (seeded > 0) log("data/oplus/multimedia: $seeded Oplus config file(s) copied from the firmware (gpuservice's PreCacheService has no object without oplus_gpu_feature_config.xml, SIGSEGV on the first request)")
    }

    private fun fixThemeXml() {
        val f = File(root, "system/media/theme/theme_compatibility.xml")
        if (!f.isFile || f.length() > 4_000_000) return
        runCatching {
            val s = f.readText()
            if (!s.contains("<!-- <!--")) return
            val out = StringBuilder(s.length)
            var i = 0
            while (true) {
                val a = s.indexOf("<!--", i)
                if (a < 0) { out.append(s, i, s.length); break }
                out.append(s, i, a + 4)
                val e = s.indexOf("-->", a + 4)
                if (e < 0) { out.append(s, a + 4, s.length); break }
                out.append(s.substring(a + 4, e).replace("--", "- -")).append("-->")
                i = e + 3
            }
            f.writeText(out.toString())
            log("theme_compatibility.xml: nested comments fixed")
        }
    }

    /**
     * MIUI 8: ActivityManagerService calls MIUI's Whetstone service (an app process) while holding its own lock, and that
     * process in turn waits for the same lock. The watchdog then restarts system_server over and over and the boot never
     * finishes. Whetstone only does background-power bookkeeping, so its package is set aside.
     */
    private fun parkWhetstone() {
        val apk = File(root, "system/app/Whetstone.apk")
        if (!apk.isFile || !File(root, "system/app/miuisystem.apk").isFile) return
        runCatching {
            val dir = File(root, "system/.aemu-parked").apply { mkdirs() }
            if (apk.renameTo(File(dir, "Whetstone.apk"))) {
                File(root, "data/dalvik-cache/system@app@Whetstone.apk@classes.dex").delete()
                log("MIUI: Whetstone package set aside (deadlock with the activity manager)")
            }
        }
    }

    /**
     * Samsung/TouchWiz ICS: drmserver loads every plugin from /system/lib/drm while it handles the first DRM
     * request after boot. libplayreadyplugin.so (Microsoft PlayReady) dereferences a NULL pointer there (SIGSEGV at
     * 0x4, exit 139) because its device-key / platform setup cannot succeed on the emulator. drmserver then dies,
     * 'drm.drmManager' disappears from servicemanager and every DrmManagerClient call blocks waiting for it.
     * The plugin only serves PlayReady-protected media, which can never play here, so it is set aside; drmserver
     * simply registers the remaining plugins (OMA/forward-lock). The stock file is kept for a later delta OTA.
     */
    private fun parkPlayReady() = runCatching {
        val plugin = File(root, "system/lib/drm/libplayreadyplugin.so")
        if (!plugin.isFile && !isLink(plugin)) return@runCatching
        val parked = File(root, "system/.aemu-parked/system#lib#drm#libplayreadyplugin.so")
        parked.parentFile?.mkdirs()
        val moved = if (isLink(plugin) || parked.exists()) plugin.delete() else plugin.renameTo(parked)
        if (moved) log("DRM: PlayReady plugin set aside (drmserver crashed in it)")
    }.onFailure { log("DRM: could not set aside the PlayReady plugin: ${it.message}") }

    /**
     * Added for AEmulator Plus, 2026-10-30. Samsung firmware with the Yamaha MC-1N2 codec (libmediayamahaservice.so, the
     * "media.yamahaplayer" service that mediaserver starts first): the service drives the codec through two thin ALSA
     * wrappers, AlsaHwdepCtrl (snd_hwdep_open("mc1n2", 2)) and AlsaMixerCtrl (snd_mixer_attach("mc1n2")). There is no sound
     * card under qemu-user (audio goes through the engine's own HAL), so both opens fail (logcat: "snd_hwdep_open(mc1n2, 2):
     * Permission denied", "snd_mixer_attach(\"mc1n2\") err = -13", "Failed to initialize MediaYamaha Server"). The service
     * registers anyway, but half initialised, so every client request is answered with an error. The codec cannot exist
     * here, so these wrappers are made to report success and do nothing: the service initialises, and its codec register
     * writes, volume and switch updates go nowhere, as they would with the chip absent. Only those nine functions are
     * touched, found by name, so any firmware that ships the library is covered and one without it is not affected. The stock
     * file is kept in system/.aemu-parked.
     */
    private fun yamahaCodecGuard() = runCatching {
        val funcs = setOf(
            "_ZN7android6yamaha5media13AlsaHwdepCtrl4openEv",
            "_ZN7android6yamaha5media13AlsaHwdepCtrl5closeEv",
            "_ZN7android6yamaha5media13AlsaHwdepCtrl11sendCommandEP10_snd_hwdepmPvm",
            "_ZN7android6yamaha5media13AlsaHwdepCtrl13notifyCommandEP10_snd_hwdepmPvm",
            "_ZN7android6yamaha5media13AlsaMixerCtrl4openEPKc",
            "_ZN7android6yamaha5media13AlsaMixerCtrl5closeEv",
            "_ZN7android6yamaha5media13AlsaMixerCtrl9setVolumeEPKciPKNS2_7_VOLUMEE",
            "_ZN7android6yamaha5media13AlsaMixerCtrl9setSwitchEPKciPKNS2_7_SWITCHE",
            "_ZN7android6yamaha5media13AlsaMixerCtrl9find_elemEPKc",
        )
        for (dir in listOf("system/lib", "vendor/lib", "system/vendor/lib")) {
            val lib = File(root, "$dir/libmediayamahaservice.so")
            if (!lib.isFile || isLink(lib)) continue
            // only when the library really has these wrappers: a build with another layout is left as it is
            val have = ElfPatch.symbols(lib, funcs)?.keys ?: continue
            if (have.size != funcs.size) { log("Yamaha: ${lib.name} lacks ${funcs.size - have.size} of the ${funcs.size} ALSA wrapper functions, left as is"); continue }
            backupOnce(lib, File(root, "system/.aemu-parked/${dir.replace('/', '#')}#${lib.name}"))
            lib.setWritable(true, true)
            val n = ElfPatch.returnZero(lib, funcs)
            if (n > 0) log("Yamaha: ${lib.name} codec access (ALSA hwdep/mixer) made a no-op, the service initialises without the chip ($n func.)")
        }
    }.onFailure { log("Yamaha: codec guard failed: ${it.message}") }

    /**
     * Added for AEmulator Plus, 2026-10-30. Samsung SC-02C IML74K (the one build, see [MediaserverCameraSizePatch]):
     * mediaserver allocates 0x58 bytes for CameraService, the firmware's libcameraservice.so builds a 0x60 byte object, the
     * constructor overruns the block and the heap header lands on RefBase::mRefs (SIGBUS in incStrong, mediaserver restarts
     * forever, no audio, no media.camera). One instruction of mediaserver is changed, and only when both it and
     * libcameraservice.so are byte for byte the known files. The stock mediaserver is kept in system/.aemu-parked.
     */
    private fun mediaserverCameraSize() = runCatching {
        val ms = File(root, "system/bin/mediaserver")
        val cam = File(root, "system/lib/libcameraservice.so")
        if (!ms.isFile || isLink(ms) || !cam.isFile || isLink(cam)) return@runCatching
        val d = ms.readBytes()
        if (MediaserverCameraSizePatch.apply(d, cam.readBytes()) == MediaserverCameraSizePatch.PATCHED) {
            backupOnce(ms, File(root, "system/.aemu-parked/system#bin#mediaserver"))
            ms.setWritable(true, true)
            ms.writeBytes(d)
            log("mediaserver: CameraService allocation raised from 0x58 to 0x60 bytes to match libcameraservice.so (heap overrun, SIGBUS at start)")
        }
    }.onFailure { log("mediaserver: CameraService size patch failed: ${it.message}") }

    /**
     * NVIDIA Tegra firmware (Google Jamboard, Shield, Nexus 9, ...): the vendor libjpeg depends on libnvtvmr.so, whose
     * constructor calls into libnvrm.so as soon as the library is loaded. libnvrm reads the Tegra chip id from sysfs/fuse
     * nodes a phone does not have ("NvRmPrivGetChipPlatform: Could not read platform information", "No matching chip
     * spec found for chip Id=685"), is left without a chip spec and dereferences it (SIGSEGV at 0x38 inside libnvrm).
     * The constructor runs in every process that loads libjpeg, so zygote, bootanimation and the 32-bit daemons
     * (mediaserver, cameraserver, app_process32; under qemu the guest fault is re-raised as a host SIGSEGV) all died
     * at start. The constructor only sets up the hardware video/JPEG path, which cannot work here anyway, so its
     * DT_INIT / DT_INIT_ARRAY are switched off; the stock file is kept in system/.aemu-parked as *.stock.
     */
    private fun disableTegraRmInit() = runCatching {
        var patched = 0
        for (dir in listOf("vendor/lib64", "vendor/lib", "system/vendor/lib64", "system/vendor/lib", "system/lib64", "system/lib")) {
            val f = File(root, "$dir/libnvtvmr.so")
            if (!f.isFile || File(f.parentFile, "libnvrm.so").let { !it.isFile && !isLink(it) }) continue
            val real = f.canonicalFile
            if (!real.path.startsWith(root.canonicalPath + "/")) continue
            val stock = File(root, "system/.aemu-parked/" + real.relativeTo(root.canonicalFile).path.replace('/', '#') + ".stock")
            if (!stock.exists()) { stock.parentFile?.mkdirs(); runCatching { real.copyTo(stock) } }
            if (ElfPatch.disableInit(real) == 1) { patched++; log("NVIDIA: ${real.relativeTo(root.canonicalFile).path}: constructor switched off (libnvrm has no Tegra chip here)") }
        }
    }.onFailure { log("NVIDIA: could not switch off the libnvtvmr constructor: ${it.message}") }

    /**
     * qemu names the input device "dhd-touch"; with no layout of that name the guest falls back to the firmware's
     * Generic.kl / qwerty.kl, where vendors map the codes differently (4.x Generic.kl: 102 = MOVE_HOME, 580 often
     * unmapped), so Home and Recents did nothing on many firmwares. A layout under the device's own name is looked up
     * first by every version from 2.3 on and gives the navigation bar the same codes everywhere.
     */
    private fun keyLayout() {
        if (LegacyFirmware.isPreRelease(img.release)) {
            // 0.9 EventHub names the layout after the input device ("dhd-touch") and only falls back to the image's own
            // qwerty.kl when that file is missing. Its parser knows no MENU (a flag there), SEARCH or VOLUME_MUTE and stops
            // at the first unknown label, so everything after it stays unmapped. Delete the file too: trees imported
            // by an earlier version already carry one.
            File(root, "system/usr/keylayout/dhd-touch.kl").delete()
            return
        }
        val f = File(root, "system/usr/keylayout/dhd-touch.kl")
        val vf = File(root, "vendor/usr/keylayout/dhd-touch.kl")
        val text = buildString {
            append("# AEmulator: navigation bar and hardware keys of the emulator\n")
            append("key ${InputService.KEY_HOME} HOME WAKE\n")
            append("key 172 HOME WAKE\n")
            append("key ${InputService.KEY_BACK} BACK WAKE_DROPPED\n")
            append("key ${InputService.KEY_MENU} MENU WAKE_DROPPED\n")
            append("key ${InputService.KEY_SEARCH} SEARCH WAKE_DROPPED\n")
            append("key ${InputService.KEY_POWER} POWER WAKE\n")
            append("key ${InputService.KEY_VOLUMEDOWN} VOLUME_DOWN WAKE\n")
            append("key ${InputService.KEY_VOLUMEUP} VOLUME_UP WAKE\n")
            // VOLUME_MUTE is unknown to the 2.3 layout parser ("expected keycode, got 'VOLUME_MUTE'"): it rejects the whole file,
            // so Home, Back, Menu, the D-pad and the Xperia Play gamepad keys were all dropped. Offered from 3.0 only.
            if (img.api >= 11) append("key 113 VOLUME_MUTE\n")
            append("key 212 CAMERA\n")
            append("key 103 DPAD_UP\nkey 108 DPAD_DOWN\nkey 105 DPAD_LEFT\nkey 106 DPAD_RIGHT\nkey 232 DPAD_CENTER\n")
            // Keypad input method (VM settings): digits, * #, Call and End of a feature phone. Labels known since 1.0.
            append("key 2 1\nkey 3 2\nkey 4 3\nkey 5 4\nkey 6 5\nkey 7 6\nkey 8 7\nkey 9 8\nkey 10 9\nkey 11 0\n")
            append("key ${VirtualKeys.STAR} STAR\nkey ${VirtualKeys.POUND} POUND\nkey ${VirtualKeys.SEND} CALL\nkey ${VirtualKeys.ENDCALL} ENDCALL\n")
            // APP_SWITCH exists from 3.0; older layouts reject unknown labels and drop the whole file
            if (img.api >= 11) {
                append("key ${InputService.KEY_APPSELECT} APP_SWITCH\n")
                append("key 254 APP_SWITCH\n")
                append("key 187 APP_SWITCH\n")
            }
            // Xperia Play input method (VM settings of an R800): the gamepad's scan codes. BUTTON_* labels exist from 2.3.
            if (VirtualInputPolicy.isXperiaPlayModel(img.model) && img.api >= XperiaPlayPad.MIN_API) append(XperiaPlayPad.keyLayout())
        }.let {
            // 5.0 dropped the WAKE flags from the layout syntax: an unknown flag makes the guest reject the whole file
            if (img.api >= 21) it.replace(" WAKE_DROPPED", "").replace(" WAKE", "") else it
        }
        val targets = listOf(
            f, vf,
            File(root, "system/usr/keylayout/Vendor_18d1_Product_0001.kl"),
            File(root, "system/usr/keylayout/AEmulator_Touchscreen.kl")
        )
        for (target in targets) {
            if (target == vf && !File(root, "vendor/usr/keylayout").isDirectory) continue
            if (runCatching { target.readText() }.getOrNull() != text) {
                runCatching { target.parentFile?.mkdirs(); target.writeText(text); target.setReadable(true, false) }
                    .onFailure { log("key layout (${target.name}): ${it.message}") }
            }
        }
        // In Generic.kl and qwerty.kl: ensure HOME, BACK, MENU, and APP_SWITCH are properly mapped
        for (dir in listOf(File(root, "system/usr/keylayout"), File(root, "vendor/usr/keylayout"))) {
            if (!dir.isDirectory) continue
            for (name in listOf("Generic.kl", "qwerty.kl")) {
                val kl = File(dir, name)
                if (kl.isFile) runCatching {
                    var s = kl.readText()
                    var changed = false
                    if (s.contains("key 102   MOVE_HOME")) {
                        s = s.replace("key 102   MOVE_HOME", "key 102   HOME")
                        changed = true
                    } else if (s.contains("key 102 MOVE_HOME")) {
                        s = s.replace("key 102 MOVE_HOME", "key 102 HOME")
                        changed = true
                    }
                    if (!s.contains("APP_SWITCH") && img.api >= 11) {
                        s += "\n# AEmulator navigation recents keys\nkey 580 APP_SWITCH\nkey 187 APP_SWITCH\nkey 254 APP_SWITCH\n"
                        changed = true
                    }
                    if (changed) kl.writeText(s)
                }
            }
        }
    }

    /**
     * Qualcomm builds: QTI permissions, DPM, the location stack, the RIL message tunnel and Dirac audio bind to modem,
     * DSP and data-path daemons that do not exist here; their apps crash in a loop and drag system_server with them.
     */
    private fun parkQcomServices() {
        val parked = File(root, "system/.aemu-parked")
        var n = 0
        // 4.x keeps apps as bare app/Name.apk (+ .odex) instead of app/Name/
        for (rel in QCOM_PARK.flatMap { if (it.endsWith(".xml")) listOf(it) else listOf(it, "$it.apk", "$it.odex") }) {
            val f = File(root, rel)
            if (!f.exists() && !isLink(f)) continue
            parked.mkdirs()
            val dst = File(parked, rel.replace('/', '#'))
            if (dst.exists()) ImageStore.wipe(dst)
            if (f.renameTo(dst)) n++
        }
        if (n > 0) log("Qualcomm: vendor services set aside: $n")
    }

    /** Native arm64 engine: its HALs and libraries are arm64 files from assets/engines/n64-<kernel> (each kernel has its own copy), named "a#b#c" for a/b/c. */
    /** the firmware's libgui checks queued buffers for the handle of Samsung's Exynos gralloc */
    /** some 64-bit HAL of this class is in place (the board's own ones are set aside after import) */
    private fun hasHal(cls: String) = listOf("system/lib64/hw", "vendor/lib64/hw", "system/vendor/lib64/hw")
        .any { d -> File(root, d).list()?.any { it.startsWith("$cls.") && it.endsWith(".so") } == true }

    private fun contains(f: File, text: String): Boolean = runCatching {
        f.isFile && String(f.readBytes(), Charsets.ISO_8859_1).contains(text)
    }.getOrDefault(false)

    fun restoreLegacyGpuGralloc() {
        if (engine != Engine.N64 || img.arch != GuestArch.ARM || img.api != 22) return
        for (lib in listOf("lib64", "lib")) {
            val module = File(root, "system/$lib/hw/gralloc.default.so")
            val original = File(root, "system/$lib/libgralloc_legacy_original.so")
            if (original.isFile && contains(module, "AEmulator gralloc (legacy GPU buffers)")) runCatching {
                val temporary = File.createTempFile("gralloc-", ".so", module.parentFile)
                try {
                    original.copyTo(temporary, overwrite = true)
                    temporary.setReadable(true, false)
                    temporary.setExecutable(true, false)
                    Os.rename(temporary.path, module.path)
                } finally {
                    temporary.delete()
                }
            }.onFailure { log("GPU buffer allocator restore failed: ${it.message}") }
        }
    }

    private fun exynosLibgui(lib: String): Boolean = runCatching {
        String(File(root, "system/$lib/libgui.so").readBytes(), Charsets.ISO_8859_1).contains("invalid gralloc handle (at %p)")
    }.getOrDefault(false)

    /**
     * Added for AEmulator Plus (2026-11-02): the phone's GPU for a 32-bit-only firmware translated by qemu-arm on the native
     * engine. Until now only the 64-bit side had the GPU bridge (libGLES_aemu.so in lib64, played by GlHost): a 32-bit-only
     * firmware has no lib64, so its programs drew with the 32-bit SwiftShader inside the translator (about a frame a second).
     * The armv7 build of the same bridge (engines/kk/libGLES_aemu.so, native/glbridge/build32.sh) goes next to the 32-bit
     * SwiftShader, which it keeps behind it for the compositor, GLES 1 and the contexts it does not take. It talks to the very
     * same host renderer through /dev/socket/aemu_gl. Without the GPU option, a kernel with no bridge or no 32-bit SwiftShader
     * the files are removed again (libEGL would otherwise find them by scanning).
     */
    private fun install32GpuBridge(haveSwiftShader: Boolean, pure32: Boolean) {
        // (Treble releases, 8.0+, only: 7.x libEGL on an emulated kernel loads the "emulation" name and nothing else, and the
        // way the 64-bit bridge gets in there is not carried over to the 32-bit side untested)
        val want = gpuOn && kernel.gpuBridge64 && kernel.treble && haveSwiftShader && assetSize(OPEN_GL) > 0
        val bridge = File(root, "${kernel.eglDir32}/libGLES_aemu.so")
        val emulation = File(root, "${kernel.emulationDir32}/libGLES_emulation.so")
        val emulationWanted = want && kernel.bridgeAsEmulation
        if (!want) {
            for (f in listOf(bridge, emulation)) {
                if (pure32 || contains(f, "aemu-gl")) {
                    if (isLink(f)) Os.remove(f.absolutePath) else if (f.isFile) f.delete()
                }
            }
            if (pure32 && gpuOn && kernel.gpuBridge64 && kernel.treble) log("GPU (32-bit firmware): no bridge installed (${if (haveSwiftShader) "bridge asset missing" else "no 32-bit SwiftShader or not the engine's gralloc"}), software rendering")
            return
        }
        runCatching {
            bridge.parentFile?.mkdirs()
            installAsset(OPEN_GL, bridge)
            if (emulationWanted) { emulation.parentFile?.mkdirs(); installAsset(OPEN_GL, emulation) }
            else if (isLink(emulation)) Os.remove(emulation.absolutePath) else if (emulation.isFile) emulation.delete()
            log("GPU: 32-bit bridge in ${bridge.parentFile?.relativeTo(root)?.path}")
        }.onFailure { log("GPU: 32-bit bridge failed to install: ${it.message}") }
    }

    private fun installHybrid32GpuBridge(files: Map<String, String>) {
        val graphicsDirs = listOf("vendor/lib/hw", "vendor/lib64/hw")
        val graphicsStack = graphicsDirs.flatMap { dir ->
            listOf("$dir/gralloc.default.so", "$dir/android.hardware.graphics.mapper@2.0-impl.so")
        } + listOf(
            "vendor/bin/hw/android.hardware.graphics.allocator@2.0-service",
            "vendor/lib64/hw/android.hardware.graphics.allocator@2.0-impl.so",
        )
        val compatible = gpuOn && has32BitSide(root) &&
            File(root, "${kernel.eglDir}/libGLES_aemu.so").isFile &&
            File(root, "${kernel.eglDir32}/libEGL_swiftshader.so").isFile &&
            graphicsStack.all { path ->
                val installed = File(root, path)
                val asset = files[path.replace('/', '#')]
                asset != null && installed.isFile && sameContent(asset, installed)
            } && graphicsDirs.all { dir ->
                contains(File(root, "$dir/gralloc.default.so"), "/dev/socket/aemu_gl") &&
                    File(root, dir).listFiles().orEmpty().none {
                        it.isFile && ((it.name.startsWith("gralloc.") && it.name != "gralloc.default.so") ||
                            (it.name.startsWith("android.hardware.graphics.mapper@") &&
                                it.name != "android.hardware.graphics.mapper@2.0-impl.so"))
                    }
            } && File(root, "vendor/bin/hw").listFiles().orEmpty().none {
                it.isFile && it.name.startsWith("android.hardware.graphics.allocator") &&
                    it.name != "android.hardware.graphics.allocator@2.0-service"
            }
        install32GpuBridge(compatible, pure32 = false)
    }

    private fun installNative64() {
        // engines/n64-<kernel>: AOSP's own SurfaceFlinger for that release. The vendors' ones (MIUI's blur, Qualcomm's
        // ExSurfaceFlinger) need the GPU's GLES 2 and show no windows on the software renderer. For a Treble release
        // (8.0+) it is the vendor side: the graphics and keymaster HAL services over the plain framebuffer, and the
        // manifest that lists exactly them (a HAL that is listed but not running is waited for without end).
        // engines/n64-gl: SwiftShader, the same for every release.
        var copied = 0
        // Added for AEmulator Plus (2026-11-04): an x86 / x86-64 firmware. Its programs run in libqemu_i386.so / libqemu_x86_64.so.
        // Every ELF file of the engine's layers is arm (or arm64) code the translated programs cannot load (libEGL: "unexpected
        // e_machine"), and the rest of the layers (init scripts, the HAL manifest, codec and audio policy files) only describes
        // those engine services: a HAL that is declared but not running is waited for without end. A firmware of another
        // architecture therefore gets nothing from the layers and keeps its own libraries, graphics and HAL services. (The engine's
        // dex jars - aemu-stubs.jar and the like - are machine independent and are installed separately.)
        val foreign = img.arch.foreign
        var skippedElf = 0
        // the GPU bridge for 32-bit programs (native/glroute): libEGL takes it before the software renderer, and it
        // sends the toolkit's drawing on to that renderer; without the GPU option it is not there at all
        kernel.gpuBridge32?.let { name ->
            val on = !foreign && gpuOn && File(root, "system/bin/app_process32").isFile
            for ((asset, to) in listOf((if (kernel.gpuBridge32Open) "libGLES_aemu.so" else "libGLES_route.so") to name, "libGLES_split.so" to "libGLES_split.so", "libGLES.so" to "libGLES_bridge.so")) {
                val f = File(root, "system/lib/egl/$to")
                if (on) runCatching {
                    val len = eaSize("engines/kk/$asset")
                    if (isLink(f) || !f.isFile || f.length() != len) {
                        f.delete()
                        eaOpen("engines/kk/$asset").use { i -> f.outputStream().use { o -> i.copyTo(o) } }
                        f.setReadable(true, false); f.setExecutable(true, false); copied++
                    }
                } else if (to != name || !isLink(f)) f.delete()
            }
        }
        // 10+ over the 8.1 vendor side: the codec service there is 8.1's, and its minijail takes one @include in a
        // policy; the system image's policy has a second one (code coverage, empty in a release build), and the
        // service gives up on it. That line goes.
        // Modified for AEmulator Plus, 2026-10-28: not only system/etc's mediacodec.policy. From 10 on the policies of the
        // media services live in the apexes too (com.android.media: mediaextractor.policy, com.android.media.swcodec:
        // mediaswcodec.policy), and each has the same second @include: mediaextractor and media.swcodec died with
        // "failed to compile seccomp filter BPF program" (code 139) on every boot, which took sysui down with them
        // (media.extractor never registered: setDataSource failed). Every .policy file in those directories is covered.
        if (kernel.oneIncludePolicy) {
            val policyDirs = listOf(File(root, "system/etc/seccomp_policy")) +
                File(root, "apex").listFiles().orEmpty().filter { it.isDirectory }.map { File(it, "etc/seccomp_policy") }
            for (d in policyDirs) d.listFiles { f -> f.isFile && f.name.endsWith(".policy") }.orEmpty().forEach { f ->
                runCatching {
                    val lines = f.readLines()
                    // (11 also names a constant that minijail's table of 8.1 does not have)
                    val kept = lines.filterNot { it.startsWith("@include") && "code_coverage" in it }.map { it.replace("MREMAP_MAYMOVE", "1") }
                    if (kept != lines) f.writeText(kept.joinToString("\n", postfix = "\n"))
                }
            }
        }
        // A system image with no vendor side of its own (a GSI): libselinux of 8.x opens the platform's and the
        // vendor's context files together once the platform's one is there, and hwservicemanager aborts without
        // the second. The vendor adds no rules here.
        if (kernel.treble) for (n in listOf("hwservice", "file", "property", "seapp", "service")) {
            val vendor = File(root, "vendor/etc/selinux/nonplat_${n}_contexts")
            if (File(root, "system/etc/selinux/plat_${n}_contexts").isFile && !vendor.exists() &&
                !File(root, "vendor/etc/selinux/vendor_${n}_contexts").exists()) runCatching {
                vendor.parentFile?.mkdirs()
                vendor.writeText("")
                vendor.setReadable(true, false)
            }
        }
        // (a firmware with its own vendor side: vendor/build.prop is its file, the engine ships none)
        val ownVendor = kernel.treble && File(root, "vendor/build.prop").isFile
        val layers = ArrayList<String>(kernel.assets)
        if (ownVendor || kernel.treble && kernel.ownVendorUnderGsi) layers += kernel.ownVendorAssets
        if (kernel.treble && !ownVendor) layers += kernel.gsiAssets
        // Added for AEmulator Plus (2026-11-15): a build of Android 16 whose libui serves no HIDL mapper (the aconfig flag
        // com.android.graphics.libui.flags.require_gralloc4_or_newer is on in it, Android 17's libui is the same and has the engine's
        // gralloc5 in its base layer): SurfaceFlinger asks for mapper 4.x, finds none ("Gralloc4: mapper 4.x is not supported") and
        // aborts with "gralloc-mapper is missing", exit code 134, before it draws a frame. The engine's AIDL allocator and stable-C
        // mapper (the files of n64-37, which are the same binaries) go in for such a build only. Nothing here guesses which: the
        // marker is left by GuestVm.needsGralloc5 after it has seen that very abort in SurfaceFlinger's log, and the VM starts again.
        if (!foreign && kernel != Kernel64.A17 && !isPure32Tree(root) && File(root, "system/.aemu-parked/gralloc5").isFile &&
            runCatching { EngineAssets.layerNames(ctx, kernel.gralloc5Assets) }.getOrNull().orEmpty().isNotEmpty()) {
            layers += kernel.gralloc5Assets
            log("gralloc5: SurfaceFlinger aborted for want of a graphics mapper 4/5 on an earlier start, the engine's gralloc5 (IAllocator/default, mapper.aemu.so) goes in")
        }
        val files = LinkedHashMap<String, String>()         // file name to the asset it comes from: later layers win
        // A layer may be split into arm32/ and arm64/ (see EngineAssets): the files of both go in, and where both have
        // the same path the one for the firmware's architecture is taken (a 32-bit-only firmware: arm32, any other: arm64)
        fun is64BitElf(asset: String): Boolean = runCatching {
            eaOpen(asset).use { i ->
                val h = ByteArray(5)
                i.read(h) == 5 && h[0] == 0x7f.toByte() && h[1] == 'E'.code.toByte() && h[2] == 'L'.code.toByte() && h[3] == 'F'.code.toByte() && h[4] == 2.toByte()
            }
        }.getOrDefault(false)
        val guest64 = !isPure32Tree(root)
        // Modified for AEmulator Plus (2026-10-25): on a 32-bit-only firmware a later layer's 64-bit file (the "-own"
        // layer ships the arm64 keymaster@3.0 service under the very name of the arm32 one of the kernel's layer) must
        // not replace the 32-bit file already chosen for that name: the 64-bit one is skipped when the files go in, so
        // the service was never installed ("/vendor/bin/hw/android.hardware.keymaster@3.0-service (MISSING)", its
        // manifest entry dropped, keystore2 panics "Cannot connect to Keymint", system_server dies).
        for (dir in layers) for ((n, asset) in runCatching { EngineAssets.layerFiles(ctx, dir, guest64) }.getOrNull().orEmpty()) {
            val had = files[n]
            if (!guest64 && had != null && is64BitElf(asset) && !is64BitElf(had)) continue
            files[n] = asset
        }
        if (guest64 && !foreign && (kernel == Kernel64.A5_1 || kernel == Kernel64.A7_0)) {
            val gpuBridge = "system#lib64#egl#libGLES_aemu.so"
            val gpuAsset = "engines/n64-23/$gpuBridge"
            val emulationDriver = File(root, "${kernel.eglDir}/libGLES_emulation.so")

            if (EngineAssets.exists(ctx, gpuAsset)) {
                files.putIfAbsent(gpuBridge, gpuAsset)
                if (kernel == Kernel64.A7_0 && emulationDriver.isFile && sameContent(gpuAsset, emulationDriver)) {
                    emulationDriver.delete()
                }
            }
        }
        // Added for AEmulator Plus (2026-11-01). A layer with an arm32/ directory but no arm64/ one (engines/n64-34: the plain
        // files are the 64-bit programs) hands a 64-bit guest the arm32 file of the same name, because EngineAssets.layerFiles
        // applies the other architecture's directory over the plain files. For the sensors service that is the 32-bit HAL
        // host: it dlopen()s android.hardware.sensors@1.0.so, which a 64-bit tree has only as the engine's 64-bit copy in
        // vendor/lib64/aemu-vndk ("aemu-sensors-host: dlopen android.hardware.sensors@1.0.so: library not found", "required
        // HAL 0 failed, giving up", exit code 1, restarted 12 times, system_server then waits for ISensors/default). On a
        // 64-bit guest the plain 64-bit service is the one that runs (AEMU64_LIBPATH = aemu-vndk, see GuestVm.startService).
        // (only this service: the 32-bit audio host of that layer does work here)
        if (guest64) {
            val sensors = "vendor#bin#hw#android.hardware.sensors@1.0-service"
            val had = files[sensors]
            if (had != null && !is64BitElf(had)) {
                layers.asReversed().map { "${it.trimEnd('/')}/$sensors" }.firstOrNull { EngineAssets.exists(ctx, it) && is64BitElf(it) }
                    ?.let { files[sensors] = it; log("sensors: the 64-bit service is installed (the layer's arm32 host cannot find its interface library on a 64-bit tree)") }
            }
        }
        // (a firmware of another architecture gets none of the layers' files, see above: nothing below may set the firmware's own
        // HAL manifests or services aside on the strength of an engine file that is not going in)
        if (foreign) { skippedElf = files.size; files.clear() }
        // Added for AEmulator Plus (2026-11-04): the engine's own x86-64 builds (native/x86_64, built with zig; assets/engines/common-x86_64, n64-<api>/x86_64).
        // An x86-64 firmware that has no hwcomposer HAL of its own (an emulator-style image: composer@2.x falls back to the
        // framebuffer adapter, whose function table is that of Android 9 and lacks GET_DISPLAY_CAPABILITIES, so the HAL logs
        // "failed to get hwcomposer2 function 54" and exits with code 1, and SurfaceFlinger then has no composer) gets the
        // engine's HWC2 module, which answers every descriptor of HWC2 2.4 and puts the frame into /dev/graphics/fb0.
        // (Only translated-architecture builds of files the firmware does not have are installed; the engine's arm files stay out.)
        if (foreign && img.arch == GuestArch.X86_64) {
            val ownHwc = listOf("vendor/lib64/hw", "system/lib64/hw", "system/vendor/lib64/hw").any { dir ->
                File(root, dir).listFiles()?.any { it.name.startsWith("hwcomposer.") && it.name.endsWith(".so") && !isEngineX86Hwc(it) } == true
            }
            val gralloc2 = x86Gralloc2Wanted()
            if (!gralloc2) restoreFirmwareGralloc()
            val audio = x86AudioWanted()
            val composer = x86ComposerWanted()
            val health = x86HealthWanted()
            val keymasterAnswerer = x86KeymasterAnswererWanted()
            ensureDeviceManifest()
            for ((n, asset) in EngineAssets.x86_64Files(ctx, kernel.tag, img.api)) {
                if (n == "vendor#lib64#hw#hwcomposer.default.so" && ownHwc) { log("x86_64: the firmware's own hwcomposer HAL is kept"); continue }
                // the allocator@2.0 / mapper@2.0 stack (native/x86_64/gralloc2) is for the firmware that has no allocator of its
                // own that can run here (x86Gralloc2Wanted); one whose own allocator@2.0 stack works keeps it
                // the audio HAL stack (native/x86_64/audio) is for a firmware that has no audio HAL of its own (x86AudioWanted)
                if (n in X86_AUDIO_FILES && !audio) continue
                // the composer@2.1 stack (native/x86_64/composer) is for a firmware that has no composer HAL of its own (x86ComposerWanted)
                if (n in X86_COMPOSER_FILES && !composer) continue
                // the stand-in health@2.0 service (native/x86_64/health) is for a firmware that has no health HAL of its own (x86HealthWanted)
                if (n in X86_HEALTH_FILES && !health) continue
                // the answerer for the emulator-style keymaster client (native/x86_64/keymaster) is for a vsoc_kiwi_ firmware only (x86KeymasterAnswererWanted)
                if (n in X86_KEYMASTER_ANSWERER_FILES && !keymasterAnswerer) continue
                if (n in X86_GRALLOC2_FILES) {
                    if (!gralloc2) continue
                    File(root, n.replace('#', '/')).takeIf { it.isFile && !isEngineX86Gralloc2(n, it) }
                        ?.let { backupOnce(it, File(root, "system/.aemu-gralloc2-orig/$n")) }
                }
                files[n] = asset
            }
            if (files.isNotEmpty()) log("x86_64: engine files installed: ${files.keys.joinToString { it.substringAfterLast('#') }}")
        }
        // Added for AEmulator Plus (2026-11-14): the feature list of the guest device. It is a text file, not machine code, so it
        // is the one file of the engine's arm set that a firmware of another architecture needs too: a generic / emulator-style
        // system image (Android 9+) carries no handheld_core_hardware.xml (the vendor side gives it, and the emulator image's vendor
        // partition has no etc/permissions at all). Without android.software.app_widgets system_server starts no AppWidgetService,
        // "No service published for: appwidget", Context.getSystemService(APPWIDGET_SERVICE) is null and the launcher dies in
        // QsbContainerView.getSearchWidgetProviderInfo (NullPointerException in AppWidgetManager.getInstalledProvidersForPackage),
        // so Launcher3QuickStep and its TouchInteractionService crash in a loop. A firmware that declares the feature itself keeps its own list.
        if (foreign) {
            val featureXml = "vendor#etc#permissions#handheld_core_hardware.xml"
            val featureAsset = "engines/n64-${kernel.tag}/$featureXml"
            val declared = listOf("vendor", "system/vendor", "odm", "system/odm", "system", "system/product", "system/system_ext", "product", "system_ext")
                .any { base ->
                    File(root, "$base/etc/permissions").listFiles()?.any { f ->
                        f.isFile && f.name.endsWith(".xml") && f.name != "aemu-absent.xml" &&
                            runCatching { f.length() < 65536 && f.readText().contains("android.software.app_widgets") }.getOrDefault(false)
                    } == true
                }
            if (!declared && EngineAssets.exists(ctx, featureAsset)) {
                files[featureXml] = featureAsset
                log("${img.arch.id} firmware: no device feature list in the tree (android.software.app_widgets is not declared), the engine's handheld_core_hardware.xml is installed")
            }
        }
        // ...and what such a firmware keeps its own of comes back from where an earlier start put it aside
        if (ownVendor) for (n in kernel.firmwareOwn) {
            val parked = File(root, "system/.aemu-parked/$n")
            val own = File(root, n.replace('#', '/'))
            if (parked.isFile) { own.delete(); if (parked.renameTo(own)) log("${own.name}: the firmware's own file is back") }
            if (own.isFile) files.remove(n)
        }
        if (ownVendor) for (n in kernel.firmwareAside) {
            val own = File(root, n.replace('#', '/'))
            val parked = File(root, "system/.aemu-parked/$n")
            if (own.isFile && !parked.exists()) { parked.parentFile?.mkdirs(); if (own.renameTo(parked)) log("${own.name}: the firmware's own file is set aside") }
        }
        // A firmware with no 64-bit side keeps ITS OWN HAL manifests. The engine's manifest and the setting aside of the
        // fragments exist so that the engine's HAL services (all 64-bit, none of which is installed on such a firmware)
        // take the place of the board's. Here the board's services are the ones that run, and the service manager refuses
        // to register an AIDL service that no manifest declares (addService fails with EX_ILLEGAL_ARGUMENT, "status=-3":
        // boot, drm, gatekeeper, cas, camera provider, memtrack, usb... all abort), and SurfaceFlinger finds no declared
        // graphics mapper/allocator ("Failed to load matching allocator for mapper version 2").
        val keepFirmwareVintf = ownVendor && isPure32Tree(root)
        if (keepFirmwareVintf) {
            for (parked in File(root, "system/.aemu-parked").listFiles().orEmpty()) {
                if (!parked.isFile) continue
                val rel = parked.name.replace('#', '/')
                val vintf = rel == "vendor/etc/vintf/manifest.xml" || rel.startsWith("vendor/etc/vintf/manifest/") ||
                    rel.startsWith("odm/etc/vintf/manifest/")
                if (!vintf) continue
                val own = File(root, rel)
                if (rel == "vendor/etc/vintf/manifest.xml") own.delete() else if (own.exists()) continue
                own.parentFile?.mkdirs()
                if (parked.renameTo(own)) { own.setReadable(true, false); log("${own.name}: the firmware's own HAL manifest is back (32-bit firmware)") }
            }
            files.remove("vendor#etc#vintf#manifest.xml")
        }
        if (ownVendor && !keepFirmwareVintf && kernel.manifestFragmentsAside && "vendor#etc#vintf#manifest.xml" in files) {
            for (f in File(root, "vendor/etc/vintf/manifest").listFiles().orEmpty()) {
                val parked = File(root, "system/.aemu-parked/vendor#etc#vintf#manifest#${f.name}")
                if (kernel.manifestFragmentsKept.any { it in f.name } || keepRealNpuFragment(f.name)) continue
                if (f.isFile && !parked.exists()) { parked.parentFile?.mkdirs(); if (f.renameTo(parked)) log("${f.name}: the firmware's own file is set aside") }
            }
        }
        // the odm partition adds fragments of its own for the board's HALs, none of which run here; a declared HAL
        // that never registers is waited for, and one unreadable fragment voids the whole device manifest (ColorOS
        // links network_manifest.xml into /proc/oplusManifest, which only its kernel has)
        if (ownVendor && !keepFirmwareVintf && kernel.odmManifestFragmentsAside && "vendor#etc#vintf#manifest.xml" in files) {
            for (f in File(root, "odm/etc/vintf/manifest").listFiles().orEmpty()) {
                val parked = File(root, "system/.aemu-parked/odm#etc#vintf#manifest#${f.name}")
                val link = java.nio.file.Files.isSymbolicLink(f.toPath())
                if ((f.isFile || link) && !parked.exists()) { parked.parentFile?.mkdirs(); if (f.renameTo(parked)) log("odm ${f.name}: the firmware's own file is set aside") }
            }
        }
        // (a fragment this kernel keeps, set aside by an earlier build of the app, goes back)
        if (ownVendor) for (parked in File(root, "system/.aemu-parked").listFiles().orEmpty()) {
            val name = parked.name.removePrefix("vendor#etc#vintf#manifest#")
            if (name != parked.name && (kernel.manifestFragmentsKept.any { it in name } || keepRealNpuFragment(name))) {
                val own = File(root, "vendor/etc/vintf/manifest/$name")
                if (!own.exists() && parked.renameTo(own)) log("$name: the firmware's own file is back")
            }
        }
        // a file this kernel no longer ships (the kernels part ways: 7.x keeps the firmware's own SurfaceFlinger)
        // goes back from where it was kept aside
        val shipped = files.keys
        val anyKernel = Kernel64.entries.flatMap { k -> listOf("engines/n64-${k.tag}", k.ownVendorAssets).flatMap { runCatching { EngineAssets.layerNames(ctx, it) }.getOrNull().orEmpty() } }.toSet()
        for (parked in File(root, "system/.aemu-parked").listFiles().orEmpty()) {
            if (!parked.isFile || parked.name !in anyKernel || parked.name in shipped) continue
            val dst = File(root, parked.name.replace('#', '/'))
            dst.delete()
            if (parked.renameTo(dst)) log("${dst.name}: the firmware's own file is back")
        }
        // Samsung's libgui (see the gralloc rule below) is not the library AOSP's SurfaceFlinger was built against:
        // the consumer side of the buffer queue is laid out differently and the first queued frame crashes in it.
        // Such firmware keeps its own SurfaceFlinger.
        // (or one that crashed on the engine's build at the first frame: GuestVm.useFirmwareSurfaceFlinger leaves a marker)
        val ownSf = (kernel.exynosHandles && exynosLibgui("lib64")) || File(root, "system/.aemu-parked/firmware-sf").isFile
        // The sound trigger service of the engine only hosts the firmware's own implementation; where there is none (a
        // generic system image) it exits at once, and its manifest entry makes system_server wait for it forever.
        val soundTriggerImpl = File(root, "vendor/lib64/hw").list().orEmpty().any { it.startsWith("android.hardware.soundtrigger@") && it.endsWith("-impl.so") }
        // A firmware with no 64-bit side (Wear OS 9, armeabi-v7a only): the engine's 64-bit programs and libraries have no
        // 64-bit linker namespace or system libraries to run against, and a 64-bit file laid over a 32-bit program of
        // the firmware (SurfaceFlinger, a HAL service) would replace something that works with something that cannot
        // start. Only the engine's 32-bit files (and the ones that are no ELF: jars, manifests, policies) go in.
        val pure32 = isPure32Tree(root)
        if (pure32) log("32-bit firmware: the engine's 64-bit files are not installed")
        // ...so its own 32-bit graphics HAL impls, which the import set aside on the assumption that the engine's arm64
        // ones take over, have to be back: without them the allocator and composer services find no passthrough
        // implementation and SurfaceFlinger aborts ("EGLContext creation failed")
        if (pure32) for (parked in File(root, "system/.aemu-parked").listFiles().orEmpty()) {
            val rel = parked.name.replace('#', '/')
            val dir = rel.substringBeforeLast('/')
            val base = rel.substringAfterLast('/')
            val plainModule = dir in setOf("system/lib/hw", "vendor/lib/hw", "system/vendor/lib/hw") &&
                (base.startsWith("memtrack.") || base.startsWith("bootctrl.")) && base.endsWith(".so")
            if (!parked.isFile || !plainModule && (dir !in setOf("vendor/lib/hw", "system/vendor/lib/hw") || !(isGraphicsHidlImpl(base) || isHidlImpl(base)))) continue
            // (what the kernel sets aside on purpose, Qualcomm's secure-world impls, stays aside)
            if (parked.name in kernel.firmwareAside) continue
            val own = File(root, rel)
            if (own.exists()) continue
            own.parentFile?.mkdirs()
            if (parked.renameTo(own)) { own.setReadable(true, false); log("${own.name}: the firmware's own 32-bit file is back") }
        }
        // Modified for AEmulator Plus (2026-10-25): libhardware looks a module up by ro.hardware.<id>, ro.hardware,
        // ro.product.board, ro.board.platform and ro.arch, and only then by "default". The firmware's own memtrack
        // module is named after its chip (memtrack.msm8937.so) and the properties the guest has do not have to name
        // that chip, so "hw_get_module memtrack failed: -2" (ENOENT: no file under any of the names tried) killed the
        // memtrack HAL on every start although the file was back in place. A module is selected by the id it carries,
        // not by its file name, so the same file under the "default" name is found whatever the properties say.
        if (pure32) ensureDefaultHwModule("memtrack")
        // The 32-bit installd of such a firmware gets ENOSYS from the phone's kernel for every extended-attribute call and
        // gives up on every app's data directory (installd: "Failed before getfilecon ... Function not implemented"),
        // so SettingsProvider has no database and system_server dies. A preloaded library answers those calls.
        // Modified for AEmulator Plus (2026-11-01): also for a tree with a 64-bit side and a 32-bit one (One UI 9: the
        // zygote_secondary / webview_zygote of the 32-bit side died on getfilecon, libqemu_arm.so has no xattr support).
        // GuestRunner preloads it into 32-bit ELF programs only.
        // (the native engine too: its 32-bit programs run under libqemu_arm.so, which answers every xattr call with ENOSYS)
        if (!foreign && (pure32 || has32BitSide(root))) {
            val asset = "engines/common/libaemuxattr.so"
            // /system/lib for programs under /system, /vendor/lib for programs under /vendor: the vendor linker namespace
            // (permitted_paths=/odm:/vendor) refuses a library from /system/lib
            runCatching {
                val size = eaSize(asset)
                for (guestPath in listOf(GuestPreload.XATTR, GuestPreload.XATTR_VENDOR)) {
                    val dst = File(root, guestPath.removePrefix("/"))
                    if (dst.isFile && dst.length() == size && sameContent(asset, dst)) continue
                    dst.parentFile?.mkdirs()
                    if (isLink(dst)) Os.remove(dst.absolutePath)
                    eaOpen(asset).use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
                    dst.setReadable(true, false); dst.setExecutable(true, false)
                    log("xattr: libaemuxattr.so installed at $guestPath (the kernel refuses extended attributes)")
                }
            }.onFailure { log("xattr: libaemuxattr.so missing from the engine set: ${it.message}") }
        }
        for ((n, asset) in files) {
            if (pure32 && is64BitElf(asset)) continue
            // A 32-bit firmware that ships its own allocator / keymaster service (the vendor partition was read) keeps it:
            // it is built for exactly this firmware's libraries and passthrough impls, the engine's host only stands in
            // where the tree has none. An engine copy put there by an earlier start is replaced by the firmware's file
            // again (kept in system/.aemu-parked).
            // The audio service is kept the same way when the firmware has the audio impl: the engine's 32-bit audio host
            // dlopen()s the impl by its bare name, which the vendor linker namespace only finds directly in /vendor/lib, while
            // a board's impl sits in /vendor/lib/hw (the stock service loads it by that full path, as it does for boot,
            // memtrack, light, power...). "dlopen android.hardware.audio@2.0-impl.so: library not found", the host exits
            // with code 1 and audioserver waits for IDevicesFactory for ever.
            val ownAudio = n == "vendor#bin#hw#android.hardware.audio@2.0-service" &&
                File(root, "vendor/lib/hw/android.hardware.audio@2.0-impl.so").isFile
            if (pure32 && (ownAudio || n == "vendor#bin#hw#android.hardware.graphics.allocator@2.0-service" || n == "vendor#bin#hw#android.hardware.keymaster@3.0-service")) {
                val own = File(root, n.replace('#', '/'))
                val parked = File(root, "system/.aemu-parked/$n")
                if (parked.isFile) {
                    own.delete()
                    if (parked.renameTo(own)) { own.setReadable(true, false); own.setExecutable(true, false); log("${own.name}: the firmware's own service is back (32-bit firmware)") }
                    continue
                }
                if (own.isFile) { log("${own.name}: the firmware's own service is kept (32-bit firmware)"); continue }
            }
            if (!soundTriggerImpl && "aemu-soundtrigger" in n) { File(root, n.replace('#', '/')).delete(); continue }
            // Added for AEmulator Plus (2026-12-05): the stand-in for android.hardware.npu.IScheduling (native/npuhal) is only for a
            // firmware whose system_server has NpuManagerService (the com.android.npumanager module, Android 17 Pixels)
            if ("aemu-npu" in n && (!hasNpuManager() || realNpuService())) { File(root, n.replace('#', '/')).delete(); continue }
            // Modified for AEmulator Plus (2026-11-19): the other way round for the AIDL stand-in (android.hardware.soundtrigger3 V4,
            // a service that answers "not supported" to everything). A firmware with no HIDL sound trigger implementation (ColorOS 16 on
            // Qualcomm: only the soundtrigger3 AIDL HAL, whose declaration is dropped because it needs the DSP) left system_server's
            // SoundTriggerMiddlewareService looking up ISoundTriggerHw@2.0 on the main thread ~100000 times until the watchdog killed it
            // after 65 s. The stand-in is declared and served instead. Where the firmware does have the HIDL implementation the engine's
            // HIDL host above is what serves it and the stand-in stays out (its service, rc and manifest go; the libraries are inert).
            if (soundTriggerImpl && "android.hardware.soundtrigger3-service.stub" in n) { File(root, n.replace('#', '/')).delete(); continue }
            if (ownSf && (n == "system#bin#surfaceflinger" || n == "system#lib64#libsurfaceflinger.so")) {
                val parked = File(root, "system/.aemu-parked/$n")
                val own = File(root, n.replace('#', '/'))
                if (parked.isFile) { own.delete(); if (parked.renameTo(own)) log("${own.name}: the firmware's own file is back") }
                continue
            }
            // (the 32-bit driver goes next to the 64-bit one: a Treble firmware's libEGL loads drivers in the vendor
            // namespace of the linker, which does not reach /system/lib/egl - "couldn't find an OpenGL ES
            // implementation" in every 32-bit app of MIUI 10)
            val eglDir32 = kernel.eglDir.replace("/lib64/", "/lib/")
            val dst = File(root, n.replace('#', '/').let {
                when {
                    it.startsWith("system/lib64/egl/") -> kernel.eglDir + it.removePrefix("system/lib64/egl")
                    it.startsWith("system/lib/egl/") -> eglDir32 + it.removePrefix("system/lib/egl")
                    else -> it
                }
            })
            val size = runCatching { eaSize(asset) }.getOrDefault(-1L)
            if (dst.isFile && size >= 0 && dst.length() == size && sameContent(asset, dst)) continue
            runCatching {
                dst.parentFile?.mkdirs()
                if (isLink(dst)) Os.remove(dst.absolutePath)
                else if (dst.isFile) {          // the firmware's own file is kept aside
                    val parked = File(root, "system/.aemu-parked/$n")
                    parked.parentFile?.mkdirs()
                    if (!parked.exists()) dst.renameTo(parked)
                }
                eaOpen(asset).use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
                dst.setReadable(true, false); dst.setExecutable(true, false)
                copied++
            }.onFailure { log("$n: ${it.message}") }
        }
        // (the bridge reads the engine's note out of every window buffer's handle: only where the 32-bit gralloc in place is the
        // engine's own, whose handle layout it knows - a firmware's vendor gralloc would be read through the wrong offsets)
        val engineGralloc32 = listOf("vendor#lib#hw#gralloc.default.so", "system#lib#hw#gralloc.default.so").any { n ->
            val a = files[n]; val f = File(root, n.replace('#', '/'))
            a != null && f.isFile && runCatching { sameContent(a, f) }.getOrDefault(false)
        }
        if (foreign) log("${img.arch.id} firmware: the engine's $skippedElf arm/arm64 files and HAL declarations are not installed; the firmware's own ${img.arch.id} side is used")
        if (pure32 && !foreign) install32GpuBridge(
            (files.containsKey("system#lib#egl#libEGL_swiftshader.so") || File(root, "${kernel.eglDir32}/libEGL_swiftshader.so").isFile) && engineGralloc32,
            pure32 = true
        )
        // SwiftShader's libEGL finds its GLES libraries by their own names, so the name this release's libEGL asks
        // for is a link to them
        if (kernel.eglName != "swiftshader") listOf(kernel.eglDir, "system/lib/egl").flatMap { File(root, it).listFiles().orEmpty().toList() }.filter { it.name.endsWith("_swiftshader.so") }.forEach { f ->
            val link = File(f.parentFile, f.name.replace("_swiftshader.so", "_${kernel.eglName}.so"))
            if (!isLink(link)) { link.delete(); runCatching { Os.symlink(f.name, link.path) } }
        }
        // 7.x libEGL tries ONE library carrying all three APIs (libGLES_<tag>.so, tag "emulation" when qemu.gles is 1)
        // before the separate libEGL_/libGLESv1_CM_/libGLESv2_ ones. A 32-bit firmware's SurfaceFlinger runs on the
        // engine's 32-bit SwiftShader (the separate libraries linked above): a single-file libGLES_<tag>.so left in
        // system/lib/egl (the firmware's own, or the GPU shim of an earlier run on another engine) is loaded instead,
        // has no GLES 2 window config and SurfaceFlinger aborts with "no suitable EGLConfig found, giving up".
        if (kernel.eglName != "swiftshader" && File(root, "system/lib/egl/libGLESv2_swiftshader.so").isFile) {
            val single = File(root, "system/lib/egl/libGLES_${kernel.eglName}.so")
            if (single.isFile || isLink(single)) {
                val parked = File(root, "system/.aemu-parked/system#lib#egl#${single.name}")
                parked.parentFile?.mkdirs()
                if (isLink(single)) Os.remove(single.absolutePath)
                else { parked.delete(); if (!single.renameTo(parked)) single.delete() }
                log("${single.name}: set aside, the engine's 32-bit SwiftShader takes its place")
                copied++
            }
        }
        // 8.0's 32-bit libEGL looks for the "emulation" driver in system/lib/egl only, where the engine's 32-bit
        // SwiftShader is not (it goes with the other EGL drivers to vendor/lib/egl): links there, under SwiftShader's
        // own names too, by which its libEGL opens its GLES libraries
        // (a firmware with no 64-bit side needs the links under SwiftShader's own names on any release: its libEGL opens
        // libGLESv2_swiftshader.so and libGLESv1_CM_swiftshader.so by the fixed directory /system/lib/egl, and with
        // nothing there it has no GLES library of its own: eglCreateContext returns no context and SurfaceFlinger aborts
        // with "EGLContext creation failed")
        if (kernel.emulationDir != null || pure32) File(root, "vendor/lib/egl").listFiles().orEmpty().filter { it.name.endsWith("_swiftshader.so") }.forEach { f ->
            for (n in listOfNotNull(f.name, f.name.replace("_swiftshader.so", "_emulation.so").takeIf { kernel.emulationDir != null })) {
                val link = File(root, "system/lib/egl/$n")
                link.parentFile?.mkdirs()
                if (!isLink(link)) { link.delete(); runCatching { Os.symlink("../../../vendor/lib/egl/${f.name}", link.path) } }
            }
        }
        // 8.0's libEGL loads the "emulation" driver (the GPU bridge) from system/lib64/egl through the sphal namespace
        // (android_load_sphal_library), which a Treble firmware's ld.config.txt restricts to /vendor: dlopen fails
        // ("is not accessible for the namespace sphal"), no driver is found and SurfaceFlinger aborts ("couldn't find
        // an OpenGL ES implementation"). The folder is added to the namespace's permitted paths.
        if (kernel.emulationDir != null) File(root, "system/etc").listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith("ld.config") && it.name.endsWith(".txt") }.forEach { f ->
                runCatching {
                    val text = f.readText()
                    var changed = false
                    val out = text.lines().joinToString("\n") { line ->
                        val m = Regex("^(\\s*namespace\\.sphal\\.permitted\\.paths\\s*[+]?=\\s*)(.*)$").matchEntire(line)
                        if (m == null) return@joinToString line
                        val value = m.groupValues[2].trim()
                        val lib = if (value.contains("\${LIB}")) "\${LIB}" else "lib64"
                        val extra = "/system/$lib/egl"
                        if (value.split(':').contains(extra)) line
                        else { changed = true; m.groupValues[1] + value + ":" + extra }
                    }
                    if (changed) { f.writeText(out); log("linker: ${f.name}: /system/lib64/egl added to the sphal namespace"); copied++ }
                }.onFailure { log("linker: ${f.name} not patched: ${it.message}") }
            }
        // 8.0 has no android.hidl.base@1.0.so (the base interface is inside libhidlbase.so until 8.1), but the engine's
        // own vendor libraries (broadcastradio@1.1, camera.device@1.0-impl) are built against 8.1 and name it as a
        // dependency: the linker fails on it in system_server (libandroid_servers) and in the audio HAL, zygote is
        // killed after it. An empty library of that name satisfies the dependency; the symbols come from libhidlbase.so.
        if (kernel.tag == "26") {
            val stub = File(root, "vendor/lib64/android.hidl.base@1.0.so")
            // an earlier build wrote a stub without section headers, which the linker rejects: replace it
            val staleStub = stub.isFile && stub.length() < 1024 && runCatching {
                stub.inputStream().use { ins -> val h = ByteArray(64); ins.read(h) == 64 && h[60] == 0.toByte() && h[61] == 0.toByte() }
            }.getOrDefault(false)
            if ((!stub.exists() || staleStub) && !File(root, "system/lib64/android.hidl.base@1.0.so").exists()) runCatching {
                stub.parentFile?.mkdirs()
                stub.writeBytes(android.util.Base64.decode(HIDL_BASE_STUB, android.util.Base64.DEFAULT))
                stub.setReadable(true, false); stub.setExecutable(true, false)
                log("hidl: empty android.hidl.base@1.0.so added (8.0 has it inside libhidlbase.so)")
                copied++
            }.onFailure { log("hidl: android.hidl.base@1.0.so not added: ${it.message}") }
        }
        // A vendor libEGL that still reads egl.cfg (MediaTek on 5.x: "0 1 mtk") asks for the driver by the tag written
        // there, whatever is in the folder: the file names SwiftShader instead (a link under the vendor's tag would
        // load a second copy of each library on 5.x, and SwiftShader's EGL and GLES would not see each other).
        // 32-bit programs find no driver of that name and stay on the software renderer of the first line.
        if (kernel.eglCfgTags) {
            val cfg = File(root, "system/lib/egl/egl.cfg")
            val rom = File(root, "system/lib/egl/egl.cfg.rom")
            if (cfg.isFile) runCatching {
                val lines = cfg.readLines()
                val out = lines.map { l ->
                    val t = l.trim().split(Regex("\\s+"))
                    if (t.size == 3 && !l.trim().startsWith("#") && t[2] != "android") "${t[0]} ${t[1]} swiftshader" else l
                }
                if (out != lines) {
                    if (!rom.isFile) cfg.copyTo(rom)
                    cfg.writeText(out.joinToString("\n", postfix = "\n"))
                    log("egl.cfg: the vendor's driver tag replaced with SwiftShader")
                }
            }
        }
        // Samsung's ART empties /data/dalvik-cache at every start when the cache holds no copy of the boot image
        // ("PruneDalvikCache : File Not Exist"): every app is then compiled again on every boot, minutes of
        // "Optimising app N of M". A phone has that copy from relocating the image at first boot; here the image
        // stays where it was built for (-Xnorelocate), so the firmware's own files are linked into the cache.
        if (kernel.bootImageInCache) for ((lib, isa) in listOf("lib64" to "arm64", "lib" to "arm")) runCatching {
            if (!contains(File(root, "system/$lib/libart.so"), "PruneDalvikCache : File Not Exist")) return@runCatching
            for (ext in listOf("art", "oat")) {
                val src = File(root, "system/framework/$isa/boot.$ext")
                val dst = File(root, "data/dalvik-cache/$isa/system@framework@boot.$ext")
                if (!src.isFile || (dst.isFile && dst.length() == src.length())) continue
                dst.parentFile?.mkdirs()
                dst.delete()
                runCatching { Os.link(src.absolutePath, dst.absolutePath) }.onFailure { src.copyTo(dst, overwrite = true) }
                dst.setReadable(true, false)
                log("dalvik-cache/$isa: boot.$ext of the firmware linked in")
            }
        }
        // Samsung's libgui on Exynos (TouchWiz) takes every queued buffer for one of its own gralloc and writes into
        // the handle; with the default gralloc's handle it writes through a null pointer and SurfaceFlinger dies on
        // the first frame. Where libgui has that check, the kernel's gralloc of the same buffers and Samsung's
        // handle layout goes in front of the firmware's default one (kept next to it as libgralloc_rom.so).
        // Qualcomm's SurfaceFlinger reads its gralloc's flags out of every layer's handle: the same way, the kernel's
        // gralloc with Qualcomm's handle layout goes in front where the firmware's SurfaceFlinger is that one.
        val qcomSf = kernel.qcomHandles && runCatching {
            // (a 32-bit-only firmware, e.g. a Moto E on 8.0, has only system/lib)
            listOf("system/lib64/libsurfaceflinger.so", "system/lib/libsurfaceflinger.so").any { sf ->
                File(root, sf).let { it.isFile && String(it.readBytes(), Charsets.ISO_8859_1).contains("ExSurfaceFlinger") }
            }
        }.getOrDefault(false)
        for ((on, name) in listOf(kernel.exynosHandles to "exynos", kernel.qcomHandles to "qcom")) if (on) for (lib in listOf("lib64", "lib")) runCatching {
            // (a Treble release keeps its gralloc on the vendor side)
            val side = if (kernel.treble) "vendor" else "system"
            val wrap = File(root, "$side/$lib/libgralloc_$name.so")
            val hw = File(root, "$side/$lib/hw/gralloc.default.so")
            val rom = File(root, "$side/$lib/libgralloc_rom.so")
            val gui = File(root, "system/$lib/libgui.so")
            if (!wrap.isFile || !hw.isFile || !gui.isFile) return@runCatching
            // Modified for AEmulator Plus (2026-11-08): 8.1's Qualcomm SurfaceFlinger follows the word at handle+0x48 as a
            // pointer to the buffer's metadata, where the wrapper above keeps the height (SIGSEGV at 0x320 on the first
            // layer). Where the firmware's code does that (see QcomHandleProbe), the 64-bit wrapper that leaves the slot
            // empty (engines/n64-27-alt) goes in instead. A SurfaceFlinger that reads something else keeps the standard one.
            val wrapBytes = wrap.readBytes()
            var chosen = wrapBytes
            var variant = ""
            if (name == "qcom" && lib == "lib64" && qcomSf && kernel.tag == "27") {
                val altPath = "engines/n64-27-alt/vendor#lib64#libgralloc_qcom.so"
                val layout = QcomHandleProbe.classify(File(root, "system/lib64/libsurfaceflinger.so"))
                if (layout == QcomHandleProbe.Layout.METADATA_POINTER && EngineAssets.exists(ctx, altPath)) {
                    runCatching { eaOpen(altPath).use { it.readBytes() } }.onSuccess { chosen = it; variant = " (empty metadata slot: SurfaceFlinger follows handle+0x48 as a pointer)" }
                        .onFailure { log("$lib: alternative Qualcomm gralloc unreadable: ${it.message}") }
                } else log("$lib: SurfaceFlinger's use of handle+0x48 is $layout, standard Qualcomm gralloc layout kept")
            }
            val cur = hw.readBytes()
            val inPlace = cur.contentEquals(chosen)
            val wanted = if (name == "exynos") exynosLibgui(lib) else qcomSf
            if (wanted && !inPlace) {
                if (!rom.isFile) hw.renameTo(rom)
                hw.delete()
                hw.writeBytes(chosen)
                hw.setReadable(true, false)
                log("$lib: gralloc with ${if (name == "exynos") "Samsung" else "Qualcomm"}'s handle layout in front of the firmware's$variant")
            } else if (!wanted && (inPlace || cur.contentEquals(wrapBytes)) && rom.isFile) {
                hw.delete(); rom.renameTo(hw)
            }
        }
        // Qualcomm's 32-bit libc of 5.1 looks for the main thread's stack in /proc/self/task/<tid>/maps, a file qemu-arm
        // does not describe to its guest: the program reads the translator's own stack, cut to 32 bits, and ART
        // aborts ("stack variable above the stack end") in patchoat and in the 32-bit zygote. /proc/self/maps is the
        // same list, and that one qemu-arm answers itself; the name in the library is shortened to it.
        if (kernel.taskMapsIsSelfMaps) {
            val libc = File(root, "system/lib/libc.so")
            if (libc.isFile) runCatching {
                val d = libc.readBytes()
                val a = "/proc/self/task/%d/maps".toByteArray() + 0
                val b = "/proc/self/maps".toByteArray()
                val at = (0..d.size - a.size).firstOrNull { i -> a.indices.all { d[i + it] == a[it] } }
                if (at != null) {
                    a.indices.forEach { d[at + it] = if (it < b.size) b[it] else 0 }
                    libc.writeBytes(d)
                    log("libc.so (32-bit): the main thread's stack is read from /proc/self/maps")
                }
            }
        }
        // mediaserver of a 6.0 arm64 firmware is a 32-bit program (it runs through qemu-arm): camera and sound
        // reach the phone through the same 32-bit HALs as on the other engines
        // (the engine's camera and audio HALs for it are arm builds: not for a firmware of another architecture)
        if (!foreign && File(root, "system/bin/mediaserver").let { it.isFile && !isElf64(it) }) {
            // Samsung's audio_format_t is 64 bits wide (5.1: "%lld not supported", 6.0: "%llx not valid"): its AudioFlinger takes a format from the HAL in two registers
            val audioHal = if (kernel.wideAudioFormat && contains(File(root, "system/lib/libaudioflinger.so"), "HAL format %ll"))
                "engines/kk/audio.primary.fmt64.so" else "engines/kk/audio.primary.aosp.so"
            // a kernel may bring its own build of the 32-bit camera HAL (7.1: a newer module API for Camera.openLegacy)
            val cameraHal = kernel.assets.reversed().firstNotNullOfOrNull { EngineAssets.layerAsset(ctx, it, "system#lib#hw#camera.default.so", EngineAssets.ARM32) }
                ?: "engines/common/camera.default.so"
            for ((asset, to) in listOf(cameraHal to "system/lib/hw/camera.default.so",
                audioHal to "system/lib/hw/audio.primary.default.so")) {
                val dst = File(root, to)
                val size = runCatching { eaSize(asset) }.getOrDefault(-1L)
                if (dst.isFile && size >= 0 && dst.length() == size && sameContent(asset, dst)) continue
                runCatching {
                    dst.parentFile?.mkdirs()
                    val parked = File(root, "system/.aemu-parked/${to.replace('/', '#')}")
                    parked.parentFile?.mkdirs()
                    if (dst.isFile && !parked.exists()) dst.renameTo(parked)
                    eaOpen(asset).use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
                    dst.setReadable(true, false); copied++
                }.onFailure { log("$to: ${it.message}") }
            }
        }
        // the Java stubs (bluetooth manager, network, tool runner) are dex code: the same jar as for 32-bit guests
        runCatching {
            // (read whole: a jar is stored compressed in the package, and such an asset has no length to ask for)
            val jar = File(root, "system/framework/aemu-stubs.jar")
            val bytes = eaOpen("engines/kk/aemu-stubs.jar").use { it.readBytes() }
            if (!jar.isFile || !jar.readBytes().contentEquals(bytes)) {
                jar.writeBytes(bytes)
                jar.setReadable(true, false); copied++
            }
        }.onFailure { log("aemu-stubs.jar: ${it.message}") }
        // the emulated Wi-Fi (WifiEmu): the same dex jar as for the 32-bit guests; the guest's own IWifiManager is read at run time.
        // Installed for 8 - 17 only; GuestVm starts it when the setting is on, and the jar of a guest that was switched off stays unused
        runCatching {
            val jar = File(root, WifiEmu.JAR_PATH)
            if (img.api in WifiEmu.N64_MIN_API..WifiEmu.TREBLE_MAX_API) {
                val bytes = eaOpen("engines/kk/${WifiEmu.JAR_NAME}").use { it.readBytes() }
                if (!jar.isFile || !jar.readBytes().contentEquals(bytes)) {
                    jar.parentFile?.mkdirs()
                    jar.writeBytes(bytes)
                    jar.setReadable(true, false); copied++
                }
            } else jar.delete()
        }.onFailure { log("${WifiEmu.JAR_NAME}: ${it.message}") }
        // the emulated NFC (NfcEmu): one dex jar for every release, installed where the setting can apply (it extends the guest's own INfcAdapter)
        runCatching {
            val jar = File(root, NfcEmu.JAR_PATH)
            if (img.api in NfcEmu.MIN_API..NfcEmu.MAX_API) {
                val bytes = eaOpen("engines/kk/${NfcEmu.JAR_NAME}").use { it.readBytes() }
                if (!jar.isFile || !jar.readBytes().contentEquals(bytes)) { jar.parentFile?.mkdirs(); jar.writeBytes(bytes); jar.setReadable(true, false); copied++ }
            } else jar.delete()
        }.onFailure { log("${NfcEmu.JAR_NAME}: ${it.message}") }
        if (copied > 0) log("engine n64 files updated: $copied")
        // qemu-arm (the firmware's 32-bit programs) asks for the lowest mappable address; the phone hides the real file
        // (a static 32-bit program of the firmware, healthd, is linked at 0x8000: with 65536 qemu-arm refuses to load it
        // - "requires virtual address space that is in use" - so for such a tree the file says 32768, the lowest
        // address a phone's kernel allows by default)
        runCatching {
            File(root, "proc/sys/vm").mkdirs()
            File(root, "proc/sys/vm/mmap_min_addr").writeText(if (linksBelow64K(File(root, "sbin/healthd"))) "32768" else "65536")
        }
        runCatching { File(root, "proc/.one/1").mkdirs(); File(root, "proc/.task1").mkdirs(); File(root, "proc/.task1/none").writeText("") }     // what a 32-bit program sees as /proc/self/task
        // the vendor's HALs drive hardware this phone does not have (ION, MDP, the SoC's audio DSP): with them
        // aside, the loader falls back to the *.default ones
        var parked = 0
        for (dir in listOf("system/lib64/hw", "system/vendor/lib64/hw", "system/lib/hw", "system/vendor/lib/hw")) {
            File(root, dir).listFiles()?.forEach { f ->
                val id = f.name.substringBefore('.')
                // (Qualcomm ships its location HAL as gps.default.so: no GPS at all is better than its modem worker)
                if (!f.isFile || (f.name.endsWith(".default.so") && id != "gps") || id !in VENDOR_HALS) return@forEach
                // (2026-11-04: the audio modules of an x86 / x86-64 firmware are the ones its own audio HAL impl opens, see restoreForeignAudioHal())
                if (img.arch.foreign && id == "audio") return@forEach
                val dst = File(root, "system/.aemu-parked/${f.relativeTo(root).path.replace('/', '#')}")
                dst.parentFile?.mkdirs()
                if (dst.exists()) dst.delete()
                if (f.renameTo(dst)) parked++
            }
        }
        // Treble: the firmware's /vendor keeps its legacy keystore HAL module (keystore.<board>.so, Qualcomm's one over the
        // secure world) next to the keymaster HIDL impl. The impl asks hw_get_module_by_class("keystore") first and takes the
        // board's module by the board properties; opening it fails here, the impl returns nothing ("Could not get
        // passthrough implementation") and keystore waits for the keymaster service for ever. Without a module the impl
        // makes the software keymaster itself (a keystore.default.so stays, it is the neutral one).
        if (kernel.treble) {
            val seen = ArrayList<String>()
            for (dir in listOf("vendor/lib64/hw", "vendor/lib/hw", "system/lib64/hw", "system/lib/hw")) {
                File(root, dir).listFiles()?.forEach { f ->
                    if (!f.isFile || !(f.name.startsWith("keystore.") || f.name.startsWith("android.hardware.keymaster") || f.name.startsWith("vendor.google.iot.keymaster"))) return@forEach
                    seen += "$dir/${f.name}"
                    // (8.0: the system's keystore.default.so is the one module there is, and the 8.1 impl does not make its
                    // software keymaster as long as it finds a module; it fails on this one without a word)
                    if (!f.name.startsWith("keystore.") || (f.name.endsWith(".default.so") && kernel.tag != "26") || isLink(f) || f.name.contains(".mdfpp.")) return@forEach
                    val dst = File(root, "system/.aemu-parked/${f.relativeTo(root).path.replace('/', '#')}")
                    dst.parentFile?.mkdirs()
                    if (dst.exists()) dst.delete()
                    if (f.renameTo(dst)) { parked++; log("${f.name}: the firmware's keystore module is set aside") }
                }
            }
            for (dir in listOf("vendor/lib64/hw", "vendor/lib/hw", "odm/lib64/hw", "odm/lib/hw")) {
                File(root, dir).listFiles()?.forEach { f ->
                    if (!f.isFile || !f.name.startsWith("gatekeeper.") || !f.name.endsWith(".so") ||
                        f.name == "gatekeeper.default.so" || "@" in f.name || isLink(f) || f.name.contains(".mdfpp.")) return@forEach
                    val dst = File(root, "system/.aemu-parked/${f.relativeTo(root).path.replace('/', '#')}")
                    dst.parentFile?.mkdirs()
                    if (dst.exists()) dst.delete()
                    if (f.renameTo(dst)) { parked++; log("${f.name}: the board's gatekeeper module is set aside (the software one answers)") }
                }
            }
            log("keymaster: hw modules seen: ${seen.ifEmpty { listOf("none") }.joinToString(", ")}")
            // no HIDL keymaster impl anywhere (neither android.hardware.keymaster@3.0-impl*.so nor a vendor one): keystore
            // cannot start, and system_server dies on the first KeyStore call. Say whether the firmware's own one is only
            // set aside (a parked file is a bug here, not a choice).
            if (seen.none { it.contains("keymaster@") && it.contains("-impl") }) {
                val aside = File(root, "system/.aemu-parked").list().orEmpty().filter { it.contains("keymaster@") && it.contains("-impl") }
                log("keymaster: no HIDL impl in the tree" + if (aside.isEmpty()) " (and none set aside: the firmware has none)" else ", set aside: ${aside.joinToString(", ")}")
            }
            // a HIDL passthrough impl that cannot be dlopen()ed is skipped without a word ("Could not get passthrough
            // implementation"): say which of its libraries (all the way down) the linker would not find
            // (these checks read the 64-bit directories only: a firmware with no 64-bit side has its HAL impls under lib/,
            // and "not in the tree" for a lib64 path would be a false alarm)
            if (isPure32Tree(root)) log("deps: 32-bit firmware, the 64-bit library checks do not apply")
            else {
                for (rel in listOf("vendor/lib64/hw/android.hardware.keymaster@3.0-impl.so", "system/lib64/hw/keystore.default.so",
                    "vendor/bin/hw/android.hardware.keymaster@3.0-service", "vendor/lib64/hw/android.hardware.gatekeeper@1.0-impl.so",
                    "vendor/lib64/hw/android.hardware.light@2.0-impl.so")) logMissingLibs(rel)
                logUnresolvedSymbols("vendor/lib64/hw/android.hardware.keymaster@3.0-impl.so", "HIDL_FETCH_IKeymasterDevice")
                logUnresolvedSymbols("system/lib64/hw/keystore.default.so")
            }
        }
        // ...and so does what declares that hardware to the framework: system_server takes "the feature is there but
        // its HAL is not" as fatal for the whole group of services it was starting (8.x: the window manager is in it)
        // Modified for AEmulator Plus (2026-11-17): the ODM too. An Android 17 board (OnePlus / ColorOS 17) declares consumerir in
        // /odm/etc/permissions/android.hardware.consumerir.xml; that file was never looked at, ConsumerIrService was started
        // ("FEATURE_CONSUMER_IR present, but no IR HAL loaded!", Failure starting core service), system_server died and zygote
        // followed with 137 on every start.
        for (dir in listOf("system/etc/permissions", "vendor/etc/permissions", "odm/etc/permissions", "system/odm/etc/permissions")) for (hw in listOf("consumerir", "fingerprint", "nfc", "nfc.hce", "nfc.hcef")) {
            val f = File(root, "$dir/android.hardware.$hw.xml")
            val dst = File(root, "system/.aemu-parked/${f.relativeTo(root).path.replace('/', '#')}")
            // which ones is the kernel's call: where the firmware's own HAL loads, the declaration has to be there
            val absent = (hw in kernel.absentFeatures && !(hw == "nfc" && nfcEmulated)) || (hw == "consumerir" && kernel.irFollowsHal && !hasHal("consumerir"))
            if (!absent) { if (dst.isFile && !f.exists()) dst.renameTo(f); continue }
            if (!f.isFile) continue
            dst.parentFile?.mkdirs()
            if (dst.exists()) dst.delete()
            if (f.renameTo(dst)) parked++
        }
        // Bluetooth is declared in the core hardware list along with everything else, so it cannot be parked as a file:
        // it is declared unavailable instead. 10: with the feature there, system_server turns the adapter on and the
        // Bluetooth app dies in a loop on the missing HCI HAL; without it the engine's own manager stub answers.
        File(root, "system/etc/permissions/aemu-absent.xml").let { f ->
            // HDMI-CEC: a Treble firmware that ships a CEC HAL (the Google TV Streamer's MediaTek one needs
            // libmtkcechal.so, which no tree has: "CANNOT LINK EXECUTABLE") makes system_server start
            // HdmiControlService, which then throws a NullPointerException in onStart (HdmiControlService.java:711,
            // mhl controller) and takes the whole of system_server down. The emulator has no CEC line, so the feature
            // is declared unavailable and the service is not started at all.
            val cecHal = listOf("vendor/bin/hw", "system/vendor/bin/hw", "system/bin/hw").any { d ->
                File(root, d).listFiles()?.any { it.name.startsWith("android.hardware.tv.hdmi.cec") } == true
            } ||
                // the HIDL CEC HAL (android.hardware.tv.cec@1.0) whose hdmi_cec module is not in the tree is taken out by
                // parkHalsWithoutModuleOfPure32Treble(); HdmiControlService must not start and wait for it either
                (kernel.treble && !hasHwModule("hdmi_cec", !isPure32Tree(root)) &&
                    (hwPrograms("android.hardware.tv.cec@").isNotEmpty() ||
                        File(root, "system/.aemu-parked").list().orEmpty().any { it.substringAfterLast('#').startsWith("android.hardware.tv.cec@") }))
            // Thread (14+, a service of the tethering/connectivity module): ThreadNetworkService opens an IPv6 multicast
            // socket for its TUN interface and the setsockopt answers ENOPROTOOPT, which throws out of
            // ConnectivityServiceInitializer.onBootPhase(500) and ends system_server. There is no Thread radio, so the
            // feature is declared unavailable and the service is never created.
            val thread = File(root, "apex/com.android.tethering").isDirectory
            // Modified for AEmulator Plus (2026-11-02): Face Unlock. A desktop image (HP Googlebook, Android 17) declares
            // android.hardware.biometrics.face but has no face HAL program that init would start: the AOSP "virtual" one
            // lives in an APEX and is "disabled" in its rc, and the board's own HAL is not in the tree. system_server still
            // starts FaceService, which adds the "virtual" instance on its own, maps IFace/virtual to
            // android.hardware.biometrics.face.virtualhal.IVirtualHal/virtual and waits for that service with no timeout
            // ("Waited one second for ...face.virtualhal.IVirtualHal/virtual", hundreds of lines): the setup wizard's face
            // page and Settings then block binder threads of system_server and the boot looks stuck. With no face HAL the
            // feature is declared unavailable, FaceService is not started and the setup wizard skips its Face Unlock page.
            // A tree that has a face HAL program of its own (not an APEX one) keeps the declaration.
            // Samsung firmware (2026-11-06): its SystemUI calls FaceManager.semGetSecurityLevel() without a null check
            // (KeyguardUpdateMonitor.isFaceClass3 <- KeyguardViewMediator.handleShowInner). FaceManager is only handed out
            // while the face feature is declared and FaceService runs, so with the feature unavailable the getSystemService
            // answer is null, SystemUI dies with a NullPointerException on its first keyguard show and is killed after
            // "crashed too many times". The declaration stays on Samsung firmware; without a face HAL in the tree
            // FaceService has no sensor to wait for, the IVirtualHal/virtual wait is the AOSP image's own doing.
            val faceNeeded = isSamsungFirmware()
            if (faceNeeded) log("face: Samsung firmware, android.hardware.biometrics.face stays declared (its SystemUI needs a FaceManager)")
            val faceDead = !faceNeeded && kernel.treble && img.api >= 29 &&
                listOf("vendor/bin/hw", "system/vendor/bin/hw", "system/bin/hw", "system_ext/bin/hw", "system/system_ext/bin/hw", "odm/bin/hw", "system/odm/bin/hw").none { d ->
                    File(root, d).listFiles().orEmpty().any { it.name.startsWith("android.hardware.biometrics.face") && (it.isFile || isLink(it)) }
                }
            if (faceDead) log("face: no face HAL program in the tree, android.hardware.biometrics.face declared unavailable (FaceService would wait for ever for IVirtualHal/virtual)")
            // Fingerprint (2026-11-06): parking android.hardware.fingerprint.xml above is not enough when another file declares the
            // feature too (a Phh-Treble GSI with its OPPO fingerprint support: the log of a stalled API 29 boot shows system_server
            // starting FingerprintService and hwservicemanager answering "Cannot find entry vendor.oppo.hardware.biometrics.
            // fingerprint@2.1::IBiometricsFingerprint/default" again and again, with system_server's main thread in futex_wait).
            // Declared unavailable like the face feature, FingerprintService is not started at all.
            // (consumerir, 2026-11-17: any other file that declares it, product / system_ext / a vendor fragment, is overridden as well;
            // ConsumerIrService is not started and nothing waits for an IR HAL that is not here)
            val un = kernel.absentFeatures.filter { it.startsWith("bluetooth") || (it == "fingerprint" && !img.settings.fingerprint) || it == "consumerir" } +
                (if (cecHal) listOf("hdmi.cec") else emptyList()) + (if (thread) listOf("thread_network") else emptyList()) +
                (if (faceDead) listOf("biometrics.face") else emptyList())
            if (un.isEmpty()) f.delete()
            else f.writeText("<permissions>" + un.joinToString("") { "<unavailable-feature name=\"android.hardware.$it\" />" } + "</permissions>")
        }
        File(root, "system/etc/permissions/aemu-fingerprint.xml").let { f ->
            val declared = listOf("system/etc/permissions", "vendor/etc/permissions", "system/vendor/etc/permissions", "odm/etc/permissions", "product/etc/permissions", "system_ext/etc/permissions").any { d ->
                File(root, d).listFiles()?.any { it.isFile && it.name != f.name && it.name.endsWith(".xml") && it.length() < 65536 &&
                    runCatching { it.readText().contains("name=\"android.hardware.fingerprint\"") && !it.readText().contains("unavailable-feature name=\"android.hardware.fingerprint\"") }.getOrDefault(false) } == true
            }
            if (img.settings.fingerprint && !declared) {
                f.writeText("<permissions>\n    <feature name=\"android.hardware.fingerprint\" />\n</permissions>\n")
                log("fingerprint: android.hardware.fingerprint declared (fingerprint emulation enabled)")
            } else {
                f.delete()
                if (!img.settings.fingerprint) log("fingerprint: fingerprint emulation disabled in settings")
            }
        }
        // Added for AEmulator Plus (2026-11-22): the telephony features, declared only while the radio is enabled in the VM
        // settings. The engine's feature list names none, so PhoneGlobals logged "not defined FEATURE_TELEPHONY", started no
        // phone, never bound the radio HAL and the guest reported ERROR_PHONE_NOT_AVAILABLE. With the radio off the file is
        // removed again, so a guest that has no radio does not claim one. A firmware that declares telephony itself keeps its list.
        File(root, "system/etc/permissions/aemu-telephony.xml").let { f ->
            val declared = listOf("system/etc/permissions", "vendor/etc/permissions", "system/vendor/etc/permissions", "odm/etc/permissions", "product/etc/permissions", "system_ext/etc/permissions").any { d ->
                File(root, d).listFiles()?.any { it.isFile && it.name != f.name && it.name.endsWith(".xml") && it.length() < 65536 &&
                    runCatching { it.readText().contains("name=\"android.hardware.telephony\"") }.getOrDefault(false) } == true
            }
            if (img.settings.radio && !declared) {
                val sub = if (img.api >= 35) listOf("calling", "data", "messaging", "radio.access", "subscription") else emptyList()
                f.writeText("<permissions>\n    <feature name=\"android.hardware.telephony\" />\n    <feature name=\"android.hardware.telephony.gsm\" />\n" +
                    sub.joinToString("") { "    <feature name=\"android.hardware.telephony.$it\" />\n" } + "</permissions>\n")
                log("telephony: android.hardware.telephony declared (radio is on in the settings)")
            } else {
                f.delete()
                if (!img.settings.radio) log("telephony: radio is off in the settings, telephony is not declared")
            }
        }
        // USB host (2026-12-09): the engine assets ship vendor/etc/permissions/android.hardware.usb.host.xml for the
        // GSI engines, but that file does not reach every guest tree (an imported GSI whose vendor declares only
        // handheld_core_hardware loses it), and without the feature SystemServer never publishes the "usb" service.
        // An app that asks for UsbManager while it is starting (ZeroTermux's bundled UsbDocumentProvider is one) then
        // dies on a null manager before its first activity. Declared here like the other aemu-* features when no
        // file in the tree declares it; there is no host controller behind it, as there never was.
        File(root, "system/etc/permissions/aemu-usb.xml").let { f ->
            val declared = listOf("system/etc/permissions", "vendor/etc/permissions", "system/vendor/etc/permissions", "odm/etc/permissions", "product/etc/permissions", "system_ext/etc/permissions").any { d ->
                File(root, d).listFiles()?.any { it.isFile && it.name != f.name && it.name.endsWith(".xml") && it.length() < 65536 &&
                    runCatching { it.readText().contains("name=\"android.hardware.usb.host\"") && !it.readText().contains("unavailable-feature name=\"android.hardware.usb.host\"") }.getOrDefault(false) } == true
            }
            if (!declared) {
                f.writeText("<permissions>\n    <feature name=\"android.hardware.usb.host\" />\n</permissions>\n")
                log("usb: android.hardware.usb.host declared (no file in the tree declares it; the usb service is not published without the feature)")
            } else f.delete()
        }
        // Wi-Fi Display: Samsung overlays (One UI 5 and later, including One UI 8 / api 36) set config_enableWifiDisplay,
        // and WifiDisplayAdapter's constructor then throws "WiFi display was requested, but there is no WiFi Direct
        // feature" on the android.display thread, which ends system_server (zygote follows with 137). No firmware file
        // declares wifi.direct here, so the feature is declared; the flag is only the adapter's precondition, the engine
        // has no P2P radio behind it. Samsung enables it across One UI versions (confirmed: One UI 5.1 / api 33,
        // One UI 8 / api 36), so the feature is declared on all Samsung firmware from api 28 (Pie, where WifiDisplayAdapter
        // gained the check) onwards, plus any firmware from api 34+ (AOSP WifiDisplayAdapter keeps the check there too).
        File(root, "system/etc/permissions/aemu-wifi-direct.xml").let { f ->
            val declared = listOf("system/etc/permissions", "vendor/etc/permissions", "system/vendor/etc/permissions").any { d ->
                File(root, d).listFiles()?.any { it.isFile && it.name != f.name && it.name.endsWith(".xml") &&
                    runCatching { it.readText().contains("android.hardware.wifi.direct") && !it.readText().contains("unavailable-feature name=\"android.hardware.wifi.direct") }.getOrDefault(false) } == true
            }
            // Added for AEmulator Plus (2026-11-09). Huawei's WifiEnhanceService (hwWifiEnhance-service.jar, EMUI / HarmonyOS 2 on
            // 12) calls WifiP2pManager.initialize() in onBootPhase(500) and does not check for null. Without the Wi-Fi Direct
            // feature SystemServer never starts the wifip2p service ("Manager wrapper not available: wifip2p"), the call hits a null
            // manager, "Failed to boot service com.huawei.server.wifi.WifiEnhanceService" ends system_server and zygote follows with 137.
            val huaweiWifiEnhance = File(root, "system/framework/hwWifiEnhance-service.jar").isFile
            // Added for AEmulator Plus (2026-11-19): vivo's OriginOS 3 (13, MysticGSI of a PD2304) has the flag on at api 33 as
            // well - the same RuntimeException ended system_server 37 s into the boot, past ams ready, from the android.display
            // thread. The firmware carries Qualcomm's WFD stack: system_ext/priv-app/WfdService, and WfdCommon.jar that vivo
            // puts on the boot classpath; a framework built with WiFi display carries those, and no such file declares the
            // feature itself (on the phone the vendor partition did).
            val vivoWfdStack = File(root, "system/framework/WfdCommon.jar").isFile ||
                File(root, "system_ext/priv-app/WfdService").isDirectory || File(root, "system/priv-app/WfdService").isDirectory
            // Samsung firmware enables WiFi Display (config_enableWifiDisplay) across One UI versions (5.x, 6, 7, 8+);
            // the WifiDisplayAdapter check exists from API 28 (Pie). Without the feature, system_server dies on boot.
            val samsungWifiDisplay = isSamsungFirmware() && img.api >= 28
            if ((img.api >= 34 || huaweiWifiEnhance || vivoWfdStack || samsungWifiDisplay) && !declared) {
                f.writeText("<permissions><feature name=\"android.hardware.wifi.direct\" /></permissions>")
                val reason = when {
                    huaweiWifiEnhance -> "Huawei WifiEnhanceService needs the wifip2p manager"
                    samsungWifiDisplay -> "Samsung firmware enables WiFi Display which requires wifi.direct"
                    else -> "WifiDisplayAdapter refuses to start without it"
                }
                log("wifi direct: android.hardware.wifi.direct declared ($reason)")
            } else f.delete()
        }
        File(root, "system/etc/permissions/aemu-secure-lock.xml").let { f ->
            val declared = listOf("system/etc/permissions", "vendor/etc/permissions", "system/vendor/etc/permissions", "odm/etc/permissions", "product/etc/permissions", "system/product/etc/permissions", "system_ext/etc/permissions", "system/system_ext/etc/permissions").any { d ->
                File(root, d).listFiles()?.any { g -> g.isFile && g.name != f.name && g.name.endsWith(".xml") && g.length() < 65536 &&
                    runCatching { g.readText().contains("<feature name=\"android.software.secure_lock_screen\"") }.getOrDefault(false) } == true
            }
            if (img.api >= 29 && !declared) {
                f.writeText("<permissions><feature name=\"android.software.secure_lock_screen\" /></permissions>")
                log("secure lock: android.software.secure_lock_screen declared (Settings would hide PIN, pattern and password without it)")
            } else f.delete()
        }
        // Added for AEmulator Plus (2026-11-19). ColorOS / OxygenOS 16+ (oplus-wifi-service.jar): the constructor of
        // OplusWifiSwitchStateMonitor picks a supplicant monitor by asking the service managers whether a supplicant HAL is
        // declared: ServiceManager.isDeclared("android.hardware.wifi.supplicant.ISupplicant/default"), else the HIDL getTransport()
        // of android.hardware.wifi.supplicant@1.0::ISupplicant/default (non-empty). With neither it leaves mSupplicantMonitor null
        // and calls mSupplicantMonitor.startMonitor() a few lines later: NullPointerException on OplusWifiCPUThread, "FATAL
        // EXCEPTION IN SYSTEM PROCESS", system_server ends right after boot completion and zygote exits with 137 (restart loop).
        // The guest log has "hwservicemanager: getTransport: Cannot find entry android.hardware.wifi.supplicant@1.0::ISupplicant/default".
        // Nothing has to serve the HAL: the monitor only registers for notifications and waits, and the stock Wi-Fi code already
        // copes with a missing supplicant (the WifiEmu stub replaces the manager). Only the HIDL declaration is added: an AIDL one
        // would make the real stack call waitForDeclaredService() for a service that never comes. A fragment is read from API 29.
        File(root, "vendor/etc/vintf/manifest/$FRAG_WIFI_SUPPLICANT").let { f ->
            val oplusWifi = File(root, "system_ext/framework/oplus-wifi-service.jar").isFile ||
                File(root, "system/system_ext/framework/oplus-wifi-service.jar").isFile
            val manifests = skuManifests() +
                listOf("vendor/etc/vintf/manifest.xml", "system/vendor/etc/vintf/manifest.xml", "odm/etc/vintf/manifest.xml").map { File(root, it) } +
                listOf("vendor/etc/vintf/manifest", "system/vendor/etc/vintf/manifest", "odm/etc/vintf/manifest").flatMap { d ->
                    File(root, d).listFiles()?.filter { it.isFile && it.name != f.name && it.name.endsWith(".xml") }.orEmpty()
                }
            val declared = manifests.any { m -> runCatching { m.isFile && m.readText().contains("android.hardware.wifi.supplicant") }.getOrDefault(false) }
            if (oplusWifi && img.api >= 29 && !declared) {
                val xml = """<manifest version="1.0" type="device">
    <hal format="hidl">
        <name>android.hardware.wifi.supplicant</name>
        <transport>hwbinder</transport>
        <version>1.0</version>
        <interface><name>ISupplicant</name><instance>default</instance></interface>
    </hal>
</manifest>
"""
                f.parentFile?.mkdirs()
                if (!f.isFile || f.readText() != xml) {
                    f.writeText(xml); f.setReadable(true, false)
                    log("${f.name}: wifi.supplicant@1.0 declared (OplusWifiSwitchStateMonitor needs a supplicant HAL to monitor, else NullPointerException and system_server dies)")
                }
            } else if (f.isFile) f.delete()
        }
        // Added for AEmulator Plus (2026-11-19). ColorOS / OxygenOS 16+: gpuservice dies with SIGSEGV in
        // android::PreCacheService::getAppInfo (libgpuserviceextimpl.so, pthread_mutex_lock on a null object) as soon as
        // system_server asks it for an app's pre-cache info. Its start-up log says why the object is missing:
        // 'failed to load "/data/oplus/multimedia/oplus_gpu_feature_config.xml": No such file or directory'. On a phone the
        // RomUpdate service copies the firmware's own configs (my_product/vendor/etc, system_ext/etc) into
        // /data/oplus/multimedia on the first boot; here nothing does, so the extension never builds its service. The
        // firmware's own copies are put there when they are missing (a file that is already there is left alone).
        seedOplusMultimedia()
        // Qualcomm location core loads its modem (QMI) back end by name and crashes inside it without a modem;
        // with the back end gone it keeps its built-in do-nothing one
        for (rel in listOf("system/lib64/libloc_api_v02.so", "system/vendor/lib64/libloc_api_v02.so", "system/lib/libloc_api_v02.so", "system/vendor/lib/libloc_api_v02.so")) {
            val f = File(root, rel)
            if (!f.isFile) continue
            val dst = File(root, "system/.aemu-parked/${rel.replace('/', '#')}")
            dst.parentFile?.mkdirs()
            if (f.renameTo(dst)) parked++
        }
        // the vendor's RenderScript driver goes straight to its GPU; without it libRS computes on the CPU
        for (dir in listOf("system/lib64", "system/vendor/lib64", "system/lib", "system/vendor/lib")) {
            File(root, dir).listFiles()?.filter { it.name.startsWith("libRSDriver_") }?.forEach { f ->
                val dst = File(root, "system/.aemu-parked/${f.relativeTo(root).path.replace('/', '#')}")
                dst.parentFile?.mkdirs()
                if (f.renameTo(dst)) parked++
            }
        }
        // GLES 1/2/3 comes from SwiftShader (engines/n64-<api>): libEGL scans egl/ for lib<API>_*.so, so the GPU
        // vendor's drivers step aside. The 32-bit side keeps the stock software renderer under the exact name libGLES.so.
        if (File(root, kernel.eglLib).isFile) {
            for (dir in listOf("system/lib64/egl", "system/vendor/lib64/egl", "system/vendor/lib/egl").filter { !kernel.treble || it != "system/lib64/egl" }) {
                File(root, dir).listFiles()?.forEach { f ->
                    if (!f.isFile || isLink(f) || kernel.isOwnSuffix(f.name) || f.name == "libGLES_android.so") return@forEach
                    val dst = File(root, "system/.aemu-parked/${f.relativeTo(root).path.replace('/', '#')}")
                    dst.parentFile?.mkdirs()
                    if (dst.exists()) dst.delete()
                    if (f.renameTo(dst)) parked++
                }
            }
            val egl32 = File(root, "system/lib/egl")
            // an image that ran on the 4.4 engine before has our GL shim under the renderer's name
            File(egl32, "libGLES_android.so.sw").let { sw ->
                if (sw.isFile) { File(egl32, "libGLES_android.so").delete(); sw.renameTo(File(egl32, "libGLES_android.so")) }
            }
            val bridge32 = gpuOn && kernel.gpuBridge32 != null
            if (File(egl32, "libGLES_android.so").isFile && !bridge32) {
                for (n in listOf("libGLES_aemu.so", "libGLES_bridge.so", "libEGL_aemu.so", "libGLESv1_CM_aemu.so", "libGLESv2_aemu.so", "libGLES.so"))
                    File(egl32, n).let { if (isLink(it)) Os.remove(it.absolutePath) else it.delete() }
                // a kernel that ships SwiftShader for 32-bit programs too: libEGL takes libGLES.so before anything
                // else in the directory, so the software renderer does not get that name
                // (Modified 2026-11-18: the 32-bit SwiftShader of a Treble tree lives in kernel.eglDir32 = vendor/lib/egl, not only in
                // system/lib/egl. Checking one folder created the libGLES.so stub on every boot; the sphal namespace refuses to load
                // it from /system/lib/egl and every 32-bit app aborted with "couldn't find an OpenGL ES implementation")
                val haveSwiftShader32 = File(egl32, "libGLESv2_swiftshader.so").isFile ||
                    File(root, "${kernel.eglDir32}/libGLESv2_swiftshader.so").isFile
                if (!haveSwiftShader32) runCatching { Os.symlink("libGLES_android.so", File(egl32, "libGLES.so").path) }
                else File(egl32, "libGLES.so").let { if (isLink(it) && Os.readlink(it.absolutePath) == "libGLES_android.so") Os.remove(it.absolutePath) }
            }
        }
        if (kernel.treble && !foreign && !isPure32Tree(root) && has32BitSide(root) && !(gpuOn && kernel.gpuBridge32 != null)) {
            val dir32 = File(root, kernel.eglDir32)
            for (api in listOf("libEGL", "libGLESv1_CM", "libGLESv2")) {
                val target = File(dir32, "${api}_swiftshader.so")
                val link = File(dir32, "${api}_aemu.so")
                if (!target.isFile) continue
                runCatching {
                    if (isLink(link) && Os.readlink(link.absolutePath) == target.name) return@runCatching
                    if (isLink(link) || link.exists()) link.delete()
                    Os.symlink(target.name, link.path)
                    copied++
                }.onFailure { log("${link.name}: ${it.message}") }
            }
        }
        if (parked > 0) log("vendor HALs set aside: $parked")
        restoreForeignAudioHal()
        restorePeripheralIo()
        parkSensorsHalOfPure32Treble()
        parkBoardAidlSensorsHal()
        parkBoardHidlSensorsHal()
        parkSensorsHalWithoutImpl()
        parkBoardIrHal()
        parkBoardCameraProviderBesideEngine()
        parkEngineAudioHostOfFirmwareWithOwnAudio()
        fixAudioHostImplLookupOfPure32Treble()
        parkCodec2HalOfPure32Treble()
        parkVendorHalsThatCannotLink()
        parkUsbGadgetHal()
        parkCrashLoopingQualcommHalsOfPure32Treble()
        parkHalsWithoutModuleOfPure32Treble()
        parkRemoteKeymasterOfForeignTree()
        disableTeeKeyMint()
        disableTeeOemLock()
        dropHalsWithoutService()
        declareOemAudioHal()
        dropOppoHalsWithoutService()
        gatekeeperFiles()
        disableHardwareVibratorHalOfPure32()
        useSoftwareGrallocOnPure32()
        useSoftwareGrallocOnX86()
        useEngineComposerOnPure32()
        if (!pure32 && img.arch == GuestArch.ARM && img.api in 26..32) installHybrid32GpuBridge(files)
        // Android 15-17 without a hwservicemanager: the engine's own one is put in place and the composer stays a hwbinder
        // service; only when that cannot be done (no binary in the engine set) does the composer fall back to passthrough
        if (useEngineHwServiceManager()) restoreComposerHwbinderDeclaration() else useComposerPassthroughWithoutHwServiceManager()
        dropStalePlatformCopiesInVendor()
        bringSwiftShaderDepsWithoutVndk()
        bringFirmwareHidlStackForAudio()
        useEffectsLibWithCreateOnDevice()
        keepEffectsConfigOnATinyxml2ItCanLink()
        dropDeadC2DefaultInstanceInOdm()
        useEngineAllocatorOnA17()
        restoreFirmwareAidlDeclarations()
        mirrorMyPartitionPermissions()
        useSoftwareKeymasterOnPure32()
        installRadioHal()
    }

    private val RADIO_HAL_ASSET = "engines/radio-hal/vendor#bin#hw#android.hardware.radio@1.0-service.aemu"
    private val RADIO_HAL_BIN = "android.hardware.radio@1.0-service.aemu"
    /** init declaration of the second instance of the same service: it is started with the argument 2 (slot2, aemu-radio2.conf) */
    private val RADIO_HAL_SLOT2_RC = "vendor/etc/init/android.hardware.radio@1.0-service.aemu-slot2.rc"
    private val RADIO_AIDL_SLOT2_RC = "vendor/etc/init/android.hardware.radio-service.aemu-slot2.rc"

    /** the declaration an earlier build wrote: one SIM slot. Kept to find and take out what is already in a tree. */
    private val RADIO_HAL_XML_V1 = """    <hal format="hidl">
        <name>android.hardware.radio</name>
        <transport>hwbinder</transport>
        <version>1.0</version>
        <interface>
            <name>IRadio</name>
            <instance>slot1</instance>
        </interface>
    </hal>
"""
    private val RADIO_HAL_14_XML_V1 = RADIO_HAL_XML_V1.replace("<version>1.0</version>", "<version>1.4</version>")
    // Added for AEmulator Plus (2026-12-07): dual SIM on Android 8-13. The framework's RIL asks hwservicemanager for IRadio/slot1 for
    // the first phone and IRadio/slot2 for the second (RIL.HIDL_SERVICE_NAME), and a HAL instance that the device manifest does not
    // list is refused ("must be in VINTF manifest in order to register/get"). Declaring slot2 costs nothing when only one SIM is used.
    private val RADIO_HAL_XML = RADIO_HAL_XML_V1.replace("            <instance>slot1</instance>\n",
        "            <instance>slot1</instance>\n            <instance>slot2</instance>\n")
    private val RADIO_HAL_14_XML = RADIO_HAL_XML.replace("<version>1.0</version>", "<version>1.4</version>")
    private val RADIO_HAL_VARIANTS = listOf(RADIO_HAL_XML, RADIO_HAL_14_XML, RADIO_HAL_XML_V1, RADIO_HAL_14_XML_V1)
    private fun stripRadioHal(text: String): String = RADIO_HAL_VARIANTS.fold(text) { t, x -> t.replace(x, "") }
    private val RADIO_CONFIG_XML = RADIO_HAL_XML_V1
        .replace("<name>android.hardware.radio</name>", "<name>android.hardware.radio.config</name>")
        .replace("<version>1.0</version>", "<version>1.1</version>")
        .replace("<name>IRadio</name>", "<name>IRadioConfig</name>")
        .replace("<instance>slot1</instance>", "<instance>default</instance>")
    private val RADIO_CONFIG_MANIFEST = "vendor/etc/vintf/manifest/aemu-radio-config.xml"

    private fun useRadioHal14(): Boolean = NetworkType.modernHalAvailable(ctx, img)

    /**
     * Added for AEmulator Plus (2026-11-30): the AIDL radio HAL (native/radiohal-aidl) for guests of Android 14 and newer. Their
     * telephony framework refuses the HIDL android.hardware.radio@1.0 service above ("IRadio <1.4 is no longer supported",
     * "service VOICE is missing") and looks for the AIDL services android.hardware.radio.{config,modem,sim,network,data,voice,
     * messaging} (version 5 is what this HAL implements). Same configuration file and host socket as the HIDL service.
     */
    private val RADIO_AIDL_ASSET = "engines/radio-hal/vendor#bin#hw#android.hardware.radio-service.aemu"
    private val RADIO_AIDL_BIN = "android.hardware.radio-service.aemu"
    private val RADIO_AIDL_MIN_API = 34
    private val RADIO_AIDL_HALS = listOf(
        "config" to "IRadioConfig/default", "modem" to "IRadioModem/slot1", "sim" to "IRadioSim/slot1",
        "network" to "IRadioNetwork/slot1", "data" to "IRadioData/slot1", "voice" to "IRadioVoice/slot1",
        "messaging" to "IRadioMessaging/slot1",
    )

    private fun radioAidlManifest(): String = buildString {
        append("<manifest version=\"1.0\" type=\"device\">\n")
        for ((pkg, fq) in RADIO_AIDL_HALS) {
            append("    <hal format=\"aidl\">\n        <name>android.hardware.radio.").append(pkg).append("</name>\n")
            append("        <version>5</version>\n        <fqname>").append(fq).append("</fqname>\n")
            // Added for AEmulator Plus (2026-12-07): dual SIM on Android 14+. The per-slot services of the second modem are IRadio*/slot2;
            // IRadioConfig is phone-wide. Declared always: an instance nobody registers costs nothing.
            if (!fq.endsWith("/default")) append("        <fqname>").append(fq.replace("/slot1", "/slot2")).append("</fqname>\n")
            append("    </hal>\n")
        }
        append("</manifest>\n")
    }

    private fun firmwareDeclaresAidlRadio(): Boolean {
        val files = listOf("vendor/etc/vintf/manifest.xml", "system/vendor/etc/vintf/manifest.xml", "odm/etc/vintf/manifest.xml").map { File(root, it) } +
            listOf("vendor/etc/vintf/manifest", "system/vendor/etc/vintf/manifest", "odm/etc/vintf/manifest").flatMap { d ->
                File(root, d).listFiles { f -> f.isFile && f.name != "aemu-radio.xml" }?.toList().orEmpty()
            }
        return files.any { f ->
            f.isFile && runCatching {
                manifestHalBlock.findAll(f.readText()).any { b ->
                    manifestHalFormat.find(b.value)?.groupValues?.get(1) == "aidl" &&
                        manifestHalName.find(b.value)?.groupValues?.get(1) == "android.hardware.radio.modem"
                }
            }.getOrDefault(false)
        }
    }

    private fun installAidlRadioHal() {
        // an earlier start may have put the HIDL service in: the framework does not take it and it must not run beside this one
        File(root, "vendor/bin/hw/$RADIO_HAL_BIN").delete()
        File(root, "vendor/etc/init/$RADIO_HAL_BIN.rc").delete()
        File(root, RADIO_HAL_SLOT2_RC).delete()
        File(root, RADIO_AIDL_SLOT2_RC).delete()   // written again below when the second SIM is on
        for (x in RADIO_HAL_VARIANTS) declareInMonolithicManifests("android.hardware.radio", x)
        installRadioConfigManifest(false)   // a HIDL radio.config fragment of an earlier start must not stay beside the AIDL services
        if (firmwareDeclaresAidlRadio()) { log("radio HAL: the firmware already declares android.hardware.radio.modem (AIDL), not installed"); return }
        if (!EngineAssets.exists(ctx, RADIO_AIDL_ASSET)) { log("radio HAL: no AIDL service in the engine set, telephony stays without a modem"); return }
        val bin = File(root, "vendor/bin/hw/$RADIO_AIDL_BIN")
        runCatching {
            bin.parentFile?.mkdirs()
            val same = bin.isFile && bin.length() == EngineAssets.size(ctx, RADIO_AIDL_ASSET) &&
                bin.readBytes().contentEquals(EngineAssets.open(ctx, RADIO_AIDL_ASSET).use { it.readBytes() })
            if (!same) {
                bin.delete()
                EngineAssets.open(ctx, RADIO_AIDL_ASSET).use { src -> bin.outputStream().use { src.copyTo(it) } }
            }
            bin.setReadable(true, false); bin.setExecutable(true, false)
            val rc = File(root, "vendor/etc/init/$RADIO_AIDL_BIN.rc")
            rc.parentFile?.mkdirs()
            val rcText = "service aemu-radio /vendor/bin/hw/$RADIO_AIDL_BIN\n    class hal\n    user radio\n    group radio\n"
            if (!rc.isFile || rc.readText() != rcText) rc.writeText(rcText)
            rc.setReadable(true, false)
            if (img.settings.dualSim && RilStub.secondSlotSupported(img.api)) {
                // the second SIM: a second instance of the same service, started with the argument 2 (slot2, aemu-radio2.conf)
                val rc2 = File(root, RADIO_AIDL_SLOT2_RC)
                rc2.writeText("service aemu-radio2 /vendor/bin/hw/$RADIO_AIDL_BIN 2\n    class hal\n    user radio\n    group radio\n")
                rc2.setReadable(true, false)
                log("radio HAL: second SIM slot: android.hardware.radio.*/slot2 services declared")
            }
            val frag = File(root, "vendor/etc/vintf/manifest/aemu-radio.xml")
            frag.parentFile?.mkdirs()
            val xml = radioAidlManifest()
            if (!frag.isFile || frag.readText() != xml) { frag.writeText(xml); frag.setReadable(true, false) }
        }.onFailure { log("radio HAL: AIDL service not installed: ${it.message}"); return }
        log("radio HAL: android.hardware.radio.{config,modem,sim,network,data,voice,messaging} (AIDL V5) installed")
    }

    private fun firmwareDeclaresHidl(halName: String): Boolean {
        val legacy = listOf("vendor/manifest.xml", "system/vendor/manifest.xml", "odm/manifest.xml").map { File(root, it) }
        val seen = HashSet<String>()
        return (deviceManifestFiles() + skuManifests() + legacy).any { f ->
            f.isFile && seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path)) && runCatching {
                val text = stripRadioHal(f.readText()).replace(RADIO_CONFIG_XML, "")
                manifestHalBlock.findAll(text).any { b ->
                    manifestHalName.find(b.value)?.groupValues?.get(1) == halName && manifestHalFormat.find(b.value)?.groupValues?.get(1) == "hidl"
                }
            }.getOrDefault(false)
        }
    }

    /**
     * [second] is the second modem's settings (dual SIM): written to aemu-radio2.conf, read by the second instance of the HAL
     * service. [config] then also carries slots=2 and the second card, which the radio config HAL answers its slot queries from.
     */
    /** does a device manifest of the firmware (not ours) declare android.hardware.radio with an IRadio/slot2 instance? */
    private fun firmwareRadioListsSlot2(): Boolean {
        val legacy = listOf("vendor/manifest.xml", "system/vendor/manifest.xml", "odm/manifest.xml").map { File(root, it) }
        val seen = HashSet<String>()
        return (deviceManifestFiles() + skuManifests() + legacy).any { f ->
            f.isFile && seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path)) && runCatching {
                manifestHalBlock.findAll(stripRadioHal(f.readText())).any { b ->
                    manifestHalName.find(b.value)?.groupValues?.get(1) == "android.hardware.radio" &&
                        manifestHalFormat.find(b.value)?.groupValues?.get(1) == "hidl" &&
                        Regex("<instance>\\s*slot2\\s*</instance>").containsMatchIn(b.value)
                }
            }.getOrDefault(false)
        }
    }

    fun writeRadioHalConfig(second: (() -> String)? = null, config: (secbridge: Boolean) -> String) {
        if (img.api < 26 || !(File(root, "vendor/bin/hw/$RADIO_HAL_BIN").isFile || File(root, "vendor/bin/hw/$RADIO_AIDL_BIN").isFile)) return
        runCatching {
            val f = File(root, "vendor/etc/aemu-radio.conf")
            val modern = useRadioHal14()
            val radioConfig = modern && File(root, RADIO_CONFIG_MANIFEST).isFile

            f.parentFile?.mkdirs()
            f.writeText(config(firmwareDeclaresHidl("vendor.samsung.hardware.radio.secbridge")) +
                "hidl14=${if (modern) 1 else 0}\nradio_config=${if (radioConfig) 1 else 0}\n")
            f.setReadable(true, false)
            val f2 = File(root, "vendor/etc/aemu-radio2.conf")
            if (second != null) {
                f2.writeText(second() + "hidl14=${if (modern) 1 else 0}\nradio_config=0\n")
                f2.setReadable(true, false)
            } else f2.delete()
        }.onFailure { log("radio HAL: configuration not written: ${it.message}") }
    }

    private fun installRadioConfigManifest(modern: Boolean) {
        val fragment = File(root, RADIO_CONFIG_MANIFEST)
        val xml = "<manifest version=\"1.0\" type=\"device\">\n$RADIO_CONFIG_XML</manifest>\n"

        runCatching {
            if (!modern || firmwareDeclaresHidl("android.hardware.radio.config")) {
                fragment.delete()
            } else {
                fragment.parentFile?.mkdirs()
                if (!fragment.isFile || fragment.readText() != xml) fragment.writeText(xml)
                fragment.setReadable(true, false)
            }
        }.onFailure { log("radio config HAL: manifest not updated: ${it.message}") }
    }

    private fun installRadioHal() {
        val modern = useRadioHal14()
        val asset = if (modern) NetworkType.MODERN_HAL_ASSET else RADIO_HAL_ASSET
        val hal = if (modern) RADIO_HAL_14_XML else RADIO_HAL_XML
        val bin = File(root, "vendor/bin/hw/$RADIO_HAL_BIN")
        val frag = File(root, "vendor/etc/vintf/manifest/aemu-radio.xml")
        val monolithic = listOf("vendor/etc/vintf/manifest.xml", "system/vendor/etc/vintf/manifest.xml", "odm/etc/vintf/manifest.xml")
        val legacy = listOf("vendor/manifest.xml", "system/vendor/manifest.xml")
        val ours = fun(f: File) = f.isFile && runCatching {
            val text = f.readText()
            RADIO_HAL_VARIANTS.any { text.contains(it) }
        }.getOrDefault(false)

        if (img.api < 26 || !img.settings.radio || !kernel.treble || img.arch.foreign || isPure32Tree(root)) return
        if (img.api >= RADIO_AIDL_MIN_API) { installAidlRadioHal(); return }
        File(root, RADIO_AIDL_SLOT2_RC).delete()
        if (!EngineAssets.exists(ctx, asset)) { log("radio HAL: no service in the engine set, telephony stays without a modem"); return }
        if (!File(root, "vendor").isDirectory) return
        runCatching {
            val same = bin.isFile && bin.length() == EngineAssets.size(ctx, asset) &&
                bin.readBytes().contentEquals(EngineAssets.open(ctx, asset).use { it.readBytes() })

            bin.parentFile?.mkdirs()
            if (!same) {
                bin.delete()
                EngineAssets.open(ctx, asset).use { src -> bin.outputStream().use { src.copyTo(it) } }
            }
            bin.setReadable(true, false)
            bin.setExecutable(true, false)
        }.onFailure { log("radio HAL: service not installed: ${it.message}"); return }
        runCatching {
            val rc = File(root, "vendor/etc/init/$RADIO_HAL_BIN.rc")
            val rcText = "service aemu-radio /vendor/bin/hw/$RADIO_HAL_BIN\n    class hal\n    user radio\n    group radio\n"

            rc.parentFile?.mkdirs()
            if (!rc.isFile || rc.readText() != rcText) rc.writeText(rcText)
            rc.setReadable(true, false)
            // Added for AEmulator Plus (2026-12-07): the second SIM is a second instance of the service (slot2), started only in dual SIM mode
            val rc2 = File(root, RADIO_HAL_SLOT2_RC)
            if (img.settings.dualSim && RilStub.secondSlotSupported(img.api)) {
                val rc2Text = "service aemu-radio2 /vendor/bin/hw/$RADIO_HAL_BIN 2\n    class hal\n    user radio\n    group radio\n"
                if (!rc2.isFile || rc2.readText() != rc2Text) rc2.writeText(rc2Text)
                rc2.setReadable(true, false)
                log("radio HAL: second SIM slot: android.hardware.radio::IRadio/slot2 service declared")
            } else rc2.delete()
        }.onFailure { log("radio HAL: init service declaration not installed: ${it.message}"); return }
        installRadioConfigManifest(modern)
        if (!frag.isFile && !(monolithic + legacy).map { File(root, it) }.any(ours) &&
            firmwareDeclaresHidl("android.hardware.radio")) {
            log("radio HAL: using the firmware's android.hardware.radio declaration")
            // the second instance can only register when that declaration lists slot2 as well
            if (!firmwareRadioListsSlot2()) {
                File(root, RADIO_HAL_SLOT2_RC).delete()
                if (img.settings.dualSim) log("radio HAL: the firmware's android.hardware.radio declaration has no slot2 instance, the second SIM slot is not available")
            }
            return
        }
        if (img.api >= 29) {
            for (x in RADIO_HAL_VARIANTS) declareInMonolithicManifests("android.hardware.radio", x)
            runCatching {
                val xml = "<manifest version=\"1.0\" type=\"device\">\n" + hal + "</manifest>\n"

                frag.parentFile?.mkdirs()
                if (!frag.isFile || frag.readText() != xml) { frag.writeText(xml); frag.setReadable(true, false) }
            }.onFailure { log("radio HAL: fragment not written: ${it.message}"); return }
        } else {
            val target = (monolithic.take(2) + legacy).map { File(root, it) }.firstOrNull { it.isFile }

            frag.delete()
            for (rel in monolithic + legacy) {
                val f = File(root, rel)
                if (f == target || !ours(f)) continue
                runCatching { f.setWritable(true); f.writeText(stripRadioHal(f.readText())); f.setReadable(true, false) }
            }
            if (target == null) { log("radio HAL: no device manifest to declare in"); return }
            runCatching {
                val raw = target.readText()
                if (raw.contains(hal)) return@runCatching
                val text = stripRadioHal(raw)   // a one-slot declaration from an earlier build goes out, the two-slot one comes in
                val at = text.lastIndexOf("</manifest>")
                if (at < 0) return@runCatching
                target.setWritable(true); target.writeText(text.substring(0, at) + hal + text.substring(at)); target.setReadable(true, false)
                log("${target.name}: radio@1.0 declared")
            }.onFailure { log("radio HAL: declaration not added: ${it.message}"); return }
        }
        log("radio HAL: android.hardware.radio@${if (modern) "1.4" else "1.0"}::IRadio/slot1 installed")
    }

    /**
     * A 32-bit Qualcomm Treble firmware declares only the board's own graphics allocator/mapper (android.hardware.graphics.allocator@3.0,
     * mapper@3.0 and vendor.qti.hardware.display.*), whose gralloc allocates from ion/Adreno: that fails here ("ion: ioctl failed",
     * "AdrenoUtils: Unknown Chip ID", "gralloc: invalid gralloc handle"), SurfaceFlinger picks it first (Gralloc4, then 3, then 2) and dies.
     * The engine's allocator@2.0 service (gralloc0 module = the fb0-backed gralloc.default.so) is only usable when hwservicemanager may
     * register it, i.e. when /vendor/etc/vintf declares allocator@2.0 and mapper@2.0 (the legacy /vendor/manifest.xml is ignored once
     * /vendor/etc/vintf/manifest.xml exists: "must be in VINTF manifest in order to register/get"). So: the board's allocator/mapper
     * declarations go, the 2.0 ones come in as a fragment. Runs after dropHalsWithoutService (which restores pristine fragments first).
     */
    private fun useSoftwareGrallocOnPure32() {
        if (!kernel.treble || !isPure32Tree(root)) return
        val svc = listOf("vendor/bin/hw", "system/vendor/bin/hw").map { File(root, "$it/android.hardware.graphics.allocator@2.0-service") }.firstOrNull { it.isFile } ?: return
        if (listOf("vendor/lib/hw", "system/vendor/lib/hw").none { File(root, "$it/android.hardware.graphics.mapper@2.0-impl.so").isFile }) return
        declareGralloc2("32-bit firmware, software gralloc")
    }

    /**
     * Added for AEmulator Plus (2026-11-13). An x86-64 Treble firmware (an emulator-style Android 12L image) declares allocator@4.0 /
     * mapper@4.0 and starts allocator@4.0-service.minigbm, which exits with code 234 here (no DRM render node): SurfaceFlinger then
     * finds no allocator and no GLES, and dies. The engine's own x86-64 allocator@2.0 service, the passthrough allocator/mapper impls and
     * AOSP's default gralloc (libgralloc_aosp.so behind gralloc.default.so), built by native/x86_64/gralloc2 and installed above,
     * take its place through the same allocator@2.0 / mapper@2.0 declaration as on a 32-bit board (libui falls back 4.0 -> 3.0 -> 2.0).
     */
    private fun useSoftwareGrallocOnX86() {
        if (img.arch != GuestArch.X86_64 || !x86Gralloc2Wanted()) return
        val need = listOf("vendor/bin/hw/android.hardware.graphics.allocator@2.0-service", "vendor/lib64/hw/android.hardware.graphics.allocator@2.0-impl.so",
            "vendor/lib64/hw/android.hardware.graphics.mapper@2.0-impl.so", "vendor/lib64/hw/gralloc.default.so", "vendor/lib64/libgralloc_aosp.so")
        val missing = need.filter { !File(root, it).isFile }
        if (missing.isNotEmpty()) { log("x86_64: allocator@2.0 stack not complete in the tree (${missing.joinToString { it.substringAfterLast('/') }}), the firmware's graphics HALs stay"); return }
        declareGralloc2("x86-64 firmware, software gralloc")
    }

    /** asset path of one x86-64 engine file (engines/common-x86_64, engines/n64-<api>/x86_64, see [EngineAssets.x86_64Dirs]); a path that is not in the index when there is none */
    private fun x86Asset(name: String): String =
        EngineAssets.x86_64Dirs(kernel.tag, img.api).asReversed().map { "$it/$name" }.firstOrNull { EngineAssets.exists(ctx, it) } ?: "engines/common-x86_64/$name"

    /** true for a file of the x86-64 allocator@2.0 stack (native/x86_64/gralloc2) that is the engine's, not the firmware's */
    private fun isEngineX86Gralloc2(name: String, f: File): Boolean =
        runCatching { x86Asset(name).let { a -> f.length() == eaSize(a) && sameContent(a, f) } }.getOrDefault(false) || isSupersededX86Engine(name, f)

    /**
     * Added for AEmulator Plus (2026-11-14). Size and CRC32 of the engine's x86-64 allocator@2.0 and composer@2.1 services as they were
     * before they got a PT_INTERP (tools/patch_x86_service_interp.py: with no program interpreter no dynamic linker ran, nothing was
     * relocated and the service died with SIGSEGV, exit 139, in its first PLT call: rip 0x2486 / 0x1936 in the service logs). A tree
     * that was started with that build still holds them. They are the engine's, not the firmware's: taken for the firmware's own,
     * the old allocator service made [x86Gralloc2Wanted] false, the stack was never installed again and the fixed service never
     * replaced it. (Only these two files: a file with the same name, size and CRC of one of the builds listed.)
     */
    private val SUPERSEDED_X86_ENGINE_SERVICES: Map<String, List<Pair<Long, Long>>> = mapOf(
        "vendor#bin#hw#android.hardware.graphics.allocator@2.0-service" to listOf(4800L to 0x92ffc028L),
        // composer: the build without a PT_INTERP (7488 bytes), then the one that asked libhidlbase for configureRpcThreadpool(unsigned int, bool)
        // ("symbol _ZN7android8hardware22configureRpcThreadpoolEjb not found", exit 1: the x86-64 symbol is ...Emb; 7509 bytes, 2026-11-14)
        "vendor#bin#hw#android.hardware.graphics.composer@2.1-service" to listOf(7488L to 0x2a84c845L, 7509L to 0x6de09a44L),
        // Added for AEmulator Plus (2026-11-14): the HWC2 module and the gralloc wrapper of 2026-11-05 / 2026-11-04. The module has no direct mode
        // (debug.aemu.gl: it only copies guest memory to fb0) and the wrapper writes no bridge note, so with the GPU bridge's compositor on the
        // phone's GPU (no SwiftShader for x86-64) fb0 stayed black. A copy of either left in a tree by an earlier start is the engine's, not the
        // firmware's: it is replaced by the new build instead of being kept as "the firmware's own hwcomposer HAL".
        "vendor#lib64#hw#hwcomposer.default.so" to listOf(24352L to 0xaebace0cL),
        "vendor#lib64#hw#gralloc.default.so" to listOf(6064L to 0xc7ad2eabL, 6368L to 0x66d7de11L))

    private fun isSupersededX86Engine(name: String, f: File): Boolean = runCatching {
        val known = SUPERSEDED_X86_ENGINE_SERVICES[name]?.filter { it.first == f.length() } ?: return@runCatching false
        if (known.isEmpty()) return@runCatching false
        val c = java.util.zip.CRC32()
        f.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; c.update(b, 0, n) } }
        known.any { it.second == c.value }
    }.getOrDefault(false)

    /**
     * Whether an x86-64 firmware gets the engine's allocator@2.0 / mapper@2.0 stack. Only one with no allocator@2.0 service of its own:
     * an Android 10 SDK image has its own (gralloc.goldfish/ranchu behind allocator@2.0-service) and it works, so it stays untouched.
     * The engine's service is built against Android 12L's libhidlbase (registerPassthroughServiceImplementation is in libhidltransport
     * before that: "cannot locate symbol ... registerPassthroughServiceImplementation", exit 1, and SurfaceFlinger died), hence API 31 up with the files of common-x86_64; the Android 11 build of the same stack (engines/n64-30/x86_64, android11-release, 2026-11-14) lifts that to API 30.
     */
    private fun x86Gralloc2Wanted(): Boolean {
        if (!kernel.treble || img.api < 30) return false
        val own = listOf("vendor/bin/hw", "system/vendor/bin/hw").map { File(root, "$it/android.hardware.graphics.allocator@2.0-service") }
            .any { it.isFile && !isEngineX86Gralloc2("vendor#bin#hw#android.hardware.graphics.allocator@2.0-service", it) }
        return !own
    }

    /**
     * An earlier build put the stack into every x86-64 Treble tree and so replaced working firmware files (the Android 10 SDK image's
     * allocator@2.0 service, impls, gralloc and rc). What is the engine's is taken out again and the firmware's own file comes back,
     * from the copy kept by x86 installs since then or from where an older start parked it; a file the firmware never had is deleted.
     */
    private fun restoreFirmwareGralloc() {
        val back = ArrayList<String>()
        for (n in X86_GRALLOC2_FILES) {
            val dst = File(root, n.replace('#', '/'))
            if (!dst.isFile || !isEngineX86Gralloc2(n, dst)) continue
            val keep = File(root, "system/.aemu-gralloc2-orig/$n")
            val parked = File(root, "system/.aemu-parked/$n")
            runCatching {
                when {
                    keep.isFile -> { dst.delete(); keep.copyTo(dst) }
                    parked.isFile && !isEngineX86Gralloc2(n, parked) -> { dst.delete(); parked.renameTo(dst) }
                    else -> dst.delete()
                }
                if (dst.isFile) { dst.setReadable(true, false); if (n.startsWith("vendor#bin#") || n.endsWith(".so")) dst.setExecutable(true, false) }
                back += dst.name
            }.onFailure { log("${dst.name}: the firmware's own file could not be put back: ${it.message}") }
        }
        File(root, "vendor/etc/vintf/manifest/$FRAG_GRALLOC2").takeIf { it.isFile }?.let { if (it.delete()) back += it.name }
        if (back.isNotEmpty()) log("x86_64: the firmware keeps its own graphics allocator, engine allocator@2.0 files taken out / firmware's put back: ${back.joinToString()}")
    }

    /** the allocator@2.0 / mapper@2.0 declarations in place of the board's allocator/mapper ones, and the board's allocator service aside */
    private fun declareGralloc2(what: String) {
        val gone = setOf("android.hardware.graphics.allocator", "android.hardware.graphics.mapper",
            "vendor.qti.hardware.display.allocator", "vendor.qti.hardware.display.mapper")
        // Modified for AEmulator Plus (2026-10-26): a PowerVR (IMG) board, e.g. the Google TV Streamer Pro (MediaTek, Android 14),
        // declares its allocator as an AIDL fragment and its mapper in the monolithic manifest. Its gralloc needs /dev/pvrsrvkm,
        // which the guest does not have: buffers come out with no CPU mapping ("IMGSRV: set: Failed to get metadata",
        // "Gralloc4: set(...) failed with 2" = BAD_BUFFER) and SurfaceFlinger dies in SwiftShader's sw::clear() writing to a
        // null pointer. SurfaceFlinger tries Gralloc4, 3, then 2: with none of the board's declarations left it reaches the
        // engine's allocator@2.0 / mapper@2.0 (fb0-backed gralloc.default.so), the same way as on a Qualcomm board.
        val monolithic = listOf("vendor/etc/vintf/manifest.xml", "system/vendor/etc/vintf/manifest.xml", "odm/etc/vintf/manifest.xml")
        val hal = Regex("[ \\t]*<hal\\b[^>]*>.*?</hal>[ \\t]*\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
        val name = Regex("<name>\\s*([^<\\s]+)\\s*</name>")
        val origDir = File(root, "system/.aemu-vintf-orig")
        val fragDirs = listOf("vendor/etc/vintf/manifest", "system/vendor/etc/vintf/manifest")
        val seen = HashSet<String>()
        val manifestFiles = fragDirs.flatMap { File(root, it).listFiles().orEmpty().toList() } + monolithic.map { File(root, it) }
        for (f in manifestFiles) {
            if (!f.isFile || !f.name.endsWith(".xml") || f.name == FRAG_GRALLOC2) continue
            if (!seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) continue
            runCatching {
                val text = f.readText()
                val removed = ArrayList<String>()
                val out = hal.replace(text) { m ->
                    val n = name.find(m.value)?.groupValues?.get(1)
                    if (n != null && n in gone) { removed += n; "" } else m.value
                }
                if (removed.isNotEmpty()) {
                    val keep = File(origDir, f.relativeTo(root).path.replace('/', '#'))
                    backupOnce(f, keep)
                    f.setWritable(true); f.writeText(out); f.setReadable(true, false)
                    log("${f.relativeTo(root).path}: board graphics HAL declaration dropped: ${removed.distinct().joinToString()}")
                }
            }.onFailure { log("${f.name}: graphics declarations not checked: ${it.message}") }
        }
        val xml = """<manifest version="1.0" type="device">
    <hal format="hidl">
        <name>android.hardware.graphics.allocator</name>
        <transport>hwbinder</transport>
        <version>2.0</version>
        <interface><name>IAllocator</name><instance>default</instance></interface>
    </hal>
    <hal format="hidl">
        <name>android.hardware.graphics.mapper</name>
        <transport arch="32+64">passthrough</transport>
        <version>2.0</version>
        <interface><name>IMapper</name><instance>default</instance></interface>
    </hal>
</manifest>
"""
        val dst = File(root, "vendor/etc/vintf/manifest/$FRAG_GRALLOC2")
        dst.parentFile?.mkdirs()
        if (!dst.isFile || dst.readText() != xml) { dst.writeText(xml); dst.setReadable(true, false); log("${dst.name}: allocator@2.0 / mapper@2.0 declared ($what)") }
        declareInMonolithicManifests("android.hardware.graphics.allocator", """    <hal format="hidl">
        <name>android.hardware.graphics.allocator</name>
        <transport>hwbinder</transport>
        <version>2.0</version>
        <interface>
            <name>IAllocator</name>
            <instance>default</instance>
        </interface>
    </hal>
""")
        declareInMonolithicManifests("android.hardware.graphics.mapper", """    <hal format="hidl">
        <name>android.hardware.graphics.mapper</name>
        <transport arch="32+64">passthrough</transport>
        <version>2.0</version>
        <interface>
            <name>IMapper</name>
            <instance>default</instance>
        </interface>
    </hal>
""")
        // the board's allocator service could not register any more (its HALs are no longer declared): set it aside
        for (d in listOf("vendor/bin/hw", "system/vendor/bin/hw")) for (board in listOf("vendor.qti.hardware.display.allocator-service", "android.hardware.graphics.allocator-service",
                // Modified for AEmulator Plus (2026-11-07): an Amlogic (droidlogic) Android TV board registers allocator@4.0 / mapper@4.0
                // (AFBC buffers from codec_mm: "Failed to allocate from codec_mm!", "Lock is not supported for AFBC enabled buffers",
                // then "Failed to bind framebuffer! Aborting GPU composition" and a black screen)
                "android.hardware.graphics.allocator@4.0-service", "android.hardware.graphics.allocator@3.0-service",
                // the x86-64 emulator-style images (Android 12L): minigbm needs a DRM render node (exit code 234 without one)
                "android.hardware.graphics.allocator@4.0-service.minigbm")) {
            val q = File(root, "$d/$board")
            if (!q.isFile) continue
            val park = File(root, "system/.aemu-parked/${q.relativeTo(root).path.replace('/', '#')}")
            park.parentFile?.mkdirs(); park.delete()
            if (q.renameTo(park)) log("${q.name}: set aside (its HALs are replaced by allocator@2.0)")
        }
    }

    /**
     * Added for AEmulator Plus (2026-10-31). Android 17's libui asks the AIDL android.hardware.graphics.allocator.IAllocator/default
     * which mapper library to load (Gralloc5: getInterfaceName suffix -> vendor/lib64/hw/mapper.<suffix>.so). Two programs
     * register that one name: the engine's aemu-allocator (suffix "aemu", mapper.aemu.so over the fb0-backed gralloc) and the
     * board's vendor.qti.hardware.display.allocator-service (suffix "qti"). The board's starts later, replaces the engine's
     * registration, and SurfaceFlinger then dies with "Gralloc5: Failed to load mapper.qti.so" / "mapper 4.x is not supported" /
     * "gralloc-mapper is missing" (the composer is found by then: "Using HWComposer service: default"). The board's allocator
     * needs Adreno/ion/dma-buf anyway ("Initialized QTI Allocator AIDL" is only its own claim). It goes aside when the engine's
     * allocator and mapper are in the tree; it comes back when they are not.
     */
    private fun useEngineAllocatorOnA17() {
        // Modified for AEmulator Plus (2026-11-15): also a build of 16 that got the engine's gralloc5 (see installNative64, marker gralloc5)
        val gralloc5On16 = kernel == Kernel64.A16 && File(root, "vendor/bin/hw/android.hardware.graphics.allocator-service.aemu").isFile
        if ((kernel != Kernel64.A17 && !gralloc5On16) || isPure32Tree(root)) return
        val parked = File(root, "system/.aemu-parked")
        val ours = File(root, "vendor/bin/hw/android.hardware.graphics.allocator-service.aemu").isFile &&
            File(root, "vendor/lib64/hw/mapper.aemu.so").isFile
        // Modified for AEmulator Plus (2026-10-31): the firmware's minigbm allocator (Android 17 desktop images) is the same
        // case: it links the firmware's mapper@4.0 against hwbinder symbols the engine's libraries do not export ("CANNOT LINK
        // EXECUTABLE ... cannot locate symbol _ZNK7android4hidl4base4V1_08BnHwBase13checkSubclassEPKv") and exits with code 1
        // on every boot; it would also take the IAllocator/default name from the engine's allocator if it did start.
        // Added for AEmulator Plus (2026-11-17): Pixel (gs101/gs201/zuma) ships the reference AIDL allocator, android.hardware.graphics.
        // allocator-V<n>-service (init service vendor.graphics.allocator-default, suffix "pixel"). It registers IAllocator/default over the
        // engine's too, and Gralloc5 then fails with "Failed to load mapper.pixel.so" / "gralloc-mapper is missing" (Pixel 7a, A17, exit 134).
        // Its versioned name is matched, so a later V3 / V4 build of it goes aside as well.
        // Modified for AEmulator Plus (2026-12-04): the name may go on after "-service": MediaTek's is
        // android.hardware.graphics.allocator-V2-service-mediatek (init service vendor.gralloc-v2). It stayed in place, registered
        // IAllocator/default after the engine's and won on a slow phone (Gralloc5: "Failed to load mapper.mediatek.so", "gralloc-mapper
        // is missing", SurfaceFlinger exit 134); on a fast one the engine's came last and it worked by luck.
        val versionedAidl = Regex("""android\.hardware\.graphics\.allocator-V\d+-service(?:[.-][A-Za-z0-9_.-]+)?""")
        val boards = ArrayList<String>(listOf("vendor.qti.hardware.display.allocator-service",
            "android.hardware.graphics.allocator-service.minigbm"))
        for (d in listOf("vendor/bin/hw", "system/vendor/bin/hw"))
            File(root, d).listFiles()?.filter { it.isFile && versionedAidl.matches(it.name) }?.forEach { boards += it.name }
        // a board allocator that was parked on an earlier start is not in the directory any more: look in the parking place too
        parked.listFiles()?.mapNotNull { it.name.substringAfterLast('#').takeIf { n -> versionedAidl.matches(n) } }?.forEach { if (it !in boards) boards += it }
        for (d in listOf("vendor/bin/hw", "system/vendor/bin/hw")) for (board in boards) {
            val q = File(root, "$d/$board")
            val park = File(parked, q.relativeTo(root).path.replace('/', '#'))
            if (ours) {
                if (!q.isFile) continue
                parked.mkdirs(); park.delete()
                if (q.renameTo(park)) log("${q.name}: set aside (the engine's aemu-allocator and mapper.aemu.so serve IAllocator/default)")
            } else if (park.isFile && !q.exists()) {
                if (park.renameTo(q)) log("${q.name}: put back (the engine's allocator is not in the tree)")
            }
        }
        if (!ours) log("allocator: the engine's aemu-allocator or mapper.aemu.so is not in the tree, the board's allocator stays")
    }

    /**
     * Added for AEmulator Plus (2026-11-18). SurfaceFlinger of Android 15 aborted on HyperOS 3 (and on any 15+ firmware with a
     * VNDK 34 package) with "gralloc-mapper is missing", exit code 134, in every start:
     *   E vndksupport: Could not load /vendor/lib64/hw/android.hardware.graphics.mapper@2.0-impl.so from sphal namespace: dlopen
     *     failed: cannot locate symbol "thread_store_get" referenced by "/vendor/lib64/libhwbinder.so"
     * The engine's passthrough mapper@2.0-impl is built for the old HIDL stack, so bringSwiftShaderDepsWithoutVndk() lays the
     * engine's libhwbinder / libhidltransport (VNDK 28) into /vendor/lib64. That libhwbinder imports thread_store_get / _set from
     * libcutils, which the sphal namespace takes from the firmware's VNDK 34 package, and cutils/threads.h is long gone from it.
     * libui then finds no mapper 4 / 3 / 2 and gives up.
     *
     * The engine's own libcutils cannot simply be put next to it: it would shadow the firmware's for every vendor library (the
     * regression dropStalePlatformCopiesInVendor() and the "vendorNeedsNewStack" path clean up after). Instead a dependency-free
     * library with just those functions (native/tscompat, aemts.so) goes into /vendor/lib64 and the (unused: libhwbinder imports
     * nothing from libdl / libm) "libdl.so" DT_NEEDED entry of the vendor libhwbinder is pointed at it, so only this one library
     * sees the difference. Idempotent: runs on every start, does nothing once the entry has been redirected.
     */
    private fun giveOldHwbinderItsThreadStore() {
        if (img.arch.foreign) return
        val hwb = File(root, "vendor/lib64/libhwbinder.so")
        if (!hwb.isFile || isEngineStandIn(hwb) || !isElf64(hwb)) return
        val syms = runCatching { ElfPatch.dynSyms64(hwb) }.getOrNull() ?: return
        if ("thread_store_get" !in syms.undefined && "thread_store_set" !in syms.undefined) return   // (a libhwbinder of the new stack)
        val shim = File(root, "vendor/lib64/$TS_COMPAT_NAME")
        runCatching {
            val size = eaSize(TS_COMPAT_ASSET)
            if (size < 0) { log("GL: $TS_COMPAT_ASSET is not in this build, libhwbinder keeps its thread_store imports"); return }
            if (!shim.isFile || shim.length() != size || !sameContent(TS_COMPAT_ASSET, shim)) {
                shim.parentFile?.mkdirs()
                if (shim.isFile) shim.setWritable(true)
                eaOpen(TS_COMPAT_ASSET).use { i -> shim.outputStream().use { o -> i.copyTo(o) } }
                shim.setReadable(true, false); shim.setExecutable(true, false)
            }
            val needed = ElfPatch.needed64(hwb).orEmpty()
            if (TS_COMPAT_NAME in needed) return
            if ("libdl.so" !in needed) { log("GL: libhwbinder.so has no libdl.so entry to point at $TS_COMPAT_NAME, thread_store_get stays unresolved"); return }
            hwb.setWritable(true)
            val n = ElfPatch.redirectNeeded64(hwb, "libdl.so", TS_COMPAT_NAME)
            hwb.setReadable(true, false); hwb.setExecutable(true, false)
            if (n > 0) log("GL: /vendor/lib64/libhwbinder.so (the engine's, VNDK 28) gets thread_store_get / thread_store_set from /vendor/lib64/$TS_COMPAT_NAME: " +
                "the firmware's libcutils no longer has them (\"gralloc-mapper is missing\")")
            else log("GL: libhwbinder.so could not be pointed at $TS_COMPAT_NAME")
        }.onFailure { log("GL: thread_store compat for libhwbinder.so failed: ${it.message}") }
    }

    /** the engine's libhwbinder [src] with this file's DT_NEEDED patch applied: same size, and the patch is in */
    private fun isPatchedEngineHwbinder(dst: File, src: File): Boolean = runCatching {
        dst.length() == src.length() && TS_COMPAT_NAME in ElfPatch.needed64(dst).orEmpty() && TS_COMPAT_NAME !in ElfPatch.needed64(src).orEmpty()
    }.getOrDefault(false)

    /**
     * Added for AEmulator Plus (2026-10-31). SwiftShader (libEGL_swiftshader.so, libGLESv2_swiftshader.so, libGLESv1_CM_ss.so),
     * the GPU bridge and the passthrough graphics mapper (mapper@2.0-impl, gralloc) are loaded by SurfaceFlinger's libEGL in the vendor (sphal) namespace and need libcutils.so, libhardware.so
     * and libc++.so, which are not LL-NDK. A tree with a VNDK package (com.android.vndk.v*) provides them there; a tree
     * built without VNDK (a Wear image, 15+: ro.vndk.version unset, only the LL-NDK list) does not, and the dlopen fails
     * ("SwiftShader is not there", eglInitialize EGL_BAD_DISPLAY, "failed to initialize EGL", SurfaceFlinger aborts). The
     * engine's HAL services find their own copy of those libraries by AEMU64_LIBPATH (vendor/lib64/aemu-vndk), which
     * SurfaceFlinger has not. So here the non-LL-NDK libraries the driver names, and what those name, are copied from there
     * into /vendor/lib64, where the namespace looks. Nothing is copied when a VNDK package is in the tree or a library is
     * already under /vendor/lib64.
     */
    private fun bringSwiftShaderDepsWithoutVndk() {
        if (!kernel.treble || isPure32Tree(root)) return
        val vndkDir = kernel.ownVndkDir ?: return
        // Modified for AEmulator Plus (2026-11-17): a package that is still a parked *.apex counts too (see vndkPackageUnpackedOrPending)
        val hasVndkPackage = vndkPackageUnpackedOrPending()
        // Modified for AEmulator Plus (2026-11-01). A tree WITH a VNDK package (a GSI: Google GMS on ARM64, Android 16) used to
        // return here, and the passthrough mapper stack below was never put in place. The engine's mapper@2.0.so is built for the
        // old HIDL stack: IBase::descriptor lives in ITS libhidltransport.so, and /vendor/lib64 carries only the engine's EMPTY
        // libhidltransport / libhwbinder stand-ins, which the sphal namespace finds first ("cannot locate symbol
        // _ZN7android4hidl4base4V1_05IBase10descriptorE referenced by /vendor/lib64/android.hardware.graphics.mapper@2.0.so",
        // "gralloc-mapper is missing", SurfaceFlinger aborts). So the stack set is swapped in on every tree; only the generic
        // closure copy further down (libcutils, libc++... for SwiftShader) stays limited to trees without a VNDK package, whose
        // vndk namespace link already provides those.
        val egl = File(root, kernel.eglDir)
        val eglRoots = egl.listFiles().orEmpty().filter { it.isFile && (it.name.endsWith("_swiftshader.so") || it.name == "libGLESv1_CM_ss.so" || it.name == "libGLES_aemu.so") }
        // the graphics mapper is a passthrough HAL: SurfaceFlinger dlopen()s the -impl library (and through it the gralloc
        // module) into its own process, from the sphal namespace, where libbase.so, libhidlbase.so, libutils.so... are not
        // visible either ("Could not load .../android.hardware.graphics.mapper@2.0-impl.so from sphal namespace: library
        // libbase.so not found", then "gralloc-mapper is missing" and SurfaceFlinger aborts)
        val halRoots = File(root, "vendor/lib64/hw").listFiles().orEmpty().filter {
            it.isFile && (it.name.startsWith("android.hardware.graphics.mapper@") && it.name.endsWith("-impl.so") ||
                it.name.startsWith("gralloc.") || it.name.startsWith("mapper.") || it.name == "hwcomposer.default.so")
        } + listOf("libgralloc_aosp.so", "libhwc2on1adapter.so", "libhwc2onfbadapter.so").map { File(root, "vendor/lib64/$it") }.filter { it.isFile }
        val roots = eglRoots + halRoots
        if (roots.isEmpty()) return
        // (the LL-NDK list names what the vendor namespace gets from the platform; the always-visible bionic set as a fallback)
        // (libc++.so is NOT in it: it was VNDK-SP, and a vendor built without VNDK carries its own copy)
        val llndk = HashSet(listOf("libc.so", "libm.so", "libdl.so", "liblog.so", "libnativewindow.so", "libsync.so", "libvndksupport.so",
            "libEGL.so", "libGLESv1_CM.so", "libGLESv2.so", "libGLESv3.so", "libvulkan.so", "libandroid_net.so", "libbinder_ndk.so",
            "libmediandk.so", "libcgrouprc.so", "libselinux.so", "libaaudio.so", "libneuralnetworks.so"))
        for (d in listOf("system/etc", "system/system/etc", "vendor/etc")) File(root, d).listFiles().orEmpty()
            .filter { it.isFile && Regex("llndk[._]libraries([._][0-9]+)?\\.txt").matches(it.name) }
            .forEach { f -> runCatching { f.readLines().map { it.trim() }.filter { it.endsWith(".so") }.forEach { l -> llndk += l.substringAfterLast(' ') } } }
        // Added for AEmulator Plus (2026-10-31). The passthrough mapper impl is the engine's, built for the old HIDL stack
        // (VNDK 28: libhidlbase / libhwbinder / libhidltransport, BnHwBase in libhidltransport). A firmware of 15 without a
        // VNDK package has a mapper@2.0.so of its own built for the new stack, and the engine's empty libhwbinder /
        // libhidltransport stand-ins sit beside it: the two stacks mixed make dlopen fail in the sphal namespace
        // ('cannot locate symbol BpHwRefBase::onFirstRef', then '...BnHwBase::checkSubclass' referenced by
        // /vendor/lib64/android.hardware.graphics.mapper@2.0.so), 'gralloc-mapper is missing', SurfaceFlinger aborts.
        // The mapper and the libraries it is built against go in as one set, from the engine's VNDK directory.
        val stackSet = listOf("android.hardware.graphics.mapper@2.0.so", "android.hardware.graphics.common@1.0.so", "libhidlbase.so",
            "libhwbinder.so", "libhidltransport.so")
        // Modified for AEmulator Plus (2026-11-02). The swap below is only right for a board whose own vendor libraries are of the
        // old stack too, or that has none of its own (the 15+ boards it was made for). A board of 11 - 14 with a VNDK package ships
        // HAL libraries built for the NEW stack (BnHwBase::checkSubclass, IBase::interfaceChain, getRequestingSid... all live in
        // its libhidlbase), and the engine's old libhidlbase in /vendor/lib64 is found first by the vendor namespace, so every one of
        // them fails to link ("cannot locate symbol _ZNK7android4hidl4base4V1_08BnHwBase13checkSubclassEPKv referenced by
        // /vendor/lib64/android.hardware.gatekeeper@1.0.so", health@2.1, keymaster@3.0, usb, light, display.color... exit code 1,
        // restarted 12 times) and the old libbase brought by the closure copy below leaves vndservicemanager without
        // android::base::LogMessage. So the swap is skipped when a vendor HIDL library imports a symbol the engine's libhidlbase
        // does not define, and what an earlier start put there is taken out again.
        val newStackSym = "_ZNK7android4hidl4base4V1_08BnHwBase13checkSubclassEPKv"
        val vendorNeedsNewStack = runCatching {
            val engineDefs = ElfPatch.dynSyms64(File(root, "$vndkDir/libhidlbase.so"))?.defined
            engineDefs != null && newStackSym !in engineDefs &&
                File(root, "vendor/lib64").listFiles().orEmpty().any { f ->
                    f.isFile && f.name.endsWith(".so") && f.name !in stackSet && f.name.contains('@') &&
                        runCatching { ElfPatch.dynSyms64(f)?.undefined?.contains(newStackSym) == true }.getOrDefault(false)
                }
        }.getOrDefault(false)
        if (vendorNeedsNewStack) {
            val origDir = File(root, "system/.aemu-vintf-orig")
            val undone = ArrayList<String>()
            // libhwbinder / libhidltransport are the engine's stand-ins, laid again at every start before this runs
            for (n in stackSet) {
                val dst = File(root, "vendor/lib64/$n")
                val keep = File(origDir, dst.relativeTo(root).path.replace('/', '#'))
                runCatching {
                    if (keep.isFile) {
                        dst.setWritable(true); keep.copyTo(dst, overwrite = true)
                        dst.setReadable(true, false); dst.setExecutable(true, false); undone += n
                    } else if (!isEngineStandIn(dst)) {
                        val src = File(root, "$vndkDir/$n")
                        if (dst.isFile && src.isFile && dst.length() == src.length() &&
                            (dst.readBytes().contentEquals(src.readBytes()) || (n == "libhwbinder.so" && isPatchedEngineHwbinder(dst, src))) && dst.delete()) undone += n
                    }
                }.onFailure { log("GL: $n could not be taken out of /vendor/lib64: ${it.message}") }
            }
            log("GL: the board's vendor HIDL libraries are built for the new stack, the engine's old one is not put into /vendor/lib64" +
                (if (undone.isEmpty()) "" else " (taken out again: ${undone.joinToString()})"))
        }
        // Added for AEmulator Plus (2026-11-02). Earlier starts (and the closure copy below, on a tree without a VNDK package) left
        // the engine's OLD libbase / libutils / libcutils... of aemu-vndk in /vendor/lib64, where the vendor namespace finds them before
        // anything else. A board of the new stack then cannot link: "cannot locate symbol _ZN7android4base10LogMessageC1EPKcjNS0_
        // 11LogSeverityES3_i referenced by /vendor/bin/vndservicemanager", "...ShouldLog", "...sp_report_stack_pointerEv", "set_sched_policy
        // referenced by /vendor/lib64/libutils.so". A byte-identical copy of the engine's library is not the vendor's own: it goes, and
        // the VNDK package (or, without one, the firmware's own copy in system/lib64) provides the library again.
        if (vendorNeedsNewStack) {
            val gone = ArrayList<String>(); val fixed = ArrayList<String>()
            for (f in File(root, "vendor/lib64").listFiles().orEmpty()) {
                if (!f.isFile || !f.name.endsWith(".so") || f.name in stackSet) continue
                val engineCopy = File(root, "$vndkDir/${f.name}")
                if (!engineCopy.isFile || engineCopy.length() != f.length()) continue
                if (!runCatching { f.readBytes().contentEquals(engineCopy.readBytes()) }.getOrDefault(false)) continue
                val fwCopy = listOf("system/lib64", "system/vendor/lib64").map { File(root, "$it/${f.name}") }.firstOrNull { it.isFile }
                runCatching {
                    f.setWritable(true)
                    if (hasVndkPackage) { if (f.delete()) gone += f.name }
                    else if (fwCopy != null) {
                        fwCopy.copyTo(f, overwrite = true); f.setReadable(true, false); f.setExecutable(true, false); fixed += f.name
                    }
                }.onFailure { log("GL: stale ${f.name} could not be cleaned out of /vendor/lib64: ${it.message}") }
            }
            if (gone.isNotEmpty()) log("GL: the engine's old libraries taken out of /vendor/lib64 (the VNDK package has them): ${gone.joinToString()}")
            if (fixed.isNotEmpty()) log("GL: the engine's old libraries in /vendor/lib64 replaced by the firmware's own: ${fixed.joinToString()}")
        }
        // Added for AEmulator Plus (2026-11-20): repair of a tree an earlier start already poisoned. Before the VNDK package was found on
        // the first start (see vndkPackageUnpackedOrPending), the closure copy below put the engine's VNDK-28 libcutils / libhardware /
        // libc++ / libbase / libutils / libhidlbase / mapper@2.0 / common@1.0 into /vendor/lib64, and they stay there: every later start
        // links them first and SurfaceFlinger of a generic 14 image aborts ("gralloc-mapper is missing"). When the stack swap above does
        // not apply to this tree and a VNDK package serves these libraries, a byte-identical copy of the engine's file is not the
        // vendor's own: it goes (kept once in system/.aemu-vintf-orig).
        val swapApplies = !vendorNeedsNewStack && File(root, "vendor/lib64/hw/android.hardware.graphics.mapper@2.0-impl.so").isFile &&
            stackSet.all { File(root, "$vndkDir/$it").isFile }
        if (hasVndkPackage && !vendorNeedsNewStack && !swapApplies) {
            val origDir = File(root, "system/.aemu-vintf-orig")
            val gone = ArrayList<String>()
            for (n in listOf("android.hardware.graphics.mapper@2.0.so", "android.hardware.graphics.mapper@2.1.so",
                    "android.hardware.graphics.common@1.0.so", "libhidlbase.so", "libbase.so", "libutils.so", "libcutils.so",
                    "libhardware.so", "libc++.so")) {
                val f = File(root, "vendor/lib64/$n")
                val src = File(root, "$vndkDir/$n")
                if (!f.isFile || !src.isFile || f.length() != src.length()) continue
                runCatching {
                    if (!f.readBytes().contentEquals(src.readBytes())) return@runCatching
                    backupOnce(f, File(origDir, f.relativeTo(root).path.replace('/', '#')))
                    f.setWritable(true)
                    if (f.delete()) gone += n
                }.onFailure { log("GL: stale $n could not be taken out of /vendor/lib64: ${it.message}") }
            }
            if (gone.isNotEmpty()) log("GL: the engine's HIDL stack an earlier start put into /vendor/lib64 taken out (the VNDK package has those): ${gone.joinToString()}")
        }
        if (!vendorNeedsNewStack && File(root, "vendor/lib64/hw/android.hardware.graphics.mapper@2.0-impl.so").isFile &&
            stackSet.all { File(root, "$vndkDir/$it").isFile }) {
            val origDir = File(root, "system/.aemu-vintf-orig")
            val swapped = ArrayList<String>()
            for (n in stackSet) {
                val src = File(root, "$vndkDir/$n"); val dst = File(root, "vendor/lib64/$n")
                runCatching {
                    if (dst.isFile && dst.length() == src.length() && dst.readBytes().contentEquals(src.readBytes())) return@runCatching
                    // (Added 2026-11-18: the engine's libhwbinder with its thread-store patch is that same library, not a stale one)
                    if (dst.isFile && n == "libhwbinder.so" && isPatchedEngineHwbinder(dst, src)) return@runCatching
                    if (dst.isFile && !isEngineStandIn(dst)) backupOnce(dst, File(origDir, dst.relativeTo(root).path.replace('/', '#')))
                    if (dst.isFile) dst.setWritable(true)
                    src.copyTo(dst, overwrite = true)
                    dst.setReadable(true, false); dst.setExecutable(true, false)
                    swapped += n
                }.onFailure { log("GL: $n could not be put into /vendor/lib64: ${it.message}") }
            }
            if (swapped.isNotEmpty()) log("GL: passthrough mapper stack taken whole from ${vndkDir}: ${swapped.joinToString()}")
        }
        // Added for AEmulator Plus (2026-11-18): the old libhwbinder just put there imports thread_store_get / thread_store_set
        if (!vendorNeedsNewStack) giveOldHwbinderItsThreadStore()
        if (hasVndkPackage) return // (the VNDK package's libraries are visible in the vendor namespace: nothing else to bring)
        val queue = ArrayDeque(roots)
        val seen = HashSet<String>()
        val brought = ArrayList<String>(); val missing = ArrayList<String>()
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (!seen.add(cur.name)) continue
            for (n in elfNeeded64(cur)) {
                if (n in llndk || n in seen) continue
                val inVendor = File(root, "vendor/lib64/$n")
                if (inVendor.isFile && vendorNeedsNewStack) {
                    // a copy of the engine's old library that an earlier start left here is put right by the firmware's own
                    val engineCopy = File(root, "$vndkDir/$n")
                    val fwCopy = listOf("system/lib64", "system/vendor/lib64").map { File(root, "$it/$n") }.firstOrNull { it.isFile }
                    if (fwCopy != null && engineCopy.isFile && inVendor.length() == engineCopy.length() &&
                        inVendor.length() != fwCopy.length() && runCatching { inVendor.readBytes().contentEquals(engineCopy.readBytes()) }.getOrDefault(false)) {
                        runCatching {
                            inVendor.setWritable(true); fwCopy.copyTo(inVendor, overwrite = true)
                            inVendor.setReadable(true, false); inVendor.setExecutable(true, false)
                            brought += "$n (firmware's)"
                        }.onFailure { log("GL: $n could not be put right in /vendor/lib64: ${it.message}") }
                    }
                }
                if (inVendor.isFile) { queue.add(inVendor); continue }
                // (a board of the new stack takes the firmware's own copy first: the engine's old libbase / libutils / libcutils lack
                // symbols its vendor programs import, e.g. android::base::LogMessage of vndservicemanager)
                val srcDirs = if (vendorNeedsNewStack) listOf("system/lib64", "system/vendor/lib64", vndkDir) else listOf(vndkDir, "system/lib64", "system/vendor/lib64")
                val src = srcDirs.map { File(root, "$it/$n") }.firstOrNull { it.isFile }
                if (src == null) { if (n !in missing) missing += n; continue }
                runCatching {
                    src.copyTo(inVendor, overwrite = true)
                    inVendor.setReadable(true, false); inVendor.setExecutable(true, false)
                    brought += n; queue.add(inVendor)
                }.onFailure { log("GL: $n could not be put into /vendor/lib64: ${it.message}") }
            }
        }
        if (brought.isNotEmpty()) log("GL: no VNDK package in this tree; brought into /vendor/lib64 for SwiftShader and the passthrough mapper: ${brought.joinToString()}")
        if (missing.isNotEmpty()) log("GL: libraries of SwiftShader / the mapper not found anywhere in the tree: ${missing.joinToString()}")
    }

    /**
     * Added for AEmulator Plus (2026-10-31). The engine's audio service (vendor/bin/hw/android.hardware.audio.service) is built
     * for the NEW HIDL stack of 15+: it calls ProcessState::initWithMmapSize in libhwbinder and the three-string
     * registerPassthroughServiceImplementation in libhidlbase. The graphics mapper is the opposite case: its set is the
     * engine's old (VNDK 28) stack, taken whole into /vendor/lib64 by bringSwiftShaderDepsWithoutVndk. The audio service
     * has its own library directory (Kernel64.ownLibDirs, searched before the engine's VNDK copy), where the engine ships
     * an EMPTY libhwbinder.so stand-in: it shadows every real one ("cannot locate symbol
     * _ZN7android8hardware12ProcessState16initWithMmapSizeEm"), and the old libhidlbase of aemu-vndk lacks the new symbol.
     * A firmware without a VNDK package has the new libhidlbase / libhwbinder only in /system/lib64, which the vendor
     * namespace cannot see. So those two and the non-LL-NDK libraries they name are copied from the firmware into the audio
     * directory (the stand-in is replaced); the audio set already there (android.hardware.audio@7.0*.so ...) stays.
     * Nothing is done when the firmware lacks either library (the engine's set stays as it was).
     */
    private fun bringFirmwareHidlStackForAudio() {
        if (!kernel.treble || isPure32Tree(root)) return
        val dirRel = kernel.ownLibDirs["vendor#bin#hw#android.hardware.audio.service"]?.substringBefore(':') ?: return
        val dir = File(root, dirRel)
        if (!dir.isDirectory || !File(root, "vendor/bin/hw/android.hardware.audio.service").isFile) return
        val hasVndkPackage = File(root, "apex").listFiles().orEmpty().any {
            it.isDirectory && Regex("com\\.android\\.vndk\\.v\\d+").matches(it.name) && File(it, "lib64").isDirectory
        }
        // Modified for AEmulator Plus (2026-11-01). This used to return for a tree with a VNDK package (a GSI), and the audio
        // service of such an image then ran with whatever stood in its directory: the firmware's libbinder.so of an earlier start
        // without libapexsupport.so beside it ("library libapexsupport.so not found: needed by
        // /vendor/lib64/aemu-audio/libbinder.so", exit code 1). The service runs in the vendor default namespace on the
        // AEMU64_LIBPATH of its own directory, which sees neither /system/lib64 nor the VNDK package's libraries that are not
        // on the linked list, so a VNDK package changes nothing about what it needs: the same closure is made on every tree
        // (the VNDK package's lib64 is only one more place to look in, last).
        val vndkPkgDirs = File(root, "apex").listFiles().orEmpty()
            .filter { it.isDirectory && Regex("com\\.android\\.vndk\\.v\\d+").matches(it.name) }
            .sortedByDescending { it.name }.map { "apex/${it.name}/lib64" }.filter { File(root, it).isDirectory }
        if (hasVndkPackage) log("audio: tree with a VNDK package (${vndkPkgDirs.joinToString { it.substringAfter('/').substringBefore('/') }}), the service's closure is made all the same")
        val fwDirs = listOf("system/lib64", "system/system/lib64", "system_ext/lib64", "system/system_ext/lib64") + vndkPkgDirs
        // Added for AEmulator Plus (2026-11-09). The service's passthrough impl (vendor/lib64/hw/android.hardware.audio@4.0-impl.so on a
        // vendor that still has the 4.0 HAL) names the interface library of its own version (android.hardware.audio@4.0.so,
        // ...audio.common@4.0.so, ...audio.effect@4.0.so). On this firmware (Huawei GLA-AL00, 12) they are not in the places above: they are probably vendor
        // libraries or sit in a VNDK snapshot directory (the log of the next start says where, or that they are nowhere). The closure only looked in the places above, skipped the library without a
        // word, and the service aborted with "Could not get passthrough implementation for android.hardware.audio@4.0::IDevicesFactory/
        // default (library "android.hardware.audio@4.0.so" not found: needed by /vendor/lib64/hw/android.hardware.audio@4.0-impl.so)",
        // "Could not register Audio Core API", exit 134, and audioserver died on the missing factory. The firmware's HIDL stack
        // itself still comes only from fwDirs (a vendor libhidlbase is the old stack): these directories are for the closure, last.
        val snapshotDirs = File(root, "system/lib64").listFiles().orEmpty()
            .filter { it.isDirectory && !isLink(it) && Regex("vndk(-sp)?(-[0-9]+)?").matches(it.name) }
            .sortedByDescending { it.name }.map { "system/lib64/${it.name}" }
        val closureDirs = fwDirs + listOf("vendor/lib64", "system/vendor/lib64") + snapshotDirs
        fun fw(n: String) = closureDirs.map { File(root, "$it/$n") }.firstOrNull { it.isFile }
        fun has(f: File, sym: String) = runCatching { String(f.readBytes(), Charsets.ISO_8859_1).contains(sym) }.getOrDefault(false)
        val symInit = "_ZN7android8hardware12ProcessState16initWithMmapSizeEm"
        val symReg = "registerPassthroughServiceImplementationERKNSt3__112basic_stringIcNS1_11char_traitsIcEENS1_9allocatorIcEEEES9_S9_"
        // what the firmware really has, for the next log: every hwbinder / hidl library and which of the two symbols it carries
        val fwHidl = fwDirs.flatMap { d -> File(root, d).listFiles().orEmpty().toList() }
            .filter { it.isFile && (it.name.contains("hwbinder") || it.name.contains("hidlbase") || it.name.contains("hidltransport")) }
        log("audio: firmware HIDL libraries: " + (fwHidl.joinToString { "${it.parentFile.name}/${it.name} (${it.length()}b" +
            (if (has(it, symInit)) ", initWithMmapSize" else "") + (if (has(it, symReg)) ", registerPassthrough3" else "") + ")" }.ifEmpty { "none" }))
        // the libraries that carry the symbols the service links to: the firmware's, else (libhwbinder only) the engine's real one
        val hwb = fwHidl.firstOrNull { has(it, symInit) }
        val hidl = fwHidl.firstOrNull { has(it, symReg) }
        val vndkDir = kernel.ownVndkDir?.let { File(root, it) }
        val engineHwb = vndkDir?.let { File(it, "libhwbinder.so") }?.takeIf { it.isFile && has(it, symInit) }
        val roots: List<File?> = listOf(hwb ?: engineHwb, hidl)
        if (hwb == null) log("audio: no firmware library has ProcessState::initWithMmapSize" +
            (if (engineHwb != null) ", the engine's own libhwbinder.so (aemu-vndk) takes the stand-in's place" else " and the engine has none either"))
        if (hidl == null) log("audio: no firmware library has the three-string registerPassthroughServiceImplementation: the service cannot link until libhidlbase of the 15+ stack is in the engine set")
        val llndk = HashSet(listOf("libc.so", "libm.so", "libdl.so", "liblog.so", "libnativewindow.so", "libsync.so", "libvndksupport.so",
            "libEGL.so", "libGLESv1_CM.so", "libGLESv2.so", "libGLESv3.so", "libvulkan.so", "libandroid_net.so", "libbinder_ndk.so",
            "libmediandk.so", "libcgrouprc.so", "libselinux.so", "libaaudio.so", "libneuralnetworks.so"))
        for (d in listOf("system/etc", "system/system/etc", "vendor/etc")) File(root, d).listFiles().orEmpty()
            .filter { it.isFile && Regex("llndk[._]libraries([._][0-9]+)?\\.txt").matches(it.name) }
            .forEach { f -> runCatching { f.readLines().map { it.trim() }.filter { it.endsWith(".so") }.forEach { l -> llndk += l.substringAfterLast(' ') } } }
        // Added for AEmulator Plus (2026-11-01). libapexsupport.so is in the firmware's LL-NDK list, but that list only helps a
        // program whose linker has the vendor namespace (linkerconfig) - the audio service runs with the plain
        // AEMU64_LIBPATH of its own directory and the engine's VNDK copy, in "namespace (default)", which cannot see
        // /system/lib64. The firmware's libbinder.so (copied here) needs it ("library libapexsupport.so not found: needed by
        // /vendor/lib64/aemu-audio/libbinder.so", the service exits with code 1 and audioserver waits for the HAL forever),
        // so it is no longer taken for granted: the closure below copies it (and what it names) from the firmware.
        llndk.removeAll(setOf("libapexsupport.so"))
        val brought = ArrayList<String>()
        val unresolved = sortedMapOf<String, String>() // library -> the first one that names it
        val seen = HashSet<String>()
        val queue = ArrayDeque<File>()
        fun put(src: File, force: Boolean, name: String = src.name) {
            val dst = File(dir, name)
            runCatching {
                if (dst.isFile && !force && !isEngineStandIn(dst)) { queue.add(dst); return }
                if (dst.isFile && dst.length() == src.length() && dst.readBytes().contentEquals(src.readBytes())) { queue.add(dst); return }
                if (dst.isFile) dst.setWritable(true)
                src.copyTo(dst, overwrite = true)
                dst.setReadable(true, false); dst.setExecutable(true, false)
                brought += name; queue.add(dst)
            }.onFailure { log("audio: $name could not be put into /$dirRel: ${it.message}") }
        }
        // (a library named like the stand-in but carrying another name in the firmware is copied under the name the service needs)
        roots.filterNotNull().forEach { src ->
            val wanted = if (has(src, symInit) && !src.name.contains("hidlbase")) "libhwbinder.so" else src.name
            put(src, force = true, name = wanted)
            // (the engine's own old libhwbinder brings its own old libraries, from aemu-vndk, next in the path: no firmware closure for it)
            if (src === engineHwb && queue.isNotEmpty()) queue.removeLast()
        }
        // The whole set must be one stack: the service itself and the audio libraries already in the directory name libbinder,
        // libhardware, libtinyxml2... and the engine's old copies of those (aemu-vndk, next in the path) want old libcutils /
        // libutils symbols the firmware's new ones no longer export ("cannot locate symbol thread_store_get referenced by
        // aemu-vndk/libbinder.so"). So everything they name that the firmware has comes from the firmware.
        if (hwb != null) {
            File(root, "vendor/bin/hw/android.hardware.audio.service").takeIf { it.isFile }?.let { queue.add(it) }
            dir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".so") && !isEngineStandIn(it) }.forEach { queue.add(it) }
            // the passthrough impls the service dlopen()s later (device and effects factories, the primary module) and the effect
            // libraries have their own needs, e.g. "library libaudioutils.so not found: needed by android.hardware.audio.effect@7.0-impl.so"
            File(root, "vendor/lib64/hw").listFiles().orEmpty()
                .filter { it.isFile && it.name.endsWith(".so") && (it.name.startsWith("android.hardware.audio") || it.name.startsWith("audio.")) }
                .forEach { queue.add(it) }
            File(root, "vendor/lib64").listFiles().orEmpty()
                .filter { it.isFile && (it.name == "libeffects.so" || it.name == "libeffectsconfig.so") }.forEach { queue.add(it) }
        }
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (!seen.add(cur.name)) continue
            for (n in elfNeeded64(cur)) {
                if (n in llndk || n in seen) continue
                val here = File(dir, n)
                if (here.isFile && !isEngineStandIn(here)) { queue.add(here); continue }
                val src = fw(n)
                if (src == null) { // not in the firmware: the engine's VNDK directory, next in the search path
                    if (vndkDir == null || !File(vndkDir, n).isFile) unresolved.putIfAbsent(n, cur.name)
                    continue
                }
                put(src, force = false)
            }
        }
        if (brought.isNotEmpty()) log("audio: the new HIDL stack taken from the firmware into /$dirRel: ${brought.joinToString()}")
        // (a library nobody has used to vanish without a trace; now the log says which one the service will not find)
        if (unresolved.isNotEmpty()) log("audio: not found in the firmware nor in the engine's VNDK directory: " +
            unresolved.entries.joinToString { "${it.key} (needed by ${it.value})" })
    }

    /** Added for AEmulator Plus (2026-10-31). The engine's empty libhwbinder / libhidltransport stand-ins (no exports): nothing of the firmware's to keep. */
    private fun isEngineStandIn(f: File) = f.name in setOf("libhwbinder.so", "libhidltransport.so") && f.length() < 64 * 1024

    /**
     * true when the firmware ships a hwservicemanager of its own (Android 17 removed it: HIDL then only works as in-process
     * passthrough, unless the engine's hwservicemanager is in its place, see [useEngineHwServiceManager]). A file the engine
     * put there itself is not the firmware's: it has the marker next to it.
     */
    /** ColorOS 16.0.0 on API 37 (the image name is "ColorOS " + ro.build.version.oplusrom, see importer/Analyzer.kt). */
    private fun isColorOs16OnApi37() = img.api == 37 && img.name.contains("ColorOS 16.0.0")

    /** The only board AIDL declarations restored there (see restoreFirmwareAidlDeclarations): odm IPerformance and the qti perf2 HAL. */
    private val COLOROS16_AIDL_ALLOWED = setOf("vendor.oplus.hardware.performance", "vendor.qti.hardware.perf2",
        // Modified for AEmulator Plus (2026-11-19): com.android.se (persistent) adds android.se.omapi.ISecureElementService/default
        // itself; undeclared, servicemanager answers "VINTF declaration error" and the app crashed 500+ times in a loop. The service
        // is the app's own, nothing waits for a board process on it.
        "android.se.omapi")

    private fun hasHwServiceManager() = File(root, "system/bin/hwservicemanager").isFile && !File(root, ENGINE_HWSM_MARKER).isFile

    /**
     * Added for AEmulator Plus (2026-10-31). Android 17 ships no /system/bin/hwservicemanager. Its libhidl then says
     * "hwservicemanager is not supported on the device", answers every HIDL lookup from the VINTF manifest alone (the -impl
     * library is loaded into the client's own process), and every vendor program built against the older libhidl waits for
     * the property hwservicemanager.ready for ever ("Waited for hwservicemanager.ready for a second, waiting another..."),
     * while SurfaceFlinger aborts with "failed to get hwcomposer service" although the engine's composer@2.1 service runs.
     * The engine ships a small hwservicemanager of its own for this (native/guest64/37/hwservicemanager.c, built by
     * build-hwsm.sh, in the engine set as system/bin/aemu-hwservicemanager). It goes to /system/bin/hwservicemanager
     * only on Android 15, 16 and 17 (kernels 35, 36, 37: the same binary, every one has the same hwbinder front end), only on
     * a 64-bit tree, and only when the firmware has no hwservicemanager of its own (15 and 16 normally ship one, but some
     * images, e.g. Wear OS ones, do not): then init (InitPlan) starts it, HIDL works over hwbinder again and the composer is
     * declared hwbinder as it was written. A file the firmware brings is never replaced.
     * Returns true when the engine's hwservicemanager is in place.
     */
    private fun useEngineHwServiceManager(): Boolean {
        if (kernel !in ENGINE_HWSM_KERNELS || isPure32Tree(root)) return false
        val dst = File(root, "system/bin/hwservicemanager")
        val marker = File(root, ENGINE_HWSM_MARKER)
        val src = File(root, "system/bin/aemu-hwservicemanager")
        if (dst.isFile) {
            // (the marker holds the size of the file the engine put there: any other file in that place is the firmware's)
            val ours = marker.isFile && runCatching { marker.readText().trim().toLong() == dst.length() }.getOrDefault(false)
            if (!ours) {
                if (marker.isFile) marker.delete()
                log("hwservicemanager: the firmware has its own (${dst.length()} bytes), the engine's is not used")
                return false
            }
        }
        if (!src.isFile) {
            log("hwservicemanager: the engine's aemu-hwservicemanager is not in the tree (built with native/guest64/37/build-hwsm.sh), HIDL stays passthrough")
            return false
        }
        runCatching {
            if (!dst.isFile || dst.length() != src.length() || !dst.readBytes().contentEquals(src.readBytes())) {
                if (isLink(dst)) Os.remove(dst.absolutePath)
                dst.parentFile?.mkdirs()
                src.inputStream().use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
                log("hwservicemanager: this image (Android ${img.api}) has none, the engine's hwservicemanager installed (${dst.length()} bytes)")
            }
            dst.setReadable(true, false); dst.setExecutable(true, false)
            marker.parentFile?.mkdirs()
            marker.writeText(dst.length().toString())
        }.onFailure {
            log("hwservicemanager: could not be put into /system/bin: ${it.message}")
            return false
        }
        return true
    }

    /**
     * With the engine's hwservicemanager running the composer is a hwbinder service again: the declaration that
     * [useComposerPassthroughWithoutHwServiceManager] of an earlier start rewrote to passthrough (kept in
     * system/.aemu-vintf-orig as it was) goes back to the transport the manifest had.
     */
    private fun restoreComposerHwbinderDeclaration() {
        if (!kernel.treble || isPure32Tree(root)) return
        val origDir = File(root, "system/.aemu-vintf-orig")
        val seen = HashSet<String>()
        for (f in deviceManifestFiles()) {
            if (!f.isFile || !f.name.endsWith(".xml")) continue
            if (!seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) continue
            runCatching {
                val text = f.readText()
                val orig = File(origDir, f.relativeTo(root).path.replace('/', '#')).takeIf { it.isFile }?.readText()
                fun isComposerHidl(block: String) =
                    manifestHalName.find(block)?.groupValues?.get(1) == "android.hardware.graphics.composer" &&
                        manifestHalFormat.find(block)?.groupValues?.get(1) == "hidl"
                var changed = false
                val out = manifestHalBlock.replace(text) { m ->
                    // (only a declaration the earlier start changed: the saved copy of this file had it as hwbinder)
                    if (isComposerHidl(m.value) && m.value.contains("passthrough") && orig != null &&
                        manifestHalBlock.findAll(orig).any { o -> isComposerHidl(o.value) && o.value.contains("hwbinder") }) {
                        changed = true
                        m.value.replace(Regex("<transport[^>]*>[^<]*</transport>"), "<transport>hwbinder</transport>")
                    } else m.value
                }
                if (changed) {
                    f.setWritable(true); f.writeText(out); f.setReadable(true, false)
                    log("${f.relativeTo(root).path}: composer@2.1 declared hwbinder again (the engine's hwservicemanager serves it)")
                }
            }.onFailure { log("${f.name}: composer transport not restored: ${it.message}") }
        }
    }

    private val manifestHalBlock = Regex("[ \\t]*<hal\\b[^>]*>.*?</hal>[ \\t]*\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
    private val manifestHalName = Regex("<name>\\s*([^<\\s]+)\\s*</name>")
    private val manifestHalFormat = Regex("<hal\\b[^>]*\\bformat=\"([a-z]+)\"")

    private fun deviceManifestFiles(): List<File> =
        listOf("vendor/etc/vintf/manifest.xml", "system/vendor/etc/vintf/manifest.xml", "odm/etc/vintf/manifest.xml").map { File(root, it) } +
            listOf("vendor/etc/vintf/manifest", "system/vendor/etc/vintf/manifest").flatMap { File(root, it).listFiles().orEmpty().toList() }

    /** DT_NEEDED names of a 64-bit ELF file, empty when it is not one */
    private fun elfNeeded64(f: File): List<String> = runCatching {
        val b = f.readBytes()
        fun u16(o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
        fun u32(o: Int) = u16(o).toLong() or (u16(o + 2).toLong() shl 16)
        fun u64(o: Int) = u32(o) or (u32(o + 4) shl 32)
        if (b.size < 64 || b[0] != 0x7f.toByte() || b[1] != 'E'.code.toByte() || b[4] != 2.toByte()) return@runCatching emptyList<String>()
        val phoff = u64(0x20).toInt(); val phentsize = u16(0x36); val phnum = u16(0x38)
        fun fileOff(v: Long): Int? {
            for (i in 0 until phnum) {
                val ph = phoff + i * phentsize
                if (u32(ph) != 1L) continue // PT_LOAD
                val o = u64(ph + 8); val va = u64(ph + 16); val fs = u64(ph + 32)
                if (v >= va && v < va + fs) return (v - va + o).toInt()
            }
            return null
        }
        var dyn = -1; var dynSize = 0
        for (i in 0 until phnum) {
            val ph = phoff + i * phentsize
            if (u32(ph) == 2L) { dyn = u64(ph + 8).toInt(); dynSize = u64(ph + 32).toInt() } // PT_DYNAMIC
        }
        if (dyn < 0) return@runCatching emptyList<String>()
        var strtab = -1
        val needed = ArrayList<Long>()
        var q = dyn
        while (q + 16 <= dyn + dynSize && q + 16 <= b.size) {
            val tag = u64(q); val v = u64(q + 8)
            if (tag == 0L) break
            if (tag == 1L) needed += v
            if (tag == 5L) strtab = fileOff(v) ?: -1
            q += 16
        }
        if (strtab < 0) return@runCatching emptyList<String>()
        needed.map { n ->
            val st = strtab + n.toInt(); var e = st
            while (e < b.size && b[e].toInt() != 0) e++
            String(b, st, e - st, Charsets.ISO_8859_1)
        }
    }.getOrDefault(emptyList())

    /**
     * Added for AEmulator Plus (2026-10-30). Android 17 has no hwservicemanager ("HIDL: hwservicemanager is not supported on
     * the device", "HwBinder is not supported on this device"): a HIDL HAL can only be reached as a passthrough, i.e. the client
     * dlopen()s the -impl library into its own process. The engine's composer@2.1 was declared with the hwbinder transport and
     * served by vendor.hwcomposer-2-1; SurfaceFlinger asked for it with "Trying to get transport of
     * android.hardware.graphics.composer@2.1::IComposer/default without hwservicemanager", found no passthrough declaration and
     * aborted with "failed to get hwcomposer service" on every start (the board's own composer3 service cannot register either:
     * its declaration is set aside, and it needs a DRM device the guest does not have).
     * Here the composer is declared as passthrough (like the mapper already is) and the libraries its -impl names, which a
     * SurfaceFlinger linker namespace only finds under /vendor/lib64, are brought there from the engine's VNDK directory.
     */
    private fun useComposerPassthroughWithoutHwServiceManager() {
        // (only the fallback now: the engine's own hwservicemanager serves the composer over hwbinder when it is in the tree)
        if (!kernel.treble || isPure32Tree(root) || hasHwServiceManager()) return
        val impl = File(root, "vendor/lib64/hw/android.hardware.graphics.composer@2.1-impl.so")
        if (!impl.isFile) { log("composer: no composer@2.1-impl.so under vendor/lib64/hw, passthrough not set up"); return }
        val origDir = File(root, "system/.aemu-vintf-orig")
        val seen = HashSet<String>()
        for (f in deviceManifestFiles()) {
            if (!f.isFile || !f.name.endsWith(".xml")) continue
            if (!seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) continue
            runCatching {
                var changed = false
                val out = manifestHalBlock.replace(f.readText()) { m ->
                    val n = manifestHalName.find(m.value)?.groupValues?.get(1)
                    val fmt = manifestHalFormat.find(m.value)?.groupValues?.get(1)
                    if (n == "android.hardware.graphics.composer" && fmt == "hidl" && !m.value.contains("passthrough")) {
                        changed = true
                        m.value.replace(Regex("<transport[^>]*>[^<]*</transport>"), "<transport arch=\"32+64\">passthrough</transport>")
                    } else m.value
                }
                if (changed) {
                    backupOnce(f, File(origDir, f.relativeTo(root).path.replace('/', '#')))
                    f.setWritable(true); f.writeText(out); f.setReadable(true, false)
                    log("${f.relativeTo(root).path}: composer@2.1 declared as passthrough (no hwservicemanager on this release)")
                }
            }.onFailure { log("${f.name}: composer transport not changed: ${it.message}") }
        }
        // libraries: reachable from /vendor/lib64 or the platform already, else from the engine's VNDK directory
        val reach = listOf("vendor/lib64", "odm/lib64")
        val platform = listOf("system/lib64", "system_ext/lib64", "apex/com.android.runtime/lib64/bionic", "apex/com.android.runtime/lib64")
        val vndk = kernel.ownVndkDir?.let { listOf(it) }.orEmpty() + "system/vendor/lib64"
        fun find(dirs: List<String>, n: String) = dirs.map { File(root, "$it/$n") }.firstOrNull { it.isFile }
        val queue = ArrayDeque(listOf(impl, File(root, "vendor/lib64/libhwc2on1adapter.so"), File(root, "vendor/lib64/libhwc2onfbadapter.so")).filter { it.isFile })
        val done = HashSet<String>()
        val brought = ArrayList<String>(); val missing = ArrayList<String>()
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (!done.add(cur.name)) continue
            for (n in elfNeeded64(cur)) {
                if (n in done) continue
                val have = find(reach, n)
                if (have != null) { queue.add(have); continue }
                val plat = find(platform, n)
                if (plat != null && !ComposerLibs.bringable(n)) continue // the platform's own, visible through the linker config
                val src = plat ?: find(vndk, n)
                if (src == null) { if (n !in missing) missing += n; continue }
                val dst = File(root, "vendor/lib64/$n")
                runCatching {
                    dst.parentFile?.mkdirs(); src.copyTo(dst, overwrite = true)
                    dst.setReadable(true, false); dst.setExecutable(true, false)
                    brought += n; queue.add(dst)
                }.onFailure { log("composer: $n could not be put into /vendor/lib64: ${it.message}") }
            }
        }
        if (brought.isNotEmpty()) log("composer: brought into /vendor/lib64 for the passthrough impl: ${brought.joinToString()}")
        if (missing.isNotEmpty()) log("composer: libraries of composer@2.1-impl not found anywhere in the tree: ${missing.joinToString()}")
        else log("composer: every library of ${impl.name} reachable (passthrough in SurfaceFlinger)")
    }

    /**
     * Added for AEmulator Plus (2026-10-30). Kernels with manifestFragmentsAside put every fragment of the firmware's own
     * /vendor/etc/vintf/manifest away so that the engine's HAL services take the board's place. On Android 17 the board's AIDL
     * services (lights, boot, dumpstate, power.stats, usb, wifi, camera provider, clearkey drm, memtrack, the desktop EC
     * executors...) still start, because init runs their rc files, and the service manager refuses each one: "Failed to register
     * service: UNKNOWN_ERROR", "Status(-3, EX_ILLEGAL_ARGUMENT): 'VINTF declaration error.'", exit 134, restart loop. Their
     * declarations come back here, as aemu-fw-*.xml fragments ("aemu-" is a name the kernel keeps), AIDL only, and without
     * any HAL that the engine declares itself or serves another way (a second declaration would make VINTF refuse the whole
     * device manifest), nor the graphics ones (composer3 declared makes SurfaceFlinger wait for the board's DRM composer) and
     * the secure-world ones (trusty gatekeeper, keymint, secretkeeper, weaver, authsecret, oemlock), which cannot work here.
     */
    private fun restoreFirmwareAidlDeclarations() {
        // Modified for AEmulator Plus (2026-11-19): the hwservicemanager gate stays. ColorOS 16.0.0 on API 37 passes it, but only
        // gets back the declarations in COLOROS16_AIDL_ALLOWED. Restoring all ~130 of the board's was tried and broke the boot:
        // a declared AIDL service nothing serves (power.stats, sharedsecret, qhcp...) is waited on by system_server's main thread
        // until the watchdog kills it after 65 s. What the first failing log shows is the performance HALs refused with
        // "Status(-3, EX_ILLEGAL_ARGUMENT)" (exit 134, restart loop) while SystemUI and mediaserver waited for IPerformance.
        if (!kernel.treble || !kernel.manifestFragmentsAside || isPure32Tree(root)) return
        val only: Set<String>? = if (hasHwServiceManager()) {
            if (!isColorOs16OnApi37()) return
            COLOROS16_AIDL_ALLOWED
        } else null
        val parkedDir = File(root, "system/.aemu-parked")
        val parked = parkedDir.listFiles().orEmpty().filter {
            it.isFile && it.name.endsWith(".xml") &&
                (it.name.startsWith("vendor#etc#vintf#manifest#") || it.name.startsWith("odm#etc#vintf#manifest#")) &&
                // (our own earlier output that got parked: restored again it would declare every HAL twice, as aemu-fw-aemu-fw-*)
                !it.name.substringAfterLast('#').startsWith("aemu-fw-")
        }
        for (dir in listOf("odm/etc/vintf/manifest", "vendor/etc/vintf/manifest")) File(root, dir).listFiles().orEmpty()
            .filter { it.name.startsWith("aemu-fw-aemu-fw-") }.forEach { it.delete() }
        // the engine's HIDL light HAL (passthrough, nothing can reach it on this release) would shadow the board's AIDL ILights,
        // which is what LightsService of 17 asks for: the HIDL declaration goes when the board has an AIDL one to bring back
        val boardAidlLight = parked.any { pf ->
            runCatching {
                manifestHalBlock.findAll(pf.readText()).any { m ->
                    manifestHalName.find(m.value)?.groupValues?.get(1) == "android.hardware.light" && manifestHalFormat.find(m.value)?.groupValues?.get(1) == "aidl"
                }
            }.getOrDefault(false)
        }
        if (boardAidlLight && only == null) for (f in deviceManifestFiles()) {
            if (!f.isFile || !f.name.endsWith(".xml") || f.name.startsWith("aemu-fw-")) continue
            runCatching {
                var dropped = false
                val out = manifestHalBlock.replace(f.readText()) { m ->
                    if (manifestHalName.find(m.value)?.groupValues?.get(1) == "android.hardware.light" && manifestHalFormat.find(m.value)?.groupValues?.get(1) == "hidl") {
                        dropped = true; ""
                    } else m.value
                }
                if (dropped) {
                    backupOnce(f, File(File(root, "system/.aemu-vintf-orig"), f.relativeTo(root).path.replace('/', '#')))
                    f.setWritable(true); f.writeText(out); f.setReadable(true, false)
                    log("${f.relativeTo(root).path}: engine HIDL light declaration dropped (the board's AIDL lights HAL is declared)")
                }
            }
        }
        val engineNames = HashSet<String>()
        for (f in deviceManifestFiles()) {
            if (!f.isFile || f.name.startsWith("aemu-fw-")) continue
            runCatching { manifestHalBlock.findAll(f.readText()).forEach { m -> manifestHalName.find(m.value)?.groupValues?.get(1)?.let { engineNames += it } } }
        }
        val deny = setOf(
            "android.hardware.graphics.composer3", "android.hardware.graphics.composer", "android.hardware.graphics.allocator",
            "android.hardware.graphics.mapper", "mapper", "android.hardware.power", "android.hardware.audio.core",
            "android.hardware.audio.core.sounddose", "android.hardware.audio.effect", "android.hardware.audio",
            "android.hardware.security.keymint", "android.hardware.security.secretkeeper", "android.hardware.security.authgraph",
            "android.hardware.gatekeeper", "android.hardware.weaver", "android.hardware.authsecret", "android.hardware.oemlock",
            "android.hardware.keymaster", "android.hardware.health", "android.hardware.sensors", "android.hardware.drm",
            "android.hardware.media.omx", "android.hardware.configstore",
            // Modified for AEmulator Plus (2026-10-31): the board's AIDL sound trigger HAL (Qualcomm, soundtrigger3) needs the DSP and
            // has no service in the tree. Declared, it makes SoundTriggerMiddlewareService of system_server block its main thread
            // in ServiceManager.waitForService() until the watchdog kills system_server after 65 s (boot loop). The engine's own
            // HIDL sound trigger host (aemu-soundtrigger) is the only one that may be declared.
            // (2026-11-19: or the engine's own soundtrigger3 stand-in service, which has a manifest of its own and is left alone
            // by this list: "a name the engine declares as well is left to the engine", see engineNames.)
            "android.hardware.soundtrigger3") + parkedHalPackages()
        val written = ArrayList<String>()
        for (pf in parked) {
            runCatching {
                val kept = StringBuilder()
                val names = ArrayList<String>()
                for (m in manifestHalBlock.findAll(pf.readText())) {
                    val n = manifestHalName.find(m.value)?.groupValues?.get(1) ?: continue
                    val fmt = manifestHalFormat.find(m.value)?.groupValues?.get(1)
                    if (fmt != "aidl") continue
                    if (only != null && n !in only) continue
                    if (n in deny || n.startsWith("vendor.qti.hardware.display.")) continue
                    // a name the engine declares as well (other format included) is left to the engine
                    if (n in engineNames) continue
                    if (n in names) continue
                    names += n; kept.append(m.value.trimEnd()).append('\n')
                }
                val dstDir = File(root, if (pf.name.startsWith("odm#")) "odm/etc/vintf/manifest" else "vendor/etc/vintf/manifest")
                val dst = File(dstDir, "aemu-fw-" + pf.name.substringAfterLast('#'))
                if (names.isEmpty()) { if (dst.isFile) dst.delete(); return@runCatching }
                val xml = "<manifest version=\"1.0\" type=\"device\">\n$kept</manifest>\n"
                if (!dst.isFile || dst.readText() != xml) {
                    dstDir.mkdirs(); dst.writeText(xml); dst.setReadable(true, false)
                    written += "${dst.name}(${names.joinToString(",") { it.removePrefix("android.hardware.") }})"
                }
            }.onFailure { log("${pf.name}: board AIDL declarations not restored: ${it.message}") }
        }
        if (written.isNotEmpty()) log("vintf: board AIDL declarations restored for the board's own services: ${written.joinToString("; ")}")
    }

    /**
     * Added for AEmulator Plus (2026-11-19). ColorOS keeps the apps of its my_product / my_stock / my_region ... partitions
     * (Google's setup wizard, Phonesky, GSF, the package installer) together with their privileged-permission allowlists in
     * /my_<part>/etc/permissions. This framework's SystemConfig reads only /system, /product, /system_ext, /vendor, /odm and
     * the APEXes, so the allowlists were never seen: "Privileged permission MANAGE_USERS ... not in privileged permission
     * allowlist", and the setup wizard died in onCreate on UserManager.getUserInfo / getDataNetworkTypeForSubscriber in a loop.
     * Every privapp allowlist of those partitions is copied as aemu-my-<part>-<name>.xml into product/ and system/ etc/permissions
     * (an app of a my_* partition is judged by the product list or the system one, depending on the framework's partition flags).
     */
    private fun mirrorMyPartitionPermissions() {
        val parts = root.listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith("my_") }.sortedBy { it.name }
        if (parts.isEmpty()) return
        val dsts = listOf("product/etc/permissions", "system/etc/permissions").map { File(root, it) }
        val want = HashMap<String, String>()
        for (p in parts) for (f in File(p, "etc/permissions").listFiles().orEmpty().sortedBy { it.name }) {
            if (!f.isFile || !f.name.endsWith(".xml")) continue
            val xml = runCatching { f.readText() }.getOrNull() ?: continue
            if (!xml.contains("<privapp-permissions")) continue
            want["aemu-my-${p.name.removePrefix("my_")}-${f.name}"] = xml
        }
        var n = 0
        for (d in dsts) {
            if (!d.isDirectory) continue
            // files of an earlier boot that no longer have a source go
            d.listFiles().orEmpty().filter { it.name.startsWith("aemu-my-") && it.name !in want }.forEach { it.delete() }
            for ((name, xml) in want) {
                val dst = File(d, name)
                if (dst.isFile && runCatching { dst.readText() == xml }.getOrDefault(false)) continue
                dst.writeText(xml); dst.setReadable(true, false); n++
            }
        }
        if (n > 0) log("permissions: ${want.size} privapp allowlists of ${parts.joinToString(",") { it.name }} copied to product/ and system/ etc/permissions")
    }

    private val FRAG_COMPOSER2 = "aemu.graphics.composer2.xml"

    /**
     * A 32-bit-only Qualcomm Wear OS 4 firmware (Android 13) declares only vendor.qti.hardware.display.composer@3.0, served by
     * vendor.qti.hardware.display.composer-service (SDM). It needs the display hardware, dies at start, and SurfaceFlinger
     * aborts ("failed to get hwcomposer service"). The engine's 32-bit composer@2.1 service and passthrough impl
     * (native/composer32, engines/n64-33/arm32) over its hwcomposer.default.so take its place: the board's service goes
     * aside, its declarations are dropped, composer@2.1 is declared in a fragment.
     *
     * Only when the tree has the engine's 32-bit service, its impl and the HWC module: without them nothing is changed,
     * the board's composer stays what it was.
     */
    private fun useEngineComposerOnPure32() {
        if (!kernel.treble || !isPure32Tree(root)) { undoEngineComposer(); return }
        // Modified for AEmulator Plus (2026-10-27): the engine's composer is used on every pure-32-bit treble firmware,
        // no longer only on a Pixel Watch 2 (model check removed).
        fun is32BitElf(f: File) = runCatching {
            f.inputStream().use { i -> ByteArray(5).also { i.read(it) }.let { h -> h[0] == 0x7f.toByte() && h[1] == 'E'.code.toByte() && h[4] == 1.toByte() } }
        }.getOrDefault(false)
        val svc = listOf("vendor/bin/hw", "system/vendor/bin/hw").map { File(root, "$it/android.hardware.graphics.composer@2.1-service") }
            .firstOrNull { it.isFile } ?: run {
                // Modified for AEmulator Plus (2026-10-28): no engine service in the tree (the kernel's layer ships none):
                // say so and take back anything an earlier start did, instead of leaving without a word
                undoEngineComposer()
                log("composer: the engine's composer@2.1 service is not in the tree, the board's stays")
                return
            }
        val libDirs = listOf("vendor/lib/hw", "system/vendor/lib/hw")
        fun hasLib(n: String) = libDirs.any { File(root, "$it/$n").isFile }
        if (!is32BitElf(svc) || !hasLib("android.hardware.graphics.composer@2.1-impl.so") || !hasLib("hwcomposer.default.so")) {
            undoEngineComposer()
            log("composer: the engine's 32-bit composer@2.1 is incomplete in the tree, the board's stays")
            return
        }
        // Modified for AEmulator Plus (2026-10-30): the service dlopens android.hardware.graphics.composer@2.1.so (and the impl needs
        // mapper@2.0/3.0/4.0, graphics.common) by name from the vendor namespace; a firmware that keeps them in /system/lib or its
        // VNDK directories made it die at start ("library ... not found", exit 139). Bring them into /vendor/lib.
        runCatching { ComposerLibs.complete(root, log) }.onFailure { log("composer: library check failed: ${it.message}") }
        // Modified for AEmulator Plus (2026-10-27): the board's own android.hardware.graphics.composer declaration goes too.
        // A Wear OS 3 board (Android 11, e.g. Hublot BBe / r11) already declares composer@2.1 IComposer/default next to the
        // qti one; the fragment below then declares it a second time, VINTF refuses the device manifest ("Cannot add manifest
        // fragment .../aemu.graphics.composer2.xml: HAL "android.hardware.graphics.composer" has a conflict"), hwservicemanager
        // can no longer tell which HALs may register, and every HIDL/AIDL service of the guest aborts in registerAsService()
        // (-2147483648): audio, health, lights, NFC, wifi, cas, drm, keystore, then SurfaceFlinger. The fragment is the only
        // composer declaration left, whatever version the board had.
        // Modified for AEmulator Plus (2026-10-28): android.hardware.graphics.composer3 (the AIDL composer, e.g. Wear OS 4's
        // vendor.qti.hardware.display.composer-service-low-ram.xml: composer3@2) goes too. SurfaceFlinger of Android 14 asks the
        // service manager whether IComposer/default is DECLARED as an AIDL service before it looks at HIDL; while the board's
        // declaration stands it waits for that service for ever ("Waited one second for
        // android.hardware.graphics.composer3.IComposer/default") even though the engine's composer@2.1 is registered, never
        // registers SurfaceFlingerAIDL, and system_server's DisplayManagerService then blocks in getCompositionColorSpaces
        // (watchdog: "Blocked in handler on main thread"). The board's AIDL composer is set aside below, so nothing serves it.
        val gone = setOf("vendor.qti.hardware.display.composer", "vendor.display.config", "android.hardware.graphics.composer",
            "android.hardware.graphics.composer3")
        val hal = Regex("[ \\t]*<hal\\b[^>]*>.*?</hal>[ \\t]*\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
        val name = Regex("<name>\\s*([^<\\s]+)\\s*</name>")
        val origDir = File(root, "system/.aemu-vintf-orig")
        val monolithic = listOf("vendor/etc/vintf/manifest.xml", "system/vendor/etc/vintf/manifest.xml", "odm/etc/vintf/manifest.xml")
        val fragDirs = listOf("vendor/etc/vintf/manifest", "system/vendor/etc/vintf/manifest")
        val seen = HashSet<String>()
        for (f in fragDirs.flatMap { File(root, it).listFiles().orEmpty().toList() } + monolithic.map { File(root, it) }) {
            if (!f.isFile || !f.name.endsWith(".xml") || f.name == FRAG_COMPOSER2) continue
            if (!seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) continue
            runCatching {
                val removed = ArrayList<String>()
                val out = hal.replace(f.readText()) { m ->
                    val n = name.find(m.value)?.groupValues?.get(1)
                    if (n != null && n in gone) { removed += n; "" } else m.value
                }
                if (removed.isNotEmpty()) {
                    backupOnce(f, File(origDir, f.relativeTo(root).path.replace('/', '#')))
                    f.setWritable(true); f.writeText(out); f.setReadable(true, false)
                    log("${f.relativeTo(root).path}: board composer declaration dropped: ${removed.distinct().joinToString()}")
                }
            }.onFailure { log("${f.name}: composer declarations not checked: ${it.message}") }
        }
        val xml = """<manifest version="1.0" type="device">
    <hal format="hidl">
        <name>android.hardware.graphics.composer</name>
        <transport>hwbinder</transport>
        <version>2.1</version>
        <interface><name>IComposer</name><instance>default</instance></interface>
    </hal>
</manifest>
"""
        val dst = File(root, "vendor/etc/vintf/manifest/$FRAG_COMPOSER2")
        dst.parentFile?.mkdirs()
        if (!dst.isFile || dst.readText() != xml) { dst.writeText(xml); dst.setReadable(true, false); log("${dst.name}: composer@2.1 declared (32-bit firmware, the engine's composer)") }
        // the board's composer could not register any more (its HALs are no longer declared) and dies at start: aside
        for (d in listOf("vendor/bin/hw", "system/vendor/bin/hw")) {
            val q = File(root, "$d/vendor.qti.hardware.display.composer-service")
            if (!q.isFile) continue
            val park = File(root, "system/.aemu-parked/${q.relativeTo(root).path.replace('/', '#')}")
            park.parentFile?.mkdirs(); park.delete()
            if (q.renameTo(park)) log("${q.name}: set aside (replaced by the engine's composer@2.1)")
        }
    }

    /**
     * Modified for AEmulator Plus (2026-10-27). Takes back what an earlier start (or an earlier build of the app, which put the
     * engine's composer on every 32-bit firmware) did for useEngineComposerOnPure32(): the aemu.graphics.composer2.xml fragment
     * is deleted and the board's composer service that was set aside comes back. The board's own manifest declarations are
     * restored by dropHalsWithoutService() (from system/.aemu-vintf-orig), which runs first; without this the stale fragment
     * declares android.hardware.graphics.composer a second time and VINTF refuses the whole device manifest ("Cannot add
     * manifest fragment .../aemu.graphics.composer2.xml: HAL \"android.hardware.graphics.composer\" has a conflict"), after
     * which every HIDL/AIDL service of the guest aborts in registerAsService() (-2147483648).
     */
    private fun undoEngineComposer() {
        for (d in listOf("vendor/etc/vintf/manifest", "system/vendor/etc/vintf/manifest")) {
            val frag = File(root, "$d/$FRAG_COMPOSER2")
            if (frag.isFile || isLink(frag)) {
                if (frag.delete()) log("${frag.relativeTo(root).path}: removed (the board's own composer declaration is used)")
            }
        }
        for (d in listOf("vendor/bin/hw", "system/vendor/bin/hw")) {
            val q = File(root, "$d/vendor.qti.hardware.display.composer-service")
            if (q.isFile || isLink(q)) continue
            val park = File(root, "system/.aemu-parked/${q.relativeTo(root).path.replace('/', '#')}")
            if (!park.isFile) continue
            q.parentFile?.mkdirs()
            if (park.renameTo(q)) log("${q.name}: put back (the board's composer is used)")
        }
    }

    /**
     * Modified for AEmulator Plus (2026-10-28). A 32-bit-only Wear OS 4 firmware (Pixel Watch, android.hardware.vibrator-service.eos
     * over the Cirrus cs40l26 haptic driver) has a vibrator HAL that only works with that chip: it looks for the driver's input
     * device ("Retry #n to search in 1 input devices", ten times, ~10 s), finds none, registers IVibrator/default anyway with
     * no file descriptors ("Fail to get an input event with name (null)", "Failed to set the gain to 0 (9): Bad file
     * descriptor") and dies with a signal in the first call (BootAnimation's vibratorOn: "Status(-4, EX_NULL_POINTER)", exit
     * 139). Before that, with its impl library set aside by sanitize(), the program did not even link ("CANNOT LINK
     * EXECUTABLE ... library android.hardware.vibrator-impl.eos.so not found") and system_server waited for
     * android.hardware.vibrator.IVibrator/default for ever, because the VINTF manifest still declares it.
     * There is no haptic hardware in the guest, so a vendor's program of this kind goes aside and its declaration is taken out of the manifests:
     * the framework then sees no vibrator HAL and reports no vibrator, which it handles, instead of waiting or crashing.
     * Runs on every start (after dropHalsWithoutService(), which puts the stock fragments back first).
     */
    private fun disableHardwareVibratorHalOfPure32() {
        if (!kernel.treble || !isPure32Tree(root)) return
        // only a vendor's own HAL (android.hardware.vibrator-service.eos, ...-cs40l26, ...): AOSP's reference services
        // (.default, .example) drive no chip and are left alone, as is any HIDL vibrator HAL
        val vendorBin = Regex("^android\\.hardware\\.vibrator-service\\.(?!(default|example)$).+$")
        val bin = vendorBin
        val seen = HashSet<String>()
        var parked = 0
        for (d in listOf("vendor/bin/hw", "system/vendor/bin/hw", "odm/bin/hw")) File(root, d).listFiles()?.forEach { f ->
            if (!bin.matches(f.name) || (!f.isFile && !isLink(f))) return@forEach
            if (!seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) return@forEach
            if (parkFile(f)) { parked++; log("${f.name}: set aside (no haptic hardware in the guest; it dies on its first call)") }
        }
        // (an earlier start may have set it aside already: the declaration is still dropped)
        val parkedBefore = File(root, "system/.aemu-parked").list().orEmpty().any { bin.matches(it.substringAfterLast('#')) }
        if (parked == 0 && !parkedBefore) return
        val fragDirs = listOf("vendor/etc/vintf/manifest", "system/vendor/etc/vintf/manifest")
        val origDir = File(root, "system/.aemu-vintf-orig")
        val hal = Regex("[ \\t]*<hal\\b[^>]*>.*?</hal>[ \\t]*\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
        val name = Regex("<name>\\s*android\\.hardware\\.vibrator\\s*</name>")
        val done = HashSet<String>()
        val files = listOf("vendor/etc/vintf/manifest.xml", "vendor/manifest.xml", "system/vendor/manifest.xml", "system/vendor/etc/vintf/manifest.xml")
            .map { File(root, it) } +
            fragDirs.flatMap { d -> File(root, d).listFiles()?.filter { it.name.endsWith(".xml") }.orEmpty() }
        for (f in files) {
            if (!f.isFile || !done.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) continue
            runCatching {
                val text = f.readText()
                var removed = 0
                val out = hal.replace(text) { m -> if (name.containsMatchIn(m.value)) { removed++; "" } else m.value }
                if (removed > 0) {
                    if (f.parentFile?.relativeTo(root)?.path in fragDirs) backupOnce(f, File(origDir, f.relativeTo(root).path.replace('/', '#')))
                    f.setWritable(true)
                    f.writeText(out)
                    log("${f.relativeTo(root).path}: vibrator HAL declaration dropped")
                }
            }.onFailure { log("${f.name}: vibrator declaration not checked: ${it.message}") }
        }
    }

    private val FRAG_KEYMASTER3 = "aemu.keymaster3.xml"
    private val FRAG_WIFI_SUPPLICANT = "aemu.wifi.supplicant.xml"

    /**
     * Added for AEmulator Plus (2026-10-31). Android 9 (API 28) and older read only the monolithic device manifest
     * (/vendor/etc/vintf/manifest.xml, or the legacy /vendor/manifest.xml); the /vendor/etc/vintf/manifest/ fragment directory
     * (vintf_fragments) is an Android 10 feature and is ignored there. The aemu.keymaster3.xml / aemu.graphics.gralloc2.xml
     * fragments therefore declared nothing: after the board's keymaster@3.0 and allocator/mapper entries were dropped,
     * hwservicemanager answered "Cannot find entry android.hardware.keymaster@3.0::IKeymasterDevice/default" and
     * "...graphics.mapper@2.0::IMapper/default in either framework or device manifest", keystore aborted ("Check failed: device
     * Failed to get service") and SurfaceFlinger aborted ("failed to create composer client"), on every start.
     * The same declaration is put into the monolithic manifest(s) too, once (idempotent, runs on every start).
     */
    private fun declareInMonolithicManifests(halName: String, halXml: String) {
        // Fix 2026-11-07: Android 10+ (API 29) reads the monolithic manifest AND the fragment directory, so the same HAL in both is
        // a VINTF conflict ("HAL ... has a conflict: Conflicting major version: 3.0 (from /vendor/etc/vintf/manifest.xml) vs. 3.0
        // (from .../aemu.keymaster3.xml)"): hwservicemanager then cannot read the device manifest at all and every HAL lookup fails.
        // From API 29 the fragment alone is enough; a copy an earlier start put into the monolithic manifest is taken out again.
        if (img.api >= 29) {
            for (rel in listOf("vendor/etc/vintf/manifest.xml", "system/vendor/etc/vintf/manifest.xml", "odm/etc/vintf/manifest.xml")) {
                val f = File(root, rel)
                if (!f.isFile) continue
                runCatching {
                    val text = f.readText()
                    if (!text.contains(halXml)) return@runCatching
                    f.setWritable(true); f.writeText(text.replace(halXml, "")); f.setReadable(true, false)
                    log("$rel: $halName declaration of the engine removed (the fragment declares it, Android ${img.api} reads both)")
                }.onFailure { log("$rel: $halName declaration not removed: ${it.message}") }
            }
            return
        }
        val seenM = HashSet<String>()
        val nameRe = Regex("<name>\\s*" + Regex.escape(halName) + "\\s*</name>")
        for (rel in listOf("vendor/etc/vintf/manifest.xml", "system/vendor/etc/vintf/manifest.xml", "odm/etc/vintf/manifest.xml")) {
            val f = File(root, rel)
            if (!f.isFile || !seenM.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) continue
            runCatching {
                val text = f.readText()
                if (nameRe.containsMatchIn(text)) return@runCatching
                val at = text.lastIndexOf("</manifest>")
                if (at < 0) return@runCatching
                f.setWritable(true); f.writeText(text.substring(0, at) + halXml + text.substring(at)); f.setReadable(true, false)
                log("$rel: $halName declared in the monolithic manifest (the fragment directory is not read before Android 10)")
            }.onFailure { log("$rel: $halName declaration not added: ${it.message}") }
        }
    }

    /**
     * Modified for AEmulator Plus (2026-10-28): the device manifest of a firmware can be a per-SKU file next to the
     * fragment directory (Xiaomi Watch 2 Pro: /vendor/etc/vintf/manifest_monaco.xml, which libvintf reads and in which
     * the QSEE gatekeeper/KeyMint are declared). The fixes that drop declarations only looked at manifest.xml and the
     * fragment directories, so the declaration stayed and gatekeeperd waited for IGatekeeper/default for ever.
     */
    private fun skuManifests(): List<File> =
        listOf("vendor/etc/vintf", "system/vendor/etc/vintf", "odm/etc/vintf").flatMap { d ->
            File(root, d).listFiles()?.filter { it.isFile && it.name.startsWith("manifest_") && it.name.endsWith(".xml") }?.sortedBy { it.name }.orEmpty()
        }

    /**
     * Modified for AEmulator Plus (2026-10-25). A 32-bit-only Qualcomm Treble firmware (Wear OS 3, Android 11) has no
     * keymaster or gatekeeper that can run here: its services (android.hardware.keymaster@4.0-service-qti,
     * android.hardware.gatekeeper@1.0-service-qti) and the -impl-qti passthrough libraries talk to the secure world
     * through /dev/qseecom, which the phone does not give the guest. They start, never register, and the manifest
     * still promises them, so keystore and gatekeeperd wait for them for ever in getService()
     * ("Waited one second for android.hardware.keymaster@4.0::IKeymasterDevice/default" / "...gatekeeper@1.0::IGatekeeper").
     *
     * Gatekeeper: the QSEE service and impl go aside and the declaration is taken out of the device manifests, so
     * getService() answers at once and gatekeeperd uses what it has without a hardware device.
     * Keymaster: the same for the QSEE service/impl and the 4.0 declaration, and the engine's 32-bit software keymaster 3.0
     * host (engines/n64-<api>/arm32, started by its own rc as keymaster-3-0) is declared in a fragment instead, which keystore
     * of 11 uses through its 3.0 wrapper when no 4.0 instance is declared.
     *
     * Only when the tree has the QSEE programs (a firmware with the AOSP software keymaster keeps it), and runs on
     * every start like disableTeeKeyMint(): a manifest that comes back is edited again.
     */
    private fun useSoftwareKeymasterOnPure32() {
        if (!kernel.treble || !isPure32Tree(root)) return
        val binDirs = listOf("vendor/bin/hw", "system/vendor/bin/hw", "odm/bin/hw")
        val libDirs = listOf("vendor/lib/hw", "system/vendor/lib/hw", "odm/lib/hw")
        // Modified for AEmulator Plus (2026-10-28): Wear OS 4 (Android 14) ships the AIDL gatekeeper without a version in the
        // name (android.hardware.gatekeeper-service-qti). It needs /dev/qseecom like the HIDL one, never registers, and the
        // manifest still declares IGatekeeper/default, so gatekeeperd waits for it for ever, never registers
        // "android.service.gatekeeper.IGateKeeperService" and system_server dies in BiometricService ("Gatekeeper service
        // not available", zygote exit 137).
        val qseeBin = Regex("^android\\.hardware\\.(keymaster|gatekeeper)(@[0-9.]+)?-service[.-]qti$")
        val qseeLib = Regex("^android\\.hardware\\.(keymaster|gatekeeper)(@[0-9.]+)?-impl[.-]qti\\.so$")
        // Modified for AEmulator Plus (2026-10-26): a Samsung/Exynos Wear OS 3 firmware (Pixel Watch, r11btwifi) has no
        // "-qti" programs but a TEE-backed keymaster of its own: android.hardware.keymaster@4.0_tee-service (Trustonic).
        // It cannot start here (its libkeymaster4.so names keymaster::PureSoftKeymasterContext(keymaster_security_level_t),
        // which the keymaster libraries the guest can load do not define: "CANNOT LINK EXECUTABLE ... cannot locate symbol")
        // and, like the QSEE ones, it needs a secure world the guest does not have. Because nothing here matched it, the
        // firmware's 4.0 declaration stayed (so the 3.0 host was never declared: "Service android.hardware.keymaster@3.0::
        // IKeymasterDevice/default must be in VINTF manifest in order to register/get", registerAsService failed) and its
        // gatekeeper (a passthrough with no module to open) aborted: "Unable to open GateKeeper HAL".
        // Added for AEmulator Plus (2026-11-07): the same for an Amlogic firmware (Android TV 11 box, ADT-3):
        // android.hardware.keymaster@4.0-service.amlogic is a TEE keymaster too (its libkeymaster4.so names
        // keymaster::PureSoftKeymasterContext(keymaster_security_level_t) and the linker stops: "CANNOT LINK EXECUTABLE
        // ... cannot locate symbol"), it has no secure world to talk to here, and its 4.0 declaration kept the engine's
        // 3.0 host from being declared ("Service android.hardware.keymaster@3.0::IKeymasterDevice/default must be in
        // VINTF manifest in order to register/get", "aemu-keymaster-host: registerAsService failed"), so keystore waited
        // for keymaster@4.0 for ever ("Waited one second for android.hardware.keymaster@4.0::IKeymasterDevice/default").
        val teeBin = Regex("^android\\.hardware\\.(keymaster|gatekeeper)@[0-9.]+(?:[_-]tee-service(\\..*)?|-service\\.amlogic)$")
        val teeLib = Regex("^android\\.hardware\\.(keymaster|gatekeeper)@[0-9.]+-impl[._-](tee|amlogic)\\.so$")
        val plainGatekeeperBin = Regex("^android\\.hardware\\.gatekeeper@[0-9.]+-service$")
        val parkedDir = File(root, "system/.aemu-parked")
        fun park(f: File, why: String): Boolean {
            val dst = File(parkedDir, f.relativeTo(root).path.replace('/', '#'))
            dst.parentFile?.mkdirs()
            if (dst.exists() || isLink(dst)) dst.delete()
            return f.renameTo(dst).also { if (it) log("${f.name}: set aside ($why)") }
        }
        var qsee = false
        var tee = false
        val seen = HashSet<String>()
        for (d in binDirs) File(root, d).listFiles()?.forEach { f ->
            val isTee = teeBin.matches(f.name)
            if (!(qseeBin.matches(f.name) || isTee) || (!f.isFile && !isLink(f))) return@forEach
            if (!seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) return@forEach
            qsee = true; if (isTee) tee = true
            park(f, if (isTee) "it needs the TEE, which the guest does not have" else "it needs the secure world (/dev/qseecom)")
        }
        for (d in libDirs) File(root, d).listFiles()?.forEach { f ->
            val isTee = teeLib.matches(f.name)
            if (!(qseeLib.matches(f.name) || isTee) || (!f.isFile && !isLink(f))) return@forEach
            if (!seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) return@forEach
            qsee = true; if (isTee) tee = true
            park(f, "it waits for the secure world for ever")
        }
        // an earlier start may have set them aside already: that is still a QSEE / TEE firmware
        val parkedNames = parkedDir.list().orEmpty().map { it.substringAfterLast('#') }
        if (!qsee) qsee = parkedNames.any { n -> qseeBin.matches(n) || qseeLib.matches(n) || teeBin.matches(n) || teeLib.matches(n) }
        if (!tee) tee = parkedNames.any { n -> teeBin.matches(n) || teeLib.matches(n) }
        // A TEE firmware's gatekeeper is the plain passthrough service over a vendor module for the TEE: with no module
        // HIDL_FETCH_IGatekeeper aborts ("Unable to open GateKeeper HAL", exit 134) on every start. It goes aside too; its
        // declaration is dropped below (qsee is set), so gatekeeperd falls back to its software GateKeeper.
        if (tee) for (d in binDirs) File(root, d).listFiles()?.forEach { f ->
            if (!plainGatekeeperBin.matches(f.name) || (!f.isFile && !isLink(f))) return@forEach
            if (!seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) return@forEach
            park(f, "its gatekeeper module needs the TEE, there is none here")
        }
        // Modified for AEmulator Plus (2026-10-25): a firmware that ships no keymaster of its own at all (MediaTek's Google
        // TV Streamer: KeyMint over a TEE only, which disableTeeKeyMint() sets aside) has no QSEE programs either, but
        // keystore2 still needs a keymaster to wrap (its km_compat path asks hwservicemanager for keymaster@4.0/3.0).
        // Where the engine's software host is installed (TreeFixer's file step) it is declared by the fragment below; the
        // gatekeeper of such a firmware is its own and stays.
        val hostThere = binDirs.any { File(root, "$it/android.hardware.keymaster@3.0-service").isFile } &&
            (libDirs + listOf("vendor/lib")).any { File(root, "$it/android.hardware.keymaster@3.0-impl.so").isFile }
        if (!qsee && !hostThere) return
        // (no secure world: only where the firmware declares no keymaster of its own beyond 3.0, i.e. nothing real to replace)
        if (!qsee) {
            val kmHal = Regex("<hal\\b[^>]*>(?:(?!</hal>).)*?<name>\\s*android\\.hardware\\.keymaster\\s*</name>.*?</hal>", RegexOption.DOT_MATCHES_ALL)
            val ver = Regex("<version>\\s*([0-9.]+)\\s*</version>")
            val own = (listOf("vendor/etc/vintf/manifest.xml", "vendor/manifest.xml", "system/vendor/manifest.xml", "system/vendor/etc/vintf/manifest.xml", "odm/etc/vintf/manifest.xml") +
                listOf("vendor/etc/vintf/manifest", "system/vendor/etc/vintf/manifest", "odm/etc/vintf/manifest").flatMap { d -> File(root, d).list().orEmpty().filter { it.endsWith(".xml") && it != FRAG_KEYMASTER3 }.map { "$d/$it" } })
                .map { File(root, it) }.filter { it.isFile }
                .any { f -> runCatching { kmHal.findAll(f.readText()).any { m -> ver.findAll(m.value).any { !it.groupValues[1].startsWith("3.") } } }.getOrDefault(false) }
            if (own) return
        }
        if (!hostThere) log("keymaster: the engine has no 32-bit software keymaster for this release; keystore will have no keymaster")
        val gone = HashSet<String>().apply { if (qsee) add("android.hardware.gatekeeper"); if (hostThere) add("android.hardware.keymaster") }
        val hal = Regex("[ \\t]*<hal\\b[^>]*>.*?</hal>[ \\t]*\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
        val name = Regex("<name>\\s*([^<\\s]+)\\s*</name>")
        val files = listOf("vendor/etc/vintf/manifest.xml", "vendor/manifest.xml", "system/vendor/manifest.xml", "system/vendor/etc/vintf/manifest.xml",
            "odm/etc/vintf/manifest.xml").map { File(root, it) } + skuManifests() +
            listOf("vendor/etc/vintf/manifest", "system/vendor/etc/vintf/manifest", "odm/etc/vintf/manifest").flatMap { d ->
                File(root, d).listFiles()?.filter { it.name.endsWith(".xml") && it.name != FRAG_KEYMASTER3 }.orEmpty()
            }
        val seenXml = HashSet<String>()
        for (f in files) {
            if (!f.isFile || !seenXml.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) continue
            runCatching {
                val removed = ArrayList<String>()
                val out = hal.replace(f.readText()) { m ->
                    val n = name.find(m.value)?.groupValues?.get(1)
                    if (n != null && n in gone) { removed += n; "" } else m.value
                }
                if (removed.isNotEmpty()) {
                    f.setWritable(true); f.writeText(out); f.setReadable(true, false)
                    log("${f.relativeTo(root).path}: declarations dropped (${removed.distinct().joinToString()}; no secure world here)")
                }
            }.onFailure { log("${f.name}: keymaster/gatekeeper declarations not checked: ${it.message}") }
        }
        if (!hostThere) return
        val xml = """<manifest version="1.0" type="device">
    <hal format="hidl">
        <name>android.hardware.keymaster</name>
        <transport>hwbinder</transport>
        <version>3.0</version>
        <interface><name>IKeymasterDevice</name><instance>default</instance></interface>
    </hal>
</manifest>
"""
        val dst = File(root, "vendor/etc/vintf/manifest/$FRAG_KEYMASTER3")
        dst.parentFile?.mkdirs()
        if (!dst.isFile || dst.readText() != xml) { dst.writeText(xml); dst.setReadable(true, false); log("${dst.name}: keymaster@3.0 declared (software keymaster, 32-bit firmware)") }
        declareInMonolithicManifests("android.hardware.keymaster", """    <hal format="hidl">
        <name>android.hardware.keymaster</name>
        <transport>hwbinder</transport>
        <version>3.0</version>
        <interface>
            <name>IKeymasterDevice</name>
            <instance>default</instance>
        </interface>
    </hal>
""")
        // Modified for AEmulator Plus (2026-10-26): Android 8.1 (API 27) reads only the legacy /vendor/manifest.xml; the
        // /vendor/etc/vintf/manifest/ fragment directory is ignored there. The declaration dropped above was then not
        // replaced by anything hwservicemanager reads: "Cannot find entry android.hardware.keymaster@3.0::IKeymasterDevice/default
        // in either framework or device manifest", keystore exits 255 for ever (its getService() fails), no
        // "android.security.keystore" service, and system_server dies in ConnectivityService on a null IKeystoreService.
        // So where the legacy manifest is the one in use (no monolithic /vendor/etc/vintf/manifest.xml), the 3.0
        // declaration goes into it as well.
        val legacyHal = """    <hal format="hidl">
        <name>android.hardware.keymaster</name>
        <transport>hwbinder</transport>
        <version>3.0</version>
        <interface>
            <name>IKeymasterDevice</name>
            <instance>default</instance>
        </interface>
    </hal>
"""
        val monolithicThere = listOf("vendor/etc/vintf/manifest.xml", "system/vendor/etc/vintf/manifest.xml", "odm/etc/vintf/manifest.xml")
            .any { File(root, it).isFile }
        if (!monolithicThere) {
            val seenLegacy = HashSet<String>()
            for (rel in listOf("vendor/manifest.xml", "system/vendor/manifest.xml")) {
                val f = File(root, rel)
                if (!f.isFile || !seenLegacy.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) continue
                runCatching {
                    val text = f.readText()
                    if (Regex("<name>\\s*android\\.hardware\\.keymaster\\s*</name>").containsMatchIn(text)) return@runCatching
                    val at = text.lastIndexOf("</manifest>")
                    if (at < 0) return@runCatching
                    f.setWritable(true); f.writeText(text.substring(0, at) + legacyHal + text.substring(at)); f.setReadable(true, false)
                    log("$rel: keymaster@3.0 declared (software keymaster, legacy manifest)")
                }.onFailure { log("$rel: keymaster declaration not added: ${it.message}") }
            }
        }
        // The host (keymaster-3-0) dlopen()s the impl, and the impl needs libsoftkeymasterdevice / libkeymaster_portable /
        // libkeymaster_messages, which a Qualcomm firmware does not carry in /vendor/lib ("library libsoftkeymasterdevice.so
        // not found ... namespace (default)", keymaster-3-0 exits 1, keystore never registers). Bring them over from where the
        // tree has them, and say what is still missing: the 64-bit checks above do not apply to this tree. The family has to
        // be of ONE release (a firmware that has part of it in /vendor/lib gets the platform's copy of every member, see
        // KeymasterLibs): libkeymaster_portable and libsoftkeymasterdevice share vtables, and a mixture of two releases
        // crashes the HAL inside importKey (exit 139), which is where "Failed to encrypt blob" and zygote's 137 come from.
        runCatching { KeymasterLibs.complete(root, log) }.onFailure { log("keymaster: library check failed: ${it.message}") }
    }

    /** the files of native/x86_64/audio in engines/n64-30/x86_64: the HIDL audio 2.0 core and effect HALs, their service and the engine's /dev/eac module */
    private val X86_AUDIO_FILES = setOf("vendor#bin#hw#android.hardware.audio@2.0-service", "vendor#etc#init#android.hardware.audio@2.0-service.rc",
        "vendor#etc#vintf#manifest#aemu.audio.xml", "vendor#lib64#hw#android.hardware.audio@2.0-impl.so", "vendor#lib64#hw#android.hardware.audio.effect@2.0-impl.so",
        "vendor#lib64#hw#audio.primary.default.so", "vendor#lib64#libeffects.so", "vendor#lib64#android.hardware.audio.common-util.so",
        "vendor#lib64#android.hardware.audio.common@2.0-util.so", "vendor#etc#audio_policy_configuration.xml", "vendor#etc#audio_policy_volumes.xml",
        "vendor#etc#default_volume_tables.xml", "vendor#etc#primary_audio_policy_configuration.xml")

    private fun isEngineX86Audio(name: String, f: File): Boolean =
        runCatching { x86Asset(name).let { a -> f.length() == eaSize(a) && sameContent(a, f) } }.getOrDefault(false)

    /**
     * Added for AEmulator Plus (2026-11-14). A system-only x86-64 image (the Android 10/11 SDK one: /vendor holds no HAL at all) has no
     * audio HAL, so libaudiohal found no IDevicesFactory (6.0, 5.0, 4.0, 2.0), returned null and audioserver died in AudioFlinger's
     * constructor (SIGSEGV, restarted for ever; system_server then waits for it). The stack built from AOSP android11-release with zig
     * (native/x86_64/audio) is installed for API 29/30 when the tree has no audio HAL impl or service of its own; a firmware that brings
     * its own audio HAL keeps it (its files are never replaced).
     */
    private fun x86AudioWanted(): Boolean {
        if (!kernel.treble || img.api !in 29..30) return false
        val halDirs = listOf("vendor/lib64/hw", "vendor/lib/hw", "system/lib64/hw", "system/lib/hw", "system/vendor/lib64/hw", "system/vendor/lib/hw", "odm/lib64/hw", "odm/lib/hw")
        val ownImpl = halDirs.any { d ->
            File(root, d).listFiles()?.any { it.isFile && it.name.startsWith("android.hardware.audio@") && it.name.contains("-impl") && !isEngineX86Audio("vendor#lib64#hw#${it.name}", it) } == true
        }
        val ownService = listOf("vendor/etc/init", "system/vendor/etc/init", "odm/etc/init").any { d ->
            File(root, d).listFiles()?.any { it.isFile && it.name.startsWith("android.hardware.audio") && it.name.endsWith(".rc") && !isEngineX86Audio("vendor#etc#init#${it.name}", it) } == true
        }
        return !ownImpl && !ownService
    }

    /** the files of native/x86_64/composer in engines/n64-30/x86_64: the HIDL composer@2.1 service, its passthrough impl and resources library, rc and declaration */
    private val X86_COMPOSER_FILES = setOf("vendor#bin#hw#android.hardware.graphics.composer@2.1-service", "vendor#etc#init#android.hardware.graphics.composer@2.1-service.rc",
        "vendor#etc#vintf#manifest#aemu.composer.xml", "vendor#lib64#hw#android.hardware.graphics.composer@2.1-impl.so",
        "vendor#lib64#android.hardware.graphics.composer@2.1-resources.so")

    /** true for a file of the x86-64 engine stacks that is the engine's (same size and content as the asset), not the firmware's */
    private fun isEngineX86File(name: String, f: File): Boolean =
        runCatching { x86Asset(name).let { a -> f.length() == eaSize(a) && sameContent(a, f) } }.getOrDefault(false) || isSupersededX86Engine(name, f)

    /**
     * Added for AEmulator Plus (2026-11-14). A system-only x86-64 image (the Android 11 SDK one: /vendor holds no HAL at all) has no
     * composer service, so SurfaceFlinger logged "Cannot find entry android.hardware.graphics.composer@2.1::IComposer/default" and
     * "failed to get hwcomposer service" and aborted (exit 134, restarted for ever, nothing is drawn: fb0 stays empty). The stack
     * built from AOSP android11-release with zig (native/x86_64/composer) is installed for API 29/30 when the tree has no composer HAL
     * impl or service of its own; it drives the engine's HWC2 module (hwcomposer.default.so). It needs the allocator/mapper 2.0 stack
     * ([x86Gralloc2Wanted]) for the buffers, and a firmware that brings its own composer keeps it (its files are never replaced).
     */
    private fun x86ComposerWanted(): Boolean {
        if (!kernel.treble || img.api !in 29..30) return false
        val halDirs = listOf("vendor/lib64/hw", "vendor/lib/hw", "system/lib64/hw", "system/lib/hw", "system/vendor/lib64/hw", "system/vendor/lib/hw", "odm/lib64/hw", "odm/lib/hw")
        val ownImpl = halDirs.any { d ->
            File(root, d).listFiles()?.any { it.isFile && it.name.startsWith("android.hardware.graphics.composer@") && it.name.contains("-impl") && !isEngineX86File("vendor#lib64#hw#${it.name}", it) } == true
        }
        val ownService = listOf("vendor/etc/init", "system/vendor/etc/init", "odm/etc/init").any { d ->
            File(root, d).listFiles()?.any { it.isFile && it.name.startsWith("android.hardware.graphics.composer") && it.name.endsWith(".rc") && !isEngineX86File("vendor#etc#init#${it.name}", it) } == true
        }
        return !ownImpl && !ownService
    }

    /** the files of native/x86_64/keymaster in engines/common-x86_64: the keymaster answerer and its rc (the rc sorts before the HAL's, so the answerer starts first) */
    private val X86_KEYMASTER_ANSWERER_FILES = setOf("vendor#bin#hw#aemu-keymaster-answerer", "vendor#etc#init#aemu-keymaster-answerer.rc")

    /**
     * Added for AEmulator Plus (2026-11-14). True for a firmware whose ro.product.system.device contains "vsoc_kiwi_" (the Cuttlefish
     * based "kiwi" build). Read from the tree's own build.prop files, the first file that has the key.
     */
    private fun isKiwiDevice(): Boolean {
        val key = Regex("(?m)^\\s*ro\\.product\\.system\\.device\\s*=\\s*(.*?)\\s*$")
        for (rel in listOf("system/build.prop", "system/system/build.prop", "build.prop")) {
            val text = runCatching { File(root, rel).takeIf { it.isFile }?.readText() }.getOrNull() ?: continue
            val v = key.find(text)?.groupValues?.get(1) ?: continue
            return v.contains("vsoc_kiwi_")
        }
        return false
    }

    /** the firmware's keymaster@4.x ".remote" program (the client of a host-side keymaster), in the tree or set aside by an earlier start */
    private fun hasRemoteKeymasterProgram(): Boolean =
        hwPrograms("android.hardware.keymaster@").any { it.name.contains("-service.remote") } ||
            File(root, "system/.aemu-parked").list().orEmpty().any { it.startsWith("vendor#bin#hw#android.hardware.keymaster@") && it.contains("-service.remote") }

    /**
     * Added for AEmulator Plus (2026-11-14). The ".remote" keymaster of a vsoc_kiwi_ firmware (Cuttlefish based) is the client of a
     * keymaster that runs outside the guest; with ro.boot.vsock_keymaster_port at 0 it opens /dev/hvc1, makes it raw (tcgetattr,
     * so a tty) and speaks kiwi's KeymasterChannel on it. aemu-keymaster-answerer (native/x86_64/keymaster) is the other end: it makes
     * a pty, links /dev/hvc1 to it and answers with the AOSP software keymaster out of the firmware's own libkeymaster_portable.
     * Nothing of the firmware is patched. Wanted only for such a device, with that service in the tree and the program in the engine set.
     */
    private fun x86KeymasterAnswererWanted(): Boolean {
        if (!kernel.treble || img.arch != GuestArch.X86_64) return false
        if (!isKiwiDevice() || !hasRemoteKeymasterProgram()) return false
        return EngineAssets.exists(ctx, x86Asset("vendor#bin#hw#aemu-keymaster-answerer"))
    }

    /** puts the ".remote" keymaster service and its rc back where parkRemoteKeymasterOfForeignTree() of an earlier start set them aside */
    private fun restoreRemoteKeymaster() {
        var n = 0
        for (f in File(root, "system/.aemu-parked").listFiles().orEmpty()) {
            if (!f.isFile || !f.name.contains("android.hardware.keymaster@") || !f.name.contains("-service.remote")) continue
            val own = File(root, f.name.replace('#', '/'))
            if (own.exists()) continue
            own.parentFile?.mkdirs()
            if (f.renameTo(own)) n++
        }
        log(if (n > 0) "keymaster: the remote keymaster service is back ($n files); aemu-keymaster-answerer answers it on /dev/hvc1"
            else "keymaster: the remote keymaster service is kept; aemu-keymaster-answerer answers it on /dev/hvc1")
    }

    /** the files of native/x86_64/health in engines/n64-30/x86_64: the stand-in IHealth@2.0 service, its rc and declaration */
    private val X86_HEALTH_FILES = setOf("vendor#bin#hw#android.hardware.health@2.0-service", "vendor#etc#init#android.hardware.health@2.0-service.rc",
        "vendor#etc#vintf#manifest#aemu.health.xml")

    /**
     * Added for AEmulator Plus (2026-11-14). A system-only x86-64 image (the Android 10/11 SDK one: /vendor holds no HAL at all) has no
     * health HAL, so system_server's BatteryService found no IHealth among [default, backup] ("Cannot find entry
     * android.hardware.health@2.0::IHealth/default in either framework or device manifest", then "No IHealth service instance among
     * [default, backup] is available"): onStart threw, system_server died and zygote followed (killed by signal 9, restarted for ever,
     * the device never boots). The stand-in service built with zig from AOSP android11-release (native/x86_64/health) registers
     * IHealth/default and serves /sys/class/power_supply, which HostBatteryBridge keeps current. It is installed for API 29/30 when the
     * tree has no health@2.x HAL impl, service or rc of its own; a firmware that brings its own health HAL keeps it (its files are
     * never replaced).
     */
    private fun x86HealthWanted(): Boolean {
        if (!kernel.treble || img.api !in 29..30) return false
        val halDirs = listOf("vendor/lib64/hw", "vendor/lib/hw", "system/lib64/hw", "system/lib/hw", "system/vendor/lib64/hw", "system/vendor/lib/hw", "odm/lib64/hw", "odm/lib/hw")
        val binDirs = listOf("vendor/bin/hw", "system/vendor/bin/hw", "odm/bin/hw", "system/bin/hw")
        val ownImpl = halDirs.any { d ->
            File(root, d).listFiles()?.any { it.isFile && it.name.startsWith("android.hardware.health@") && it.name.contains("-impl") } == true
        }
        val ownService = binDirs.any { d ->
            File(root, d).listFiles()?.any { it.isFile && it.name.startsWith("android.hardware.health@") && !isEngineX86File("vendor#bin#hw#${it.name}", it) } == true
        }
        val ownRc = listOf("vendor/etc/init", "system/vendor/etc/init", "odm/etc/init", "system/etc/init").any { d ->
            File(root, d).listFiles()?.any { it.isFile && it.name.startsWith("android.hardware.health@") && it.name.endsWith(".rc") && !isEngineX86File("vendor#etc#init#${it.name}", it) } == true
        }
        return !ownImpl && !ownService && !ownRc
    }

    /**
     * Added for AEmulator Plus (2026-11-14). A system-only image has no device manifest at all: hwservicemanager logged "VINTF parse
     * error: Cannot read /vendor/manifest.xml: No such file or directory" and then refused every register of a HAL ("Service
     * android.hardware.audio@2.0::IDevicesFactory/default must be in VINTF manifest in order to register/get", the audio HAL
     * aborted; composer@2.1 could not be found either). The fragments in /vendor/etc/vintf/manifest/ (aemu.audio.xml, ...) are read
     * only on top of a manifest that exists, so an empty one is written for the firmware's release. A firmware that has any
     * device manifest keeps it; nothing is changed then.
     */
    private fun ensureDeviceManifest() {
        if (!kernel.treble) return
        val own = listOf("vendor/etc/vintf/manifest.xml", "vendor/manifest.xml", "system/vendor/etc/vintf/manifest.xml", "system/vendor/manifest.xml", "odm/etc/vintf/manifest.xml", "odm/manifest.xml")
        if (own.any { File(root, it).isFile }) return
        val level = when { img.api <= 26 -> 1; img.api == 27 -> 2; img.api == 28 -> 3; img.api == 29 -> 4; img.api == 30 -> 5; img.api <= 32 -> 6; img.api == 33 -> 7; else -> 8 }
        runCatching {
            val f = File(root, "vendor/etc/vintf/manifest.xml")
            f.parentFile?.mkdirs()
            f.writeText("<manifest version=\"2.0\" type=\"device\" target-level=\"$level\">\n</manifest>\n")
            f.setReadable(true, false)
            log("vintf: the firmware has no device manifest, an empty one (target-level $level) is written to vendor/etc/vintf/manifest.xml so that the HAL declarations of the fragment directory count")
        }.onFailure { log("vintf: device manifest not written: ${it.message}") }
    }

    private val FRAG_GRALLOC2 = "aemu.graphics.gralloc2.xml"
    /** the files of native/x86_64/gralloc2 in engines/common-x86_64 */
    private val X86_GRALLOC2_FILES = setOf("vendor#bin#hw#android.hardware.graphics.allocator@2.0-service", "vendor#etc#init#android.hardware.graphics.allocator@2.0-service.rc",
        "vendor#lib64#hw#android.hardware.graphics.allocator@2.0-impl.so", "vendor#lib64#hw#android.hardware.graphics.mapper@2.0-impl.so",
        "vendor#lib64#hw#gralloc.default.so", "vendor#lib64#libgralloc_aosp.so")
    /** next to /system/bin/hwservicemanager when the engine put it there (holds its size), see [useEngineHwServiceManager] */
    private val ENGINE_HWSM_MARKER = "system/.aemu-engine-hwservicemanager"
    /** kernels whose engine set carries arm64/system#bin#aemu-hwservicemanager (built once, native/guest64/37/build-hwsm.sh) */
    private val ENGINE_HWSM_KERNELS = setOf(Kernel64.A15, Kernel64.A16, Kernel64.A17)

    /**
     * Added for AEmulator Plus (2026-11-07). A board's OemLock HAL (Amlogic: android.hardware.oemlock@1.0-service.droidlogic)
     * reads and writes the lock state in the secure world / a protected partition. There is none here: the service starts, never
     * registers IOemLock/default and sleeps in nanosleep() in main(), while its declaration stays in the manifests. hwservicemanager
     * then answers every client with "Since android.hardware.oemlock@1.0::IOemLock/default is not registered, trying to start it as
     * a lazy HAL" and system_server's OemLockService / PersistentDataBlockService wait on it ("Waited one second for
     * android.hardware.oemlock@1.0::IOemLock/default", repeated until the end of the log). The service goes aside and the
     * declaration is dropped: the framework then runs without an OEM lock HAL, as on a device that has none. Every start.
     */
    private fun disableTeeOemLock() {
        if (!kernel.treble) return
        val service = Regex("android\\.hardware\\.oemlock(@[0-9.]+)?-service.*")
        val seenBins = HashSet<String>()
        for (dir in listOf("vendor/bin/hw", "system/vendor/bin/hw", "odm/bin/hw")) {
            File(root, dir).listFiles()?.forEach { f ->
                if (!service.matches(f.name) || (!f.isFile && !isLink(f))) return@forEach
                if (!seenBins.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) return@forEach
                val dst = File(root, "system/.aemu-parked/${f.relativeTo(root).path.replace('/', '#')}")
                dst.parentFile?.mkdirs()
                if (dst.exists() || isLink(dst)) dst.delete()
                if (f.renameTo(dst)) log("${f.name}: OemLock service set aside (no secure world here; it never registers and sleeps)")
            }
        }
        if (listOf("vendor/bin/hw", "system/vendor/bin/hw", "odm/bin/hw").any { d -> File(root, d).list().orEmpty().any { service.matches(it) } }) return
        val hal = Regex("[ \\t]*<hal\\b[^>]*>.*?</hal>[ \\t]*\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
        val name = Regex("<name>\\s*([^<\\s]+)\\s*</name>")
        val files = listOf("vendor/etc/vintf/manifest.xml", "vendor/manifest.xml", "system/vendor/manifest.xml", "system/vendor/etc/vintf/manifest.xml",
            "odm/etc/vintf/manifest.xml").map { File(root, it) } + skuManifests() +
            listOf("vendor/etc/vintf/manifest", "system/vendor/etc/vintf/manifest", "odm/etc/vintf/manifest").flatMap { d ->
                File(root, d).listFiles()?.filter { it.name.endsWith(".xml") }.orEmpty()
            }
        val seen = HashSet<String>()
        for (f in files) {
            if (!f.isFile || !seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) continue
            runCatching {
                var dropped = false
                val out = hal.replace(f.readText()) { m ->
                    if (name.find(m.value)?.groupValues?.get(1) == "android.hardware.oemlock") { dropped = true; "" } else m.value
                }
                if (dropped) {
                    f.setWritable(true); f.writeText(out); f.setReadable(true, false)
                    log("${f.relativeTo(root).path}: OemLock declaration dropped")
                }
            }.onFailure { log("${f.name}: OemLock declaration not checked: ${it.message}") }
        }
    }

    /**
     * KeyMint services that talk to a TEE: MediaTek's android.hardware.security.keymint@3.0-service.tee
     * opens the OP-TEE/Trustonic client device in main(), finds none (TEEC_InitializeContext 0xFFFF0008, "TEE system is
     * not initialized") and aborts with "Could not initialize TeeKeymaster for KeyMint (0)". The firmware's own VINTF
     * manifest (kept as it is on a 32-bit Treble firmware) still declares IKeyMintDevice/default, so keystore2 takes the
     * "genuine KeyMint service" path, gets NAME_NOT_FOUND, panics ("Cannot connect to Keymint") and the framework never
     * gets a keystore: system_server dies in LockSettingsService, no boot.
     *
     * Without a declared KeyMint keystore2 uses its own software KeyMint instead (the km_compat path that the generic
     * images already boot with). So the TEE service goes aside and the declarations of what it registers (KeyMint, shared
     * secret, secure clock) are taken out of every device manifest. Runs on every start: an engine manifest that comes
     * back overwrites the edit and is edited again. There is no TEE here, so nothing is lost by this.
     */
    private fun disableTeeKeyMint() {
        if (!kernel.treble) return
        // (2026-10-28: also the unversioned Qualcomm one of Wear OS 4, android.hardware.security.keymint-service-qti, which
        // talks to the QSEE and exits with code 1 on every start while the manifest still declares IKeyMintDevice)
        // Modified for AEmulator Plus (2026-10-31): the plain "android.hardware.security.keymint-service" (Android 17 desktop images)
        // is parked too. Its declaration is dropped below, so it started anyway, got a failed addService (status -3) from
        // servicemanager and aborted ("Check failed: status == STATUS_OK", signal 6) on every boot.
        val teeService = TEE_KEYMINT_SERVICE
        var parkedBins = 0
        val seenBins = HashSet<String>()
        for (dir in listOf("vendor/bin/hw", "system/vendor/bin/hw", "odm/bin/hw")) {
            File(root, dir).listFiles()?.forEach { f ->
                if (!teeService.matches(f.name) || (!f.isFile && !isLink(f))) return@forEach
                if (!seenBins.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) return@forEach
                val dst = File(root, "system/.aemu-parked/${f.relativeTo(root).path.replace('/', '#')}")
                dst.parentFile?.mkdirs()
                if (dst.exists() || isLink(dst)) dst.delete()
                if (f.renameTo(dst)) { parkedBins++; log("${f.name}: TEE KeyMint service set aside (no TEE here; keystore2 uses its software KeyMint)") }
            }
        }
        // the declaration in the manifests is what keystore2 reads, so it goes whether the program was set aside now or earlier
        val hal = Regex("[ \\t]*<hal\\b[^>]*>.*?</hal>[ \\t]*\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
        val name = Regex("<name>\\s*([^<\\s]+)\\s*</name>")
        val dropNames = setOf("android.hardware.security.keymint", "android.hardware.security.sharedsecret", "android.hardware.security.secureclock")
        val stillThere = listOf("vendor/bin/hw", "system/vendor/bin/hw", "odm/bin/hw").any { d ->
            File(root, d).list().orEmpty().any { teeService.matches(it) } }
        if (stillThere) return   // (a KeyMint program that could not be moved: leave the manifests as they are)
        val files = listOf("vendor/etc/vintf/manifest.xml", "vendor/manifest.xml", "system/vendor/manifest.xml", "system/vendor/etc/vintf/manifest.xml",
            "odm/etc/vintf/manifest.xml",
            // Modified for AEmulator Plus (2026-10-31): an Android 17 desktop image (Dell, Trusty) declares its KeyMint, secure clock
            // and shared secret in the system_ext manifest, which was never looked at: keystore2 found IKeyMintDevice/default
            // declared, got NAME_NOT_FOUND six times, panicked ("Cannot connect to Keymint") and system_server died with it.
            "system_ext/etc/vintf/manifest.xml", "system/system_ext/etc/vintf/manifest.xml", "product/etc/vintf/manifest.xml",
            "system/product/etc/vintf/manifest.xml").map { File(root, it) } + skuManifests() +
            listOf("vendor/etc/vintf/manifest", "system/vendor/etc/vintf/manifest", "odm/etc/vintf/manifest",
                "system_ext/etc/vintf/manifest", "system/system_ext/etc/vintf/manifest", "product/etc/vintf/manifest",
                "system/product/etc/vintf/manifest").flatMap { d ->
                File(root, d).listFiles()?.filter { it.name.endsWith(".xml") }.orEmpty()
            }
        val seen = HashSet<String>()
        var edited = 0
        for (f in files) {
            if (!f.isFile || !seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) continue
            runCatching {
                val text = f.readText()
                val removed = ArrayList<String>()
                val out = hal.replace(text) { m ->
                    val n = name.find(m.value)?.groupValues?.get(1)
                    if (n != null && n in dropNames) { removed += n; "" } else m.value
                }
                if (removed.isNotEmpty()) {
                    f.setWritable(true)
                    f.writeText(out)
                    edited++
                    log("${f.relativeTo(root).path}: KeyMint declarations dropped (${removed.distinct().joinToString()})")
                }
            }.onFailure { log("${f.name}: KeyMint declarations not checked: ${it.message}") }
        }
        if (parkedBins > 0 || edited > 0) log("keymint: TEE KeyMint disabled (service $parkedBins, manifests $edited)")
    }

    /**
     * A 32-bit-only Treble firmware (8.x over the board's own vendor side) has no way to serve android.hardware.sensors
     * here: the engine's arm64 sensors HAL cannot be installed next to 32-bit programs, and the firmware's own one is a
     * vendor "multihal" (android.hardware.sensors@1.0-impl-mediatek.so) that finds no sensors module once sanitize() has
     * set the board's sensors.<soc>.so aside, so HIDL_FETCH_ISensors("default") returns null, the service exits with 1
     * every time ("required HAL 0 failed, giving up") and system_server's SensorService waits for the HAL that the
     * manifest promises for ever ("Waited one second for android.hardware.sensors@1.0::ISensors/default"): no boot.
     *
     * The service programs go aside; dropHalsWithoutService() then sees a declared HAL with an rc service whose program is
     * not there and takes the entry out of the manifests, so SensorService finds no HAL and runs without sensors.
     * Runs on every start (the manifest comes back with the engine's files and goes again).
     */
    /**
     * Android Things: peripheral_io.<board>.so (the pin map of the board, read by the firmware's peripheralman) was
     * set aside by sanitize() of an earlier version, so an image prepared then has no pins at all ("Unknown I/O
     * name I2C1" / EINT24 / SPI_MO) - it is put back. The board's I2C buses are /dev/i2c-N to the daemon; the phone
     * has no such devices, so they stand as links to the host's /dev/zero (reads give zeros, writes are
     * accepted) and the ioctls of the i2c-dev interface, which qemu-arm refuses, are answered by libaemuxattr.so.
     */
    private fun restorePeripheralIo() = runCatching {
        val parked = File(root, "system/.aemu-parked")
        var back = 0
        parked.listFiles()?.filter { it.isFile && it.name.contains("#lib#hw#peripheral_io.") && it.name.endsWith(".so") }?.forEach { f ->
            val dst = File(root, f.name.replace('#', '/'))
            if (!dst.exists() && dst.parentFile?.isDirectory == true && f.renameTo(dst)) { dst.setReadable(true, false); back++; log("${dst.name}: the board's pin map is back") }
        }
        val hasMap = listOf("system/lib/hw", "vendor/lib/hw", "system/vendor/lib/hw").any { d ->
            File(root, d).list()?.any { it.startsWith("peripheral_io.") && it.endsWith(".so") } == true }
        if (!hasMap) return@runCatching
        File(root, "dev").mkdirs()
        // Every bus is a plain file of its own inside the image. The earlier links to the host's /dev/zero (and then to
        // distinct /dev/* nodes) all pointed at inodes the whole phone shares: peripheralman claims a bus with a file
        // lock, the host kernel answered "held by PID <someone else>" and Android Things' OemService died with
        // "I2C1 is already in use", after which the IoT launcher restarted that default app for ever. A file in the
        // image has an inode nobody else has. Its ioctls (I2C_SLAVE, I2C_RDWR, SMBUS) give ENOTTY, which
        // libaemuxattr.so answers; read() gives zeros (4 KiB of them), write() is accepted.
        // A bus file that is not exactly 4 KiB is rebuilt: the boot animation drives the LED chip over I2C1 in a loop and
        // its writes land in this plain file, which had grown to 1 GiB (peripheralman then looked wedged and was restarted).
        for (n in 0..4) File(root, "dev/i2c-$n").let { l ->
            if (isLink(l) || !l.isFile || l.length() != 4096L) {
                l.delete()
                runCatching { l.writeBytes(ByteArray(4096)) }
            }
            l.setReadable(true, false); l.setWritable(true, false)
        }
        gpioSysfsStandIns()
    }.onFailure { log("peripheral_io: ${it.message}") }

    /**
     * Android Things' peripheralman drives a GPIO through /sys/class/gpio/gpio<N>/{direction,value,edge,active_low} and
     * answers "<name> driver failure" when gpio<N> is not there ("Failed to open /sys/class/gpio/gpio400"). The pin
     * numbers come from the board's pin map (peripheral_io.<board>.so); the earlier stand-in covered only the pins that
     * had been seen failing one by one (411, 438), so every other pin broke the same way when the next app opened it.
     *
     * On the AT1 speaker image that was the launch loop: OemService's DspFirmwareUpgrader opens EINT24 and then EINT13
     * (= gpio400, no node) and throws, leaving EINT24 open; AT1Board.setup() in the same process then gets "EINT24 is
     * already in use by PID <its own>", throws before it creates its StandbyTimer, and the first audio standby callback
     * dies with an NPE (AT1Board.startStandbyTimer). The IoT launcher restarts the default app, which does it all again.
     *
     * Every number the SoC's GPIO controller can have gets a node of its own (plain files in the image: qemu's -L prefix
     * only redirects a path that exists in the tree; reads give the stored value, writes are accepted). A node already
     * there (made by the engine's own stand-in) is never touched. "export"/"unexport" accept writes too.
     */
    private fun gpioSysfsStandIns() {
        val base = File(root, "sys/class/gpio").apply { mkdirs() }
        var d: File? = base
        while (d != null && d != root && d.path.startsWith(root.path)) { d.setReadable(true, false); d.setExecutable(true, false); d = d.parentFile }
        for (n in listOf("export", "unexport")) File(base, n).let { f ->
            if (!f.isFile) runCatching { f.writeText("") }
            f.setReadable(true, false); f.setWritable(true, false)
        }
        var made = 0
        for (pin in 0 until GPIO_STAND_IN_PINS) {
            val dir = File(base, "gpio$pin")
            if (dir.isDirectory && File(dir, "value").isFile && File(dir, "direction").isFile) continue
            runCatching {
                dir.mkdirs()
                dir.setReadable(true, false); dir.setExecutable(true, false); dir.setWritable(true, false)
                for ((n, v) in listOf("direction" to "in", "value" to "0", "edge" to "none", "active_low" to "0")) {
                    File(dir, n).let { f ->
                        if (!f.isFile) f.writeText(v + "\n")
                        f.setReadable(true, false); f.setWritable(true, false)
                    }
                }
                made++
            }
        }
        if (made > 0) log("peripheral_io: GPIO sysfs nodes for pins 0..${GPIO_STAND_IN_PINS - 1} ($made new)")
    }

    private fun parkSensorsHalOfPure32Treble() {
        if (!kernel.treble || !isPure32Tree(root)) return
        var n = 0
        for (dir in listOf("vendor/bin/hw", "system/vendor/bin/hw", "system/bin/hw")) {
            File(root, dir).listFiles()?.forEach { f ->
                if (!f.name.startsWith("android.hardware.sensors@") || "-service" !in f.name) return@forEach
                if (!f.isFile && !isLink(f)) return@forEach
                val dst = File(root, "system/.aemu-parked/${f.relativeTo(root).path.replace('/', '#')}")
                dst.parentFile?.mkdirs()
                if (dst.exists() || isLink(dst)) dst.delete()
                if (f.renameTo(dst)) n++
            }
        }
        if (n > 0) log("sensors: no sensors HAL for a 32-bit Treble firmware, its service is set aside ($n); the guest runs without sensors")
    }

    /**
     * Added for AEmulator Plus (2026-10-31). A firmware of Android 17 brings its own AIDL sensors HAL
     * (android.hardware.sensors-service.multihal, here the Dell XPS Googlebook's: a Qualcomm sensor hub over QMI/FastRPC).
     * The engine serves sensors as the HIDL android.hardware.sensors@1.0 service and declares that, not the board's AIDL
     * ISensors, so the service manager refuses the board's registration ("Check failed: status == STATUS_OK (status=-3,
     * STATUS_OK=0)": EX_ILLEGAL_ARGUMENT, "VINTF declaration error"), the service aborts with SIGABRT and init starts it
     * again and again; before that it spends 25 s of every start waiting for a sensor hub that is not there ("qmi error
     * (-16)", "num_sensors=0"). It could not give the guest a single sensor anyway, so it is set aside, rc file and program,
     * and the engine's sensors HAL is the only one. Only when the engine's sensors service is in the tree.
     */
    private fun parkBoardAidlSensorsHal() {
        if (!kernel.treble || isPure32Tree(root)) return
        if (hwPrograms("android.hardware.sensors@1.0-service").isEmpty()) return
        var n = 0
        for (f in hwPrograms("android.hardware.sensors-service.")) {
            for (rc in rcFilesRunning(f.name)) if (parkFile(rc)) n++
            if (parkFile(f)) n++
        }
        if (n > 0) log("sensors: the board's AIDL sensors HAL is not declared (the engine's sensors@1.0 is) and has no hub here, it is set aside ($n)")
    }

    /**
     * Added for AEmulator Plus (2026-11-17). Sets aside a board's HAL service (the program and, when the rc file starts nothing else,
     * the rc file) for each program of the tree whose name starts with one of [prefixes] and that [keep] does not exempt.
     * Returns how many files went aside. dropHalsWithoutService() then judges the declarations: a package that still has a program
     * of the engine in the tree keeps its entry, one that has none loses it.
     */
    private fun parkHalServices(prefixes: List<String>, keep: (File) -> Boolean = { false }): Int {
        var n = 0
        for (prefix in prefixes) for (f in hwPrograms(prefix)) {
            if (keep(f)) continue
            for (rc in rcFilesRunning(f.name)) {
                val services = runCatching { rc.readLines().count { it.trim().startsWith("service ") } }.getOrDefault(2)
                if (services <= 1 && parkFile(rc)) n++
            }
            if (parkFile(f)) n++
        }
        return n
    }

    /**
     * Added for AEmulator Plus (2026-11-17). Android 12-17 boards (here OnePlus / ColorOS 17, Qualcomm) carry a HIDL sensors
     * "multihal" service (android.hardware.sensors@2.1-service.multihal, rc vendor.sensors-hal-2-1-multihal) next to the engine's
     * android.hardware.sensors@1.0 service. It is a front for the board's sensor hub over QMI and there is none here:
     *   QMI_FW: qmi_cci_xport_ctrl_port_init: control socket creation failed - 13
     *   sensors-hal: FATAL: failed to initialize sensors_hal: qmi_client_notifier_init() failed: qmi error (-16)
     * the service exits with 255 and init restarts it 12 times, each start after a wait for the hub. (Before the stale platform
     * libraries were taken out of /vendor/lib64 the same service stopped even earlier, on android::base::WriteStringToFd.)
     * The engine's sensors@1.0 service is the one that serves ISensors here, so the board's one goes aside, as the AIDL one does
     * in parkBoardAidlSensorsHal(). Only when the engine's service is in the tree.
     */
    private fun parkBoardHidlSensorsHal() {
        if (!kernel.treble || isPure32Tree(root)) return
        if (hwPrograms("android.hardware.sensors@1.0-service").isEmpty()) return
        val n = parkHalServices(listOf("android.hardware.sensors@2.")) { it.name.startsWith("android.hardware.sensors@1.0-service") }
        if (n > 0) log("sensors: the board's HIDL sensors multihal has no sensor hub here (QMI), the engine's sensors@1.0 serves ISensors; it is set aside ($n)")
    }

    /**
     * Added for AEmulator Plus (2026-11-17). Android 17 (ColorOS 17): the ODM declares android.hardware.consumerir and the board's
     * AIDL IR HAL (android.hardware.ir-service.example, rc vendor.ir-default) is a passthrough over consumerir.<board>.so:
     *   android.hardware.ir-service.example: hw_get_module consumerir failed: -2
     *   Check failed: STATUS_OK == AServiceManager_addService(...) (status=-3) Failed to register android.hardware.ir.IConsumerIr/default
     * so the service aborts at every start (exit 134), nothing registers IConsumerIr, and system_server's ConsumerIrService
     * (SystemServer.startOtherServices) throws "FEATURE_CONSUMER_IR present, but no IR HAL loaded!". That is "Failure starting
     * system services": system_server ends and zygote exits with 137, which is how the VM boot FAILED.
     * There is no infrared transmitter. The declaration goes in the permissions pass above (feature unavailable); here the board's
     * HAL service, which could never register, goes aside too. Only where the kernel declares the feature absent.
     */
    private fun parkBoardIrHal() {
        if (!kernel.treble || isPure32Tree(root)) return
        if ("consumerir" !in kernel.absentFeatures) return
        val n = parkHalServices(listOf("android.hardware.ir-", "android.hardware.ir@"))
        if (n > 0) log("ir: no infrared transmitter here (consumerir hardware module missing), the board's IR HAL aborts at start and is set aside ($n); the feature is declared unavailable")
    }

    /**
     * Added for AEmulator Plus (2026-11-17). A Qualcomm board's camera provider (android.hardware.camera.provider@2.4-service_64, rc
     * vendor.camera-provider-2-4) runs next to the engine's android.hardware.camera.provider@2.4-service (rc camera-provider-2-4),
     * which registers ICameraProvider/legacy/0 and gives cameraserver its two devices ("Camera provider legacy/0 ready with 2 camera
     * devices"). The board's one cannot even link in the VNDK 33 namespace the tree has (the board's vendor side was built for 34):
     *   CANNOT LINK EXECUTABLE ".../android.hardware.camera.provider@2.4-service_64": cannot locate symbol
     *   "_ZNSt3__122__libcpp_verbose_abortEPKcz" referenced by "/vendor/lib64/android.hardware.graphics.mapper@2.0.so"
     * and it would front camera.qcom.so (a Spectra ISP that is not here) if it did. It exits with 1 and is restarted 12 times while
     * the engine's provider serves the camera, so it goes aside. The engine's own file (exact name) and any other package are left.
     */
    private fun parkBoardCameraProviderBesideEngine() {
        if (!kernel.treble || isPure32Tree(root)) return
        val engineOne = "android.hardware.camera.provider@2.4-service"
        if (hwPrograms(engineOne).none { it.name == engineOne }) return
        val n = parkHalServices(listOf(engineOne)) { it.name == engineOne }
        if (n > 0) log("camera: the board's own camera provider cannot link here (libc++ __libcpp_verbose_abort of VNDK 33) and the engine's provider " +
            "serves ICameraProvider/legacy/0, the board's one is set aside ($n)")
    }

    /**
     * Added for AEmulator Plus (2026-11-04). Android 14 GSI whose vendor side declares only the HIDL android.hardware.sensors@1.0
     * HAL: the layer's sensors host (aemu-sensors-host; the arm32 copy also under the name ...-service-mediatek) dlopen()s the
     * implementation library android.hardware.sensors@1.0-impl[-mediatek].so and calls HIDL_FETCH_ISensors on it. Where no such
     * library is in the tree (the board's MediaTek one needs its sensorhub daemon and is not there on a GSI) the host logs
     * "dlopen ...: library not found" / "required HAL 0 failed, giving up" and exits with 1 at once, so the declared ISensors/default
     * never registers. Android 14's SensorService waits for a declared HAL, SystemSensorManager.nativeCreate blocks system_server's
     * main thread (reached from DeviceStateProviderImpl) and the Watchdog kills it after 65 s, in a loop.
     *
     * With no implementation library the service cannot work whatever it is called, so its program goes aside (the rc stays, as in
     * parkSensorsHalOfPure32Treble()); dropHalsWithoutService() then sees a declared HAL whose service program is missing and takes
     * the declaration out of the manifests, and SensorService runs without sensors. Judged on every start, so an engine that ships
     * the implementation gets the service and the declaration back. An AIDL sensors HAL in the tree is left to its own rules.
     */
    private fun parkSensorsHalWithoutImpl() {
        if (!kernel.treble) return
        val services = hwPrograms("android.hardware.sensors@1.0-service")
        if (services.isEmpty()) return
        // the host loads the implementation with the architecture of the guest's programs
        val libDirs = if (isPure32Tree(root)) listOf("vendor/lib/hw", "system/vendor/lib/hw", "odm/lib/hw", "system/lib/hw")
            else listOf("vendor/lib64/hw", "system/vendor/lib64/hw", "odm/lib64/hw", "system/lib64/hw")
        val impl = libDirs.any { d ->
            File(root, d).list().orEmpty().any { it.startsWith("android.hardware.sensors@1.0-impl") && it.endsWith(".so") }
        }
        if (impl) return
        var n = 0
        for (f in services) if (parkFile(f)) n++
        if (n > 0) log("sensors: no android.hardware.sensors@1.0-impl in the tree, so the sensors host cannot register ISensors; its service is set aside ($n) and the declaration is dropped, the guest runs without sensors")
    }

    /** vendor/bin/hw programs of the tree (vendor, system/vendor and system/bin/hw) whose name starts with [prefix] */
    private fun hwPrograms(prefix: String): List<File> =
        listOf("vendor/bin/hw", "system/vendor/bin/hw", "system/bin/hw").flatMap { d ->
            File(root, d).listFiles().orEmpty().filter { it.name.startsWith(prefix) && (it.isFile || isLink(it)) }
        }

    /** copies [src] to [keep] (system/.aemu-parked, or .aemu-vintf-orig for manifests) unless that copy exists already: the first, stock, file is the one kept */
    private fun backupOnce(src: File, keep: File) {
        if (keep.exists()) return
        keep.parentFile?.mkdirs()
        src.copyTo(keep)
    }

    /**
     * Added for AEmulator Plus (2026-11-10). An earlier build set rustruntime_cfg*.xml aside to stop HyperOS 3's "Rust
     * runtime" start path (com.miui.home, com.miui.weather2: "rust:true", no spawner socket, pid 0). That file also
     * DECLARES the shared libraries hyperos.rustruntime.v3/v5, and without it the packages that use them fail to scan
     * ("Package com.miui.home requires unavailable shared library hyperos.rustruntime.v5; failing!"). It is put back.
     */
    private fun parkRustRuntimeConfig() {
        val parked = File(root, "system/.aemu-parked").listFiles().orEmpty().filter {
            it.isFile && it.name.contains("#permissions#rustruntime_cfg") && it.name.endsWith(".xml")
        }
        for (f in parked) {
            val own = File(root, f.name.replace('#', '/'))
            if (own.exists()) continue
            own.parentFile?.mkdirs()
            if (f.renameTo(own)) log("Rust runtime: ${own.name} put back (it declares the hyperos.rustruntime shared libraries)")
        }
    }

    /** moves [f] to system/.aemu-parked (where the firmware's own files are kept); true when something moved */
    private fun parkFile(f: File): Boolean {
        if (!f.isFile && !isLink(f)) return false
        val dst = File(root, "system/.aemu-parked/${f.relativeTo(root).path.replace('/', '#')}")
        dst.parentFile?.mkdirs()
        if (dst.exists() || isLink(dst)) dst.delete()
        return f.renameTo(dst)
    }

    /** the init scripts of the tree whose text mentions [program] (an rc file names the program of each service) */
    private fun rcFilesRunning(program: String): List<File> =
        listOf("vendor/etc/init", "system/vendor/etc/init", "system/etc/init").flatMap { d ->
            File(root, d).listFiles().orEmpty().filter { rc ->
                rc.isFile && rc.name.endsWith(".rc") && runCatching { program in rc.readText() }.getOrDefault(false)
            }
        }

    /**
     * Added for AEmulator Plus (2026-11-14). The engine's 32-bit build of the 2.0 audio HAL for a 32-bit board service of an
     * Android 11 firmware (Samsung a30, LineageOS 18.1: a 32-bit android.hardware.audio.service whose 32-bit 6.0 implementation
     * sanitize() set aside, over a manifest that declares only audio and effect 2.0). Without an implementation the service aborted
     * (\"Could not get passthrough implementation for android.hardware.audio@2.0::IDevicesFactory/default\", \"Could not register
     * Audio Core API\", exit 134), AudioFlinger waited for the factory for ever and media.audio_policy never registered.
     * The four files (engines/common/audio32) go where the service's own namespace finds them:
     * /vendor/lib/hw: android.hardware.audio@2.0-impl.so, android.hardware.audio.effect@2.0-impl.so, audio.primary.default.so
     * /vendor/lib:    android.hardware.audio.common@2.0-util.so (the HidlUtils both implementations link against)
     * The primary module is the generic null-sink one (\"Default audio HW HAL\"): the HAL registers and AudioFlinger gets its
     * outputs, but nothing reaches the host (the 64-bit engine module writes to /dev/eac). Only a 32-bit service with no 32-bit audio
     * implementation of the firmware's own is served; a file that is there and was not put by this function is the firmware's and
     * stops the install. Returns true when the set is in place (now or from an earlier start).
     */
    /**
     * Added for AEmulator Plus (2026-11-15). Takes back the files [installAudio32Hal] put into the tree on an earlier start, once
     * the engine's 64-bit 4.0 audio host is the audio HAL of the tree (the 32-bit 2.0 set would only shadow the board's own names).
     * Only the files the marker names are removed, and only if they are still the engine's.
     */
    private fun removeAudio32Hal() {
        runCatching {
            val marker = File(root, "system/.aemu-parked/audio32-installed")
            if (!marker.isFile) return
            val dirs = mapOf(
                "android.hardware.audio@2.0-impl.so" to "vendor/lib/hw", "android.hardware.audio.effect@2.0-impl.so" to "vendor/lib/hw",
                "audio.primary.default.so" to "vendor/lib/hw", "android.hardware.audio.common@2.0-util.so" to "vendor/lib",
            )
            var n = 0
            for (name in marker.readLines()) {
                val dir = dirs[name] ?: continue
                val f = File(root, "$dir/$name")
                if (f.isFile && !isLink(f) && sameContent("engines/common/audio32/$name", f) && f.delete()) n++
            }
            marker.delete()
            if (n > 0) log("audio: the engine's 32-bit audio HAL 2.0 is taken out again ($n files), the engine's 64-bit 4.0 host serves")
        }
    }

    private fun installAudio32Hal(boardAudio: List<File>): Boolean {
        if (isPure32Tree(root) || img.arch.foreign) return false
        fun is32BitElf(f: File) = runCatching {
            f.inputStream().use { i -> val h = ByteArray(5); i.read(h) == 5 && h[0] == 0x7f.toByte() && h[1] == 'E'.code.toByte() && h[4] == 1.toByte() }
        }.getOrDefault(false)
        if (!boardAudio.all { is32BitElf(it) }) return false
        val set = mapOf(
            "android.hardware.audio@2.0-impl.so" to "vendor/lib/hw",
            "android.hardware.audio.effect@2.0-impl.so" to "vendor/lib/hw",
            "audio.primary.default.so" to "vendor/lib/hw",
            "android.hardware.audio.common@2.0-util.so" to "vendor/lib",
        )
        return runCatching {
            val marker = File(root, "system/.aemu-parked/audio32-installed")
            val ours = if (marker.isFile) marker.readLines().toSet() else emptySet()
            // the firmware's own 32-bit audio implementation (anything but the files of this set) means its service has what it needs
            val foreignImpl = listOf("vendor/lib/hw", "system/vendor/lib/hw", "vendor/lib", "system/vendor/lib").any { d ->
                File(root, d).listFiles().orEmpty().any { f ->
                    f.isFile && f.name.startsWith("android.hardware.audio") && "-impl" in f.name && f.name.endsWith(".so") && f.name !in set && f.name !in ours
                }
            }
            if (foreignImpl) return false
            for ((name, dir) in set) {
                val dst = File(root, "$dir/$name")
                if ((dst.isFile || isLink(dst)) && name !in ours && !sameContent("engines/common/audio32/$name", dst)) {
                    log("audio: $dir/$name is the firmware's own, the engine's 32-bit audio HAL is not installed")
                    return false
                }
            }
            var n = 0
            for ((name, dir) in set) {
                val asset = "engines/common/audio32/$name"
                val dst = File(root, "$dir/$name")
                if (dst.isFile && dst.length() == eaSize(asset) && sameContent(asset, dst)) continue
                dst.parentFile?.mkdirs()
                if (isLink(dst)) Os.remove(dst.absolutePath)
                eaOpen(asset).use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
                dst.setReadable(true, false); dst.setExecutable(true, false)
                n++
            }
            marker.parentFile?.mkdirs()
            marker.writeText(set.keys.joinToString("\n"))
            log(if (n > 0) "audio: the engine's 32-bit audio HAL 2.0 installed for the firmware's 32-bit audio service ($n files; silent output module)"
                else "audio: the engine's 32-bit audio HAL 2.0 is in place")
            true
        }.getOrElse { log("audio: the engine's 32-bit audio HAL could not be installed: ${it.message}"); false }
    }

    /**
     * The engine's audio host for the 2.0 HAL (android.hardware.audio@2.0-service[-mediatek], built for 8.x) is of no use
     * to a firmware that brings its own, newer audio service (Android 12+: android.hardware.audio.service.mediatek, which
     * registers android.hardware.audio@7.x::IDevicesFactory): the host dlopen()s android.hardware.audio@2.0.so, which such
     * a tree does not have ("aemu-audio-host: dlopen android.hardware.audio@2.0.so: library not found"), exits with code 1
     * and init restarts it again and again ("vendor.audio-hal-2-0 crashed (code 1), restarting (n/12)"). It never could
     * register anything, so it goes; the firmware's service is the only audio HAL there.
     */
    private fun parkEngineAudioHostOfFirmwareWithOwnAudio() {
        if (!kernel.treble) return
        val boardAudio = hwPrograms("android.hardware.audio.service")
        if (boardAudio.isEmpty()) return
        // Added for AEmulator Plus (2026-11-14): a 32-bit board service with no 32-bit implementation left gets the engine's 32-bit
        // 2.0 audio HAL (engines/common/audio32) and keeps serving; the engine's 64-bit host is set aside as for any firmware with its own service
        // Modified for AEmulator Plus (2026-11-15): the 32-bit 2.0 set only serves a framework whose libaudiohal still asks for audio 2.0
        // (Android 11 and older). A firmware of 12+ asks for 7.1, 7.0, 6.0, 5.0, 4.0 (HyperOS 1.0 / Android 14, Xiaomi irqtpe:
        // "Could not get passthrough implementation for android.hardware.audio@4.0::IDevicesFactory/default", "Could not register Audio
        // Core API", exit 134, 12 restarts, AudioFlinger waits for IDevicesFactory 4.0 for ever, system_server stalls in StartAudioService),
        // so a 2.0 HAL is of no use to it, and with the set in place the engine's 64-bit host below (which registers 4.0 and 2.0) was
        // set aside as the "firmware with its own audio service". When the engine's 64-bit 4.0 route is there it is the one taken.
        val engine4Route = File(root, "vendor/lib64/hw/android.hardware.audio@4.0-impl.so").isFile &&
            hwPrograms("android.hardware.audio@2.0-service").any { f ->
                !isLink(f) && !runCatching { f.inputStream().use { i -> val h = ByteArray(5); i.read(h) == 5 && h[4] == 1.toByte() } }.getOrDefault(false)
            }
        val ownAudio32 = if (engine4Route) { removeAudio32Hal(); false } else installAudio32Hal(boardAudio)
        // Added for AEmulator Plus (2026-11-02). A board of 8 - 11 (Qualcomm) has a 32-bit audio service whose HAL implementation is
        // 32-bit too. The engine's manifest declares audio@4.0 and the engine's 4.0 implementation is 64-bit only, so the board's
        // service finds no implementation it can load ("Could not get passthrough implementation for
        // android.hardware.audio@4.0::IDevicesFactory/default", "Could not register Audio Core API", exit code 134, restarted 12
        // times, AudioFlinger waits for IDevicesFactory/default). Its Qualcomm back end needs the DSP, which is not here anyway. The
        // engine's 64-bit host (software audio, registers 4.0 and 2.0, effects 4.0) is the audio HAL of such a tree: the board's
        // service and its rc go aside instead, and the engine's stay.
        fun is32BitElf(f: File) = runCatching {
            f.inputStream().use { i -> val h = ByteArray(5); i.read(h) == 5 && h[0] == 0x7f.toByte() && h[1] == 'E'.code.toByte() && h[4] == 1.toByte() }
        }.getOrDefault(false)
        // Added for AEmulator Plus (2026-11-14). Android 11 on a 32-bit board (Samsung a30, LineageOS 18.1: a 32-bit
        // android.hardware.audio.service over android.hardware.audio@6.0-impl.so) is the same case with the engine's 2.0 HAL instead of 4.0:
        // the engine brings no 4.0 implementation for 11, so the check above never held and the engine's host was set aside for the
        // board's service. sanitize() had already set the board's 32-bit 6.0 implementation aside (the 64-bit one in /vendor/lib64/hw is
        // out of the 32-bit service's reach) and the manifest declares only the engine's 2.0, so the service aborted with "Could not get
        // passthrough implementation for android.hardware.audio@2.0::IDevicesFactory/default", "Could not register Audio Core API"
        // (exit 134), AudioFlinger waited for the 2.0 factory for ever and media.audio_policy never registered. The engine's 64-bit
        // 2.0 host serves such a tree, as long as the board has no 32-bit implementation of its own left in the tree.
        fun boardHas32BitAudioImpl() = listOf("vendor/lib/hw", "system/vendor/lib/hw", "vendor/lib", "system/vendor/lib").any { d ->
            File(root, d).listFiles().orEmpty().any { it.isFile && it.name.startsWith("android.hardware.audio@") && "-impl" in it.name && it.name.endsWith(".so") }
        }
        val engineHas4 = File(root, "vendor/lib64/hw/android.hardware.audio@4.0-impl.so").isFile
        val engineHas2 = File(root, "vendor/lib64/hw/android.hardware.audio@2.0-impl.so").isFile
        if (!ownAudio32 && boardAudio.all { is32BitElf(it) } && (engineHas4 || (engineHas2 && !boardHas32BitAudioImpl())) &&
            hwPrograms("android.hardware.audio@2.0-service").any { !isLink(it) && !is32BitElf(it) }) {
            var m = 0
            for (f in boardAudio) {
                for (rc in rcFilesRunning(f.name)) if (parkFile(rc)) m++
                if (parkFile(f)) m++
            }
            if (m > 0) log("audio: the firmware's audio service is 32-bit and has no implementation here, the engine's 64-bit audio host serves instead ($m set aside)")
            return
        }
        var n = 0
        for (f in hwPrograms("android.hardware.audio@2.0-service")) {
            for (rc in rcFilesRunning(f.name)) if (parkFile(rc)) n++
            if (parkFile(f)) n++
        }
        if (n > 0) log("audio: the firmware has its own audio service, the engine's 2.0 audio host is set aside ($n)")
    }

    /**
     * Added for AEmulator Plus (2026-11-03). The engine's 32-bit audio host dlopen()s the HAL implementation by its bare
     * name, which a vendor program's default linker namespace finds only directly in /vendor/lib, while a board keeps it in
     * /vendor/lib/hw: "aemu-audio-host: dlopen android.hardware.audio@2.0-impl.so: library not found", exit code 1, restarted
     * 12 times, audioserver waits for IDevicesFactory/default for ever ("Audioserver died", media.audio_policy never
     * registers). AudioImplLibs has the whole story; this makes the implementation reachable and lets the host whose
     * implementation name the board has be the one that runs (both rcs define "service audio-hal-2-0", the later one wins,
     * and that was the engine's plain one, which asks for the non-MediaTek name a MediaTek board does not have).
     */
    private fun fixAudioHostImplLookupOfPure32Treble() {
        if (!kernel.treble || !isPure32Tree(root)) return
        runCatching { AudioImplLibs.expose(root, log) }.onFailure { log("audio: HAL implementation check failed: ${it.message}") }
        var n = 0
        for (rc in AudioImplLibs.rcsToPark(root)) if (parkFile(rc)) n++
        if (n > 0) log("audio: the board's implementation is ${AudioImplLibs.IMPL_MEDIATEK}, the engine's plain audio rc is set aside so the MediaTek audio host runs ($n)")
    }

    /**
     * A 32-bit firmware's Codec2 HAL (android.hardware.media.c2@1.2-mediatek) runs under qemu-arm and takes qemu down with
     * SIGSEGV ("QEMU internal SIGSEGV {code=MAPERR, addr=0x148}" in libqemu_arm.so, exit code 139) as soon as it is started
     * and again in every HwBinder thread after it registered its IComponentStore; init restarts it 12 times. It fronts the
     * board's hardware codecs, which are not here: software decoding goes through media.swcodec and does not need it.
     * Its service is set aside like the sensors one; dropHalsWithoutService() then takes its entry out of the manifests, so
     * nothing waits for the store.
     */
    private fun parkCodec2HalOfPure32Treble() {
        if (!kernel.treble || !isPure32Tree(root)) return
        var n = 0
        for (prefix in C2_HAL_PREFIXES) for (f in hwPrograms(prefix)) {
            for (rc in rcFilesRunning(f.name)) if (parkFile(rc)) n++
            if (parkFile(f)) n++
        }
        if (n > 0) log("media: the board's Codec2 HAL fronts hardware codecs that are not here, its service is set aside ($n); software codecs are used")
    }

    /**
     * Added for AEmulator Plus (2026-11-01): the AIDL packages whose board service parkVendorHalsThatCannotLink() / the Codec2
     * parking set aside. restoreFirmwareAidlDeclarations() rebuilds the board's declarations as aemu-fw-*.xml fragments after
     * dropHalsWithoutService() took them out, which put IComponentStore/default and IUsbGadget/default back and made the
     * framework wait for them again; these packages are not restored.
     */
    private fun parkedHalPackages(): Set<String> {
        val parkedNames = File(root, "system/.aemu-parked").list().orEmpty().map { it.substringAfterLast('#') }
        val out = HashSet<String>()
        if (parkedNames.any { n -> C2_HAL_PREFIXES.any { n.startsWith(it) } }) out += "android.hardware.media.c2"
        if (parkedNames.any { it.startsWith("android.hardware.usb-service.") }) {
            out += "android.hardware.usb"; out += "android.hardware.usb.gadget"
        }
        if (parkedNames.any { n -> USB_GADGET_PREFIXES.any { n.startsWith(it) } }) out += "android.hardware.usb.gadget"
        return out
    }

    /** programs (and rc files) of a board's USB gadget HAL: android.hardware.usb.gadget@1.2-service.droidlogic, ...gadget-service... */
    private val USB_GADGET_PREFIXES = listOf("android.hardware.usb.gadget@", "android.hardware.usb.gadget-")

    /**
     * Added for AEmulator Plus (2026-11-07): the board's USB gadget HAL (an Amlogic Android TV's
     * android.hardware.usb.gadget@1.2-service.droidlogic) aborts as soon as it starts. AOSP's UsbGadget constructor checks that
     * the configfs gadget (/config/usb_gadget/g1/os_desc) exists and calls abort() when it does not, and the guest has no USB
     * device controller, so it never will: "UsbGadget::UsbGadget() ... abort", exit code 134. The engine starts the service
     * again and again, a core dump of the translator each time (hundreds of them in aemu_crash.log), while the declaration stays in
     * the manifest and UsbService / UsbDeviceManager in system_server wait for IUsbGadget/default, which never registers, so the
     * boot does not finish.
     *
     * Nothing here could use the HAL, so the program goes aside, and the rc file with it when the service is the only one in
     * that file (an rc that also starts another service stays, the missing program is then the evidence dropHalsWithoutService()
     * looks for). dropHalsWithoutService() takes the declaration out of the manifests, and the framework runs without a gadget
     * HAL, as it does on the Qualcomm boards parkVendorHalsThatCannotLink() handles.
     */
    private fun parkUsbGadgetHal() {
        if (!kernel.treble) return
        var n = 0
        for (prefix in USB_GADGET_PREFIXES) for (f in hwPrograms(prefix)) {
            for (rc in rcFilesRunning(f.name)) {
                val services = runCatching { rc.readLines().count { it.trim().startsWith("service ") } }.getOrDefault(2)
                if (services == 1 && parkFile(rc)) n++
            }
            if (parkFile(f)) n++
        }
        if (n > 0) log("usb: the board's USB gadget HAL aborts at start (no gadget controller here) and was restarted for ever, " +
            "its service is set aside ($n) and the declaration is dropped")
    }

    /**
     * Added for AEmulator Plus (2026-12-06): two Qualcomm services of a 32-bit Wear OS board (Pixel Watch 2, TWD9) that exit
     * with code 1 as soon as they start and are restarted 12 times each, 3 s apart, from the first second of the boot:
     *   android.hardware.boot@1.2-service: "[libfs_mgr]ReadDefaultFstab(): failed to find device default fstab",
     *     "Could not read merge status", "Could not initialize BootControl module" (a fstab and a slot A/B layout are what the
     *     guest does not have; nothing in a boot of the emulator asks the A/B boot control HAL for anything);
     *   vendor.qti.hardware.qteeconnector@1.0-service: "getService() failed" (it connects to a QSEE service, and there
     *     is no secure world here; the board's TEE KeyMint and gatekeeper services are set aside for the same reason).
     * Only a pure 32-bit treble tree is touched (the log that showed this is one), the programs and the rc files that carry
     * nothing else are set aside, and dropHalsWithoutService() takes their declarations out of the manifests.
     */
    private fun parkCrashLoopingQualcommHalsOfPure32Treble() {
        if (!kernel.treble || !isPure32Tree(root)) return
        var n = 0
        for (prefix in listOf("android.hardware.boot@", "vendor.qti.hardware.qteeconnector@")) for (f in hwPrograms(prefix)) {
            for (rc in rcFilesRunning(f.name)) {
                val services = runCatching { rc.readLines().count { it.trim().startsWith("service ") } }.getOrDefault(2)
                if (services == 1 && parkFile(rc)) n++
            }
            if (parkFile(f)) n++
        }
        if (n > 0) log("HALs: the boot control and QTEE connector services of this board exit at start (no fstab, no secure world) and were restarted 12 times each, set aside ($n)")
    }

    /**
     * Added for AEmulator Plus (2026-11-01): vendor HAL services of a 64-bit treble image that cannot LINK, and that the
     * framework then waits for until the watchdog kills system_server (zygote then exits with code 137).
     *
     * bringSwiftShaderDepsWithoutVndk() puts the engine's old HIDL stack (libhidlbase / libhwbinder / libhidltransport of
     * aemu-vndk) into /vendor/lib64, because the passthrough graphics mapper needs it. Every other vendor HIDL library of an
     * Android 15-17 board was built against the NEW stack and finds symbols missing in it:
     *   vendor.qti.media.c2@1.0-service: cannot locate symbol "...return_status16onValueRetrievalEv" (libcodec2_vndk.so)
     *   android.hardware.usb-service.qti: cannot locate symbol "...BpHwRefBase10onFirstRefEv" (android.hardware.usb.gadget@1.1.so)
     * The services exit with code 1 and init restarts them 12 times, while their manifest entries stay: Codec2Client waits for
     * "android.hardware.media.c2.IComponentStore/default" for ever (the boot is stuck on it), and UsbService.onUserSwitching
     * blocks on "android.hardware.usb.gadget.IUsbGadget/default" in ActivityManager's handler until the watchdog ("Blocked in
     * handler on ActivityManager ... for 65s", "WATCHDOG KILLING SYSTEM PROCESS").
     *
     * Neither service has anything to drive here (no Venus /dev/video32, no USB gadget controller; media.swcodec serves the
     * codecs), so, as for the 32-bit boards, the service and its rc go aside and dropHalsWithoutService() takes the
     * declarations out of the manifests. A service is set aside only when none of the three vendor stack libraries carries the
     * symbol it needs, so an engine that keeps the board's own stack (or a board that links) keeps its services.
     */
    private fun parkVendorHalsThatCannotLink() {
        if (!kernel.treble || isPure32Tree(root)) return
        val stack = listOf("libhidlbase.so", "libhwbinder.so", "libhidltransport.so")
            .map { File(root, "vendor/lib64/$it") }.filter { it.isFile }
        if (stack.isEmpty()) return
        // the symbols each library DEFINES (a plain search of the file text also hits a library that only imports the symbol:
        // libhidlbase's own dynstr names BpHwRefBase::onFirstRef, which the vendor namespace cannot resolve all the same)
        val defined = stack.mapNotNull { f -> runCatching { ElfPatch.dynSyms64(f)?.defined }.getOrNull() }
        if (defined.isEmpty()) return
        fun lacks(sym: String) = defined.none { sym in it }
        val cases = listOf(
            Triple("vendor.qti.media.c2@", "_ZNK7android8hardware7details13return_status16onValueRetrievalEv", "media: the board's Codec2 HAL"),
            Triple("android.hardware.usb-service.", "_ZN7android8hardware11BpHwRefBase10onFirstRefEv", "usb: the board's USB HAL"))
        for ((prefix, sym, what) in cases) {
            val progs = hwPrograms(prefix)
            if (progs.isEmpty() || !lacks(sym)) continue
            var n = 0
            for (f in progs) {
                for (rc in rcFilesRunning(f.name)) if (parkFile(rc)) n++
                if (parkFile(f)) n++
            }
            if (n > 0) log("$what cannot link against the HIDL stack in /vendor/lib64 (no $sym) and drives hardware that is not here, " +
                "its service is set aside ($n)")
        }
    }

    /**
     * Added for AEmulator Plus (2026-11-04). sanitize() (once, at import) and the vendor-HAL pass of installNative64() (every
     * start) set the firmware's vendor HAL files aside on the assumption that the guest is ARM and that the engine's own ARM
     * HAL set takes their place. An x86 / x86-64 firmware gets none of that set (see "the engine's N arm/arm64 files ... are
     * not installed"), so what they set aside was the only audio HAL implementation the tree had: the audio service
     * (32-bit in Android 10 x86-64, it runs under libqemu_i386.so) found no android.hardware.audio@4.0-impl.so and no
     * android.hardware.audio.effect@4.0-impl.so in /vendor/lib/hw and aborted ("Could not register audio core API 2, 4 nor 5",
     * exit 134, restarted 12 times), and AudioFlinger waited for IDevicesFactory/default for ever.
     * Images imported before the fix in sanitize() have those files in system/.aemu-parked: they are put back here. Files the
     * kernel's own firmwareAside list names stay aside.
     */
    private fun restoreForeignAudioHal() {
        if (!img.arch.foreign || !kernel.treble) return
        val aside = File(root, "system/.aemu-parked")
        val re = Regex("^(vendor|system#vendor|odm|system)#lib(64)?#hw#(android\\.hardware\\.(audio|audio\\.effect|soundtrigger)@[0-9.]+-impl[A-Za-z0-9_.-]*\\.so|audio\\.[A-Za-z0-9_.-]+\\.so)$")
        var n = 0
        for (p in aside.listFiles().orEmpty()) {
            if (!p.isFile || !re.matches(p.name) || p.name in kernel.firmwareAside) continue
            val dst = File(root, p.name.replace('#', '/'))
            if (dst.isFile || isLink(dst)) continue
            dst.parentFile?.mkdirs()
            if (p.renameTo(dst)) { dst.setReadable(true, false); dst.setExecutable(true, false); n++; log("audio: ${dst.relativeTo(root).path}: the firmware's own file is back (${img.arch.id} firmware)") }
        }
        if (n > 0) log("audio: $n HAL files of the ${img.arch.id} firmware put back")
    }

    /**
     * Modified for AEmulator Plus (2026-10-31): HAL services of a 32-bit treble board that can never work here because the
     * hardware module they front is not in the tree, and that the framework then waits for.
     *
     *  - android.hardware.gatekeeper@1.0-service is a passthrough over a vendor module (gatekeeper.<board>.so); without one
     *    HIDL_FETCH_IGatekeeper aborts ("Unable to open GateKeeper HAL", exit 134) on every start. (A TEE firmware's one was
     *    already set aside by useSoftwareKeymasterOnPure32(); a board with no module at all, e.g. a soundbar, was not.)
     *  - android.hardware.camera.provider@2.4-service fronts camera.<board>.so; without it the provider finds no module
     *    ("Could not load camera HAL module: -2") and registers nothing, while the manifest still declares it and
     *    cameraserver waits. A TV or soundbar has no camera at all.
     *    The engine's own camera.default.so / camera.aemu_host.so (the HAL1 host-camera bridge) do not count as a module:
     *    they sit in the tree and used to keep the provider alive.
     *  - android.hardware.tv.cec@1.0-service fronts hdmi_cec.<board>.so; without one it exits with code 1 on every start
     *    ("Passthrough failed to load legacy HAL") and HdmiControlService waits for IHdmiCec/default. It goes the same way,
     *    and the hdmi.cec feature is declared unavailable so that the service is not started.
     *
     * The service and its rc go aside; dropHalsWithoutService() then takes the declaration out of the manifests (gatekeeperd
     * falls back to its software GateKeeper, cameraserver sees no provider). A board that does ship the module keeps the service.
     */
    private fun parkHalsWithoutModuleOfPure32Treble() {
        if (!kernel.treble) return
        val pure32 = isPure32Tree(root)
        var n = 0
        for ((prefix, id) in MODULE_HALS) {
            // gatekeeper and camera were only ever judged on 32-bit trees; the CEC HAL has no such limit.
            // Modified 2026-11-04: an x86 / x86-64 firmware is judged too. None of the engine's HALs is installed for it, so
            // its own gatekeeper / camera provider services are the ones that run, and without the hardware module they front
            // they die on every start ("Unable to open GateKeeper HAL", "Could not get passthrough implementation for
            // android.hardware.camera.provider@2.4::ICameraProvider/legacy/0") while the manifest still declares them.
            if (!pure32 && !img.arch.foreign && id != "hdmi_cec") continue
            if (hasHwModule(id, !pure32)) continue
            for (f in hwPrograms(prefix)) {
                for (rc in rcFilesRunning(f.name)) if (parkFile(rc)) n++
                if (parkFile(f)) { n++; log("${f.name}: set aside (the board has no $id hardware module, the service cannot start)") }
            }
        }
        if (n > 0) log("HALs without a hardware module set aside: $n")
    }

    /**
     * Added for AEmulator Plus (2026-11-14). An emulator-style firmware (Cuttlefish / "Google HPE device", Android 12L x86-64)
     * starts android.hardware.keymaster@4.1-service.remote. That program is a client: it opens a channel to a keymaster that runs
     * on the emulator's host (a /dev/hvc* serial node or a vsock) and the phone has no such host side:
     *
     *   keymaster@4.1-service.remote: service4.cpp:54] Could not connect to keymaster: No such file or directory
     *   Abort message: 'Could not connect to keymaster: No such file or directory'   (exit 134, restarted every start)
     *
     * It can never register IKeymasterDevice, so the service and its rc go aside (as the gatekeeper .remote one does: no hardware
     * module) and dropHalsWithoutService() takes the declaration out of the manifests; the "android.security.keystore" stand-in
     * (GuestVm, aemu-keystore) then serves the legacy keystore calls. Only the ".remote" build of an x86 / x86-64 tree: a keymaster
     * service that does not need a host (the AOSP software one, a TEE one the engine handles elsewhere) is left alone.
     */
    private fun parkRemoteKeymasterOfForeignTree() {
        if (!kernel.treble || !img.arch.foreign) return
        // Modified for AEmulator Plus (2026-11-14): a vsoc_kiwi_ firmware keeps its keymaster; the answerer is its host side
        if (x86KeymasterAnswererWanted()) { restoreRemoteKeymaster(); return }
        var n = 0
        for (f in hwPrograms("android.hardware.keymaster@")) {
            if (!f.name.contains("-service.remote")) continue
            for (rc in rcFilesRunning(f.name)) if (parkFile(rc)) n++
            if (parkFile(f)) { n++; log("${f.name}: set aside (it talks to a keymaster on the emulator's host, none here: \"Could not connect to keymaster\", exit 134)") }
        }
        if (n > 0) log("keymaster: remote keymaster service set aside ($n); keystore is served by the stand-in")
    }

    /**
     * Added for AEmulator Plus (2026-11-14). allocator@2.0-service (x86-64 engine build) aborts at registerAsService():
     *
     *   F HidlSupport: getOrCreateCachedBinder gBnConstructorMap returned null for android.hardware.graphics.allocator@2.0::IAllocator
     *   #07 /apex/com.android.vndk.v32/lib64/android.hardware.graphics.allocator@2.0.so (IAllocator::interfaceChain)
     *   #03 /vendor/lib64/libhidlbase.so (getOrCreateCachedBinder)
     *
     * Two copies of libhidlbase are loaded. The interface library comes from the VNDK APEX, whose namespace loads its own
     * libhidlbase.so (830064 bytes in the log) and registers the BnHwAllocator constructor in THAT copy's map; the service itself
     * runs from /vendor/lib64/libhidlbase.so (830320 bytes, a byte-identical copy of /system/lib64's) and looks in its own, empty
     * map. The copy is not the firmware's: it is dated with the first start of the image, mode 755, together with libbase, libc++,
     * libcutils, libhardware and libprocessgroup of the platform, which the closure copy for the passthrough mapper / GL bridge
     * of an earlier start put into /vendor/lib64 while the tree had no VNDK package in place yet. bringSwiftShaderDepsWithoutVndk()
     * never takes them out again once the package is there ("hasVndkPackage: nothing else to bring").
     *
     * With a VNDK package the vendor and sphal namespaces see these libraries through their link to the VNDK namespace, so a copy
     * of the platform's file in /vendor/lib64 is only ever a second instance. A copy that is byte-identical to the platform's file
     * or to the VNDK one is not the firmware's own library: it goes aside (system/.aemu-parked), and the one instance is left.
     */
    private fun dropStalePlatformCopiesInVendor() {
        // Modified for AEmulator Plus (2026-11-17): every architecture, not only x86-64. On arm64 the same closure copy ran on the first
        // start (the VNDK apex is unpacked after the tree fixer) and left the firmware's Android 17 libbase.so & co. in /vendor/lib64,
        // shadowing the VNDK 33 ones the board's vendor binaries are built for (health-service.qti: cannot locate symbol
        // android::base::WriteStringToFd(const std::string&, borrowed_fd)). Only copies byte-identical to the platform's or the VNDK's are touched.
        if (!kernel.treble || isPure32Tree(root)) return
        val vndkDirs = File(root, "apex").listFiles().orEmpty()
            .filter { it.isDirectory && Regex("com\\.android\\.vndk\\.v\\d+").matches(it.name) }
            .map { File(it, "lib64") }.filter { it.isDirectory }
        if (vndkDirs.isEmpty()) return
        val platformDirs = listOf("system/lib64", "system/system/lib64").map { File(root, it) }
        val gone = ArrayList<String>()
        for (n in STALE_VENDOR_PLATFORM_LIBS) {
            val v = File(root, "vendor/lib64/$n")
            if (!v.isFile) continue
            val vndk = vndkDirs.map { File(it, n) }.firstOrNull { it.isFile } ?: continue    // (no VNDK copy: nothing else would serve it)
            val platform = platformDirs.map { File(it, n) }.firstOrNull { it.isFile }
            val duplicate = runCatching {
                listOfNotNull(platform, vndk).any { p -> p.length() == v.length() && p.readBytes().contentEquals(v.readBytes()) }
            }.getOrDefault(false)
            if (!duplicate) continue
            if (parkFile(v)) gone += n
            else log("GL: stale /vendor/lib64/$n could not be set aside")
        }
        if (gone.isNotEmpty()) log("GL: copies of the platform's libraries taken out of /vendor/lib64 (the VNDK package serves them; a second " +
            "libhidlbase.so has its own empty BnConstructorMap, \"gBnConstructorMap returned null\" in allocator@2.0-service): ${gone.joinToString()}")
    }

    /**
     * Added for AEmulator Plus (2026-11-17). True when the tree has a VNDK package (com.android.vndk.v*): unpacked under /apex, or
     * still a parked / preinstalled *.apex(capex) that the engine unpacks later in the same start. The tree fixer runs BEFORE that
     * unpacking, so on the first start the unpacked directory was not there yet, "no VNDK package" was concluded and the platform's
     * libbase / libhidlbase / libutils... were copied into /vendor/lib64, where they shadow the VNDK copies for good.
     */
    private fun vndkPackageUnpackedOrPending(): Boolean {
        val re = Regex("com\\.android\\.vndk\\.v\\d+")
        val unpacked = File(root, "apex").listFiles().orEmpty().any { it.isDirectory && re.matches(it.name) && File(it, "lib64").isDirectory }
        if (unpacked) return true
        val pk = Regex(".*com\\.android\\.vndk\\.v\\d+\\.c?apex$")
        val bare = Regex("com\\.android\\.vndk\\.v\\d+")
        return listOf("system/.aemu-parked", "system/apex", "system/system_ext/apex", "system_ext/apex", "system/system/apex",
                "system/product/apex", "product/apex").any { d ->
            File(root, d).listFiles().orEmpty().any { f ->
                pk.matches(f.name) ||
                    // A generic system image keeps its VNDK snapshots (v30...v34) as plain directories, not *.apex files; fixApex()
                    // moves them into /apex later in the same fixup. Without this a freshly imported GSI still concluded "no VNDK
                    // package" and got the engine's VNDK-28 libraries copied into /vendor/lib64, which SurfaceFlinger of 14 aborts on
                    // ("gralloc-mapper is missing", code 134). A tree that had booted once never took that path.
                    (f.isDirectory && bare.matches(f.name) && File(f, "lib64").isDirectory)
            }
        }
    }

    /**
     * Added for AEmulator Plus (2026-11-17). The firmware's audio effect HAL (android.hardware.audio.effect@N-impl.so, Android 15+ build)
     * imports EffectCreateOnDevice from libeffects.so. The engine lays its older libeffects.so over /vendor/lib64's, which lacks it:
     * "dlopen failed: cannot locate symbol EffectCreateOnDevice" for effect 7.0, 6.0, 5.0, 4.0, then "Could not register Audio Effect API"
     * (abort) and AudioFlinger waits for IDevicesFactory for ever. The engine's aemu-audio directory has a libeffects.so / libeffectsconfig.so
     * pair that does define it; that pair goes over the old one (the original is kept in system/.aemu-vintf-orig). Every start.
     */
    private fun useEffectsLibWithCreateOnDevice() {
        if (!kernel.treble || isPure32Tree(root)) return
        val sym = "EffectCreateOnDevice"
        val wanted = File(root, "vendor/lib64/hw").listFiles().orEmpty().any { f ->
            f.isFile && f.name.startsWith("android.hardware.audio.effect@") && f.name.endsWith("-impl.so") &&
                runCatching { ElfPatch.dynSyms64(f)?.undefined?.contains(sym) == true }.getOrDefault(false)
        }
        if (!wanted) return
        val dst = File(root, "vendor/lib64/libeffects.so")
        if (runCatching { ElfPatch.dynSyms64(dst)?.defined?.contains(sym) == true }.getOrDefault(false)) return
        val dirs = listOfNotNull(kernel.ownLibDirs["vendor#bin#hw#android.hardware.audio.service"]?.substringBefore(':'), "vendor/lib64/aemu-audio")
        val srcDir = dirs.map { File(root, it) }.firstOrNull { d ->
            runCatching { ElfPatch.dynSyms64(File(d, "libeffects.so"))?.defined?.contains(sym) == true }.getOrDefault(false) &&
                File(d, "libeffectsconfig.so").isFile
        }
        if (srcDir == null) { log("audio: the firmware's effect HAL needs $sym and no libeffects.so in the tree defines it"); return }
        val origDir = File(root, "system/.aemu-vintf-orig")
        val done = ArrayList<String>()
        for (n in listOf("libeffects.so", "libeffectsconfig.so")) {
            val d = File(root, "vendor/lib64/$n")
            runCatching {
                if (d.isFile) { backupOnce(d, File(origDir, d.relativeTo(root).path.replace('/', '#'))); d.setWritable(true) }
                File(srcDir, n).copyTo(d, overwrite = true)
                d.setReadable(true, false); d.setExecutable(true, false); done += n
            }.onFailure { log("audio: $n could not be replaced in /vendor/lib64: ${it.message}") }
        }
        if (done.isNotEmpty()) log("audio: the effect HAL needs $sym: ${done.joinToString()} of ${srcDir.relativeTo(root).path} put into /vendor/lib64")
    }

    /**
     * Added for AEmulator Plus (2026-12-05). The engine's libeffectsconfig.so (the one that has EffectCreateOnDevice beside it, see
     * [useEffectsLibWithCreateOnDevice]) is built against the engine's own libtinyxml2.so (aemu-vndk). [bringFirmwareHidlStackForAudio]
     * puts the FIRMWARE's libtinyxml2.so into the audio service's directory, which comes first in the library path, and the
     * developer preview of 17 / "18" (DP21) has one whose XMLPrinter no longer has the constructor the engine's library calls:
     *   "Could not load /vendor/lib64/hw/android.hardware.audio.effect@7.0-impl.so from default namespace: dlopen failed: cannot
     *    locate symbol _ZN8tinyxml210XMLPrinterC1EP7__sFILEbi referenced by /vendor/lib64/aemu-audio/libeffectsconfig.so"
     * then "Could not register Audio Effect API" (abort), and AudioFlinger waits for IDevicesFactory for ever.
     *
     * The firmware's tinyxml2 must stay (its own libraries in the directory want the new one), so the engine's old one is added
     * beside it under another name (same length rule as [TS_COMPAT_NAME]: a DT_NEEDED string is rewritten in place and may not grow;
     * "libaemutx2.so" is shorter than "libtinyxml2.so") and libeffectsconfig.so alone is pointed at it. Done only when a
     * libeffectsconfig.so has tinyxml2 symbols that the tinyxml2 next to it does not define and the engine's one defines all of
     * them; every start, since the engine's files are laid again at every start.
     */
    private fun keepEffectsConfigOnATinyxml2ItCanLink() {
        if (!kernel.treble || isPure32Tree(root)) return
        val compat = "libaemutx2.so"
        val engineTx = kernel.ownVndkDir?.let { File(root, "$it/libtinyxml2.so") }?.takeIf { it.isFile } ?: return
        val engineDefs = runCatching { ElfPatch.dynSyms64(engineTx)?.defined }.getOrNull() ?: return
        val audioDir = kernel.ownLibDirs["vendor#bin#hw#android.hardware.audio.service"]?.substringBefore(':')
        val dirs = listOfNotNull(audioDir, "vendor/lib64").distinct().map { File(root, it) }.filter { it.isDirectory }
        val done = ArrayList<String>()
        for (d in dirs) {
            val cfg = File(d, "libeffectsconfig.so").takeIf { it.isFile } ?: continue
            // (a copy that was redirected at an earlier start has no libtinyxml2.so among its DT_NEEDED any more: nothing to do)
            if (runCatching { ElfPatch.needed64(cfg) }.getOrNull()?.contains("libtinyxml2.so") != true) continue
            val cfgSyms = runCatching { ElfPatch.dynSyms64(cfg) }.getOrNull() ?: continue
            val wanted = cfgSyms.undefined.filter { it.contains("tinyxml2") }
            if (wanted.isEmpty()) continue
            val here = File(d, "libtinyxml2.so")
            // the library the dynamic linker will find first for this one: the one beside it, else the engine's own
            val provider = if (here.isFile) runCatching { ElfPatch.dynSyms64(here)?.defined }.getOrNull() else engineDefs
            if (provider == null || provider.containsAll(wanted)) continue   // it links as it is
            val missing = wanted.filter { it !in provider }
            if (!engineDefs.containsAll(wanted)) {
                log("audio: ${cfg.relativeTo(root).path} needs tinyxml2 symbols that neither the firmware's nor the engine's libtinyxml2.so define: " +
                    wanted.filter { it !in engineDefs }.take(3).joinToString())
                continue
            }
            runCatching {
                val dst = File(d, compat)
                if (!(dst.isFile && dst.length() == engineTx.length())) {
                    if (dst.isFile) dst.setWritable(true)
                    engineTx.copyTo(dst, overwrite = true)
                }
                dst.setReadable(true, false); dst.setExecutable(true, false)
                val n = ElfPatch.redirectNeeded64(cfg, "libtinyxml2.so", compat)
                if (n > 0) {
                    done.add("${cfg.relativeTo(root).path} (${missing.size} symbol(s) missing in the firmware's, e.g. ${missing.first()})")
                } else {
                    log("audio: ${cfg.relativeTo(root).path} has no DT_NEEDED libtinyxml2.so to redirect")
                }
            }.onFailure { log("audio: libtinyxml2 compat for ${cfg.relativeTo(root).path} failed: ${it.message}") }
        }
        if (done.isNotEmpty()) log("audio: the firmware's libtinyxml2.so lacks what the engine's libeffectsconfig.so calls, it now uses the engine's copy ($compat): ${done.joinToString()}")
    }

    /**
     * Added for AEmulator Plus (2026-11-17). dropHalsWithoutService() only looked at the vendor manifests. A board that declares its
     * Codec2 store in ODM's manifest (odm/etc/vintf/manifest.xml: android.hardware.media.c2@1.0 IComponentStore/default) kept the
     * declaration after parkVendorHalsThatCannotLink() set vendor.qti.media.c2@1.0-service (the only registrant of "default") aside, and
     * Codec2Client waited for ever ("Waited one second for android.hardware.media.c2@1.0::IComponentStore/default"). Only that one
     * instance goes: the Dolby / QTI-audio Codec2 services register other instances (default1, ...) that must stay declared.
     */
    private fun dropDeadC2DefaultInstanceInOdm() {
        if (!kernel.treble) return
        val present = listOf("vendor/bin/hw", "system/vendor/bin/hw", "system/bin/hw").flatMap { d -> File(root, d).list().orEmpty().toList() }
        if (present.any { n -> C2_HAL_PREFIXES.any { n.startsWith(it) } }) return           // a real "default" provider exists
        val parkedNames = File(root, "system/.aemu-parked").list().orEmpty().map { it.substringAfterLast('#') }
        if (parkedNames.none { n -> C2_HAL_PREFIXES.any { n.startsWith(it) } }) return      // nothing was set aside: not our case
        val files = listOf("odm/etc/vintf/manifest.xml", "odm/manifest.xml", "system/odm/etc/vintf/manifest.xml").map { File(root, it) } +
            listOf("odm/etc/vintf/manifest", "system/odm/etc/vintf/manifest").flatMap { d -> File(root, d).listFiles().orEmpty().filter { it.name.endsWith(".xml") } }
        val origDir = File(root, "system/.aemu-vintf-orig")
        val hal = Regex("[ \\t]*<hal\\b[^>]*>.*?</hal>[ \\t]*\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
        val inst = Regex("[ \\t]*<fqname>\\s*@1\\.\\d+::IComponentStore/default\\s*</fqname>[ \\t]*\\r?\\n?")
        // (two spellings of the same entry: <fqname>@1.0::IComponentStore/default</fqname>, or <interface><name>IComponentStore</name>
        // <instance>default</instance></interface>)
        val ifaceBlock = Regex("[ \\t]*<interface>(?:(?!</interface>).)*?<name>\\s*IComponentStore\\s*</name>(?:(?!</interface>).)*?</interface>[ \\t]*\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
        val instDefault = Regex("[ \\t]*<instance>\\s*default\\s*</instance>[ \\t]*\\r?\\n?")
        for (f in files) {
            if (!f.isFile) continue
            runCatching {
                val text = f.readText()
                var changed = false
                val out = hal.replace(text) { m ->
                    val v = m.value
                    if (!Regex("<name>\\s*android\\.hardware\\.media\\.c2\\s*</name>").containsMatchIn(v)) return@replace v
                    var h = inst.replace(v, "")
                    h = ifaceBlock.replace(h) { b ->
                        val nb = instDefault.replace(b.value, "")
                        if (nb == b.value || Regex("<instance>").containsMatchIn(nb)) nb else ""    // no instance left: the interface goes
                    }
                    if (h == v) return@replace v
                    changed = true
                    // a HAL entry left with no interface/fqname/instance is empty: dropped whole
                    if (!Regex("<fqname>|<interface>").containsMatchIn(h)) "" else h
                }
                if (changed) {
                    backupOnce(f, File(origDir, f.relativeTo(root).path.replace('/', '#')))
                    f.setWritable(true); f.writeText(out)
                    log("${f.relativeTo(root).path}: the Codec2 store instance \"default\" has no service (the board's one is set aside), declaration dropped")
                }
            }.onFailure { log("${f.name}: Codec2 declaration not checked: ${it.message}") }
        }
    }

    /** the HIDL / base libraries of the platform that the closure copy of an earlier start may have left in /vendor/lib64 of an x86-64 tree */
    /** Added for AEmulator Plus (2026-11-18): see giveOldHwbinderItsThreadStore(). The name fits the "libdl.so" entry it replaces (8 characters). */
    private val TS_COMPAT_NAME = "aemts.so"
    private val TS_COMPAT_ASSET = "engines/common/libaemu_tscompat.so"

    private val STALE_VENDOR_PLATFORM_LIBS = listOf("libhidlbase.so", "libhwbinder.so", "libhidltransport.so", "libbase.so", "libutils.so",
        "libcutils.so", "libc++.so", "libprocessgroup.so", "libhardware.so")

    /** HAL services that are a passthrough over a vendor hardware module: program prefix -> hw_get_module() id */
    private val MODULE_HALS = listOf(
        "android.hardware.gatekeeper@" to "gatekeeper",
        "android.hardware.camera.provider@" to "camera",
        // HDMI-CEC: Cec.cpp's hw_get_module("hdmi_cec") fails ("hw_get_module default failed: -2", "Passthrough failed to
        // load legacy HAL"), the service exits with code 1 and init restarts it; the framework (HdmiControlService)
        // meanwhile waits for IHdmiCec/default for ever. A CEC line is hardware nothing here can stand in for.
        "android.hardware.tv.cec@" to "hdmi_cec")

    /**
     * True when the tree has a real hardware module for [id] (hw_get_module): <id>.<variant>.so. The HIDL impl libraries are
     * not it, and neither are the stand-ins the engine puts into the tree itself (camera.default.so and camera.aemu_host.so
     * are the engine's HAL1 host-camera bridge: it is no module for a HIDL camera provider, which fails on it with
     * "Could not load camera HAL module: -2" and never registers while the manifest still declares it).
     */
    private fun hasHwModule(id: String, lib64: Boolean = false): Boolean {
        val dirs = listOf("vendor/lib/hw", "system/vendor/lib/hw", "odm/lib/hw", "system/lib/hw") +
            (if (lib64) listOf("vendor/lib64/hw", "system/vendor/lib64/hw", "odm/lib64/hw", "system/lib64/hw") else emptyList())
        return dirs.any { d ->
            File(root, d).listFiles().orEmpty().any { f ->
                val n = f.name
                f.isFile && n.startsWith("$id.") && n.endsWith(".so") && "@" !in n &&
                    !n.startsWith("$id.device") && !n.startsWith("$id.provider") &&
                    !(id == "camera" && isEngineCameraStub(f))
            }
        }
    }

    /** a camera HAL file that the engine itself installed (by name or by content), not the firmware's */
    private fun isEngineCameraStub(f: File): Boolean {
        if (f.name == HalNames.CAMERA_LEGACY) return true
        // (HalNames.CAMERA is a name a firmware may carry itself: only a file with the bytes of one of our builds counts)
        if (f.name == HalNames.CAMERA && cameraHalAssets.any { a -> runCatching { eaSize(a) == f.length() && sameContent(a, f) }.getOrDefault(false) }) return true
        val assets = kernel.assets.reversed().flatMap { l ->
            listOfNotNull(EngineAssets.layerAsset(ctx, l, "system#lib#hw#camera.default.so", EngineAssets.ARM32),
                EngineAssets.layerAsset(ctx, l, "system#lib64#hw#camera.default.so", EngineAssets.ARM64))
        } + listOf("engines/common/camera.default.so", "engines/common/camera.default64.so", "engines/common/camera.aemu_host.so")
        return assets.any { a -> runCatching { eaSize(a) == f.length() && sameContent(a, f) }.getOrDefault(false) }
    }

    /** packages whose service parkHalsWithoutModuleOfPure32Treble() set aside and of which no program is left in the tree */
    private fun parkedModuleHalPackages(present: List<String>): Set<String> {
        if (!kernel.treble) return emptySet()
        val parkedNames = File(root, "system/.aemu-parked").list().orEmpty().map { it.substringAfterLast('#') }
        val parked = listOf("android.hardware.gatekeeper", "android.hardware.camera.provider", "android.hardware.tv.cec").filter { pkg ->
            present.none { it.startsWith("$pkg@") } && parkedNames.any { it.startsWith("$pkg@") }
        }.toMutableSet()
        // Added 2026-11-14: the emulator-style firmware's ".remote" keymaster that parkRemoteKeymasterOfForeignTree() set aside. Only for
        // a foreign-architecture tree and only that build: an ARM tree's keymaster declarations belong to the engine's host (aemu.keymaster3.xml)
        if (img.arch.foreign && present.none { it.startsWith("android.hardware.keymaster@") } &&
            parkedNames.any { it.startsWith("android.hardware.keymaster@") && it.contains("-service.remote") })
            parked += "android.hardware.keymaster"
        return parked
    }

    /**
     * Modified for AEmulator Plus (2026-10-28): the programs of a board's Codec2 HAL. Besides the AOSP/MediaTek name
     * (android.hardware.media.c2@1.2-mediatek) a Qualcomm board runs vendor.qti.media.c2@1.0-service ("media HW codec (32-bit)
     * service"). It starts and registers all its codecs (c2.qti.avc.decoder, ...), but every one of them drives the Venus
     * V4L2 device: "QC2V4l2Driver: Opening the device: /dev/video32 returned failure, errno: 2", hundreds of times as the
     * framework builds its codec list, and no hardware codec ever opens. There is no such device here and nothing to
     * emulate it with, so the service goes aside like the MediaTek one and media.swcodec's software codecs do the work.
     */
    private val C2_HAL_PREFIXES = listOf("android.hardware.media.c2@", "vendor.qti.media.c2@")

    private val oemAudioService = Regex("^([a-z][a-z0-9_]*)\\.hardware\\.audio@([0-9.]+)-service.*$")

    /**
     * Added for AEmulator Plus (2026-11-23). Motorola's audio HAL service (motorola.hardware.audio@2.0-service) registers
     * android.hardware.audio@2.0::IDevicesFactory, the effects factory and motorola.hardware.audio@2.0::IMotDevicesFactory, and
     * the firmware's audioserver asks for the last one. The device manifest the engine puts in /vendor/manifest.xml (the
     * firmware's own, 19 KB, is set aside) declares none of them, so hwservicemanager answers every getTransport with the
     * default transport ("Cannot find entry motorola.hardware.audio@2.0::IMotDevicesFactory in either framework or device
     * manifest, using default transport") and audioserver's libhidl then never sends the get: strace shows exactly one hwbinder
     * transaction (getTransport) before "DevicesFactoryHalHidl: Failed to obtain IDevicesFactory service, terminating process."
     * and exit_group(1), while the HAL is registered and alive. The firmware's own declarations of these packages are put back
     * (a default one if the original manifest is gone). Idempotent, runs on every start; before Android 10 only, because from
     * 10 on the manifest fragments are read too and a duplicate would be a VINTF conflict.
     */
    private fun declareOemAudioHal() {
        if (img.api >= 29) return
        val present = listOf("vendor/bin/hw", "system/vendor/bin/hw", "system/bin/hw").flatMap { d -> File(root, d).list().orEmpty().toList() }
        val oem = present.mapNotNull { oemAudioService.find(it) }.firstOrNull { it.groupValues[1] != "android" } ?: return
        val oemPkg = "${oem.groupValues[1]}.hardware.audio"
        val oemIface = if (oem.groupValues[1] == "motorola") "IMotDevicesFactory" else null
        val halRe = Regex("[ \\t]*<hal\\b[^>]*>.*?</hal>[ \\t]*\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
        val nameRe = Regex("<name>\\s*([^<\\s]+)\\s*</name>")
        fun hal(name: String, ver: String, iface: String) = "    <hal format=\"hidl\">\n        <name>$name</name>\n" +
            "        <transport>hwbinder</transport>\n        <version>$ver</version>\n        <interface>\n" +
            "            <name>$iface</name>\n            <instance>default</instance>\n        </interface>\n    </hal>\n"
        val wanted = LinkedHashMap<String, String>()
        wanted["android.hardware.audio"] = hal("android.hardware.audio", "2.0", "IDevicesFactory")
        wanted["android.hardware.audio.effect"] = hal("android.hardware.audio.effect", "2.0", "IEffectsFactory")
        if (oemIface != null) wanted[oemPkg] = hal(oemPkg, oem.groupValues[2], oemIface)
        // the firmware's own declaration wins where its manifest is still around
        for (rel in listOf("system/.aemu-parked/vendor#manifest.xml", "system/.aemu-vintf-orig/vendor#manifest.xml")) {
            val orig = File(root, rel)
            if (!orig.isFile) continue
            runCatching {
                for (m in halRe.findAll(orig.readText())) {
                    val n = nameRe.find(m.value)?.groupValues?.get(1) ?: continue
                    if (n in wanted && m.value.contains("hwbinder")) wanted[n] = if (m.value.endsWith("\n")) m.value else m.value + "\n"
                }
            }
            break
        }
        val seen = HashSet<String>()
        for (rel in listOf("vendor/manifest.xml", "system/vendor/manifest.xml", "vendor/etc/vintf/manifest.xml", "system/vendor/etc/vintf/manifest.xml", "odm/etc/vintf/manifest.xml")) {
            val f = File(root, rel)
            if (!f.isFile || !seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) continue
            runCatching {
                val text = f.readText()
                val have = halRe.findAll(text).mapNotNull { nameRe.find(it.value)?.groupValues?.get(1) }.toSet()
                val add = wanted.filterKeys { it !in have }
                val at = text.lastIndexOf("</manifest>")
                if (add.isEmpty() || at < 0) return@runCatching
                f.setWritable(true); f.writeText(text.substring(0, at) + add.values.joinToString("") + text.substring(at)); f.setReadable(true, false)
                log("$rel: audio HAL declared again: ${add.keys.joinToString()}")
            }.onFailure { log("$rel: audio HAL declarations not added: ${it.message}") }
        }
    }

    /**
     * A HAL the vendor manifest declares whose init service cannot start (its rc file names a /bin/hw/ program that
     * is not in the tree) never registers, and everything that asks for it waits for ever: cameraserver logs
     * "Waited one second for android.hardware.camera.provider@2.4::ICameraProvider/legacy/0" and the boot never
     * finishes. The engine's manifest lists the camera provider whether or not the firmware has one, so such an entry
     * is taken out of the manifests; the clients then see no HAL and report no camera.
     *
     * Only an entry with rc evidence goes: its package has a service in an rc file, the program of that service is
     * missing, and no other program of the same package is in the tree (configstore@1.0 and keymaster@3.0 are served by
     * the present 1.1 and "-qti" programs, and passthrough HALs such as the graphics mapper have no service at all).
     * Runs on every start, so a later engine that ships the program gets its entry back with the engine's manifest.
     */
    private fun dropHalsWithoutService() {
        val binDirs = listOf("vendor/bin/hw", "system/vendor/bin/hw", "system/bin/hw")
        val present = binDirs.flatMap { d -> File(root, d).list().orEmpty().toList() }
        // The firmware's own fragments (vendor/etc/vintf/manifest/*.xml) are edited in place below, so a pristine copy is kept
        // and put back first: an entry dropped by an earlier start (or an earlier build of the app, which dropped the
        // board's graphics allocator) comes back and is judged again with the rules of this build.
        val fragDirs = listOf("vendor/etc/vintf/manifest", "system/vendor/etc/vintf/manifest")
        val origDir = File(root, "system/.aemu-vintf-orig")
        for (orig in origDir.listFiles().orEmpty()) {
            if (!orig.isFile) continue
            val dst = File(root, orig.name.replace('#', '/'))
            if (dst.parentFile?.isDirectory != true) continue
            runCatching {
                if (!dst.exists() || dst.readText() != orig.readText()) {
                    dst.setWritable(true); orig.copyTo(dst, overwrite = true); dst.setReadable(true, false)
                }
            }
        }
        // A fragment named after a program that is in the tree ("vendor.qti.hardware.display.allocator-service.xml" for
        // /vendor/bin/hw/vendor.qti.hardware.display.allocator-service) is that program's own declaration: what it
        // declares is served, whatever the package is called. Qualcomm's allocator HAL is the case: its service registers
        // android.hardware.graphics.allocator@3.0/4.0 while the stock rc of the engine's manifest names the
        // "android.hardware.graphics.allocator@2.0-service" that this firmware does not have.
        val served = HashSet<String>()
        val pkgName = Regex("<name>\\s*([^<\\s]+)\\s*</name>")
        for (d in fragDirs) for (f in File(root, d).listFiles().orEmpty()) {
            if (!f.isFile || !f.name.endsWith(".xml")) continue
            val base = f.name.removeSuffix(".xml")
            if (present.none { it == base }) continue
            runCatching { Regex("<hal\\b[^>]*>.*?</hal>", RegexOption.DOT_MATCHES_ALL).findAll(f.readText()) }
                .getOrNull()?.forEach { m -> pkgName.find(m.value)?.groupValues?.get(1)?.let { served += it } }
        }
        // Modified for AEmulator Plus (2026-11-23): Motorola's /vendor/bin/hw/motorola.hardware.audio@2.0-service is what registers
        // android.hardware.audio@2.0::IDevicesFactory (and the effects factory) on this firmware, but the engine's own rc file
        // (android.hardware.audio@2.0-service.rc) names a program the board does not have, so android.hardware.audio was judged
        // "without a service" and dropped from the manifest ("HAL without a service dropped: ... android.hardware.audio ...").
        if (present.any { oemAudioService.matches(it) }) served += setOf("android.hardware.audio", "android.hardware.audio.effect")
        val rcDirs = listOf("vendor/etc/init", "vendor/etc/init/hw", "system/vendor/etc/init", "system/vendor/etc/init/hw", "system/etc/init", "")
        // package (android.hardware.camera.provider) -> programs its rc services run that are not there
        val missing = HashMap<String, MutableSet<String>>()
        for (d in rcDirs) for (rc in File(root, d).listFiles().orEmpty()) {
            if (!rc.isFile || !rc.name.endsWith(".rc")) continue
            for (raw in runCatching { rc.readLines() }.getOrDefault(emptyList())) {
                val w = raw.trim().split(Regex("\\s+"))
                if (w.size < 3 || w[0] != "service" || "/bin/hw/" !in w[2]) continue
                if (File(root, w[2].removePrefix("/")).exists() || File(root, "system" + w[2]).exists()) continue
                val bin = w[2].substringAfterLast('/')
                val pkg = bin.substringBefore('@').takeIf { '@' in bin } ?: continue
                missing.getOrPut(pkg) { HashSet() }.add(bin)
            }
        }
        // Modified for AEmulator Plus (2026-10-25): a 32-bit firmware's Codec2 HAL that parkCodec2HalOfPure32Treble() set aside
        // has its rc file aside too, so no rc evidence is left above; its manifest entry is still judged dead, otherwise
        // every client waits for ever ("Waited one second for android.hardware.media.c2@1.0::IComponentStore/default").
        val parkedNames = File(root, "system/.aemu-parked").list().orEmpty().map { it.substringAfterLast('#') }
        // (Modified 2026-11-01: not only 32-bit trees; parkVendorHalsThatCannotLink() sets the Qualcomm one aside on 64-bit ones)
        val c2Parked = kernel.treble &&
            present.none { n -> C2_HAL_PREFIXES.any { n.startsWith(it) } } &&
            parkedNames.any { n -> C2_HAL_PREFIXES.any { n.startsWith(it) } }
        // Added 2026-11-01: the board's USB HAL that parkVendorHalsThatCannotLink() set aside serves both of these
        val usbParked = kernel.treble && present.none { it.startsWith("android.hardware.usb-service.") } &&
            parkedNames.any { it.startsWith("android.hardware.usb-service.") }
        // Modified for AEmulator Plus (2026-10-31): the engine's manifest of Android 17 declares android.hardware.media.omx@1.0
        // (IOmx, IOmxStore), but this image has neither the service program nor an rc file that would start one (the engine
        // ships only libmediacodecservice.so for it). Nothing registers the HAL, and MediaCodecList (Codec2 is what serves media
        // here) waits for IOmxStore for ever: "Waited one second for android.hardware.media.omx@1.0::IOmxStore/default", boot
        // never finishes. With no rc there is no "missing program" evidence above, so this package is judged on its own:
        // declared, no program of the package in the tree, and no rc file that names the package. An image that does have the
        // service (or its rc) keeps the declaration.
        val omxPkg = "android.hardware.media.omx"
        val omxDead = omxPkg !in served &&
            present.none { it.startsWith("$omxPkg@") || it.startsWith("$omxPkg-") || it.startsWith("$omxPkg.") } &&
            rcDirs.none { d ->
                File(root, d).listFiles().orEmpty().any { rc ->
                    rc.isFile && rc.name.endsWith(".rc") && runCatching { rc.readText().contains(omxPkg) }.getOrDefault(false)
                }
            }
        // Added for AEmulator Plus (2026-11-28): Qualcomm's legacy display stack (MSM8937 and kin) has no program for
        // vendor.display.config@1.x::IDisplayConfig: its hwcomposer.<board>.so registers it from inside composer@2.1-service. The engine
        // puts its own hwcomposer.default.so in that slot and sets the board's module aside (system/.aemu-parked/...hwcomposer.msm8937.so),
        // so nothing registers the interface any more, but the vendor manifest still declares it. Qualcomm's SurfaceFlinger asks for it in
        // its start-up and libhidlbase's getService retries for as long as the manifest declares it ("Trying again for
        // vendor.display.config@1.7::IDisplayConfig/default", "Waited one second for ..." every second): SurfaceFlinger never publishes,
        // system_server's main thread blocks in SurfaceControl.nativeGetPhysicalDisplayIds, the watchdog kills it and zygote exits with 137.
        // Judged on its own, like the Codec2/omx entries: declared, the board's hwcomposer module is aside, no program of the package or
        // of Qualcomm's own composer service is in the tree and no rc file names the package. Undeclared, the client gets null at once.
        val dispCfgPkg = "vendor.display.config"
        val dispCfgDead = dispCfgPkg !in served &&
            parkedNames.any { it.startsWith("hwcomposer.") && it.endsWith(".so") } &&
            present.none { it.startsWith("$dispCfgPkg@") || it.startsWith("$dispCfgPkg-") || it.startsWith("$dispCfgPkg.") ||
                it.startsWith("vendor.qti.hardware.display.composer") } &&
            rcDirs.none { d ->
                File(root, d).listFiles().orEmpty().any { rc ->
                    rc.isFile && rc.name.endsWith(".rc") && runCatching { rc.readText().contains(dispCfgPkg) }.getOrDefault(false)
                }
            }
        val moduleParked = parkedModuleHalPackages(present)
        // Added 2026-11-07: the board's USB gadget HAL that parkUsbGadgetHal() set aside (its rc may be aside too: no rc evidence above)
        val gadgetParked = kernel.treble &&
            present.none { n -> USB_GADGET_PREFIXES.any { n.startsWith(it) } } &&
            parkedNames.any { n -> USB_GADGET_PREFIXES.any { n.startsWith(it) } }
        if (missing.isEmpty() && !c2Parked && !usbParked && !gadgetParked && !omxDead && !dispCfgDead && moduleParked.isEmpty()) return
        // (a board's services are not all named "<package>@<version>-service": the AIDL ones are "<package>-service...",
        // "<package>.service.<vendor>" or "<package>-V1-...", and a package with such a program in the tree is not dead)
        val dead = missing.keys.filter { pkg -> pkg !in served && present.none { it.startsWith("$pkg@") || it.startsWith("$pkg-") || it.startsWith("$pkg.") } }.toSet()
        var deadAll = if (c2Parked) dead + "android.hardware.media.c2" else dead
        if (omxDead) deadAll = deadAll + omxPkg
        if (dispCfgDead) deadAll = deadAll + dispCfgPkg
        if (usbParked) deadAll = deadAll + setOf("android.hardware.usb", "android.hardware.usb.gadget")
        if (gadgetParked) deadAll = deadAll + "android.hardware.usb.gadget"
        deadAll = deadAll + moduleParked
        // Added for the fork: on API 27 gatekeeperFiles() below plants the software GateKeeper module, so the
        // declaration has to stay. Without it hwservicemanager refuses the transport ("Cannot find entry
        // android.hardware.gatekeeper@1.0::IGatekeeper/default"), gatekeeperd aborts ("Unable to open GateKeeper
        // HAL") and LockSettingsService of 8.1 dereferences the missing service on the device-provisioned callback,
        // which takes system_server down with it (the OPM7 first boot died exactly there).
        if (engine == Engine.N64 && img.api == 27 && "android.hardware.gatekeeper" in deadAll) {
            deadAll = deadAll - "android.hardware.gatekeeper"
            log("gatekeeper: declaration kept (the software module answers)")
        }
        if (deadAll.isEmpty()) return
        val hal = Regex("[ \\t]*<hal\\b[^>]*>.*?</hal>[ \\t]*\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
        val name = Regex("<name>\\s*([^<\\s]+)\\s*</name>")
        val seen = HashSet<String>()
        val files = listOf("vendor/etc/vintf/manifest.xml", "vendor/manifest.xml", "system/vendor/manifest.xml", "system/vendor/etc/vintf/manifest.xml",
            "odm/etc/vintf/manifest.xml", "system/odm/etc/vintf/manifest.xml")
            .map { File(root, it) } +
            listOf("vendor/etc/vintf/manifest", "system/vendor/etc/vintf/manifest").flatMap { d ->
                File(root, d).listFiles()?.filter { it.name.endsWith(".xml") }.orEmpty()
            }
        for (f in files) {
            if (!f.isFile || !seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) continue
            runCatching {
                val text = f.readText()
                val removed = ArrayList<String>()
                val out = hal.replace(text) { m ->
                    val n = name.find(m.value)?.groupValues?.get(1)
                    if (n != null && n in deadAll) { removed += n; "" } else m.value
                }
                if (removed.isNotEmpty()) {
                    if (f.parentFile?.relativeTo(root)?.path in fragDirs) {
                        val keep = File(origDir, f.relativeTo(root).path.replace('/', '#'))
                        backupOnce(f, keep)
                    }
                    f.setWritable(true)
                    f.writeText(out)
                    log("${f.relativeTo(root).path}: HAL without a service dropped: ${removed.distinct().joinToString()}")
                }
            }.onFailure { log("${f.name}: HAL entries not checked: ${it.message}") }
        }
    }

    /**
     * Added for the fork (the GateKeeper repair batch of AEmulator, field-proven on this very OPM7 image): the
     * firmware's legacy GateKeeper module (gatekeeper.<board>.so) talks to the secure world, which is not there,
     * so the passthrough impl finds nothing it can open ("Unable to open GateKeeper HAL") and gatekeeperd aborts;
     * on 8.1 that is fatal at the first boot (LockSettingsService dereferences the missing service). The engine
     * therefore plants its own software module (native/gatekeeperhal, assets engines/n64-27/aemu-gatekeeper*.so)
     * at every legacy module's place. The Treble parking above has already set the board's modules aside by the
     * time this runs: a parked module gets the software one written back at its own place (the parked copy stays
     * the pristine original), a module still in place is overwritten, and a tree with no legacy module at all
     * gets gatekeeper.default.so. API 27 only: that is where this service shape needs it.
     */
    private fun gatekeeperFiles() {
        if (engine != Engine.N64 || img.api != 27) return
        runCatching {
            val bytes64 = EngineAssets.open(ctx, "engines/n64-27/aemu-gatekeeper.so").use { it.readBytes() }
            val bytes32 = runCatching {
                EngineAssets.open(ctx, "engines/n64-27/aemu-gatekeeper32.so").use { it.readBytes() }
            }.getOrNull()
            val parkedDir = File(root, "system/.aemu-parked")
            var found = false
            fun plant(dst: File, bytes: ByteArray, what: String) {
                if (dst.isFile && dst.readBytes().contentEquals(bytes)) return
                dst.parentFile?.mkdirs()
                dst.writeBytes(bytes)
                dst.setReadable(true, false)
                log("gatekeeper: software module planted at $what")
            }
            for ((dirs, bytes) in listOf(
                listOf("vendor/lib64/hw", "system/vendor/lib64/hw", "system/lib64/hw") to bytes64,
                listOf("vendor/lib/hw", "system/vendor/lib/hw", "system/lib/hw") to bytes32
            )) {
                if (bytes == null) continue
                for (dir in dirs) {
                    File(root, dir).listFiles()?.forEach { f ->
                        if (f.isFile && f.name.startsWith("gatekeeper.") && f.name.endsWith(".so") && "@" !in f.name && !isLink(f)) {
                            found = true
                            plant(f, bytes, "$dir/${f.name}")
                        }
                    }
                    val prefix = dir.replace('/', '#') + "#gatekeeper."
                    parkedDir.listFiles()?.forEach { pf ->
                        if (pf.isFile && pf.name.startsWith(prefix) && pf.name.endsWith(".so") &&
                            !pf.name.endsWith("#gatekeeper.default.so") && "@" !in pf.name
                        ) {
                            found = true
                            val name = pf.name.substring(prefix.length)
                            plant(File(root, "$dir/$name"), bytes, "$dir/$name (the board's module was set aside)")
                        }
                    }
                }
            }
            if (!found) {
                plant(File(root, "vendor/lib64/hw/gatekeeper.default.so"), bytes64,
                    "vendor/lib64/hw/gatekeeper.default.so (no legacy module in the firmware)")
            }
        }.onFailure { log("gatekeeper: ${it.message}") }
    }

    /**
     * Added 2026-11-18. ColorOS declares OPPO's own HIDL HALs (vendor.oppo.hardware.cryptoeng@1.0::ICryptoeng and the like) in
     * a manifest of its own (system, odm, product, system_ext, my_*), not in the vendor ones dropHalsWithoutService() reads, and
     * this tree has no service for them. libhidlbase's getService keeps retrying for as long as a manifest declares the
     * interface, so system_server's native thread (libandroid_servers: ctyptoeng_set_status) logged "Waited one second for
     * vendor.oppo.hardware.cryptoeng@1.0::ICryptoeng/default" every second for ever. An HAL that is not declared is answered
     * with "Cannot find entry" and the client gets null at once (what lmvibrator and engineer, which are not declared, do).
     * Only vendor.oppo.* entries go, and only when no program, no rc file and no passthrough -impl library of the package is
     * in the tree.
     */
    private fun dropOppoHalsWithoutService() {
        val binDirs = listOf("vendor/bin/hw", "system/vendor/bin/hw", "system/bin/hw", "odm/bin/hw", "system/odm/bin/hw",
            "system_ext/bin/hw", "system/system_ext/bin/hw", "product/bin/hw", "system/product/bin/hw")
        val libDirs = listOf("vendor/lib64/hw", "vendor/lib/hw", "system/vendor/lib64/hw", "system/vendor/lib/hw", "odm/lib64/hw", "odm/lib/hw",
            "system/odm/lib64/hw", "system/odm/lib/hw", "system/lib64/hw", "system/lib/hw")
        val rcDirs = listOf("vendor/etc/init", "system/vendor/etc/init", "odm/etc/init", "system/odm/etc/init", "system/etc/init",
            "system_ext/etc/init", "system/system_ext/etc/init", "product/etc/init", "system/product/etc/init")
        val rcText by lazy {
            rcDirs.flatMap { d -> File(root, d).listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".rc") } }
                .joinToString("\n") { runCatching { it.readText() }.getOrDefault("") }
        }
        fun served(pkg: String): Boolean =
            binDirs.any { d -> File(root, d).list().orEmpty().any { it.startsWith("$pkg@") || it.startsWith("$pkg-") || it.startsWith("$pkg.") } } ||
            libDirs.any { d -> File(root, d).list().orEmpty().any { it.startsWith("$pkg@") && "-impl" in it } } ||
            pkg in rcText
        val dirs = listOf("vendor/etc/vintf", "system/vendor/etc/vintf", "system/etc/vintf", "odm/etc/vintf", "system/odm/etc/vintf",
            "product/etc/vintf", "system/product/etc/vintf", "system_ext/etc/vintf", "system/system_ext/etc/vintf")
        val manifests = dirs.flatMap { d ->
            File(root, d).listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".xml") && !it.name.startsWith("compatibility_matrix") } +
                File(root, "$d/manifest").listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".xml") }
        } + listOf("vendor/manifest.xml", "system/vendor/manifest.xml", "odm/manifest.xml", "system/odm/manifest.xml").map { File(root, it) }
        val hal = Regex("[ \\t]*<hal\\b[^>]*>.*?</hal>[ \\t]*\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
        val name = Regex("<name>\\s*([^<\\s]+)\\s*</name>")
        val seen = HashSet<String>()
        val verdict = HashMap<String, Boolean>()
        for (f in manifests) {
            if (!f.isFile || !seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) continue
            runCatching {
                val removed = ArrayList<String>()
                val out = hal.replace(f.readText()) { m ->
                    val n = name.find(m.value)?.groupValues?.get(1)
                    if (n != null && n.startsWith("vendor.oppo.") && !verdict.getOrPut(n) { served(n) }) { removed += n; "" } else m.value
                }
                if (removed.isNotEmpty()) {
                    f.setWritable(true)
                    f.writeText(out)
                    log("${f.relativeTo(root).path}: OPPO HAL without a service dropped: ${removed.distinct().joinToString()}")
                }
            }.onFailure { log("${f.name}: OPPO HAL entries not checked: ${it.message}") }
        }
    }

    /** [rel] and every library it names (all the way down) that the usual 64-bit directories have, plus the names none of them has. */
    private fun libClosure(rel: String): Pair<List<File>, List<String>>? {
        val f = File(root, rel)
        if (!f.isFile) return null
        val dirs = listOf("vendor/lib64", "vendor/lib64/hw", "system/lib64", "system/lib64/hw", "system/lib64/vndk", "system/lib64/vndk-sp",
            "system/lib64/vndk-26", "system/lib64/vndk-sp-26", "system/lib64/vndk-27", "system/lib64/vndk-sp-27").map { File(root, it) }
        val seen = HashSet<String>(); val missing = ArrayList<String>(); val files = arrayListOf(f); val queue = ArrayDeque<File>(); queue.add(f)
        var steps = 0
        while (queue.isNotEmpty() && steps++ < 300) {
            val cur = queue.removeFirst()
            for (lib in ElfPatch.needed64(cur).orEmpty()) {
                if (!seen.add(lib)) continue
                val hit = dirs.map { File(it, lib) }.firstOrNull { it.isFile }
                if (hit == null) missing += "$lib (from ${cur.name})" else { queue.add(hit); files += hit }
            }
        }
        return files to missing
    }

    /** Logs the libraries (transitively) that an ELF64 file of the tree names and that none of the usual 64-bit directories has. */
    /**
     * Gives the hardware module class [cls] a "<cls>.default.so" next to the firmware's own "<cls>.<chip>.so" when the
     * tree has no default one, so libhardware's last-resort lookup finds it whatever ro.hardware / ro.board.platform
     * hold in the guest. Only 32-bit-firmware trees call this: the file is the firmware's own 32-bit module.
     */
    private fun ensureDefaultHwModule(cls: String) {
        val dirs = listOf("vendor/lib/hw", "system/vendor/lib/hw", "odm/lib/hw", "system/lib/hw")
        if (dirs.any { File(root, "$it/$cls.default.so").exists() }) return
        for (dir in dirs) {
            val d = File(root, dir)
            val own = d.listFiles()?.filter { it.isFile && it.name.startsWith("$cls.") && it.name.endsWith(".so") }
                ?.minByOrNull { it.name } ?: continue
            val dst = File(d, "$cls.default.so")
            runCatching {
                own.copyTo(dst, overwrite = false)
                dst.setReadable(true, false); dst.setExecutable(true, false)
                log("${dst.name}: made from ${own.name} (the lookup by the board's name found no $cls module)")
            }.onFailure { log("${dst.name}: could not be made from ${own.name}: ${it.message}") }
            return
        }
        log("$cls: the tree has no $cls module at all; its HAL service will not start")
    }

    private fun logMissingLibs(rel: String) {
        val (files, missing) = libClosure(rel) ?: run { log("deps: $rel: not in the tree"); return }
        log("deps: ${files[0].name}: " + if (missing.isEmpty()) "every library found (${files.size - 1})" else "NOT FOUND " + missing.joinToString(", "))
    }

    /** Logs what a dlopen() of [rel] would stop on at load time: a symbol that its own libraries (all of them, with their needs) do not define. */
    private fun logUnresolvedSymbols(rel: String, entry: String? = null) {
        val (files, _) = libClosure(rel) ?: return
        val syms = files.map { it to ElfPatch.dynSyms64(it) }
        val defined = HashSet<String>(); for ((_, s) in syms) if (s != null) defined += s.defined
        val unresolved = ArrayList<String>()
        for ((file, s) in syms) if (s != null) for (u in s.undefined) if (u !in defined) unresolved += "$u (${file.name})"
        val head = files[0].name + (if (entry != null) (if (syms[0].second?.defined?.contains(entry) == true) ": exports $entry" else ": does NOT export $entry") else "")
        log("symbols: $head; " + if (unresolved.isEmpty()) "every symbol resolves" else "UNRESOLVED ${unresolved.size}: " + unresolved.sorted().take(25).joinToString(", "))
    }

    private val VENDOR_HALS = setOf("gralloc", "hwcomposer", "copybit", "lights", "sensors", "audio", "power", "memtrack",
        "camera", "gps", "fingerprint", "gxfingerprint", "consumerir", "bluetooth", "nfc", "vibrator", "keystore", "gatekeeper")

    /**
     * Added for AEmulator Plus, 2026-12-05. The camera device 3.4 stack (assets/engines/camera34, built from android-9.0.0_r1 by
     * native/camera-device34): camera.device@3.2/3.3/3.4-impl, the 3.4 interface library and a camera provider that offers a
     * 3.4 HAL as device@3.4. They are one set (the 3.4 session extends the 3.3 and 3.2 ones of the same source release), so all
     * of them go in together, and only where the tree has the engine's own camera provider and 3.3 device library: a
     * firmware's own camera stack is never replaced. Whatever was there is parked in system/.aemu-parked (.host-camera34) and
     * put back when the host camera is turned off; files that did not exist before are removed again.
     */
    private fun installCamera34Stack(enabled: Boolean) {
        val first = "engines/camera34/${CameraSupport.STACK34_FILES.first()}"
        val want = enabled && CameraSupport.stack34Applies(engine, img.api) && eaSize(first) > 0 &&
            File(root, "vendor/lib64/hw/android.hardware.camera.provider@2.4-impl.so").isFile &&
            File(root, "vendor/lib64/camera.device@3.3-impl.so").isFile
        val targets = ArrayList<Pair<File, String>>()
        for (name in CameraSupport.STACK34_FILES) {
            val asset = "engines/camera34/$name"
            targets += File(root, name.replace('#', '/')) to asset
            // the engines with their own VNDK set look the HIDL interface libraries up there first
            if (name.contains("android.hardware.camera.device@3.4.so") && File(root, "vendor/lib64/aemu-vndk").isDirectory)
                targets += File(root, "vendor/lib64/aemu-vndk/" + name.substringAfterLast('#')) to asset
        }
        var changed = 0
        for ((f, asset) in targets) runCatching {
            val ours = f.isFile && !isLink(f) && sameContent(asset, f)
            val backup = File(root, "system/.aemu-parked/" + f.relativeTo(root).path.replace('/', '#') + ".host-camera34")
            if (want) {
                if (ours) return@runCatching
                if (f.exists() || isLink(f)) {
                    backup.parentFile?.mkdirs()
                    if (!backup.exists() && !f.renameTo(backup)) error("cannot preserve ${f.path}")
                    if (isLink(f)) Os.remove(f.absolutePath)
                }
                f.parentFile?.mkdirs()
                eaOpen(asset).use { i -> f.outputStream().use { i.copyTo(it) } }
                f.setReadable(true, false); f.setExecutable(true, false)
                changed++
            } else if (ours) {
                f.delete()
                if (backup.isFile) backup.renameTo(f)
                changed++
            }
        }.onFailure { log("camera: 3.4 stack ${f.name}: ${it.message}") }
        if (changed > 0) log(if (want) "camera: camera device 3.4 stack installed" else "camera: camera device 3.4 stack removed, the engine's own libraries are back")
    }

    /**
     * Added for AEmulator Plus, 2026-12-05. Android 13+: the AIDL camera provider (assets/engines/camera-aidl, native/camerahal-aidl)
     * instead of the HIDL 3.4 stack. Only where the tree has the engine's own HIDL camera provider and the firmware declares no AIDL
     * camera provider of its own. The engine's HIDL provider service is parked (its init file; put back when this is turned off) so
     * that two providers never offer the same cameras. Returns whether the AIDL provider is the one in use.
     */
    private fun installAidlCameraProvider(enabled: Boolean): Boolean {
        val bin = File(root, "vendor/bin/hw/${CameraSupport.AIDL_BIN}")
        val rc = File(root, "vendor/etc/init/${CameraSupport.AIDL_BIN}.rc")
        val frag = File(root, "vendor/etc/vintf/manifest/aemu-camera.xml")
        val hidlRc = File(root, "vendor/etc/init/android.hardware.camera.provider@2.4-service.rc")
        val parked = File(root, "system/.aemu-parked/vendor#etc#init#android.hardware.camera.provider@2.4-service.rc.host-camera-aidl")
        val want = enabled && CameraSupport.aidlProviderApplies(engine, img.api) && eaSize(CameraSupport.AIDL_ASSET) > 0 &&
            (File(root, "vendor/bin/hw/android.hardware.camera.provider@2.4-service").isFile || (parked.isFile && !hidlRc.isFile)) &&
            !firmwareDeclaresAidl("android.hardware.camera.provider", "aemu-camera.xml")
        runCatching {
            if (want) {
                bin.parentFile?.mkdirs()
                if (!bin.isFile || !sameContent(CameraSupport.AIDL_ASSET, bin)) {
                    bin.delete()
                    eaOpen(CameraSupport.AIDL_ASSET).use { i -> bin.outputStream().use { i.copyTo(it) } }
                }
                bin.setReadable(true, false); bin.setExecutable(true, false)
                val rcText = "service aemu-camera /vendor/bin/hw/${CameraSupport.AIDL_BIN}\n    class hal\n    user cameraserver\n" +
                    "    group audio camera input drmrpc\n    ioprio rt 4\n    capabilities SYS_NICE\n"
                rc.parentFile?.mkdirs()
                if (!rc.isFile || rc.readText() != rcText) rc.writeText(rcText)
                rc.setReadable(true, false)
                val xml = "<manifest version=\"1.0\" type=\"device\">\n    <hal format=\"aidl\">\n        <name>android.hardware.camera.provider</name>\n" +
                    "        <version>1</version>\n        <fqname>ICameraProvider/internal/0</fqname>\n    </hal>\n</manifest>\n"
                frag.parentFile?.mkdirs()
                if (!frag.isFile || frag.readText() != xml) frag.writeText(xml)
                frag.setReadable(true, false)
                if (hidlRc.isFile) {
                    parked.parentFile?.mkdirs()
                    if (!parked.exists()) hidlRc.renameTo(parked) else hidlRc.delete()
                    log("camera: AIDL camera provider installed, the engine's HIDL camera provider is parked")
                }
            } else {
                var changed = false
                for (f in listOf(bin, rc, frag)) if (f.isFile) { f.delete(); changed = true }
                if (parked.isFile && !hidlRc.isFile) { hidlRc.parentFile?.mkdirs(); parked.renameTo(hidlRc); changed = true }
                if (changed) log("camera: AIDL camera provider removed")
            }
        }.onFailure { log("camera: AIDL camera provider: ${it.message}"); return false }
        return want
    }

    private fun firmwareDeclaresAidl(halName: String, ownFragment: String): Boolean {
        val files = listOf("vendor/etc/vintf/manifest.xml", "system/vendor/etc/vintf/manifest.xml", "odm/etc/vintf/manifest.xml").map { File(root, it) } +
            listOf("vendor/etc/vintf/manifest", "system/vendor/etc/vintf/manifest", "odm/etc/vintf/manifest").flatMap { d ->
                File(root, d).listFiles { f -> f.isFile && f.name != ownFragment }?.toList().orEmpty()
            }
        return files.any { f ->
            f.isFile && runCatching {
                manifestHalBlock.findAll(f.readText()).any { b ->
                    manifestHalFormat.find(b.value)?.groupValues?.get(1) == "aidl" && manifestHalName.find(b.value)?.groupValues?.get(1) == halName
                }
            }.getOrDefault(false)
        }
    }

    /**
     * Added for AEmulator Plus, 2026-12-05. The native engine's host camera: the CAM2 HAL builds (CameraSupport.nativePlacements)
     * go in as camera.oem.so (HalNames; camera.aemu_host.so before 2026-12-08) next to the engine's own camera.default.so, which stays
     * the fallback; the prop ro.hardware.camera=oem (GuestVm) selects them, so with the setting off nothing changes. Files that are ours are
     * removed again when it is turned off.
     */
    /** every build of the host camera HAL the app carries (CameraSupport.nativePlacements picks among them) */
    private val cameraHalAssets = listOf("camera.aemu_host.so", "camera.aemu_host64.so", "camera.aemu_host64_24.so", "camera.aemu_host_24.so",
        "camera.aemu_host3.so", "camera.aemu_host3_notags.so", "camera.aemu_host3_32.so", "camera.aemu_host3_34.so",
        "camera.aemu_host3_34_notags.so").map { "engines/common/$it" }

    private fun installNativeCameraHal() {
        val enabled = img.settings.camera && CameraSupport.supported(engine, img.api, img.skin)
        val aidl = installAidlCameraProvider(enabled)      // Android 13+: the AIDL provider replaces the HIDL stack below
        installCamera34Stack(enabled && !aidl)
        val has32 = File(root, "system/lib/libc.so").isFile && File(root, "system/bin/mediaserver").let { it.isFile && !isElf64(it) } ||
            img.api == 25 && File(root, "system/lib/libc.so").isFile
        // a 3.4 camera device needs the guest's own camera.device@3.4-impl.so: only then Android 9+ gets the 3.4 HAL
        val has34Impl = listOf("vendor/lib64", "system/lib64").any { File(root, "$it/camera.device@3.4-impl.so").isFile }
        val wanted = if (enabled && !aidl) CameraSupport.nativePlacements(img.api, has32, has34Impl) else emptyList()
        val ours = HashMap<File, String>()    // file -> asset it must hold
        for (p in wanted) {
            // a build this app does not carry must not leave the guest on the engine's 640x480 camera.default.so: use the 3.3 stand-in
            var asset = p.asset
            if (eaSize(asset) <= 0) {
                val alt = CameraSupport.fallbackAsset(asset)?.takeIf { eaSize(it) > 0 }
                log("camera: asset ${asset.substringAfterLast('/')} is missing from the app" + if (alt != null) ", using ${alt.substringAfterLast('/')}" else "")
                if (alt != null) asset = alt
            }
            for (dir in p.dirs) if (File(root, dir.substringBeforeLast("/hw")).isDirectory || dir.startsWith("system/")) ours[File(root, "$dir/${HalNames.CAMERA}")] = asset
        }
        val known = cameraHalAssets
        var changed = 0
        // (the old name too: an earlier build put its copies there)
        for (dir in listOf("system/lib64/hw", "vendor/lib64/hw", "system/lib/hw", "vendor/lib/hw")) for (name in listOf(HalNames.CAMERA, HalNames.CAMERA_LEGACY)) {
            val f = File(root, "$dir/$name")
            if (!f.isFile || isLink(f) || f in ours) continue
            // only a file of ours (same bytes as one of the builds): a firmware's own file of that name is never touched
            if (engine == Engine.N64 && known.any { runCatching { sameContent(it, f) }.getOrDefault(false) }) { f.delete(); changed++ }
        }
        if (engine != Engine.N64) return
        for ((f, asset) in ours) runCatching {
            if (f.isFile && sameContent(asset, f)) return@runCatching
            // an earlier build of ours (the HAL of another release or version) is replaced, not kept as if it were the firmware's
            if (f.isFile && !isLink(f) && known.any { runCatching { sameContent(it, f) }.getOrDefault(false) }) f.delete()
            if (f.exists() || isLink(f)) {
                val backup = File(root, "system/.aemu-parked/" + f.relativeTo(root).path.replace('/', '#') + ".host-camera")
                backup.parentFile?.mkdirs()
                if (!backup.exists() && !f.renameTo(backup)) error("cannot preserve ${f.path}")
                if (isLink(f)) Os.remove(f.absolutePath)
            }
            f.parentFile?.mkdirs()
            eaOpen(asset).use { i -> f.outputStream().use { i.copyTo(it) } }
            f.setReadable(true, false); f.setExecutable(true, false)
            changed++
        }.onFailure { log("camera: ${f.path}: ${it.message}") }
        if (changed > 0) log(if (enabled) "camera: host camera HAL for the native engine installed (${ours.values.distinct().joinToString { it.substringAfterLast('/') }})" else "camera: host camera HAL removed")
    }

    /**
     * Added for AEmulator Plus, 2026-12-05. Android 2.0 - 2.3 (API 5-10): CameraService links libcamera.so's HAL_* functions (2.3) or openCameraHardware (2.0 - 2.2), so the
     * host camera is that library (native/camerahal-legacy). The firmware's own is parked once in system/.aemu-parked (the
     * name the empty 2.3 HAL below uses too) and put back when the setting goes off.
     */
    private fun installLegacyHostCamera() = runCatching {
        if (engine != Engine.KK || !CameraSupport.legacyApplies(img.api)) return@runCatching
        val cam = File(root, "system/lib/libcamera.so")
        val parked = File(root, "system/.aemu-parked/system#lib#libcamera.so")
        val service = File(root, "system/lib/libcameraservice.so")
        val text = runCatching { String(service.readBytes(), Charsets.ISO_8859_1) }.getOrNull()
        val asset = CameraSupport.legacyAsset(img.api, text)      // 1.x: one of three interface generations, read from the firmware's service
        val ours = cam.isFile && sameContent(asset, cam)
        // 2.3: the service must not use the bare C symbol; 2.0 - 2.2: it must, and nothing else from the firmware's libcamera
        // (Samsung's QualcommCameraHardware class, libseccameraadaptor) may be needed, or mediaserver dies at link time
        val wantsC = text?.contains("\u0000openCameraHardware\u0000") ?: !CameraSupport.legacyUsesCSymbol(img.api)
        val fits = text != null && wantsC == CameraSupport.legacyUsesCSymbol(img.api) &&
            !((CameraSupport.legacyUsesCSymbol(img.api) || img.api >= CameraSupport.HONEYCOMB_MIN_API) && (text.contains("_ZN7android22QualcommCameraHardware") ||
                File(root, "system/lib/libseccameraadaptor.so").isFile))
        val want = img.settings.camera && CameraSupport.supported(engine, img.api, img.skin) && eaSize(asset) > 0 && fits
        if (want && !ours) {
            if (cam.isFile && !parked.exists()) { parked.parentFile?.mkdirs(); cam.copyTo(parked, overwrite = true) }
            eaOpen(asset).use { i -> cam.outputStream().use { o -> i.copyTo(o) } }
            cam.setReadable(true, false)
            log("camera: host camera library for Android ${if (img.api >= 11) "3.x" else if (img.api >= 9) "2.3" else if (img.api == 8) "2.2" else if (img.api >= 5) "2.0 / 2.1" else "1.x (" + asset.substringAfterLast("/") + ")"} installed (the firmware's libcamera.so is kept)")
        } else if (!want && ours && parked.isFile) {
            cam.delete(); parked.renameTo(cam)
            log("camera: the firmware's own libcamera.so is back")
        } else if (img.settings.camera && !fits && (img.api < 9 || img.api >= 11)) {
            log("camera: this firmware's camera service needs more than the stock libcamera.so entry points, the host camera is not installed")
        }
    }.onFailure { log("camera: legacy host camera library: ${it.message}") }

    private fun installCameraHal() {
        installLegacyHostCamera()
        if (engine == Engine.N64) { installNativeCameraHal(); return }
        val enabled = img.settings.camera && engine == Engine.KK && img.api in 14..25
        // video: the camera app records the camcorder profile's size, which the bridge has to deliver (640x480)
        runCatching {
            // the rear camera's video size and rate: the host's own, or the machine's custom camera spec
            val target = if (!enabled) CamcorderProfiles.Target() else
                HostCameraCaps.lenses(ctx).firstOrNull().let { first ->
                    CameraSpecResolver.videoProfile(first?.caps, CameraSpec.parse(img.settings.cameraSpec).lens(0, first?.caps?.facing ?: 0))
                }
                    ?.let { (size, fps) -> CamcorderProfiles.Target(size.w, size.h, fps) } ?: CamcorderProfiles.Target()
            if (CamcorderProfiles.configure(root, enabled, target))
                log(if (enabled) "camera: camcorder profiles set to ${target.width}x${target.height} at ${target.fps} fps (original kept)" else "camera: original camcorder profiles restored")
        }.onFailure { log("camera: camcorder profiles not changed: ${it.message}") }
        val destination = File(root, "system/lib/hw/${HalNames.CAMERA}")
        // (2026-12-08) an earlier build installed this HAL as camera.aemu_host.so: our copy goes, a firmware's own file is never touched
        File(root, "system/lib/hw/${HalNames.CAMERA_LEGACY}").let { old ->
            if (old.isFile && !isLink(old) && eaSize("engines/common/camera.aemu_host.so") > 0 && sameContent("engines/common/camera.aemu_host.so", old)) old.delete()
        }
        if (!enabled) {
            if (CameraHalFallback.configure(root, destination, false)) log("camera: restored previous default HAL slot")
            return
        }
        // Dedicated loader variant: never overwrite a stock camera.default/vendor HAL.
        val asset = "engines/common/camera.aemu_host.so"
        if (img.arch != GuestArch.ARM && eaSize(asset) < 0) { log("camera: no ${img.arch.id} host-camera HAL in this build, the guest has no camera"); return }
        if (destination.isFile && sameContent(asset, destination)) {
            if (CameraHalFallback.configure(root, destination, img.api <= 20)) log("camera: legacy default HAL fallback installed")
            return
        }
        val backup = File(root, "system/.aemu-parked/system#lib#hw#${HalNames.CAMERA}")
        runCatching {
            if (destination.exists() || isLink(destination)) {
                backup.parentFile?.mkdirs()
                if (!backup.exists() && !destination.renameTo(backup)) error("cannot preserve existing camera HAL")
                if (isLink(destination)) Os.remove(destination.absolutePath)
            }
            destination.parentFile?.mkdirs()
            eaOpen(asset).use { input -> destination.outputStream().use { input.copyTo(it) } }
            destination.setReadable(true, false); destination.setExecutable(true, false)
            log("camera: standard HAL1 host-camera bridge installed")
            if (CameraHalFallback.configure(root, destination, img.api <= 20)) log("camera: legacy default HAL fallback installed")
        }.onFailure { error("camera HAL installation failed: ${it.message}") }
    }

    private fun installSensorHal() {
        if (img.api !in 9..25) return
        val legacyApi = File(root, "system/lib/libsensorservice.so").takeIf { it.isFile }
            ?.let { runCatching { SensorHalApi.controlDataOnly(it.readBytes()) }.getOrDefault(false) } == true
        // Park OEM names too: old libhardware loaders can ignore ro.hardware.sensors.
        val parked = File(root, "system/.aemu-parked").apply { mkdirs() }
        for (directory in listOf("system/lib/hw", "vendor/lib/hw", "system/vendor/lib/hw")) {
            File(root, directory).listFiles()?.filter { it.name.startsWith("sensors.") && it.name.endsWith(".so") }?.forEach { file ->
                val dest = File(parked, (directory + "/" + file.name).replace('/', '#'))
                if (!dest.exists()) check(file.renameTo(dest)) { "Cannot park sensor HAL" } else check(file.delete())
            }
        }
        if (legacyApi || img.sensorsOff) {
            // This SensorService opens the "control" and "data" HAL devices and never checks the result; the stand-in HAL
            // only has "poll", so both pointers stayed uninitialised and system_server died in SensorDevice::SensorDevice().
            // Sensors disabled (setting, or automatic on Nougat+ Wear SDK builds, see SensorHalApi): none for the guest.
            // With no module at all it logs "couldn't load sensors module" and runs without sensors.
            for (name in listOf(HalNames.SENSORS, HalNames.SENSORS_LEGACY, "sensors.default.so")) File(root, "system/lib/hw/$name").delete()
            log(if (legacyApi) "motion: this firmware's SensorService needs the control/data sensor HAL, which the engine lacks; guest runs without sensors"
                else if (img.settings.disableSensors == null) "motion: Nougat+ Wear SDK build: libgui's unaligned sensor serialisation crashes under qemu (SIGBUS), guest runs without sensors (Settings > Disable all sensors)"
                else "motion: all sensors disabled in the settings; guest runs without sensors")
            return
        }
        if (img.arch != GuestArch.ARM && eaSize("engines/common/sensors.aemu_host.so") < 0) {
            log("motion: no ${img.arch.id} sensor HAL in this build, the guest has no sensors")
            return
        }
        for (name in listOf(HalNames.SENSORS, "sensors.default.so")) {
            val file = File(root, "system/lib/hw/$name")
            file.parentFile?.mkdirs()
            eaOpen("engines/common/sensors.aemu_host.so").use { input -> file.outputStream().use { input.copyTo(it) } }
            file.setReadable(true, false)
        }
        log("motion: installed legacy host sensor HAL")
    }

    // Engine assets for THIS firmware's architecture (see EngineAssets.forArch): ARM reads engines/<set>/<file> as before, an
    // x86 firmware reads engines/<set>-x86/<file> and finds nothing where that build has not been added yet
    private fun eaOpen(path: String) = EngineAssets.open(ctx, EngineAssets.forArch(ctx, path, img.arch))
    private fun eaSize(path: String) = EngineAssets.size(ctx, EngineAssets.forArch(ctx, path, img.arch))

    private fun installEngineFiles() {
        // the fake SHM devices (libshmshim.so) keep their allocator state in these files: start every boot from scratch
        File(root, "data/local/tmp").listFiles()?.filter { it.name == "shm_cache.bin" || it.name == "shm_noncache.bin" }?.forEach { it.delete() }
        val copies = when (engine) {
            Engine.KK -> listOf(
                "libashmemshim.so" to "system/lib/libashmemshim.so",
                "libGLES.so" to "system/lib/egl/libGLES_bridge.so",
                "audio.primary.default.so" to "system/lib/hw/audio.primary.default.so",
                "gralloc.default.so" to "system/lib/hw/gralloc.default.so",
                "aemu-stubs.jar" to "system/framework/aemu-stubs.jar",
                "aemu-bt.jar" to "system/framework/aemu-bt.jar",
                "aemu-bt-any.jar" to "system/framework/aemu-bt-any.jar",
                "aemu-wifi.jar" to "system/framework/aemu-wifi.jar",
                NfcEmu.JAR_NAME to NfcEmu.JAR_PATH,
                "aemu-sensorhub.jar" to "system/framework/aemu-sensorhub.jar",
            ).filter { (asset, to) ->
                // Pre-1.0 / 1.0 (API 1): no Bluetooth A2DP and no sensor hub to stand in for, and the placeholder services
                // (app_process with these jars) bring system_server down there; none installed, leftovers removed
                val skip = img.api <= 1 && (asset == "aemu-stubs.jar" || asset == "aemu-sensorhub.jar")
                if (skip) File(root, to).delete()
                !skip
            }
            Engine.GB -> listOf(
                "libashmemshim.so" to "system/lib/libashmemshim.so",
                "libGLES_dhd.so" to "system/lib/egl/libGLES_dhd.so",
                "gralloc.default.so" to "system/lib/hw/gralloc.default.so",
            )
            Engine.N64 -> return installNative64()
        }
        File(root, "system/bin/fbpaint").delete()
        // a static network debugging tool shipped by older versions; nothing runs it
        File(root, "system/bin/netprobe").delete()
        // Widevine L3 aborts on its first session under the translator (6.0: right after "Could not read
        // /data/mediadrm/IDM0/ay64.dat"); up to 6.0 it lives in mediaserver, which takes camera and audio down with it.
        // Without the plugin MediaDrm says Widevine is not supported and players fall back to clear content.
        if (engine == Engine.KK) for (d in listOf("system/vendor/lib/mediadrm", "vendor/lib/mediadrm")) {
            val wv = File(root, "$d/libwvdrmengine.so")
            if (wv.isFile && !isLink(wv)) {
                val parked = File(root, "system/.aemu-parked/${d.replace('/', '#')}#libwvdrmengine.so")
                parked.parentFile?.mkdirs(); parked.delete()
                if (wv.renameTo(parked)) log("Widevine plugin set aside (aborts under the translator)")
            }
        }
        // образы, подготовленные старой версией: вернуть родной gralloc.default из «парковки»
        val parkedGralloc = File(root, "system/.aemu-parked/system#lib#hw#gralloc.default.so")
        if (parkedGralloc.isFile) {
            val g = File(root, "system/lib/hw/gralloc.default.so")
            g.delete(); parkedGralloc.renameTo(g)
        }
        // gralloc.default, который выделяет память через ION (MediaTek и др.), без ядра не работает:
        // устройство выделения получается пустым и SurfaceFlinger падает — ставим gralloc движка
        val romGralloc = File(root, "system/lib/hw/gralloc.default.so")
        // (x86: the ION / extended-device replacements below are ARM-only; x86 Eclair gets its engine gralloc further down, every other x86 firmware keeps its own)
        if (engine == Engine.KK && img.arch == GuestArch.ARM && romGralloc.isFile && romGralloc.length() < 2_000_000) {
            val text = runCatching { String(romGralloc.readBytes(), Charsets.ISO_8859_1) }.getOrDefault("")
            // Qualcomm CAF gralloc (Sony Xperia 4.2.x on msm8960: "Failed to open the dev ion file!") allocates through /dev/ion
            // and libmemalloc / genlock, which the guest has no kernel for: the device it opens has no usable alloc() and
            // the first GraphicBuffer allocation of SurfaceFlinger calls NULL (SIGSEGV pc=0, lr libui+0x732f)
            if (text.contains("libion.so") || text.contains("ion_alloc") || text.contains("/dev/ion") ||
                text.contains("libmemalloc") || text.contains("libgenlock") || text.contains("pmem_adsp")) {
                val parked = File(root, "system/.aemu-parked/system#lib#hw#gralloc.default.so.ion")
                parked.parentFile?.mkdirs()
                if (romGralloc.renameTo(parked)) log("firmware gralloc uses ION / Qualcomm memalloc, replaced with engine gralloc")
            } else if ((GrallocProbe.allocDeviceSize(runCatching { romGralloc.readBytes() }.getOrDefault(ByteArray(0))) ?: 0) >
                GrallocProbe.AOSP_ALLOC_DEVICE_SIZE) {
                // Sony 4.2.x gralloc.default.so (no ION / memalloc text in it) with an extended alloc_device_t: alloc sits at +0x44,
                // the AOSP-layout libui calls +0x40 -> NULL (SIGSEGV pc=0, lr libui+0x732f). Same replacement as the ION case.
                val parked = File(root, "system/.aemu-parked/system#lib#hw#gralloc.default.so.ion")
                parked.parentFile?.mkdirs()
                if (romGralloc.renameTo(parked)) log("gralloc: firmware gralloc.default.so builds an extended alloc_device_t (${romGralloc.length()} bytes), replaced with engine gralloc")
            } else {
                log("gralloc: firmware gralloc.default.so kept (${romGralloc.length()} bytes, no ION / memalloc references)")
            }
        }
        // Broadcom (BCM21553 and friends: Samsung GT-S5300 / S5302 / S5360-class 2.3 firmware): the firmware's gralloc allocates every
        // buffer from /dev/gememalloc and its SurfaceFlinger composes through /dev/v3d. Both devices are emulated inside libaemushim
        // (native/bcmgpu), so the firmware's own gralloc, libui and libsurfaceflinger stay untouched. Trees prepared by an older build
        // set the gralloc aside; it is put back here.
        if (img.arch == GuestArch.ARM) {
            val n = BroadcomGpu.restoreParkedGralloc(root)
            if (n > 0) log("gralloc: firmware gralloc put back ($n file${if (n == 1) "" else "s"}); /dev/gememalloc is emulated by libaemushim")
            else if (usesGememalloc(runCatching { romGralloc.readBytes() }.getOrNull()))
                log("gralloc: firmware gralloc.default.so kept (Broadcom /dev/gememalloc, emulated by libaemushim)")
            if (n > 0 || usesGememalloc(runCatching { romGralloc.readBytes() }.getOrNull())) ensureGememallocPool()
        }
        // Single-page fb0 (the qemu fb0 always is one): the firmware gralloc.default blocks forever on its own module mutex (strace: FUTEX_WAIT on an
        // address inside gralloc.default.so, right after mmap of fb0), so SurfaceFlinger never finishes readyToRun and system_init never starts the
        // Java services. The engine gralloc (AOSP) handles the single-page case with a plain ashmem buffer. Stock AOSP gralloc since Eclair has the
        // bug (single-page branch asks for HW_2D, the pmem path then locks the mutex the caller holds), so it is not an Eclair-only problem: Froyo,
        // Gingerbread and the vendor trees built from them have it, and others of the same releases do not (no pmem path in them).
        // Modified for AEmulator Plus (2026-11-24): not decided by API level any more. The firmware's own gralloc is read (GrallocProbe.singlePageDeadlock:
        // pmem path + module mutex + single-page branch all in the module) and replaced only when it has the bug. A gralloc that cannot be read
        // (absent, not an ELF32 HAL module) keeps the earlier rule, API 5..7, so firmware that worked before is treated the same.
        // The firmware's own copy is the one kept in system/.aemu-parked once there is one (the file in place is then the engine's), so the
        // answer is the same on every boot.
        // Modified for AEmulator Plus (2026-11-17): x86 Eclair too. The Android-x86 / Atom Eclair firmware gralloc has the same single-page
        // fb0 deadlock, and engines/kk-x86/gralloc.default.so (AOSP gralloc, i386, single-page fb0 handled with a plain ashmem buffer) is
        // its replacement. Bionic firmware only: that build is linked against libcutils.so / liblog.so / libstdc++.so / libm.so / libdl.so /
        // libc.so (undefined __errno, __page_size, android_atomic_*), so a glibc firmware (Google TV, see GuestPreload.isGlibcFirmware) could not load it as it is: it gets the
        // patched build (engines/glibc-x86/gralloc.default.so + aegr.so) from glibcGralloc() instead, not from this block.
        val parkedFirmwareGralloc = File(root, "system/.aemu-parked/system#lib#hw#gralloc.default.so.eclair")
        val firmwareGrallocBytes: ByteArray? = (if (parkedFirmwareGralloc.isFile) parkedFirmwareGralloc else romGralloc.takeIf { it.isFile && !isLink(it) })
            ?.let { runCatching { it.readBytes() }.getOrNull() }
        val singlePage = firmwareGrallocBytes?.let { GrallocProbe.singlePageDeadlock(it) } ?: GrallocProbe.SinglePage.UNKNOWN
        val legacyEclairRule = singlePage == GrallocProbe.SinglePage.UNKNOWN && img.api in 5..7
        val singlePageDeadlock = singlePage == GrallocProbe.SinglePage.DEADLOCKS || legacyEclairRule
        if (firmwareGrallocBytes != null || legacyEclairRule)
            log("gralloc: single-page fb0 check of the firmware gralloc: " + when {
                legacyEclairRule -> "not readable as a gralloc module, API ${img.api} rule (replaced)"
                singlePage == GrallocProbe.SinglePage.DEADLOCKS -> "pmem path under the module mutex (blocks on a single page), replaced with engine gralloc"
                singlePage == GrallocProbe.SinglePage.SAFE -> "no such path, firmware gralloc kept"
                else -> "not readable as a gralloc module, firmware gralloc kept"
            })
        // Added for AEmulator Plus (2026-11-26): the libui of this firmware sizes its framebuffer FIFO from fb0's numFramebuffers (HTC Gingerbread),
        // which the AOSP-layout gralloc never fills in: libaemushim's hw_get_module puts GrallocProbe.FB_BUFFERS there (GuestRunner sets AEMU_FB_BUFFERS)
        if (img.arch == GuestArch.ARM && GrallocProbe.fbCountWanted(runCatching { File(root, "system/lib/libui.so").readBytes() }.getOrNull(), img.api))
            log("gralloc: this libui may take its framebuffer count from fb0 (mNumBuffers; always assumed for API ${GrallocProbe.FB_COUNT_API}), libaemushim supplies ${GrallocProbe.FB_BUFFERS} when the gralloc leaves it 0")
        val x86SinglePageGralloc = singlePageDeadlock && img.arch == GuestArch.X86 && engine == Engine.KK &&
            !GuestPreload.isGlibcFirmware(root) && EngineAssets.exists(ctx, "engines/${Engine.KK.id}${img.arch.assetSuffix}/gralloc.default.so")
        // 2026-11-21: MediaTek Gingerbread (TCT / Alcatel ONE TOUCH 4007D, 2.3.6, mt6575) hangs the way Eclair does: logcat shows
        // "gralloc: page flipping not supported (yres_virtual=800, requested=1600)" and then nothing, the SurfaceFlinger thread sits in
        // futex_wait (the firmware gralloc.default.so, 14 KB, waits on its own module mutex once fb0 offers a single page), so
        // readyToRun never returns and system_init never starts the Java services (no ActivityManager, no PackageManager).
        // Same cure as Eclair: the engine's gralloc, which serves a single-page fb0 with a plain ashmem buffer. Kept as a rule of its own
        // for the case that the probe above did not recognise that module (it was not tested on that binary): only an MTK one (a trace
        // in build.prop or its daemons) is replaced on this rule.
        val mtkGbGralloc = !singlePageDeadlock && img.api in 8..10 && img.arch == GuestArch.ARM && engine == Engine.KK && romGralloc.isFile &&
            (isMtkPlatform(root) || listOf("system/lib/hw", "vendor/lib/hw", "system/.aemu-parked").any { d ->
                File(root, d).list().orEmpty().any { Regex("""\.mt6\d+\.so$""").containsMatchIn(it) } })
        val eclairGralloc = (singlePageDeadlock && (img.arch == GuestArch.ARM || x86SinglePageGralloc)) || mtkGbGralloc
        // a tree an earlier build prepared on the API rule: the firmware's gralloc was set aside and the engine's put in its place, but the
        // firmware's own gralloc is not the one that blocks: put it back
        if (!eclairGralloc && parkedFirmwareGralloc.isFile && singlePage == GrallocProbe.SinglePage.SAFE) {
            runCatching {
                if (isLink(romGralloc)) Os.remove(romGralloc.absolutePath)
                parkedFirmwareGralloc.copyTo(romGralloc, overwrite = true)
                romGralloc.setReadable(true, false); romGralloc.setExecutable(true, false)
                parkedFirmwareGralloc.delete()
            }.onSuccess { log("gralloc: firmware gralloc put back (it has no single-page deadlock)") }
                .onFailure { log("gralloc: firmware gralloc not put back: ${it.message}") }
        }
        if (eclairGralloc && romGralloc.isFile) {
            val parked = File(root, "system/.aemu-parked/system#lib#hw#gralloc.default.so.eclair")
            if (!parked.exists()) {
                parked.parentFile?.mkdirs()
                if (runCatching { romGralloc.copyTo(parked) }.isSuccess) log(if (mtkGbGralloc) "MTK Gingerbread: firmware gralloc replaced with engine gralloc (single-page fb0 deadlock)" else "gralloc: firmware gralloc replaced with engine gralloc (single-page fb0 deadlock)")
            }
        }
        // The firmware gralloc that the engine's replaces (kept in the parking dir, so the answer is the same on every boot), and
        // whether the standard engine gralloc would break that firmware: it unmaps buffers its own process allocated while the
        // firmware's gralloc leaves them alone (see GtiGralloc / GrallocProbe). Only then the Eclair-behaviour variant is installed.
        val eclairParkedGralloc = File(root, "system/.aemu-parked/system#lib#hw#gralloc.default.so.eclair")
        val ionParkedGralloc = File(root, "system/.aemu-parked/system#lib#hw#gralloc.default.so.ion")
        val replacedGralloc = listOf(eclairParkedGralloc.takeIf { eclairGralloc }, ionParkedGralloc)
            .firstOrNull { it != null && it.isFile }
            ?.let { runCatching { it.readBytes() }.getOrNull() }
        val replacingFirmwareGralloc = eclairGralloc || ionParkedGralloc.isFile
        val engineGralloc = if (replacedGralloc == null) null
            else runCatching { eaOpen("engines/${engine.id}/gralloc.default.so").use { it.readBytes() } }.getOrNull()
        val grallocVariant = img.arch == GuestArch.ARM && GtiGralloc.applies(replacedGralloc, engineGralloc)
        if (replacedGralloc != null && engineGralloc != null && img.arch == GuestArch.ARM)
            log("gralloc: firmware ${GrallocProbe.verdict(replacedGralloc)}, engine ${GrallocProbe.verdict(engineGralloc)} -> " +
                if (grallocVariant) "Eclair-behaviour variant" else "standard engine gralloc")
        var copied = 0
        var skippedForArch = 0
        // 7.0+ libEGL on a qemu kernel (qemu.gles=1) only tries the "emulation" driver name
        val nougat = if (img.api >= 24 && copies.any { it.second == "system/lib/egl/libGLES_bridge.so" })
            listOf("libGLES_split.so" to "system/lib/egl/libGLES_emulation.so") else emptyList()
        // 7.0+ without the GPU bridge: libEGL would still find the bridge by scanning egl/, so it is not there at all
        val noBridge = img.api >= 24 && !gpuOn
        if (noBridge) {
            for (n in listOf("libGLES_bridge.so", "libGLES_emulation.so")) File(root, "system/lib/egl/$n").delete()
            // a scan skips libGLES_android.so; in "vendor software renderer" mode (qemu.gles=2) libEGL asks for
            // libGLES_swiftshader.so, which here is the stock software renderer
            val sw = File(root, "system/lib/egl/libGLES_swiftshader.so")
            if (!sw.exists() && !isLink(sw) && File(root, "system/lib/egl/libGLES_android.so").isFile)
                runCatching { Os.symlink("libGLES_android.so", sw.path) }
        }
        for ((from, to) in (copies + nougat).filter { !noBridge || !it.second.startsWith("system/lib/egl/libGLES_") } +
            listOf("@libaemushim.so" to "system/lib/libaemushim.so", "@libaemurlimit.so" to GuestPreload.RLIMIT.removePrefix("/"),
                "@libaemubinderguard.so" to GuestPreload.GUARD.removePrefix("/"),
                "@lights.default.so" to "system/lib/hw/lights.default.so") +
            // glibc (Google TV) firmware: fake /dev/shm_cache and /dev/shm_noncache so av_settings & co. can start
            (if (GuestPreload.isGlibcFirmware(root)) listOf("@libshmshim.so" to GuestPreload.SHMSHIM.removePrefix("/")) else emptyList())) {
            val dst = File(root, to)
            // gralloc движка — только если в прошивке своего нет
            if (from == "gralloc.default.so" && dst.isFile && !replacingFirmwareGralloc) continue
            // x86: kk-x86/gralloc.default.so is the Eclair build; every other x86 firmware keeps (or lacks) its own gralloc as before
            if (from == "gralloc.default.so" && img.arch != GuestArch.ARM && !eclairGralloc) continue
            // «@» — общий для всех движков файл
            // звуковой HAL стенда разложен под AudioFlinger HTC; остальным 4.2+ — вариант с раскладкой AOSP.
            // У Samsung свой audio_stream_out (лишние слоты) — с ним AOSP-вариант роняет mediaserver,
            // поэтому там остаётся исходный: выход не открывается, система работает без звука.
            // Samsung 4.3 AudioFlinger uses the KitKat slots (verified on I9300 XXUGNJ2: init_check 0x44,
            // open_output_stream 0x6c, stream write 0x40), so only 4.1–4.2 TouchWiz keeps the stand HAL
            // Samsung 4.0 (api 14-15, e.g. GT-P7300) has the ICS device layout (no get_master_volume /
            // set_master_mute slots): the stand HAL's JB layout put a data pointer in a slot AudioFlinger calls
            // right after get_supported_devices (SIGSEGV pc inside libaudioflinger .data), so it takes the ICS HAL
            val samsung = isSamsungFirmware()
            val htcLike = img.skin.contains("HTC", true) || (samsung && img.api in 16..17)
            val mtkHw = from == "audio.primary.default.so" && engine == Engine.KK && isMtkHwOnlyAudio(root)
            val name = when {
                // firmware whose gralloc leaves same-process buffers alone but the engine's would unmap them (see GtiGralloc)
                from == "gralloc.default.so" && grallocVariant -> GtiGralloc.ASSET
                mtkHw -> "audio.primary.mtk.so"
                // Samsung 4.1 / 4.2 (api 16-17) whose AudioFlinger opens the output at slot 108 (AOSP JB layout): the M7 stand-in HAL has
                // the TouchWiz 4.2/4.3 layout (open_output_stream at 116), so that call lands on get_parameters, the primary output
                // never opens ("Failed to open primary output") and AudioService.<init> throws. The AOSP-layout HAL fits.
                // Fixed for api 17 (2026-11-11): AOSP-based ROMs on Samsung devices (CyanogenMod 10.1 on GT-I9300, 4.2.2) are
                // "Samsung" to isSamsungFirmware() and fell into htcLike below, which kept the 116-slot stand-in HAL:
                // logcat "Not output found for attached devices 00000002" / "Failed to open primary output", no sound at all.
                samsung && img.api in 16..17 && from == "audio.primary.default.so" && openOutputSlotIs(108) -> "audio.primary.aosp.so"
                // Samsung 4.1.x (GT-I9100 4.1.1) whose AudioFlinger still calls the ICS-style open_output_stream at slot 104
                // (devices, &format, &channels, &rate, &out): the stand-in HAL has the 4.2/4.3 layout, slot 104 lands on another
                // method and mediaserver dies in AudioFlinger::openOutput (SIGSEGV pc inside audio.primary.default.so, code 139).
                // The jb41 build is the ICS device with API 1.0 and the 4.1 stream tail; without it the plain ICS HAL does the job.
                samsung && img.api == 16 && from == "audio.primary.default.so" && openOutputSlotIs(104) -> {
                    val jb41 = runCatching { eaSize("engines/${engine.id}/audio.primary.jb41.so") }.getOrDefault(-1L) > 0
                    log("audio: Samsung 4.1 AudioFlinger calls open_output_stream at +104 (ICS-style device), using the ${if (jb41) "4.1" else "ICS"} layout HAL")
                    if (jb41) "audio.primary.jb41.so" else "audio.primary.ics.so"
                }
                from != "audio.primary.default.so" || htcLike -> from
                // 4.0 has its own audio_hw_device layout; Qualcomm CAF builds add set_fm_volume/open_output_session
                img.api in 14..15 -> when {
                    qcomAudioFlinger() -> "audio.primary.ics-qcom.so"
                    // the +0xc-shifted device layout only when this firmware's AudioFlinger really calls
                    // open_output_stream at +116; stock ICS (+104, e.g. GT-P7300 4.0.4) must keep the plain ICS HAL,
                    // otherwise AudioFlinger calls set_parameters instead and mediaserver dies in readOutputParameters
                    samsung && samsungDeviceSlots() -> "audio.primary.ics-samsung.so"
                    // ICS 4.0.x build with the JB/KK device layout (get_master_volume slot present, e.g. Nexus Q):
                    // open_output_stream is at +108, which the plain ICS HAL leaves as close_output_stream -> SIGSEGV
                    // in mediaserver at AudioFlinger::openOutput. The AOSP-layout HAL matches that slot.
                    openOutputSlotIs(108) -> "audio.primary.aosp.so"
                    else -> "audio.primary.ics.so"
                }
                // Samsung KitKat+ whose AudioFlinger calls open_output_stream at +116 (the +0xc-shifted device layout):
                // the AOSP-layout HAL answers that slot with another method, the policy gets no primary output
                // ("Failed to open primary output", init_check "No such device") and mediaserver then dies in the
                // half-initialised policy (heap corruption in audio_policy.default.so, code 139)
                samsung && img.api >= 18 && samsungDeviceSlots() -> {
                    log("audio: Samsung AudioFlinger calls open_output_stream at +116, using the shifted-layout HAL")
                    "audio.primary.ics-samsung.so"
                }
                // Sony 4.2.x (CAF): set_fm_volume sits after get_master_volume, the rest of the device is 4 bytes further than AOSP.
                // With the AOSP layout AudioFlinger::loadHwModule reads get_master_mute past the end of the device
                // (SIGSEGV pc inside .data, mediaserver) or the module does not open at all (no sound).
                img.api in 16..18 && afHasFmVolumeSlot() -> {
                    log("audio: AudioFlinger has set_fm_volume after get_master_volume, using the FM-volume layout HAL")
                    "audio.primary.fmvol.so"
                }
                directTrackAudio() -> "audio.primary.directtrack.so"
                img.api >= 16 -> "audio.primary.aosp.so"
                else -> from
            }
            val asset = if (name.startsWith("@")) "engines/common/${name.drop(1)}" else "engines/${engine.id}/$name"
            // x86: the helper libraries are ARM binaries until their x86 builds are added; a file that is not there is skipped
            if (img.arch != GuestArch.ARM && eaSize(asset) < 0) { skippedForArch++; continue }
            val size = runCatching { eaSize(asset) }.getOrDefault(-1L)
            // Samsung 4.1 (api 16) AudioFlinger accepts only device API 1.0; the stand-in HAL says 2.0 (see AudioHalAbi.withDeviceVersion)
            // the device API version this firmware's own AudioFlinger demands, read from its code (AudioHalAbi.expectedDeviceVersion);
            // the engine HALs say 2.0, so only a build that wants something else gets an adjusted copy
            val wantVer: Int? = if (name == "audio.primary.default.so" || name == "audio.primary.aosp.so") expectedHalVersion() else null
            // Sony 4.2.x firmware gralloc (extended alloc_device_t) replaced above: its libui frees buffers through device slot +0x48
            // Modified for AEmulator Plus (2026-11-01): only when this firmware's libui really frees through +0x48. A bigger
            // device alone is not enough (a MediaTek 4.2 ION gralloc has one, its libui calls +0x44, and the moved free left
            // NULL there: SurfaceFlinger SIGSEGV pc=0 in libui).
            val libuiSlot = if (from == "gralloc.default.so" && img.arch == GuestArch.ARM) runCatching {
                GrallocProbe.libuiFreeSlot(File(root, "system/lib/libui.so").readBytes())
            }.getOrNull() else null
            val sonyFree = from == "gralloc.default.so" && img.arch == GuestArch.ARM && replacedGralloc != null && libuiSlot != 0x44 &&
                (GrallocProbe.allocDeviceSize(replacedGralloc) ?: 0) > GrallocProbe.AOSP_ALLOC_DEVICE_SIZE
            // Modified for AEmulator Plus (2026-11-12): firmware whose native windows / buffers are one word longer than AOSP's
            // (Sprd MocorDroid libui): the GLES bridge's query/perform slots move with them (see NativeWindowProbe)
            val windowShift = if (to == "system/lib/egl/libGLES_bridge.so" && img.arch == GuestArch.ARM) nativeWindowShift() else 0
            val halBytes: ByteArray? = if (sonyFree)
                runCatching { eaOpen(asset).use { it.readBytes() } }.getOrNull()?.let { GrallocProbe.withFreeAtSlot48(it) }
            else if (windowShift != 0)
                runCatching { eaOpen(asset).use { it.readBytes() } }.getOrNull()?.let { NativeWindowProbe.withWindowShift(it, windowShift) }
                    ?: run { log("GL: bridge window slots could not be moved for this firmware's native window layout, bridge left as is"); null }
            else if (wantVer != null && wantVer != 0x0200)
                runCatching { eaOpen(asset).use { it.readBytes() } }.getOrNull()?.let { AudioHalAbi.withDeviceVersion(it, wantVer) }
            else null
            if (halBytes != null && dst.isFile && !isLink(dst) && dst.length() == halBytes.size.toLong() &&
                runCatching { dst.readBytes().contentEquals(halBytes) }.getOrDefault(false)) continue
            if (halBytes == null && dst.isFile && size >= 0 && dst.length() == size && sameContent(asset, dst)) continue
            if (mtkHw) runCatching {
                // keep the firmware's own HAL (never one of ours): isMtkAudio keeps working after the swap
                val parked = File(root, "system/.aemu-parked/system#lib#hw#audio.primary.default.so")
                if (!parked.isFile && dst.isFile) { parked.parentFile?.mkdirs(); dst.copyTo(parked) }
                log("audio: MediaTek HAL layout in hw/audio.primary.default.so")
            }
            runCatching {
                dst.parentFile?.mkdirs()
                if (isLink(dst)) Os.remove(dst.absolutePath)
                if (halBytes != null) {
                    dst.outputStream().use { o -> o.write(halBytes) }
                    if (sonyFree) log("gralloc: Sony libui frees through alloc_device_t +0x48, engine gralloc adjusted (free moved from +0x44)")
                    else if (windowShift != 0) log("GL: this firmware's native windows are $windowShift bytes longer than AOSP's (buffer handle at +0x${(NativeWindowProbe.AOSP_HANDLE_OFFSET + windowShift).toString(16)}), bridge window slots moved to match")
                    else log("audio: this AudioFlinger accepts only hw device version 0x${wantVer?.toString(16)} (read from libaudioflinger), HAL adjusted from 0x200")
                } else eaOpen(asset).use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
                dst.setReadable(true, false)
                dst.setExecutable(true, false)
                copied++
                if (name == "audio.primary.directtrack.so") log("audio: verified CAF direct-track stream ABI selected")
                if (name == GtiGralloc.ASSET) log("gralloc: Eclair-behaviour variant installed (same-process buffers are not re-mapped or unmapped)")
                if (from == "gralloc.default.so" && x86SinglePageGralloc) log("gralloc: x86 engine gralloc installed (a single-page fb0 no longer blocks on the module mutex)")
            }.onFailure { log("${from.removePrefix("@")} missing from engine set: ${it.message}") }
        }
        if (skippedForArch > 0)
            log("${img.arch.id}: $skippedForArch engine helper files have no ${img.arch.id} build yet (assets/engines/*${img.arch.assetSuffix}); the guest runs without them")
        // Replicate camera.default.so into vendor/lib/hw and 64-bit libraries for modern cameraserver and apps
        val cam32 = File(root, "system/lib/hw/camera.default.so")
        val vcam32 = File(root, "vendor/lib/hw/camera.default.so")
        if (cam32.isFile && File(root, "vendor/lib/hw").isDirectory && (!vcam32.exists() || vcam32.length() != cam32.length())) {
            runCatching { cam32.copyTo(vcam32, overwrite = true) }
        }
        if (File(root, "system/lib64").isDirectory) {
            val cam64 = File(root, "system/lib64/hw/camera.default.so")
            val vcam64 = File(root, "vendor/lib64/hw/camera.default.so")
            runCatching {
                // a kernel of the native engine may bring its own build of the HAL
                val asset64 = (if (engine == Engine.N64) kernel.assets.reversed() else emptyList())
                    .firstNotNullOfOrNull { EngineAssets.layerAsset(ctx, it, "system#lib64#hw#camera.default.so", EngineAssets.ARM64) }
                    ?: "engines/common/camera.default64.so"
                val size64 = eaSize(asset64)
                if (!cam64.exists() || cam64.length() != size64) {
                    cam64.parentFile?.mkdirs()
                    eaOpen(asset64).use { i -> cam64.outputStream().use { o -> i.copyTo(o) } }
                    cam64.setReadable(true, false)
                }
                if (File(root, "vendor/lib64/hw").isDirectory && (!vcam64.exists() || vcam64.length() != cam64.length())) {
                    cam64.copyTo(vcam64, overwrite = true)
                }
            }
        }
        linkerLibRange()
        // вендорские драйверы RenderScript (Adreno, Mali…) лезут в GPU; без них libRS берёт процессорный
        for (dir in listOf("system/lib", "vendor/lib", "system/vendor/lib")) {
            File(root, dir).listFiles()?.filter { it.name.startsWith("libRSDriver_") }?.forEach { f ->
                val parked = File(root, "system/.aemu-parked/${f.relativeTo(root).path.replace('/', '#')}")
                parked.parentFile?.mkdirs()
                if (f.renameTo(parked)) log("RenderScript: removed vendor driver ${f.name}")
            }
        }
        // netfilter в эмуляторе нет: iptables всегда падает, а netd 4.x (Samsung) считает это фатальным
        // для NetworkManagementService/ConnectivityService — ставим пустую программу, родную прячем
        val trueSize = runCatching { eaSize("engines/common/aemu_true.so") }.getOrDefault(-1L)
        // MIUI: invoke-as runs FirewallService's iptables loop as root; under qemu that shell never sees its
        // children exit, so ConnectivityService (and the whole boot) hangs in CommandLineUtils.waitFor
        // Fix for "stuck on boot" (KK engine, 5.x-7.x): netd runs `ip -4 rule flush` at start and waits for it. The engine's stand-in
        // netlink socket answers the RTM_GETRULE dump with a bare NLMSG_DONE whose nlmsg_pid is the request's (0), but `ip` reads its own
        // port id back with getsockname() (the pid) and drops every reply that is not addressed to it, so it waits for ever
        // (guest-boot-processes: `ip` in __skb_wait_for_more_packets, net.log: "запрос типа 34 — ответили 20 Б" once per boot, netd never
        // serves, zygote is never started). Routing is not real here anyway (the netlink answers are all stand-ins), so `ip` is the
        // same empty program as iptables: nothing is applied, nothing waits.
        val fakeIp = engine == Engine.KK && img.api >= 23
        val fakes = listOf("bin/iptables", "bin/ip6tables") + (if (fakeIp) listOf("bin/ip") else emptyList()) +
            if (img.skin.contains("MIUI", true)) listOf("xbin/invoke-as") else emptyList()
        for (rel in fakes) {
            val n = rel.substringAfter('/')
            val f = File(root, "system/$rel")
            if (!f.exists() && !isLink(f) || trueSize < 0 || (!isLink(f) && f.length() == trueSize)) continue
            runCatching {
                val parked = File(root, "system/.aemu-parked/system#${rel.replace('/', '#')}")
                parked.parentFile?.mkdirs()
                if (isLink(f)) Os.remove(f.absolutePath) else if (!parked.exists()) f.renameTo(parked) else f.delete()
                eaOpen("engines/common/aemu_true.so").use { i -> f.outputStream().use { o -> i.copyTo(o) } }
                f.setReadable(true, false); f.setExecutable(true, false)
                copied++
            }.onFailure { log("$n not replaced: ${it.message}") }
        }
        // камера 2.3: заглушка вместо вендорской libcamera.so, которая лезет в /dev/msm_camera
        val cam = File(root, "system/lib/libcamera.so")
        val stamp = File(root, "system/lib/libcamera.so.aemu")
        val parkedCam = File(root, "system/.aemu-parked/system#lib#libcamera.so")
        val htc = img.skin.contains("HTC", true)
        // заглушка собрана под интерфейс камеры HTC — у других производителей оставляем родную
        if (!htc && stamp.isFile && parkedCam.isFile) { cam.delete(); parkedCam.renameTo(cam); stamp.delete() }
        if (engine == Engine.GB && htc) {
            if (cam.isFile && !stamp.isFile) {
                runCatching {
                    File(root, "system/.aemu-parked").mkdirs()
                    cam.copyTo(File(root, "system/.aemu-parked/system#lib#libcamera.so"), overwrite = true)
                    eaOpen("engines/gb/libcamera.so").use { i -> cam.outputStream().use { o -> i.copyTo(o) } }
                    stamp.writeText("1")
                }
            }
        }
        // 2.3, Qualcomm: the camera HAL needs the modem (ONCRPC) and quits mediaserver without it — a HAL with no cameras.
        // Only for the HAL_* interface of 2.3 (API 9-10): the stub exports nothing else. Samsung's 2.1/2.2 (and 2.3 with
        // libseccameraadaptor) link libcameraservice against the C symbol openCameraHardware, which the stub lacks, so
        // mediaserver dies at link time ("cannot locate 'openCameraHardware'") — those keep their own libcamera.so.
        // The bare C symbol only: a dynamic-symbol entry is NUL-separated, so "\u0000openCameraHardware\u0000" is the 2.1/2.2 function,
        // while 2.3's "HAL_openCameraHardware" (the interface the stub does export) must not count. A plain contains() matched both
        // and kept the stub off every 2.3 firmware (Sony LT15i: mediaserver died in HAL_getNumberOfCameras, "Failed to lookup RPC client").
        fun needsLegacyCameraSymbol(): Boolean = listOf("libcameraservice.so", "libseccameraadaptor.so").any { n ->
            val f = File(root, "system/lib/$n")
            // Modified for AEmulator Plus (2026-12-06): Samsung's 2.3 libseccameraadaptor.so (Galaxy Ace GT-S5830) imports the C++ class
            // android::QualcommCameraHardware (e.g. getPreviewBuffer(int)) straight from libcamera.so. The stub exports only the three
            // HAL_* functions, so mediaserver died at link time ("cannot locate '_ZN7android22QualcommCameraHardware16getPreviewBufferEi'",
            // code 255, restarted 12 times). Such a firmware keeps its own libcamera.so, like the openCameraHardware ones.
            f.isFile && runCatching {
                val t = String(f.readBytes(), Charsets.ISO_8859_1)
                t.contains("\u0000openCameraHardware\u0000") || t.contains("_ZN7android22QualcommCameraHardware")
            }.getOrDefault(false)
        }
        val stubOk = img.api in 9..10 && !htc && !needsLegacyCameraSymbol()
        // a stub that an earlier build put on a firmware it does not fit: put the stock library back
        if (!stubOk && !htc && parkedCam.isFile && !stamp.isFile) runCatching {
            val noneSize = eaSize("engines/common/libcamera.none.so")
            if (noneSize > 0 && cam.length() == noneSize) {
                cam.delete(); parkedCam.renameTo(cam)
                log("camera: stock libcamera.so restored (the empty HAL does not fit this firmware)")
                copied++
            }
        }
        if (stubOk && cam.isFile && !parkedCam.exists() && cam.length() > 4096) {
            val text = runCatching { String(cam.readBytes(), Charsets.ISO_8859_1) }.getOrDefault("")
            if (listOf("libcald", "liboemcamera", "oncrpc").any { text.contains(it) }) runCatching {
                File(root, "system/.aemu-parked").mkdirs()
                cam.copyTo(parkedCam, overwrite = true)
                eaOpen("engines/common/libcamera.none.so").use { i -> cam.outputStream().use { o -> i.copyTo(o) } }
                log("camera: the firmware's 2.3 HAL needs the modem, replaced with an empty one (stock kept)")
                copied++
            }
        }
        // say so when a Qualcomm 2.3 HAL that needs the modem is left in place: that is the next mediaserver exit (code 1)
        if (img.api in 9..10 && !htc && cam.isFile && !parkedCam.exists() && cam.length() > 4096) {
            val text = runCatching { String(cam.readBytes(), Charsets.ISO_8859_1) }.getOrDefault("")
            if (listOf("libcald", "liboemcamera", "oncrpc").any { text.contains(it) } && !stubOk)
                log("camera: libcamera.so needs the modem, but the empty HAL was not installed (legacy openCameraHardware / QualcommCameraHardware symbol: ${needsLegacyCameraSymbol()})")
        }
        if (copied > 0) log("engine ${engine.id} files updated: $copied")
    }

    /**
     * The 2.x linker gives libraries that are not prelinked addresses from a fixed range of its own. AOSP's is
     * 0x80000000 - 0x90000000; Sony's 2.3 (Xperia 2011) uses 0x40000000 - 0x50000000, which is exactly where the
     * stand's qemu keeps the guest stack and its own mappings: nothing fits ("cannot map library
     * 'libashmemshim.so'. no vspace available", every service exits with 255). The range is a constant in the
     * linker — base, size, 1 MB step — and is moved to 0x90000000, which Sony's prelink map leaves free.
     */
    private fun linkerLibRange() {
        if (img.api > 10) return
        val f = File(root, "system/bin/linker")
        if (!f.isFile || f.length() > 4_000_000) return
        runCatching {
            val d = f.readBytes()
            val b = java.nio.ByteBuffer.wrap(d).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            var off = 0
            while (off + 12 <= d.size) {
                if (b.getInt(off) == 0x40000000 && b.getInt(off + 4) == 0x10000000 && b.getInt(off + 8) == 0x100000) {
                    b.putInt(off, 0x90000000.toInt())
                    f.writeBytes(d)
                    log("linker: range for non-prelinked libraries moved from 0x40000000 to 0x90000000")
                    break
                }
                off += 4
            }
        }
    }

    /** Направляет загрузчик EGL прошивки на GL-мост (или на программный растеризатор). */
    private fun eglConfig(gpu: Boolean) {
        // Added for AEmulator Plus (2026-11-25): Android 1.0 - 1.6 have no egl.cfg; their libEGL loads libagl.so, which the open bridge replaces
        if (img.api < OpenGl.EGL_CFG_API && img.arch == GuestArch.ARM) {
            val agl = File(root, OpenGl.driverPath(img.api))
            val kept = File(agl.parentFile, OpenGl.AGL_KEPT)
            if (gpu && OpenGl.arm(ctx, img, paths.dir)) {
                runCatching {
                    if (!kept.isFile && agl.isFile) agl.renameTo(kept)       // (the guest's own software renderer, back when the bridge is off)
                    installAsset(OpenGl.ARM32, agl)
                    log("GL: open bridge installed as libagl.so for the 1.x guest (host renderer)")
                }.onFailure { log("GL: open bridge failed to install: ${it.message}") }
                return
            }
            if (kept.isFile) { agl.delete(); kept.renameTo(agl); log("GL: libagl.so restored") }
        }
        // x86 Lollipop/Marshmallow firmware without the AOSP software renderer (also covers images imported by older builds)
        X86SoftwareGles.ensure(ctx, root, img.api, log)
        val dir = File(root, "system/lib/egl").apply { mkdirs() }
        val cfg = File(dir, "egl.cfg")
        val cfgRom = File(dir, "egl.cfg.rom")
        // Motorola (e.g. XT910 4.0.4): egl.cfg is a symlink to /sys/egl/egl.cfg, which doesn't exist on the
        // host, so reading/writing through it fails with ENOENT and aborts boot. Replace it with a real file.
        if (isLink(cfg)) runCatching { Os.remove(cfg.absolutePath) }.onFailure { log("egl.cfg: symlink removal failed: ${it.message}"); cfg.delete() }
        if (!cfgRom.isFile && cfg.isFile) cfg.copyTo(cfgRom, overwrite = true)
        when (engine) {
            Engine.N64 -> {}
            Engine.GB -> {
                val bridgeFile = File(dir, "libGLES_aemu.so")
                if (gpu && OpenGl.arm(ctx, img, paths.dir)) {
                    // Added for AEmulator Plus (2026-11-25): the open bridge is the 2.x guest's whole EGL (libGLES_dhd.so stays unused in its directory)
                    runCatching { installAsset(OpenGl.ARM32, bridgeFile) }.onFailure { log("GL: open bridge failed to install: ${it.message}") }
                    cfg.writeText(OpenGl.eglCfg(img.api))
                    log("GL: open bridge installed for the 2.x guest (host renderer)")
                } else {
                    bridgeFile.delete()
                    cfg.writeText(if (gpu) "0 0 dhd\n" else "0 0 android\n")
                }
            }
            Engine.KK -> {
                // Windows 10 Mobile (Astoria): the firmware's Hyper-V EGL stays and the shim's GLRender channel is its GPU (HyperVGraphics).
                // None of the bridge's names may stay in egl/: libEGL would find them before the firmware's libEGL_hyperv.so.
                if (gpu && img.arch == GuestArch.ARM && hypervComposerKept()) {
                    for (n in listOf("libGLES.so", "libGLES_aemu.so", "libEGL_aemu.so", "libGLESv1_CM_aemu.so", "libGLESv2_aemu.so", "libGLES_bridge.so", "libGLES_split.so"))
                        File(dir, n).delete()
                    cfg.writeText("0 0 hyperv\n")
                    log("GL: the firmware's Hyper-V EGL is kept (egl.cfg \"0 0 hyperv\"), its GLRender channel is served by the shim")
                    return
                }
                // сам мост лежит как libGLES_bridge.so; все имена, которые ищут загрузчики EGL (libGLES.so у 4.4,
                // libGLES_<тег>.so по egl.cfg, раздельные libEGL_/libGLESv*_), занимает переходник libGLES_split:
                // он чинит загрузку текстур, сводит раздельные библиотеки в один мост и даёт SurfaceFlinger ES2
                val bridge = File(dir, "libGLES_bridge.so")
                val sw = File(dir, "libGLES_android.so")
                val swOff = File(dir, "libGLES_android.so.sw")
                val names = listOf("libGLES.so", "libGLES_aemu.so", "libGLES_android.so", "libEGL_aemu.so", "libGLESv1_CM_aemu.so", "libGLESv2_aemu.so")
                // Added for AEmulator Plus (2026-11-20): x86-32 firmware. The engine's guest GL library is ARM only, so the open i386 bridge
                // (solo mode: it is the whole EGL, no software renderer behind it) goes under every name libEGL looks for, except
                // libGLES_android.so: that is the firmware's / X86SoftwareGles' own software renderer and stays for the GPU-off case.
                // Modified for AEmulator Plus (2026-11-25): an ARM guest (2.0+) gets the same open bridge, in its armv7 build (see OpenGl)
                val openArm = OpenGl.arm(ctx, img, paths.dir)
                if (EngineAssets.kkX86OpenBridge(ctx, engine, img.arch) || openArm) {
                    val x86Names = names.filter { it != "libGLES_android.so" } + (if (img.api >= 24) listOf("libGLES_emulation.so") else emptyList())
                    val bridgeAsset = if (openArm) OpenGl.ARM32 else EngineAssets.X86_I386_GPU_BRIDGE
                    // (a run on the engine's driver put its shim over the firmware's software renderer and set that aside: give it back)
                    if (swOff.isFile) { sw.delete(); swOff.renameTo(sw) }
                    if (gpu) {
                        runCatching {
                            for (n in x86Names) installAsset(bridgeAsset, File(dir, n))
                            File(dir, "libGLES_bridge.so").delete(); File(dir, "libGLES_split.so").delete()
                        }.onFailure { log("GL: open bridge failed to install: ${it.message}") }
                        // (up to 4.0.4 the bridge is the only impl, later loaders take the last line, the others the one with impl=1; x86 firmware
                        // has the same two-impl EGL, so it gets the same lines: before 2026-11-25 it kept libagl's configs next to ours from 2.0 on)
                        cfg.writeText(OpenGl.eglCfg(img.api))
                        log(if (openArm) "GL: open bridge installed for the ARM guest (host renderer)" else "GL: open i386 bridge installed for the x86 guest (host renderer)")
                    } else {
                        // software rendering: none of our names may stay, libEGL would find the bridge by scanning egl/
                        val keepPlain = img.arch != GuestArch.ARM && img.api in 20..23
                        for (n in x86Names) if (!(keepPlain && n == "libGLES.so")) File(dir, n).delete()
                        File(dir, "libGLES_bridge.so").delete(); File(dir, "libGLES_split.so").delete()
                        cfg.writeText("0 0 android\n")
                    }
                    return
                }
                if (gpu && bridge.isFile) {
                    if (!swOff.isFile && sw.isFile && sw.length() != splitSize() && sw.length() != assetSize(OPEN_GL)) sw.renameTo(swOff)
                    // test switch: a file "glopen" in the image's directory puts the open bridge (native/glbridge,
                    // armv7) on those names; it stands in front of the shim, which keeps the compositor and hwui
                    val open = openGl32()
                    val asset = if (open) OPEN_GL else "engines/kk/libGLES_split.so"
                    val all = names + (if (img.api >= 24) listOf("libGLES_emulation.so") else emptyList())
                    runCatching {
                        for (n in all) installAsset(asset, File(dir, n))
                        val shim = File(dir, "libGLES_split.so")
                        if (open) installAsset("engines/kk/libGLES_split.so", shim) else shim.delete()
                    }.onFailure { log("GL: shim failed to install: ${it.message}") }
                    if (open) log("GL: open bridge in front of the 4.4 engine's one (glopen)")
                    // часть загрузчиков (Samsung 4.3) берут последнюю строку, остальные — строку с impl=1
                    cfg.writeText("0 0 android\n0 1 aemu\n")
                } else {
                    // программная отрисовка: убираем все наши имена, иначе загрузчик 4.4 всё равно найдёт libGLES.so
                    // (x86 5.x/6.0 libEGL ignores egl.cfg and asks for egl/libGLES.so first, then scans for libGLES_<tag>.so, which
                    // never takes libGLES_android.so: the file X86SoftwareGles.ensure put under that name just above has to stay,
                    // or SurfaceFlinger aborts with "couldn't find an OpenGL ES implementation", exit 132)
                    val keepPlain = img.arch != GuestArch.ARM && img.api in 20..23
                    for (n in names) if (n != "libGLES_android.so" && !(keepPlain && n == "libGLES.so")) File(dir, n).delete()
                    if (swOff.isFile) { sw.delete(); swOff.renameTo(sw) }
                    cfg.writeText("0 0 android\n")
                }
            }
        }
    }

    private fun isElf64(f: File): Boolean = runCatching {
        f.inputStream().use { i -> val b = ByteArray(5); i.read(b) == 5 && b[4] == 2.toByte() }
    }.getOrDefault(false)

    private fun sameContent(asset: String, f: File): Boolean = runCatching {
        fun crc(i: java.io.InputStream): Long {
            val c = java.util.zip.CRC32(); val b = ByteArray(1 shl 16)
            while (true) { val n = i.read(b); if (n < 0) break; c.update(b, 0, n) }
            return c.value
        }
        eaOpen(asset).use { crc(it) } == f.inputStream().use { crc(it) }
    }.getOrDefault(false)

    /** Пустые таблицы xt_qtaguid, на которые гостевая прослойка подменяет /proc/net/xt_qtaguid/… */
    /**
     * Images imported from a zip that lost its symlinks have system/bin/sh as a 4-byte text file ("mksh"), so
     * `adb shell` ends in "Error while loading .../system/bin/sh: Exec format error", and so does every toolbox applet
     * (ls, cat, ...) that is a 7-byte file saying "toolbox". Such images are repaired here, once per image
     * (see [FlattenedLinks]); new imports are repaired by Importer.finishTree.
     */
    private fun flattenedLinks() = runCatching {
        val stamp = File(root, ".aemu-flatlinks")
        if (stamp.isFile) return@runCatching
        FlattenedLinks.repair(root, log)
        stamp.writeText("1\n")
    }.onFailure { log("symlinks: flattened link repair failed: ${it.message}") }

    /**
     * 2026-11-21. Alcatel/TCL (JRD) firmware is split in two: most of what AOSP keeps under /system lives in the custpack partition,
     * and stock /system holds links into it (system/build.prop and system/fonts, handled elsewhere, are two of them). A package
     * that lost the links leaves holes that surface one by one, far from their cause:
     *  - framework/framework-res.apk (+ mtkBase-res.apk, Jrdshared.apk): no "android" package, so every permission is unknown
     *    (\"Unknown permission android.permission.WAKE_LOCK\"), NullPointerException in PackageManagerService.grantPermissionsLP, the
     *    system context has no package info and system_server dies; the zygote follows (exit 137);
     *  - media/audio: no ringtones, alarms, notifications or UI sounds (MediaScanner, RingtoneManager, Settings defaults);
     *  - media/bootanimation.zip, shutdown_animation.gif: the stock boot animation;
     *  - etc/apns-conf.xml: TelephonyProvider has no APN list (no data, no MMS), etc/plmn-list.conf: no operator names,
     *    etc/agps_profiles_conf.xml: agpsd / GpsLocationProvider find no profile;
     *  - usr/keylayout: the board's own key layout (isdm_KeypadLayout.kl) is missing next to the ones the firmware keeps.
     * One table of (system path <- custpack path). A rule with [Rule.merge] links every entry of the custpack directory that the
     * system directory lacks, otherwise the path itself is linked. Links are relative and stay inside the tree; anything that
     * already works (a real file, a non-empty directory, a link that resolves) is left alone, so this runs on every start and
     * repairs a tree imported before it existed. Custpack entries no rule covers are listed in the log for the next round.
     */
    private class CustpackRule(val dest: String, val src: String, val merge: Boolean = false, val ext: String? = null)

    private fun custpackLinks() = runCatching {
        val nofollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
        val rootPath = root.canonicalPath + File.separator
        val bases = listOf("custpack", "system/custpack").map { File(root, it) }.filter { it.isDirectory }
        if (bases.isEmpty()) return@runCatching
        val sysDir = File(root, "system")
        val rules = listOf(
            CustpackRule("framework", "framework", merge = true, ext = ".apk"),
            CustpackRule("usr/keylayout", "usr/keylayout", merge = true),
            CustpackRule("media", "JRD_custres/media", merge = true),
            CustpackRule("media/audio", "JRD_custres/audio"),
            CustpackRule("etc/apns-conf.xml", "apns-conf.xml"),
            CustpackRule("etc/plmn-list.conf", "plmn-list.conf"),
            CustpackRule("etc/agps_profiles_conf.xml", "agps_profiles_conf.xml"),
        )
        val linked = ArrayList<String>()
        /** links [dest] to [src] when [dest] is missing, a dangling link, an empty file or an empty directory */
        fun link(dest: File, src: File): Boolean {
            if (!runCatching { src.exists() && src.canonicalPath.startsWith(rootPath) }.getOrDefault(false)) return false
            val path = dest.toPath()
            if (java.nio.file.Files.exists(path, nofollow)) {
                val isLink = java.nio.file.Files.isSymbolicLink(path)
                val works = dest.exists() && (if (dest.isDirectory) dest.list().orEmpty().isNotEmpty() else dest.length() > 0)
                if (works) return false
                if (!isLink && dest.isDirectory && dest.list().orEmpty().isNotEmpty()) return false
                java.nio.file.Files.delete(path)
            }
            dest.parentFile?.mkdirs()
            java.nio.file.Files.createSymbolicLink(path, java.nio.file.Paths.get(dest.parentFile!!.toPath().relativize(src.toPath()).toString()))
            linked += dest.relativeTo(sysDir).path
            return true
        }
        for (rule in rules) for (base in bases) {
            val src = File(base, rule.src)
            if (!src.exists()) continue
            val dest = File(sysDir, rule.dest)
            // a real, populated directory takes the entries it lacks one by one; a missing one is linked as a whole
            val canMerge = rule.merge && src.isDirectory && dest.isDirectory && !java.nio.file.Files.isSymbolicLink(dest.toPath())
            if (canMerge) {
                for (child in src.listFiles().orEmpty().sortedBy { it.name }) {
                    if (rule.ext != null && !(child.isFile && child.name.endsWith(rule.ext) && child.length() > 0)) continue
                    link(File(dest, child.name), child)
                }
            } else {
                link(dest, src)
            }
        }
        if (linked.isNotEmpty()) log("custpack: ${linked.size} link(s) into system/ restored: ${linked.take(14).joinToString()}${if (linked.size > 14) ", ..." else ""}")
        // what the table does not cover (still reachable by absolute /custpack paths, which is how PackageManager finds custpack/app)
        val covered = rules.map { it.src.substringBefore('/') }.toSet() + setOf("app", "build.prop")
        val rest = bases.flatMap { it.list().orEmpty().toList() }.filter { it !in covered }.sorted()
        if (rest.isNotEmpty()) log("custpack: not linked into system/ (no rule): ${rest.joinToString()}")
    }.onFailure { log("custpack: could not restore the links into system/: ${it.message}") }

    /**
     * Alcatel/TCL (JRD) images keep their fonts in the custpack partition and ship system/fonts as a link into it
     * (system/fonts -> /custpack/JRD_custres/fonts), like system/build.prop. A package without that partition's link
     * leaves no system/fonts at all: Skia logs "failed to open </system/fonts/DroidSans.ttf> as a font", finds no
     * default typeface and dereferences null while the zygote preloads classes (SIGSEGV addr 0x4 in libskia, exit 139).
     * Links system/fonts (relative, inside the tree) to the first directory of the tree that holds the system font.
     * A system/fonts that already holds fonts is left alone.
     */
    private fun fontsLink() = runCatching {
        val nofollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
        val fonts = File(root, "system/fonts")
        val path = fonts.toPath()
        fun hasFont(d: File) = listOf("DroidSans.ttf", "Roboto-Regular.ttf").any { File(d, it).isFile }
        if (fonts.isDirectory && hasFont(fonts)) return@runCatching
        val rootPath = root.canonicalPath + File.separator
        val src = listOf("custpack/JRD_custres/fonts", "custpack/fonts", "system/custpack/JRD_custres/fonts",
            "oem/fonts", "system/oem/fonts", "product/fonts", "system/product/fonts")
            .map { File(root, it) }
            .firstOrNull { it.isDirectory && hasFont(it) && runCatching { it.canonicalPath.startsWith(rootPath) }.getOrDefault(false) }
        if (src == null) {
            if (!fonts.isDirectory) log("fonts: system/fonts is missing and no directory with DroidSans.ttf or Roboto-Regular.ttf was found")
            return@runCatching
        }
        // a dangling link or an empty directory is ours to replace; a directory with files in it is not
        if (java.nio.file.Files.isSymbolicLink(path)) java.nio.file.Files.delete(path)
        else if (java.nio.file.Files.exists(path, nofollow)) {
            if (!fonts.isDirectory || (fonts.list()?.isNotEmpty() == true)) return@runCatching
            fonts.delete()
        }
        val rel = File(root, "system").toPath().relativize(src.toPath()).toString()
        java.nio.file.Files.createSymbolicLink(path, java.nio.file.Paths.get(rel))
        log("fonts: system/fonts -> $rel restored (the image had no system/fonts)")
    }.onFailure { log("fonts: could not link system/fonts: ${it.message}") }

    /**
     * `adb shell` and every `sh -c` start /system/bin/sh. qemu stats the host path of the executable, so the link must
     * be relative and resolve inside the tree: a missing sh, a dangling link, or an absolute link (it would resolve
     * against the phone's own /system) ends in "unable to stat file for the executable" and an abort in the guest
     * linker. Relinks it (relative) to the first of mksh/ash/toybox/busybox that really lives inside the tree; a
     * working sh is left alone.
     */
    private fun shellLink() = runCatching {
        val bin = File(root, "system/bin")
        val path = File(bin, "sh").toPath()
        val nofollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
        val rootPath = root.canonicalPath + File.separator
        // canonicalFile resolves absolute links against the phone, so such a target lands outside rootPath and is rejected
        fun inTree(f: File) = runCatching { f.canonicalFile.let { it.isFile && it.path.startsWith(rootPath) } }.getOrDefault(false)
        val isLink = java.nio.file.Files.isSymbolicLink(path)
        if (isLink) {
            val t = java.nio.file.Files.readSymbolicLink(path).toString()
            if (!t.startsWith("/") && inTree(File(bin, "sh"))) return@runCatching
        } else if (java.nio.file.Files.exists(path, nofollow)) {
            // a real file is not ours to replace, unless it is a few bytes of plain text (a flattened link, "mksh")
            val head = runCatching { path.toFile().takeIf { it.length() <= FlattenedLinks.MAX_LEN }?.readBytes() }.getOrNull()
            if (head == null || FlattenedLinks.targetOf(head) == null) return@runCatching
            path.toFile().delete()
        }
        val target = listOf("mksh", "ash", "toybox", "busybox", "../xbin/busybox").firstOrNull { inTree(File(bin, it)) }
        if (target == null) {
            // (pre-1.0 builds have no system/bin/sh by design: the shell is /sbin/sh of the ramdisk)
            if (!LegacyFirmware.isLegacyLayout(paths.root)) log("sh: system/bin/sh is missing and there is no mksh/ash/toybox/busybox to link it to")
            return@runCatching
        }
        if (isLink) java.nio.file.Files.delete(path)
        java.nio.file.Files.createSymbolicLink(path, java.nio.file.Paths.get(target))
        log("sh: system/bin/sh -> $target restored")
    }.onFailure { log("sh: could not repair system/bin/sh: ${it.message}") }

    /**
     * MediaTek bionic (linker, libc) uses `pldw` hints that qemu-user rejects with SIGILL, so every process died in
     * its first memcpy. See [ElfPatch.fixPldHints].
     */
    private fun pldHints() = runCatching {
        var words = 0; var files = 0
        val hit = ArrayList<String>()
        for (dir in listOf("system/bin", "system/xbin", "system/lib", "vendor/lib", "vendor/bin")) {
            File(root, dir).listFiles()?.forEach { f ->
                if (f.isFile && !java.nio.file.Files.isSymbolicLink(f.toPath())) {
                    val n = ElfPatch.fixPldHints(f)
                    if (n > 0) { words += n; files++; hit.add("${f.name}=$n") }
                }
            }
        }
        if (words > 0) log("pld hints: $words word(s) rewritten in $files file(s) (qemu rejects pldw and malformed pld): ${hit.joinToString(", ")}")
    }.onFailure { log("pld hints: failed: ${it.message}") }

    /**
     * MediaTek DRVB: кодеки, DRM, камера и даже debuggerd сверяют «платформу» через демон drvbd, а тот
     * читает efuse через /dev/devmap. На эмуляторе проверка проваливается, каждый клиент 10 с ждёт демон,
     * а модуль DRM затем нарочно прыгает на 0xddeeaadd (drmserver падает, MediaPlayer зависает намертво).
     * Проверка отвечает на вызов подписанным ответом, который считает сама библиотека, — поэтому достаточно,
     * чтобы её внутренние проверки вернули «успех»: ответ получится честный.
     */
    /** Names of the platform-check entry points across libmtk_drvb.so versions (older ones: mtk_drvb_do_check / sec_drv_base_check). */
    internal fun drvbCheckName(n: String): Boolean =
        n in setOf("mtk_drvb_basechk", "platform_init", "platform_advchk", "drvb_ext_input") ||
            n.startsWith("mtk_drvb_") && (n.contains("check") || n.contains("chk")) ||
            n.startsWith("sec_drv_base_check") || n.startsWith("drvb_") && (n.contains("check") || n.contains("chk"))

    private fun vendorChecks() = runCatching {
        val drvb = File(root, "system/lib/libmtk_drvb.so")
        if (drvb.isFile) {
            val n = ElfPatch.returnZeroMatching(drvb, includeSymtab = true) { drvbCheckName(it) }
            if (n > 0) log("MediaTek DRVB: platform check disabled ($n func.)")
            else log("MediaTek DRVB: no check function found in libmtk_drvb.so (nothing patched)")
        }
        // Added 2026-12-05 (BLU Life One, MT6589, Android 4.2): the check's *client* side is also linked into the 3D libraries
        // (liba3m.so / libja3m.so carry a static libdrvb.a). When the platform check fails, drvb_crash_heap() jumps to 0xddeeaadd
        // on purpose; the lock screen (system_server) runs A3M, so system_server died with SIGSEGV ~10 s after the keyguard
        // appeared, zygote followed (exit 137) and the guest rebooted in a loop. Logcat: "[libdrvb.so]sec_drv_base_check: platform is
        // invalid (not MTK)" then "[libdrvb.a]drvb_crash_heap". Make the crash routine a no-op wherever the symbol is visible.
        var crashFns = 0
        for (dir in listOf("system/lib", "vendor/lib")) {
            File(root, dir).listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".so") && !java.nio.file.Files.isSymbolicLink(f.toPath()) && f.name != "libmtk_drvb.so") {
                    crashFns += ElfPatch.returnZeroMatching(f, includeSymtab = true) { it.startsWith("drvb_crash") }
                }
            }
        }
        if (crashFns > 0) log("MediaTek DRVB: crash routine disabled ($crashFns func.)")
    }.onFailure { log("MediaTek DRVB: failed: ${it.message}") }

    /**
     * 5.0+/7.x: the guest runs under qemu-user, so libselinux sees the HOST's selinuxfs
     * (/proc/filesystems, /sys/fs/selinux) and is_selinux_enabled() answers 1. servicemanager (and
     * installd, keystore, system_server…) then demands a service_contexts handle and a security context
     * of its own, finds neither, and abort()s (exit 134) before binderd ever gets a context manager.
     * The guest has no policy of its own to load, so report "SELinux disabled" from libselinux:
     * every AOSP caller guards its checks with is_selinux_enabled() > 0 and falls back to plain DAC.
     */
    /**
     * Google TV (Marvell Berlin, e.g. Hisense GX1200V): av_settings and client_auth_service call MV_OSAL_Init(), which
     * starts the OSAL worker tasks and raises their priority with os_set_task_prio() -> pthread_setschedparam()
     * (SCHED_RR/FIFO). The guest is an unprivileged process under qemu-user, so the host refuses it (EPERM) and the
     * caller does MV_ASSERT(ret == 0); t_Assert() then deliberately writes to address 0 (SIGSEGV inside libOSAL.so,
     * av_settings exit 139) and the logs show "MV_OSAL_Init() failed (80004005)". "media.avsettings" is never
     * registered, SurfaceFlinger waits for it forever and the boot never gets past the splash.
     * Real-time priorities mean nothing here, so os_set_task_prio() just reports success.
     */
    private val HDMIRX_NOOPS = setOf(
        "GetBoardVersion", "kg2h_gpio_exit", "kg2h_gpio_set", "kg2h_gpio_enable_irq", "kg2h_gpio_disable_irq",
    )

    /**
     * Entry points of the Avc275x HDMI receiver driver (libkg2h.so): they bring the chip up over i2c/gpio and wait for
     * it to report ready, which it never does here. Skipped (report success) by [hdmiRxGuard].
     */
    private val HDMIRX_INIT = setOf("KG2H_InitDevice", "AvcInitKG2h", "AvcInitHdmiRx", "Avc275xI2CInit")

    private fun berlinOsalGuard() = runCatching {
        if (!GuestPreload.isGlibcFirmware(root)) return@runCatching
        // The Marvell kernel drivers (/dev/galois_cc, /dev/galois_pe_agent, /dev/mvpm) do not exist here:
        //  - MV_CC_DSS_Init() opens /dev/galois_cc and fails, so MV_OSAL_Init() returns E_FAIL (80004005);
        //  - MV_PE_Init() opens /dev/galois_pe_agent and fails, the hotplug handler then cleans up with
        //    MV_PE_Remove(NULL), whose MV_ASSERT(handle != NULL) crashes av_settings (SIGSEGV in t_Assert).
        //  - MV_CC_UDP_Init() -> MV_CC_UDP_Open() opens a private netlink socket (AF_NETLINK, SOCK_RAW, protocol 29)
        //    towards the Galois kernel module; the host refuses it, so MV_OSAL_Init() still fails after SHM init.
        // The OSAL/PE calls that need the drivers are reduced to "success" so av_settings can reach
        // "media.avsettings"; the rest of the Berlin A/V path is not available in the guest anyway.
        val targets = mapOf(
            "libOSAL.so" to setOf("os_set_task_prio", "MV_CC_DSS_Init", "MV_CC_UDP_Init"),
            // every PE (Marvell "player engine") entry point that the hotplug handler of av_settings calls: there is no
            // /dev/galois_pe_agent, so each one just reports success (output buffers stay as the caller left them)
            "libPEAgent.so" to setOf(
                "MV_PE_Init", "MV_PE_Remove", "MV_PE_RegisterEventCallBack", "MV_PE_ClearScreen",
                "MV_PE_VOutSetEnable", "MV_PE_VOutSetInput", "MV_PE_VOutHDMIGetSinkCaps", "MV_PE_VOutGetCPCBResolution",
                "MV_PE_VOutHDMISetVideoFormat", "MV_PE_VOutHDMISetAudioFormat", "MV_PE_VOutSetCPCBResolutionBDEx",
                "MV_PE_VOutHDMISet3DVideoFormat", "MV_PE_VOutHDMILoadHDCPKeys", "MV_PE_VOutHDMISetHDCP",
                "MV_PE_VideoSet3DConvertMode", "MV_PE_VideoSetSSType",
                "MV_PE_AOutGetDigitalOutCaps", "MV_PE_AOutSetVolume", "MV_PE_AOutSetMute", "MV_PE_AOutGetHDMIFormat",
                "MV_PE_AOutSetHDMIFormat", "MV_PE_AOutGetSpdifFormat", "MV_PE_AOutSetSpdifFormat",
            ),
        )
        for ((name, funcs) in targets) for (dir in listOf("system/vendor/lib", "system/lib")) {
            val rel = "$dir/$name"
            val lib = File(root, rel)
            if (!lib.isFile) continue
            val keep = File(root, "system/.aemu-parked/" + rel.replace("/", "#"))
            backupOnce(lib, keep)
            val n = ElfPatch.returnZero(lib, funcs)
            if (n > 0) log("Berlin: $name patched ($n func.: ${funcs.joinToString()})")
        }
        // mediaserver crash loop (exit 139, 12 restarts, media.audio_policy never published): libkg2h's HDMI RX init
        // fails (no /dev/twsi0, no /dev/gpio -> "ROM code status" never passes), the error path calls
        // libHdmiRx GetBoardVersion(), which does fopen("/proc/galois_pe/detail") + fread(buf, 1, 0x400, fp) without
        // checking fp. The proc file belongs to the Galois kernel module, so fp == NULL and libc faults on the stream
        // lock (qemu: PC in libc, r3 = 0, LR = libHdmiRx +0x5d88). The board version is only informational: report 0.
        // GetBoardVersion is a static function: it exists in .symtab only, not in .dynsym.
        // Second crash of the same family: kg2h_gpio_init() fails (no /dev/gpio), then KG2H_InitDevice() -> kg2h_gpio_set()
        // -> ioctl on a dead fd fails -> kg2h_gpio_exit() does fclose(NULL) (qemu: PC in libc, r0 = 0, LR = libHdmiRx
        // +0x3324). The whole GPIO line is a no-op here: set/exit/enable_irq/disable_irq just report success.
        // (kg2h_gpio_poll is left alone: its only caller, kg2h_int_process_task, runs only after a successful gpio init.)
        for (dir in listOf("system/vendor/lib", "system/lib")) {
            val rel = "$dir/libHdmiRx.so"
            val lib = File(root, rel)
            if (!lib.isFile) continue
            val keep = File(root, "system/.aemu-parked/" + rel.replace("/", "#"))
            backupOnce(lib, keep)
            val n = ElfPatch.returnZero(lib, HDMIRX_NOOPS, includeSymtab = true)
            if (n > 0) log("Berlin: $rel patched ($n func.: ${HDMIRX_NOOPS.joinToString()})")
        }
        // AlarmManagerService (system_server) sets the kernel time zone with settimeofday(&tv, &tz) right after
        // /dev/alarm fails to open. The host's seccomp filter does not allow that syscall for an app process and kills
        // the whole guest process with SIGSYS (zygote: "terminated by signal (31)", strace: settimeofday(...,{-180,0})
        // followed by SIGCHLD si_status=31), so system_server dies at "SystemServer: Alarm Manager" on every boot.
        // The guest can never change the host clock anyway: make glibc's settimeofday() report success.
        // Modified for AEmulator Plus, 2026-10-27: not only Berlin's libc-2.12.2.so (ARM) but whatever glibc the tree has, e.g. the
        // Logitech Revue's x86 libc-2.7.so (its libandroid_servers.so calls settimeofday the same way).
        val glibcs = File(root, "lib").listFiles().orEmpty()
            .filter { it.isFile && Regex("libc-\\d+(\\.\\d+)*\\.so").matches(it.name) }.map { "lib/" + it.name }.sorted()
        for (rel in glibcs) {
            val libc = File(root, rel)
            if (!libc.isFile) continue
            val keep = File(root, "system/.aemu-parked/" + rel.replace("/", "#"))
            backupOnce(libc, keep)
            val n = ElfPatch.returnZeroAnyArch(libc, setOf("settimeofday", "__settimeofday"))
            if (n > 0) log("Berlin: glibc settimeofday() no longer reaches the host ($n func.)")
        }
        // berlin_avservice (init.rc class early_start) is the one that finishes the A/V engine start-up and then creates
        // this marker; HotplugHandler::Init() in av_settings polls access("/tmp/.PE_AV_Init.done") before it goes on,
        // so without the marker av_settings stays alive but never registers "media.avsettings".
        // /tmp is a symlink to /var/tmp in this image (init.rc mounts a tmpfs on /var at boot and makes /var/tmp):
        // follow the link inside the guest tree, never on the host, and create the directory behind it
        // Berlin only: the marker belongs to Marvell's berlin_avservice, other glibc firmware (Revue) has no use for it
        if (!File(root, "system/lib/libPEAgent.so").exists() && !File(root, "system/vendor/lib/libPEAgent.so").exists()) return@runCatching
        var rel = "tmp"
        for (i in 0 until 8) {
            val f = File(root, rel)
            if (!isLink(f)) break
            val t = Os.readlink(f.absolutePath)
            rel = if (t.startsWith("/")) t.trimStart('/') else File(rel).parent.let { if (it == null) t else "$it/$t" }
        }
        val tmp = File(root, rel).apply { mkdirs() }
        val marker = File(tmp, ".PE_AV_Init.done")
        if (!marker.exists() && marker.createNewFile()) log("Berlin: /tmp/.PE_AV_Init.done created (in /$rel)")
    }.onFailure { log("Berlin: vendor lib patch failed: ${it.message}") }

    /**
     * Added for AEmulator Plus, 2026-10-27. Google TV 1.x (Logitech Revue, Intel CE4100, x86 glibc userland).
     * SurfaceFlinger, libui, libandroid_runtime and av_settings talk to Intel's display/media stack directly:
     *  - libgdl/libgma: "/dev/gdl/0" does not exist, so _gdl_init() fails (err 9), av_settings exits with code 1 and never
     *    registers "media.avsettings" (SurfaceFlinger then waits for it forever: "Waiting for sevice media.avsettings");
     *  - libismd_core/libismd_audio/libclock_control: the same av_settings then probes PCI / /dev/mem / /dev/smdmsg and exits;
     *  - libEGL/libGLES_CM are PowerVR SGX (needs /dev/pvrsrvkm): eglInitialize fails and SurfaceFlinger finds 0 EGLConfigs.
     *  - SurfaceFlinger passes the ISMD UI plane id (7) to eglCreateWindowSurface() as the native window. The software EGL reads
     *    that argument as an ANDROID_NATIVE_WINDOW object (cmp [window],'dnw_'), so system_server died with signal 11 right after
     *    "SurfaceFlinger using 7 for ISMD UIPlane" (Modified 2026-11-17). The libgdl stand-in now also defines eglCreateWindowSurface:
     *    it sits ahead of libEGL in the global scope, turns a small integer window into one FramebufferNativeWindow (gralloc, fb0)
     *    in the process that has SurfaceFlinger loaded and forwards to the real function.
     * The first group is replaced by stand-ins that report success (native/revue-shims), and libEGL/libGLES_CM by the firmware's
     * own software renderer (system/lib/egl/libGLES_android.so also exports the egl* entry points; libGLES_CM.so becomes a small
     * stand-in for the 28 GLES functions that renderer lacks and libandroid_runtime references). The originals are kept in
     * system/.aemu-parked. Checked natively against the Revue's own binaries: with the stand-ins av_settings stays alive,
     * and eglInitialize reports EGL 1.2 with 8 configs where the PowerVR library reports none.
     */
    private fun intelCeShims() = runCatching {
        if (img.arch != GuestArch.X86 || !GuestPreload.isGlibcFirmware(root)) return@runCatching
        if (!File(root, "lib/libgdl.so").exists()) return@runCatching
        var n = 0
        for (name in listOf("libgdl.so", "libgma.so", "libismd_core.so", "libismd_audio.so", "libclock_control.so", "libGLES_CM.so")) {
            val asset = "engines/glibc-x86/$name"
            if (!EngineAssets.exists(ctx, asset)) continue
            val dst = File(root, "lib/$name")
            if (dst.isFile && !isLink(dst)) {
                backupOnce(dst, File(root, "system/.aemu-parked/lib#$name"))
                // compare the bytes, not only the size: a corrected stand-in often keeps the old one's size (the libgdl
                // fix that makes gdl_get_port_tvmode_by_index end its list did), and an image that already carries the
                // old build would otherwise keep it, so av_settings loops over garbage TV modes forever and never
                // registers "media.avsettings"
                if (dst.length() == EngineAssets.size(ctx, asset) &&
                    runCatching { dst.readBytes().contentEquals(EngineAssets.open(ctx, asset).use { it.readBytes() }) }.getOrDefault(false)) continue
            }
            dst.delete()
            EngineAssets.open(ctx, asset).use { src -> dst.outputStream().use { src.copyTo(it) } }
            dst.setReadable(true, false); dst.setExecutable(true, false)
            n++
        }
        val agl = File(root, "system/lib/egl/libGLES_android.so")
        if (agl.isFile) {
            val egl = File(root, "lib/libEGL.so")
            if (egl.isFile && !isLink(egl)) backupOnce(egl, File(root, "system/.aemu-parked/lib#libEGL.so"))
            if (isLink(egl) || !egl.isFile || egl.length() != agl.length()) {
                egl.delete(); agl.copyTo(egl)
                egl.setReadable(true, false); egl.setExecutable(true, false)
                n++
            }
            // Modified 2026-11-17: libopengl_bridge.so (SurfaceFlinger's GLES front end) exports the same OES entry points and sits ahead
            // of this renderer in the global scope, so the renderer's eglGetProcAddress table pointed at the bridge's own wrappers and
            // the first glDrawTexiOES recursed until system_server's stack was gone (see LocalExtensionBinding). Both copies are done
            // every start: an image prepared by an earlier build already carries an unpatched lib/libEGL.so of the same size.
            for (f in listOf(agl, egl)) if (LocalExtensionBinding.apply(f)) {
                f.setReadable(true, false); f.setExecutable(true, false)
                log("Intel CE (Google TV x86): ${f.name} extension entry points bound to the renderer's own functions")
                n++
            }
        }
        if (n > 0) log("Intel CE (Google TV x86): $n display/media library stand-in(s) installed")
        glibcGralloc()
        gtvMediaApiGuard()
    }.onFailure { log("Intel CE (Google TV x86): stand-ins failed: ${it.message}") }

    /**
     * Added for AEmulator Plus, 2026-11-17. The Eclair AOSP gralloc of engines/kk-x86 cannot be loaded by a glibc firmware as it
     * is (DT_NEEDED libc.so / libstdc++.so / libm.so / libdl.so, bionic's __errno / gettid / atexit / __page_size, operator new / delete,
     * bionic's 4-byte mutexes). engines/glibc-x86/gralloc.default.so is
     * the same file with those names redirected, by tools/patch_gralloc_glibc.py, to engines/glibc-x86/aegr.so
     * (native/revue-shims/aegr_shim.c). The two go in together or not at all.
     *  - aegr.so lands in /lib, next to the other stand-ins: glibc's loader finds the DT_NEEDED name there, together with the
     *    firmware's own libcutils.so / liblog.so that the module still needs.
     *  - the gralloc replaces every gralloc.*.so module the firmware has in system/lib/hw and vendor/lib/hw (libhardware tries
     *    ro.hardware.<id>, ro.hardware, ro.product.board ... and only then "default", so a chip-named module would shadow ours),
     *    and is installed as gralloc.default.so when there is none. The firmware's files are kept in system/.aemu-parked
     *    (system#lib#hw#gralloc.<name>.so.glibc); a stand-in already in place is left alone (same bytes), so every boot gives the
     *    same tree.
     */
    private fun glibcGralloc() = runCatching {
        val gAsset = "engines/glibc-x86/gralloc.default.so"
        val aAsset = "engines/glibc-x86/aegr.so"
        // the module without aegr.so would not load at all (its DT_NEEDED is aegr.so), and aegr.so alone does nothing
        if (!EngineAssets.exists(ctx, gAsset) || !EngineAssets.exists(ctx, aAsset)) return@runCatching
        fun same(asset: String, f: File) = f.isFile && !isLink(f) && f.length() == EngineAssets.size(ctx, asset) &&
            runCatching { f.readBytes().contentEquals(EngineAssets.open(ctx, asset).use { it.readBytes() }) }.getOrDefault(false)
        fun put(asset: String, dst: File): Boolean {
            if (same(asset, dst)) return false
            dst.parentFile?.mkdirs()
            dst.delete()   // a link is removed, not followed
            EngineAssets.open(ctx, asset).use { src -> dst.outputStream().use { src.copyTo(it) } }
            dst.setReadable(true, false); dst.setExecutable(true, false)
            return true
        }
        val gralloc = Regex("gralloc\\..+\\.so")
        val found = listOf("system/lib/hw", "vendor/lib/hw").flatMap { d ->
            File(root, d).listFiles().orEmpty().filter { gralloc.matches(it.name) && (it.isFile || isLink(it)) }.map { "$d/${it.name}" }
        }.sorted()
        var n = if (put(aAsset, File(root, "lib/aegr.so"))) 1 else 0
        for (rel in found.ifEmpty { listOf("system/lib/hw/gralloc.default.so") }) {
            val dst = File(root, rel)
            if (dst.isFile && !isLink(dst) && !same(gAsset, dst))
                backupOnce(dst, File(root, "system/.aemu-parked/" + rel.replace("/", "#") + ".glibc"))
            if (put(gAsset, dst)) n++
        }
        if (n > 0) log("Intel CE (Google TV x86): AOSP gralloc (glibc build, aegr.so) installed as ${found.ifEmpty { listOf("system/lib/hw/gralloc.default.so") }.joinToString()}")
    }.onFailure { log("Intel CE (Google TV x86): gralloc stand-in failed: ${it.message}") }

    /**
     * Added for AEmulator Plus, 2026-10-27. mediaserver (Google TV 1.x) starts android.media.gtv.IsmdResourceManager and the
     * AV API service only when InitializeGTVMediaLibraries() (libgtv_mediaapi.so) returns true. It ends with
     * GLCompositor::StaticInit(), which wants an OpenGL ES 2 shader config; the software renderer that replaces the PowerVR
     * libEGL has none ("eglChooseConfig failed to find shader config"), so it returns false, mediaserver skips both services
     * and system_server (and the first app) waits for IsmdResourceManager for ever. Only video playback through the
     * compositor needs it, so the result is ignored: "mov edx,1; test al,al; jne ok" -> "mov edx,1; test al,al; jmp ok".
     * The patch is made once; the original is kept in system/.aemu-parked.
     */
    private fun gtvMediaApiGuard() = runCatching {
        val lib = File(root, "system/lib/libgtv_mediaapi.so")
        if (!lib.isFile || isLink(lib)) return@runCatching
        val d = lib.readBytes()
        // call GLCompositor::StaticInit; mov edx,1; test al,al; jne +0xcd   (the "ba 01 00 00 00 84 c0" is followed by 75 cd)
        val pat = byteArrayOf(0xba.toByte(), 1, 0, 0, 0, 0x84.toByte(), 0xc0.toByte(), 0x75, 0xcd.toByte())
        val at = indexOf(d, pat)
        if (at < 0) {
            val done = byteArrayOf(0xba.toByte(), 1, 0, 0, 0, 0x84.toByte(), 0xc0.toByte(), 0xeb.toByte(), 0xcd.toByte())
            if (indexOf(d, done) < 0) log("libgtv_mediaapi: InitializeGTVMediaLibraries not found (other firmware), left as is")
            return@runCatching
        }
        if (indexOf(d, pat, at + 1) >= 0) { log("libgtv_mediaapi: InitializeGTVMediaLibraries pattern is not unique, left as is"); return@runCatching }
        backupOnce(lib, File(root, "system/.aemu-parked/system#lib#libgtv_mediaapi.so"))
        d[at + 7] = 0xeb.toByte()
        lib.writeBytes(d)
        log("libgtv_mediaapi: a failing GLCompositor init no longer stops the Ismd resource manager from starting")
    }.onFailure { log("libgtv_mediaapi: patch failed: ${it.message}") }

    /**
     * Google TV 3.2 (Marvell Berlin, Netgear GTV100) with a bionic userland: mediaserver prints "HDMI RX INIT" and then
     * spins forever in the Avc275x HDMI receiver driver ("master_id = 0,,twsi_fp[master_id] = (null)",
     * "Avc275x_i2csend -- write FAIL!!" / "Avc275x_i2crecv -- i2c read FAIL!!", ~700 MB of it in 15 seconds). The chip sits on
     * /dev/twsi0 and /dev/gpio, which do not exist here, so the receiver never answers, MediaPlayerService and
     * AudioPolicyService are never created, "media.audio_policy" is never registered and every client sits in
     * "ServiceManager: Waiting for service media.audio_policy...". berlinOsalGuard() only runs for the glibc build, so
     * this one was never touched. The receiver is not needed in the guest: its i2c transfers and GPIO calls report
     * success at once, so the init finishes instead of retrying. Libraries (and mediaserver itself, in case the driver is
     * linked statically) that mention the driver are patched once per image; the originals are kept in .aemu-parked.
     * The functions found are logged, so a build whose driver is stripped shows up in aemu.log instead of silently hanging.
     */
    private fun hdmiRxGuard() = runCatching {
        val stamp = File(root, ".aemu-hdmirx")
        // v2: the i2c stand-ins alone only silenced the retry loop (nothing printed, mediaserver still never got past
        // the receiver init), so the driver's init entry points are skipped as well; v1 images are redone
        if (stamp.isFile && runCatching { stamp.readText().trim() }.getOrNull() == "2") return@runCatching
        val markers = listOf("Avc275x", "kg2h_gpio", "twsi_fp").map { it.toByteArray(Charsets.ISO_8859_1) }
        fun mentions(d: ByteArray) = markers.any { m -> indexOf(d, m) >= 0 }
        val wanted = { n: String -> n in HDMIRX_NOOPS || n in HDMIRX_INIT || n.startsWith("Avc275x_i2c") }
        val candidates = ArrayList<File>()
        for (dir in listOf("system/lib", "system/vendor/lib", "vendor/lib", "lib"))
            File(root, dir).listFiles()?.filterTo(candidates) { it.isFile && !isLink(it) && it.name.endsWith(".so") }
        for (n in listOf("mediaserver", "av_settings")) File(root, "system/bin/$n").takeIf { it.isFile && !isLink(it) }?.let { candidates += it }
        var patched = 0
        var seen = 0
        for (lib in candidates) {
            if (lib.length() < 4096 || lib.length() > 30L shl 20) continue
            val d = runCatching { lib.readBytes() }.getOrNull() ?: continue
            if (d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte() || !mentions(d)) continue
            seen++
            val rel = lib.relativeTo(root).path
            val found = ElfPatch.symbolsMatching(d, true, wanted)?.keys.orEmpty()
            if (found.isEmpty()) {
                val like = ElfPatch.symbolsMatching(d, true) { Regex("(?i)avc275x|kg2h|hdmi_?rx").containsMatchIn(it) }?.keys.orEmpty()
                log("HDMI RX: $rel mentions the receiver driver but exports none of its i2c/gpio functions" +
                    if (like.isEmpty()) " (stripped)" else "; candidates: ${like.take(80).joinToString()}")
                continue
            }
            val keep = File(root, "system/.aemu-parked/" + rel.replace("/", "#"))
            backupOnce(lib, keep)
            val n = ElfPatch.returnZeroMatching(lib, true, wanted)
            patched += n
            log("HDMI RX: $rel patched ($n of ${found.size} func.: ${found.joinToString()})")
        }
        if (seen > 0 && patched == 0) log("HDMI RX: driver functions already patched or not found in $seen file(s)")
        stamp.writeText("2\n")
    }.onFailure { log("HDMI RX: guard failed: ${it.message}") }

    /** true for the engine's own x86_64 HWC2 module left in the tree by an earlier start (same size as the asset), so that it is not taken for the firmware's */
    private fun isEngineX86Hwc(f: File): Boolean = f.name == "hwcomposer.default.so" &&
        (runCatching { x86Asset("vendor#lib64#hw#hwcomposer.default.so").let { a -> f.length() == eaSize(a) && sameContent(a, f) } }.getOrDefault(false) ||
            isSupersededX86Engine("vendor#lib64#hw#hwcomposer.default.so", f))

    /** a hwcomposer HAL of the firmware itself (SurfaceFlinger takes the hwc path, not the framebuffer one, when it loads) */
    private fun hasHwcModule(): Boolean = listOf("system/lib/hw", "vendor/lib/hw").any { dir ->
        File(root, dir).listFiles()?.any { it.name.startsWith("hwcomposer.") && it.name.endsWith(".so") } == true
    }

    /**
     * AArch64 firmware (Android 10+): a library that asks for BTI but has a function that starts with a plain instruction
     * (a stub, or one this tree's patches overwrote) kills the process with SIGILL at the first PLT call into it
     * (surfaceflinger died at libsurfaceflinger.so +0x133fa8, "mov x0, #-1 ; ret"). BTI is dropped from such libraries;
     * libsurfaceflinger.so itself is cleared unconditionally.
     */
    private fun btiGuard() = runCatching {
        if (img.api < 29) return@runCatching          // no BTI in user space before Android 10
        var n = 0
        val dirs = listOf("system/lib64", "vendor/lib64", "system/vendor/lib64", "system/system_ext/lib64",
            "system_ext/lib64", "product/lib64", "system/product/lib64")
        for (d in dirs) {
            val dir = File(root, d)
            val files = (dir.listFiles().orEmpty().toList() + File(dir, "hw").listFiles().orEmpty().toList())
                .filter { it.isFile && it.name.endsWith(".so") }
            for (f in files) {
                val force = f.name == "libsurfaceflinger.so"
                val r = runCatching {
                    if (ElfPatch.dropBtiIfBroken(f, force, dryRun = true) == 0) return@runCatching 0
                    // the stock bytes are parked first, where a later delta OTA looks for them (DeltaOta.stockBytes)
                    backupOnce(f, File(root, "system/.aemu-parked/" + f.relativeTo(root).path.replace('/', '#')))
                    ElfPatch.dropBtiIfBroken(f, force)
                }.getOrDefault(0)
                if (r > 0) { n++; log("BTI: ${f.relativeTo(root).path}: landing-pad check dropped (stub without a landing pad)") }
            }
        }
        if (n > 0) log("BTI: $n librar${if (n == 1) "y" else "ies"} patched")
    }.onFailure { log("BTI: guard failed: ${it.message}") }

    /**
     * KitKat (Tegra) SurfaceFlinger dereferences the NULL HAL device (hwcomposer is parked) right after
     * "Screen acquired" and dies with SIGSEGV at +0x1e77e (see [ElfPatch.skipNullDeviceHook]).
     */
    /** The shim's pool file for /dev/gememalloc must exist in the tree (qemu redirects only existing paths); see [BroadcomGpu.ensurePoolFile]. */
    private var gememallocPoolChecked = false
    private fun ensureGememallocPool() {
        if (gememallocPoolChecked) return
        gememallocPoolChecked = true
        if (BroadcomGpu.ensurePoolFile(root)) log("gememalloc: pool file dev/${BroadcomGpu.POOL_FILE} is in the tree")
        else log("gememalloc: could not create dev/${BroadcomGpu.POOL_FILE}; the firmware gralloc will fail to open /dev/gememalloc")
    }

    private fun surfaceFlingerGuard() = runCatching {
        val lib = File(root, "system/lib/libsurfaceflinger.so")
        if (lib.isFile) {
            val keep = File(root, "system/.aemu-parked/system#lib#libsurfaceflinger.so")
            backupOnce(lib, keep)
            if (ElfPatch.skipNullDeviceHook(lib) > 0) log("libsurfaceflinger: the missing HAL device hook is skipped")
            // The vsync of 4.2+ without a composer is not patched into SurfaceFlinger any more: it gets a composer (below).
            // A tree that carries the old byte patch is put back the way the firmware had it.
            if (ElfPatch.revertHwcEventControlPatch(lib, keep) > 0) log("libsurfaceflinger: old vsync byte patch removed (the stand-in hwcomposer is used instead)")
            // Broadcom V3D firmware: /dev/v3d is emulated (native/bcmgpu); take out what older builds patched into the firmware
            if (BroadcomGpu.hasV3dComposer(lib)) {
                ensureGememallocPool()
                if (img.settings.gpu) log("GPU: this firmware composes through V3D into fb0, so the GPU bridge is not used (software path)")
                if (BroadcomGpu.undoLegacyComposerPatch(lib, keep) > 0) log("libsurfaceflinger: old software-composer patch removed (V3D is emulated now)")
                File(root, "system/lib/libui.so").takeIf { it.isFile }?.let { ui ->
                    if (BroadcomGpu.undoLegacyLibuiPatch(ui, File(root, "system/.aemu-parked/system#lib#libui.so")) > 0)
                        log("libui: old framebuffer-layout patch removed (the firmware gralloc is used again)")
                }
            }
            // Eclair/Froyo: a never-drawn layer (the Launcher's all-apps RenderScript SurfaceView) is cleared to opaque black over the whole home screen
            if (img.api <= 8 && ElfPatch.skipUndrawnLayerClear(lib) > 0) log("libsurfaceflinger: a layer that was never drawn is no longer cleared to black")
        }
    }.onFailure { log("libsurfaceflinger: patch failed: ${it.message}") }

    /**
     * Added for AEmulator Plus, 2026-11-12. 4.2 - 4.4 firmware on the 32-bit engine has only the framebuffer HAL: sanitize() sets
     * every hwcomposer module of the firmware aside, as they drive hardware that is not there. SurfaceFlinger's HWComposer
     * then falls back to its own software VSyncThread, which never delivers a tick (on 4.2 eventControl() returns at "is this
     * display allocated?", the built-in displays being marked only on the hwc path), so every frame waits out
     * "Timed out waiting for hw vsync; faking it". The engine's own composer (native/hwc1fb) is a minimal HWC 1.1: GLES does
     * all the drawing and it supplies the vsync, so SurfaceFlinger takes the path every real device takes, with its code
     * unpatched. Only for a firmware that has no composer module left; one that has is not touched. It goes into every such
 * image whose SurfaceFlinger speaks its composer ABI (see [HwcAbi]: read from libsurfaceflinger.so, not from a list of
     * firmware); if surfaceflinger still crashes with it, GuestVm takes it out again and restarts (see [HwcFallback]).
     */
    private fun framebufferComposer() = runCatching {
        if (engine != Engine.KK || img.arch != GuestArch.ARM || img.api !in 17..19) return@runCatching
        if (!File(root, "system/lib/libsurfaceflinger.so").isFile) return@runCatching
        val dst = File(root, "system/lib/hw/hwcomposer.default.so")
        // ours, from this or an earlier build: the module carries its own name string
        val ours = HwcFallback.isStandIn(dst)
        // a SurfaceFlinger of this image crashed with the stand-in before (HwcFallback): it stays out, the image runs on the fb HAL
        if (HwcFallback.disabled(paths)) {
            if (HwcFallback.remove(root)) log("hwcomposer: stand-in composer removed (surfaceflinger crashed with it on this image; file \"hwc-standin-off\" in the image directory)")
            return@runCatching
        }
        // escape hatch for bisecting: an empty file named "nohwc" in the image's directory leaves SurfaceFlinger on the fb HAL alone
        if (File(paths.dir, "nohwc").isFile) {
            if (ours && dst.delete()) log("hwcomposer: stand-in composer removed (file \"nohwc\" in the image directory)")
            return@runCatching
        }
        // Windows 10 Mobile (Astoria) runs on its own hwcomposer.hyperv.so (see hypervComposerKept): no stand-in, and one an earlier build left is taken out
        if (hypervComposerKept()) {
            if (ours && dst.delete()) log("hwcomposer: stand-in composer removed (the firmware's own hwcomposer.hyperv.so is used)")
            return@runCatching
        }
        if (hasHwcModule() && !ours) return@runCatching              // the firmware keeps a composer of its own: not touched
        // Does this firmware's SurfaceFlinger speak the stand-in's composer ABI at all? Read from its own libsurfaceflinger.so
        // (HwcAbi): a vendor-extended one (MediaTek's hwc_layer_1_t is 224 bytes, AOSP's and the stand-in's 96) is left on the
        // framebuffer HAL instead of being given a composer it draws garbage through. Decided at every start, nothing is remembered.
        val abi = HwcAbi.standInFits(root)
        if (!abi.fits) {
            log("hwcomposer: stand-in composer not used: ${abi.why}" + if (ours && HwcFallback.remove(root)) " (removed from the tree)" else "")
            return@runCatching
        }
        if (assetSize(HWC_FB) <= 0) { log("hwcomposer: no stand-in composer in this build; SurfaceFlinger will fake its vsync"); return@runCatching }
        if (ours && sameContent(HWC_FB, dst)) return@runCatching
        dst.parentFile?.mkdirs()
        dst.delete()
        installAsset(HWC_FB, dst)
        log("hwcomposer: stand-in composer installed (HWC 1.1, GLES composition, vsync at fb0's refresh rate; ${abi.why})")
    }.onFailure { log("hwcomposer: stand-in composer failed: ${it.message}") }

    /**
     * Cupcake..Froyo (API <= 8): libpixelflinger generates its scanline code into malloc()ed heap and runs it after
     * cacheflush(); qemu-user refuses to execute the non-PROT_EXEC page, so the first menu / window animation killed
     * SurfaceFlinger (SIGSEGV with PC in an rw-p mapping) and, with it, system_server and zygote. libaemushim's
     * cacheflush() fixes that, but the linker of those releases has no LD_PRELOAD (added in 2.3), so the shim is never
     * loaded there. Make the libc cacheflush() do the mprotect itself (see [ElfPatch.execCacheflush]).
     */
    private fun executableCodeCache() = runCatching {
        if (img.api > 8) return@runCatching
        val lib = File(root, "system/lib/libc.so")
        if (!lib.isFile) return@runCatching
        val keep = File(root, "system/.aemu-parked/system#lib#libc.so")
        backupOnce(lib, keep)
        if (ElfPatch.execCacheflush(lib) > 0) log("libc: cacheflush() makes generated code executable (no LD_PRELOAD before 2.3)")
    }.onFailure { log("libc: cacheflush patch failed: ${it.message}") }

    /**
     * Added for AEmulator Plus (2026-11-20). Android 2.1 and older (API <= 7) binder (libbinder.so, or libutils.so before the split: Android 1.5/1.6) promotes a weak reference to a remote object with
     * BC_ATTEMPT_ACQUIRE and waits for BR_ACQUIRE_RESULT; the stand's binder emulation does not know the command, drops it
     * (\"command buffer not parsed to the end ... 0x4008630a\" in run/binder-warn.log) and the thread waits for ever. On the
     * Samsung GT-I7500 (Android 1.5) that thread is AudioFlinger's, AudioService.<init>'s setRouting waits behind it and
     * boot stops in system_server. A device driver refuses the command, so the promotion fails at once there: see
     * [ElfPatch.attemptAcquireFails]. ARM guests of the KK engine, API 7 (Android 2.1) and lower only; the original library is kept in system/.aemu-parked.
     */
    private fun binderAttemptAcquire() = runCatching {
        if (engine != Engine.KK || img.arch != GuestArch.ARM || img.api > 7) return@runCatching
        // Android 1.5/1.6 has no libbinder.so: IPCThreadState, BpBinder and the rest of binder live inside libutils.so (the
        // split came later). The Samsung GT-I7500 (API 3) is such a tree, so look in libutils.so as well.
        var changed = 0
        var looked = 0
        for (name in listOf("libbinder.so", "libutils.so")) {
            val lib = File(root, "system/lib/$name")
            if (!lib.isFile || isLink(lib)) continue
            looked++
            val keep = File(root, "system/.aemu-parked/system#lib#$name")
            // the stock file is kept only when it is going to change (a firmware without the call is left alone)
            val before = lib.length()
            val hadKeep = keep.exists()
            if (!hadKeep) backupOnce(lib, keep)
            val n = ElfPatch.attemptAcquireFails(lib)
            if (n > 0) {
                changed += n
                log("$name: attemptIncStrongHandle fails at once (BC_ATTEMPT_ACQUIRE is not supported by the binder emulation, a thread waited for its answer for ever)")
            } else if (!hadKeep && keep.exists() && keep.length() == before) keep.delete()
        }
        // a stock tree that already carries the patch keeps its parked original, so "nothing changed" is only worth a line when
        // no library was patched and none of them is parked (that is the case where the hang is still to be expected)
        if (changed == 0 && looked > 0 &&
            listOf("libbinder.so", "libutils.so").none { File(root, "system/.aemu-parked/system#lib#$it").exists() })
            log("binder: attemptIncStrongHandle not found in ${looked} library(ies) of the tree, BC_ATTEMPT_ACQUIRE is left as it is")
    }.onFailure { log("libbinder: attempt-acquire patch failed: ${it.message}") }

    /**
     * MediaTek's libpixelflinger.so calls two weak-imported debug hooks (android::mspace_malloc_stat / mspace_free_stat) without
     * testing them; with no MTK libc to define them the load faults at address 0 on the first software-GL allocation (the boot
     * animation dies with exit 139 at its first frame). See [MspaceHooks]. The original is kept in system/.aemu-parked.
     */
    private fun mspaceHooks() = runCatching {
        for (dir in listOf("system/lib", "system/vendor/lib", "vendor/lib")) {
            val lib = File(root, "$dir/libpixelflinger.so")
            if (!lib.isFile || isLink(lib)) continue
            val d = lib.readBytes()
            if (MspaceHooks.patched(d) == null) continue
            backupOnce(lib, File(root, "system/.aemu-parked/${dir.replace('/', '#')}#libpixelflinger.so"))
            if (MspaceHooks.apply(lib)) log("libpixelflinger: the malloc debug hooks it imports weakly are no longer called through a null pointer ($dir)")
        }
    }.onFailure { log("libpixelflinger: patch failed: ${it.message}") }

    /**
     * Added for AEmulator Plus (2026-11-25). Marvell (PXA/Armada) firmware has its Skia blitters in hand-written Wireless MMX
     * assembly (libskia.so: *_MRVL, 59 functions, 10k instructions); no emulated CPU has iWMMXt together with VFP/NEON, so the
     * first blit in system_server dies with SIGILL (0xee377007) and zygote restarts forever. The instructions are rewritten as
     * ARMv7 NEON before the guest starts (see [Iwmmxt]); the firmware's own library is kept in system/.aemu-parked as *.iwmmxt
     * and the file in place is rewritten, so its owner and mode stay. A library with nothing left to translate (the one already
     * done, or a Wireless MMX build without reachable iWMMXt code) is left alone, so this is idempotent and cheap on every start.
     */
    private fun iwmmxtToNeon() = runCatching {
        if (img.arch != GuestArch.ARM) return@runCatching
        for (dir in listOf("system/lib", "system/vendor/lib", "vendor/lib")) {
            for (lib in File(root, dir).listFiles().orEmpty()) {
                if (!lib.isFile || isLink(lib) || !lib.name.endsWith(".so") || !Iwmmxt.hasWmmx(lib)) continue
                val keep = File(root, "system/.aemu-parked/${dir.replace('/', '#')}#${lib.name}.iwmmxt")
                runCatching {
                    val cur = lib.readBytes()
                    val done = runCatching { Iwmmxt.translate(cur) }
                    val result: Iwmmxt.Result?
                    if (done.isSuccess) {
                        val fresh = done.getOrNull()
                        if (fresh != null) {
                            result = fresh
                            keep.parentFile?.mkdirs()
                            lib.copyTo(keep, overwrite = true)                    // the firmware's own file, as it came
                        } else {
                            // nothing (left) to translate, unless an earlier build wrote the library without the prelink tag
                            // ("PRE " at the end of the file): the 2.x linker then relocates it a second time and zygote dies in
                            // the constructors of libskia. The firmware's own file is translated again.
                            val orig = if (keep.isFile) keep.readBytes() else return@runCatching
                            if (!Iwmmxt.prelinkTagLost(orig, cur) && !Iwmmxt.hasEmptyLoad(cur)) return@runCatching
                            result = Iwmmxt.translate(orig)
                            log("iwmmxt: $dir/${lib.name}: prelink tag restored")
                        }
                    } else if (keep.isFile) {
                        result = Iwmmxt.translate(keep.readBytes())               // a half-written library from an interrupted start
                    } else throw done.exceptionOrNull() ?: IwmmxtUnsupported("unreadable")
                    if (result != null) {
                        lib.writeBytes(result.data)
                        log("iwmmxt: $dir/${lib.name}: ${result.summary()}")
                    }
                }.onFailure { log("iwmmxt: $dir/${lib.name} left as it is: ${it.message}") }
            }
        }
    }.onFailure { log("iwmmxt: ${it.message}") }

    /**
     * A failed Surface.unlockCanvasAndPost() throws IllegalArgumentException; on a system_server thread nothing
     * catches it, system_server kills itself and zygote exits (see ElfPatch.unlockAndPostNeverFails).
     */
    private fun surfaceGuard() = runCatching {
        val lib = File(root, "system/lib/libgui.so")
        if (lib.isFile) {
            val keep = File(root, "system/.aemu-parked/system#lib#libgui.so")
            backupOnce(lib, keep)
            if (ElfPatch.unlockAndPostNeverFails(lib) > 0) log("libgui: a failed frame post no longer kills the caller")
        }
    }.onFailure { log("libgui: patch failed: ${it.message}") }

    /**
     * Samsung firmware: system_server and vendor services call JNI/native methods in Samsung's TLC, TIMA, MDFPP, CCM,
     * and TrustZone libraries (libtlc_tz_keystore, libtlc_tz_ccm, libtlc_comm, libtlc_direct_comm, etc.), which attempt to
     * open /dev/qseecom or communicate with TrustZone hardware. When /dev/qseecom is absent, QSEECom_start_app fails
     * and libtlc_direct_comm throws an uncaught C++ std::runtime_error, terminating system_server with SIGABRT (exit 134).
     * Neutralize exported functions in those libraries to return 0 immediately without calling into /dev/qseecom.
     */
    private fun samsungTlcGuard() = runCatching {
        if (!isSamsungFirmware()) return@runCatching
        var count = 0
        val tlcLibs = listOf(
            "libtlc_tz_keystore.so", "libtlc_tz_ccm.so", "libtlc_tima_atn.so",
            "libtlc_tima_pkm.so", "libtlc_tima_tui.so", "libtlc_comm.so",
            "libtlc_direct_comm.so", "libkeymaster_mdfpp.so", "hw/keystore.mdfpp.so",
            "hw/gatekeeper.mdfpp.so"
        )
        for (dir in listOf("system/lib64", "system/lib", "vendor/lib64", "vendor/lib")) {
            for (libName in tlcLibs) {
                val f = File(root, "$dir/$libName")
                if (!f.isFile) continue
                val keep = File(root, "system/.aemu-parked/${dir.replace('/', '#')}#${f.name}")
                backupOnce(f, keep)
                val n = ElfPatch.returnZeroMatching(f, includeSymtab = true) { true }
                if (n > 0) {
                    count += n
                    log("samsung: patched $dir/$libName ($n func.)")
                }
            }
        }
        if (count > 0) log("samsung: $count functions neutralized across TLC/TIMA/MDFPP libraries")
    }.onFailure { log("samsung: TLC guard failed: ${it.message}") }

    /**
     * Google Glass (XE): GlassSystemServer creates the DMP gesture detector inside system_server's ServerThread.
     * DMPManager's constructor calls MPLSensor::getInstance() (libinvensense_hal), which cond-waits on MPLSensor::mWait
     * until the Invensense sensors HAL has constructed the MPLSensor singleton. installSensorHal() replaces that
     * HAL with the host one, so nobody ever builds it, the wait has no timeout and boot stops right after
     * "GlassSystemServer: Starting gesture service." (futex on libinvensense_hal's mWait, no further SystemServer steps).
     * Make getInstance() return null at once and report the DMP as unavailable, so Glass uses the software
     * (sensor-based) gesture detectors it already builds; a null MPLSensor is never dereferenced then.
     */
    private fun glassGestureGuard() = runCatching {
        fun patch(name: String, funcs: Set<String>, label: String) {
            val lib = File(root, "system/lib/$name")
            if (!lib.isFile) return
            val keep = File(root, "system/.aemu-parked/system#lib#$name")
            backupOnce(lib, keep)
            val n = ElfPatch.returnZero(lib, funcs)
            if (n > 0) log("$label ($n func.)")
        }
        patch("libinvensense_hal.so", setOf("_ZN9MPLSensor11getInstanceEv"),
            "glass: MPLSensor::getInstance() no longer waits for the Invensense HAL")
        patch("libglassgesture.so",
            setOf("_ZNK5glass10DMPManager22isDMPGesturesSupportedEv", "_ZN5glass10DMPManager27blockUntilGestureRecognizedEPNS_10DMPGestureE"),
            "glass: DMP gestures reported unavailable")
    }.onFailure { log("glass: gesture patch failed: ${it.message}") }

    /**
     * Glass (4.0.x): the Glass Bluetooth app (com.google.glass.bluetooth) cannot work in the guest. Its
     * GlassBluetoothService opens an RFCOMM server socket (HandsFreeProfile, channel 13), the guest cannot create
     * AF_BLUETOOTH sockets under the host app (EACCES), the listener stays null and AsyncBluetoothServerSocket's
     * AcceptThread dies with an NPE; the app restarts and crashes again, so "Bluetooth has stopped" covers the UI.
     * Disabling only the service is not enough: CompanionLocationService in the same app then crashes because it
     * cannot bind to it. The APK (and its odex) is set aside in /system/.aemu-parked instead and PackageManager drops
     * the missing system app, like the backup transport in disableStallingPackages().
     */
    private fun glassBluetoothPark() = runCatching {
        if (img.api >= 16) return@runCatching
        val parked = File(root, "system/.aemu-parked").apply { mkdirs() }
        var moved = 0
        for (dir in listOf("system/app", "system/priv-app")) {
            val apk = File(root, "$dir/GlassBluetooth.apk")
            for (f in listOf(apk, File(apk.path.removeSuffix(".apk") + ".odex"))) {
                if (!f.isFile) continue
                val dst = File(parked, f.relativeTo(root).path.replace('/', '#'))
                if (dst.exists()) dst.delete()
                if (f.renameTo(dst)) moved++ else log("glass: could not park ${f.name}")
            }
        }
        if (moved > 0) {
            File(root, "data/dalvik-cache/system@app@GlassBluetooth.apk@classes.dex").delete()
            log("glass: Bluetooth app parked ($moved file(s)); RFCOMM sockets are unavailable in the guest")
        }
    }.onFailure { log("glass: could not park the Bluetooth app: ${it.message}") }

    private fun selinuxOff() = runCatching {
        val lib = File(root, "system/lib/libselinux.so")
        if (lib.isFile) {
            // keep the stock file so that a later delta OTA can still rebuild the stock system image
            val keep = File(root, "system/.aemu-parked/system#lib#libselinux.so")
            backupOnce(lib, keep)
            val n = ElfPatch.returnZero(lib, setOf("is_selinux_enabled", "is_selinux_mls_enabled"))
            if (n > 0) log("SELinux: libselinux reports disabled ($n func.)")
            // A firmware with no 64-bit side runs the firmware's own 32-bit installd. With no SELinux in the guest its
            // restorecon / setfilecon calls end in ENOSYS ("Failed before getfilecon ... Function not implemented",
            // "Failed to restorecon"), installd then removes the app's /data/user_de/0/<pkg> directory again, and the first
            // system provider (SettingsProvider: settings.db, "Data directory doesn't exist") cannot start, so
            // system_server dies and zygote goes with it. There are no labels to apply: the calls succeed and do nothing.
            if (isPure32Tree(root)) {
                val r = ElfPatch.returnZero(lib, setOf("selinux_android_restorecon", "selinux_android_restorecon_pkgdir",
                    "selinux_android_setfilecon", "selinux_android_setcon", "selinux_android_setcontext"))
                if (r > 0) log("SELinux: restorecon/setfilecon of libselinux do nothing ($r func.)")
                xattrNoop()
            }
        }
    }.onFailure { log("SELinux: failed to patch libselinux: ${it.message}") }

    /**
     * The phone's kernel answers every extended-attribute syscall with ENOSYS, and the 32-bit installd of a firmware with
     * no 64-bit side treats that as fatal: "Failed before getfilecon ... Function not implemented", it deletes
     * /data/user_de/0/<pkg> for every package, SettingsProvider has no database directory and system_server dies.
     * LD_PRELOAD of libaemuxattr.so does not reach these programs on the native engine (its runner does not pass the
     * guest environment on), so the guest libc's own wrappers are made to succeed: a get reports a one-byte value, a set
     * does nothing. Nothing in the guest relies on labels or user.* attributes here (SELinux is off).
     */
    private fun xattrNoop() = runCatching {
        val libc = File(root, "system/lib/libc.so")
        if (!libc.isFile) return@runCatching
        // the stock libc is kept for a later delta OTA (DeltaOta.stockBytes also undoes the maps / personality edits
        // that may already be in this copy, but not the xattr stubs below)
        backupOnce(libc, File(root, "system/.aemu-parked/system#lib#libc.so"))
        // a set does nothing. A get must report a NON-EMPTY value: libselinux turns an empty attribute into errno
        // ENOTSUP ("Operation not supported on transport endpoint") and installd's lgetfilecon() then fails again.
        // One byte is enough: libselinux hands the caller a zero-filled buffer, so the label reads as "".
        val sets = ElfPatch.returnZero(libc, setOf("setxattr", "lsetxattr", "fsetxattr"))
        val gets = ElfPatch.returnValue(libc, setOf("getxattr", "lgetxattr", "fgetxattr"), 1)
        if (sets + gets > 0) log("xattr: libc get/set xattr calls succeed without the kernel (${sets + gets} func.)")
    }.onFailure { log("xattr: failed to patch libc: ${it.message}") }

    private fun qtaguid() = runCatching {
        val d = File(root, "data/.aemu_qtaguid").apply { mkdirs() }
        d.setReadable(true, false); d.setExecutable(true, false)
        val files = mapOf(
            "stats" to "idx iface acct_tag_hex uid_tag_int cnt_set rx_bytes rx_packets tx_bytes tx_packets " +
                "rx_tcp_bytes rx_tcp_packets rx_udp_bytes rx_udp_packets rx_other_bytes rx_other_packets " +
                "tx_tcp_bytes tx_tcp_packets tx_udp_bytes tx_udp_packets tx_other_bytes tx_other_packets\n",
            "iface_stat_fmt" to "ifname total_skb_rx_bytes total_skb_rx_packets total_skb_tx_bytes total_skb_tx_packets\n",
            "iface_stat_all" to "",
        )
        for ((n, text) in files) File(d, n).apply { writeText(text); setReadable(true, false) }
        // the native arm64 engine shows the image's own /proc files to the guest: the same empty tables in place,
        // with the control file whose presence is what "the kernel does traffic accounting" means to the framework
        if (engine == Engine.N64 && kernel.trafficAccounting) {
            val p = File(root, "proc/net/xt_qtaguid").apply { mkdirs() }
            for ((n, text) in files + ("ctrl" to "")) File(p, n).writeText(text)
            File(root, "proc/net/xt_quota").mkdirs()           // netd writes its data-usage alert threshold here
            File(root, "proc/net/xt_quota/globalAlert").writeText("")
        }
        if (engine == Engine.N64) for ((n, text) in kernel.procFiles) File(root, "proc/$n").let {
            it.parentFile?.mkdirs()
            if (n.endsWith(".gz")) {            // (the kernel's configuration: the text, gzipped as the kernel gives it)
                val gz = java.io.ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { z -> z.write(text.toByteArray()) } }.toByteArray()
                if (!it.isFile || !it.readBytes().contentEquals(gz)) it.writeBytes(gz)
            } else if (!it.isFile || it.readText() != text) it.writeText(text)
        }
    }

    private fun assetSize(a: String): Long = runCatching { eaSize(a) }.getOrDefault(-1L)

    /** 0 (AOSP layout, or not readable: leave the bridge alone) or 4: see [NativeWindowProbe]. Read from the firmware's own libui. */
    private fun nativeWindowShift(): Int = runCatching {
        NativeWindowProbe.windowShift(File(root, "system/lib/libui.so").readBytes())
    }.getOrNull() ?: 0
    private fun installAsset(a: String, f: File) {
        // Modified for AEmulator Plus (2026-11-26): a rebuilt library can keep its exact size (the GLES bridge's i386 build did), so a
        // matching size alone left the old file in place: the content has to match as well
        if (f.isFile && !isLink(f) && f.length() == assetSize(a) && sameContent(a, f)) return
        f.delete()
        eaOpen(a).use { i -> f.outputStream().use { o -> i.copyTo(o) } }
        f.setReadable(true, false); f.setExecutable(true, false)
    }
    /** the open GLES bridge for the 32-bit engine is asked for (file "glopen" in the image's directory) */
    private fun openGl32(): Boolean = engine == Engine.KK && File(paths.dir, "glopen").isFile &&
        assetSize(OPEN_GL) > 0

    private fun splitSize(): Long = runCatching { eaSize("engines/kk/libGLES_split.so") }.getOrDefault(-1L)

    /**
     * Added for AEmulator Plus (2026-12-05): the file "npu-real" in the image's directory asks for the firmware's own
     * com.google.edgetpu.tachyon-service to serve android.hardware.npu.IScheduling (and IComputeService) instead of the engine's
     * stand-in (native/npuhal). The service is lazy (rc: "interface aidl ..."): servicemanager starts it when NpuManagerService asks, which
     * needs the firmware's VINTF fragment for it (vendor#etc#vintf#manifest#com.google.edgetpu.tachyon-service.xml), otherwise the
     * service itself logs "NPU interface not declared in VINTF, skipping registration". Its log is run/edgetpu_tachyon_service.log.
     */
    private fun realNpuService(): Boolean = File(paths.dir, "npu-real").isFile
    private fun keepRealNpuFragment(name: String): Boolean = realNpuService() && "edgetpu" in name

    /** the firmware carries the NPU manager mainline module (extracted into /apex already, or still a package under system/apex) */
    private fun hasNpuManager(): Boolean =
        File(root, "apex/com.android.npumanager").isDirectory ||
            listOf("system/apex", "system_ext/apex", "vendor/apex", "product/apex").any { d ->
                File(root, d).list().orEmpty().any { it.contains("npumanager") } }

    private fun makeDataDirs() {
        var made = 0
        val rcs = root.listFiles { f -> f.isFile && f.name.endsWith(".rc") }?.map { f ->
            runCatching { f.readText() }.getOrDefault("")
        }.orEmpty()
        val dbdata = dbdataDirs(rcs, img.dirs,
            legacySamsung = img.api < 14 && img.brand.contains("samsung", true) || img.name.contains("samsung", true) && img.api < 14,
            alreadyThere = File(root, "dbdata").exists())
        // (the board's own init rc may sit where no scan looks; the Darwinn HAL's directory is wanted whenever its program is there)
        val vendorDirs = (vendorDataDirs(root) + listOf("vendor/bin/hw", "system/vendor/bin/hw").filter {
            File(root, "$it/android.hardware.neuralnetworks@service-darwinn-aidl").isFile }.map { "data/vendor/hal_neuralnetworks_darwinn" }).distinct()
        var want = (DATA_DIRS + img.dirs.map { it.trim().removePrefix("/") } + dbdata + vendorDirs).filter { it.isNotEmpty() && !it.startsWith("#") }
        // Added for AEmulator Plus (2026-11-19): vivo's framework writes its config and white lists into /data/bbkcore
        // (VivoCommonService parses /data/bbkcore/CompatDisable.xml, NotificationWhiteListManager the shield and push lists).
        // The firmware's own init makes the directory on a phone; a GSI tree comes without it and every reader got ENOENT,
        // which among other things left VivoCommonService without its config during the boot of FunTouch OS 9.2.
        if (File(root, "system/bin/vivo_daemon").isFile || File(root, "system/framework/WfdCommon.jar").isFile ||
            File(root, "system_ext/priv-app/WfdService").isDirectory || File(root, "system/priv-app/WfdService").isDirectory)
            want = want + "data/bbkcore"
        for (d in want.distinct()) {
            // каталоги init в /dev, /sys, /proc, /acct не создаём — это подменяет qemu
            if (d.startsWith("proc") || d.startsWith("sys/") || d == "sys" || d.startsWith("acct")) continue
            val f = File(root, d)
            if (!f.isDirectory && f.mkdirs()) made++
            if (d in dbdata || d in vendorDirs) { f.setReadable(true, false); f.setWritable(true, false); f.setExecutable(true, false) }
        }
        if (made > 0) log("created init directories: $made")
    }

    /**
     * /data and /data/data are made by mkdirs() (host mode 0700) and nothing owns them in the owners table, so the guest
     * sees root:root 0700 and no app uid can walk to /data/data/<pkg>: stat of an existing cache dir fails (getCacheDir
     * logs "Unable to create cache directory"), contacts2.db / gservices.db open with EACCES. Stock Android has both
     * as system:system 0771. Runs every boot so existing trees are repaired.
     */
    private fun fixDataRootAccess() = runCatching {
        val have = if (paths.owners.isFile) paths.owners.readLines().map { it.trim() }.toHashSet() else hashSetOf()
        val sb = StringBuilder()
        for (rel in listOf("data", "data/data")) {
            val f = File(root, rel)
            if (!f.isDirectory || isLink(f)) continue
            Os.chmod(f.absolutePath, 0x1F9) // 0771
            val st = Os.lstat(f.absolutePath)
            val row = String.format("%016x %016x %08x %08x", st.st_dev, st.st_ino, 1000, 1000)
            if (row !in have) sb.append(row).append('\n')
        }
        if (sb.isNotEmpty()) { paths.owners.appendText(sb.toString()); log("data: /data and /data/data set to system 0771") }
    }.onFailure { log("data: could not fix /data access: ${it.message}") }

    /**
     * MIUI on Android 5: /system/framework/miuisdk.jar and miuisystem.jar are links into /data/miui, and both are
     * on the BOOTCLASSPATH. The phone's own init fills /data/miui from /system/app at boot; without the files
     * dex2oat skips the two jars and aborts while building the boot image ("Check failed: method != NULL
     * android.content.MiuiIntent.<init>"), zygote never starts.
     */
    private fun miuiSdkFiles() {
        for ((jar, apk) in listOf("miuisdk" to "system/app/miui/miui.apk", "miuisystem" to "system/app/miuisystem/miuisystem.apk")) {
            val link = File(root, "system/framework/$jar.jar")
            val target = runCatching { Os.readlink(link.absolutePath) }.getOrNull() ?: continue
            if (!target.endsWith("data/miui/$jar.apk")) continue
            val src = File(root, apk).takeIf { it.isFile } ?: File(root, "system/app/${apk.substringAfterLast('/')}").takeIf { it.isFile } ?: continue
            val dst = File(root, "data/miui/$jar.apk")
            if (dst.isFile && dst.length() == src.length()) continue
            runCatching {
                dst.parentFile?.mkdirs()
                src.copyTo(dst, overwrite = true)
                log("MIUI: /data/miui/$jar.apk restored from /$apk")
            }
        }
    }

    private fun makeUserZeroLink() {
        if (img.api < 14) return // ICS installd creates /data/user/0 too; an absolute link points at the host /data
        // 7.0+: vold prepares the device-encrypted per-user dirs; without it installd cannot create app DE storage
        if (img.api >= 24) for (d in listOf("data", "user_de/0", "misc_ce/0", "misc_de/0", "system_ce/0", "system_de/0", "media/0", "misc/profiles/cur/0", "misc/profiles/ref"))
            File(root, "data/$d").apply { mkdirs() }.let { dir ->
                // every parent up to data/ must stay traversable for app uids as well
                var p: File? = dir
                while (p != null && p != File(root, "data")) { makeTraversable(p); p = p.parentFile }
            }
        val user = File(root, "data/user").apply { mkdirs() }
        // The guest checks permissions from the host mode bits plus the owners table, and nothing owns this directory
        // there (root), while mkdirs() leaves it 0700. Every app then fails to resolve /data/user/0/<pkg> (EACCES):
        // contacts2.db cannot be opened (android.process.acore), gsf cannot create app_sslcache / open gservices.db
        // (com.google.process.gapps) and the dialer dies querying the contacts provider. Runs on every boot so trees
        // created with the old mode are repaired too.
        makeTraversable(user)
        val zero = File(user, "0")
        val cur = runCatching { Os.readlink(zero.absolutePath) }.getOrNull()
        if (cur == "../data") return
        runCatching {
            if (cur != null || zero.exists()) { if (zero.isDirectory && !isLink(zero)) wipe(zero) else zero.delete() }
            Os.symlink("../data", zero.absolutePath)
        }
    }

    private fun makeDevNodes() {
        File(root, "dev/input/event0").let { if (!it.isFile) { it.parentFile?.mkdirs(); it.createNewFile() } }
        File(root, "dev/socket").mkdirs()
        File(root, "dev/graphics").mkdirs()
        // pre-1.0: the compositor opens /dev/fb0, not /dev/graphics/fb0
        if (LegacyFirmware.ensureFbAlias(root)) log("legacy layout: dev/fb0 -> graphics/fb0")
        // Modified for AEmulator Plus (2026-11-19): there used to be a directory here so that open() failed with EISDIR, but a
        // /dev/qemu_pipe that exists at all is what emulator checks look for. The runner (run64.c) now answers ENOENT for it and
        // never creates it, so the node is removed (also the directory an earlier version left behind).
        if (engine == Engine.N64) listOf("dev/qemu_pipe", "dev/goldfish_pipe", "dev/qemu_trace").forEach { n ->
            File(root, n).takeIf { it.exists() || isLink(it) }?.let { wipe(it) }
        }
        AudioOut(paths, log).makeFifo()
        File(root, "dev/binder").takeIf { it.isDirectory }?.let { wipe(it) }
        File(root, "dev/hwbinder").takeIf { it.isDirectory }?.let { wipe(it) }
        File(root, "dev/vndbinder").takeIf { it.isDirectory }?.let { wipe(it) }
        for (n in listOf("binder", "hwbinder", "vndbinder", "ashmem")) {
            File(root, "dev/$n").let { if (!it.exists()) { it.parentFile?.mkdirs(); it.createNewFile() } }
        }
        File(root, "dev/cpuctl").takeIf { it.exists() }?.let { wipe(it) }
        // Added for AEmulator Plus (2026-10-31): libbinder of 15+ finds out what the driver can do from files under
        // /dev/binderfs/features/ (ProcessState::isDriverFeatureEnabled). Without freeze_notification
        // BpBinder::addFrozenStateChangeCallback answers INVALID_OPERATION (-38), and SensorService of 17 then gives up the
        // registration of android.frameworks.sensorservice@1.0::ISensorManager ("Failed to addFrozenStateChangeCallback
        // (pid=..., uid=1000), error=-38. Aborting registration"): system_server aborts, zygote kills itself (SIGKILL, 137).
        // binderd64 of kernel 37 takes the freeze commands and answers every request with "not frozen".
        if (engine == Engine.N64 && kernel == Kernel64.A17) runCatching {
            val f = File(root, "dev/binderfs/features/freeze_notification")
            f.parentFile?.mkdirs()
            if (!f.isFile || f.readText() != "1") { f.writeText("1"); f.setReadable(true, false) }
        }.onFailure { log("binderfs features: freeze_notification not written: ${it.message}") }
        gpuHeapNodes()
        adssNodes()
    }

    /**
     * Added for AEmulator Plus (2026-11-15). Windows 10 Mobile "Project A" (ArcadiaArm / AoW, Android 4.4 API 19).
     * Its ZygoteInit.startSystemServer() calls com.microsoft.internal.adss.AdssBus.getInstance() before it forks
     * system_server. native_openAdssBus (libandroid_runtime.so) is just open("/dev/adss", O_RDONLY), and when that fails
     * it throws ErrnoException(ENOENT): zygote logs "Unable to open AdssBus", never forks system_server and sits in
     * select() forever. Boot stops with a black screen, an empty fb0 and every native daemon idle.
     * Dalvik's own fork code (libdvm.so, every zygote fork) opens /dev/adss too and does ioctl(0x22003f) before fork().
     * There is no Hyper-V "ADSS" channel to the host here, so a placeholder is enough for the open to succeed; the
     * ioctls themselves are answered by the guest shim (native/guestshim/adss.h), which needs the file only as a path
     * the open() can fall back to. The Java side only logs the name "/dev/AdssBus", but an empty twin costs nothing.
     * Only done for trees that really carry the AdssBus JNI, so no other firmware gets stray nodes in its dev/.
     */
    private fun adssNodes() = runCatching {
        val rt = listOf("system/lib/libandroid_runtime.so", "system/lib64/libandroid_runtime.so")
            .map { File(root, it) }.firstOrNull { it.isFile } ?: return@runCatching
        val marker = "AdssBusJNI".toByteArray(Charsets.ISO_8859_1)
        if (indexOf(rt.readBytes(), marker) < 0) return@runCatching
        for (n in listOf("adss", "AdssBus")) {
            val f = File(root, "dev/$n")
            if (f.isDirectory) wipe(f) // a directory would fail open() with EISDIR, just like a missing node would with ENOENT
            if (!f.isFile) {
                f.parentFile?.mkdirs()
                f.createNewFile()
                log("adss: placeholder /dev/$n (AdssBus.getInstance() opens it before zygote forks system_server)")
            }
            f.setReadable(true, false); f.setWritable(true, false)
        }
        // Added for AEmulator Plus (2026-11-30): the AoW build of netd does not start serving until /data/system/packages.list exists
        // ("missing packages.list; retrying"), and that file is written by PackageManager inside system_server, which the engine starts
        // only after netd has answered (GuestVm.ensureNetdServing): on a first boot neither side moved, and system_server came up only
        // after three 15 s attempts, if at all. An empty list lets netd go on; PackageManager replaces it with the real one.
        val netd = File(root, "system/bin/netd")
        if (netd.isFile && indexOf(netd.readBytes(), "missing packages.list".toByteArray(Charsets.ISO_8859_1)) >= 0) {
            val list = File(root, "data/system/packages.list")
            if (!list.exists()) {
                list.parentFile?.mkdirs()
                list.createNewFile()
                list.setReadable(true, false)
                log("netd: empty /data/system/packages.list placed (AoW netd waits for it before it answers; PackageManager rewrites it)")
            }
        }
    }.onFailure { log("adss: placeholder nodes not made: ${it.message}") }

    /**
     * Android 1.5-2.x SurfaceFlinger serves GL surfaces (SurfaceView.SURFACE_TYPE_GPU, e.g. the TouchWiz cube launcher)
     * from GPUHardware, which opens /dev/pmem_gpu0, /dev/pmem_gpu1 and the register window /dev/hw3d. With none of them
     * the request fails ("createNormalSurfaceLocked() failed (Out of memory)"), WindowManager then kills the app "for
     * memory" and the cube never shows. MemoryHeapBase takes the size from fstat() when the device has no pmem ioctl,
     * so sparse regular files of the right size are enough for the (software) renderer to map.
     */
    private fun gpuHeapNodes() = runCatching {
        if (img.api > 10) return@runCatching
        for ((n, size) in listOf("pmem_gpu0" to (8L shl 20), "pmem_gpu1" to (8L shl 20), "hw3d" to (1L shl 20))) {
            val f = File(root, "dev/$n")
            if (f.isDirectory) continue
            if (!f.isFile) { f.parentFile?.mkdirs(); f.createNewFile() }
            if (f.length() != size) java.io.RandomAccessFile(f, "rw").use { it.setLength(size) }
            f.setReadable(true, false); f.setWritable(true, false)
        }
    }.onFailure { log("gpu heap nodes: ${it.message}") }

    /**
     * Android 10–17 (API 29+): core libraries and runtimes (Bionic libc/libdl/libm, ART, ICU) are packaged in APEX
     * modules. In non-root container emulation without loopback APEX mounts, the dynamic linker and ART fail immediately
     * unless APEX directories and symlinks are populated.
     */
    /**
     * Android 10+: the runtime (the linker, the C library, ART) and other system modules live in APEX packages, which
     * apexd mounts at /apex/<module name>. A "flattened" package is a plain directory /system/apex/<name>[.debug|...].
     * The directory itself is moved to /apex/<module name> and a link is left where it was: the linker allows a
     * library by its real path, which has to start with /apex/ as under a mount (through a link at /apex it came
     * out as /system/apex/... and nothing could load libc). Packages that are file system images (*.apex) are not
     * unpacked yet.
     */
    /**
     * Added for AEmulator Plus (2026-11-13): x86-64 Android 10 mediaextractor / media.swcodec abort in Scudo's first malloc (its 4 TiB
     * region does not fit the phone's 39-bit address space), so "media.extractor" never registers and system_server is killed
     * after the permission controller times out. libc_scudo.so, which puts Scudo in front of bionic's malloc, becomes an empty
     * library; see [ScudoStub]. Runs after [fixApex]: swcodec's copy lives in /apex/com.android.media.swcodec.
     */
    private fun scudoStub() {
        if (img.arch != GuestArch.X86_64) return
        if (ScudoStub.candidates(root).isEmpty()) return
        runCatching {
            val stub = eaOpen("engines/common/libc_scudo_stub.so").use { it.readBytes() }
            ScudoStub.apply(root, stub, log)
        }.onFailure { log("scudo: libc_scudo.so stub missing from the engine set: ${it.message}") }
    }

    private fun fixApex() {
        // (system_ext: where a generic system image keeps the VNDK snapshots of older vendor releases, and flattened
        // copies of the packages it also ships as files)
        val sources = listOf("system/apex", "system/system_ext/apex", "system/product/apex").map { File(root, it) }.filter { it.isDirectory }
        if (sources.isEmpty()) return
        val apexDir = File(root, "apex").apply { mkdirs() }
        // an earlier version of the engine built com.android.runtime and com.android.art here out of links to /system/lib
        // (a real module, moved or unpacked here, has its manifest)
        for (n in listOf("com.android.art", "com.android.runtime")) File(apexDir, n).let {
            if (it.isDirectory && !isLink(it) && !File(it, "apex_manifest.json").exists() && !File(it, "apex_manifest.pb").exists()) wipe(it)
        }
        for (arch in listOf("lib", "lib64")) File(root, "system/$arch/bionic").let { if (isLink(it) && runCatching { Os.readlink(it.path) }.getOrNull() == ".") Os.remove(it.path) }
        apexDir.listFiles()?.filter { isLink(it) && runCatching { Os.readlink(it.path) }.getOrNull()?.startsWith("../system/apex/") == true }?.forEach { Os.remove(it.path) }
        var moved = 0
        var unpacked = 0
        for (dir in sources) {
            val up = "../".repeat(dir.relativeTo(root).path.count { it == '/' } + 1)
            // 11+: packages as files, each a zip with a file system image (see ApexUnpacker)
            if (dir.listFiles()?.any { it.isFile && (it.name.endsWith(".apex") || it.name.endsWith(".capex")) } == true) unpacked += ApexUnpacker.unpackAll(root, dir, log)
            dir.listFiles()?.filter { it.isDirectory && !isLink(it) }?.forEach { pkg ->
                val name = moduleName(pkg)
                val home = File(apexDir, name)
                runCatching {
                    if (home.exists() || isLink(home)) return@forEach      // a second package of the same module: the first one stays
                    if (!pkg.renameTo(home)) error("cannot move")
                    Os.symlink("${up}apex/$name", pkg.path); moved++
                }.onFailure { log("apex $name: ${it.message}") }
            }
        }
        // 12: a generic image's flattened copies share libraries with /system through relative links
        // (lib64/libbase.so -> ../../../../lib64/libbase.so), which a move to /apex leaves pointing nowhere: they
        // are made to point at the same file from the new place (also for a package moved by an earlier version)
        var relinked = 0
        for (dir in sources) dir.listFiles()?.filter { isLink(it) }?.forEach { was ->
            val home = File(apexDir, runCatching { Os.readlink(was.path) }.getOrNull()?.substringAfterLast('/') ?: return@forEach)
            if (!home.isDirectory || isLink(home)) return@forEach
            fun walk(d: File) {
                d.listFiles()?.forEach { f ->
                    if (!isLink(f)) { if (f.isDirectory) walk(f); return@forEach }
                    val t = runCatching { Os.readlink(f.path) }.getOrNull() ?: return@forEach
                    if (t.startsWith("/") || File(d, t).exists()) return@forEach
                    val old = File(File(was.parentFile, home.name + "/" + d.relativeTo(home).path), t).normalize()
                    if (!old.exists() || !old.path.startsWith(root.path + "/")) return@forEach
                    runCatching { Os.remove(f.path); Os.symlink(old.relativeTo(d).path, f.path); relinked++ }
                }
            }
            walk(home)
        }
        // 12+: a module may hold libraries for the other ones (lib64/<library>/<hash>/<library>), which reach them
        // through /apex/sharedlibs - links apexd makes when it mounts such a module
        var shared = 0
        apexDir.listFiles()?.filter { it.isDirectory && !isLink(it) && it.name != "sharedlibs" }?.forEach { mod ->
            for (lib in listOf("lib", "lib64")) File(mod, lib).listFiles()?.filter { it.isDirectory && !isLink(it) && it.name.endsWith(".so") }?.forEach { d ->
                d.listFiles()?.filter { it.isDirectory }?.forEach { hash ->
                    val link = File(apexDir, "sharedlibs/$lib/${d.name}/${hash.name}")
                    if (link.exists() || isLink(link)) return@forEach
                    link.parentFile?.mkdirs()
                    runCatching { Os.symlink("../../../${mod.name}/$lib/${d.name}/${hash.name}", link.path); shared++ }
                }
            }
        }
        if (shared > 0) log("APEX shared libraries linked: $shared")
        if (relinked > 0) log("APEX links to /system set right: $relinked")
        if (moved > 0) log("APEX modules put in place: $moved")
        if (unpacked > 0) log("APEX packages unpacked: $unpacked")
    }

    /** the module a flattened package directory holds: the name in its manifest (json up to 10, protobuf from 11) */
    private fun moduleName(pkg: File): String {
        runCatching { Regex("\"name\"\\s*:\\s*\"([^\"]+)\"").find(File(pkg, "apex_manifest.json").readText())?.groupValues?.get(1) }.getOrNull()?.let { return it }
        runCatching {
            val pb = File(pkg, "apex_manifest.pb").readBytes()
            if (pb.size > 2 && pb[0].toInt() == 0x0A && pb[1] in 1..127 && 2 + pb[1] <= pb.size) return String(pb, 2, pb[1].toInt(), Charsets.UTF_8)
        }
        return pkg.name.removeSuffix(".debug").removeSuffix(".release")
    }

    /**
     * A system image of 9+ carries the product (and later system_ext) partition inside as /system/product, and its
     * root directory links /product to it. The package manager scans /product/priv-app: without the link SystemUI,
     * the launcher and Settings do not exist for it and the boot never leaves the animation.
     */
    private fun rootLinks() {
        for (n in listOf("product", "system_ext")) {
            val link = File(root, n)
            if (engine == Engine.N64 && kernel.partitionsAtRoot) {
                val inSystem = File(root, "system/$n")
                if (isLink(inSystem) || !inSystem.isDirectory) continue
                if (isLink(link) || link.isDirectory && link.list().isNullOrEmpty()) link.delete()
                if (link.exists() || !inSystem.renameTo(link)) continue
                runCatching { Os.symlink("../$n", inSystem.path); log("/$n is a directory of the root, /system/$n links to it") }
                continue
            }
            if (!File(root, "system/$n").isDirectory || isLink(link)) continue
            // (a system-as-root image brings an empty directory there, the partition's mount point)
            if (link.isDirectory && link.list().isNullOrEmpty()) link.delete()
            if (link.exists()) continue
            runCatching { Os.symlink("system/$n", link.path); log("/$n -> /system/$n") }
        }
    }

    // key size, value size of the maps of netd.o (system/netd bpf_progs/netd.h). Only a fallback for an object without BTF:
    // the netd.o of 17 carries them in its BTF ([btfAndroidMapSizes]), which is read first.
    private val NETD_MAP_SIZES = mapOf("cookie_tag_map" to (8 to 8), "uid_counterset_map" to (4 to 1), "app_uid_stats_map" to (4 to 32),
        "stats_map_A" to (16 to 32), "stats_map_B" to (16 to 32), "iface_stats_map" to (4 to 32), "configuration_map" to (4 to 4),
        "uid_owner_map" to (4 to 8), "data_saver_enabled_map" to (4 to 1), "iface_index_name_map" to (4 to 16), "packet_trace_enabled_map" to (4 to 1),
        // (17: read from the BTF of the netd.o of 17)
        "uid_permission_chunk_map" to (4 to 1024), "blocked_ports_map" to (4 to 8), "ingress_discard_map" to (16 to 4), "netd_pid_map" to (4 to 4),
        "lock_array_test_map" to (4 to 1), "lock_hash_test_map" to (4 to 1), "sk_storage" to (4 to 192), "l4s_accecn_enabled_map" to (4 to 1),
        "l4s_conn_counter" to (4 to 4), "local_net_access_map" to (28 to 1), "local_net_uid_host_allowlist_map" to (28 to 1),
        "local_net_note_op_cache_map" to (4 to 4), "local_net_cache_generation_id_map" to (4 to 8), "loopback_access_cache_map" to (12 to 8),
        "loopback_permission_enabled_map" to (4 to 1), "require_internet_permission_map" to (4 to 1))

    private val VENDOR_BPF_MAPS = mapOf("map_sfp_kern_sfp_iface_pair_map" to Triple(1, 4, 4))

    private val BPF_NOTES_STAMP = "7"      // 6: key and value sizes of a .android_maps object from its BTF (netd.o of 17: uid_permission_chunk_map read as key 1, value 0 and netd aborted);      // 5: sizes of netd's maps by name, raw definitions logged;      // 4: netd stats maps get the sizes of netd's structs; 3: notes of the stats maps logged; 2: objects of vendor, odm, product and system_ext read as well

    /**
     * Notes for the eBPF stand-in of the kernel (Kernel64.bpfMapNotes): one file per map of the firmware eBPF objects,
     * named as the map is pinned (map_<object>_<map>), holding its type, key size and value size. They are the first
     * three words of each definition in the "maps" section of the object; the symbols of that section name the maps.
     * 17: the section is ".android_maps", a definition carries the path it is pinned at (the note takes that name).
     * An object built for libbpf (*.bpf, 16+) has its maps in ".maps", described in BTF: see [btfMapNotes].
     */
    private fun bpfMapNotes() {
        if (engine != Engine.N64 || !kernel.bpfMapNotes) return
        val dir = File(root, "dev/.aemu-bpf")
        // (the stamp: an image made before the vendor objects were read has the directory already, without the maps
        // of vendor/odm/product/system_ext - netd aborts on those; a directory without the current stamp is made again)
        val stamp = File(dir, ".stamp")
        if (dir.isDirectory && runCatching { stamp.readText().trim() }.getOrNull() == BPF_NOTES_STAMP) return
        val tmp = File(root, "dev/.aemu-bpf.tmp").apply { deleteRecursively(); mkdirs() }
        // The objects come from every partition: system and the APEXes, and the vendor ones (a vendor's own maps, e.g.
        // Unisoc's sfp_kern: netd opens /sys/fs/bpf/map_sfp_kern_sfp_iface_pair_map and aborts on a map without a note).
        // A partition is at the root and/or under system/ (an alias, or the real directory): each object once.
        val rootReal = runCatching { root.canonicalFile }.getOrDefault(root)
        val dirs = ArrayList<File>()
        for (part in listOf("system", "vendor", "odm", "product", "system_ext")) {
            dirs += File(root, "$part/etc/bpf")
            if (part != "system") dirs += File(root, "system/$part/etc/bpf")
        }
        File(root, "apex").listFiles()?.sortedBy { it.name }?.forEach { dirs += File(it, "etc/bpf") }
        val seen = HashSet<String>()
        val objects = ArrayList<File>()
        val perPart = LinkedHashMap<String, Int>()
        for (d in dirs) {
            if (!d.isDirectory) continue
            val list = d.walkTopDown().maxDepth(3).filter { it.isFile && (it.name.endsWith(".o") || it.name.endsWith(".bpf")) }.sortedBy { it.path }
            for (f in list) {
                // canonicalFile resolves an absolute link against the phone: when it leaves the tree, the file is known by name and size
                val real = runCatching { f.canonicalFile }.getOrDefault(f)
                val inTree = real.path.startsWith(rootReal.path + File.separator)
                val key = if (inTree) real.path else "${f.name}:${f.length()}"
                if (!seen.add(key)) continue
                objects += f
                val rel = runCatching { f.relativeTo(root).path.removePrefix("system/") }.getOrDefault(f.path)
                val part = rel.substringBefore('/')
                perPart[part] = (perPart[part] ?: 0) + 1
            }
        }
        var n = 0
        for (o in objects) runCatching {
            val b = java.nio.ByteBuffer.wrap(o.readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            if (b.getInt(0) != 0x464c457f || b.get(4).toInt() != 2) return@runCatching
            val shoff = b.getLong(0x28).toInt(); val shnum = b.getShort(0x3c).toInt(); val shstr = b.getShort(0x3e).toInt()
            fun sh(i: Int) = shoff + i * 64
            fun str(tab: Int, off: Int): String {
                var p = b.getLong(sh(tab) + 0x18).toInt() + off
                val sb = StringBuilder()
                while (b.get(p).toInt() != 0) sb.append(b.get(p++).toInt().toChar())
                return sb.toString()
            }
            if (o.name.endsWith(".bpf")) {
                val find = { name: String -> (0 until shnum).firstOrNull { str(shstr, b.getInt(sh(it))) == name } }
                val btf = find(".BTF") ?: return@runCatching
                val sec = find(".maps") ?: return@runCatching
                val symtab = (0 until shnum).firstOrNull { b.getInt(sh(it) + 4) == 2 } ?: return@runCatching
                val strtab = b.getInt(sh(symtab) + 0x28)
                val symOff = b.getLong(sh(symtab) + 0x18).toInt(); val symCount = (b.getLong(sh(symtab) + 0x20) / 24).toInt()
                val names = (0 until symCount).map { symOff + it * 24 }.filter { (b.getShort(it + 6).toInt() and 0xffff) == sec }.map { str(strtab, b.getInt(it)) }.toSet()
                val at = b.getLong(sh(btf) + 0x18).toInt(); val size = b.getLong(sh(btf) + 0x20).toInt()
                for ((name, note) in btfMapNotes(java.nio.ByteBuffer.wrap(b.array(), at, size).slice().order(java.nio.ByteOrder.LITTLE_ENDIAN), names)) {
                    val out = java.nio.ByteBuffer.allocate(12).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    note.forEach { out.putInt(it) }
                    File(tmp, "map_${o.name.removeSuffix(".bpf")}_$name").writeBytes(out.array())
                    n++
                }
                return@runCatching
            }
            val maps = (0 until shnum).firstOrNull { str(shstr, b.getInt(sh(it))) == "maps" }
                ?: (0 until shnum).firstOrNull { str(shstr, b.getInt(sh(it))) == ".android_maps" } ?: return@runCatching
            val pinned = str(shstr, b.getInt(sh(maps))) == ".android_maps"
            val symtab = (0 until shnum).firstOrNull { b.getInt(sh(it) + 4) == 2 } ?: return@runCatching
            val strtab = b.getInt(sh(symtab) + 0x28)
            val symOff = b.getLong(sh(symtab) + 0x18).toInt(); val symCount = (b.getLong(sh(symtab) + 0x20) / 24).toInt()
            val mapsOff = b.getLong(sh(maps) + 0x18).toInt(); val mapsSize = b.getLong(sh(maps) + 0x20)
            val obj = o.name.removeSuffix(".o").substringBefore('@')
            // Added for AEmulator Plus (2026-11-12): the BTF of the object has the exact key and value types of its maps
            val btfSizes = (0 until shnum).firstOrNull { str(shstr, b.getInt(sh(it))) == ".BTF" }?.let { bi ->
                runCatching { btfAndroidMapSizes(java.nio.ByteBuffer.wrap(b.array(), b.getLong(sh(bi) + 0x18).toInt(), b.getLong(sh(bi) + 0x20).toInt()).slice().order(java.nio.ByteOrder.LITTLE_ENDIAN)) }.getOrNull()
            } ?: emptyMap()
            for (i in 0 until symCount) {
                val s = symOff + i * 24
                if ((b.getShort(s + 6).toInt() and 0xffff) != maps) continue
                val name = str(strtab, b.getInt(s))
                val at = b.getLong(s + 8)
                if (name.isEmpty() || at + 12 > mapsSize) continue
                val note = java.nio.ByteBuffer.allocate(12).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                for (k in 0 until 3) note.putInt(b.getInt(mapsOff + at.toInt() + k * 4))
                var file = "map_${obj}_$name"
                // (the definition of 17 has no sizes where the first words of the old one had them: word 1 is the map flags there -
                // uid_permission_chunk_map read as key 1, value 0, and netd aborted on it in BpfMapRO<>::init. The sizes are those of the
                // key and value types in the BTF of the object. A ring buffer (27) has none.)
                btfSizes[name.removeSuffix("_def")]?.let { if (note.getInt(0) != 27) { note.putInt(4, it.first); note.putInt(8, it.second) } }
                // Added for AEmulator Plus (2026-11-12): the netd.o of 17 states no key/value size in the definition (log of
                // 13:50: "type 1, key 0, value 0"; word 3 on is 00000bbf 00000130 00000ce4 ..., apparently BTF references that
                // are not read here yet). netd aborts without a word in BpfMapRO<>::init on a size that differs from its own
                // structs, so for the maps of netd.o the sizes of those structs (bpf_progs/netd.h) stand in. Only the ones
                // known for sure are listed; the raw definition of every netd map goes to the log.
                if (obj == "netd") {
                    val base = name.removeSuffix("_def")
                    val known = NETD_MAP_SIZES[base]
                    if (known != null && (note.getInt(4) == 0 || note.getInt(8) == 0)) { note.putInt(4, known.first); note.putInt(8, known.second) }
                    val raw = (0 until minOf(10, (mapsSize - at).toInt() / 4)).joinToString(" ") { "%08x".format(b.getInt(mapsOff + at.toInt() + it * 4)) }
                    log("eBPF def $base in ${o.name} (size ${b.getLong(s + 16)}): $raw -> key ${note.getInt(4)} value ${note.getInt(8)}")
                }
                if (pinned) {       // struct bpf_map_def: 12 words, create_location[n], pin_location[n], name_idx
                    val size = b.getLong(s + 16)
                    val n = ((size - 52) / 2).toInt()
                    if (n <= 0 || at + size > mapsSize) continue
                    val path = StringBuilder()
                    var q = mapsOff + at.toInt() + 48 + n
                    val end = q + n
                    while (q < end && b.get(q).toInt() != 0) path.append(b.get(q++).toInt().toChar())
                    if (path.isNotEmpty()) file = path.substring(path.lastIndexOf('/') + 1)
                }
                File(tmp, file).writeBytes(note.array())
                n++
            }
        }
        for ((name, def) in VENDOR_BPF_MAPS) {
            if (File(tmp, name).isFile) continue
            val note = java.nio.ByteBuffer.allocate(12).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            note.putInt(def.first); note.putInt(def.second); note.putInt(def.third)
            File(tmp, name).writeBytes(note.array())
            n++
        }
        runCatching { File(tmp, ".stamp").writeText(BPF_NOTES_STAMP) }
        dir.deleteRecursively()
        val vendorSide = perPart.filterKeys { it != "system" && it != "apex" }
        if (tmp.renameTo(dir)) log("eBPF: $n map notes from ${objects.size} objects (vendor ${vendorSide.values.sum()}" +
            (if (vendorSide.isNotEmpty()) ": " + vendorSide.entries.joinToString(", ") { "${it.key} ${it.value}" } else "") + ")")
    }

    /**
     * Files the firmware lacks, supplied by the person: everything under <app external files>/guest-overlay-<image id>/
     * (and guest-overlay/ for all images) is copied into the guest tree at the same relative path, e.g.
     * guest-overlay-v87x75/vendor/lib/libms12.so. A file is replaced only when its size differs, so a boot costs nothing
     * once they are in place. (The Dolby MS12 libraries of the MediaTek audio HAL are not in every firmware dump: the
     * HAL's linker stops on "libms12.so not found" and audioserver waits for the HAL for ever.)
     */
    private fun guestOverlay() {
        val base = ctx.getExternalFilesDir(null) ?: return
        val rootPath = root.canonicalFile.toPath()
        var n = 0
        for (dir in listOf(File(base, "guest-overlay"), File(base, "guest-overlay-${img.id}"))) {
            if (!dir.isDirectory) continue
            dir.walkTopDown().filter { it.isFile }.forEach { f ->
                runCatching {
                    val rel = f.relativeTo(dir).path
                    val dst = File(root, rel).canonicalFile
                    if (!dst.toPath().startsWith(rootPath) || dst == root.canonicalFile) { log("overlay: $rel is outside the tree, skipped"); return@forEach }
                    if (dst.isFile && dst.length() == f.length()) return@forEach
                    dst.parentFile?.mkdirs()
                    f.copyTo(dst, true)
                    dst.setReadable(true, false); dst.setExecutable(true, false)
                    n++
                    log("overlay: $rel (${f.length()} bytes)")
                }.onFailure { log("overlay: ${f.name}: ${it.message}") }
            }
        }
        if (n > 0) log("overlay: $n files added to the guest tree")
    }

    /** The kernel policy version the framework compatibility matrices ask for becomes 0 (Kernel64.kernelPolicyUnread). */
    private fun kernelPolicyUnread() {
        if (engine != Engine.N64 || !kernel.kernelPolicyUnread) return
        val asked = Regex("<kernel-sepolicy-version>\\s*[1-9][0-9]*\\s*</kernel-sepolicy-version>")
        for (part in listOf("system", "system_ext", "product")) {
            for (f in File(root, "$part/etc/vintf").listFiles() ?: continue) {
                if (!f.isFile || !f.name.startsWith("compatibility_matrix") || !f.name.endsWith(".xml")) continue
                val text = runCatching { f.readText() }.getOrNull() ?: continue
                if (!asked.containsMatchIn(text)) continue
                runCatching { f.setWritable(true); f.writeText(asked.replace(text, "<kernel-sepolicy-version>0</kernel-sepolicy-version>")) }
                    .onSuccess { log("build check: ${f.name} no longer asks for a kernel policy version") }
            }
        }
    }

    /**
     * The aconfig flag storage (Kernel64.aconfigStorage), as aconfigd leaves it: /metadata/aconfig/maps/<container>.
     * package.map and .flag.map, /metadata/aconfig/boot/<container>.val and .info, copied from <partition>/etc/aconfig
     * and from each module's etc. A container is a partition or a module, by name.
     */
    private fun aconfigStorage() {
        if (engine != Engine.N64 || !kernel.aconfigStorage) return
        val maps = File(root, "metadata/aconfig/maps").apply { mkdirs() }
        val boot = File(root, "metadata/aconfig/boot").apply { mkdirs() }
        val sources = listOf("system", "system_ext", "product", "vendor").map { it to File(root, "$it/etc/aconfig") } +
            (File(root, "apex").listFiles()?.filter { it.isDirectory && it.name != "sharedlibs" }?.map { it.name to File(it, "etc") } ?: emptyList())
        var n = 0
        for ((container, dir) in sources) {
            val pkg = File(dir, "package.map"); val flag = File(dir, "flag.map"); val value = File(dir, "flag.val")
            if (!pkg.isFile || !flag.isFile || !value.isFile) continue
            val out = File(boot, "$container.val")
            if (out.isFile && out.length() == value.length() && out.lastModified() >= value.lastModified()) continue
            runCatching {
                pkg.copyTo(File(maps, "$container.package.map"), true)
                flag.copyTo(File(maps, "$container.flag.map"), true)
                File(dir, "flag.info").takeIf { it.isFile }?.copyTo(File(boot, "$container.info"), true)
                value.copyTo(out, true)
                for (f in listOf(File(maps, "$container.package.map"), File(maps, "$container.flag.map"), File(boot, "$container.info"), out)) f.setReadable(true, false)
                n++
            }.onFailure { log("aconfig $container: ${it.message}") }
        }
        if (n > 0) log("aconfig: the flag storage of $n containers")
    }

    /**
     * The key and value sizes of the maps of an Android eBPF object (system/bpf), from its BTF: DEFINE_BPF_MAP leaves, per map, a
     * variable in a section named ".maps.<map>" whose type is a struct { key; value; } of the map's own types.
     */
    private fun btfAndroidMapSizes(b: java.nio.ByteBuffer): Map<String, Pair<Int, Int>> {
        if (b.limit() < 24 || (b.getShort(0).toInt() and 0xffff) != 0xeb9f) return emptyMap()
        val hdr = b.getInt(4); val typeOff = hdr + b.getInt(8); val typeLen = b.getInt(12); val strOff = hdr + b.getInt(16)
        fun str(off: Int): String { val sb = StringBuilder(); var p = strOff + off; while (p < b.limit() && b.get(p).toInt() != 0) sb.append(b.get(p++).toInt().toChar()); return sb.toString() }
        val types = ArrayList<Int>().apply { add(-1) }      // id -> offset; id 0 is void
        var p = typeOff
        while (p + 12 <= typeOff + typeLen) {
            types.add(p)
            val info = b.getInt(p + 4); val vlen = info and 0xffff
            p += 12 + when ((info ushr 24) and 0x1f) { 1, 14, 17 -> 4; 3 -> 12; 4, 5, 15, 19 -> vlen * 12; 6, 13 -> vlen * 8; else -> 0 }
        }
        fun kind(id: Int) = if (id <= 0 || id >= types.size) 0 else (b.getInt(types[id] + 4) ushr 24) and 0x1f
        fun ref(id: Int) = b.getInt(types[id] + 8)
        fun sizeOf(id: Int, depth: Int = 0): Int = when (if (depth > 16) 0 else kind(id)) {
            1, 4, 5, 6, 16, 19 -> ref(id)
            2 -> 8
            3 -> sizeOf(b.getInt(types[id] + 12), depth + 1) * b.getInt(types[id] + 20)
            8, 9, 10, 11, 14, 18 -> sizeOf(ref(id), depth + 1)
            else -> 0
        }
        val out = HashMap<String, Pair<Int, Int>>()
        for (id in 1 until types.size) {
            if (kind(id) != 15) continue
            val sec = str(b.getInt(types[id]))
            if (!sec.startsWith(".maps.")) continue
            for (v in 0 until (b.getInt(types[id] + 4) and 0xffff)) {
                var t = b.getInt(types[id] + 12 + v * 12)               // the variable
                if (kind(t) != 14) continue
                t = ref(t)
                while (kind(t) in listOf(8, 9, 10, 11)) t = ref(t)
                if (kind(t) != 4) continue
                var key = 0; var value = 0
                for (m in 0 until (b.getInt(types[t] + 4) and 0xffff)) {
                    val e = types[t] + 12 + m * 12
                    when (str(b.getInt(e))) { "key" -> key = sizeOf(b.getInt(e + 4)); "value" -> value = sizeOf(b.getInt(e + 4)) }
                }
                if (key > 0 && value > 0) out[sec.removePrefix(".maps.")] = key to value
            }
        }
        return out
    }

    /**
     * The maps of a libbpf object, from its BTF: a map is a variable of the given [names] whose type is a struct with
     * the members libbpf's macros make - "type", "key_size", "value_size" as pointers to an array of that many
     * elements, "key" and "value" as pointers to the type itself. Returns type, key size, value size per map.
     */
    private fun btfMapNotes(b: java.nio.ByteBuffer, names: Set<String>): Map<String, IntArray> {
        if (b.limit() < 24 || (b.getShort(0).toInt() and 0xffff) != 0xeb9f) return emptyMap()
        val hdr = b.getInt(4); val typeOff = hdr + b.getInt(8); val typeLen = b.getInt(12); val strOff = hdr + b.getInt(16)
        fun str(off: Int): String { val sb = StringBuilder(); var p = strOff + off; while (p < b.limit() && b.get(p).toInt() != 0) sb.append(b.get(p++).toInt().toChar()); return sb.toString() }
        val types = ArrayList<Int>().apply { add(-1) }      // id -> offset; id 0 is void
        var p = typeOff
        while (p + 12 <= typeOff + typeLen) {
            types.add(p)
            val info = b.getInt(p + 4); val vlen = info and 0xffff
            p += 12 + when ((info ushr 24) and 0x1f) { 1, 14, 17 -> 4; 3 -> 12; 4, 5, 15, 19 -> vlen * 12; 6, 13 -> vlen * 8; else -> 0 }
        }
        fun kind(id: Int) = if (id <= 0 || id >= types.size) 0 else (b.getInt(types[id] + 4) ushr 24) and 0x1f
        fun ref(id: Int) = b.getInt(types[id] + 8)
        fun sizeOf(id: Int, depth: Int = 0): Int = when (if (depth > 16) 0 else kind(id)) {
            1, 4, 5, 6, 16, 19 -> ref(id)
            2 -> 8
            3 -> sizeOf(b.getInt(types[id] + 12), depth + 1) * b.getInt(types[id] + 20)
            8, 9, 10, 11, 14, 18 -> sizeOf(ref(id), depth + 1)
            else -> 0
        }
        fun count(id: Int): Int = if (kind(id) == 2 && kind(ref(id)) == 3) b.getInt(types[ref(id)] + 20) else 0
        val out = HashMap<String, IntArray>()
        for (id in 1 until types.size) {
            if (kind(id) != 14) continue
            val name = str(b.getInt(types[id]))
            var t = ref(id)
            while (kind(t) in listOf(8, 9, 10, 11)) t = ref(t)
            if (name !in names || kind(t) != 4) continue
            val note = IntArray(3)
            for (m in 0 until (b.getInt(types[t] + 4) and 0xffff)) {
                val e = types[t] + 12 + m * 12
                val type = b.getInt(e + 4)
                when (str(b.getInt(e))) {
                    "type" -> note[0] = count(type)
                    "key_size" -> note[1] = count(type)
                    "value_size" -> note[2] = count(type)
                    "key" -> if (kind(type) == 2) note[1] = sizeOf(ref(type))
                    "value" -> if (kind(type) == 2) note[2] = sizeOf(ref(type))
                }
            }
            if (note[0] != 0) out[name] = note
        }
        return out
    }

    /** Version (field 2) of an apex_manifest.pb, or 0. */
    private fun apexVersion(f: File): Long {
        val d = runCatching { f.readBytes() }.getOrNull() ?: return 0
        var i = 0
        while (i < d.size) {
            val tag = d[i++].toInt() and 0xff
            var v = 0L; var s = 0
            fun varint(): Long { v = 0; s = 0; while (i < d.size) { val b = d[i++].toInt() and 0xff; v = v or ((b and 0x7f).toLong() shl s); s += 7; if (b < 0x80) break }; return v }
            when (tag and 7) {
                0 -> { val x = varint(); if (tag ushr 3 == 2) return x }
                2 -> { val n = varint().toInt(); i += n }
                else -> return 0
            }
        }
        return 0
    }

    /** True when the image's system library [lib] contains [marker] (a feature test on the firmware itself); no library: true. */
    private fun libKnows(lib: String, marker: String): Boolean {
        val f = listOf("system/lib64/$lib", "system/lib/$lib").map { File(root, it) }.firstOrNull { it.isFile } ?: return true
        val m = marker.toByteArray()
        val d = runCatching { f.readBytes() }.getOrNull() ?: return true
        outer@ for (i in 0..d.size - m.size) {
            for (j in m.indices) if (d[i + j] != m[j]) continue@outer
            return true
        }
        return false
    }

    /**
     * Pre-1.0 builds: the power code is not in libhardware_legacy.so (that library appeared with 1.0), so the library scan in
     * makeSysNodes finds nothing and only the four nodes of the later power.c exist. The runtime of the 2007-2008 builds opens
     * more of them in a fixed order (acquire_partial_wake_lock, acquire_full_wake_lock, release_wake_lock,
     * last_user_activity, ...) and the first one that is missing ends the initialisation with
     * `fatal error opening "/sys/android_power/last_user_activity"` (runtime.log): every later wake-lock / screen-state call
     * then fails. BatteryService reads battery_level, battery_level_scale, battery_level_raw and charging_state from the same
     * directory and logs a FileNotFoundException for each.
     *
     * So: every /sys/android_power/<name> string that the runtime, its libraries and the Java-side native library carry is
     * created as a plain world-writable file, and the battery nodes get readable values.
     */
    private fun preOnePowerNodes(dir: File) = runCatching {
        val names = LinkedHashSet<String>()
        names += listOf("last_user_activity", "auto_off_timeout", "brightness", "state")
        val candidates = ArrayList<File>()
        for (d in listOf("system/bin", "system/lib", "android/bin", "android/lib")) {
            File(root, d).listFiles()?.filter { it.isFile && (it.name == "runtime" || it.name.endsWith(".so")) }?.let { candidates += it }
        }
        val re = Regex("/sys/android_power/([a-z_0-9]+)")
        for (f in candidates) {
            if (f.length() > 30_000_000) continue
            val text = runCatching { String(f.readBytes(), Charsets.ISO_8859_1) }.getOrNull() ?: continue
            if (!text.contains("android_power")) continue
            for (m in re.findAll(text)) names += m.groupValues[1]
        }
        for (n in names) {
            if (n.startsWith("wait_for_fb")) continue   // FIFO / "awake" nodes are made below
            File(dir, n).let { f ->
                if (!f.exists()) f.createNewFile()
                f.setReadable(true, false); f.setWritable(true, false)
            }
        }
        // BatteryService (m5): integers, and the state as a word. The host battery follower rewrites them where it can.
        for ((n, v) in listOf("battery_level" to "100", "battery_level_scale" to "100", "battery_level_raw" to "100", "charging_state" to "Maintaining")) {
            File(dir, n).let { f ->
                if (!f.isFile || f.length() == 0L) f.writeText(v + "\n")
                f.setReadable(true, false); f.setWritable(true, false)
            }
        }
        log("legacy power: /sys/android_power has ${dir.list()?.size ?: 0} nodes (${names.joinToString(",")})")
    }.onFailure { log("legacy power: cannot make the /sys/android_power nodes: ${it.message}") }

    private fun makeSysNodes() {
        // Modified for AEmulator Plus (2026-11-19): the core count and every cpufreq table come from the chip the VM reports
        // (see [SocProfiles]); they were the phone's own core count next to one fixed 384..1512 MHz table for cpu0 only.
        val cpus = soc.cpuCount
        val cpu = File(root, "sys/devices/system/cpu").apply { mkdirs() }
        // Samsung's com.samsung.bootsetting (BootBroadcastReceiver, BOOT_COMPLETED) writes the CPU governor and reads it back;
        // with no scaling_governor node the open fails (FileNotFoundException) and the receiver dies with an NPE at every boot.
        // qemu's -L prefix only redirects a path that exists in the tree, so these are real, writable regular files.
        runCatching {
            for (n in 0 until cpus) {
                val (minK, maxK) = soc.cpuFreqs.getOrNull(n) ?: (SocProfiles.FALLBACK_MIN_KHZ to SocProfiles.FALLBACK_MAX_KHZ)
                val steps = SocProfiles.freqSteps(minK, maxK)
                val cf = File(cpu, "cpu$n/cpufreq").apply { mkdirs() }
                run { var d: File? = cf; while (d != null && d != root && d.path.startsWith(root.path)) { d.setReadable(true, false); d.setExecutable(true, false); d = d.parentFile } }
                for ((name, v) in listOf(
                    "scaling_governor" to "ondemand",
                    "scaling_available_governors" to "ondemand performance powersave userspace",
                    "scaling_available_frequencies" to steps.joinToString(" "),
                    "scaling_min_freq" to steps.first().toString(), "scaling_max_freq" to steps.last().toString(), "scaling_cur_freq" to steps.last().toString(),
                    "cpuinfo_min_freq" to steps.first().toString(), "cpuinfo_max_freq" to steps.last().toString(), "cpuinfo_cur_freq" to steps.last().toString(),
                )) {
                    File(cf, name).let { f ->
                        // (the governor is the guest's to change: only a missing one is made)
                        if (!f.isFile || (name != "scaling_governor" && f.readText().trim() != v) || f.length() == 0L) f.writeText(v + "\n")
                        f.setReadable(true, false); f.setWritable(true, false)
                    }
                }
                val tis = File(cf, "stats/time_in_state")
                val table = steps.joinToString("\n") { "$it 0" } + "\n"
                if (!tis.isFile || tis.readText() != table) { tis.parentFile?.mkdirs(); tis.writeText(table) }
                tis.setReadable(true, false)
            }
        }.onFailure { log("sysfs: cannot create cpufreq nodes: ${it.message}") }
        // cores of an earlier, larger chip choice
        for (n in cpus until SocProfiles.MAX_CORES) File(cpu, "cpu$n").takeIf { it.exists() }?.let { wipe(it) }
        for ((n, v) in listOf("present" to "0-${cpus - 1}", "possible" to "0-${cpus - 1}", "online" to "0-${cpus - 1}", "offline" to "")) {
            File(cpu, n).let { if (!it.isFile || it.readText().trim() != v) it.writeText(v + "\n") }
        }
        socNodes()
        storageNodes()
        sdNodes()
        // Dalvik's NetworkInterface.getByName() reads these files; without them the open falls through to the host's
        // /sys, which answers EACCES. The Nexus Q broker (IPUtils) then finds no loopback address and its thread dies,
        // which restarts the Tungsten apps in a loop.
        val lo = File(root, "sys/class/net/lo").apply { mkdirs() }
        run { var d: File? = lo; while (d != null && d != root && d.path.startsWith(root.path)) { d.setReadable(true, false); d.setExecutable(true, false); d = d.parentFile } }
        for ((n, v) in listOf("ifindex" to "1", "flags" to "0x9", "mtu" to "16436", "type" to "772", "operstate" to "unknown",
            "carrier" to "1", "address" to "00:00:00:00:00:00", "addr_len" to "6", "dev_id" to "0x0")) {
            runCatching {
                File(lo, n).let { f -> if (!f.isFile || f.length() == 0L) f.writeText(v + "\n"); f.setReadable(true, false) }
            }.onFailure { log("sysfs: cannot create /sys/class/net/lo/$n: ${it.message}") }
        }
        // one directory per core: apps size their thread pools by counting cpuN here (MIUI File Manager of 13 saw one
        // core, and its only pool thread waited for the tasks it had queued behind itself)
        for (n in 0 until cpus) File(cpu, "cpu$n/online").let { if (!it.isFile) { it.parentFile?.mkdirs(); it.writeText("1\n") } }
        if (engine == Engine.N64 && kernel.cgroup2Root) {
            File(root, "sys/fs/cgroup").mkdirs()
            for (d in kernel.cgroupUidParents) File(root, "sys/fs/cgroup/$d").mkdirs()
            // libprocessgroup's file: version 1, one controller {version 2, mounted, name[16], path[32]}
            // (15: the record gained max_activation_depth after the flags - 0, the engine has no controllers to switch on
            // in child groups - and netd leaves with "cgroup.rc file has invalid size, expected 68")
            // (early 15 builds, e.g. HyperOS 2, still have the 64-byte record: the reader of the file, libcgrouprc, knows the
            // MaxActivationDepth field only from the later ones on, so the record is sized by that, not by the API level)
            val depth = kernel.cgroupRcDepth && libKnows("libcgrouprc.so", "MaxActivationDepth")
            val b = java.nio.ByteBuffer.allocate(8 + (if (depth) 60 else 56)).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            b.putInt(1).putInt(1).putInt(2).putInt(1)
            if (depth) b.putInt(0)
            b.put("cgroup2".toByteArray().copyOf(16)).put("/sys/fs/cgroup".toByteArray().copyOf(32))
            File(root, "dev/cgroup_info").let { it.mkdirs(); File(it, "cgroup.rc").writeBytes(b.array()) }
        }
        // owner the connectivity module expects on clatd's directory (the runner answers its stat with it):
        // clat from the 2025 module on, root before
        if (engine == Engine.N64) {
            val v = apexVersion(File(root, "apex/com.android.tethering/apex_manifest.pb"))
            File(root, "dev").mkdirs(); File(root, "dev/.aemu-clat-uid").writeText(if (v >= 360000000L) "1029" else "0")
        }
        if (engine == Engine.N64) for ((n, text) in kernel.sysFiles) File(root, "sys/$n").let {
            if (!it.exists()) { it.parentFile?.mkdirs(); it.writeText(text) }
        }
        val base = File(root, "sys/class/power_supply")
        val bat = mapOf(
            "battery/type" to "Battery", "battery/status" to "Full", "battery/health" to "Good",
            "battery/present" to "1", "battery/capacity" to "100", "battery/batt_vol" to "4200",
            "battery/voltage_now" to "4200000", "battery/batt_temp" to "250", "battery/temp" to "250",
            "battery/technology" to "Li-ion", "ac/type" to "Mains", "ac/online" to "1",
            "usb/type" to "USB", "usb/online" to "0",
            // Samsung kernels (Behold II, Galaxy...): 0 none, 1 USB, 2 AC. Browser/VideoList.batteryCheck() read it and
            // dereference a null result when the node is missing: both apps died with an NPE on resume
            "battery/charging_source" to "0",
            // Android 16 BatteryService (BatteryService.processValuesLocked, from onBootPhase 550) opens charge_counter and its
            // neighbours itself; a node missing from the fake tree falls through to the host's real sysfs, where the open answers
            // EACCES, and the FileNotFoundException ends system_server (zygote follows with 137)
            "battery/charge_counter" to "3000000", "battery/charge_full" to "4000000", "battery/charge_full_design" to "4000000",
            "battery/current_now" to "0", "battery/current_avg" to "0", "battery/cycle_count" to "1",
            "battery/capacity_level" to "Full", "battery/energy_full" to "4000000", "battery/energy_now" to "4000000",
            "battery/time_to_full_now" to "0",
            // Added for AEmulator Plus (2026-11-15): the charging controls LineageOS's health HAL (vendor.lineage.health-service)
            // probes with access() on every poll; each missing one logged "No such file or directory" (several thousand times a boot).
            // The nodes of a phone that has them: charging on, input not suspended.
            "battery/charging_enabled" to "1", "battery/battery_charging_enabled" to "1",
            "battery/input_suspend" to "0",
            // Added for AEmulator Plus (2026-11-17): Pixel builds of that HAL (vendor.lineage.health-service.default, "health deadlock")
            // also probe the charge deadline and the charge limit nodes, and with charge_deadline missing it polls for it about 60 times
            // a second ("Failed to access() file .../charge_deadline", 21,000 lines in 5 minutes) and never registers
            // vendor.lineage.health.IChargingControl/default. HealthInterfaceService.onStart in system_server then sits in
            // ServiceManager.waitForDeclaredService on its main thread until the watchdog kills it ("Blocked in handler on main thread (main)
            // for 95s", zygote exit 137, the boot ends FAILED). Charging unlimited, no deadline: what a phone with the nodes reports.
            "battery/charge_deadline" to "0",
            "battery/charge_control_end_threshold" to "100", "battery/charge_control_start_threshold" to "0",
        )
        // Fixed 2026-11-18: older builds wrote a literal backslash + n here (battery/type was "Battery\\n", 9 bytes). Gingerbread's BatteryService
        // trims only a real newline, so "Mains\\n" never equalled "Mains" and no supply was recognised; such files are rewritten.
        for ((rel, v) in bat) File(base, rel).let { if (!it.isFile || it.readText().endsWith("\\n")) { it.parentFile?.mkdirs(); it.writeText(v + "\n"); it.setWritable(true, false) } }
        // Fixed 2026-11-18: "qcom-battery" holds only input_suspend, which only the Lineage health HAL (API 29+) probes. Every
        // power_supply directory must carry a "type" file: Android 2.x-4.x BatteryService (native, com_android_server_BatteryService)
        // walks all of them, reads <dir>/type and logs "Could not open '/sys/class/power_supply/qcom-battery/type'", after which it finds
        // no ac/usb/battery path at all ("acOnlinePath not found", ... "batteryCapacityPath not found") and the battery stays dead.
        // Older trees already carry the typeless directory, so it is removed here for anything below API 29.
        val qcom = File(base, "qcom-battery")
        if (img.api >= 29) File(qcom, "input_suspend").let { if (!it.isFile) { it.parentFile?.mkdirs(); it.writeText("0\n"); it.setWritable(true, false) } }
        else if (qcom.isDirectory && !File(qcom, "type").exists()) runCatching { qcom.deleteRecursively() }
            .onFailure { log("sysfs: cannot remove the typeless qcom-battery node: ${it.message}") }
        // Added for AEmulator Plus (2026-11-17). The charge-limit nodes of a Pixel charger (crDroid / LineageOS on a Pixel 7a): the
        // health HAL (vendor.lineage.health-service.default) tests access() on this pair about 60 times a second ("Failed to access() file
        // /sys/devices/platform/google,charger/charge_start_level or .../charge_stop_level", 2,900 lines in the first 12 s of the boot)
        // and, like with charge_deadline above, does not register vendor.lineage.health.IChargingControl/default while it cannot open them.
        // A phone without a charge limit reports: start 0 %, stop 100 %.
        runCatching {
            val gc = File(root, "sys/devices/platform/google,charger").apply { mkdirs() }
            for ((n, v) in listOf("charge_start_level" to "0", "charge_stop_level" to "100"))
                File(gc, n).let { if (!it.isFile) it.writeText(v + "\n"); it.setReadable(true, false); it.setWritable(true, false) }
        }.onFailure { log("sysfs: cannot create the Pixel charger nodes: ${it.message}") }
        // Added for AEmulator Plus (2026-11-15): what system suspend (android.system.suspend-service) and libprocessgroup open
        // at start: /sys/power/wakeup_count and the suspend_stats counters (\\"error opening ...\\"), and the cpuset groups of
        // /dev/cpuset (\\"failed to open /dev/cpuset/foreground/tasks\\", once for each process put into the group).
        if (engine == Engine.N64) runCatching {
            val pw = File(root, "sys/power").apply { mkdirs() }
            File(pw, "wakeup_count").let { if (!it.isFile || it.readText().endsWith("\\n")) it.writeText("0\n"); it.setReadable(true, false); it.setWritable(true, false) }
            File(pw, "suspend_stats").apply { mkdirs() }.let { d ->
                for (n in listOf("success", "fail", "failed_freeze", "failed_prepare", "failed_suspend", "failed_suspend_late",
                    "failed_suspend_noirq", "failed_resume", "failed_resume_early", "failed_resume_noirq"))
                    File(d, n).let { if (!it.isFile) it.writeText("0\n") }
                for (n in listOf("last_failed_dev", "last_failed_step")) File(d, n).let { if (!it.isFile) it.writeText("\n") }
                File(d, "last_failed_errno").let { if (!it.isFile) it.writeText("0\n") }
            }
            for (g in listOf("", "foreground", "background", "top-app", "system-background", "restricted", "camera-daemon"))
                File(root, "dev/cpuset/$g").apply { mkdirs() }.let { d ->
                    for (n in listOf("tasks", "cgroup.procs")) File(d, n).let { f -> if (!f.exists()) f.createNewFile(); f.setReadable(true, false); f.setWritable(true, false) }
                    if (g.isNotEmpty()) File(d, "cpus").let { f -> if (!f.isFile) f.writeText("0-7\n") }
                    if (g.isNotEmpty()) File(d, "mems").let { f -> if (!f.isFile) f.writeText("0\n") }
                }
        }.onFailure { log("sysfs: cannot create the suspend / cpuset nodes: ${it.message}") }
        healthdRelativeSysfs(base)
        personalityNoop()
        hostPathAlias()
        parkNfc()
        mainStackMaps()
        val power = File(root, "sys/power").apply { mkdirs() }
        for (n in listOf("state", "wake_lock", "wake_unlock", "autosleep")) File(power, n).let { if (!it.isFile) it.createNewFile(); it.setWritable(true, false) }
        // Samsung's PowerManager.getSupportedFrequency() (DVFS) is read from /sys/power/cpufreq_table, highest frequency first.
        // Without a filled file it returns null and AudioService.<init> (newDVFSLock(.., getSupportedFrequency()[1], ..)) dies with
        // a NullPointerException: no audio service, then the keyboard, SystemUI and NotificationManagerService fail after it
        // and system_server goes down. An empty file (the scan below makes one when libhardware_legacy names it) is no better.
        runCatching {
            File(power, "cpufreq_table").let { f ->
                if (!f.isFile || f.length() == 0L) f.writeText("1512000 1242000 1026000 810000 594000 384000\n")
                f.setReadable(true, false); f.setWritable(true, false)
            }
        }.onFailure { log("sysfs: cannot create /sys/power/cpufreq_table: ${it.message}") }
        // узлы питания, которые открывает libhardware_legacy именно этой прошивки (Samsung: dvfslock_ctrl…):
        // если хоть один не откроется, библиотека считает экран выключенным и система не принимает касания
        runCatching {
            val lib = File(root, "system/lib/libhardware_legacy.so")
            if (lib.isFile) {
                val text = String(lib.readBytes(), Charsets.ISO_8859_1)
                for (m in Regex("/sys/(power|android_power)/[a-z_0-9]+").findAll(text)) {
                    val rel = m.value.removePrefix("/")
                    if (rel.contains("wait_for_fb")) continue // handled below
                    File(root, rel).let { f -> if (!f.exists()) { f.parentFile?.mkdirs(); f.createNewFile(); f.setWritable(true, false) } }
                }
            }
        }
        // SurfaceFlinger's DisplayEventThread loops sleep→wake: missing nodes make it spin at 100% CPU (EBADF).
        // wake answers at once; sleep is a FIFO with no writer, so the read blocks forever and the screen stays on.
        // Android 1.x–2.x look in /sys/android_power, later builds in /sys/power: serve both, otherwise SurfaceFlinger
        // logs "Couldn't open /sys/android_power/wait_for_fb_sleep or wait_for_fb_wake" and the screen stays black.
        val androidPower = File(root, "sys/android_power").apply { mkdirs() }
        // nodes of the original power.c, created even when the library scan above found nothing (stripped/odd builds)
        for (n in listOf("acquire_partial_wake_lock", "acquire_full_wake_lock", "release_wake_lock", "request_state"))
            File(androidPower, n).let { f -> runCatching { if (!f.exists()) f.createNewFile(); f.setReadable(true, false); f.setWritable(true, false) } }
        if (LegacyFirmware.isPreRelease(img.release)) preOnePowerNodes(androidPower)
        for (dir in listOf(power, androidPower)) runCatching {
            File(dir, "wait_for_fb_wake").let { if (!it.isFile) it.writeText("awake") }
            val sleep = File(dir, "wait_for_fb_sleep")
            if (!sleep.exists()) android.system.Os.mkfifo(sleep.absolutePath, "666".toInt(8))
        }
        // libsuspend with early suspend (4.2/4.3, Samsung's 4.4) waits in autosuspend_enable() for that sleep event
        // under PowerManagerService's lock: the first screen timeout hung system_server. A state node it cannot open
        // for writing makes it fall back to autosleep, which does not wait
        runCatching {
            val lib = File(root, "system/lib/libsuspend.so")
            if (lib.isFile && contains(lib, "wait_for_fb_sleep")) File(power, "state").setWritable(false, false)
        }
        // подсветка экрана: LightsService пишет сюда яркость
        val bl = File(root, "sys/class/leds/lcd-backlight").apply { mkdirs() }
        File(bl, "brightness").let { if (!it.isFile) it.writeText("255\n") }
        File(bl, "max_brightness").let { if (!it.isFile) it.writeText("255\n") }
        // Samsung's flip cover sensor (Galaxy S4/S5...): unreadable means "cover closed" to TouchWiz, and it hides
        // the status bar, the lock screen and recents behind the S View cover screen
        if (img.brand.equals("Samsung", true) || img.skin.contains("TouchWiz", true)) {
            val key = File(root, "sys/class/sec/sec_key").apply { mkdirs() }
            File(key, "hall_detect").let { if (!it.isFile) it.writeText("OPEN\n") }
        }
        lowMemoryKillerNodes()
        procNetNodes()
        javaIfInet6Redirect()
        settingsCpuinfoRedirect()
        cpuinfoAlias()
        launcherProximityGuard()
        systemWatchdogGuard()
        keyguardSecureGuard()
        mtkNativeCheckGuard()
        amsStartRunningGuard()
        dropGnssHal()
        libRsUploadGuard()
        tungstenLedNodes()
        tungstenLedInitPatch()
        tungstenLedCountPatch()
        idmeSysNodes()
    }

    /**
     * Amazon (Kindle Fire) firmware: idme.jar is on the boot class path, so every Dalvik process (zygote, and with it
     * app_process services such as aemu-bt and aemu-sensorhub) loads libidme.so. Its init fopen()s
     * /sys/class/mmc_host/mmc0/mmc0:0001/shift for writing and never checks the result: with no such node it goes on to use
     * the NULL FILE* and libc segfaults on `fp->_flags` (SIGSEGV addr 0xc, pc libc+0x19508), so zygote exits with 139 and
     * the system never comes up. qemu's -L prefix only redirects a path that exists in the tree, so give the library that
     * node, and every other /sys path it names, as plain world-writable files.
     */
    private fun idmeSysNodes() = runCatching {
        val libs = IDME_LIBS.map { File(root, it) }.filter { it.isFile }
        if (libs.isEmpty()) return@runCatching // not an Amazon firmware
        val paths = LinkedHashSet<String>().apply { add(IDME_SHIFT_NODE) }
        for (lib in libs) if (lib.length() < 20_000_000) paths += idmeSysPaths(lib.readBytes())
        for (path in idmeNodesToCreate(paths)) runCatching {
            val f = File(root, path.removePrefix("/"))
            if (f.exists()) { f.setReadable(true, false); f.setWritable(true, false); return@runCatching }
            f.parentFile?.let { dir ->
                dir.mkdirs()
                var d: File? = dir
                while (d != null && d != root && d.path.startsWith(root.path)) { d.setReadable(true, false); d.setExecutable(true, false); d = d.parentFile }
            }
            f.writeText("0\n")
            f.setReadable(true, false); f.setWritable(true, false)
            log("idme: placeholder sysfs node $path")
        }.onFailure { log("idme: cannot create $path: ${it.message}") }
    }.onFailure { log("idme: sysfs node scan failed: ${it.message}") }

    /**
     * Modified for AEmulator Plus (2026-11-19): the chip this boot reports, from the VM's SoC setting (see [SocProfiles]).
     * It used to be one fixed Tegra K1 ("Yellowstone") text for every firmware, next to the phone's real core count and a
     * fixed frequency table. Now /proc/cpuinfo, /sys/devices/soc0, the cpu and cpufreq nodes and the properties all come
     * from the same record.
     */
    /** guest path of the cpuinfo file libaemushim serves for /proc/cpuinfo (the same file the Tango Settings patch reads) */
    private val CPUINFO_ALIAS = "/data/.cpuinf"

    /**
     * Modified for AEmulator Plus (2026-12-08). The chip id to resolve. A chip the user picked (a preset or the custom chip) is always
     * used as it is. Only "Default" (blank, or the "host" an older version stored for the entry now called Default) is decided here: on a
     * MediaTek firmware the chip it is built for, because MediaTek's NativeCheck refuses any other maker; otherwise left blank (a Tango
     * image's Yellowstone, else the phone's own chip).
     */
    private fun chosenSoc(tango: Boolean): String {
        val set = img.settings.soc
        if (set.isNotEmpty() && set != SocProfiles.HOST) return set
        if (tango) return ""
        return SocProfiles.firmwareChipId(root).orEmpty()
    }

    internal val soc: SocResolved by lazy {
        val tango = SocProfiles.isTangoTree(root, img.model, img.name)
        // (a 64-bit kernel shows a 32-bit program the ARMv7-compatible layout of the file, a 64-bit one the AArch64 layout)
        val pick = chosenSoc(tango)
        val byDefault = img.settings.soc.isEmpty() || img.settings.soc == SocProfiles.HOST
        SocProfiles.resolve(pick, img.settings.socCustom, tango, !img.abi.contains("64"), img.api, SocHost)
            .also { log("soc: reporting ${it.label} (${it.cpuCount} cores${if (tango && byDefault) ", Project Tango default" else if (byDefault && pick.isNotEmpty()) ", Default: the chip this firmware is built for" else ""})") }
            .also {
                // Added for AEmulator Plus (2026-12-04): the host CPU's ARMv8.1 / 8.2 extensions, because an Android 17 tree is built for them
                HostKernel.version()?.let { k -> HostKernel.floorFor(img.api)?.let { f -> if (HostKernel.olderThan(k, f)) log("host kernel $k is older than the common kernel of Android ${img.api}: the 64-bit guest is shown $f (a kernel set in the VM settings always wins)") } }
                CpuInfo.isaSummary()?.let { isa ->
                    log("host CPU: $isa" + if (CpuInfo.lacksArmv82Atomics())
                        " - a firmware built for ARMv8.2 (Android 17 / HyperOS 4.0 is) has instructions this CPU lacks: the runner emulates them (slower; see dev/aemu-isa.log)" else "")
                }
            }
    }

    /** /proc/cpuinfo of the guest: it ends with the Hardware / Revision / Serial lines that Tango's Settings looks for. */
    private val GUEST_CPUINFO: String get() = soc.cpuinfo

    /**
     * Added for AEmulator Plus (2026-11-19). The disk the VM reports (VM settings > Storage): block device size and the eMMC / UFS
     * identity files. What an earlier choice made is cleared first; nothing is written for "default".
     */
    private fun storageNodes() = runCatching {
        val s = img.settings
        for (d in StorageSpoof.OWNED_DIRS) File(root, d).takeIf { it.exists() || isLink(it) }?.let { wipe(it) }
        val files = StorageSpoof.sysfs(StorageType.parse(s.storageType), s.storageGb)
        for ((rel, v) in files) runCatching {
            val f = File(root, rel)
            f.parentFile?.mkdirs()
            run { var d: File? = f.parentFile; while (d != null && d != root && d.path.startsWith(root.path)) { d.setReadable(true, false); d.setExecutable(true, false); d = d.parentFile } }
            f.writeText(v + "\n")
            Os.chmod(f.path, 0b110_100_100)
        }.onFailure { log("sysfs: cannot create /$rel: ${it.message}") }
        if (files.isNotEmpty()) log("storage: ${s.storageType.ifEmpty { "default type" }}, ${if (s.storageGb > 0) StorageSpoof.text(s.storageGb) else "host size"}")
    }.onFailure { log("storage: cannot write the disk nodes: ${it.message}") }

    /**
     * Added for AEmulator Plus (2026-12-07). The SD card the VM reports (VM settings > SD card): block device size and the card's
     * identity files (type, name, maker, serial, CSD / SCR). What an earlier choice made is cleared first; nothing is written for "off".
     */
    private fun sdNodes() = runCatching {
        val cfg = SdCardSpoof.config(img.settings)
        for (d in SdCardSpoof.OWNED_DIRS) File(root, d).takeIf { it.exists() || isLink(it) }?.let { wipe(it) }
        val files = SdCardSpoof.sysfs(cfg, img.id.hashCode())
        for ((rel, v) in files) runCatching {
            val f = File(root, rel)
            f.parentFile?.mkdirs()
            run { var d: File? = f.parentFile; while (d != null && d != root && d.path.startsWith(root.path)) { d.setReadable(true, false); d.setExecutable(true, false); d = d.parentFile } }
            f.writeText(v + "\n")
            Os.chmod(f.path, 0b110_100_100)
        }.onFailure { log("sysfs: cannot create /$rel: ${it.message}") }
        if (cfg != null) log("sdcard: ${SdCardSpoof.text(cfg.sizeMb)} ${cfg.kind.resolve(cfg.sizeMb).label}, ${cfg.brand.label} ${SdCardSpoof.productName(cfg)}")
    }.onFailure { log("sdcard: cannot write the card nodes: ${it.message}") }

    /**
     * Added for AEmulator Plus (2026-11-19). /sys/devices/soc0 of the chip the VM reports: family, machine, soc_id, revision
     * and serial_number, the attributes a kernel's soc_device gives. Files an earlier choice made and this one does not set are
     * removed. The phone's own serial_number is never copied. Real regular files, like every other node the guest reads here.
     */
    private fun socNodes() = runCatching {
        val dir = File(root, "sys/devices/soc0")
        val files = soc.soc0
        for (n in listOf("family", "machine", "soc_id", "revision", "serial_number")) if (n !in files) File(dir, n).takeIf { it.exists() || isLink(it) }?.let { wipe(it) }
        if (files.isEmpty()) { dir.delete(); return@runCatching }
        dir.mkdirs()
        run { var d: File? = dir; while (d != null && d != root && d.path.startsWith(root.path)) { d.setReadable(true, false); d.setExecutable(true, false); d = d.parentFile } }
        for ((n, v) in files) runCatching {
            val f = File(dir, n)
            if (isLink(f) || f.isDirectory) wipe(f)
            if (!f.isFile || f.readText() != v + "\n") f.writeText(v + "\n")
            Os.chmod(f.path, 0b110_100_100)
        }.onFailure { log("sysfs: cannot create /sys/devices/soc0/$n: ${it.message}") }
        log("soc: /sys/devices/soc0 has ${files.keys.joinToString(",")}")
    }.onFailure { log("soc: cannot write /sys/devices/soc0: ${it.message}") }

    /**
     * NetworkInterface.getByName() (Dalvik 4.x) opens /proc/net/if_inet6 for every interface; on this host the open
     * falls through to the real /proc and fails with EACCES, so the Nexus Q broker (IPUtils) gets a SocketException,
     * finds no loopback address and its thread dies (NPE in NetworkSetupSession.reloadNetworkState). BootReceiver
     * also reads /proc/version. Serve both from the tree.
     *
     * qemu's -L prefix only redirects a guest path when the file exists in the tree, so the nodes have to be real
     * regular files under real, traversable directories. A symlink or a directory left at one of these paths would
     * either send the write into the host /proc (EACCES, the guest keeps hitting the host file) or make the lookup
     * miss, so such leftovers are replaced. Modes are set explicitly instead of through File.setReadable(), and every
     * node is read back and logged, so run/aemu.log shows whether the stub is in place.
     */
    private fun procNetNodes() {
        val nodes = linkedMapOf(
            "proc/net/if_inet6" to "00000000000000000000000000000001 01 80 10 80       lo\n",
            "proc/version" to VmSettings.procVersion(img.settings),
            // Chinese "xhl" firmware: SpenService.checkVersion() writes to /proc/versioncheck, and Launcher.onCreate()
            // returns before setupViews() when that check fails, so onResume then dies on a null mWorkspace
            // (NullPointerException at Launcher.onResume, relaunched forever as the only HOME app)
            "proc/versioncheck" to "",
            // MediaTek netd opens the relative path "proc/cpuinfo" (GuestVm starts netd inside the guest root);
            // a missing file made fopen return NULL and netd crashed in feof(NULL) on every start
            "proc/cpuinfo" to GUEST_CPUINFO,
        )
        // nodes the guest writes to as well as reads
        val writable = setOf("proc/versioncheck")
        // directories the guest (a faked, non-owner uid) must be able to traverse: 0755
        for (rel in listOf("proc", "proc/net")) runCatching {
            val d = File(root, rel)
            if (isLink(d) || (d.exists() && !d.isDirectory)) wipe(d)
            if (!d.isDirectory && !d.mkdirs()) error("mkdirs failed")
            Os.chmod(d.path, 0b111_101_101)
        }.onFailure { log("procfs: cannot prepare /$rel: ${it.message}") }
        for ((rel, v) in nodes) runCatching {
            val f = File(root, rel)
            if (isLink(f) || f.isDirectory) wipe(f)
            f.parentFile?.mkdirs()
            if (!f.isFile || (rel !in writable && f.readText() != v)) f.writeText(v)
            // 0644: readable by any guest uid (0666 for the nodes the guest writes)
            Os.chmod(f.path, if (rel in writable) 0b110_110_110 else 0b110_100_100)
            val back = f.readText()
            val mode = Os.stat(f.path).st_mode and 0xfff
            if (rel !in writable && back != v) error("read-back mismatch (${back.length} bytes)")
            log("procfs: /$rel served from the tree (${Integer.toOctalString(mode)}, ${f.length()} bytes)")
        }.onFailure { log("procfs: cannot create /$rel: ${it.message}") }
    }

    /**
     * The real fix for the /proc/net/if_inet6 EACCES. Whatever qemu does with /proc paths, the guest's open of
     * /proc/net/if_inet6 still reached the host's /proc (EACCES) even with a correct tree file in place, so stop
     * depending on /proc: Dalvik's libcore has the path as a string constant, and the tree's /data is served like any
     * other tree file. [DexStringPatch] swaps the constant for /data/.aemu_ifinet, where the loopback line is put.
     * Dalvik (API 20 and below) only; ART has no such patchable constant.
     * Files patched: core.odex when the firmware has it; otherwise the dalvik-cache copy of core.jar's dex (so the
     * jar itself stays stock, which keeps delta OTAs and every other file's dependency data valid; on a deodexed
     * firmware the cache is created by the first boot, so the patch lands from the second boot on).
     * DeltaOta undoes the patch on a copy to match the OTA's source hashes, and this runs again at the next start.
     */
    private fun javaIfInet6Redirect() = runCatching {
        if (img.api > 20) return@runCatching
        val odex = File(root, "system/framework/core.odex").takeIf { it.isFile }
        val targets = if (odex != null) listOf(odex)
        else listOfNotNull(File(root, "data/dalvik-cache/system@framework@core.jar@classes.dex").takeIf { it.isFile })
        if (targets.isEmpty()) {
            if (File(root, "system/framework/core.jar").isFile) log("libcore: no core.odex or dalvik-cache copy yet; if_inet6 redirect follows after the first boot")
            return@runCatching
        }
        val node = File(root, "data/.aemu_ifinet")
        val text = "00000000000000000000000000000001 01 80 10 80       lo\n"
        node.parentFile?.mkdirs()
        if (isLink(node) || node.isDirectory) wipe(node)
        if (!node.isFile || node.readText() != text) node.writeText(text)
        Os.chmod(node.path, 0b110_100_100)
        for (f in targets) {
            val d = f.readBytes()
            when (DexStringPatch.apply(d)) {
                1 -> {
                    f.setWritable(true, true)
                    f.writeBytes(d)
                    log("libcore: ${f.name} now reads the interface list from /data/.aemu_ifinet")
                }
                0 -> {}
                else -> log("libcore: /proc/net/if_inet6 string not found in ${f.name}, left as is")
            }
        }
    }.onFailure { log("libcore: if_inet6 redirect failed: ${it.message}") }

    /**
     * Added for AEmulator Plus (2026-11-19): the cpuinfo of the reported chip for every program of a qemu-engine guest. qemu-user
     * serves the phone's own /proc/cpuinfo whatever the tree holds, so libaemushim answers an open of it from this file when
     * AEMU_CPUINFO names it (GuestRunner.env). Only a chip that was chosen is served: the host's own chip keeps the real file,
     * and a file left by an earlier choice is removed (unless the Tango Settings patch above still reads it).
     */
    private fun cpuinfoAlias() = runCatching {
        if (engine == Engine.N64) return@runCatching
        val node = File(root, CPUINFO_ALIAS.removePrefix("/"))
        if (soc.id == SocProfiles.HOST) {
            if (!settingsPatched && (node.exists() || isLink(node))) wipe(node)
            return@runCatching
        }
        node.parentFile?.mkdirs()
        if (isLink(node) || node.isDirectory) wipe(node)
        if (!node.isFile || node.readText() != GUEST_CPUINFO) node.writeText(GUEST_CPUINFO)
        Os.chmod(node.path, 0b110_100_100)
        log("soc: /proc/cpuinfo of the guest served from $CPUINFO_ALIAS (${soc.label})")
    }.onFailure { log("soc: cannot write $CPUINFO_ALIAS: ${it.message}") }

    private var settingsPatched = false

    /**
     * Tango Settings > About: DeviceInfoSettings.getFormattedTNHWRevision() takes a substring after indexOf() over
     * /proc/cpuinfo and dies with StringIndexOutOfBoundsException (index -1) because the host's arm64 cpuinfo has no
     * Hardware/Revision/Serial lines. A cpuinfo file in the tree is not served for /proc (qemu keeps reading the host's
     * file, as with if_inet6), so the path constant inside Settings' dex is swapped for /data/.cpuinf, which holds a
     * the cpuinfo of the reported chip ([GUEST_CPUINFO], Yellowstone by default on a Tango image). Settings only; on the engines whose
     * /proc is the phone's, other processes still see the phone's file.
     * Odex when the firmware has one, otherwise the dalvik-cache copy (created by the first boot).
     */
    private fun settingsCpuinfoRedirect() = runCatching {
        if (img.api > 20) return@runCatching
        val targets = listOf(
            "system/priv-app/Settings.odex", "system/app/Settings.odex",
            "data/dalvik-cache/system@priv-app@Settings.apk@classes.dex",
            "data/dalvik-cache/system@app@Settings.apk@classes.dex",
        ).map { File(root, it) }.filter { it.isFile }
        if (targets.isEmpty()) return@runCatching
        settingsPatched = true
        val node = File(root, "data/.cpuinf")
        node.parentFile?.mkdirs()
        if (isLink(node) || node.isDirectory) wipe(node)
        if (!node.isFile || node.readText() != GUEST_CPUINFO) node.writeText(GUEST_CPUINFO)
        Os.chmod(node.path, 0b110_100_100)
        for (f in targets) {
            val d = f.readBytes()
            when (DexStringPatch.apply(d, "/proc/cpuinfo", "/data/.cpuinf")) {
                1 -> { f.setWritable(true, true); f.writeBytes(d); settingsPatched = true; log("settings: ${f.name} now reads cpuinfo from /data/.cpuinf") }
                0 -> {}
                else -> log("settings: /proc/cpuinfo string not found in ${f.name}, left as is")
            }
        }
    }.onFailure { log("settings: cpuinfo redirect failed: ${it.message}") }

    /**
     * The GNSS HAL is not run (see GuestVm.startService), so its manifest entries (android.hardware.gnss, also the
     * vendor.qti.gnss ones) are removed: a declared HAL that never registers makes system_server wait for it
     * ("Waited one second for android.hardware.gnss.IGnss/default"). The original files are kept once in system/.aemu-vintf-orig.
     *
     * Added for AEmulator Plus (2026-11-28): the same for the Context Hub HAL (android.hardware.contexthub, the board's
     * android.hardware.contexthub-service.qmi, vendor.contexthub-default). It needs the sensor hub / QMI hardware and is not
     * run, but the firmware's odm manifest declares it, so ContextHubSystemService.onBootPhase(PHASE_SYSTEM_SERVICES_READY)
     * waits for IContextHub/default on system_server's main thread ("Waited one second for android.hardware.contexthub.
     * IContextHub/default" over and over), the Watchdog kills system_server after 65 s ("Blocked in handler on main thread
     * (main)") and zygote follows it with exit code 137 (SIGKILL: zygote kills itself when system_server dies). Without the
     * declaration the service starts with no hub.
     */
    private fun dropGnssHal() = runCatching {
        val hal = Regex("[ \\t]*<hal\\b[^>]*>.*?</hal>[ \\t]*\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
        val name = Regex("<name>\\s*([^<\\s]+)\\s*</name>")
        val origDir = File(root, "system/.aemu-vintf-orig")
        val files = listOf("vendor/etc/vintf/manifest.xml", "vendor/manifest.xml", "system/vendor/manifest.xml",
            "system/vendor/etc/vintf/manifest.xml", "odm/etc/vintf/manifest.xml").map { File(root, it) } +
            listOf("vendor/etc/vintf/manifest", "system/vendor/etc/vintf/manifest", "odm/etc/vintf/manifest").flatMap { d ->
                File(root, d).listFiles()?.filter { it.name.endsWith(".xml") }.orEmpty()
            }
        // Modified 2026-12-08: with the emulated GNSS receiver installed (installGnssService) its declaration is ours and stays
        val ownGnss = listOf(GpsEmu.HIDL_BIN, GpsEmu.AIDL_BIN).any { File(root, "vendor/bin/hw/$it").isFile && File(root, "vendor/etc/init/$it.rc").isFile }
        val seen = HashSet<String>()
        for (f in files) {
            if (!f.isFile || !seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) continue
            if (ownGnss && f == gnssFragment) continue
            val text = runCatching { f.readText() }.getOrNull() ?: continue
            if ("contexthub" !in text && (ownGnss || "gnss" !in text)) continue
            val removed = ArrayList<String>()
            val out = hal.replace(text) { m ->
                val n = name.find(m.value)?.groupValues?.get(1)
                if (n != null && (!ownGnss && (n == "android.hardware.gnss" || n.contains(".gnss")) ||
                        n == "android.hardware.contexthub" || n.contains(".contexthub"))) { removed += n; "" } else m.value
            }
            if (removed.isEmpty()) continue
            runCatching {
                backupOnce(f, File(origDir, f.relativeTo(root).path.replace('/', '#')))
                f.setWritable(true); f.writeText(out)
                log("${f.relativeTo(root).path}: GNSS / Context Hub HAL dropped: ${removed.distinct().joinToString()}")
            }.onFailure { log("${f.name}: GNSS / Context Hub HAL not dropped: ${it.message}") }
        }
    }.onFailure { log("gnss: manifest check failed: ${it.message}") }

    /**
     * Added for AEmulator Plus (2026-10-28). Android 14+, opt-in ([VmSettings.disableWatchdog]): [WatchdogPatch] makes
     * system_server's Watchdog thread return at once, so a boot that is slower than the Watchdog's 60 s limit (qemu, runtime
     * kept interpreter-only) is not killed in PermissionPolicyService.synchronizePermissionsAndAppOpsForUser. Runs at every
     * start (idempotent). The stock jar is kept once as system/.aemu-parked/system#framework#services.jar.orig and is the only
     * thing a patched jar is ever derived from: with the option off the stock jar is put back, with it on the jar must be the
     * stock one plus this patch and nothing else (an earlier build that also edited LockSettingsService in the same jar is
     * undone that way). The firmware's services.odex/.vdex do not match a patched jar's dex and are ignored by the runtime.
     */
    private fun systemWatchdogGuard() = runCatching {
        val jar = listOf("system/framework/services.jar", "system/system/framework/services.jar")
            .map { File(root, it) }.firstOrNull { it.isFile }
        val backup = File(root, "system/.aemu-parked/system#framework#services.jar.orig")
        // Both patches: Android 14+, opt-in "disable watchdog". Permission-wait patch alone: Android 10-13, opt-in
        // "skip permission controller wait" (VmSettings.skipPermissionWait).
        val dog = img.api >= 34 && img.settings.disableWatchdog
        val perm = dog || (img.api in 29..33 && img.settings.skipPermissionWait)
        fun restoreStock(why: String) {
            backup.copyTo(jar!!, overwrite = true)
            Os.chmod(jar.path, 0b110_100_100)
            log("watchdog: $why, services.jar restored to the stock one")
        }
        if (!perm) {
            if (jar != null && backup.isFile && !backup.readBytes().contentEquals(jar.readBytes())) restoreStock("option is off")
            if (Dex2oatSkip.uninstall(root)) log("dex2oat: original binaries put back")
            return@runCatching
        }
        if (jar == null) { log("watchdog: no system/framework/services.jar to patch"); return@runCatching }
        if (backup.isFile && !WatchdogPatch.isStockPlusPatch(jar, backup, dog, perm)) restoreStock("the jar was edited by something else")
        val r = WatchdogPatch.patchJar(jar, backup) { WatchdogPatch.patchDex(it, dog, perm) }
        val what = if (dog) "system_server's Watchdog thread now ends at once (a real deadlock is no longer recovered by a restart) and the boot no longer waits for the permission controller's default grants"
            else "the boot no longer waits for the permission controller's default grants (PermissionPolicyService.grantOrUpgradeDefaultRuntimePermissionsIfNeeded returns at once)"
        when (r.outcome) {
            WatchdogPatch.Outcome.PATCHED -> {
                Os.chmod(jar.path, 0b110_100_100)
                log("watchdog: services.jar patched, $what")
            }
            WatchdogPatch.Outcome.ALREADY -> log("watchdog: services.jar is already patched")
            WatchdogPatch.Outcome.ABSENT -> log("watchdog: the classes to patch were not found in services.jar, left as is")
            WatchdogPatch.Outcome.UNEXPECTED -> log("watchdog: services.jar has the classes, but not the code this patch knows (${r.detail}), left as is")
        }
        // 10-13: zygote has installd compile the jar when its checksum no longer matches the firmware's odex; under the
        // translator that dex2oat fails (out of memory, SEGV). Not run for a patched jar (see [Dex2oatSkip]).
        val patched = r.outcome == WatchdogPatch.Outcome.PATCHED || r.outcome == WatchdogPatch.Outcome.ALREADY
        if (img.api in 29..33) {
            if (patched) { if (Dex2oatSkip.install(root)) log("dex2oat: wrapper refuses to compile the patched services.jar") }
            else if (Dex2oatSkip.uninstall(root)) log("dex2oat: original binaries put back")
        }
    }.onFailure { log("watchdog: services.jar patch failed: ${it.message}") }

    /**
     * Added for AEmulator Plus (2026-11-05). Android 4.x only: [KeyguardSecurePatch] makes KeyguardServiceWrapper.isSecure(),
     * isShowing() and isShowingAndNotHidden() return false without the binder call to SystemUI that deadlocks against the
     * ActivityManagerService lock (in systemReady, and later in activityPaused -> resumeHomeActivity -> window layout ->
     * PhoneWindowManager.needHideTrayBar; the Watchdog then kills system_server, zygote exits with 137, black screen). Runs at every start
     * (idempotent). The stock jar is kept once as system/.aemu-parked/system#framework#android.policy.jar.orig and a patched
     * jar is only ever derived from it; if the jar was edited by something else the stock one is put back first.
     */
    private fun keyguardSecureGuard() = runCatching {
        if (img.api > 20) return@runCatching
        val jar = listOf("system/framework/android.policy.jar", "system/system/framework/android.policy.jar")
            .map { File(root, it) }.firstOrNull { it.isFile } ?: return@runCatching
        val backup = File(root, "system/.aemu-parked/system#framework#android.policy.jar.orig")
        if (backup.isFile && !KeyguardSecurePatch.isStockPlusPatch(jar, backup)) {
            backup.copyTo(jar, overwrite = true)
            Os.chmod(jar.path, 0b110_100_100)
            log("keyguard: the jar was edited by something else, android.policy.jar restored to the stock one")
        }
        val r = KeyguardSecurePatch.patchJar(jar, backup)
        when (r.outcome) {
            WatchdogPatch.Outcome.PATCHED -> {
                Os.chmod(jar.path, 0b110_100_100)
                log("keyguard: android.policy.jar patched, KeyguardServiceWrapper.isSecure()/isShowing() no longer call SystemUI while the ActivityManager lock is held")
            }
            WatchdogPatch.Outcome.ALREADY -> log("keyguard: android.policy.jar is already patched")
            WatchdogPatch.Outcome.ABSENT -> {}
            WatchdogPatch.Outcome.UNEXPECTED -> log("keyguard: android.policy.jar has KeyguardServiceWrapper, but not the code this patch knows (${r.detail}), left as is")
        }
    }.onFailure { log("keyguard: android.policy.jar patch failed: ${it.message}") }

    /**
     * Added for AEmulator Plus (2026-11-17). Pre-1.0 "m3-rcNN" builds only: [AmsStartRunningPatch] makes the m3
     * ActivityManagerService behave as if startRunning(null, null, null, null) had been called, so that systemReady() runs
     * (after the WindowManager's and the PowerManager's) and the home activity is resumed. Without it the boot never leaves
     * the animation: m3's libutils wants binder protocol 5, the translator answers 7, so /system/bin/runtime runs the system
     * server in its own VM, AndroidRuntime::start() never returns (DestroyJavaVM waits for the ServerThread) and runtime never
     * reaches its own startRunning call. Runs at every start (idempotent). The stock jar is kept once as
     * system/.aemu-parked/system#framework#framework.jar.orig and a patched jar is only ever derived from it; the dalvik-cache
     * copy of the jar's dex is dropped when the jar changes (the runtime optimizes it again on the next start).
     */
    private fun amsStartRunningGuard() = runCatching {
        if (!LegacyFirmware.isPreRelease(img.release) || !AmsStartRunningPatch.appliesTo(img.buildId)) return@runCatching
        val jar = listOf("system/framework/framework.jar", "system/javalib/framework.jar")
            .map { File(root, it) }.firstOrNull { it.isFile } ?: return@runCatching
        val backup = File(root, "system/.aemu-parked/system#framework#framework.jar.orig")
        val cache = File(root, "data/dalvik-cache/system@framework@framework.jar@classes.dex")
        if (backup.isFile && !AmsStartRunningPatch.isStockPlusPatch(jar, backup)) {
            backup.copyTo(jar, overwrite = true)
            Os.chmod(jar.path, 0b110_100_100)
            cache.delete()
            log("ams: framework.jar was edited by something else, restored to the stock one")
        }
        val r = AmsStartRunningPatch.patchJar(jar, backup)
        when (r.outcome) {
            WatchdogPatch.Outcome.PATCHED -> {
                Os.chmod(jar.path, 0b110_100_100)
                cache.delete()
                log("ams: framework.jar patched, ActivityManagerService no longer waits for startRunning() (the native runtime never gets to it without binder) and resumes the home activity")
            }
            WatchdogPatch.Outcome.ALREADY -> log("ams: framework.jar is already patched")
            WatchdogPatch.Outcome.ABSENT -> {}
            WatchdogPatch.Outcome.UNEXPECTED -> log("ams: framework.jar has the ActivityManagerService, but not the code this patch knows (${r.detail}), left as is")
        }
    }.onFailure { log("ams: framework.jar patch failed: ${it.message}") }

    /**
     * Pre-1.0 "m3-rcNN" builds only. Without binder (see [AmsStartRunningPatch]) every app process is a thread of the
     * runtime, and ActivityManagerService.bindService() cannot find the ProcessRecord of a caller that is still inside
     * handleBindApplication(). com.google.process.content installs GoogleAccountsProvider there; its onCreate() builds an
     * AccountMonitor that binds GoogleLoginService, gets "Unable to find app for caller" and throws ("not clear why the
     * binService failed, but if it does we are dead in the water"). That thread dies with the MediaScannerReceiver of
     * BOOT_COMPLETED in it, nothing reports the death, and the home activity's idle / pause and the broadcast time out
     * (about 10 s each). GoogleAppsProvider.apk is set aside in /system/.aemu-parked so the provider is never installed
     * (the runtime's "Prepping" list already tolerates missing apks). Same mechanism as disableStallingPackages().
     */
    private fun m3AccountProviderGuard() = runCatching {
        if (!LegacyFirmware.isPreRelease(img.release) || !AmsStartRunningPatch.appliesTo(img.buildId)) return@runCatching
        val parked = File(root, "system/.aemu-parked").apply { mkdirs() }
        var moved = 0
        for (dir in listOf("system/app", "system/priv-app")) {
            val apk = File(root, "$dir/GoogleAppsProvider.apk")
            for (f in listOf(apk, File(apk.path.removeSuffix(".apk") + ".odex"))) {
                if (!f.isFile) continue
                val dst = File(parked, f.relativeTo(root).path.replace('/', '#'))
                if (dst.exists()) dst.delete()
                if (f.renameTo(dst)) { moved++; log("m3 account provider guard: parked ${f.name}") }
                else log("m3 account provider guard: could not park ${f.name}")
            }
        }
        if (moved == 0) log("m3 account provider guard: GoogleAppsProvider.apk not in the tree (already parked or absent)")
        else File(root, "data/dalvik-cache").listFiles()?.filter { it.name.contains("GoogleAppsProvider") }?.forEach { it.delete() }
    }.onFailure { log("m3 account provider guard failed: ${it.message}") }

    /**
     * "xhl" firmware (NDLauncher): Launcher.onCreate() ends with getSensorList(TYPE_PROXIMITY).get(0), and the guest's
     * sensor HAL has no proximity sensor, so the list is empty and the launcher dies with IndexOutOfBoundsException
     * (Launcher.java:765) on every start; the system relaunches it forever as the only HOME app. [LauncherProximityPatch]
     * makes that lookup tolerate an empty list (onResume/onPause already skip a null sensor).
     * Odex when the firmware has one, otherwise the dalvik-cache copy (created by the first boot). Launcher apps whose
     * dex lacks the lookup are not touched, and nothing is logged for them.
     */
    private fun launcherProximityGuard() = runCatching {
        if (img.api > 20) return@runCatching
        val targets = ArrayList<File>()
        for (dir in listOf("system/app", "system/priv-app"))
            File(root, dir).listFiles()?.filterTo(targets) { it.isFile && it.name.endsWith(".odex") && it.name.contains("Launcher", true) }
        File(root, "data/dalvik-cache").listFiles()?.filterTo(targets) {
            it.isFile && it.name.contains("Launcher", true) && it.name.endsWith("@classes.dex")
        }
        for (f in targets) {
            val d = f.readBytes()
            when (LauncherProximityPatch.apply(d)) {
                LauncherProximityPatch.PATCHED -> {
                    f.setWritable(true, true); f.writeBytes(d)
                    log("launcher: ${f.name} no longer fails when the guest has no proximity sensor")
                }
                LauncherProximityPatch.UNEXPECTED -> log("launcher: ${f.name} looks up the proximity sensor, but not in the code this patch knows, left as is")
                else -> {}
            }
        }
    }.onFailure { log("launcher: proximity guard failed: ${it.message}") }

    /**
     * Eclair/Froyo libRS: Allocation::uploadToTexture() aborts (null write, SIGSEGV) when glGenTextures() gives no id, i.e.
     * when no GL context is current yet. The stock Launcher2 (AllAppsView) hits that when its first Surface has no window
     * (setSurface w h 0x0), so the launcher dies on every start and the system relaunches it forever.
     * [LibRsUploadPatch] makes that path return instead, as later AOSP does. Only Android 2.0/2.0.1/2.1 (API 5..7) images
     * that ship com.android.launcher2 as a system app are considered (the Droid and SDK images use the 2D launcher and
     * never reach this code); their libRS is searched for the assert (whatever the firmware build), and one without it
     * is left alone and not logged.
     */
    private fun libRsUploadGuard() = runCatching {
        if (!LibRsUploadPatch.eclairApi(img.api) || !LibRsUploadPatch.hasLauncher2(root)) return@runCatching
        for (dir in listOf("system/lib", "vendor/lib", "system/vendor/lib")) {
            val f = File(root, "$dir/libRS.so")
            if (!f.isFile || isLink(f)) continue
            val d = f.readBytes()
            val guard = LibRsUploadPatch.apply(d)
            val defer = LibRsDeferPatch.apply(d)
            if (guard == LibRsUploadPatch.PATCHED || defer == LibRsDeferPatch.PATCHED) { f.setWritable(true, true); f.writeBytes(d) }
            if (guard == LibRsUploadPatch.PATCHED) log("RenderScript: ${f.name} no longer aborts when a texture is uploaded without a GL context")
            if (guard == LibRsUploadPatch.UNEXPECTED) log("RenderScript: ${f.name} has the texture-upload assert, but not in the code this patch knows, left as is")
            if (defer == LibRsDeferPatch.PATCHED) log("RenderScript: ${f.name} defers texture and buffer uploads until the surface exists (Froyo-style)")
            if (defer == LibRsDeferPatch.UNEXPECTED) log("RenderScript: ${f.name} looks like Eclair's, but not in the code the deferred-upload patch knows, left as is")
        }
    }.onFailure { log("RenderScript: upload guard failed: ${it.message}") }

    /**
     * Nexus Q (Tungsten): LEDService's LEDController.nativeInit() opens the LED ring driver and throws
     * "LEDController nativeInit failed" when it can't, so the service crashes and is restarted every 5 s. The node
     * name lives in the native library, so scan the *led* libraries (system/lib, app-lib, and inside the LED/health
     * APKs) for /dev/ paths and give each a world-writable placeholder file so the open succeeds.
     */
    private fun tungstenLedNodes() = runCatching {
        val re = Regex("/dev/[A-Za-z0-9_./-]{2,40}")
        val found = LinkedHashSet<String>()
        fun scan(bytes: ByteArray) { for (m in re.findAll(String(bytes, Charsets.ISO_8859_1))) found += m.value.trimEnd('.', '/') }
        val libs = ArrayList<File>()
        for (d in listOf("system/lib", "data/app-lib", "data/data/com.google.tungsten.ledservice/lib", "system/app", "system/priv-app")) {
            File(root, d).walkTopDown().maxDepth(4).filter { it.isFile && it.name.contains("led", true) }.forEach { libs += it }
        }
        for (f in libs) {
            if (f.name.endsWith(".so")) scan(f.readBytes())
            else if (f.name.endsWith(".apk")) java.util.zip.ZipFile(f).use { z ->
                for (e in z.entries()) if (e.name.startsWith("lib/armeabi") && e.name.endsWith(".so") && e.name.contains("led", true))
                    scan(z.getInputStream(e).use { it.readBytes() })
            }
        }
        val skip = setOf("/dev/null", "/dev/zero", "/dev/log", "/dev/input", "/dev/socket", "/dev/graphics", "/dev/binder", "/dev/ashmem", "/dev/random", "/dev/urandom", "/dev/tty")
        for (path in found) {
            if (path in skip || path.startsWith("/dev/log/") || path.startsWith("/dev/socket/")) continue
            val f = File(root, path.removePrefix("/"))
            if (f.exists()) continue
            f.parentFile?.mkdirs()
            f.writeBytes(ByteArray(4096))
            f.setReadable(true, false); f.setWritable(true, false)
            log("tungsten: placeholder LED node $path")
        }
        if (found.isNotEmpty()) log("tungsten: /dev paths found in LED libs: ${found.joinToString()}")
    }.onFailure { log("tungsten: LED node scan failed: ${it.message}") }

    /** the little-endian 16-bit word at byte offset [at] of [r] (the Thumb halfword the Tungsten patches look at) */
    private fun hw(r: java.io.RandomAccessFile, at: Long): Int { r.seek(at); val a = r.read(); val b = r.read(); return a or (b shl 8) }

    /**
     * Nexus Q (Tungsten), the real cause of the LED crash loop: the /dev/leds placeholder makes open() succeed, but
     * TungstenLEDs::InitBuffer() then does ioctl(fd, 0x8001e206, &ledCount) on it. A regular file answers ENOTTY, so
     * InitBuffer returns -11, getInstance() logs "Failed to open handle to led driver or initBuffer", nativeInit throws
     * and the service dies and restarts. There is no LED driver to answer, so patch the Thumb code of InitBuffer:
     *   before: r1 = this+4; r4 = this; r0 = ioctl_wrapper(this, r1)      (bl, 4 bytes)
     *   after : r1 = 32;     r4 = this; this->ledCount(+4) = 32; r0 = 0
     * The rest (malloc of 3*(count+1) bytes for the RGB buffer, success return) stays untouched. 32 is the ring size
     * of the Nexus Q. Later ioctls (commit/set) keep failing with a logged error, which the JNI layer does not throw.
     */
    private fun tungstenLedInitPatch() = runCatching {
        val libs = ArrayList<File>()
        for (d in listOf("system/lib", "data/app-lib", "data/data/com.google.tungsten.ledservice/lib"))
            File(root, d).walkTopDown().maxDepth(4).filter { it.isFile && it.name == "libtungsten_led.so" }.forEach { libs += it }
        val name = "_ZN7android12TungstenLEDs10InitBufferEv"
        for (f in libs) {
            val sym = ElfPatch.symbols(f, setOf(name))?.get(name) ?: continue
            val off = sym and 0xffffffffffL
            java.io.RandomAccessFile(f, "rw").use { r ->
                if (hw(r, off) != 0xb510) { log("tungsten: InitBuffer prologue unexpected in ${f.name}, not patched"); return@use }
                if (hw(r, off + 2) == 0x2120) return@use // already patched
                // push {r4,lr}; adds r1,r0,#4; mov r4,r0; bl <ioctl wrapper>
                if (hw(r, off + 2) != 0x1d01 || hw(r, off + 4) != 0x4604 || hw(r, off + 6) != 0xf7ff || (hw(r, off + 8) and 0xd000) != 0xd000) {
                    log("tungsten: InitBuffer body unexpected in ${f.name}, not patched"); return@use
                }
                val patch = intArrayOf(0x2120, 0x4604, 0x7121, 0x2000) // movs r1,#32; mov r4,r0; strb r1,[r4,#4]; movs r0,#0
                r.seek(off + 2)
                for (h in patch) { r.write(h and 0xff); r.write(h shr 8) }
                log("tungsten: InitBuffer in ${f.name} no longer needs the LED ioctl (32 LEDs)")
            }
        }
    }.onFailure { log("tungsten: InitBuffer patch failed: ${it.message}") }

    /**
     * Second half of the Nexus Q LED fix. LEDService's JNI nativeInit() calls TungstenLEDs::getLedCount(&n) and
     * returns false (-> "LEDController nativeInit failed", crash loop) when it is non-zero. getLedCount is a thin
     * ioctl(fd, 0x8001e206, out) wrapper, which fails with ENOTTY on the /dev/leds placeholder file. Replace the
     * 8 bytes "ldr r0,[r0]; ldr r1,[pc,#8]; blx ioctl" with "movs r3,#32; strb r3,[r2]; movs r0,#0; nop", so it
     * reports 32 LEDs and success; the null-pointer check and the pop stay as they were.
     */
    private fun tungstenLedCountPatch() = runCatching {
        val libs = ArrayList<File>()
        for (d in listOf("system/lib", "data/app-lib", "data/data/com.google.tungsten.ledservice/lib"))
            File(root, d).walkTopDown().maxDepth(4).filter { it.isFile && it.name == "libtungsten_led.so" }.forEach { libs += it }
        val name = "_ZN7android12TungstenLEDs11getLedCountEPh"
        for (f in libs) {
            val off = (ElfPatch.symbols(f, setOf(name))?.get(name) ?: continue) and 0xffffffffffL
            java.io.RandomAccessFile(f, "rw").use { r ->
                if (hw(r, off + 12) == 0x2320) return@use // already patched
                // push {r4,lr}; mov r2,r1; cbnz r1; mvn r0,#21; b; ldr r0,[r0]; ldr r1,[pc,#8]; blx ioctl; pop
                if (hw(r, off) != 0xb510 || hw(r, off + 2) != 0x460a || hw(r, off + 4) != 0xb911 ||
                    hw(r, off + 12) != 0x6800 || hw(r, off + 14) != 0x4902 || hw(r, off + 16) != 0xf7ff) {
                    log("tungsten: getLedCount unexpected in ${f.name}, not patched"); return@use
                }
                r.seek(off + 12)
                for (h in intArrayOf(0x2320, 0x7013, 0x2000, 0xbf00)) { r.write(h and 0xff); r.write(h shr 8) }
                log("tungsten: getLedCount in ${f.name} reports 32 LEDs")
            }
        }
    }.onFailure { log("tungsten: getLedCount patch failed: ${it.message}") }

    /**
     * Some vendor ActivityManagers (Spreadtrum KitKat: ProcessList.updateOomLevels) read the kernel's
     * lowmemorykiller tunables and Integer.parseInt() them without checking for an empty read. The guest has
     * no such kernel module, so the read returned "" and system_server died with
     * "NumberFormatException: Invalid int: """, which looked like an endless reboot. Give those files
     * stock-shaped content (six oom_adj levels, minfree in 4 KB pages). Our GuestLmk does the real killing.
     */
    private fun lowMemoryKillerNodes() {
        val nodes = mapOf(
            "sys/module/lowmemorykiller/parameters/adj" to "0,1,2,4,9,15",
            "sys/module/lowmemorykiller/parameters/minfree" to "1536,2048,4096,5120,5632,6144",
            "proc/sys/vm/extra_free_kbytes" to "0",
        )
        for ((rel, v) in nodes) runCatching {
            val f = File(root, rel)
            if (!f.isFile || f.length() == 0L) {
                f.parentFile?.mkdirs()
                f.writeText(v + "\n")
            }
            f.setReadable(true, false)
            f.setWritable(true, false)
        }.onFailure { log("sysfs: cannot create /$rel: ${it.message}") }
    }

    /**
     * Своя таблица монтирования: прошивки (Samsung /efs, /preload…) читают /proc/mounts и, не найдя
     * раздел, пытаются смонтировать его сами — а seccomp телефона убивает за mount(). qemu отдаёт
     * гостю файлы из дерева поверх хостовых, поэтому root/proc/mounts видится как настоящий.
     */
    private fun makeProcMounts() {
        val mounts = LinkedHashMap<String, String>() // точка → строка
        fun add(dev: String, point: String, type: String, opts: String) { mounts.putIfAbsent(point, "$dev $point $type $opts 0 0") }
        add("rootfs", "/", "rootfs", "ro,relatime")
        add("tmpfs", "/dev", "tmpfs", "rw,nosuid,relatime,mode=755")
        add("devpts", "/dev/pts", "devpts", "rw,relatime,mode=600")
        add("proc", "/proc", "proc", "rw,relatime")
        add("sysfs", "/sys", "sysfs", "rw,relatime")
        add("none", "/acct", "cgroup", "rw,relatime,cpuacct")
        add("tmpfs", "/mnt/asec", "tmpfs", "rw,relatime,mode=755,gid=1000")
        add("tmpfs", "/mnt/obb", "tmpfs", "rw,relatime,mode=755,gid=1000")
        add("/dev/block/platform/aemu/by-name/system", "/system", "ext4", "ro,relatime")
        add("/dev/block/platform/aemu/by-name/userdata", "/data", "ext4", "rw,nosuid,nodev,noatime")
        add("/dev/block/platform/aemu/by-name/cache", "/cache", "ext4", "rw,nosuid,nodev,noatime")
        // точки монтирования из init*.rc и fstab прошивки
        val rcs = (root.listFiles()?.filter { it.isFile && (it.name.endsWith(".rc") || it.name.startsWith("fstab")) } ?: emptyList()) +
            listOfNotNull(File(root, "system/etc/vold.fstab").takeIf { it.isFile })
        for (f in rcs) runCatching {
            for (raw in f.readLines()) {
                val t = raw.trim().split(Regex("\\s+"))
                if (t.isEmpty() || t[0].startsWith("#")) continue
                when {
                    t[0] == "mount" && t.size >= 4 -> {
                        val point = t[3]
                        if (point.startsWith("/") && point != "/" && !point.startsWith("/proc") && !point.startsWith("/sys") && !point.startsWith("/dev"))
                            add(t[2].substringBefore('@').ifEmpty { "none" }, point, t[1], if (point == "/system") "ro,relatime" else "rw,relatime")
                    }
                    f.name.startsWith("fstab") && t.size >= 3 && t[0].startsWith("/dev") && t[1].startsWith("/") ->
                        add(t[0], t[1], t[2], "rw,relatime")
                }
            }
        }
        // карта памяти видна «смонтированной»
        add("/dev/block/vold/179:1", img.sdcardPath, "vfat", "rw,dirsync,nosuid,nodev,noexec,relatime,uid=1000,gid=1015,fmask=0702,dmask=0702")
        // system-as-root spoof (TrebleSpoof): done after the rc files are read, so none of them adds /system back
        if (TrebleSpoof.sarProps(img.api, img.settings.spoofSar).isNotEmpty()) TrebleSpoof.sarMounts(mounts)
        for (p in mounts.keys) if (p != "/" && !p.startsWith("/proc") && !p.startsWith("/sys") && !p.startsWith("/dev")) File(root, p.trimStart('/')).mkdirs()
        val f = File(root, "proc/mounts")
        f.parentFile?.mkdirs()
        val text = mounts.values.joinToString("\n", postfix = "\n")
        if (f.takeIf { it.isFile }?.readText() != text) f.writeText(text)
    }

    /** DNS fallback for native binaries, web engines and tools: /etc/resolv.conf and /system/etc/resolv.conf */
    /**
     * Old firmwares lack today's root certificates (ISRG, GlobalSign R46…): HTTPS sites failed with
     * CERT_AUTHORITY_INVALID (-202). The phone's own roots are added; the names are the same subject_hash_old.N.
     */
    private fun caCerts() = runCatching {
        val dst = File(root, "system/etc/security/cacerts")
        if (!dst.isDirectory) return@runCatching
        val src = listOf("/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts").map(::File).firstOrNull { it.isDirectory } ?: return@runCatching
        val have = dst.listFiles().orEmpty().mapNotNull { runCatching { it.readText() }.getOrNull() }.toHashSet()
        var added = 0
        for (f in src.listFiles().orEmpty()) {
            val text = runCatching { f.readText() }.getOrNull() ?: continue
            if (text in have) continue
            val hash = f.name.substringBefore('.')
            val out = (0..9).map { File(dst, "$hash.$it") }.firstOrNull { !it.exists() } ?: continue
            out.writeText(text); out.setReadable(true, false); have += text; added++
        }
        if (added > 0) log("certificates: $added roots added from the phone")
    }

    private fun resolvConf() {
        val conf = "nameserver 8.8.8.8\nnameserver 1.1.1.1\nnameserver 9.9.9.9\n"
        runCatching {
            val f1 = File(root, "system/etc/resolv.conf")
            f1.parentFile?.mkdirs()
            if (!f1.exists() || f1.length() == 0L) f1.writeText(conf)
            val f2 = File(root, "etc/resolv.conf")
            f2.parentFile?.mkdirs()
            if (!f2.exists() || f2.length() == 0L) f2.writeText(conf)
        }
    }

    /**
     * Звук обслуживает наш HAL (один выход на динамик, 48 кГц), поэтому audio_policy.conf пишем
     * канонический: лишние выходы прошивок (hdmi с dynamic-параметрами, deep_buffer, a2dp, usb)
     * заставляют audio_policy спрашивать у HAL то, чего он не знает, и mediaserver падает.
     */
    private fun audioPolicy() {
        val cur = File(root, "system/etc/audio_policy.conf")
        val rom = File(root, "system/etc/audio_policy.conf.rom")
        if (!cur.isFile && !rom.isFile && img.api < 16) return
        runCatching {
            if (cur.isFile && !rom.isFile) cur.copyTo(rom)
            val text = """
                |# создано AEmulator: единственный модуль — звуковой HAL эмулятора
                |global_configuration {
                |  attached_output_devices AUDIO_DEVICE_OUT_SPEAKER
                |  default_output_device AUDIO_DEVICE_OUT_SPEAKER
                |  attached_input_devices AUDIO_DEVICE_IN_BUILTIN_MIC
                |}
                |
                |audio_hw_modules {
                |  primary {
                |    outputs {
                |      primary {
                |        sampling_rates 48000
                |        channel_masks AUDIO_CHANNEL_OUT_STEREO
                |        formats AUDIO_FORMAT_PCM_16_BIT
                |        devices AUDIO_DEVICE_OUT_SPEAKER
                |        flags AUDIO_OUTPUT_FLAG_PRIMARY
                |      }
                |    }
                |    inputs {
                |      primary {
                |        sampling_rates 8000|16000|44100|48000
                |        channel_masks AUDIO_CHANNEL_IN_MONO|AUDIO_CHANNEL_IN_STEREO
                |        formats AUDIO_FORMAT_PCM_16_BIT
                |        devices AUDIO_DEVICE_IN_BUILTIN_MIC
                |      }
                |    }
                |  }
                |}
                |""".trimMargin()
            if (cur.takeIf { it.isFile }?.readText() != text) cur.writeText(text)
        }.onFailure { log("audio: failed to write audio_policy.conf: ${it.message}") }
        // 8.0+ reads audio_policy_configuration.xml (odm, vendor, then system) and never the .conf: a phone's one
        // (deep buffer, offload, voice ports) makes the policy ask the engine's HAL for streams it cannot open, and
        // audioserver dies on the first sound. The same single output goes to vendor/etc, read before system/etc.
        val xml = File(root, "vendor/etc/audio_policy_configuration.xml")
        if (img.engine == Engine.N64 && kernel.audioPolicyXml && File(root, "system/etc/audio_policy_configuration.xml").isFile && File(root, "vendor/etc").isDirectory) runCatching {
            val own = File(root, "system/.aemu-parked/vendor#etc#audio_policy_configuration.xml")
            if (xml.isFile && !own.exists() && !xml.readText().contains("AEmulator")) { own.parentFile?.mkdirs(); xml.renameTo(own) }
            val text = """
                |<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                |<!-- AEmulator: the one module is the engine's audio HAL -->
                |<audioPolicyConfiguration version="1.0" xmlns:xi="http://www.w3.org/2001/XInclude">
                |    <globalConfiguration speaker_drc_enabled="false"/>
                |    <modules>
                |        <module name="primary" halVersion="2.0">
                |            <attachedDevices>
                |                <item>Speaker</item>
                |                <item>Built-In Mic</item>
                |            </attachedDevices>
                |            <defaultOutputDevice>Speaker</defaultOutputDevice>
                |            <mixPorts>
                |                <mixPort name="primary output" role="source" flags="AUDIO_OUTPUT_FLAG_PRIMARY">
                |                    <profile name="" format="AUDIO_FORMAT_PCM_16_BIT" samplingRates="48000" channelMasks="AUDIO_CHANNEL_OUT_STEREO"/>
                |                </mixPort>
                |                <mixPort name="primary input" role="sink">
                |                    <profile name="" format="AUDIO_FORMAT_PCM_16_BIT" samplingRates="8000,16000,44100,48000" channelMasks="AUDIO_CHANNEL_IN_MONO,AUDIO_CHANNEL_IN_STEREO"/>
                |                </mixPort>
                |            </mixPorts>
                |            <devicePorts>
                |                <devicePort tagName="Speaker" type="AUDIO_DEVICE_OUT_SPEAKER" role="sink"/>
                |                <devicePort tagName="Built-In Mic" type="AUDIO_DEVICE_IN_BUILTIN_MIC" role="source"/>
                |            </devicePorts>
                |            <routes>
                |                <route type="mix" sink="Speaker" sources="primary output"/>
                |                <route type="mix" sink="primary input" sources="Built-In Mic"/>
                |            </routes>
                |        </module>
                |    </modules>
                |    <xi:include href="/system/etc/audio_policy_volumes_drc.xml"/>
                |    <xi:include href="/system/etc/default_volume_tables.xml"/>
                |</audioPolicyConfiguration>
                |""".trimMargin()
            if (xml.takeIf { it.isFile }?.readText() != text) { xml.writeText(text); xml.setReadable(true, false) }
        }.onFailure { log("audio: failed to write audio_policy_configuration.xml: ${it.message}") }
        // AudioFlinger reads vendor/etc/audio_effects.conf before the system one. A vendor's list adds effects for its own
        // amplifier and DSP (Motorola's speaker protection crashed 7.1's audioserver on a null calibration, so AudioFlinger
        // was never published); the engine's HAL is a plain speaker, so the system's AOSP effects are used instead.
        val fx = File(root, "vendor/etc/audio_effects.conf")
        if (img.engine != Engine.N64 && fx.isFile && File(root, "system/etc/audio_effects.conf").isFile) runCatching {
            val own = File(root, "system/.aemu-parked/vendor#etc#audio_effects.conf")
            own.parentFile?.mkdirs()
            if (fx.renameTo(own)) log("audio: vendor audio_effects.conf parked, AOSP effects used")
        }
    }

    /**
     * Added for AEmulator Plus (2026-11-21). Samsung's effects list (vendor/etc/audio_effects.xml, which includes
     * audio_effects_sec.xml) names Samsung's own effect libraries (libmysound, libmyspace, libaudiosaplus_sec,
     * libsamsungSoundbooster_plus, libLifevibes_*, libplaybackrecorder, libgearvr). On the phone the audio HAL is a 32-bit program
     * and finds them in vendor/lib/soundfx; the engine's audio host is 64-bit and vendor/lib64/soundfx has only the AOSP ones.
     * Its effects factory logged "Could not find library in effect directories" / "Could not find library mysound to load effect
     * dha libsw" for every one of them and the HAL service died (exit code 139) at once, with audioserver going down with it
     * ("HAL server crashed, audio server is restarting"), over and over: Galaxy S7 (SM-G930F) on 9, no sound at all.
     * A list that names a library this tree does not have is replaced by the AOSP list (bundle, reverb, visualizer, downmix,
     * loudness enhancer, pre-processing) cut down to the libraries that are there; the firmware's file is kept in
     * system/.aemu-parked. A list whose libraries are all there (a board that brings its own 64-bit audio HAL and effects) is
     * left alone.
     */
    private fun engineAudioEffects() {
        if (engine != Engine.N64 || !kernel.treble) return
        val mark = "aemu: effects list generated"
        val libDirs = listOf("vendor/lib64/soundfx", "system/vendor/lib64/soundfx", "odm/lib64/soundfx", "system/lib64/soundfx")
        fun haveLib(name: String) = libDirs.any { File(root, "$it/$name").isFile }
        // (library name, file, effects of it as name to uuid: the ones of AOSP's frameworks/av/media/libeffects/data/audio_effects.xml)
        val aosp = listOf(
            Triple("bundle", "libbundlewrapper.so", listOf("bassboost" to "8631f300-72e2-11df-b57e-0002a5d5c51b",
                "virtualizer" to "1d4033c0-8557-11df-9f2d-0002a5d5c51b", "equalizer" to "ce772f20-847d-11df-bb17-0002a5d5c51b",
                "volume" to "119341a0-8469-11df-81f9-0002a5d5c51b")),
            Triple("reverb", "libreverbwrapper.so", listOf("reverb_env_aux" to "4a387fc0-8ab3-11df-8bad-0002a5d5c51b",
                "reverb_env_ins" to "c7a511a0-a3bb-11df-860e-0002a5d5c51b", "reverb_pre_aux" to "f29a1400-a3bb-11df-8ddc-0002a5d5c51b",
                "reverb_pre_ins" to "172cdf00-a3bc-11df-a72f-0002a5d5c51b")),
            Triple("visualizer_sw", "libvisualizer.so", listOf("visualizer" to "d069d9e0-8329-11df-9168-0002a5d5c51b")),
            Triple("downmix", "libdownmix.so", listOf("downmix" to "93f04452-e4fe-41cc-91f9-e475b6d1d69f")),
            Triple("loudness_enhancer", "libldnhncr.so", listOf("loudness_enhancer" to "fa415329-2034-4bea-b5dc-5b381c8d1e2c")),
            Triple("pre_processing", "libaudiopreprocessing.so", listOf("agc" to "aa8130e0-66fc-11e0-bad0-0002a5d5c51b",
                "aec" to "bb392ec0-8d4d-11e0-a896-0002a5d5c51b", "ns" to "c06c8400-8e06-11e0-9cb6-0002a5d5c51b")))
        val present = aosp.filter { haveLib(it.second) }
        val generated = buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<!-- $mark by AEmulator: AOSP's list, only the libraries this tree has -->\n")
            append("<audio_effects_conf version=\"2.0\" xmlns=\"http://schemas.android.com/audio/audio_effects_conf/v2_0\">\n")
            append("    <libraries>\n")
            for (l in present) append("        <library name=\"${l.first}\" path=\"${l.second}\"/>\n")
            append("    </libraries>\n")
            append("    <effects>\n")
            for (l in present) for ((n, u) in l.third) append("        <effect name=\"$n\" library=\"${l.first}\" uuid=\"$u\"/>\n")
            append("    </effects>\n")
            append("</audio_effects_conf>\n")
        }
        val seen = HashSet<String>()
        for (rel in listOf("vendor/etc/audio_effects.xml", "system/vendor/etc/audio_effects.xml", "odm/etc/audio_effects.xml")) runCatching {
            val f = File(root, rel)
            if (!f.isFile || !seen.add(f.canonicalPath)) return@runCatching
            val text = f.readText()
            if (mark !in text) {
                // the libraries the firmware's list names: in the file itself and in the files it includes
                val names = LinkedHashSet<String>()
                val libRe = Regex("<library\\s[^>]*?path=\"([^\"]+)\"")
                val incRe = Regex("<xi:include\\s[^>]*?href=\"([^\"]+)\"")
                fun scan(t: String, dir: File, depth: Int) {
                    libRe.findAll(t).forEach { names.add(it.groupValues[1].substringAfterLast('/')) }
                    if (depth >= 3) return
                    incRe.findAll(t).forEach { m ->
                        val h = m.groupValues[1]
                        val inc = if (h.startsWith("/")) File(root, h.removePrefix("/")) else File(dir, h)
                        if (inc.isFile) scan(inc.readText(), inc.parentFile ?: dir, depth + 1)
                    }
                }
                scan(text, f.parentFile ?: root, 0)
                val missing = names.filter { !haveLib(it) }
                if (missing.isEmpty()) return@runCatching
                if (!parkFile(f)) return@runCatching
                log("audio: ${f.name} names libraries this tree has no 64-bit build of (${missing.take(4).joinToString()}${if (missing.size > 4) ", ..." else ""}): " +
                    "AOSP effects list with ${present.size} libraries instead, the firmware's kept in system/.aemu-parked")
            } else if (text == generated) return@runCatching
            f.writeText(generated)
            f.setReadable(true, false)
        }.onFailure { log("audio: effects list not replaced: ${it.message}") }
    }

    /** Кадровый буфер — обычный файл, qemu отвечает на ioctl FBIOGET_* от гостя. */
    private fun makeFb() {
        val s = img.settings
        val (w, h) = if (engine == Engine.GB) 480 to 800 else s.width to s.height
        // двойная буферизация: гость листает страницы через FBIOPAN_DISPLAY
        // qemu reports smem_len = two 32-bit pages (TWRP draws BGRA_8888); mmap past the file end would SIGBUS
        val need = w.toLong() * h * 4 * 2
        val f = paths.fb
        // the geometry file is rewritten every time: 540x960 and 960x540 (a resolution preset turned to landscape) need
        // the same number of bytes, so the size of fb0 alone does not tell that the guest's answer to FBIOGET_VSCREENINFO changed
        val geom = "$w $h\n"
        val geomFile = File(root, "dhd.fbgeom")
        val geomOk = runCatching { geomFile.readText() == geom }.getOrDefault(false)
        if (f.isFile && f.length() == need && geomOk) return
        f.parentFile?.mkdirs()
        RandomAccessFile(f, "rw").use { it.setLength(need) }
        runCatching { geomFile.writeText(geom) }
        log("framebuffer: ${w}x$h")
    }

    /**
     * Владельцы файлов приложений в /data/data: ядро телефона не даёт менять uid, поэтому qemu
     * подставляет их по таблице dhd.owners (dev, ino → uid, gid). Берём uid из packages.xml.
     */
    // Added for this fork (storage layout phase 1): the guest's cgroup accounting directories
    // (uid_<uid>/pid_<pid>, holding nothing but a cgroup.procs pid string) are pure runtime state. On a
    // device /acct is a fresh cgroupfs on every boot and a dead process's entry vanishes with it; here the
    // backing is a plain directory tree, so pid_ entries of dead processes and uid_ directories of
    // uninstalled apps would accumulate forever (one field export counted 296 stale pid_ dirs across three
    // boots). Sweep before boot: every pid_ directory goes; a uid_ directory that is empty afterwards and
    // belongs to no installed package (packages.xml, the same parse seedOwners does) goes too. System uids
    // (< 10000) are kept — they have no package. The sweep only ever touches uid_/pid_ directories at the
    // root and under /acct; file contents and the /data/data tree are never involved, and it is idempotent,
    // so an interrupted sweep simply leaves less for the next boot.
    private fun sweepCgroupAccounting() {
        val known = HashSet<Int>()
        val pkgXml = File(root, "data/system/packages.xml")
        if (pkgXml.isFile) runCatching {
            val text = pkgXml.readText()
            for (m in Regex("<shared-user name=\"[^\"]+\"[^>]*?\\suserId=\"(\\d+)\"").findAll(text)) known.add(m.groupValues[1].toInt())
            for (m in Regex("\\spackage name=\"[^\"]+\"[^>]*?\\suserId=\"(\\d+)\"").findAll(text)) known.add(m.groupValues[1].toInt())
        }
        var pids = 0
        var orphans = 0
        for (base in listOf(root, File(root, "acct"))) {
            for (ud in base.listFiles().orEmpty().filter { it.isDirectory && it.name.matches(Regex("uid_\\d+")) }) {
                for (pd in ud.listFiles().orEmpty().filter { it.isDirectory && it.name.matches(Regex("pid_\\d+")) }) {
                    if (pd.deleteRecursively()) pids++
                }
                val uid = ud.name.substring(4).toIntOrNull() ?: continue
                if (uid >= 10000 && uid !in known && ud.listFiles().orEmpty().isEmpty()) {
                    if (ud.delete()) orphans++
                }
            }
        }
        if (pids > 0 || orphans > 0) log("cgroup accounting swept: $pids stale pid dirs, $orphans orphan uid dirs")
    }

    fun seedOwners() {
        val stamp = File(root, "dhd.owners.seeded")
        val done = if (stamp.isFile) stamp.readLines().filter { it.isNotBlank() }.toMutableSet() else mutableSetOf()
        val pkgXml = File(root, "data/system/packages.xml")
        val dataDir = File(root, "data/data")
        if (!pkgXml.isFile || !dataDir.isDirectory) return
        runCatching {
            val text = pkgXml.readText()
            val sharedUsers = HashMap<String, Int>()
            val suRe = Regex("<shared-user name=\"([^\"]+)\"[^>]*?\\suserId=\"(\\d+)\"")
            for (m in suRe.findAll(text)) {
                sharedUsers[m.groupValues[1]] = m.groupValues[2].toInt()
            }
            val sb = StringBuilder()
            var rows = 0
            var pkgs = 0
            val pkgRe = Regex("<package name=\"([^\"]+)\"[^>]*?>")
            for (m in pkgRe.findAll(text)) {
                val tag = m.value
                val name = m.groupValues[1]
                val uid = Regex("\\suserId=\"(\\d+)\"").find(tag)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("\\ssharedUserId=\"([^\"]+)\"").find(tag)?.groupValues?.get(1)?.let { sharedUsers[it] }
                    ?: continue
                val d = File(dataDir, name)
                if (!d.isDirectory) continue
                val key = "$name $uid"
                if (key in done) continue
                done.add(key)
                pkgs++
                val todo = ArrayDeque<File>().apply { add(d) }
                while (todo.isNotEmpty()) {
                    val f = todo.removeFirst()
                    runCatching {
                        f.setReadable(true, false)
                        f.setWritable(true, false)
                        if (f.isDirectory) f.setExecutable(true, false)
                    }
                    val st = runCatching { Os.lstat(f.absolutePath) }.getOrNull() ?: continue
                    sb.append(String.format("%016x %016x %08x %08x\n", st.st_dev, st.st_ino, uid, uid))
                    rows++
                    if (!OsConstants.S_ISLNK(st.st_mode) && f.isDirectory) f.listFiles()?.forEach { todo.add(it) }
                }
            }
            if (rows > 0) {
                paths.owners.appendText(sb.toString())
                log("file owners restored: $pkgs packages, $rows entries")
            }
            stamp.writeText(done.joinToString("\n", postfix = "\n"))
        }.onFailure { log("owners: ${it.message}") }
    }

    /** Пропустить миграцию PRE_BOOT_COMPLETED (4.x): под эмуляцией она занимает минуты. */
    fun skipPreBoot(props: PropService) {
        if (img.api < 14) return
        val f = File(root, "data/system/called_pre_boots.dat")
        val rel = props.get("ro.build.version.release") ?: img.release
        val code = props.get("ro.build.version.codename") ?: "REL"
        val incr = props.get("ro.build.version.incremental") ?: ""
        val fresh = runCatching {
            DataInputStream(f.inputStream().buffered()).use { i ->
                i.readInt() == 10000 && i.readUTF() == rel && i.readUTF() == code && i.readUTF() == incr
            }
        }.getOrDefault(false)
        if (fresh) return
        runCatching {
            f.parentFile?.mkdirs()
            DataOutputStream(f.outputStream().buffered()).use { o ->
                o.writeInt(10000); o.writeUTF(rel); o.writeUTF(code); o.writeUTF(incr); o.writeInt(0)
            }
        }
    }

    /** Экран не гаснет, данные «включены»: прямо в базе настроек (есть после первой загрузки). */
    private fun hasSonySetupFlow(): Boolean =
        File(root, "system/app/Initial-boot-setup.apk").isFile && File(root, "system/priv-app/SEMCSetupWizard.apk").isFile

    /** Called only before launching guest processes. Keep recovery copies of migrated data. */
    fun restoreSonySetupFlow() {
        if (!hasSonySetupFlow()) return
        val marker = File(paths.bin, "sony-setup-flow-v1")
        if (marker.isFile) return
        val db = File(root, "data/data/com.android.providers.settings/databases/settings.db")
        val restrictions = File(root, "data/system/users/0/package-restrictions.xml")
        if (!db.isFile || !restrictions.isFile) return // fresh imports already use stock defaults
        val prefs = File(root, "data/data/${SonySetupPolicy.PACKAGE}/shared_prefs/SetupWizard.xml")
        runCatching {
            val completed = prefs.isFile && SonySetupPolicy.completed(prefs.readText())
            if (!completed) {
                val xml = restrictions.readText()
                val restored = SonySetupPolicy.restorePackage(xml)
                // Only migrate a package disabled by the old compatibility policy.
                if (xml != restored) {
                    for (suffix in listOf("", "-wal", "-shm")) {
                        val source = File(db.path + suffix)
                        val backup = File(source.path + ".aemu-before-sony-setup-v1")
                        if (source.isFile && !backup.exists()) source.copyTo(backup)
                    }
                    val backup = File(restrictions.path + ".aemu-before-sony-setup-v1")
                    if (!backup.exists()) restrictions.copyTo(backup)
                    SQLiteDatabase.openDatabase(db.path, null, SQLiteDatabase.OPEN_READWRITE).use { d ->
                        d.beginTransaction()
                        try {
                            for ((table, name) in listOf("global" to "device_provisioned", "secure" to "user_setup_complete")) {
                                val cv = android.content.ContentValues().apply { put("value", "0") }
                                d.update(table, cv, "name=?", arrayOf(name))
                            }
                            d.setTransactionSuccessful()
                        } finally { d.endTransaction() }
                    }
                    restrictions.writeText(restored)
                    log("setup: restored Sony wizard and incomplete-setup flags; backups retained")
                }
            }
            marker.parentFile?.mkdirs()
            marker.writeText("Sony owns setup completion; migration checked\n")
        }.onFailure { log("setup: Sony flow migration failed: ${it.message}") }
    }

    /**
     * settings.db of the guest: /data/data/... on stock layouts, /dbdata/databases/... on Samsung 2.x/3.x (the
     * framework hardcodes /dbdata there). Null until SettingsProvider has created it (after the first boot).
     */
    private fun settingsDb(): File? = listOf(
        "data/data/com.android.providers.settings/databases/settings.db",
        "dbdata/databases/com.android.providers.settings/settings.db",
    ).map { File(root, it) }.firstOrNull { it.isFile }

    /**
     * Emulated GPS (GpsEmu, native/gnsshal): while the setting is on the guest gets a GPS receiver the way it gets a modem, a HAL
     * its own location service loads: the legacy module gps.default.so (Android 2.3 - 7.1, and 8 - 9 for the stock wrapper), or
     * the HIDL (8 - 13) / AIDL (14+) GNSS service where the tree can run one. The location hardware is declared (apps asking
     * hasSystemFeature(FEATURE_LOCATION_GPS) would say "no GPS" otherwise); off, everything of ours goes again and what we set
     * aside of the firmware's comes back.
     */
    fun prepareGps(on: Boolean) {
        val feature = File(root, GpsEmu.FEATURE_FILE)
        if (!on) {
            runCatching { if (feature.isFile && feature.readText() == GpsEmu.FEATURE_XML) feature.delete() }
            removeGnssHal()
            return
        }
        runCatching {
            if (!feature.isFile || feature.readText() != GpsEmu.FEATURE_XML) {
                feature.parentFile?.mkdirs(); feature.writeText(GpsEmu.FEATURE_XML); feature.setReadable(true, false)
            }
        }.onFailure { log("gps: cannot declare the location hardware: ${it.message}") }
        runCatching {
            val path = GpsEmu.path(img.api, gnssServiceable())
            if (path == GpsEmu.Path.STUB) return@runCatching   // 1.0 - 2.2: no native receiver, GuestVm starts GpsStub (aemu-wifi.jar)
            // the legacy module is also what a stock gnss@1.0 wrapper (Android 8 - 9) loads, so it goes in beside the service there
            if (path == GpsEmu.Path.LEGACY || img.api <= GpsEmu.LEGACY_ALSO_MAX_API) installGnssLegacy() else removeGnssLegacy()
            if (path == GpsEmu.Path.LEGACY) removeGnssService() else installGnssService(path == GpsEmu.Path.AIDL)
        }.onFailure { log("gps: receiver not installed: ${it.message}") }
        seedLocationSwitch()
    }

    private val gnssParked get() = File(root, "system/.aemu-parked")
    private fun parkedName(f: File) = f.relativeTo(root).path.replace('/', '#')

    /** a GNSS service can run here: a Treble tree with a 64-bit side and a vendor partition, on an architecture the services are built for */
    private fun gnssServiceable(): Boolean = img.api >= GpsEmu.SERVICE_MIN_API && kernel.treble && !isPure32Tree(root) &&
        (img.arch == GuestArch.ARM || img.arch == GuestArch.X86_64) && File(root, "vendor").isDirectory

    private fun sameAsAsset(f: File, asset: String): Boolean = f.isFile && f.length() == EngineAssets.size(ctx, asset) &&
        f.readBytes().contentEquals(EngineAssets.open(ctx, asset).use { it.readBytes() })

    /** puts the engine's file at [dst] (unless it is there already); an executable file is made so */
    private fun installAsset(asset: String, dst: File, exec: Boolean) {
        if (!sameAsAsset(dst, asset)) {
            dst.parentFile?.mkdirs()
            dst.delete()
            EngineAssets.open(ctx, asset).use { src -> dst.outputStream().use { src.copyTo(it) } }
        }
        dst.setReadable(true, false)
        if (exec) dst.setExecutable(true, false)
    }

    /** moves a firmware file aside (system/.aemu-parked, name with # for /) so it can be put back */
    private fun parkFirmwareFile(f: File, why: String): Boolean {
        val dst = File(gnssParked, parkedName(f))
        dst.parentFile?.mkdirs()
        if (dst.exists() || isLink(dst)) dst.delete()
        val ok = f.renameTo(dst)
        if (ok) log("${f.relativeTo(root).path}: $why")
        return ok
    }

    /** Where the legacy module goes for each side of this tree: (engine asset, guest directory). */
    private fun gnssLegacyTargets(): List<Pair<String, String>> {
        val base = if (img.api >= GpsEmu.SERVICE_MIN_API && File(root, "vendor").isDirectory) "vendor" else "system"
        val has32 = File(root, "system/lib/libc.so").isFile
        val has64 = File(root, "system/lib64/libc.so").isFile
        val out = ArrayList<Pair<String, String>>()
        when (img.arch) {
            GuestArch.ARM -> { if (has32) out += GpsEmu.HAL_ARM32 to "$base/lib/hw"; if (has64) out += GpsEmu.HAL_ARM64 to "$base/lib64/hw" }
            GuestArch.X86 -> if (has32) out += GpsEmu.HAL_X86 to "$base/lib/hw"
            GuestArch.X86_64 -> if (has64) out += GpsEmu.HAL_X86_64 to "$base/lib64/hw"
        }
        return out.filter { EngineAssets.exists(ctx, it.first) }
    }

    private val gnssHalDirs = listOf("system/lib/hw", "system/lib64/hw", "vendor/lib/hw", "vendor/lib64/hw", "system/vendor/lib/hw",
        "system/vendor/lib64/hw", "odm/lib/hw", "odm/lib64/hw")

    private fun installGnssLegacy() {
        val targets = gnssLegacyTargets()
        if (targets.isEmpty()) { log("gps: the engine set has no GPS module for this guest, it keeps no emulated GPS"); return }
        // hw_get_module tries gps.<board>.so before gps.default.so, so the firmware's own modules go aside
        for (d in gnssHalDirs) File(root, d).listFiles()?.forEach { f ->
            if (!f.name.startsWith("gps.") || !f.name.endsWith(".so") || (!f.isFile && !isLink(f))) return@forEach
            if (f.name == GpsEmu.HAL_NAME && targets.any { (asset, dir) -> dir == d && sameAsAsset(f, asset) }) return@forEach
            parkFirmwareFile(f, "GPS module set aside (the emulated receiver takes its place)")
        }
        for ((asset, dir) in targets) installAsset(asset, File(root, "$dir/${GpsEmu.HAL_NAME}"), false)
        log("gps: emulated GPS module installed (${targets.joinToString { it.second }})")
    }

    private fun removeGnssLegacy() {
        val all = listOf(GpsEmu.HAL_ARM32, GpsEmu.HAL_ARM64, GpsEmu.HAL_X86, GpsEmu.HAL_X86_64).filter { EngineAssets.exists(ctx, it) }
        for (d in gnssHalDirs) {
            val f = File(root, "$d/${GpsEmu.HAL_NAME}")
            if (f.isFile && all.any { sameAsAsset(f, it) }) f.delete()
        }
        gnssParked.listFiles()?.filter { Regex("(system|vendor|system#vendor|odm)#lib(64)?#hw#gps\\..*\\.so").matches(it.name) }?.forEach { p ->
            val dst = File(root, p.name.replace('#', '/'))
            if (!dst.exists() && dst.parentFile?.isDirectory == true && p.renameTo(dst)) log("${dst.name}: the firmware's GPS module is back")
        }
    }

    /** a firmware program that is a GNSS HAL service (not ours, not one of the extension HALs that run beside it) */
    private fun isFirmwareGnssService(name: String) = name.startsWith("android.hardware.gnss") && !name.endsWith(".aemu") &&
        !name.contains("visibility_control") && !name.contains("measurement_corrections")

    private val gnssServiceDirs = listOf("vendor/bin/hw", "system/vendor/bin/hw", "odm/bin/hw", "system/bin/hw", "system_ext/bin/hw")
    private val gnssManifests get() = listOf("vendor/etc/vintf/manifest.xml", "vendor/manifest.xml", "system/vendor/manifest.xml",
        "system/vendor/etc/vintf/manifest.xml", "odm/etc/vintf/manifest.xml", "system_ext/etc/vintf/manifest.xml",
        "system/system_ext/etc/vintf/manifest.xml").map { File(root, it) } + skuManifests() +
        listOf("vendor/etc/vintf/manifest", "system/vendor/etc/vintf/manifest", "odm/etc/vintf/manifest", "system_ext/etc/vintf/manifest",
            "system/system_ext/etc/vintf/manifest").flatMap { d -> File(root, d).listFiles()?.filter { it.name.endsWith(".xml") }.orEmpty() }
    private val gnssFragment get() = File(root, "vendor/etc/vintf/manifest/aemu-gnss.xml")

    private fun gnssHalXml(aidl: Boolean): String = if (aidl)
        "    <hal format=\"aidl\">\n        <name>android.hardware.gnss</name>\n        <version>2</version>\n" +
            "        <fqname>IGnss/default</fqname>\n    </hal>\n"
    else listOf("2.1", "1.1").joinToString("") { v ->
        "    <hal format=\"hidl\">\n        <name>android.hardware.gnss</name>\n        <transport>hwbinder</transport>\n" +
            "        <version>$v</version>\n        <interface>\n            <name>IGnss</name>\n" +
            "            <instance>default</instance>\n        </interface>\n    </hal>\n"
    }

    private fun installGnssService(aidl: Boolean) {
        val dir = if (img.arch == GuestArch.X86_64) GpsEmu.SERVICE_DIR_X86_64 else GpsEmu.SERVICE_DIR
        val bin = if (aidl) GpsEmu.AIDL_BIN else GpsEmu.HIDL_BIN
        val other = if (aidl) GpsEmu.HIDL_BIN else GpsEmu.AIDL_BIN
        val asset = "$dir/vendor#bin#hw#$bin"
        if (!EngineAssets.exists(ctx, asset)) { log("gps: no GNSS service in the engine set, the guest keeps no emulated GPS"); return }
        // the other generation's service (an earlier start, another Android version of this image) must not run beside this one
        File(root, "vendor/bin/hw/$other").delete(); File(root, "vendor/etc/init/$other.rc").delete()
        // the firmware's own service drives a chip that is not here: it would register the same IGnss/default or sit in a restart loop
        for (d in gnssServiceDirs) File(root, d).listFiles()?.forEach { f ->
            if ((f.isFile || isLink(f)) && isFirmwareGnssService(f.name)) parkFirmwareFile(f, "GNSS service set aside (the emulated receiver takes its place)")
        }
        // a firmware init file that starts a GNSS service: the section goes (its program is set aside; init would log and retry for ever)
        val sections = Regex("(?m)^(?=(service|on|import)\\s)")
        val program = Regex("^service\\s+\\S+\\s+(\\S+)")
        for (d in listOf("vendor/etc/init", "system/vendor/etc/init", "odm/etc/init", "system/etc/init", "system_ext/etc/init")) {
            File(root, d).listFiles()?.forEach { rc ->
                if (!rc.isFile || !rc.name.endsWith(".rc")) return@forEach
                runCatching {
                    val text = rc.readText()
                    if (!text.contains("android.hardware.gnss")) return@runCatching
                    val rest = text.split(sections).filter { sec ->
                        val prog = program.find(sec)?.groupValues?.get(1)
                        prog == null || !isFirmwareGnssService(prog.substringAfterLast('/'))
                    }.joinToString("")
                    if (rest == text) return@runCatching
                    val keep = File(gnssParked, parkedName(rc)); keep.parentFile?.mkdirs()
                    if (!keep.exists()) keep.writeText(text)
                    rc.setWritable(true); rc.writeText(rest); rc.setReadable(true, false)
                    log("${rc.relativeTo(root).path}: the firmware's GNSS service section dropped")
                }.onFailure { log("${rc.name}: GNSS service section not checked: ${it.message}") }
            }
        }
        installAsset(asset, File(root, "vendor/bin/hw/$bin"), true)
        val rc = File(root, "vendor/etc/init/$bin.rc")
        val rcText = "service aemu-gnss /vendor/bin/hw/$bin\n    class hal\n    user system\n    group system\n"
        rc.parentFile?.mkdirs()
        if (!rc.isFile || rc.readText() != rcText) rc.writeText(rcText)
        rc.setReadable(true, false)
        declareGnss(aidl)
        log("gps: emulated GNSS receiver installed (${if (aidl) "AIDL android.hardware.gnss version 2" else "HIDL android.hardware.gnss@2.1"})")
    }

    /** The firmware's declaration of android.hardware.gnss goes (kept once under system/.aemu-parked), ours comes in. */
    private fun declareGnss(aidl: Boolean) {
        val ours = gnssHalXml(aidl)
        val oursBlocks = manifestHalBlock.findAll(ours).map { it.value.trim() }.toSet()
        val seen = HashSet<String>()
        for (f in gnssManifests) {
            if (!f.isFile || f == gnssFragment || !seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) continue
            runCatching {
                val text = f.readText()
                var removed = false
                val out = manifestHalBlock.replace(text) { m ->
                    if (manifestHalName.find(m.value)?.groupValues?.get(1) == "android.hardware.gnss" && m.value.trim() !in oursBlocks) { removed = true; "" } else m.value
                }
                if (!removed) return@runCatching
                val keep = File(gnssParked, parkedName(f) + ".gnss-orig"); keep.parentFile?.mkdirs()
                if (!keep.exists()) keep.writeText(text)
                f.setWritable(true); f.writeText(out); f.setReadable(true, false)
                log("${f.relativeTo(root).path}: the firmware's android.hardware.gnss declaration dropped")
            }.onFailure { log("${f.name}: gnss declaration not checked: ${it.message}") }
        }
        if (img.api >= 29) {
            val xml = "<manifest version=\"1.0\" type=\"device\">\n$ours</manifest>\n"
            gnssFragment.parentFile?.mkdirs()
            if (!gnssFragment.isFile || gnssFragment.readText() != xml) { gnssFragment.writeText(xml); gnssFragment.setReadable(true, false) }
        } else {
            // before Android 10 only the monolithic manifest is read
            gnssFragment.delete()
            val target = listOf("vendor/etc/vintf/manifest.xml", "system/vendor/etc/vintf/manifest.xml", "vendor/manifest.xml", "system/vendor/manifest.xml")
                .map { File(root, it) }.firstOrNull { it.isFile } ?: run { log("gps: no device manifest to declare the GNSS HAL in"); return }
            val text = target.readText()
            if (text.contains(ours)) return
            val at = text.lastIndexOf("</manifest>")
            if (at < 0) return
            target.setWritable(true); target.writeText(text.substring(0, at) + ours + text.substring(at)); target.setReadable(true, false)
            log("${target.name}: android.hardware.gnss declared")
        }
    }

    private fun removeGnssService() {
        for (bin in listOf(GpsEmu.HIDL_BIN, GpsEmu.AIDL_BIN)) { File(root, "vendor/bin/hw/$bin").delete(); File(root, "vendor/etc/init/$bin.rc").delete() }
        if (gnssFragment.isFile) gnssFragment.delete()
        for (h in listOf(true, false)) {
            val ours = gnssHalXml(h)
            for (f in gnssManifests) if (f.isFile) runCatching { val t = f.readText(); if (t.contains(ours)) { f.setWritable(true); f.writeText(t.replace(ours, "")); f.setReadable(true, false) } }
        }
    }

    /** GPS switched off: what is ours goes, what was set aside of the firmware's comes back. */
    private fun removeGnssHal() {
        runCatching { removeGnssLegacy() }
        runCatching { removeGnssService() }
        runCatching {
            gnssParked.listFiles()?.forEach { p ->
                when {
                    p.name.endsWith(".gnss-orig") -> {     // a firmware manifest as it was
                        val dst = File(root, p.name.removeSuffix(".gnss-orig").replace('#', '/'))
                        if (dst.parentFile?.isDirectory == true) { dst.setWritable(true); dst.writeText(p.readText()); dst.setReadable(true, false); p.delete(); log("${dst.name}: the firmware's GNSS declaration is back") }
                    }
                    p.name.contains("#bin#hw#android.hardware.gnss") && isFirmwareGnssService(p.name.substringAfterLast('#')) -> {
                        val dst = File(root, p.name.replace('#', '/'))
                        if (!dst.exists() && dst.parentFile?.isDirectory == true && p.renameTo(dst)) log("${dst.name}: the firmware's GNSS service is back")
                    }
                    p.name.endsWith(".rc") && p.name.contains("#etc#init#") -> {     // an init file with the firmware's GNSS section, as it was
                        val dst = File(root, p.name.replace('#', '/'))
                        if (dst.isFile && p.readText().contains("android.hardware.gnss")) { dst.setWritable(true); dst.writeText(p.readText()); dst.setReadable(true, false); p.delete(); log("${dst.name}: the firmware's GNSS service section is back") }
                    }
                }
            }
        }.onFailure { log("gps: firmware files not restored: ${it.message}") }
    }

    /**
     * The guest's Location switch: a fresh image has it off, and with it off apps get no GPS from a real phone either. While the
     * secure settings are in settings.db (up to Android 11) it is switched on once, when the receiver is first installed; later
     * ones keep the XML to the guest, where the quick-settings tile or Settings > Location does it.
     */
    private fun seedLocationSwitch() {
        if (!GpsEmu.settingsInDb(img.api)) return
        val marker = File(root, "data/system/aemu-gps-seeded")
        if (marker.isFile) return
        val db = settingsDb()
        if (db == null) { log("gps: settings.db does not exist yet; switch Location on in the guest's settings, or restart once"); return }
        runCatching {
            SQLiteDatabase.openDatabase(db.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { d ->
                val exists = d.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='secure'", null).use { it.count > 0 }
                if (!exists) return@runCatching
                fun put(name: String, value: String) {
                    val cv = android.content.ContentValues().apply { put("name", name); put("value", value) }
                    if (d.update("secure", cv, "name=?", arrayOf(name)) == 0) d.insert("secure", null, cv)
                }
                if (img.api >= 19) put("location_mode", "3") else put("location_providers_allowed", "gps")
            }
            marker.parentFile?.mkdirs(); marker.writeText("1")
            log("gps: Location switched on in settings.db")
        }.onFailure { log("gps: cannot write settings.db: ${it.message}") }
    }

    /**
     * "Skip setup wizard" on API 16+: the live helper (SetupCtl) only flips device_provisioned / user_setup_complete after
     * boot. With the wizard disabled and the device still unprovisioned at start-up, Samsung's keyguard never draws and
     * WindowManager logs "performEnableScreen return becase Keyguard ... is not fully drawn!" forever: black screen.
     * Once the helper has run (its state file holds the original values, so "restore" still works), set the flags in
     * settings.db before the system starts. Never called before the first helper run, so the saved originals stay original.
     */
    fun provisionBeforeBoot() {
        if (img.api < 16) return
        if (!File(root, "data/system/aemu-setup-skip.properties").isFile) return
        val db = settingsDb() ?: return
        runCatching {
            SQLiteDatabase.openDatabase(db.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { d ->
                fun put(table: String, name: String, value: String) {
                    val exists = d.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table)).use { it.count > 0 }
                    if (!exists) return
                    val cv = android.content.ContentValues().apply { put("name", name); put("value", value) }
                    if (d.update(table, cv, "name=?", arrayOf(name)) == 0) d.insert(table, null, cv)
                }
                if (img.api >= 17) put("global", "device_provisioned", "1")
                put("secure", "device_provisioned", "1")
                put("secure", "user_setup_complete", "1")
            }
            log("setup: device marked provisioned before boot (setup wizard skipped)")
        }.onFailure { log("setup: pre-boot provisioning failed: ${it.message}") }
    }

    /**
     * Wear: pin the display to 0° before the system starts. A rotation makes WindowManager freeze the screen and take a
     * SurfaceControl.screenshot() for the rotation animation while it holds the ActivityManager lock. Under the GL bridge
     * that capture can block forever (GLConsumer \"doGLFenceWait: error waiting for fence: -25\" precedes it), every
     * system_server thread then waits on the AMS lock, the Watchdog kills system_server and zygote exits with 137.
     * Real watches do not auto-rotate either. Needs an existing settings.db (second and later boots).
     */
    fun lockWearRotation() {
        if (!img.skin.equals("Wear", ignoreCase = true)) return
        val db = settingsDb() ?: return
        runCatching {
            SQLiteDatabase.openDatabase(db.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { d ->
                val hasTable = d.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='system'", null).use { it.count > 0 }
                if (!hasTable) return@use
                fun put(name: String, value: String) {
                    val cv = android.content.ContentValues().apply { put("name", name); put("value", value) }
                    if (d.update("system", cv, "name=?", arrayOf(name)) == 0) d.insert("system", null, cv)
                }
                put("accelerometer_rotation", "0")
                put("user_rotation", "0")
            }
            log("wear: screen rotation locked to 0° (avoids the rotation-animation screenshot that can hang system_server)")
        }.onFailure { log("wear: could not lock the rotation: ${it.message}") }
    }

    fun noScreenSleep() {
val db = settingsDb()
        if (db == null) {
            // Android 6.0+ keeps the settings as XML files instead of a database
            if (mPlus && kernel.xmlSettings) { xmlSettings(); disableLegacyGoogleLogin() }
            return
        }
        runCatching {
            SQLiteDatabase.openDatabase(db.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { d ->
                fun put(table: String, name: String, value: String) {
                    val exists = runCatching {
                        d.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table)).use { it.count > 0 }
                    }.getOrDefault(false)
                    if (!exists) return
                    val cv = android.content.ContentValues().apply { put("name", name); put("value", value) }
                    if (d.update(table, cv, "name=?", arrayOf(name)) == 0) d.insert(table, null, cv)
                }
                put("system", "screen_off_timeout", "2147483647")
                val t = if (img.api >= 17) "global" else "system"
                put(t, "stay_on_while_plugged_in", "7")
                put(if (img.api >= 17) "global" else "secure", "mobile_data", "1")
                put(if (img.api >= 17) "global" else "secure", "package_verifier_enable", "0")
                put(if (img.api >= 17) "global" else "secure", "install_non_market_apps", "1")
                put("secure", "install_non_market_apps", "1")
                if (img.api >= 17) put("global", "verifier_verify_adb_installs", "0")
                // Samsung 2.x/3.x DeviceStorageMonitorService judges /dbdata by the host's real free space (statfs is not
                // faked there, unlike /data): a phone that is >90% full makes the guest "database low on memory", and the
                // stock messaging stack then stops storing incoming SMS. 1% instead of the default 10%.
                if (File(root, "dbdata").isDirectory) put("secure", "sys_storage_threshold_percentage", "1")
                // Preserve the older-engine behavior; the explicit live-provider option starts at API 16.
                if (img.api < 16 && !hasSonySetupFlow()) {
                    put("secure", "device_provisioned", "1")
                    put("secure", "user_setup_complete", "1")
                }
            }
        }.onFailure { log("settings: database failed to open: ${it.message}") }
        disableLegacyGoogleLogin()
    }

    /** Existing legacy Google sign-in workaround; independent of the setup-skip option. */
    /**
     * Packages that stall boot on legacy images, handled before the system starts (afterBoot() is too late: it only
     * runs once boot has completed). 4.0.x Glass: system_server binds com.google.android.backup's
     * BackupTransportService, the process never answers, ActivityManager reports "ANR in system" ("System is not
     * responding") and sys.boot_completed is never set. Backup is opted out in the guest anyway.
     * The APK (and its odex) is set aside in /system/.aemu-parked; PackageManager then drops the missing system app.
     */
    private fun disableStallingPackages() = runCatching {
        if (img.api >= 16) { log("boot stall guard: skipped (api ${img.api})"); return@runCatching }
        val pkg = "com.google.android.backup"
        val packagesXml = File(root, "data/system/packages.xml")
        val declared = if (packagesXml.isFile) Regex("<package name=\"${Regex.escape(pkg)}\"[^>]*?codePath=\"([^\"]+)\"").find(packagesXml.readText())?.groupValues?.get(1) else null
        val parked = File(root, "system/.aemu-parked").apply { mkdirs() }
        val candidates = LinkedHashSet<File>()
        if (declared != null) candidates += File(root, declared.trimStart('/'))
        for (dir in listOf("system/app", "system/priv-app", "system/vendor/app", "vendor/app"))
            File(root, dir).listFiles()?.filter { it.isFile && it.name.endsWith(".apk") && it.name.contains("Backup", ignoreCase = true) && it.name.contains("Google", ignoreCase = true) }?.let { candidates += it }
        log("boot stall guard: ${pkg} codePath=${declared ?: "unknown (no packages.xml entry)"}, candidates=${candidates.joinToString { it.name }}")
        var moved = 0
        for (apk in candidates) {
            if (!apk.isFile) continue
            for (f in listOf(apk, File(apk.path.removeSuffix(".apk") + ".odex"))) {
                if (!f.isFile) continue
                val dst = File(parked, f.relativeTo(root).path.replace('/', '#'))
                if (dst.exists()) dst.delete()
                if (f.renameTo(dst)) { moved++; log("boot stall guard: parked ${f.name}") } else log("boot stall guard: could not park ${f.name}")
            }
        }
        // Fallback / belt and braces: mark the package disabled for user 0 as well.
        val restrictions = File(root, "data/system/users/0/package-restrictions.xml")
        if (restrictions.isFile && packagesXml.isFile && packagesXml.readText().contains("<package name=\"$pkg\"")) {
            var xml = restrictions.readText()
            val m = Regex("<pkg name=\"${Regex.escape(pkg)}\"([^>]*?)(/?)>").find(xml)
            if (m == null) {
                xml = xml.replace("</package-restrictions>", "    <pkg name=\"$pkg\" enabled=\"2\" />\n</package-restrictions>")
                restrictions.writeText(xml); log("boot stall guard: $pkg marked disabled")
            } else if (!m.groupValues[1].contains("enabled=\"2\"")) {
                val attrs = m.groupValues[1].replace(Regex(" enabled=\"\\d\""), "")
                xml = xml.replaceRange(m.range, "<pkg name=\"$pkg\"$attrs enabled=\"2\"${m.groupValues[2]}>")
                restrictions.writeText(xml); log("boot stall guard: $pkg marked disabled")
            }
        } else log("boot stall guard: no restrictions entry changed (restrictions=${restrictions.isFile}, packages.xml=${packagesXml.isFile})")
        if (moved == 0 && declared == null) log("boot stall guard: $pkg not found in this tree, nothing to do")
    }.onFailure { log("boot stall guard failed: ${it.message}") }

    /**
     * Glass: earlier versions switched off com.google.android.location's NetworkLocationService, which removes the
     * "network" location provider and makes com.google.glass.settings crash at boot (IllegalArgumentException:
     * provider=network). The disabled state sits in packages.xml, so it is cleared here, before system_server reads it.
     */
    private fun glassLocationProvider() = runCatching {
        if (img.api !in 9..16) return@runCatching
        val glass = GlassLocationPolicy.isGlass(img.name, img.model,
            File(root, "system/app/GlassBluetooth.apk").isFile || File(root, "system/.aemu-parked/system#app#GlassBluetooth.apk").isFile)
        if (!glass) return@runCatching
        val f = File(root, "data/system/packages.xml")
        if (!f.isFile) return@runCatching
        GlassLocationPolicy.reenable(f.readText())?.let {
            f.writeText(it)
            log("glass: network location service enabled again (settings needs the network provider)")
        }
    }.onFailure { log("glass: could not re-enable network location: ${it.message}") }

    /**
     * Glass 4.4: selects the Glass remote IME in settings.db so that InputMethodManagerService does not take the
     * "No IME selected" path that throws in its constructor (see [GlassImePolicy]). Needs a settings.db, which the
     * first (failing) boot creates; returns true when a value was written, so the caller can retry the boot.
     */
    fun seedDefaultIme(): Boolean {
        if (img.api < 19) return false
        val installed = listOf("system/priv-app/GlassRemoteIme.apk", "system/app/GlassRemoteIme.apk").any { File(root, it).isFile }
        if (!installed) return false
        val db = File(root, "data/data/com.android.providers.settings/databases/settings.db")
        if (!db.isFile) return false
        return runCatching {
            SQLiteDatabase.openDatabase(db.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { d ->
                val hasTable = d.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='secure'", null).use { it.count > 0 }
                if (!hasTable) return@use false
                fun get(name: String): String? = d.rawQuery("SELECT value FROM secure WHERE name=?", arrayOf(name)).use { if (it.moveToFirst()) it.getString(0) else null }
                fun put(name: String, value: String) {
                    val cv = android.content.ContentValues().apply { put("name", name); put("value", value) }
                    if (d.update("secure", cv, "name=?", arrayOf(name)) == 0) d.insert("secure", null, cv)
                }
                val v = GlassImePolicy.valueToSeed(get("default_input_method"), true) ?: return@use false
                put("default_input_method", v)
                put("enabled_input_methods", GlassImePolicy.enabledWith(get("enabled_input_methods"), v))
                log("glass: default input method set to $v (InputMethodManagerService no longer fails on first boot)")
                true
            }
        }.onFailure { log("glass: could not set the default input method: ${it.message}") }.getOrDefault(false)
    }

    /**
     * Added for AEmulator Plus (2026-11-30): system_server died in GeofenceProxy because Play services answered the
     * geofence provider action with a NullBinder ("Service without Chimera impl", see GeofenceProviderPolicy). The class
     * that answers the action is switched off for user 0 while the system is down. Returns true when a restriction was
     * written, so the caller can start the system again.
     */
    fun disableGeofenceProvider(guestLog: String): Boolean {
        val f = File(root, "data/system/users/0/package-restrictions.xml")
        if (!f.isFile) { log("geofence provider: no package-restrictions.xml in the tree"); return false }
        val pkgs = runCatching { File(root, "data/system/packages.xml").readText() }.getOrNull()
        if (pkgs == null || !pkgs.contains("<package name=\"${GeofenceProviderPolicy.PACKAGE}\"")) {
            log("geofence provider: ${GeofenceProviderPolicy.PACKAGE} is not installed, nothing to switch off"); return false
        }
        val comp = GeofenceProviderPolicy.component(guestLog) ?: GeofenceProviderPolicy.FALLBACK_COMPONENT
        return runCatching {
            val xml = f.readText()
            val out = GeofenceProviderPolicy.disable(xml, GeofenceProviderPolicy.PACKAGE, comp)
            if (out == null) { log("geofence provider: $comp is already switched off"); false }
            else { f.writeText(out); log("geofence provider: ${GeofenceProviderPolicy.PACKAGE}/$comp switched off for user 0"); true }
        }.onFailure { log("geofence provider: ${it.message}") }.getOrDefault(false)
    }

    /**
     * 6.0 keeps the settings as XML files, one per table (data/system/users/0/settings_<table>.xml). The same values
     * as for the database: the screen stays on, and the device counts as set up, without which the setup wizard
     * stays the home screen.
     */
    private fun xmlSettings() {
        val values = listOf(
            Triple("system", "screen_off_timeout", "2147483647"),
            Triple("global", "stay_on_while_plugged_in", "7"),
            Triple("global", "package_verifier_enable", "0"),
        ) + (if (img.settings.skipSetupWizard) listOf(
            Triple("global", "device_provisioned", "1"),
            Triple("secure", "user_setup_complete", "1"),
        ) else emptyList()) + listOf(
            Triple("secure", "install_non_market_apps", "1"),
        )
        for ((table, list) in values.groupBy { it.first }) {
            val f = File(root, "data/system/users/0/settings_$table.xml")
            var xml = runCatching { f.readText() }.getOrNull() ?: continue
            if (!xml.contains("</settings>")) continue
            val before = xml
            for ((_, name, value) in list) {
                val m = Regex("(<setting id=\"[0-9]+\" name=\"${Regex.escape(name)}\" value=\")[^\"]*\"").find(xml)
                if (m != null) { xml = xml.replaceRange(m.range, m.groupValues[1] + value + "\""); continue }
                val id = (Regex("<setting id=\"([0-9]+)\"").findAll(xml).maxOfOrNull { it.groupValues[1].toInt() } ?: 0) + 1
                xml = xml.replace("</settings>", "  <setting id=\"$id\" name=\"$name\" value=\"$value\" package=\"android\" />\n</settings>")
            }
            if (xml != before) runCatching { f.writeText(xml) }.onFailure { log("settings_$table.xml: ${it.message}") }
        }
    }

    private fun disableLegacyGoogleLogin() {
        val f = File(root, "data/system/users/0/package-restrictions.xml")
        if (!f.isFile) return
        // packages.xml, а не packages.list: в списке нет пакетов с общим системным uid (мастер Samsung)
        val pkgs = runCatching { File(root, "data/system/packages.xml").readText() }.getOrNull() ?: return
        val legacy = if (img.api < 16) listOf("com.sec.android.app.SecSetupWizard",
            "com.google.android.setupwizard", "com.android.provision", "com.miui.provision",
            "com.htc.setupwizard", "com.sonyericsson.setupwizard", "com.sonymobile.setupwizard") else emptyList()
        val targets = (legacy + "com.google.android.gsf.login").filter {
            pkgs.contains("<package name=\"$it\"") && !(hasSonySetupFlow() && it == SonySetupPolicy.PACKAGE)
        }
        if (targets.isEmpty()) return
        var xml = runCatching { f.readText() }.getOrNull() ?: return
        var changed = false
        for (p in targets) {
            val open = Regex("<pkg name=\"${Regex.escape(p)}\"([^>]*?)(/?)>")
            val m = open.find(xml)
            if (m == null) {
                xml = xml.replace("</package-restrictions>", "    <pkg name=\"$p\" enabled=\"2\" />\n</package-restrictions>")
                changed = true
            } else if (!m.groupValues[1].contains("enabled=\"2\"")) {
                val attrs = m.groupValues[1].replace(Regex(" enabled=\"\\d\""), "")
                xml = xml.replaceRange(m.range, "<pkg name=\"$p\"$attrs enabled=\"2\"${m.groupValues[2]}>")
                changed = true
            }
        }
        if (changed) runCatching { f.writeText(xml); log("legacy Google login disabled: ${targets.joinToString()}") }
    }

    /** a 32-bit non-PIE executable with a loadable segment below 0x10000 (static Android programs start at 0x8000) */
    private fun linksBelow64K(f: File): Boolean = runCatching {
        if (!f.isFile || isLink(f)) return@runCatching false
        val h = f.inputStream().use { i -> ByteArray(4096).also { n -> i.read(n) } }
        val b = java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        if (h[0] != 0x7f.toByte() || h[1] != 'E'.code.toByte() || h[4] != 1.toByte() || b.getShort(16).toInt() != 2) return@runCatching false
        val phoff = b.getInt(28); val phentsize = b.getShort(42).toInt() and 0xffff; val phnum = b.getShort(44).toInt() and 0xffff
        (0 until phnum).any { k ->
            val o = phoff + k * phentsize
            o + 12 <= h.size && b.getInt(o) == 1 && (b.getInt(o + 8).toLong() and 0xffffffffL) < 0x10000L
        }
    }.getOrDefault(false)

    /**
     * Static healthd (5.0+) checks the battery files with faccessat, which the stand's qemu does not map into the
     * guest root: it tests the phone's real /sys and finds no battery. Its path constant becomes the relative
     * "sys/class/power_supply" (resolved from the services' working directory, run/, where sys links to root/sys).
     */
    private fun healthdRelativeSysfs(base: File) {
        if (img.api < 21) return
        runCatching {
            val link = File(paths.bin, "sys")
            paths.bin.mkdirs()
            if (!isLink(link)) { wipe(link); Os.symlink(File(root, "sys").absolutePath, link.path) }
            val hd = File(root, "sbin/healthd").takeIf { it.isFile } ?: return
            val d = hd.readBytes()
            val from = "/sys/class/power_supply".toByteArray()
            val to = "sys/class/power_supply".toByteArray() + 0
            var n = 0
            var i = 0
            while (i <= d.size - from.size) {
                if (d[i] == from[0] && (0 until from.size).all { d[i + it] == from[it] }) { System.arraycopy(to, 0, d, i, to.size); n++; i += from.size } else i++
            }
            if (n > 0) { hd.writeBytes(d); log("healthd: battery sysfs path made relative ($n)") }
        }.onFailure { log("healthd patch failed: ${it.message}") }
        if (!base.isDirectory) log("no fake power_supply")
    }

    /**
     * bionic 6.0+ starts every 32-bit process with personality(PER_LINUX32) and aborts ("error setting PER_LINUX32
     * personality") when it fails — and it does on phones without AArch32 (Snapdragon 8 Elite…), qemu passes the
     * call to the host kernel. The personality syscall stub (mov ip,r7; mov r7,#136; swi 0) gets "mov r0,#0"
     * instead of the swi, in libc.so and in static binaries (healthd, ueventd…). Done once per image.
     */
    private fun personalityNoop() {
        // Decided by the firmware, not by the API number: a Marshmallow preview reports 22 but its bionic still
        // checks personality(PER_LINUX32) in every program. 4.x/5.x libc has no such check and is left alone.
        if (!mPlus) return
        val stamp = File(root, ".aemu-personality")
        if (stamp.isFile && runCatching { stamp.readText().trim().toInt() }.getOrDefault(0) > 0) return
        val files = listOf(File(root, "system/lib/libc.so")) +
            listOf("sbin", "system/bin", "system/xbin").flatMap { File(root, it).listFiles().orEmpty().toList() }
        var n = 0
        for (f in files) {
            if (!f.isFile || isLink(f) || f.length() > 8_000_000 || f.length() < 1024) continue
            runCatching {
                val d = f.readBytes()
                if (d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte()) return@runCatching
                val b = java.nio.ByteBuffer.wrap(d).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                var hit = false
                var i = 0
                while (i + 12 <= d.size) {
                    // mov ip, r7 ; mov r7, #136 (6.0) or ldr r7, [pc, #x] holding 136 (7.x) ; swi #0
                    if (b.getInt(i) == 0xe1a0c007.toInt() && b.getInt(i + 8) == 0xef000000.toInt()) {
                        val w = b.getInt(i + 4)
                        val nr = when {
                            w == 0xe3a07088.toInt() -> 136
                            w and 0xfffff000.toInt() == 0xe59f7000.toInt() ->
                                (i + 4 + 8 + (w and 0xfff)).takeIf { it + 4 <= d.size }?.let { b.getInt(it) } ?: -1
                            else -> -1
                        }
                        if (nr == 136) { b.putInt(i + 8, 0xe3a00000.toInt()); hit = true }   // swi #0 → mov r0, #0
                    }
                    i += 4
                }
                if (hit) { f.writeBytes(d); n++ }
            }
        }
        log("personality(PER_LINUX32) made a no-op in $n files")
        runCatching { stamp.writeText("$n\n") }
    }

    /**
     * 7.0+ linker stats the executable it was started for, by the path from /proc/self/exe. qemu reports the
     * program's host path (<filesDir>/images/<id>/root/system/bin/servicemanager), but every guest path goes
     * through "-L root", so the guest looks for <root><host path> and gets ENOENT ("unable to stat file for the
     * executable", SIGABRT in linker, servicemanager/surfaceflinger die). The host path of root is made to exist
     * inside root as a link back to root. The target is absolute on purpose: /data/user/0 is itself a link to
     * ../data, so the real directory holding the alias is not where its path says, and a relative target would
     * miss. The host kernel resolves the absolute target, qemu does not remap symlink targets. Absolute links
     * are never exported (VmArchive) and the alias is rechecked on every boot.
     *
     * The alias sits in the guest's own /data/data (the guest's /data/user/0 is a link to it), under the name of a
     * package that does not exist there, and the guest removes it while it boots (the first dex2oat run by installd
     * and every program started after a zygote restart then abort in the linker with "unable to stat file for the
     * executable"). GuestVm calls this while the system runs and before it restarts zygote to put it back.
     */
    fun ensureHostPathAlias() = hostPathAlias()

    private var aliasMade = false

    private fun hostPathAlias() {
        if (img.api < 24) return
        runCatching {
            val hostRoot = root.absoluteFile.toPath().normalize()
            val rel = hostRoot.root.relativize(hostRoot)           // data/user/0/app.aemu.plus/files/images/<id>/root
            if (rel.nameCount < 2) return
            val alias = File(root, rel.toString())
            val target = hostRoot.toString()
            alias.parentFile?.let { if (!it.isDirectory) it.mkdirs() }
            val cur = runCatching { Os.readlink(alias.path) }.getOrNull()
            if (cur == target) return
            if (cur != null || alias.exists()) wipe(alias)
            Os.symlink(target, alias.path)
            log(if (aliasMade) "linker: host path of the guest root alias was removed by the guest, restored" else "linker: host path of the guest root aliased inside it")
            aliasMade = true
        }.onFailure { log("host path alias failed: ${it.message}") }
    }

    /**
     * bionic 6.0 finds the main thread's stack in /proc/self/task/<pid>/maps; qemu only emulates /proc/self/maps,
     * so the guest parses the host's 64-bit map and ART gets random stack bounds ("Check failed: &stack_variable >
     * stack_end", then SIGSEGV in zygote). The format string in libc.so becomes "/proc/self/maps".
     */
    /**
     * 5.0+: the NFC app's own watchdog aborts it while the vendor NFC stack initialises under qemu; that
     * persistent crash loops the whole system. There is no NFC to offer, so the app is moved out of the way.
     */
    private val nfcEmulated get() = img.settings.nfc && NfcEmu.supported(engine, img.api, false, false)

    private fun parkNfc() {
        // 6.0+ zygote (API 23 too: an x86 6.0.1 zygote logs "Failed open(/system/framework/aemu-owners.jar)" and
        // "Unable to reopen whitelisted descriptors" in system_server's child, then zygote exits 137): the shim
        // shows qemu's /dhd.owners descriptor under this whitelisted name; after fork zygote reopens it by that
        // path, which has to lead back to the same table
        if (mPlus) runCatching {
            val link = File(root, "system/framework/aemu-owners.jar")
            if (!isLink(link)) { link.delete(); Os.symlink(paths.owners.absolutePath, link.path) }
        }
        if (nfcEmulated) {
            // emulated NFC (NfcEmu): the guest's own "nfc" service is ours, so the firmware's NFC app must not register a second one;
            // the adapter feature has to be declared or NfcAdapter.getDefaultAdapter() answers null
            val parkedDir = File(root, "system/.aemu-parked").apply { mkdirs() }
            for (dir in listOf("system/app", "system/priv-app")) File(root, dir).listFiles()?.filter { it.name.startsWith("Nfc") }?.forEach { f ->
                val dst = File(parkedDir, f.relativeTo(root).path.replace('/', '#'))
                if (dst.exists()) dst.deleteRecursively()
                if (f.renameTo(dst)) log("parked ${f.name} (emulated NFC)")
            }
            val feature = File(root, NfcEmu.FEATURE_FILE)
            val oldFeature = File(parkedDir, NfcEmu.FEATURE_FILE.replace('/', '#'))
            if (!feature.isFile) {
                feature.parentFile?.mkdirs()
                if (oldFeature.isFile && oldFeature.renameTo(feature)) Unit else feature.writeText(NfcEmu.FEATURE_XML)
                feature.setReadable(true, false)
            }
            return
        }
        if (img.api < 21) {
            // 4.4: keep the NFC app (Settings and the framework expect the adapter to exist) and just keep NFC switched off
            if (img.api >= 19) { restoreNfc(); nfcOffByDefault() }
            return
        }
        val parked = File(root, "system/.aemu-parked").apply { mkdirs() }
        for (dir in listOf("system/app", "system/priv-app")) File(root, dir).listFiles()?.filter { it.name.startsWith("Nfc") }?.forEach { f ->
            val dst = File(parked, f.relativeTo(root).path.replace('/', '#'))
            if (f.renameTo(dst)) log("parked ${f.name}")
        }
    }

    /** Puts back NFC files an earlier build of the emulator moved into system/.aemu-parked on a 4.4 image. */
    private fun restoreNfc() = runCatching {
        val parked = File(root, "system/.aemu-parked")
        parked.listFiles()?.filter {
            it.name.startsWith("system#app#Nfc") || it.name.startsWith("system#priv-app#Nfc") ||
                it.name.startsWith("system#etc#permissions#android.hardware.nfc")
        }?.forEach { f ->
            val dst = File(root, f.name.replace('#', '/'))
            if (!dst.exists() && f.renameTo(dst)) log("restored ${dst.name}")
        }
    }.onFailure { log("nfc restore failed: ${it.message}") }

    /**
     * 4.4: there is no NFC chip behind the HAL ("hw_get_module" fails) and NfcService's watchdog aborts the app while it
     * enables the stack, which loops forever. NfcService only enables the stack when its "nfc_on" preference is true, so the
     * preference is forced to false before every boot. The app, the adapter and the feature flags all stay in place.
     */
    private fun nfcOffByDefault() = runCatching {
        val pkgDir = File(root, "data/data/com.android.nfc")
        val prefsDir = File(pkgDir, "shared_prefs")
        val prefs = File(prefsDir, "NfcServicePrefs.xml")
        val fresh = mutableListOf<File>()
        for (d in listOf(pkgDir, prefsDir)) if (!d.isDirectory) { d.mkdirs(); d.setReadable(true, false); d.setWritable(true, false); d.setExecutable(true, false); fresh += d }
        val old = if (prefs.isFile) prefs.readText() else ""
        val flag = Regex("<boolean name=\"nfc_on\" value=\"[a-z]+\"\\s*/>")
        val text = when {
            old.isBlank() || !old.contains("<map") ->
                "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n    <boolean name=\"nfc_on\" value=\"false\" />\n    <boolean name=\"first_boot\" value=\"false\" />\n</map>\n"
            flag.containsMatchIn(old) -> old.replace(flag, "<boolean name=\"nfc_on\" value=\"false\" />")
            old.contains("<map />") -> old.replace("<map />", "<map>\n    <boolean name=\"nfc_on\" value=\"false\" />\n</map>")
            else -> old.replace("</map>", "    <boolean name=\"nfc_on\" value=\"false\" />\n</map>")
        }
        if (text != old) {
            if (!prefs.isFile) fresh += prefs
            prefs.writeText(text)
            prefs.setReadable(true, false); prefs.setWritable(true, false)
            log("nfc: NfcService preference nfc_on forced off (no NFC hardware)")
        }
        if (fresh.isNotEmpty()) {
            // new files are root-owned for the guest; hand them to the nfc uid (1027) through the owners table
            val sb = StringBuilder()
            for (f in fresh) {
                val st = Os.lstat(f.absolutePath)
                sb.append(String.format("%016x %016x %08x %08x\n", st.st_dev, st.st_ino, 1027, 1027))
            }
            paths.owners.appendText(sb.toString())
        }
    }.onFailure { log("nfc: could not switch NFC off: ${it.message}") }

    private fun mainStackMaps() {
        if (img.api < 21) return
        val libc = File(root, "system/lib/libc.so")
        runCatching {
            val d = libc.readBytes()
            val from = "/proc/self/task/%d/maps".toByteArray()
            val i = indexOf(d, from)
            if (i < 0) return
            val to = "/proc/self/maps".toByteArray()
            for (k in from.indices) d[i + k] = if (k < to.size) to[k] else 0
            libc.writeBytes(d)
            log("libc: main thread stack read from /proc/self/maps")
        }.onFailure { log("libc maps patch failed: ${it.message}") }
    }

    private fun indexOf(d: ByteArray, p: ByteArray, from: Int = 0): Int {
        var i = from
        while (i <= d.size - p.size) {
            if (d[i] == p[0] && (1 until p.size).all { d[i + it] == p[it] }) return i
            i++
        }
        return -1
    }

    /**
     * Added for AEmulator Plus (2026-11-19). libvintf reads every file of the vintf manifest directories, and one that cannot be
     * read voids the WHOLE device manifest ("getDeviceHalManifest: VINTF parse error: Cannot read
     * /odm/etc/vintf/manifest/manifest_telephony_nfc.xml: No such file or directory"). ColorOS / OxygenOS firmware links
     * manifest_telephony_nfc.xml and telephony_manifest.xml into /proc/oplusVersion/, which only the phone's own kernel has. With
     * no device manifest hwservicemanager answers "Cannot find entry ... in either framework or device VINTF manifest" for
     * every HAL: the health HAL aborts ("must be in VINTF manifest in order to register/get"), SurfaceFlinger finds no composer
     * ("failed to get hwcomposer service"), light, cas, clearkey, wifi, ... abort the same way.
     *
     * Every link in a vintf directory that leads nowhere in the tree (into /proc, or to a file that is not there) is set aside
     * in system/.aemu-parked-links. This is independent of the kernel: the odm fragment sweep in installEngineFiles() only runs
     * for kernels that carry odmManifestFragmentsAside, and the 32-bit firmware path brings the board's fragments back.
     */
    private fun parkUnreadableVintfLinks() {
        val dirs = listOf("vendor/etc/vintf", "odm/etc/vintf", "system/etc/vintf", "system_ext/etc/vintf", "product/etc/vintf",
            "system/vendor/etc/vintf", "system/product/etc/vintf", "system/system_ext/etc/vintf")
            .flatMap { listOf(it, "$it/manifest") }
        val parkDir = File(root, "system/.aemu-parked-links")
        val rootPath = root.toPath().toAbsolutePath().normalize()
        var parked = 0
        for (rel in dirs) {
            val d = File(root, rel)
            if (!d.isDirectory) continue
            for (f in d.listFiles().orEmpty()) {
                if (!isLink(f)) continue
                val target = runCatching { java.nio.file.Files.readSymbolicLink(f.toPath()).toString() }.getOrNull() ?: continue
                val resolved = if (target.startsWith("/")) rootPath.resolve(target.removePrefix("/")).normalize()
                    else f.toPath().toAbsolutePath().parent.resolve(target).normalize()
                // (a target that climbs out of the tree is read as the guest's root)
                val inTree = if (resolved.startsWith(rootPath)) resolved else rootPath.resolve(resolved.root.relativize(resolved)).normalize()
                if (java.nio.file.Files.exists(inTree)) continue
                val name = f.relativeTo(root).path.replace('/', '#')
                runCatching {
                    parkDir.mkdirs()
                    val dst = File(parkDir, name)
                    wipe(dst)
                    if (f.renameTo(dst)) { parked++; log("vintf: ${f.relativeTo(root).path} -> $target leads nowhere in the tree (the guest has no such /proc node), set aside so it does not void the device manifest") }
                    else if (f.delete()) { parked++; log("vintf: ${f.relativeTo(root).path} -> $target leads nowhere, removed") }
                }.onFailure { log("vintf: cannot set aside ${f.relativeTo(root).path}: ${it.message}") }
            }
        }
        if (parked > 0) log("vintf: $parked unreadable manifest link(s) set aside")
    }

    /**
     * Puts an empty library named libstagefrighthw.so where the parked vendor OMX plugin was, but only when some other library of
     * the tree still has it in DT_NEEDED (the dynamic linker resolves it by name before any code runs). Nothing calls into the stub:
     * the plugin itself stays set aside, so mediaserver still never loads the hardware codecs.
     */
    private fun installStagefrightStub() {
        val name = "libstagefrighthw.so"
        val needle = name.toByteArray(Charsets.US_ASCII)
        val libDirs = listOf("system/lib", "vendor/lib", "system/vendor/lib")
        // a real plugin the parking step could not move would be shadowed by nothing; only fill a hole
        if (libDirs.any { File(root, "$it/$name").exists() || isLink(File(root, "$it/$name")) }) return
        val needers = libDirs.flatMap { d -> File(root, d).listFiles().orEmpty().toList() }
            .filter { it.isFile && it.name.endsWith(".so") && it.name != name && it.length() in 1..(16L shl 20) && mentions(it, needle) }
        if (needers.isEmpty()) return
        val asset = "engines/common/libstagefrighthw_stub.so"
        val dst = File(root, "system/lib/$name")
        dst.parentFile?.mkdirs()
        eaOpen(asset).use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
        dst.setReadable(true, false); dst.setExecutable(true, false)
        log("stagefrighthw stub: installed at /system/lib (needed by ${needers.take(4).joinToString { it.name }})")
    }

    /** true when [needle] occurs in the file (the DT_NEEDED string table is plain ASCII) */
    private fun mentions(f: File, needle: ByteArray): Boolean = runCatching {
        val buf = ByteArray(1 shl 16)
        var carry = 0
        var found = false
        f.inputStream().use { i ->
            while (!found) {
                val n = i.read(buf, carry, buf.size - carry)
                if (n <= 0) break
                val end = carry + n
                var k = 0
                while (k + needle.size <= end && !found) {
                    var j = 0
                    while (j < needle.size && buf[k + j] == needle[j]) j++
                    if (j == needle.size) found = true
                    k++
                }
                carry = minOf(needle.size - 1, end)
                System.arraycopy(buf, end - carry, buf, 0, carry)
            }
        }
        found
    }.getOrDefault(false)

    /**
     * Added for AEmulator Plus (2026-11-22): the "zygote crash" of an LG LM-V700N (Android 11, AOSP-style system with the
     * com.android.extservices module). The firmware carries /system/product/overlay/GoogleExtServicesConfigOverlay.apk, a static
     * overlay that sets config_servicesExtensionPackage to com.google.android.ext.services, but the ExtServices it ships is the
     * AOSP one (apex com.android.extservices, package android.ext.services; installd creates /data/data/android.ext.services,
     * never the Google name). PackageManagerService finds no package of the configured name and system_server dies with
     * "Required services extension package is missing, check config_servicesExtensionPackage" (getRequiredServicesExtensionPackageLPr),
     * after which the system zygote exits with code 137 and every app process with it.
     * The overlay is only valid next to Google's own module (apex com.google.android.extservices), so it is set aside when there
     * is none; the config then keeps its framework default, android.ext.services. Files only move into system/.aemu-parked.
     */
    private fun parkExtServicesOverlayMismatch() {
        val googleModule = listOf("system/apex", "system/system_ext/apex", "system_ext/apex", "system/product/apex", "product/apex", "apex", "vendor/apex", "system/vendor/apex")
            .any { d -> File(root, d).listFiles().orEmpty().any { it.name.startsWith("com.google.android.extservices") } }
        // (a firmware with ExtServices as a plain priv-app instead of a module: Google's build names the folder after Google)
        val googleApp = listOf("system/priv-app", "system/system_ext/priv-app", "system_ext/priv-app", "system/product/priv-app", "product/priv-app")
            .any { d -> File(root, d).listFiles().orEmpty().any { it.isDirectory && it.name.matches(Regex("(?i)(Google)?ExtServices(Google)?")) && it.name.contains("google", true) } }
        if (googleModule || googleApp) return
        val parked = File(root, "system/.aemu-parked").apply { mkdirs() }
        val name = Regex("^GoogleExtServicesConfigOverlay[A-Za-z0-9_.-]*\\.apk$")
        var n = 0
        for (dir in listOf("system/product/overlay", "product/overlay", "system/system_ext/overlay", "system_ext/overlay", "system/vendor/overlay", "vendor/overlay", "system/overlay", "odm/overlay")) {
            File(root, dir).listFiles().orEmpty().filter { (it.isFile || isLink(it)) && name.matches(it.name) }.forEach { f ->
                val dst = File(parked, f.relativeTo(root).path.replace('/', '#'))
                dst.delete()
                if (f.renameTo(dst)) n++
            }
        }
        if (n > 0) log("ext services: $n Google ExtServices config overlay(s) set aside (no com.google.android.extservices module in this firmware; the overlay made system_server look for com.google.android.ext.services)")
    }

    /**
     * LG keeps its carrier customisation in /cust/<CARRIER>/ (overlay/app/<package>.apk, overlay/framework/framework-res.apk, config/).
     * Those overlay apks are resource tables with the application's own package id (0x7f) and a single entry per type; the system
     * adds them to the package's AssetManager next to the real resources, where "ResTable_typeSpec entry count inconsistent: given 1,
     * previously 67" and "entry index(28) is beyond type entryCount(1)" follow, and the package dies at start (CryptKeeper in
     * com.android.settings, the first activity the guest launches). The idmap step cannot be done for them either ("no read access to
     * /cust/overlay/framework"). Set aside, the packages run on their own resources, which is what a build with no carrier overlay does.
     * Files only move into system/.aemu-parked; config/ and the rest of /cust stay.
     */
    private fun parkCustOverlays() {
        val cust = File(root, "cust").takeIf { it.isDirectory } ?: return
        val parked = File(root, "system/.aemu-parked").apply { mkdirs() }
        var n = 0
        val overlayDirs = (cust.listFiles().orEmpty().filter { it.isDirectory }.map { File(it, "overlay") } + File(cust, "overlay"))
            .filter { it.isDirectory && !isLink(it) }
        for (ov in overlayDirs) for (sub in listOf("app", "framework")) {
            File(ov, sub).listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".apk") }.forEach { f ->
                val dst = File(parked, f.relativeTo(root).path.replace('/', '#'))
                dst.delete()
                if (f.renameTo(dst)) n++
            }
        }
        if (n > 0) log("cust: $n carrier overlay apks set aside (a 0x7f overlay table on top of the app's own broke Settings)")
    }

    private fun isLink(f: File) = runCatching { OsConstants.S_ISLNK(Os.lstat(f.absolutePath).st_mode) }.getOrDefault(false)
    private fun wipe(f: File) = ImageStore.wipe(f)

    companion object {
        /**
         * Modified for AEmulator Plus (2026-11-04). Programs of KeyMint services that talk to a TEE (or are declared with a
         * secure world behind them). The old pattern allowed only "-service", "-service-qti" and "@x.y-service[.suffix]", so
         * MediaTek's unversioned "android.hardware.security.keymint-service.tee" (Android 14-17) matched nothing: it was
         * neither set aside nor skipped at start, aborted on every boot ("Could not initialize TeeKeymaster for KeyMint (0)")
         * and its declarations stayed in the manifests. Any suffix after "-service" ('.tee', '.trusty', '-qti', '.nonsecure',
         * ...) is accepted now. Used by disableTeeKeyMint() and GuestVm.startService().
         */
        val TEE_KEYMINT_SERVICE = Regex("^android\\.hardware\\.security\\.keymint(@[0-9.]+-service(\\..*)?|-service([.-].+)?)$")

        /**
         * Added for AEmulator Plus (2026-11-04). The firmware's own AIDL/HIDL audio services that need the board's audio
         * hardware or declarations the engine does not make: MediaTek's android.hardware.audio.service-aidl.mediatek
         * (registers vendor.mediatek.hardware.audio.IMtkAudio/default, refused by the service manager with -3 "VINTF
         * declaration error", abort, exit 134 on every start) and audio_input_service (IModule/audio_input, same refusal).
         * The engine's HIDL audio service serves audio here, so these never start. Used by GuestVm.startService().
         */
        val BOARD_AIDL_AUDIO_SERVICE = Regex("^(android\\.hardware\\.audio\\.service-aidl(\\..+)?|audio_input_service)$")

        /**
         * Added for AEmulator Plus (2026-11-04). The board's own power HAL programs (MediaTek mtkpower-service, its applist
         * helper, android.hardware.power-service-mediatek) next to the engine's android.hardware.power-service.aemu. The
         * board's one starts later and takes IPower/default over from the engine's, but fails to register IMtkPowerService
         * (-3, VINTF declaration error) and never joins a binder thread pool (its threads: futex_wait only). PowerManagerService
         * in system_server then calls IPower/default and waits for ever for a reply: StartPowerManager never finishes, the
         * watchdog logs "Blocked in handler on main thread" and the boot stays at "waiting for activity". Used by GuestVm.startService().
         *
         * Added for AEmulator Plus (2026-11-14): the same on an Android 11 Samsung/LineageOS board (a30): its
         * android.hardware.power@1.0-service.universal7904 ("vendor.power-hal-1-0") registers IPower/default over the engine's
         * android.hardware.power@1.0-service ("power-hal-1-0"), then fails to register vendor.lineage.power@1.0::ILineagePower
         * (not in the VINTF manifest: "Could not register service (ILineagePower) for Power HAL") and exits with code 1, while the
         * engine's service, replaced in hwservicemanager, aborts in Power::~Power (exit 134). Nothing is left serving IPower and
         * system_server waits in StartPowerManager. The ".<board>" suffix is what tells the board's program from the engine's.
         */
        val BOARD_POWER_SERVICE = Regex("^(vendor\\.mediatek\\.hardware\\.mtkpower(_applist)?-service(\\..*)?|android\\.hardware\\.power-service([.-]mediatek)?|android\\.hardware\\.power@1\\.0-service\\..+)$")

        /**
         * Added for AEmulator Plus (2026-11-04). The board's own composer programs (MediaTek composer@3.x-service, the AIDL
         * composer3 services) next to the engine's composer@2.1 service. The engine's hwcomposer.default.so is a HWC 1.2 module
         * (native/hwchal); MediaTek's composer@3.4 treats it as an HWC2 device, FunctionDispatcher::initFunctionPointer calls a
         * slot of the HWC1 struct as if it were getFunction() ("fatal signal 11 ... hwcomposer.default.so, addr 0x4") and the
         * service dies on every start. It would also fight the engine's composer for IComposer/default if it did start.
         */
        val BOARD_COMPOSER_SERVICE = Regex("^(android\\.hardware\\.graphics\\.composer@(2\\.[2-9]|3\\.[0-9])-service(\\..*)?|android\\.hardware\\.graphics\\.composer3-service(\\..*)?|vendor\\.qti\\.hardware\\.display\\.composer-service)$")

        /** True for a gralloc module that allocates from Broadcom's /dev/gememalloc (that device does not exist under the emulator). */
        fun usesGememalloc(elf: ByteArray?): Boolean =
            elf != null && String(elf, Charsets.ISO_8859_1).contains("/dev/gememalloc")

        /** GPIO numbers 0..511 get a sysfs node (MT8516 pins sit at 387 + EINTn, i.e. EINT13 = 400, EINT24 = 411). */
        private const val GPIO_STAND_IN_PINS = 512
        /** hw_module_t.id that MediaTek's AudioFlinger requests for libaudio.primary.default.so. */
        private const val MTK_HAL_MODULE_ID = "libaudio"

        private const val OPEN_GL = "engines/kk/libGLES_aemu.so"
        private const val HWC_FB = "engines/kk/hwcomposer.default.so"
        /** Мастера первого запуска: Samsung, Google, AOSP, MIUI, HTC, Sony */
        val SETUP_WIZARDS = listOf(
            "com.sec.android.app.SecSetupWizard", "com.google.android.setupwizard", "com.android.provision",
            "com.miui.provision", "com.htc.setupwizard", "com.sonyericsson.setupwizard", "com.sonymobile.setupwizard",
            // вход в Google-аккаунт на 2.x–4.x больше не работает (старые протоколы входа Google закрыл):
            // его экран не рисуется, запрещает «Домой», и «Контакты» при первом запуске запирают в нём систему
            "com.google.android.gsf.login",
            // Samsung 4.4 (Galaxy S5): Quick connect dies without a Bluetooth address, the S View cover service
            // without its cover font; both come back with a "has stopped" dialog over every screen
            "com.samsung.android.sconnect", "com.sec.android.sviewcover",
            // Samsung 6.0 (Galaxy S6): the TV beacon service parses the Bluetooth address at start and dies on an empty one
            "com.samsung.android.beaconmanager",
        )
        /** the entries of [SETUP_WIZARDS] that take over the screen at first boot (the AOSP provisioner finishes by itself) */
        val FIRST_RUN_WIZARDS = listOf("com.sec.android.app.SecSetupWizard", "com.google.android.setupwizard", "com.miui.provision",
            "com.htc.setupwizard", "com.sonyericsson.setupwizard", "com.sonymobile.setupwizard")
        /** Прошивка MediaTek, где AudioFlinger связан с собственной звуковой библиотекой MTK (/dev/eac). */
        fun isMtkAudio(root: File): Boolean {
            if (File(root, "system/lib/libaudio.mtk.so").isFile) return true   // already swapped for our HAL
            if (isMtkHwOnlyAudio(root)) return true
            val f = File(root, "system/lib/libaudio.primary.default.so")
            if (!f.isFile || f.length() > 20_000_000) return false
            return runCatching {
                val text = String(f.readBytes(), Charsets.ISO_8859_1)
                // "AudioMTKHardware" is absent from some MTK 4.4 builds; any MTK audio class or an AudioFlinger
                // that links this very library (stock AOSP's does not) is just as conclusive
                text.contains("AudioMTK") || text.contains("AudioALSAHardware") ||
                    File(root, "system/lib/libaudioflinger.so").let { af ->
                        af.isFile && af.length() < 20_000_000 &&
                            String(af.readBytes(), Charsets.ISO_8859_1).contains("libaudio.primary.default.so")
                    }
            }.getOrDefault(false)
        }

        /**
         * MediaTek platform by any trace (modem/NVRAM daemons, build.prop), not only by the audio HAL string.
         * Some MTK 4.4 builds (e.g. ALSA-based audio) lack "AudioMTKHardware" yet still ship MTK's reworked
         * AudioPolicyService, where the AOSP policy stand-in dereferences a missing output descriptor.
         */
        fun isMtkPlatform(root: File): Boolean = isMtkAudio(root) || mtkTraces(root)

        /** MediaTek by modem/NVRAM daemons or build.prop alone (independent of the audio libraries). */
        fun mtkTraces(root: File): Boolean {
            if (listOf("nvram_daemon", "ccci_mdinit", "muxreport", "gsm0710muxd").any { File(root, "system/bin/$it").isFile }) return true
            return runCatching {
                File(root, "system/build.prop").readText()
                    .contains(Regex("(?m)^(ro\\.mediatek\\.[^=\\s]*=|ro\\.board\\.platform=mt|ro\\.hardware=mt)"))
            }.getOrDefault(false)
        }

        /**
         * MediaTek 4.2+ whose AudioFlinger takes the HAL from the usual system/lib/hw/audio.primary.default.so
         * (no libaudio.primary.default.so in system/lib): the AOSP-layout stand-in HAL crashes its AudioFlinger,
         * so the MediaTek-layout HAL goes into hw/ instead.
         */
        fun isMtkHwOnlyAudio(root: File): Boolean {
            if (File(root, "system/lib/libaudio.primary.default.so").isFile || File(root, "system/lib/libaudio.mtk.so").isFile) return false
            if (!File(root, "system/lib/hw/audio.primary.default.so").isFile) return false
            val sdk = runCatching {
                Regex("(?m)^ro\\.build\\.version\\.sdk=(\\d+)").find(File(root, "system/build.prop").readText())?.groupValues?.get(1)?.toInt()
            }.getOrNull() ?: return false
            return sdk in 17..20 && mtkTraces(root)
        }

        /** The node libidme.so fopen()s for writing at load time (seen in a Kindle Fire firmware's strace right before the SIGSEGV). */
        private const val IDME_SHIFT_NODE = "/sys/class/mmc_host/mmc0/mmc0:0001/shift"
        private val IDME_LIBS = listOf("system/lib/libidme.so", "vendor/lib/libidme.so", "system/vendor/lib/libidme.so")
        private val SYS_PATH = Regex("/sys/[A-Za-z0-9_.:+-]+(?:/[A-Za-z0-9_.:+-]+)*")

        /**
         * The complete /sys paths written out in a native library's string table. A path that a format string finishes
         * ("/sys/foo/%s") or that ends in a slash names a directory, so it is skipped; so are paths shorter than three
         * components (always directories) and anything with a ".." in it.
         */
        internal fun idmeSysPaths(bytes: ByteArray): List<String> {
            val text = String(bytes, Charsets.ISO_8859_1)
            val out = LinkedHashSet<String>()
            for (m in SYS_PATH.findAll(text)) {
                val next = text.getOrNull(m.range.last + 1)
                if (next == '%' || next == '/') continue
                val path = m.value.trimEnd('.')
                if (path.split('/').contains("..")) continue
                if (path.removePrefix("/sys/").split('/').size < 3) continue
                out += path
            }
            return out.toList()
        }

        /** [paths] that are safe to create as plain files: under /sys, and not a directory above another path in the list. */
        internal fun idmeNodesToCreate(paths: Collection<String>): List<String> {
            val all = paths.filter { it.startsWith("/sys/") && !it.endsWith("/") }.distinct()
            return all.filter { p -> all.none { it.startsWith("$p/") } }
        }

        /** r-x for everyone (0755-style): lets guest app uids walk through a directory that no uid owns in the owners table. */
        internal fun makeTraversable(dir: File) {
            if (!dir.isDirectory) return
            dir.setReadable(true, false)
            dir.setExecutable(true, false)
        }

        /**
         * Added for AEmulator Plus (2026-12-05): the runtime directories the board's HAL services expect init to make under
         * /data/vendor ("on post-fs-data: mkdir /data/vendor/hal_neuralnetworks_darwinn 0770 system system"). Only the ramdisk's
         * own init.rc was read for mkdir lines, so these never existed; the Darwinn NPU HAL then could not bind its socket there
         * (ENOENT), IScheduling was never published, NpuManagerService threw in system_server and zygote exited with 137.
         * Returns the paths (relative to the guest root) from the vendor / odm / system rc files, /data/vendor/ only.
         */
        internal fun vendorDataDirs(root: File): List<String> {
            val rcDirs = listOf("vendor/etc/init", "system/vendor/etc/init", "odm/etc/init", "system/odm/etc/init", "system_ext/etc/init", "system/system_ext/etc/init", "product/etc/init", "system/product/etc/init")
            val out = LinkedHashSet<String>()
            val ws = Regex("\\s+")
            for (d in rcDirs) for (f in File(root, d).listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".rc") }.sortedBy { it.name }) {
                for (raw in runCatching { f.readLines() }.getOrDefault(emptyList())) {
                    val t = raw.trim().split(ws)
                    if (t.size < 2 || t[0] != "mkdir") continue
                    val path = t[1].trimEnd('/')
                    if (!path.startsWith("/data/vendor/") || path.contains('$') || path.contains("..")) continue
                    out.add(path.removePrefix("/"))
                }
            }
            return out.toList()
        }

        private val DBDATA_DIRS = listOf("dbdata", "dbdata/databases", "dbdata/system")

        /**
         * Samsung 2.x keeps app databases and the account / sync registries on a separate /dbdata partition
         * (/dbdata/databases/<pkg>/, /dbdata/system/), which init.rc mounts and the framework then uses by
         * absolute path. There is no such partition here, so nothing creates those directories: SettingsProvider fails with
         * "unable to open database file", system_server dies on it and zygote exits. Returns the directories to create
         * when the init scripts ([rcTexts]) or their mkdir lines ([initDirs]) mention /dbdata, else nothing.
         */
        internal fun dbdataDirs(rcTexts: List<String>, initDirs: List<String>, legacySamsung: Boolean = false, alreadyThere: Boolean = false): List<String> =
            // the framework hardcodes /dbdata on Samsung 2.x/3.x even when the ramdisk's init.rc never mentions it (the mount lives in a vendor script)
            if (legacySamsung || alreadyThere || initDirs.any { it.contains("dbdata") } || rcTexts.any { it.contains("/dbdata") }) DBDATA_DIRS else emptyList()

        val QCOM_PARK = listOf(
            "system/etc/permissions/qti_permissions.xml",
            "system/etc/permissions/com.qti.dpmframework.xml",
            "system/priv-app/com.qualcomm.location",
            "system/priv-app/qcrilmsgtunnel",
            "system/priv-app/dpmserviceapp",
            "system/priv-app/DiracAudioControlService",
            "system/app/DiracManager",
        )
        private val LOGS = listOf("main", "system", "radio") // events — канал, его делает EventsSink
        private val DATA_DIRS = listOf(
            "data", "data/app", "data/app-private", "data/app-lib", "data/app-asec", "data/data", "data/dalvik-cache",
            "data/local", "data/local/tmp", "data/misc", "data/misc/keystore", "data/misc/wifi", "data/misc/zoneinfo",
            "data/property", "data/system", "data/anr", "data/backup", "data/lost+found", "data/drm", "data/media",
            "data/resource-cache", "data/security", "data/tombstones", "cache", "cache/download", "cache/lost+found",
            // Dalvik of 2.x-4.x keeps the dex cache of /system jars here (init.rc: mkdir /cache/dalvik-cache); without it the VM
            // finds no bootclasspath entry ("Could not stat dex cache directory") and zygote aborts. Also covers a tree whose ramdisk is missing
            "cache/dalvik-cache",
            // what init.rc makes for the daemons (a system-only image comes without that file; installd leaves without misc/user)
            "data/misc/user", "data/misc/systemkeys", "data/misc/vpn", "data/misc/net", "data/misc/shared_relro", "data/misc/media", "data/misc/gatekeeper",
            "mnt", "mnt/asec", "mnt/obb", "mnt/secure", "mnt/secure/asec", "mnt/shell", "mnt/media_rw", "storage",
        )
    }
}

/** an ELF64 AArch64 shared object with the soname android.hidl.base@1.0.so and no symbols (848 bytes). It has to carry section headers with a valid e_shstrndx: bionic refuses to load an ELF without them ("has invalid e_shstrndx") */
private const val HIDL_BASE_STUB = "f0VMRgIBAQAAAAAAAAAAAAMAtwABAAAAAAAAAAAAAABAAAAAAAAAANABAAAAAAAAAAAAAEAAOAADAEAABgAFAAEAAAAGAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAoAEAAAAAAACgAQAAAAAAAAAQAAAAAAAAAgAAAAYAAAAwAQAAAAAAADABAAAAAAAAMAEAAAAAAABwAAAAAAAAAHAAAAAAAAAACAAAAAAAAABR5XRkBgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAAAEAAAABAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAYW5kcm9pZC5oaWRsLmJhc2VAMS4wLnNvAAAAAAAAAAQAAAAAAAAA6AAAAAAAAAAFAAAAAAAAABABAAAAAAAABgAAAAAAAAD4AAAAAAAAAAoAAAAAAAAAGgAAAAAAAAALAAAAAAAAABgAAAAAAAAADgAAAAAAAAABAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAALmhhc2gALmR5bnN5bQAuZHluc3RyAC5keW5hbWljAC5zaHN0cnRhYgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAQAAAAUAAAACAAAAAAAAAOgAAAAAAAAA6AAAAAAAAAAQAAAAAAAAAAIAAAAAAAAACAAAAAAAAAAEAAAAAAAAAAcAAAALAAAAAgAAAAAAAAD4AAAAAAAAAPgAAAAAAAAAGAAAAAAAAAADAAAAAQAAAAgAAAAAAAAAGAAAAAAAAAAPAAAAAwAAAAIAAAAAAAAAEAEAAAAAAAAQAQAAAAAAABoAAAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAAAAFwAAAAYAAAADAAAAAAAAADABAAAAAAAAMAEAAAAAAABwAAAAAAAAAAMAAAAAAAAACAAAAAAAAAAQAAAAAAAAACAAAAADAAAAAAAAAAAAAAAAAAAAAAAAAKABAAAAAAAAKgAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAA="
