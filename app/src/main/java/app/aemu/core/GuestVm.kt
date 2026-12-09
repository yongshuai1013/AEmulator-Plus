/* Modified for AEmulator Plus, 2026-12-05: emulated Bluetooth mode.
 * Modified for AEmulator Plus, 2026-11-25: Xperia Play input method (slider switch and gamepad).
 * Modified for AEmulator Plus, 2026-11-09: per-slot process (several machines at once), scoped killLeftovers.
 * Modified for AEmulator Sunset through 2026-10-03: motion and boot-media bridges,
 * live library status; 2026-10-04: native boot of framework-less MMI/FTM builds.
 * GPL-3.0; upstream attribution retained in NOTICE.md. */
package app.aemu.core

import app.aemu.R
import android.content.Context
import android.os.Process as AProcess
import android.os.SystemClock
import android.view.Surface
import dev.lk.dhd.Slot
import dev.lk.m7sense.GlBridge
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.concurrent.CopyOnWriteArrayList

/** a Java heap below this (a generic system image's 36m) cannot hold system_server of a 64-bit firmware */
private const val MIN_JAVA_HEAP_MB = 256
/** Largest dalvik.vm.heapsize (MB) for an x86 / x86-64 firmware: the 32-bit zygote maps 2 x this below the guest stack, see the props block in boot(). */
private const val FOREIGN_MAX_JAVA_HEAP_MB = 320

/** debug.aemu.gl of a 32-bit-only firmware with the GPU bridge up (native/glbridge/guest.c policy): 3 - everything on the phone's
 *  GPU, the compositor (SurfaceFlinger) too, and the host shows its frame (hwchal direct mode); 2 (programs' own contexts and the
 *  window toolkit's, compositor on SwiftShader) and 1 (programs' own only) were the earlier values. A file "glmode" in the image's
 *  directory overrides it ("2" there goes back to the half-and-half mode). */
private const val PURE32_GPU_MODE = "3"

/** Fix for AEmulator Plus (2026-11-07): mode 3 draws the compositor on the phone's GPU, so SurfaceFlinger's frame lives on the
 *  host and nothing is left in the guest buffer. Only the engine's HWC 1.2 hwcomposer (native/hwchal, kernels 26-28 under
 *  vendor/lib/hw) knows that: it reads debug.aemu.gl and tells the host which buffer to show (present()). The HWC2 "hwc2fb"
 *  module (native/hwcomposer) that kernels 28 (arm32 layer), 30, 31, 33 and 34 ship for a 32-bit firmware does not: it copies
 *  the client target's guest memory into fb0, and that memory was never written, so fb0 stays black while SurfaceFlinger
 *  flips happily (no error anywhere). Such a tree has to keep the compositor on SwiftShader (mode 2). */
private fun pure32HwcShowsGpuFrames(root: File): Boolean =
    listOf("vendor/lib/hw", "system/vendor/lib/hw").any { d ->
        val f = File(root, "$d/hwcomposer.default.so")
        runCatching { f.isFile && String(f.readBytes(), Charsets.ISO_8859_1).contains("debug.aemu.gl") }.getOrDefault(false)
    }

/** Daemons system_server cannot live without: restarted even when init.rc marks them oneshot
 * (MIUI installd dies in the LBE security hook on start). */
private val ALWAYS_RESTART = setOf("mediaserver", "installd", "netd", "keystore")

/** Native arm64 engine: vendor daemons that only poll hardware the phone does not have (modem, DSP, TrustZone). */
private val N64_SKIP = setOf("audiod", "ATFWD-daemon", "imsqmidaemon", "loc_launcher", "cnd", "dpmd", "cnss-daemon",
    "tftp_server", "qcom-system-daemon", "hvdcp_opti", "pm-service", "mtd", "mlipayd", "vsimd", "fdpp", "perfd", "ipacm",
    "qti", "netmgrd", "port-bridge", "ims_rtp_daemon", "imsdatadaemon", "wcnss_service", "msm_irqbalance", "energy-awareness", "sscrpcd", "adsprpcd", "cdsprpcd", "audioadsprpcd")

/**
 * Одна запущенная виртуальная машина. Живёт в процессе :vm (одна на процесс: GL-мост нельзя
 * поднять дважды), заменяет собой init: готовит дерево, поднимает службы хоста (свойства, ввод,
 * звук, заглушки радио и накопителя), binderd, GL-мост и службы гостя в порядке загрузки Android.
 */
class GuestVm(val ctx: Context, val img: GuestImage, val lowPowerBoot: Boolean = false) {
    enum class State { STOPPED, PREPARING, BOOTING, RUNNING, FAILED, STOPPING }

    val paths = VmPaths(ctx, img.id)
    /** Added for AEmulator Plus (2026-11-09): the process slot this machine runs in (several machines run at once, one process each) */
    val slot = VmSlots.current()
    val kernel: Kernel64 get() = Kernel64.forApi(img.api)
    /**
     * The firmware's settings as this boot uses them. An x86 guest has no GPU bridge until the x86 build of the guest-side
     * GL library (assets/engines/kk-x86/libGLES.so) exists: a guest that is told about a GPU it cannot reach loops in
     * EGL, so the GPU and hardware UI options are off for it meanwhile (software rendering in the guest).
     */
    val settings = img.settings.let { s ->
        // Added for AEmulator Plus (2026-11-14): an x86 / x86-64 guest runs under the translator, which cannot keep the JIT's code cache
        // (one memfd mapped twice) coherent: Android 10 x86-64 SystemUI died on every start in "oat_quick_method_header.cc:44 Failed to
        // find Dex offset for PC offset 0x5b ... TunerServiceImpl.addTunable" and com.android.phone aborted in "Could not find dex_pc",
        // both with /memfd:/jit-cache frames. So the JIT is off by default for such an image: images made earlier (stored jit=true,
        // which was only the old default) are switched off once, then the setting is the user's (it can be turned on again).
        val marker = File(paths.dir, "jit-x86-default")
        if ((img.arch == GuestArch.X86 || img.arch == GuestArch.X86_64) && !marker.exists()) {
            runCatching { marker.writeText("1"); if (s.jit) ImageStore.update(ctx, img.id) { it.copy(settings = it.settings.copy(jit = false)) } }
            s.copy(jit = false)
        } else s
    }.let { s ->
        // (on the native engine the GPU bridge is an arm64 library the translated programs cannot load: off for a foreign firmware there for good,
        // except an x86-64 one: since 2026-11-14 the bridge has an x86-64 build (native/glbridge/build64-x86_64.sh, EngineAssets.X86_64_GPU_BRIDGE))
        if (img.arch != GuestArch.ARM && s.gpu &&
            !(if (img.engine == Engine.N64) img.arch == GuestArch.X86_64 && EngineAssets.exists(ctx, EngineAssets.X86_64_GPU_BRIDGE)
              // Modified for AEmulator Plus (2026-11-20): x86-32 on the KK engine uses the open i386 bridge (see EngineAssets.X86_I386_GPU_BRIDGE)
              else EngineAssets.kkX86OpenBridge(ctx, img.engine, img.arch) ||
                  EngineAssets.exists(ctx, "engines/${Engine.KK.id}${img.arch.assetSuffix}/libGLES.so"))) s.copy(gpu = false, hwui = false) else s
    }.let { s ->
        // Broadcom V3D firmware: SurfaceFlinger composes into fb0 through the emulated /dev/v3d, never through EGL, so the in-app GPU
        // bridge would show a blank surface. Software path (fb0 view) only.
        if (s.gpu && img.arch == GuestArch.ARM && BroadcomGpu.v3dFirmware(paths.root)) s.copy(gpu = false, hwui = false) else s
    }
    /** Factory-test (MMI/FTM) build: no Java framework, only a native test UI. Booted like the charging class. */
    val nativeBoot: Boolean by lazy { !lowPowerBoot && MmiBoot.frameworkless(paths.root) && MmiBoot.service(paths.root) != null }
    /** The guest draws into fb0 itself (double-buffered minui) instead of going through SurfaceFlinger. */
    val nativeUi: Boolean get() = lowPowerBoot || nativeBoot
    private val storageLease = VmStorageLease.forVm(ctx.filesDir)
    val engine get() = img.engine

    @Volatile var state = State.STOPPED
        private set

    /**
     * Modified for AEmulator Plus (2026-11-15): the guest's adbd has initialized. Shell access (the VM menu's shell and the
     * network adb server) follows this flag, not boot completion, so it works through a boot that never finishes: a stuck
     * zygote or system_server is exactly when a shell is needed. It is set once, when init would start adbd (the guest root is
     * prepared and every program the shell runs can start) and cleared when the machine stops or starts again.
     * The firmware's own adbd needs USB gadget nodes, so the host answers for it (see AdbServer).
     */
    @Volatile var adbdUp = false
        private set
    @Volatile var adbdAt = 0L
        private set
    private val adbdListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    fun onAdbd(l: (Boolean) -> Unit) { adbdListeners.add(l) }
    fun removeOnAdbd(l: (Boolean) -> Unit) { adbdListeners.remove(l) }
    private fun setAdbd(up: Boolean) {
        if (adbdUp == up) return
        adbdUp = up
        adbdAt = if (up) System.currentTimeMillis() else 0L
        adbdListeners.forEach { runCatching { it(up) } }
    }

    /** Shell and adb are offered while the guest's adbd is up and the machine is on its way up or up (not recovery). */
    val adbAvailable: Boolean get() = VmUiPolicy.adbAvailable(state.name, adbdUp, recoveryMode)

    @Volatile internal var activeRootMethod = RootMethod.NONE
        private set
    @Volatile var bootAt = 0L
        private set
    @Volatile var bootDoneAt = 0L
    private val noteBoot = OneTimeVmNote()
    @Volatile var pendingNote = img.oneTimeNote
        private set
    /** Guest reported boot completion; this does not prove that its launcher rendered. */
    @Volatile private var everBooted = false
    @Volatile private var zygoteRestarts = 0
    @Volatile private var imeRetried = false
    /** boots restarted after system_server's GC aborted on a corrupt heap (see the zygote exit handler) */
    @Volatile private var heapAbortRetries = 0
    /** the system was restarted once after system_server died in GeofenceProxy (Play services without a Chimera module) */
    @Volatile private var geofenceRetried = false
    // the boot animation has gone: the lock screen or the home screen is up (7.0+ reports boot_completed only after the user unlocks)
    @Volatile var screenUpAt = 0L
    /** Times of the zygote crashes: a system that keeps dying is stopped instead of being restarted forever. */
    private val zygoteCrashes = ArrayDeque<Long>()
    /** Why the last start failed; the screen shows [Msg.text] in the chosen language, logs get the English wording. */
    @Volatile var failure: Msg? = null
        private set
    @Volatile var surface: Surface? = null
        set(v) {
            field = v
            // (the open bridge's host renderer, GlHost, shows the frames: x86-32 on the KK engine, and since 2026-11-25 ARM guests of 2.0+ on both
            // 32-bit engines, as on the native engine)
            if (openBridge) GlHost.surface(v)
            else if (engine == Engine.KK) GlBridge.surface(v) else if (engine == Engine.N64 && supportsNativeGpuBridge) GlHost.surface(v)
        }

    /** Added for AEmulator Plus (2026-11-25): this guest draws through the open GPU bridge (GlHost) and not through the engine's glserverd, see [OpenGl] */
    val supportsNativeGpuBridge: Boolean get() =
        kernel.gpuBridge64 && (img.api !in listOf(22, 24) || img.arch == GuestArch.ARM)

    private val openBridge: Boolean get() = OpenGl.any(ctx, img, paths.dir)

    /** Added for AEmulator Plus (2026-12-01): the Vulkan bridge is installed and its host (VkHost) listens, see [VulkanBridge] */
    @Volatile private var vkBridge = false

    private val lines = CopyOnWriteArrayList<String>()
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val stateListeners = CopyOnWriteArrayList<(State) -> Unit>()
    private val logFile = File(paths.bin, "aemu.log")

    fun log(s: String) {
        val line = "${stamp()} $s"
        lines.add(line)
        while (lines.size > 2000) lines.removeAt(0)
        runCatching {
            if (engine == Engine.N64 && kernel.syncLog) FileOutputStream(logFile, true).use { it.write((line + "\n").toByteArray()); it.fd.sync() }
            else logFile.appendText(line + "\n")
        }
        listeners.forEach { runCatching { it(line) } }
    }
    fun lines(): List<String> = lines.toList()
    fun onLog(l: (String) -> Unit) { listeners.add(l) }
    fun onState(l: (State) -> Unit) { stateListeners.add(l) }
    // a window that closes (tab minimized) takes its listeners off: the machine goes on without it
    fun removeOnLog(l: (String) -> Unit) { listeners.remove(l) }
    fun removeOnState(l: (State) -> Unit) { stateListeners.remove(l) }
    private val liveStatus = LiveVmStatus(ctx.filesDir, slot)
    private fun setState(s: State) {
        state = s
        runCatching { liveStatus.publish(img.id, VmUiPolicy.active(s.name)) }
            .onFailure { log("library status: ${it.message}") }
        stateListeners.forEach { runCatching { it(s) } }
    }

    val props = PropService(paths, ::log).also {
        // x86 without a GL bridge: only the ES 1 software renderer exists, so apps must not be told ES 2 is there
        // (libEGL sets qemu.gles=2 on its own; see PropService.pinned)
        if (img.arch != GuestArch.ARM && !settings.gpu) it.pinned = setOf("qemu.gles")
    }
    /** ADB over the LAN, switched on from the VM menu */
    val adb = AdbServer(this)
    val input = InputService(paths, ::log)
    private val vibration = VibrationBridge(ctx, paths, { settings.vibration }, ::log)
    private val battery = HostBatteryBridge(ctx, paths.root, img.api, settings.hostBattery,
        { everBooted && state == State.RUNNING && !stopping && !recoveryMode && !lowPowerBoot },
        { zygoteRestarts }, { command ->
            val result = guestRunner.run(listOf("/system/bin/sh", "-c", command), 4_000)
            check(result.first == 0) { "Guest battery update failed: ${result.first}" }
        }, ::log, BatterySpoof.of(settings).takeIf { it.active })
    @Volatile private var hostBatteryDefault = settings.hostBattery
    fun setManualBattery(percent: Int, charging: Boolean) = battery.applyManual(percent, charging)
    fun resetBattery() = battery.reset(hostBatteryDefault)
    fun setHostBatteryFollowing(enabled: Boolean) { hostBatteryDefault = enabled; battery.setFollowing(enabled) }
    val hostBatteryFollowing get() = battery.following
    val hostBatteryLevel get() = battery.latest?.percent ?: 80
    val hostBatteryCharging get() = battery.latest?.status in listOf(2, 5)
    private var folderShare: FolderShare? = null
    private val motion = MotionBridge(ctx, paths, { img.api in 9..25 && engine != Engine.N64 && !recoveryMode && !nativeUi }, { settings.motionSensors }, { settings.gyroLock }, ::log)
    fun motionVisible(visible: Boolean) { motion.visible(visible) }
    fun simulateRotation() = motion.simulateRotation()
    private var currentFoldState: FoldState = FoldState.UNFOLDED
    val foldState get() = currentFoldState
    fun simulateFold(targetState: FoldState? = null): FoldState {
        val next = targetState ?: currentFoldState.next()
        currentFoldState = next
        log("display: simulated foldable screen posture change to ${next.postureName} (hinge angle=${next.hingeAngle.toInt()}°)")
        if (img.api >= 29 && !recoveryMode && !nativeUi) {
            kotlin.concurrent.thread {
                runCatching { guestShell(next.guestCommand(), 5_000) }
            }
        }
        return next
    }
    /** Mouse and keyboard: evdev nodes from libaemushim (ARM and x86-32 on the qemu engines) or from the native runner; not in recovery or framework-less boots. */
    val mouseKeyboardSupported get() = VirtualInputPolicy.mouseKeyboardSupported(engine, img.arch, recoveryMode, nativeUi, LegacyFirmware.isPreRelease(img.release))
    val mouseActive get() = settings.mouse && mouseKeyboardSupported
    val keyboardActive get() = settings.keyboard && mouseKeyboardSupported
    /** S-Pen: the sec_e-pen digitizer comes from libaemushim (qemu engines) or the native runner; not in recovery, framework-less boots or pre-1.0 builds, and only where the guest knows stylus tools (4.0+). */
    val spenSupported get() = VirtualInputPolicy.spenSupported(recoveryMode, nativeUi, LegacyFirmware.isPreRelease(img.release), img.api)
    val spenActive get() = settings.spen && spenSupported
    /** Xperia Play (R800): the slider's switch node comes from libaemushim (qemu engines, not the native arm64 one); the gamepad's keys go through the key device. */
    val xperiaPlaySupported get() = VirtualInputPolicy.xperiaPlaySupported(engine, img.model, recoveryMode, nativeUi, LegacyFirmware.isPreRelease(img.release), img.api)
    val xperiaPlayActive get() = settings.xperiaPlay && xperiaPlaySupported
    val cameraSupported get() = CameraSupport.supported(engine, img.api, img.skin) && !recoveryMode && !nativeUi
    /** Added for AEmulator Plus (2026-12-06): what each guest camera is fed with (phone camera, other phone camera, image, video, test pattern). */
    val cameraEmu = CameraEmuStore(CameraEmuStore.fileFor(ctx.filesDir, img.id), CameraEmuStore.mediaDirFor(ctx.filesDir, img.id))
    private val camera = HostCameraBridge(ctx, paths, { settings.camera && cameraSupported }, ::log, { CameraSpec.parse(settings.cameraSpec) }, cameraEmu)
    fun cameraVisible(visible: Boolean) { camera.visible(visible) }
    /** The ⋮ menu offers the camera manager while the guest has the phone's camera setting on. */
    val cameraManagerAvailable get() = settings.camera && cameraSupported
    fun guestCameras() = camera.guestCameras()
    fun hostCameraLenses() = camera.hostLenses()
    fun cameraStreaming(index: Int) = camera.streaming(index)
    /** 4.x-прошивки пишут через входной поток нашего HAL; 2.x-движок входной поток не отдаёт. */
    val microphoneSupported get() = engine == Engine.KK && img.api in 14..25 && !recoveryMode && !nativeUi
    private val microphone = MicBridge(ctx, paths, { settings.microphone && microphoneSupported }, ::log)
    fun micVisible(visible: Boolean) { microphone.visible(visible) }
    val fingerprint = FingerprintBridge(this, ::log)
    val bluetoothSupported get() = engine == Engine.KK && img.api in 16..25 && !recoveryMode && !nativeUi
    /** Added for AEmulator Plus (2026-12-05): off, the phone's whole adapter, or the emulated adapter with its manager. */
    fun btMode(): BtMode = when {
        !bluetoothSupported -> BtMode.OFF
        settings.bluetoothEmulated -> BtMode.EMULATED
        settings.bluetooth -> BtMode.HOST
        else -> BtMode.OFF
    }
    private val btStoreFile get() = BtEmuStore.fileFor(ctx.filesDir, img.id)
    private val bluetooth = BluetoothBridge(ctx, paths, ::btMode, ::log, { btStoreFile }, slot, { img.name }, { img.skin.equals("Wear", ignoreCase = true) })
    /** The ⋮ menu offers the Bluetooth manager while the emulated adapter is on. */
    val btManagerAvailable get() = btMode() == BtMode.EMULATED
    internal val btEmu get() = bluetooth.emulated
    /** Host Bluetooth permission is needed by the host mode, and by the emulated mode only once phone devices are on its list. */
    val bluetoothWantsHostPermission get() = when (btMode()) {
        BtMode.HOST -> true
        BtMode.EMULATED -> BtEmuStore(btStoreFile).state().exposedHost.isNotEmpty()
        BtMode.OFF -> false
    }
    val nfcSupported get() = NfcEmu.supported(engine, img.api, recoveryMode, nativeUi)
    val nfcActive get() = settings.nfc && nfcSupported
    /** The NFC manager's engine (idle unless the setting is on): tags come from the manager in the VM menu. */
    val nfc = NfcBridge(ctx, paths, { settings.nfc && nfcSupported }, NfcMode.byId(img.settings.nfcMode),
        { m -> runCatching { ImageStore.update(ctx, img.id) { it.copy(settings = it.settings.copy(nfcMode = m.id)) } } }, ::log)
    val gpsSupported get() = GpsEmu.supported(engine, img.api, recoveryMode, nativeUi)
    val gpsActive get() = settings.gps && gpsSupported
    /** The GPS manager's engine (idle unless the setting is on): the position comes from the manager in the VM menu and can change while the VM runs. */
    val gps = GpsBridge(paths, { settings.gps && gpsSupported }, GpsFix.decode(img.settings.gpsFix) ?: GpsFix.DEFAULT,
        { f -> runCatching { ImageStore.update(ctx, img.id) { it.copy(settings = it.settings.copy(gpsFix = f.encode())) } } }, ::log)
    val wifiSupported get() = WifiEmu.supported(engine, img.api, recoveryMode, nativeUi)
    // 2.x пишет в /dev/eac через AudioHardwareGeneric на 44,1 кГц, HAL 4.x движка — на 48 кГц
    val audio = AudioOut(paths, ::log, if (img.api < 14) 44100 else AudioOut.RATE,
        if (TreeFixer.isMtkAudio(paths.root)) "dev/aemu_pcm" else "dev/eac")
    /** CDMA modem or GSM, decided once per start: the modem and the guest's telephony properties must agree */
    private val cdmaPlan = CdmaMode.plan(img.settings, img.api, paths)
    private fun newRil(sim: SimCard, slot: Int) = RilStub(
        paths, ::log, img.settings.imei.ifBlank { VmSettings.DEFAULT_IMEI }, img.api,
        VmSettings.cleanBaseband(img.settings.baseband).ifBlank { VmSettings.defaultBaseband(img.api) },
        img.settings.networkType, sim, cdmaPlan.cdma, cdmaPlan.lteOnCdma,
        // the HIDL radio HAL's second instance (API 26+) speaks the same version as the first: both phones talk to one HAL generation
        modernHal = (slot == 0 || img.api >= 26) && NetworkType.modernHalAvailable(ctx, img) && !isPure32Tree(paths.root),
        slot = slot
    )
    val ril = newRil(img.settings.sim, 0)
    // Modified for AEmulator Plus (2026-12-07): the second slot used to exist on Android 4.4-7.1 only (a second RIL socket), so on
    // 8-13 "dual SIM" changed nothing: one IRadio/slot1, one Phone, "Creating Phone with type = 1 sub = 0" and no second SIM in Settings.
    // From 8 on the second modem is a second instance of the radio HAL service (IRadio/slot2, see TreeFixer.installRadioHal).
    private val secondaryRil = if (img.settings.dualSim && settingsRadioHalDual()) newRil(img.settings.sim2, 1) else null
    private fun settingsRadioHalDual(): Boolean = RilStub.secondSlotSupported(img.api) && (img.api < 26 ||
        (img.settings.radio && !isPure32Tree(paths.root) && !img.arch.foreign))
    // vold speaks the 6.0 volume protocol when the tree is 6.0 inside, whatever API a preview build reports
    // Added for AEmulator Plus (2026-11-30): MountService 4.x looks every volume vold reports up in the firmware's storage_list.xml and
    // calls volume.getPath() on the result without a null check (NPE in updatePublicVolumeState, "FATAL EXCEPTION IN SYSTEM PROCESS:
    // MountService#onDaemonConnected", zygote exit 137). The Rockchip RCT6103W46 list has /storage/sdcard0 (primary), /mnt/external_sd and
    // /mnt/usb_storage, but its image had been stored with sdcardPath=/mnt/sdcard and no volumes, so vold announced "/mnt/sdcard", which
    // MountService does not know. The list is read from the tree on every start, so an image profile made before this is corrected
    // without a re-import. The guest sees the same shared folder under every one of these paths (Sdcard.GUEST_PATHS).
    private val fwStorage = runCatching { app.aemu.importer.StorageList.read(paths.root) }.getOrDefault(emptyList())
    private val xmlPrimary: String = fwStorage.firstOrNull { it.primary && !it.emulated }?.mountPoint ?: img.sdcardPath
    // Added for AEmulator Plus (2026-11-30): Rockchip firmware (RCA RCT6103W46) exports EXTERNAL_STORAGE_USE_DATA (/storage/sdcard0, "used for
    // external_storage when not flash partition") next to EXTERNAL_STORAGE (/mnt/sdcard). Its MountService then registers the primary volume
    // from the first, whatever storage_list.xml says ("got storage path: /storage/sdcard0 ... primary: true" in the guest log), and dies with
    // an NPE on the /mnt/sdcard that vold announces. vold announces the path MountService registered.
    private val voldPrimary: String = img.exports["EXTERNAL_STORAGE_USE_DATA"]
        ?.takeIf { img.api in 14..22 && it.startsWith("/") && !it.startsWith("/storage/emulated") && fwStorage.none { v -> v.mountPoint == it } }
        ?: xmlPrimary
    private val voldOthers: List<String> = fwStorage.filter { !it.emulated }.map { if (it.mountPoint == xmlPrimary) voldPrimary else it.mountPoint }.ifEmpty { img.volumes }
    init {
        if (voldPrimary != img.sdcardPath || voldOthers != img.volumes)
            log("vold: volumes from the firmware's storage_list.xml: primary $voldPrimary, listed ${voldOthers.joinToString().ifEmpty { "-" }} (the image profile says ${img.sdcardPath}, ${img.volumes.joinToString().ifEmpty { "-" }})")
    }
    val vold = VoldStub(paths, voldPrimary, ::log, others = voldOthers, api = BionicProbe.ruleApi(paths.root, img.api), onStorageState = ::setStorageState)
    /** Android 1.0-2.1 take the card state from this property (Settings > Storage shows "unknown" without it) */
    private fun setStorageState(v: String) { if (img.api in 1..7) props.put(VoldStub.STATE_PROP, v) }
    var onFrame: (() -> Unit)? = null
    @Volatile var screenTiming: (() -> String)? = null
    val frames = FrameBell(paths, ::log) { onFrame?.invoke() }
    private val events = EventsSink(paths, ::log)
    private val logd = LogdSink(paths, ::log)
    /** notification / battery LED of the guest (lights HAL → /dev/aemu_lights) */
    val lights = Lights(paths.root, ::log)
    /** the phone's accelerometer and vibration motor for the guest */
    val sensors = Sensors(ctx, paths.root, ::log)
    /** the phone's microphone for the guest (audio HAL input → /dev/aemu_mic) */
    val mic = AudioIn(ctx, paths.root, ::log)
    /** the phone's cameras for the guest (camera HAL → /dev/socket/aemu_cam) */
    val cameraFeed = CameraFeed(ctx, paths, ::log)
    @Volatile private var lmk: GuestLmk? = null
    val net = NetProxy(ctx, paths, ::log)
    /** the HTTP debugger of this VM (see app.aemu.netdebug); only started when the setting is on */
    val netDebug = app.aemu.netdebug.NetDebugger(File(paths.dir, "netdebug"), File(ctx.filesDir, "netdebug-ca"), ::log)
    private val dns = DnsProxy(paths, img.api, ::log, img.engine == Engine.N64 && Kernel64.forApi(img.api).dnsLayoutProbe)
    /** Cupcake/Donut (API <= 4) have no multitouch: their EventHub only accepts ABS_X/ABS_Y/ABS_PRESSURE + BTN_TOUCH. */
    private fun singleTouchWanted(s: VmSettings) = s.mtMode == 4 || img.api <= 4
    private fun effectiveMtMode(s: VmSettings) = if (singleTouchWanted(s)) 4 else s.mtMode

    val runner by lazy { GuestRunner(paths, img.copy(settings = settings)) }

    private val extraStubs = ArrayList<VoldStub>()
    private val procs = LinkedHashMap<String, Process>()
    private val lazyStarts = HashMap<String, Int>()
    private val pgids = LinkedHashSet<Int>()
    @Volatile private var stopping = false

    /**
     * Android 17's ZygoteProcess also talks to a "zygote_compat" socket (the page-size compatibility zygote). Nothing
     * here runs that service, so its socket never exists and system_server's connect at boot completion fails with
     * ENOENT ("Failed to inform zygote of boot_completed"): system_server kills itself, zygote exits with 137. This
     * stand-in listens on that socket and speaks enough of the zygote protocol for that call to finish.
     *
     * Swallowing the bytes is not enough: ZygoteState.connect() always sends "--query-abi-list" first and blocks in
     * readInt() for the answer, while holding ZygoteProcess.mLock and before it gets to "--boot-completed". With no
     * answer, system_server's boot-completion thread hung there for ever, so AMS.finishBooting never went on and
     * sys.boot_completed was never set (the guest stayed in BOOTING with the home screen already up).
     * Commands are "<n>\n" followed by n argument lines; "--boot-completed" is answered with an int status 0 as well (Android 17 reads it), the others answer as the
     * real zygote does (a length-prefixed ABI list, or an int status 0). A command this stand-in cannot carry out
     * (it cannot fork) closes the connection, so the caller gets an error instead of waiting for ever.
     */
    private val zygoteCompat by lazy {
        UnixServer(paths.socket("zygote_compat"), "zygote_compat") { c ->
            val ins = c.inputStream
            val out = c.outputStream
            fun line(): String? {
                val sb = StringBuilder()
                while (true) {
                    val b = ins.read()
                    if (b < 0) return if (sb.isEmpty()) null else sb.toString()
                    if (b == '\n'.code) return sb.toString()
                    sb.append(b.toChar())
                }
            }
            fun writeInt(v: Int) {
                out.write(byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()))
                out.flush()
            }
            while (!stopping) {
                val n = line()?.trim()?.toIntOrNull() ?: break
                if (n < 1 || n > 1024) break
                val args = ArrayList<String>(n)
                for (i in 0 until n) args += line() ?: return@UnixServer
                val cmd = args[0].trim()
                when {
                    cmd == "--query-abi-list" -> {
                        val abis = compatAbiList()
                        val b = abis.toByteArray(Charsets.US_ASCII)
                        writeInt(b.size)
                        out.write(b)
                        out.flush()
                        log("zygote_compat: ABI list asked, answered \"$abis\"")
                    }
                    cmd == "--boot-completed" -> {
                        log("zygote_compat: boot-completed received")
                        // Android 17's ZygoteProcess waits for an int status after this command (system_server's android.display
                        // thread sat in recvmsg on this socket for ever, inside AMS.finishBooting, so sys.boot_completed was never set)
                        writeInt(0)
                        forceBootFlagIfStuck()
                    }
                    cmd == "--set-api-denylist-exemptions" ||
                        cmd.startsWith("--hidden-api-log-sampling-rate=") ||
                        cmd.startsWith("--hidden-api-statslog-sampling-rate=") -> writeInt(0)
                    else -> {
                        log("zygote_compat: cannot carry out \"$cmd\" (no fork here), closing the connection")
                        return@UnixServer
                    }
                }
            }
        }
    }

    /**
     * Stand-in for tombstoned's java-trace socket. ART's SignalCatcher (SIGQUIT) and the watchdog's ANR dump ask tombstoned
     * for a file to write the Java thread stacks into; the guest tree runs no tombstoned, so every dump failed with
     * "failed to connect to tombstoned" and the ANR files held thread wait channels only: no way to see what system_server
     * is blocked on. Protocol (debuggerd/protocol.h): the client sends a kDumpRequest packet over a SEQPACKET socket and
     * receives a packet of the same size with type kPerformDump (2) and one fd to write the dump into; it closes the
     * connection (after a kCompletedDump packet) when done. The dumps land in data/anr/trace_<n>, which the diag export picks up.
     */
    private val tombstonedTrace by lazy {
        val seq = java.util.concurrent.atomic.AtomicInteger(0)
        UnixServer(paths.socket("tombstoned_java_trace"), "tombstoned", android.net.LocalSocket.SOCKET_SEQPACKET) { c ->
            val buf = ByteArray(64)
            val n = c.inputStream.read(buf)
            if (n <= 0) return@UnixServer
            val dir = File(paths.root, "data/anr").apply { mkdirs() }
            val f = File(dir, "trace_" + String.format("%02d", seq.getAndIncrement() % 100))
            java.io.RandomAccessFile(f, "rw").use { raf ->
                raf.setLength(0)
                runCatching { android.system.Os.chmod(f.absolutePath, "666".toInt(8)) }
                buf[0] = 2   // kPerformDump
                c.setFileDescriptorsForSend(arrayOf(raf.fd))
                c.outputStream.write(buf, 0, n)
                log("tombstoned: java trace requested, writing to data/anr/${f.name}")
                val tmp = ByteArray(64)
                while (c.inputStream.read(tmp) > 0) { /* kCompletedDump, then EOF */ }
            }
        }
    }

    /** What the compat zygote reports as its ABIs: all of the guest's, so any ABI the caller matches against is there. */
    private fun compatAbiList(): String {
        fun prop(k: String) = props.get(k)?.trim()?.takeIf { it.isNotEmpty() }
        return prop("ro.product.cpu.abilist")
            ?: listOfNotNull(prop("ro.product.cpu.abilist64"), prop("ro.product.cpu.abilist32")).joinToString(",").ifEmpty { null }
            ?: "arm64-v8a,armeabi-v7a,armeabi"
    }

    // ------------------------------------------------------------------ загрузка

    // Added for AEmulator Plus (2026-11-29): dev/.aemu-trace.log is emptied by the first traced service of a boot, not by each of them
    @Volatile private var traceLogReset = false

    @Synchronized fun boot() {
        traceLogReset = false
        if (state == State.BOOTING || state == State.RUNNING || state == State.PREPARING) return
        try { storageLease.acquire() } catch (t: Throwable) {
            failure = Msg("VM storage is busy: ${t.message}", R.string.vmfail_storage_busy, t.message)
            log(failure!!.english)
            setState(State.FAILED)
            return
        }
        stopping = false
        failure = null
        setAdbd(false)
        setState(State.PREPARING)
        try {
            runnerRef?.chainsDdSu = null
            runnerRef?.superSuQemu = false
            activeRootMethod = ImageStore.get(ctx, img.id)?.settings?.rootMethod ?: settings.rootMethod
            if (recoveryMode || lowPowerBoot || nativeBoot) activeRootMethod = RootMethod.NONE
            if (GuestRunner.usesDirectNative32(img)) activeRootMethod = RootMethod.NONE
            if (recoveryMode) doRecovery() else if (lowPowerBoot) doCharging() else if (nativeBoot) doMmi() else doBoot()
        } catch (t: Throwable) {
            vibration.stop()
            battery.stop()
            camera.stop()
            bluetooth.stop()
            motion.stop()
            failure = Msg.of(t)
            log("✖ boot aborted: $failure")
            setState(State.FAILED)
        }
    }

    /** Boot the firmware's recovery (RecoveryImage) instead of Android. */
    @Volatile var recoveryMode = false
    /** Partition seat boot in progress: the ramdisk /init runs the boot, the plan stands down. */
    @Volatile var seatMode = false
    /** recovery framebuffer format for the screen view: 0 RGB565, 1 RGBA/RGBX_8888, 2 BGRA_8888 */
    @Volatile var recoveryFormat = 0

    /** Native firmware charging class only: no Android framework or normal boot plan. */
    private fun doCharging() {
        paths.bin.mkdirs()
        logFile.writeText("")
        log("Offline charging boot: ${img.name}")
        val services = ChargingBoot.services(paths.root, img.api)
        killLeftovers()
        HostNative.limitStackSafe()
        TreeFixer(ctx, paths, img, ::log).fixup()
        battery.start()
        File(paths.root, "dev/tty0").delete() // minui cannot use host VT ioctls
        val sysLink = File(paths.bin, "sys")
        if (!java.nio.file.Files.exists(sysLink.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            android.system.Os.symlink(File(paths.root, "sys").path, sysLink.path)
        if (!props.prepare(ChargingBoot.properties + ("ro.aemu.host" to "qemu-user"))) error("property area not ready")
        props.onSet = { k, v -> if (k == "sys.powerctl") powerRequest(v) }
        props.onCtl = { start, name, _ ->
            services.firstOrNull { it.name == name }?.let { service ->
                if (start && !stopping) startService(ChargingBoot.runtimeService(paths.root, service))
                else synchronized(procs) { procs.remove(name) }?.destroyForcibly()
            }
        }
        props.serve()
        input.rateHz = settings.touchHz
        input.mtMode = effectiveMtMode(settings)
        input.legacyMouseButton = LegacyFirmware.isPreRelease(img.release)
        input.touchEnabled = !LegacyFirmware.isPreRelease(img.release)
        input.astoria = HyperVGraphics.isTree(paths.root)   // 2026-11-30: Project A takes input over its UserInput channels
        input.serve()
        frames.serve()
        power.writeText("")
        bootAt = System.currentTimeMillis()
        setState(State.BOOTING)
        services.forEach { service ->
            if (stopping) return
            startService(ChargingBoot.runtimeService(paths.root, service))
        }
        setState(State.RUNNING)
        log("Charging services started: ${services.joinToString { it.name }}; Android framework not started")
        Thread({
            val renderers = services.filter { it.name != "healthd-charger" }.ifEmpty { services }
            while (!stopping) {
                Thread.sleep(500)
                if (power.length() > 0) { val request = power.readText().trim(); power.writeText(""); powerRequest(request) }
                val exited = renderers.firstOrNull { service -> synchronized(procs) { procs[service.name]?.isAlive != true } }
                if (exited != null && !stopping) {
                    failure = Msg("Charging service ${exited.name} exited. Check its host log; vendor hardware support may be missing.", R.string.vmfail_charging_service_exited, exited.name)
                    log(failure!!.english); setState(State.FAILED); break
                }
            }
        }, "charging-watchdog").apply { isDaemon = true; start() }
    }

    /**
     * Framework-less factory build (ZTE MMI, Qualcomm FFBM…): run just its native test program. Same recipe as
     * doCharging — fb0 and input come from the host; no zygote and no SurfaceFlinger, but binderd + servicemanager run because vendor libs link libbinder.
     */
    private fun doMmi() {
        paths.bin.mkdirs()
        runCatching { logFile.writeText("") }
        log("image \"${img.name}\": ${img.displayVersion}, native MMI/FTM boot (no Android framework)")
        val service = MmiBoot.service(paths.root) ?: error("no MMI/FTM test program found in this firmware")
        val qemu = paths.nativeBin(img.arch.translator(engine))
        if (!qemu.canExecute()) error(translatorMissing(qemu.name))
        val others = MmiBoot.controllable(paths.root)
        killLeftovers()
        HostNative.limitStackSafe()
        TreeFixer(ctx, paths, img, ::log).fixup()
        File(paths.root, "dev/tty0").delete() // minui cannot use host VT ioctls (KDSETMODE)
        val sysLink = File(paths.bin, "sys")
        if (!java.nio.file.Files.exists(sysLink.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            android.system.Os.symlink(File(paths.root, "sys").path, sysLink.path)
        // mmi opens fonts as "system/fonts/..." (no leading slash), i.e. relative to the cwd; init runs it from "/"
        for (n in listOf("system", "vendor")) {
            val l = File(paths.bin, n)
            if (!java.nio.file.Files.exists(l.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                runCatching { android.system.Os.symlink(File(paths.root, n).path, l.path) }
        }
        val serial = VmSettings.cleanSerial(settings.serial).ifBlank { VmSettings.DEFAULT_SERIAL }
        val overrides = LinkedHashMap(MmiBoot.properties)
        overrides["ro.aemu.host"] = "qemu-user"
        overrides["ro.serialno"] = serial
        overrides["ro.boot.serialno"] = serial
        VmSettings.cleanBaseband(settings.baseband).takeIf { it.isNotEmpty() }?.let { overrides["gsm.version.baseband"] = it }
        overrides["persist.sys.timezone"] = gmtZone()
        // debugging: run/props.extra — key=value lines on top of everything else
        File(paths.bin, "props.extra").takeIf { it.isFile }?.readLines()?.forEach { l ->
            val k = l.substringBefore('=').trim()
            if (k.isNotEmpty() && !k.startsWith("#") && l.contains('=')) overrides[k] = l.substringAfter('=').trim()
        }
        if (!props.prepare(overrides)) error("property area not ready")
        props.onSet = { k, v -> if (k == "sys.powerctl") powerRequest(v) }
        // the test program starts helper daemons (ztediag, getlog…) through ctl.start
        props.onCtl = { start, name, _ ->
            val def = others[name]
            if (def == null) log("ctl.${if (start) "start" else "stop"} $name: not started (no guest binary)")
            else {
                synchronized(procs) { procs.remove(name) }?.destroyForcibly()
                if (start && !stopping) Thread { runCatching { startService(def) } }.start()
            }
        }
        props.serve()
        input.rateHz = settings.touchHz
        // factory test code is written for the device's kernel touch driver: MT type B (mode 5) unless a mode was chosen explicitly
        input.mtMode = if (settings.mtMode == 0 || settings.mtMode == 4) 5 else settings.mtMode
        input.multiPerPid = true // the factory test opens event0 twice (minui + touch probe); the second connection must not evict the first
        input.serve()
        frames.serve()
        runCatching { power.writeText(""); power.setWritable(true, false) }
        Keeper.hold(ctx, img.name)
        bootAt = System.currentTimeMillis()
        bootDoneAt = 0
        setState(State.BOOTING)
        // The vendor libs mmi pulls in (mmi_led.so, libmm-disp-apis.so, hwcomposer…) link libbinder, which starts a binder
        // thread pool. Without binderd every BINDER_WRITE_READ fails with ENOTCONN, and libbinder's joinThreadPool()
        // abort()s on any error except TIMED_OUT/ECONNREFUSED/EBADF ("returned unexpected error -107, aborting"):
        // that was the SIGABRT after ~13 s. On the device the kernel binder is simply idle, so run binderd the same way.
        paths.binderSock.delete()
        paths.creds.let { d -> d.listFiles()?.forEach { it.delete() }; d.mkdirs() }
        startBinder()
        if (!waitFor("binder socket", 15_000) { paths.binderSock.exists() }) error("binderd failed to start")
        // FFBM starts servicemanager too (srvmag_ffbm); without it getService() would just stall or fail
        startService(GuestService("servicemanager", listOf("/system/bin/servicemanager"), optional = true))
        // The "Versions" page (mmi_product.so) calls modem_api_init()/modem_read_nv() from libmodemapi, which speak QMI to a
        // modem that does not exist here: libqmi_cci dereferences a bad client handle (SIGSEGV in the page's worker thread)
        // or the page waits forever and the UI never gets its text or its Back key. These three are all mmi_product imports.
        runCatching {
            val modemapi = File(paths.root, "system/lib/libmodemapi.so")
            if (modemapi.isFile) {
                val n = ElfPatch.returnZero(modemapi, setOf("modem_api_init", "modem_api_release", "modem_read_nv"))
                if (n > 0) log("modem API: no modem here, init/read_nv answer at once ($n func.)")
            }
        }.onFailure { log("modem API patch failed: ${it.message}") }
        // diagnostics without adb: the guest's system calls go to the service log (see dumpMmiLog)
        // Tracing slows the factory UI to a crawl (every redraw prints hundreds of lines): opt in with run/strace.keep.
        runCatching {
            val flag = File(paths.bin, "strace.${service.name}")
            if (File(paths.bin, "strace.keep").exists()) flag.createNewFile() else flag.delete()
            paths.log(service.name).delete() // one run per log, not tens of megabytes of old ones
        }
        startService(service)
        setState(State.RUNNING)
        log("MMI started: ${service.argv.joinToString(" ")}; Android framework not started")
        Thread({
            while (!stopping) {
                Thread.sleep(500)
                if (power.length() > 0) { val request = power.readText().trim(); power.writeText(""); powerRequest(request) }
                val dead = synchronized(procs) { procs[service.name]?.isAlive != true }
                if (dead && !stopping && !powerHandled) {
                    val code = synchronized(procs) { procs[service.name] }?.let { runCatching { it.exitValue() }.getOrNull() }
                    failure = Msg("MMI program ${service.argv.first()} exited (code ${code ?: "?"}). See the ${service.name} log in the VM log folder; missing vendor hardware is expected, a crash is not.",
                        R.string.vmfail_mmi_program_exited, service.argv.first(), code ?: "?", service.name)
                    log("✖ $failure"); dumpMmiLog(service.name); setState(State.FAILED); break
                }
            }
        }, "mmi-watchdog").apply { isDaemon = true; start() }
    }

    /** Copies the interesting part of the MMI program's own log into the VM log, which the app can show. */
    private fun dumpMmiLog(name: String) {
        runCatching {
            val f = paths.log(name)
            val len = f.length()
            val text = java.io.RandomAccessFile(f, "r").use { r ->
                val n = minOf(len, 600_000L).toInt(); r.seek(len - n)
                val b = ByteArray(n); r.readFully(b); String(b, Charsets.ISO_8859_1)
            }
            val lines = text.lines().map { it.take(220) }
            val key = Regex("fb0|graphics|tty0|/dev/input|ioctl|mmap|openat|open\\(|ENOENT|EACCES|EINVAL|error|fail|FATAL|cannot|can't|could not|not found", RegexOption.IGNORE_CASE)
            log("── ${name} log: ${lines.size} lines, last 40 ──")
            lines.takeLast(40).forEach { log("  $it") }
            val picked = lines.dropLast(40).filter { key.containsMatchIn(it) && !it.contains("EVIOCGBIT") }.takeLast(80)
            log("── ${name} log: ${picked.size} earlier lines about display/input/errors ──")
            picked.forEach { log("  $it") }
        }.onFailure { log("cannot read the $name log: ${it.message}") }
    }

    private fun doRecovery() {
        paths.bin.mkdirs()
        runCatching { logFile.writeText("") }
        log("image \"${img.name}\": recovery mode")
        if (!RecoveryImage.installed(paths)) error("this firmware has no recovery installed")
        val is64 = RecoveryImage.isElf64(paths)
        val qemu = paths.nativeBin(if (is64) kernel.runner else img.arch.translator(Engine.KK))
        if (!is64 && !(img.arch == GuestArch.ARM && img.settings.native32 && CpuInfo.hasAArch32) && !qemu.canExecute()) error(translatorMissing(qemu.name))
        killLeftovers()
        HostNative.limitStackSafe()
        TreeFixer(ctx, paths, img, ::log).fixup()   // framebuffer, input node
        battery.start()
        val sd = Sdcard.setup(ctx, paths, img, ::log)
        folderShare = sd?.let {
            FolderShare(it, File(paths.bin, "folder-share.state"), ::log).also { f ->
                f.setEnabled(settings.folderShare && FolderShare.access(ctx))
                f.start()
            }
        }
        val prep = RecoveryImage.prepare(paths, sd, ::log, img.api, settings)
        input.sinkProtocolB = prep.touchProtocolB
        prep.format?.let { recoveryFormat = it; log("recovery framebuffer: ${when (it) { 0 -> "RGB565"; 2 -> "BGRA_8888"; else -> "32-bit RGBX" }}") }
        input.rateHz = settings.touchHz
        input.mtMode = when {
            is64 -> 0
            prep.preloadedTouchProtocolB -> 5
            else -> settings.mtMode
        }
        input.wide = is64
        input.trackballEnabled = false
        input.serve()
        runCatching {
            val recoveryInput = File(RecoveryImage.dir(paths), "dev/input")
            val ev = File(recoveryInput, "event0")

            for (name in listOf("event0", "event1", "event2", "event3")) {
                java.nio.file.Files.deleteIfExists(File(recoveryInput, name).toPath())
            }
            if (is64) {
                check(ev.createNewFile()) { "Cannot create the recovery input node" }
            } else {
                input.openRecoveryFifo(ev)
            }
        }.onFailure { log("recovery: no input channel: ${it.message}") }
        val (w, h) = runCatching { File(paths.root, "dhd.fbgeom").readText().trim().split(Regex("\\s+")).map { it.toInt() } }
            .getOrNull()?.takeIf { it.size >= 2 }?.let { it[0] to it[1] } ?: (settings.width to settings.height)
        val r = RecoveryImage.dir(paths)
        runCatching { File(r, "tmp/recovery.log").delete() }
        runCatching { File(paths.bin, "recovery.trace").delete() }
        // debugging: run/recovery.strace traces the guest's system calls into run/recovery.trace
        val trace = if (File(paths.bin, "recovery.strace").exists()) {
            log("recovery: tracing system calls into run/recovery.trace")
            listOf("-strace", "-D", File(paths.bin, "recovery.trace").absolutePath)
        } else emptyList()
        val cmd = when {
            img.arch == GuestArch.ARM && img.settings.native32 && CpuInfo.hasAArch32 && !is64 -> listOf(File(r, "sbin/recovery").absolutePath)
            is64 -> listOf(qemu.absolutePath, "/sbin/recovery", File(r, "sbin/recovery").absolutePath)
            else -> listOf(qemu.absolutePath, "-L", r.absolutePath, "-0", "/sbin/recovery") + trace + File(r, "sbin/recovery").absolutePath
        }
        val pb = ProcessBuilder(cmd)
            .directory(r).redirectErrorStream(true).redirectOutput(File(paths.bin, "recovery.out"))
        pb.environment().clear()
        pb.environment().putAll(mapOf(
            "PATH" to "/sbin:/system/bin", "LD_LIBRARY_PATH" to ".:/sbin", "ANDROID_ROOT" to "/system", "ANDROID_DATA" to "/data",
            "EXTERNAL_STORAGE" to "/sdcard", "TZ" to "UTC",
            "LD_PRELOAD" to "/sbin/librecshim.so:/sbin/libaemushim.so", "AEMU_MOUNTS" to "/sdcard:/data:/system:/cache:/emmc:/external_sd:/usb-otg",
            "DHD_FB_W" to "$w", "DHD_FB_H" to "$h", "DHD_IN_W" to "$w", "DHD_IN_H" to "$h",
            "DHD_INPUT" to paths.inputSock.absolutePath,
        ))
        if (is64) {
            val env = pb.environment()

            env.remove("LD_PRELOAD")
            env["AEMU64_ROOT"] = r.absolutePath
            env["AEMU64_INPUT"] = paths.inputSock.absolutePath
        }
        powerHandled = false
        bootAt = System.currentTimeMillis()
        val p = pb.start()
        synchronized(procs) { procs["recovery"] = p }
        setState(State.RUNNING)
        log("recovery started (${w}x$h)")
        // pixel format the recovery draws in, from its own log ("Pixel format: BGRA_8888", TWRP)
        Thread {
            val rlog = File(r, "tmp/recovery.log")
            repeat(40) {
                if (!p.isAlive || stopping) return@Thread
                val t = runCatching { rlog.readText() }.getOrDefault("")
                val fmt = Regex("Pixel format: (BGRA_8888|RGBX_8888|RGBA_8888|RGB_565)").findAll(t).lastOrNull()?.groupValues?.get(1)
                if (fmt != null) {
                    recoveryFormat = when (fmt) { "BGRA_8888" -> 2; "RGB_565" -> 0; else -> 1 }
                    log("recovery draws $fmt")
                    return@Thread
                }
                Thread.sleep(250)
            }
        }.start()
        // reboot requests of the recovery (librecshim → /dev/aemu_power)
        val power = File(r, "dev/aemu_power")
        Thread {
            while (p.isAlive && !stopping) {
                if (power.length() > 0) {
                    val v = runCatching { power.readText().trim() }.getOrDefault("reboot"); power.writeText("")
                    powerRequest(v); break
                }
                Thread.sleep(500)
            }
        }.start()
        Thread {
            val code = runCatching { p.waitFor() }.getOrDefault(-1)
            if (stopping || powerHandled) return@Thread
            // a normal "reboot system now" writes its request to /dev/aemu_power and then exits: honour it before calling this a failure
            val pw = File(RecoveryImage.dir(paths), "dev/aemu_power")
            val req = if (pw.length() > 0) runCatching { pw.readText().trim() }.getOrDefault("") else ""
            if (req.isNotEmpty()) { runCatching { pw.writeText("") }; powerRequest(req); return@Thread }
            powerHandled = true
            // 159 = 128 + SIGSYS: Android's app sandbox killed the translator inside a system call it does not allow, and says
            // nothing. Trace the next try so the log names the call (run/recovery.trace, also in the saved recovery log).
            if (code == 159) runCatching {
                File(paths.bin, "recovery.strace").createNewFile()
                log("recovery: killed by the sandbox (SIGSYS); the next try traces its system calls")
            }
            // do not fall through to the system: keep the evidence and let the person choose (retry recovery / boot system)
            recoveryEnded("recovery process exited by itself (code $code) after ${(System.currentTimeMillis() - bootAt) / 1000.0} s",
                "exit code $code")
        }.start()
    }

    /** A recovery that quits (or asks to reboot) right after it started is a failure, not a reboot request. */
    private fun recoveryEarlyExit(): Boolean = recoveryMode && System.currentTimeMillis() - bootAt < RECOVERY_EARLY_MS

    /**
     * The recovery ended without the person asking for it. Saves what the recovery and the host said to run/recovery-last.log
     * (the next start truncates aemu.log), writes the tail into the host log, and parks the VM in FAILED so the screen can offer
     * "try recovery again" / "boot the system".
     */
    private fun recoveryEnded(what: String, shortWhat: String) {
        log("✖ $what")
        val r = RecoveryImage.dir(paths)
        val recLog = runCatching { File(r, "tmp/recovery.log").readLines() }.getOrDefault(emptyList())
        val recOut = runCatching { File(paths.bin, "recovery.out").readLines() }.getOrDefault(emptyList())
        log("recovery: tmp/recovery.log ${if (recLog.isEmpty()) "is empty or missing" else "(last ${minOf(40, recLog.size)} of ${recLog.size} lines)"}")
        recLog.takeLast(40).forEach { log("  recovery.log| $it") }
        log("recovery: stdout/stderr ${if (recOut.isEmpty()) "is empty (a recovery writes its messages to tmp/recovery.log)" else "(last ${minOf(40, recOut.size)} lines)"}")
        recOut.takeLast(40).forEach { log("  recovery.out| $it") }
        runCatching {
            File(paths.bin, "recovery-last.log").writeText(buildString {
                append("=== host log (aemu.log) ===\n"); this@GuestVm.lines().forEach { append(it).append('\n') }
                append("\n=== recovery tmp/recovery.log (last 400 lines) ===\n"); recLog.takeLast(400).forEach { append(it).append('\n') }
                append("\n=== recovery stdout/stderr (run/recovery.out, last 400 lines) ===\n"); recOut.takeLast(400).forEach { append(it).append('\n') }
                val tr = runCatching { File(paths.bin, "recovery.trace").readLines() }.getOrDefault(emptyList())
                if (tr.isNotEmpty()) { append("\n=== system calls (run/recovery.trace, last 150 of ${tr.size} lines) ===\n"); tr.takeLast(150).forEach { append(it).append('\n') } }
            })
            log("recovery: log saved to run/recovery-last.log (it is kept across restarts and goes into the exported log bundle)")
        }.onFailure { log("recovery: could not save the log: ${it.message}") }
        synchronized(procs) { procs["recovery"] }?.let { runCatching { it.destroyForcibly() } }
        failure = Msg("Recovery stopped on its own ($shortWhat). Its log was saved to run/recovery-last.log.",
            R.string.vmfail_recovery_exited, shortWhat)
        setState(State.FAILED)
    }

    /** Why a translator cannot be started. The x86-32 one is a separate build of the same QEMU that may be absent from an APK. */
    private fun translatorMissing(name: String): String = when {
        name == GuestArch.X86.qemuLib -> "this firmware is x86 and the x86 translator ($name) is not in this build of the app"
        // Added for AEmulator Plus (2026-11-04): the stock translators of the native engine
        name == GuestArch.X86.n64Lib32 || name == GuestArch.X86_64.n64Lib64 ->
            "this firmware is ${img.arch.id} and the translator ($name) is not in this build of the app"
        else -> "translator $name is not executable"
    }

    /** A pre-1.0 tree (see LegacyFirmware.isLegacyLayout): the stubs below are for 1.5+ and cannot start on it. */
    private val legacyFw: Boolean by lazy { LegacyFirmware.isLegacyLayout(paths.root) }

    /** The services of the image. For a pre-1.0 tree the list made now: an image imported earlier has its runtime under another name. */
    private fun storedServices(): List<GuestService> = if (legacyFw) servicePlan() else img.services

    /**
     * The seat boot hands the guest to its own init, and init's SELinux stage
     * expects the kernel's selinuxfs at /sys/fs/selinux — the guest's /sys is a
     * static tree with no such directory, and init aborts when it cannot open
     * selinux/null for its stdio. Plant the shape the load path touches, as
     * plain files in the tree (the supervisor rewrites /sys/fs/selinux paths
     * into the tree): null and load are empty sinks, the rest carry the values
     * a permissive single-policy boot reports. Rebuilt fresh every seat boot;
     * query nodes (access/context/create) are deliberately not faked.
     */
    private fun plantSelinuxfs() {
        runCatching {
            val dir = File(paths.root, "sys/fs/selinux")
            dir.mkdirs()
            File(dir, "null").writeText("")
            File(dir, "load").writeText("")
            File(dir, "enforce").writeText("0")
            File(dir, "checkreqprot").writeText("0")
            File(dir, "policyvers").writeText("30")
            File(dir, "deny_unknown").writeText("1")
            log("seat: planted selinuxfs shape (6 nodes)")
        }.onFailure { log("seat: selinuxfs plant failed: ${it.message}") }
    }

    /**
     * The seat boot: start the one process the host starts in this mode — the boot image
     * ramdisk's /init, under the supervisor, with the seat flag in its environment. It
     * mounts, sets up and hands over itself; the boot is reported through the same
     * sys.boot_completed property as a plan boot (onProp). If /init dies, the session is
     * over: on a device nothing outlives it either.
     */
    private fun startSeatInit(r: GuestRunner) {
        log("seat: plan suppressed, starting the ramdisk /init as the first guest process")
        plantSelinuxfs()
        glUp()   // the plan loop calls this before SurfaceFlinger/zygote; the seat's init starts them itself, so it is due now
        spawn("init", r.cmdline(listOf("/init")), r.env(mapOf("AEMU64_SEAT" to "1")))
        val p = synchronized(procs) { procs["init"] }
        Thread({
            val code = runCatching { p?.waitFor() }.getOrDefault(-1)
            if (!stopping) {
                failure = Msg("the seat /init exited, code $code")
                log("✖ seat: /init exited, code $code" + if (bootDoneAt == 0L) " (before the boot completed)" else "")
                setState(State.FAILED)
            }
        }, "seat-init-watch").apply { isDaemon = true; start() }
        watchdog()
    }

    private fun doBoot() {
        paths.bin.mkdirs()
        x86Proto8AtBoot = BinderProtocol.x86Learned8(paths.bin)
        runCatching { logFile.writeText("") }
        log("image \"${img.name}\": ${img.displayVersion}, ${img.skin}, engine ${engine.title}")
        if (img.arch != GuestArch.ARM && engine == Engine.N64)
            log("· guest architecture ${img.arch.id} on the native engine: translators ${img.arch.n64Translators.joinToString(" + ")}, the engine's arm64 guest files are not installed, GPU off")
        else if (img.arch != GuestArch.ARM) log("· guest architecture ${img.arch.id}: translator ${img.arch.qemuLib}, no helper shims until the ${img.arch.id} builds are in assets/engines/*${img.arch.assetSuffix}")
        else if (QemuFallback.enabled(paths)) log("translator: ${engine.qemu} (guest mmap base ${QemuFallback.MMAP_BASE})")
        // pre-1.0 firmware keeps its Java libraries in system/javalib and links its programs against /android: make both names
        // resolve first (a tree imported without them is repaired here), then look for the framework
        LegacyFirmware.ensureLayout(paths.root, ::log)
        if (!File(paths.root, "system/framework").isDirectory) error("firmware tree missing: no system/framework (or system/javalib) in the imported tree")
        if (MmiBoot.frameworkless(paths.root))
            error("this firmware has no Android framework (system/framework/framework.jar) and no native MMI/FTM test program to run instead")
        val preOne = engine != Engine.N64 && img.arch == GuestArch.ARM && LegacyFirmware.isPreRelease(img.release) &&
            paths.nativeBin(LegacyFirmware.PRE_RELEASE_TRANSLATOR).canExecute()
        val qemu = paths.nativeBin(if (engine == Engine.N64) kernel.runner else if (preOne) LegacyFirmware.PRE_RELEASE_TRANSLATOR else img.arch.translator(engine))
        if (!qemu.canExecute()) error(translatorMissing(qemu.name))
        if (preOne) log("translator: ${LegacyFirmware.PRE_RELEASE_TRANSLATOR} (pre-1.0 build: readable memory is executable)")
        if (engine == Engine.N64) log("· kernel ${kernel.tag} (${kernel.runner})")
        // Added for AEmulator Plus (2026-11-04): an x86 / x86-64 firmware on the native engine. The runner starts the stock
        // qemu-i386 for its 32-bit programs and qemu-x86_64 for its 64-bit ones (see native/guest64/<api>/run64.c, AEMU64_QEMU64).
        if (engine == Engine.N64 && img.arch.foreign) {
            val arch = img.arch
            if (!arch.runsOnNative(img.api)) error("${arch.id} firmware needs Android ${if (arch == GuestArch.X86) "8.0" else "5.0"} or newer on the native engine (this one is API ${img.api})")
            // x86-64: the 64-bit translator is a must, the 32-bit one only where the firmware has a 32-bit side
            val needed = if (arch.n64Lib64 != null) listOf(arch.n64Lib64) else listOf(arch.n64Lib32)
            needed.firstOrNull { !paths.nativeBin(it).canExecute() }?.let { error(translatorMissing(it)) }
            if (arch.n64Lib64 != null && !paths.nativeBin(arch.n64Lib32).canExecute() && has32BitSide(paths.root))
                log("✖ ${arch.n64Lib32} is not in this build of the app: the 32-bit programs of this firmware cannot start")
            log("· ${arch.id} firmware: translated by ${arch.n64Translators.joinToString(" / ") { it.removeSuffix(".so") }} on the native engine")
        } else
        // a 32-bit-only firmware on the native engine: every program of it, init's services included, runs in qemu-arm
        if (engine == Engine.N64 && isPure32Tree(paths.root)) {
            if (!paths.nativeBin("libqemu_arm.so").canExecute())
                error("this firmware is 32-bit only and the native engine has no translator (libqemu_arm.so) in this build")
            log("· 32-bit firmware: translated by qemu-arm on the native engine")
        }
        // the guest's SwiftShader (legacy, reads SwiftShader.ini from the process's directory, this one) finds one core
        // on Android and draws every frame in a single thread: MIUI 8 at 1080×1920 flipped pages at 19 fps, 59 with 8.
        // Every N64 kernel ships that build (n64-gl), and the guest's services and apps all run in this directory
        // (run/SwiftShader.off: the old single thread, to compare)
        if (engine == Engine.N64) runCatching {
            if (File(paths.bin, "SwiftShader.off").exists()) File(paths.bin, "SwiftShader.ini").delete()
            else File(paths.bin, "SwiftShader.ini").writeText("[Processor]\nThreadCount=${Runtime.getRuntime().availableProcessors().coerceIn(1, 8)}\n")
        }
        killLeftovers()
        HostNative.limitStackSafe()

        LegacyRootPackage.entries.forEach { it.deactivate(paths.root) }
        if (!magiskOn && MagiskCore.leftovers(paths.root)) MagiskCore.deactivate(paths.root, ::log)

        val fixer = TreeFixer(ctx, paths, img, ::log)
        fixer.fixup()
        // partition seat: with the setting on and a boot image kept at import, present the
        // partitions in this boot (by-name devices, the supervisor's mount table) and lay
        // the boot ramdisk over the tree, so the seat branch below can run its /init first
        seatMode = false
        if (settings.bootSeat && engine == Engine.N64 && PartitionSeat.available(paths)) {
            PartitionSeat.plantByName(paths.root, paths, ::log)
            PartitionSeat.arm(paths.root, ::log)
            seatMode = PartitionSeat.overlayBootrd(paths, ::log)
            if (!seatMode) log("seat: the ramdisk overlay failed, booting the service plan (the partitions stay presented)")
        } else {
            if (settings.bootSeat) log("seat: on, but unusable for this image (the native arm64 engine and a boot image kept at import are required), booting the service plan")
            PartitionSeat.disarm(paths.root)
        }
        if (settings.radio && !legacyFw) {
            ril.ensureDataApn()
            secondaryRil?.ensureDataApn()
        }
        // Added for AEmulator Plus (2026-11-19): the GPU names of the chip this boot reports, for the qemu engines' GL servers (glUp)
        gpuVendor = fixer.soc.gpuVendor; gpuRenderer = fixer.soc.gpuRenderer; gpuLogged = false
        battery.start()
        // политика звука уже подменялась раньше — обновить её файлы (обёртка/AOSP) до текущей версии
        if (File(paths.root, "system/.aemu-parked/system#lib#hw#audio_policy.default.so").isFile) swapAudioPolicy()
        GuestLog.clear(paths.root)
        val sd = Sdcard.setup(ctx, paths, img, ::log)
        folderShare = sd?.let {
            FolderShare(it, File(paths.bin, "folder-share.state"), ::log).also { f ->
                f.setEnabled(settings.folderShare && FolderShare.access(ctx))
                f.start()
            }
        }

        // 2. свойства
        val s = settings
        val overrides = LinkedHashMap<String, String>()
        // ro.kernel.qemu=1 включает в фреймворке режим эмулятора, и ROM-ы и приложения по нему узнают эмулятор.
        // Modified for AEmulator Plus (2026-12-08): 0 for every engine (it was 0 only for 2.3 before); the mediaserver alone gets 1,
        // in its own copy of the property area (see startService: the emulator's audio output)
        overrides["ro.kernel.qemu"] = "0"
        overrides["ro.kernel.qemu.gles"] = if (s.gpu && (s.hwui || engine == Engine.GB)) "1" else "0"
        overrides["qemu.gles"] = if (s.gpu) "1" else "0"
        if (engine == Engine.N64) {             // SwiftShader (GLES 2/3 on the CPU) where the engine has it for this release
            // (8.0+ libEGL picks the driver by name: 1 is the emulator's host GPU pipe, 2 is SwiftShader)
            // (there libEGL takes it from /vendor/lib64/egl, and without that directory puts the flag back to 0)
            // (a firmware with no 64-bit side - Android Things, Wear OS - only gets the engine's 32-bit SwiftShader in
            // system/lib/egl: its 64-bit libEGL is never installed, and checking only that one put the flag at 0, so
            // libEGL fell back to libGLES_android.so (GLES 1 only) and SurfaceFlinger aborted with "no suitable
            // EGLConfig found, giving up")
            val hasSs = File(paths.root, kernel.eglLib).isFile ||
                File(paths.root, "system/lib/egl/libEGL_swiftshader.so").isFile
            val ss = if (hasSs) kernel.gles else "0"
            // (32-bit programs read it as 0 through the runner: they only have the GLES 1 renderer)
            overrides["ro.kernel.qemu.gles"] = ss; overrides["qemu.gles"] = ss
        }
        var glBridge = false
        var glInfo = ""
        // (VM settings > Record GL calls: the host renderer keeps its recent calls for the log export; set before any start below)
        if (!GlHost.trace(s.gpu && s.glTrace) && s.gpu && s.glTrace) log("GL call recording: not applied, libaemugl.so predates it (rebuild it: sh native/glbridge/build.sh)")
        val pure32Firmware = engine == Engine.N64 && isPure32Tree(paths.root)
        val pure32Gpu = pure32Firmware && File(paths.root, "${kernel.eglDir32}/libGLES_aemu.so").isFile
        val legacyFramebufferGpu = engine == Engine.N64 && img.arch == GuestArch.ARM && img.api in 22..25 &&
            !pure32Firmware && listOf("system/lib64/hw", "vendor/lib64/hw", "system/vendor/lib64/hw").none { dir ->
                File(paths.root, dir).listFiles().orEmpty().any { it.isFile && it.name.startsWith("hwcomposer.") && it.name.endsWith(".so") }
            }
        if (engine == Engine.N64 && supportsNativeGpuBridge && s.gpu &&
            (pure32Gpu || File(paths.root, "${kernel.eglDir}/libGLES_aemu.so").isFile)) {
            // Added for AEmulator Plus (2026-11-30): Rockchip firmware (RCA RCT6103W46 and other rk30 tablets). libperformance_runtime.so
        // (com.android.server.am.DevicePerformanceTool's JNI library) opens the "gpu" hardware module while system_server starts the
        // activity manager; without the module its getGpuLevels() hands its jobject to String16(const char*) and system_server dies
        // in strlen. libhardware names the module by ro.hardware (gpu.rk30board.so), and here that does not come out as the board
        // name, so the module was never found. The variant is taken from the file name, the same way hyperv is above. A value typed
        // in the settings still wins, and so does hyperv.
        if (s.hardware.isBlank() && !overrides.containsKey("ro.hardware") &&
            listOf("system/lib", "vendor/lib", "system/vendor/lib").any { File(paths.root, "$it/libperformance_runtime.so").isFile }) {
            val gpuHal = listOf("system/lib/hw", "vendor/lib/hw", "system/vendor/lib/hw")
                .flatMap { File(paths.root, it).listFiles().orEmpty().toList() }
                .firstOrNull { it.isFile && Regex("gpu\\.[A-Za-z0-9_]+\\.so").matches(it.name) && !it.name.startsWith("gpu.default.") }
            gpuHal?.let {
                val variant = it.name.removePrefix("gpu.").removeSuffix(".so")
                overrides["ro.hardware"] = variant
                log("props: ro.hardware=$variant (libperformance_runtime.so opens the firmware's own ${it.name}, which this names)")
            }
        }
        // Added for AEmulator Plus (2026-11-19): the chip the VM reports also names its GPU (blank = the phone's real GPU strings)
            val gpuSpoof = GlHost.identity(fixer.soc.gpuVendor, fixer.soc.gpuRenderer)
            if (fixer.soc.gpuRenderer.isNotBlank()) log("GPU bridge: guest sees ${fixer.soc.gpuVendor} / ${fixer.soc.gpuRenderer}" + when {
                gpuSpoof -> ""
                !GlHost.loaded -> " (not applied: libaemugl.so did not load: ${GlHost.loadError.ifBlank { "unknown error" }})"
                else -> " (not applied: libaemugl.so predates it, rebuild it: sh native/glbridge/build.sh)"
            })
            val r = GlHost.start(paths.socket("aemu_gl").absolutePath)
            log("GPU bridge: $r")
            glBridge = r.startsWith("ok"); glInfo = r
        }
        // 32-bit engine, test switch "glopen" (TreeFixer put the open bridge in front of the engine's own): programs'
        // contexts go to the same host renderer as on the 64-bit engine; the file's text is the mode (default 2: here the
        // "software" driver under the bridge is the engine's own, which has no texture EGLImages, and WebView's
        // threads share their tiles through those - in mode 1 they stay on it and a page draws only its background)
        if (engine == Engine.KK && s.gpu && File(paths.dir, "glopen").isFile && File(paths.root, "system/lib/egl/libGLES_split.so").isFile) {
            paths.socket("aemu_gl").parentFile?.mkdirs()
            GlHost.identity(fixer.soc.gpuVendor, fixer.soc.gpuRenderer)
            val r = GlHost.start(paths.socket("aemu_gl").absolutePath)
            log("open GPU bridge (32-bit): $r")
            if (r.startsWith("ok")) overrides["debug.aemu.gl"] = File(paths.dir, "glopen").readText().trim().takeIf { it.isNotEmpty() } ?: "2"
        }
        // Added for AEmulator Plus (2026-11-20): x86-32 firmware on the KK engine. The i386 bridge (TreeFixer.eglConfig put it under every
        // name libEGL looks for) is the whole EGL of the guest ("solo" mode): every context, SurfaceFlinger's too, goes to the host renderer.
        // Added for AEmulator Plus (2026-11-30): Windows 10 Mobile keeps its Hyper-V EGL; the shim's GLRender channel connects to this renderer
        // (/dev/socket/aemu_gl), so the host side starts without the bridge library being in the tree.
        val hypervGpu = s.gpu && openBridge && img.arch == GuestArch.ARM && HyperVGraphics.isTree(paths.root)
        if (s.gpu && openBridge && (hypervGpu || File(paths.root, if (img.arch == GuestArch.ARM) OpenGl.driverPath(img.api) else "system/lib/egl/libGLES_aemu.so").isFile)) {
            paths.socket("aemu_gl").parentFile?.mkdirs()
            GlHost.identity(fixer.soc.gpuVendor, fixer.soc.gpuRenderer)
            val r = GlHost.start(paths.socket("aemu_gl").absolutePath)
            log("GPU bridge (${img.arch.id}, open bridge): $r")
            glBridge = r.startsWith("ok"); glInfo = r
            if (!glBridge) log("GPU bridge: the host renderer did not start; the guest will find no GL")
            // Added for AEmulator Plus (2026-11-25): 4.2 - 4.4 ARM firmware runs on the stand-in composer (native/hwc1fb, HWC 1.1), and with a 1.1
            // composer SurfaceFlinger hands its frame to set(), not to the fb HAL. The engine's closed driver wrote fb0 itself, so set() did
            // nothing; the open bridge only fills the window's buffer, so the composer must post it (fb0 stayed black without this).
            // The closed driver never gets here, which is why the composer reads the property instead of always posting.
            if (glBridge && engine == Engine.KK && img.arch == GuestArch.ARM && !hypervGpu) overrides["debug.aemu.fbpost"] = "1"
            if (glBridge && hypervGpu) overrides["ro.hardware.egl"] = "hyperv"
        }
        // Added for AEmulator Plus (2026-12-01): the Vulkan bridge (opt in: the "Vulkan renderer" setting), see [VulkanBridge]
        vkBridge = VulkanBridge.prepare(ctx, img, s.gpu && s.vulkan, paths.root, paths.socket(VulkanBridge.SOCKET), overrides, ::log, fixer.soc.gpuVendor, fixer.soc.gpuRenderer)
        // 7.0+ libEGL ignores egl.cfg and takes the first libGLES_*.so it finds; without the bridge: the software one
        if (img.api >= 24 && !s.gpu) {
            overrides["ro.hardware.egl"] = "android"
        }
        // ro.boot.hardware comes from the boot loader on a phone (androidboot.hardware); ColorOS tells Qualcomm from
        // MediaTek by it (OplusTelephonyManager: starts with "qcom" or "mt"), and with neither its Telecom has no SoC
        // side at all: system_server dies in CallAudioManager. Named as the firmware's own init.<hardware>.rc is.
        if (engine == Engine.N64 && kernel.bootHardwareProp) {
            val hw = File(paths.root, "vendor/etc/init/hw").list().orEmpty().mapNotNull { Regex("^init[.](qcom|mt[0-9]+[a-z]*)[.]rc$").find(it)?.groupValues?.get(1) }.firstOrNull()
            if (hw != null) overrides["ro.boot.hardware"] = hw
        }
        overrides["ro.sf.lcd_density"] = s.density.toString()
        overrides["qemu.sf.lcd_density"] = s.density.toString()
        // MIUI 10 forces the density of the phone's own panel from this one (440 on a 540-pixel screen)
        if (listOf("system/build.prop", "vendor/build.prop").any { runCatching { File(paths.root, it).readText() }.getOrDefault("").contains("persist.miui.density_v2") }) overrides["persist.miui.density_v2"] = s.density.toString()
        // Added for AEmulator Plus (2026-11-19): FunTouch 9's prop files turn ro.build.eyecare.support on, and the
        // battery service's first backlight callback then initialises the eye-comfort adapter, whose HIDL lookup
        // (vendor.display.color@1.0 IDisplayColor.getService) throws on a GSI without that vendor HAL - an uncaught
        // exception on a binder callback thread that ended the first system_server about 40 s into FunTouch 9.2's
        // boot ("android_os_HwBinder: Uncaught exception!", services dying in waves). A phone without eye care
        // ships the flag unset and the lights service keeps its plain path, so a vivo tree that carries no
        // display.color HAL gets the flag turned off the same way.
        runCatching {
            val vivoTree = File(paths.root, "system/bin/vivo_daemon").isFile || File(paths.root, "system/framework/WfdCommon.jar").isFile ||
                File(paths.root, "system_ext/priv-app/WfdService").isDirectory || File(paths.root, "system/priv-app/WfdService").isDirectory
            val eyeHal = listOf("vendor/bin/hw", "system/vendor/bin/hw", "vendor/lib64/hw", "system/vendor/lib64/hw").any { d ->
                File(paths.root, d).listFiles().orEmpty().any { it.name.contains("display.color", true) }
            }
            if (vivoTree && img.api < 30 && !eyeHal) {
                overrides["ro.build.eyecare.support"] = "0"
                log("props: ro.build.eyecare.support turned off (vivo tree without a display.color HAL; the eye-comfort init would end system_server)")
            }
        }
        // Panels mounted sideways (Galaxy Tab 10.1 GT-P7300: "ro.sf.hwrotation=90", fb 800x1280 on a landscape UI) make
        // SurfaceFlinger turn the whole UI inside the framebuffer. Here the framebuffer IS the screen the user sees at
        // the resolution they picked, so the rotation only shows up as a UI lying on its side: 1280x720 came up as a
        // sideways portrait UI, 720x1280 as a sideways landscape one. Run the panel unrotated; the UI then follows the
        // framebuffer (wide = landscape, tall = portrait). run/props.extra can still set it back.
        val hwRot = runCatching {
            File(paths.root, "system/build.prop").readLines()
                .firstOrNull { it.trim().startsWith("ro.sf.hwrotation=") }?.substringAfter('=')?.trim()?.toIntOrNull()
        }.getOrNull()
        if (hwRot != null && hwRot != 0) {
            overrides["ro.sf.hwrotation"] = "0"
            log("display: ignoring the firmware's panel rotation ($hwRot°), the UI follows the framebuffer")
        }
        // Added for AEmulator Plus (2026-12-02). MediaTek SurfaceFlinger (RCA RCT6303W87DK, Android 5.0: the firmware
        // declares ro.sf.hwrotation=180 and ro.sf.uirotation=90) turns the UI inside the framebuffer by "ro.sf.uirotation" as well; its
        // dump prints the value as "mHwRotation". With only ro.sf.hwrotation zeroed, the logs showed SurfaceFlinger still at
        // hworient=1 (a 2800x1272 landscape UI rotated 90 degrees into the 1272x2800 framebuffer), i.e. the UI lying on its side.
        // Same rule as above: the UI follows the framebuffer. Any nonzero value in any of the firmware's property files counts.
        val uiRot = runCatching {
            listOf("system/build.prop", "default.prop", "system/default.prop", "vendor/build.prop", "system/vendor/build.prop",
                "odm/etc/build.prop", "odm/build.prop")
                .asSequence().map { File(paths.root, it) }.filter { it.isFile }
                .flatMap { f -> f.readLines().asSequence() }
                .map { it.trim() }.filter { it.startsWith("ro.sf.uirotation=") }
                .mapNotNull { it.substringAfter('=').trim().toIntOrNull() }
                .firstOrNull { it != 0 }
        }.getOrNull()
        if (uiRot != null) {
            overrides["ro.sf.uirotation"] = "0"
            log("display: ignoring the firmware's UI rotation ($uiRot°, ro.sf.uirotation), the UI follows the framebuffer")
        }
        // Added for AEmulator Plus (2026-11-04). The same for Android 10+: a panel mounted sideways is declared by
        // ro.surface_flinger.primary_display_orientation (ORIENTATION_90 / _180 / _270; Google Home Display / Smart Display
        // firmware has ORIENTATION_270 on a 540x960 panel), in any partition's build.prop (usually vendor or odm, not
        // system). SurfaceFlinger then turns the UI inside the framebuffer and the user sees it lying on its side (the
        // guest came up as a 960x540 landscape UI on the portrait 540x960 framebuffer). The UI follows the framebuffer here.
        val sfOrient = runCatching {
            listOf("system/build.prop", "vendor/build.prop", "system/vendor/build.prop", "odm/etc/build.prop", "odm/build.prop",
                "product/etc/build.prop", "system/product/etc/build.prop", "system_ext/etc/build.prop", "system/system_ext/etc/build.prop")
                .asSequence().map { File(paths.root, it) }.filter { it.isFile }
                .mapNotNull { f -> f.readLines().lastOrNull { it.trim().startsWith("ro.surface_flinger.primary_display_orientation=") } }
                .map { it.substringAfter('=').trim() }.firstOrNull()
        }.getOrNull()
        if (sfOrient != null && sfOrient != "ORIENTATION_0" && sfOrient != "0") {
            overrides["ro.surface_flinger.primary_display_orientation"] = "ORIENTATION_0"
            log("display: ignoring the firmware's primary display orientation ($sfOrient), the UI follows the framebuffer")
        }
        // Android 1.0-2.1: Environment.getExternalStorageState() reads this property (the real mountd/vold set it)
        if (img.api in 1..7) overrides[VoldStub.STATE_PROP] = VoldStub.MOUNTED_PROP
        overrides["ro.aemu.host"] = if (engine == Engine.N64) "native" else "qemu-user"
        // serial number from the image settings (blank = default); real devices expose it under both names
        val serial = VmSettings.cleanSerial(s.serial).ifBlank { VmSettings.DEFAULT_SERIAL }
        overrides["ro.serialno"] = serial
        overrides["ro.boot.serialno"] = serial
        // what the phone's boot loader hands over (ro.boot.hwc, hwversion ...), typed in the settings: MIUI picks its region, wallpapers,
        // preinstalled apps and marketing name by them
        val extraBoot = VmSettings.parseBootProps(s.bootProps)
        if (extraBoot.isNotEmpty()) log("props: ${extraBoot.size} extra boot properties from settings: ${extraBoot.keys.joinToString()}")
        // the files a build.prop imports (Xiaomi: build_${ro.boot.product.hardware.sku}.prop holds the marketing name, brand, model); what
        // the app manages itself, and what the settings say, wins over them
        runCatching {
            // Added for AEmulator Plus (2026-11-23): the SKU / hwc the boot loader would pass; the settings still win
            val inf = PropImports.inferBootProps(paths.root, overrides + extraBoot)
            inf.notes.forEach { log("props: $it") }
            for ((k, v) in inf.props) if (k !in extraBoot) overrides[k] = v
            val imp = PropImports.resolve(paths.root, overrides + extraBoot)
            imp.notes.forEach { log("props: $it") }
            var n = 0
            for ((k, v) in imp.props) if (k !in overrides && k !in extraBoot) { overrides[k] = v; n++ }
            if (n > 0) log("props: $n properties from imported prop files")
            // Added for AEmulator Plus (2026-11-24): ro.product.brand / model / name / marketname out of the imported partition values
            val order = PropImports.FILES.firstNotNullOfOrNull { rel ->
                File(paths.root, rel).takeIf { it.isFile }?.let { f -> PropArea.parseProps(f.readText())["ro.product.property_source_order"] }
            }
            val derived = PropImports.deriveIdentity(imp.props, order)
            for ((k, v) in derived) if (k !in extraBoot) { overrides[k] = v; log("props: $k=$v (derived from the imported partition properties)") }
        }.onFailure { log("props: imports not read: ${it.message ?: it.cause?.message ?: it.javaClass.name}" + (it.cause?.let { c -> " (cause ${c.javaClass.simpleName})" } ?: "")) }
        overrides.putAll(extraBoot)
        // Added for AEmulator Plus (2026-12-02): ro.crypto.state. On a phone init's mount_all sets it ("unencrypted" / "encrypted")
        // when it mounts /data; nothing here runs mount_all, so the property stayed unset. MediaTek's /system/bin/bootanimation
        // (RCA RCT6303W87DK, 5.0) reads it in initAudioPath, right after it has made its EGL context: while vold.encryption.type is
        // "-1" and ro.crypto.state is not "unencrypted" it sleeps and polls both properties for ever (no log line, no frame, never
        // reaches the loop that looks at service.bootanim.exit), so the animation never drew and never left; the only way out was
        // the host killing it after 60 s. A firmware that sets the property in its own prop files, or the settings, keeps its value.
        if (img.api >= 11 && "ro.crypto.state" !in overrides) {
            val own = listOf("default.prop", "system/build.prop", "vendor/build.prop", "prop.default").any { rel ->
                runCatching { PropArea.parseProps(File(paths.root, rel).readText()).containsKey("ro.crypto.state") }.getOrDefault(false)
            }
            if (!own) overrides["ro.crypto.state"] = "unencrypted"
        }
        // Modified for AEmulator Plus (2026-12-04): privileged-permission allowlists. system_server throws "Signature|privileged
        // permissions not in privileged permission allowlist" in PermissionService.onSystemReady (-> "Failure starting system
        // services", zygote killed, code 137) when ro.control_privapp_permissions is "enforce" and a priv-app asks for a privileged
        // permission that no allowlist file grants it. A HyperOS 4 / Android 17 tree (Redmi 15C "dew", imported from the recovery
        // package) has no product allowlist for ~30 of the /product/priv-app packages (Phonesky, MiuiHome, SecurityCenter ...), and
        // the files it does have are short for others (com.google.android.as, com.xiaomi.finddevice). Why - the firmware never had
        // them, or the import lost them - is not known from a log (the original image was gone), so this only takes the check back
        // to "log": the violations stay in the guest logcat (AppIdPermissionPolicy) and nothing is thrown. What the firmware itself
        // says is written to the log, so the next log answers whether the phone enforces. A firmware that already says "log" or
        // "disable", or an explicit override, is left alone.
        if (img.api >= 26 && "ro.control_privapp_permissions" !in overrides) {
            val fw = listOf("default.prop", "system/build.prop", "vendor/build.prop", "prop.default", "product/etc/build.prop",
                "system_ext/etc/build.prop", "odm/etc/build.prop", "vendor/odm/etc/build.prop").firstNotNullOfOrNull { rel ->
                runCatching { PropArea.parseProps(File(paths.root, rel).readText())["ro.control_privapp_permissions"] }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }?.let { rel to it }
            }
            if (fw?.second == "log" || fw?.second == "disable") {
                log("props: ro.control_privapp_permissions = ${fw.second} (${fw.first}), kept")
            } else {
                overrides["ro.control_privapp_permissions"] = "log"
                log("props: ro.control_privapp_permissions: the firmware says ${fw?.let { "${it.second} (${it.first})" } ?: "nothing"}, set to log" +
                    " (priv-apps without an allowlist entry are logged, not fatal)")
            }
        }
        // baseband from the settings; the RIL stub answers the same string
        VmSettings.cleanBaseband(s.baseband).takeIf { it.isNotEmpty() }?.let { overrides["gsm.version.baseband"] = it }
        // ro.hardware from the settings (blank = the firmware's own value); the guest picks HAL libraries by it
        VmSettings.cleanHardware(s.hardware).takeIf { it.isNotEmpty() }?.let {
            overrides["ro.hardware"] = it
            log("props: ro.hardware=$it (from settings)")
        }
        // Added for AEmulator Plus (2026-11-30): Windows 10 Mobile (Astoria) keeps its own hwcomposer.hyperv.so (TreeFixer.hypervComposerKept).
        // libhardware names a module by ro.hardware, ro.product.board, ro.board.platform, ro.arch and "default", and the firmware's
        // ro.hardware here comes out as the device name ("ArcadiaArm"), so hwcomposer.hyperv.so was never tried and SurfaceFlinger
        // aborted with "hwcomposer module not found". A value typed in the settings still wins.
        if (s.hardware.isBlank() && File(paths.root, "system/lib/hw/hwcomposer.hyperv.so").isFile &&
            File(paths.root, "system/lib/libOpenglSystemCommonHyperv.so").isFile) {
            overrides["ro.hardware"] = "hyperv"
            log("props: ro.hardware=hyperv (the firmware's own hwcomposer.hyperv.so is named by it)")
        }
        // Added for AEmulator Plus (2026-11-19): the chip the VM reports (VM settings > SoC). ro.board.platform on every release,
        // ro.soc.model / ro.soc.manufacturer from Android 12; the same record gives /proc/cpuinfo and /sys/devices/soc0 (TreeFixer).
        // Before run/props.extra below, so a debug line there still wins.
        fixer.soc.props.forEach { (k, v) -> overrides[k] = v }
        StorageSpoof.props(StorageType.parse(s.storageType), s.storageGb).forEach { (k, v) -> overrides[k] = v }
        RamSpoof.props(RamType.parse(s.ramType), RamChoice.resolve(s.ramMb)).forEach { (k, v) -> overrides[k] = v }
        // Added for AEmulator Plus (2026-12-03): the memory type, the battery and the screen are spoofed, not emulated: a value the
        // guest's init scripts or apps set again would give the real one back, so these are pinned (see PropService.pinned)
        props.pinned = props.pinned + RamSpoof.props(RamType.parse(s.ramType), RamChoice.resolve(s.ramMb)).keys +
            StorageSpoof.props(StorageType.parse(s.storageType), s.storageGb).keys
        DisplaySpoof.props(s.width, s.height, s.screenDiagonal10, HdrSupport.parse(s.hdr), img.api).also { display ->
            display.forEach { (k, v) -> overrides[k] = v }
            if (display.isNotEmpty()) {
                props.pinned = props.pinned + display.keys
                log("display: spoofing ${display.entries.joinToString(", ") { "${it.key}=${it.value}" }}")
            }
        }
        TrebleSpoof.sarProps(img.api, s.spoofSar).forEach { (k, v) -> overrides[k] = v; log("props: $k=$v (system-as-root spoof)") }
        log("props: SoC ${fixer.soc.label}" + fixer.soc.props.entries.joinToString("") { ", ${it.key}=${it.value}" })
        if (s.camera && cameraSupported) overrides["ro.hardware.camera"] = HalNames.VARIANT      // (HalNames: camera.oem.so)
        if (img.api in 9..25 && engine != Engine.N64) overrides["ro.hardware.sensors"] = HalNames.VARIANT
        if (engine == Engine.N64) {
            // the phone runs arm64 code only: the 32-bit zygote and its apps go through qemu-arm when it is there
            if (isPure32Tree(paths.root)) {
                // no 64-bit side at all: one 32-bit zygote. The firmware's own flat ABI lists stand where it has them; init of
                // 10+ derives them from the partition's (ro.product.<partition>.cpu.abilist32...), which nothing does here, and
                // app_process aborts on an empty ro.product.cpu.abilist32 ("Unable to determine ABI list")
                overrides["ro.zygote"] = "zygote32"
                val abi32 = pure32Abilist32()
                overrides["ro.product.cpu.abilist32"] = abi32
                overrides["ro.product.cpu.abilist"] = abi32
                overrides["ro.product.cpu.abilist64"] = ""
                log("props: 32-bit firmware, ro.product.cpu.abilist32=$abi32")
            } else {
                // the lists name the FIRMWARE's instruction set (x86-64 firmware: x86_64,x86), not the phone's: with arm64-v8a
                // PackageManagerService refuses ExtServices and NetworkStack (-113, no matching ABI), system_server dies with
                // "Required services extension package is missing" and zygote exits with 137 (see [NativeAbiLists])
                val has32 = n64Has32
                val abis = NativeAbiLists.forArch(img.arch, has32)
                overrides["ro.zygote"] = if (has32) "zygote64_32" else "zygote64"
                overrides["ro.product.cpu.abilist"] = abis.abilist
                overrides["ro.product.cpu.abilist64"] = abis.abilist64
                overrides["ro.product.cpu.abilist32"] = abis.abilist32
                if (img.arch.foreign) log("props: ${img.arch.id} firmware, ro.product.cpu.abilist=${abis.abilist}")
                NativeAbiLists.translatedIsaProps(img.arch, has32, img.api).forEach { (k, v) ->
                    overrides[k] = v
                    log("props: $k=$v (the 32-bit side runs in qemu-arm: not a natively supported ABI for multiArch apps)")
                }
            }
        }
        // (an x86 guest starts with the JIT off, see "settings": the translator does not keep the JIT's code cache coherent; the switch
        // in the settings still turns it on)
        val jitOn = s.jit
        overrides["dalvik.vm.execution-mode"] = if (jitOn) "int:jit" else "int:fast"
        // Added for AEmulator Plus (2026-11-13): execution-mode is a Dalvik property; ART's zygote turns it into "-Xint:jit" /
        // "-Xint:fast" and still starts with -Xusejit:true, so the JIT switch did nothing on an ART guest. The JIT's code
        // cache (a memfd mapped twice) is what system_server died in on an Android 10 guest ("SIGILL ... /memfd:/jit-cache
        // BasePermission.writeLPr", the translator executing stale/garbage code). ART's own switch is dalvik.vm.usejit.
        if (!jitOn && img.api >= 21) overrides["dalvik.vm.usejit"] = "false"
        // Modified for AEmulator Plus (2026-11-04): "host / max" (negative) resolves to the host's RAM
        val chosenRamMb = RamChoice.resolve(s.ramMb)
        if (s.lowRam || chosenRamMb in 1..768) overrides["ro.config.low_ram"] = "true"
        if (chosenRamMb > 0) {
            // Dalvik heap sized from the guest RAM budget (like a real device of that class)
            val heap = (chosenRamMb / 4).coerceIn(32, 512)
            overrides["dalvik.vm.heapsize"] = "${heap}m"
            overrides["dalvik.vm.heapgrowthlimit"] = "${(heap / 2).coerceAtLeast(24)}m"
        }
        // Cupcake..Froyo PhoneFactory.makeDefaultPhones(): SystemProperties.get("ro.radio.noril", "").equals("") -> real gsm.RIL
        // (our RilStub on /dev/socket/rild), ANY other value -> SimulatedCommands. The importer writes "false", which is not
        // empty, so the framework always took the built-in fake modem (SC< logs, "El Telco Loco", sendSMS answered with a
        // RuntimeException that SMSDispatcher.handleSendComplete casts to CommandException -> com.android.phone dies).
        if (!s.radio) overrides["ro.radio.noril"] = "true"
        else if (img.api <= 8) overrides["ro.radio.noril"] = ""
        if (s.radio && (!s.dualSim || secondaryRil != null)) {
            val dualSim = s.dualSim && secondaryRil != null
            overrides["persist.radio.multisim.config"] = if (dualSim) "dsds" else ""
            overrides["ro.multisim.simslotcount"] = if (dualSim) "2" else "1"
            props.pinned = props.pinned + "persist.radio.multisim.config"
            if (img.api >= 29) {
                // one value for all four: the phone's SIM slot count (2 in dual SIM mode, or the framework builds one Phone only)
                val slots = if (dualSim) "2" else "1"
                overrides["ro.telephony.max.active.modems"] = slots
                overrides["telephony.active_modems.max_count"] = slots
                overrides["ro.telephony.sim.count"] = slots
                overrides["ro.telephony.sim_slots.count"] = slots
            }
        }
        if (s.radio && ril.modernHal) overrides["ro.telephony.default_network"] = NetworkType.preferredMode(NetworkType.NR_NSA).toString()
        // CDMA off: lteOnCdmaDevice stays 0 even if a guest init script sets it
        props.pinned = props.pinned + CdmaMode.pinnedProps(cdmaPlan, img.api)
        overrides.putAll(CdmaMode.propOverrides(cdmaPlan, img.api, ril.operatorNumeric, ril.operatorName) { CdmaMode.firmwareProp(paths, it) })
        if (s.radio && cdmaPlan.firmwareLteOnCdma && !cdmaPlan.cdma) {
            val mode = NetworkType.preferredMode(ril.networkType).toString()
            overrides["ro.telephony.default_network"] = if (secondaryRil != null) "$mode,$mode" else mode
        }
        // Modified for AEmulator Plus (2026-11-10): on 10+ the 64-bit engine ALWAYS gets Skia over GL, with the hardware UI
        // option on or off ("skia" is not a name the Android 17 hwui knows: it falls back to its default, Vulkan), and
        // ro.hwui.use_vulkan=false removes that default. The property is pinned: a firmware's init script or system
        // service can setprop over a debug.* name (only ro.* is protected), which put SystemUI's RenderThread back on
        // Vulkan: "Assertion failed: !gpuCount" in VulkanManager::initialize(), SystemUI aborts in a loop and the
        // launcher never gets a window.
        // Added for AEmulator Plus (2026-12-01): with the Vulkan bridge up (the "Vulkan renderer" setting, and the bridge really listening) and an Android that
        // has Skia's Vulkan pipeline, hwui draws through Vulkan too: "skiavk" and ro.hwui.use_vulkan=true. See VulkanBridge.hwuiVulkan. A test switch: a file
        // named "hwui-gl" in the VM's folder keeps Skia over GL even then (a firmware whose hwui cannot start on the bridge's Vulkan 1.0 driver crash-loops SystemUI).
        val hwuiVk = engine == Engine.N64 && VulkanBridge.hwuiVulkan(img.api, vkBridge) && !File(paths.dir, "hwui-gl").isFile
        if (hwuiVk) {
            overrides["debug.hwui.renderer"] = "skiavk"
            overrides["ro.hwui.use_vulkan"] = "true"
            props.pinned = props.pinned + "debug.hwui.renderer"
            log("hwui: Skia over Vulkan (the Vulkan bridge is up, Android API ${img.api})")
        }
        else if (engine == Engine.N64 && img.api >= 29) {
            overrides["debug.hwui.renderer"] = "skiagl"
            overrides["ro.hwui.use_vulkan"] = "false"
            props.pinned = props.pinned + "debug.hwui.renderer"
        }
        else if (!s.hwui) overrides["debug.hwui.renderer"] = "skia"
        // the 64-bit engine has GLES only (bridge or SwiftShader), no Vulkan device: hwui of firmwares that default to
        // Vulkan (HyperOS 2, MediaTek) aborts "Assertion failed: !gpuCount" in system_server's RenderThread
        else if (engine == Engine.N64) overrides["debug.hwui.renderer"] = "skiagl"
        // Added for AEmulator Plus (2026-11-10): MIUI / HyperOS SystemUI + launcher (Xiaomi blur crash in libhwui, Rust runtime
        // spawner that is never started). Pinned: the firmware's init scripts set these again. See HyperOsCompat.
        HyperOsCompat.overrides(paths.root, img.api, engine == Engine.N64).let { hy ->
            if (hy.isNotEmpty()) {
                overrides.putAll(hy)
                props.pinned = props.pinned + hy.keys
                log("MIUI/HyperOS: background blur off and the Rust runtime not used (${hy.size} properties pinned), SystemUI and the launcher start through zygote")
            }
        }
        // PBO для текстур шрифтов (hwui 4.4+ на GLES3) ломают часть драйверов (Mali) — грузим текстуры напрямую
        if (HostInfo.gpu().contains("mali")) overrides["ro.hwui.use_gpu_pixel_buffers"] = "false"
        if (img.api in 19..20 && !isLpw39 && !isLPreviewArt) overrides["persist.sys.dalvik.vm.lib"] = "libdvm.so"
        // Glass (4.0.x): CameraService's Gcam (HDR+) path pre-allocates 2592x1944 buffers in the OMAP format 0x100
        // (TI NV12); the emulated gralloc refuses it (EINVAL), dequeueBuffer fails and libgui then dereferences a null
        // buffer: mediaserver dies with SIGSEGV on the first camera open. Without Gcam the plain HAL path is used.
        if (img.api in 9..15) overrides["persist.lab.gcam"] = "0"
        // зигота 4.4+ заранее открывает EGL; дети после fork наследуют соединение моста, и гостевая
        // библиотека моста уходит в бесконечную рекурсию (падение по стеку в каждом приложении)
        if (img.api >= 19) overrides["ro.zygote.disable_gl_preload"] = "1"
        // Added for AEmulator Plus (2026-11-21): Samsung 6.0 firmware (S6 / Note 5) leaves config.disable_renderscript=1 in the
        // property area. android.renderscript.RenderScript then never initialises (sInitialized=false) and every
        // RenderScript.create() logs "called when disabled; someone is likely to crash" and returns null; the apps
        // dereference it at once (wallpaper picker BitmapRegionTileSource.blur, Camera ImageUtils.blur after the first photo,
        // Music AndroidBlurGenerator in PlayerService.onCreate). The vendor RS drivers are parked (libRS computes on the CPU, see
        // TreeFixer), so RenderScript works here; keep it on, and pinned because the firmware's init sets it back.
        if (img.api >= 21) {
            overrides["config.disable_renderscript"] = "0"
            props.pinned = props.pinned + "config.disable_renderscript"
        }
        if (engine == Engine.N64) overrides.putAll(kernel.props)
        // Added for AEmulator Plus (2026-11-20): the guest's screen refresh rate. The engine's composers (native/hwchal, native/hwcomposer)
        // report ro.aemu.refresh_hz as the display mode's vsync period and tick their vsync at ro.aemu.refresh_tick_hz: the chosen rate,
        // or the phone's maximum when the chosen one is above it. Only with the GPU bridge: SwiftShader cannot draw frames that fast.
        run {
            val rr = RefreshRate.resolve(s.fbHz, RefreshRate.hostHz(ctx), glBridge)

            overrides["ro.aemu.refresh_hz"] = rr.reported.toString()
            overrides["ro.aemu.refresh_tick_hz"] = rr.tick.toString()
            if (legacyFramebufferGpu && rr.tick != RefreshRate.DEFAULT_HZ && s.width > 0 && s.height > 0) {
                val pixelsPerSecond = s.width.toLong() * s.height * rr.tick
                val pixelClock = (1_000_000_000_000L + pixelsPerSecond / 2) / pixelsPerSecond

                File(paths.root, "dhd.fbgeom").writeText("${s.width} ${s.height} $pixelClock\n")
                log("display: framebuffer refresh target ${rr.tick} Hz")
            } else if (rr.reported != RefreshRate.DEFAULT_HZ || rr.tick != RefreshRate.DEFAULT_HZ)
                log("display: reports ${rr.reported} Hz, vsync ticks at ${rr.tick} Hz" + if (rr.capped) " (the phone's display tops out there)" else "")
        }
        if (glBridge) {
            // Changed for AEmulator Plus (2026-12-08): not "aemu" but the name of a phone's GPU driver, the spoofed SoC's or else the host's
            // own (HalNames). libEGL (8.1+) loads libGLES_<that>.so, so the bridge gets a copy under the name; with no copy (or no usable name)
            // the guest keeps "aemu" and nothing changes. 5.x - 8.0 pick the driver by egl.cfg / qemu.gles and only read the property.
            overrides["ro.hardware.egl"] = if (hypervGpu) "hyperv" else {
                val neutral = HalNames.eglName(fixer.soc.props["ro.hardware.egl"], HostInfo.gpu())
                if (neutral != null && HalNames.installEglAlias(paths.root, neutral)) neutral.also { log("GL: ro.hardware.egl=$it (libGLES_$it.so is the bridge)") }
                else "aemu"
            }
            if (kernel.bridgeAsEmulation) {
                overrides["ro.kernel.qemu.gles"] = "1"; overrides["qemu.gles"] = "1"
                // (a 32-bit-only firmware: the copy under that name was made by the tree fixer, next to its own bridge)
                if (!pure32Gpu) File(paths.root, "${kernel.eglDir}/libGLES_aemu.so").copyTo(File(paths.root, "${kernel.emulationDir ?: kernel.eglDir}/libGLES_emulation.so"), overwrite = true)
            }
            // which contexts go to the GPU (native/glbridge/guest.c, policy): 3 - everything, the compositor
            // included; a file "glmode" in the image's directory sets another for a test (0: none, 1: programs' own
            // contexts, 2: the window toolkit's as well)
            // A 32-bit-only firmware started with mode 1 (programs' own contexts: games, GLSurfaceView, TextureView; frames are
            // read back on swap, so the engine's 32-bit gralloc and hwcomposer need nothing from the bridge). That left the
            // window toolkit's render threads (every app's UI, SystemUI, the launcher) on SwiftShader, translated by qemu-arm
            // like everything else of a 32-bit guest: "Phone GPU" on, and a launcher at 11 fps (SurfaceFlinger's median in a
            // log of an 8.1 MediaTek image, "renderer: Google SwiftShader").
            // Changed for AEmulator Plus (2026-11-03): such a firmware now starts with mode 3 (the compositor too: no half-GPU,
            // half-SwiftShader split). The engine's 32-bit gralloc and hwcomposer shipped in the assets are the AEMU_META /
            // direct-mode builds (the installer only puts the bridge in where that gralloc is in place). NOT boot-tested on a
            // 32-bit tree. A file "glmode" in the image's directory still decides when there is one: "2" or "1" go back.
            overrides["debug.aemu.gl"] = File(paths.dir, "glmode").takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
                ?: if (pure32Gpu) { if (pure32HwcShowsGpuFrames(paths.root)) PURE32_GPU_MODE else "2" }
                // x86-64 firmware: there is no SwiftShader for it, so the compositor's context is made on the phone's GPU whatever the mode
                // (guest.c solo()), and what it draws lives in the host's copy of the client target. Changed for AEmulator Plus (2026-11-14):
                // the engine's gralloc wrapper (native/x86_64/gralloc2, -DAEMU_META) now writes the bridge note into its buffers and the
                // engine's HWC2 module shows the host's frame (direct mode, OP_PRESENT) instead of copying guest memory - which nothing wrote
                // to - into fb0 (fb0 held only 000000ff pixels, the screen stayed black). Mode 1 (the old value here) cannot work without
                // SwiftShader: the compositor was on the GPU all the same, with no note to carry its frame to the screen.
                else if (legacyFramebufferGpu) "3" else kernel.gpuBridgeMode
            if (legacyFramebufferGpu && overrides["debug.aemu.gl"] == "3") {
                overrides["ro.aemu.gl_fb_direct"] = "1"
                log("GPU bridge: direct framebuffer presentation requested")
            }
            if (pure32Gpu && overrides["debug.aemu.gl"] == "2" && !pure32HwcShowsGpuFrames(paths.root))
                log("GPU (32-bit firmware): this tree's hwcomposer only copies guest memory to fb0 (no direct mode), compositor stays on SwiftShader")
            if (pure32Gpu) log("GPU (32-bit firmware): debug.aemu.gl=${overrides["debug.aemu.gl"]}" + when (overrides["debug.aemu.gl"]) {
                "1" -> " (programs' own contexts only; the UI is drawn by SwiftShader)"
                "2" -> " (programs' and the window toolkit's contexts on the phone's GPU; the compositor stays on SwiftShader)"
                "3" -> " (everything on the phone's GPU, the compositor too)"
                else -> ""
            })
            // GLES 3.0, or 3.1 when the phone's contexts have it (the renderer says "ES 3.1 to the guest")
            overrides["ro.opengles.version"] = if (glInfo.contains("ES 3.1 to the guest")) "196609" else "196608"
        }
        fixer.restoreLegacyGpuGralloc()
        // ART first boot compiles every app with dex2oat under qemu (minutes, single-threaded): by default only
        // skip it (verify-none: ART verifies classes lazily when an app runs) and use several threads; "full compilation" in the settings keeps machine code
        // Modified for AEmulator Plus (2026-11-17): our own "disable dex2oat" stub is put aside first, so that the wrappers
        // below (and TreeFixer's) see the firmware's real file; it is put in place again after them.
        // Changed 2026-11-24: also the API 19/20 "L" previews (debugging: with dex2oat off their zygote cannot build a boot image and aborts)
        val disableD2o = (img.api >= 21 || LPreviewArt.releaseMatches(img.release, img.api)) && s.disableDex2oat
        if (Dex2oatDisable.uninstall(paths.root) && !disableD2o) log("dex2oat: original binaries put back (dex2oat is no longer disabled)")
        if (img.api >= 21) {
            // (the native arm64 engine too: dex2oat is a 32-bit program there and runs translated; the boot image is
            // still compiled in full, it has its own filter)
            if (!s.fullDexopt) overrides["dalvik.vm.dex2oat-filter"] = "verify-none"
            // 7.0+: PackageManager picks the filter per reason from pm.dexopt.*
            if (img.api >= 24 && !s.fullDexopt && engine != Engine.N64) for (r in listOf("first-boot", "boot", "install", "bg-dexopt", "ab-ota", "core-app", "forced-dexopt", "nsys-library"))
                overrides["pm.dexopt.$r"] = "verify-none"
            overrides["dalvik.vm.dex2oat-flags"] = "-j" + Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
            // ART (5.0+) relocates the boot image to a random address (patchoat), which fails under qemu
            // (the relocated oat has a wrong oatdata offset, zygote then dies in dex2oat): keep it in place
            if (img.api >= 21) {
                overrides["dalvik.vm.extra-opts"] = "-Xnorelocate"
                // installd's dex2oat starts its own runtime: without this it tries patchoat too and fails every app
                overrides["dalvik.vm.dex2oat-flags"] = overrides["dalvik.vm.dex2oat-flags"] + " --runtime-arg -Xnorelocate"
                // The stock 5.x/6.0 installd (Samsung's, and AOSP's L/M builds such as Wear 1.x) hands the whole property to
                // dex2oat as one argument, which then fails to parse ("-j" value '4 --runtime-arg -Xnorelocate'): split it in a
                // dex2oat wrapper. This used to be limited to Samsung images, which left e.g. Android Wear 5.1.1 without dexopt.
                if (img.api in 21..23 && Dex2oatArgSplit.install(paths.root))
                    log("dex2oat: wrapper splits the combined dex2oat-flags argument (API 21-23 installd)")
            }
        }
        // Modified for AEmulator Plus (2026-10-29): 14+ firmware whose boot.oat was built for the userfaultfd collector (oat
        // header "concurrent-copying=false") is refused by a runtime that runs CC, as this guest has no userfaultfd:
        // "ValidateOatFile found read barrier state mismatch (oat file: false, runtime: true)". The proper fix is a boot
        // image built for CC by the firmware's own dex2oat (CcBootImage), once, before init starts (after derive_classpath
        // below). Only when that fails, or was tried in vain before, the older route is used: libart is patched to accept
        // the image (LibArtReadBarrierPatch) and the runtime stays interpreter-only.
        // Modified for AEmulator Plus (2026-11-01): all of it (the rebuild, the libart patch, the image built from scratch) is
        // behind the VM setting "Use ART boot image" (Android 14+, off by default). Off: nothing is built or patched and the
        // runtime is told to start without an image, see [runWithoutBootImage].
        // building a boot image needs the guest's dex2oat, so it is not attempted while dex2oat is disabled
        val bootImageOn = img.api >= 34 && s.useArtBootImage && !disableD2o
        if (img.api >= 34 && !bootImageOn) runWithoutBootImage { k, v -> overrides[k] = v }
        val ccRebuild = bootImageOn && CcBootImage.pending(paths.root, img.api)
        if (ccRebuild) log("art: boot image has no read barrier: it will be rebuilt for CC before the guest starts")
        else if (bootImageOn && CcBootImage.needed(paths.root, img.api)) {
            log("art: a boot image rebuild failed before for this firmware; using the libart patch")
            applyNoReadBarrierFallback({ overrides[it] }, { k, v -> overrides[k] = v })
        }

        // Android L preview (API 20, build LPW39): ART only. Its libart has no -Xrelocate/-Xnorelocate and there is no patchoat,
        // so the 5.0 settings above must NOT be applied (an unknown runtime option aborts zygote at once).
        // The firmware has no pre-built boot image, so zygote runs dex2oat on first boot. Under qemu that dex2oat dies in
        // art/runtime/class_linker.cc:3371 (Check failed: IsExceptionPending, android.util.Log) while running
        // SQLiteDebug.<clinit> at compile time. Initialising only the core-library classes of framework.jar's preloaded-classes
        // (java.*, libcore.*, ...) avoids that; framework classes are then simply loaded lazily from the dex files.
        // Changed for AEmulator Plus (2026-11-24): also the API 19 "L" builds (AAU70): there dex2oat died in
        // Class.forName("com.android.webview.chromium.WebViewChromiumFactoryProvider") (WebViewFactory$Preloader.<clinit> is
        // in framework.jar's preloaded-classes, the WebView classes are not in the boot jars), zygote / aemu-sensorhub /
        // aemu-bt all aborted (134), and the three of them raced to write the same boot.art. The wrapper now also
        // forces the core-library image classes onto the command line and lets one image build run at a time.
        if (isLPreviewArt) {
            overrides["dalvik.vm.dex2oat-flags"] = "--compiler-filter=interpret-only"
            // dex2oat finishes the image and then aborts in exit() (libsigchain: "Unable to find next sigaction"); see Lpw39Dex2oat
            if (Lpw39Dex2oat.install(paths.root)) log("L preview: dex2oat wrapped (image classes pinned to the core libraries, one image build at a time, SIGABRT after a complete write counts as success)")
            if (writeLpw39ImageClasses()) {
                // later options win over the --image-classes* that libart puts on the dex2oat command line
                overrides["dalvik.vm.image-dex2oat-flags"] = "--image-classes-zip=/system/framework/aemu-imgclasses.zip --image-classes=preloaded-classes"
            }
        }
        if (disableD2o && Dex2oatDisable.install(paths.root))
            log("dex2oat: disabled by the VM setting (every dex2oat run fails at once; this can cause crashes, glitches and other unintended behavior)")
        // порты MIUI правят framework на smali так, что Dalvik-верификатор отвергает классы ядра
        // (зигота падает на VerifyError) — на телефонах они живут с выключенной проверкой байткода
        if (img.skin.contains("MIUI", true) && img.runtime == "dalvik") overrides["dalvik.vm.dexopt-flags"] = "v=n,o=a,m=y"
        // Dalvik's first boot runs dexopt over every apk without an odex, one after another and translated (S III: 88
        // apps, 104 s), and verification is most of it; like ART's verify-none above, unless "full compilation" is on
        else if (img.runtime == "dalvik" && !s.fullDexopt) overrides["dalvik.vm.dexopt-flags"] = "v=n,o=a"
        // MediaTek: звук, камера, радио ждут «NVRAM готов» от nvram_daemon, которого у нас нет
        if (TreeFixer.isMtkAudio(paths.root) || File(paths.root, "system/bin/nvram_daemon").isFile) overrides["nvram_init"] = "Ready"
        // TouchWiz 4.1+: TvOutService and Samsung EDS look for HDMI/MHL hardware and keep crashing or blocking boot
        if (img.api >= 16 && (img.skin.contains("TouchWiz", true) || img.skin.contains("One UI", true))) {
            overrides["ro.tvout.enable"] = "false"
            overrides["ro.SecEDS.enable"] = "false"
        }
        // своя панель кнопок у нас — экранную панель гостя (4.x) прячем, чтобы не дублировать
        // Modified for AEmulator Plus (2026-10-31): "Enable navigation bar/taskbar" (VM setting, yes/no; set to yes at import for desktop builds)
        // keeps the guest's own bar: without it the Android 17 desktop launcher destroys its taskbar at once
        // ("No taskbar due to SYSUI_STATE_NAVIGATION_BAR_DISABLED").
        overrides["qemu.hw.mainkeys"] = if (s.guestNavBar || !(s.showNavBar && !(engine == Engine.N64 && kernel.navBarRequired))) "0" else "1"
        // отладка: run/props.extra — строки ключ=значение поверх всего остального
        File(paths.bin, "props.extra").takeIf { it.isFile }?.readLines()?.forEach { l ->
            val k = l.substringBefore('=').trim()
            if (k.isNotEmpty() && !k.startsWith("#") && l.contains('=')) overrides[k] = l.substringAfter('=').trim()
        }
        // 12+: package lists and settings stay binary XML (the default). An image once started with this set to false
        // (15.10, briefly) keeps the value in its saved properties, and 14 then cannot read its own text files
        // ("illegal attribute name: :strings" in DevicePolicyManagerService): put back explicitly.
        if (engine == Engine.N64) overrides["persist.sys.binary_xml"] = "true"
        overrides["net.dns1"] = "8.8.8.8"
        overrides["net.dns2"] = "1.1.1.1"
        // в прошивках старая база часовых поясов — передаём текущее смещение, а не название зоны
        overrides["persist.sys.timezone"] = gmtZone()
        // what init reads after /system/build.prop: the default properties of a system-only image (8.0+) and the
        // vendor's own files (on a Treble image the vendor side is the engine's). Only what the image does not say.
        val later = LinkedHashMap<String, String>()
        // Modified for AEmulator Plus (2026-10-30): a single-tree image (Starnix Wear, Android 15/Baklava) keeps the
        // vendor's build.prop outside /vendor, so ro.board.api_level and ro.vendor.build.version.sdk never reached the
        // property area and linkerconfig aborted (zygote then exits with code 0: no ld.config.txt, no ART)
        val vendorProps = listOf("vendor/build.prop", "system/vendor/build.prop", "vendor/etc/build.prop", "system/vendor/etc/build.prop")
            .map { File(paths.root, it) }.filter { it.isFile }
        val fileLists = listOf("system/etc/prop.default", "vendor/default.prop").map { File(paths.root, it) } + vendorProps
        for (f in fileLists) runCatching {
            if (f.isFile) PropArea.parseProps(f.readText()).forEach { (k, v) -> later.putIfAbsent(k, v) }
        }
        if (vendorProps.isNotEmpty() && !File(paths.root, "vendor/build.prop").isFile) log("props: vendor properties read from ${vendorProps.first().relativeTo(paths.root).path}")
        // A firmware's own vendor built without VNDK (15+: no ro.vndk.version, the system has the unversioned LLNDK
        // list) must keep it unset - linkerconfig then gives the vendor the current LLNDK set; with the engine's
        // "34" it took VNDK 34's list and vendor libbinder lost libapexsupport.so.
        // (the LLNDK list is named llndk.libraries.txt, or llndk.libraries.<level>.txt, or with underscores on some trees)
        val llndkList = listOf("system/etc", "system/system/etc", "vendor/etc").map { File(paths.root, it) }.any { d ->
            d.listFiles().orEmpty().any { it.isFile && Regex("""llndk[._]libraries([._][0-9]+)?\.txt""").matches(it.name) }
        }
        // (a tree without any vendor build.prop - the engine then supplies the vendor side - is no different: the system's
        // LLNDK list is all linkerconfig has to go by)
        // Modified for AEmulator Plus (2026-11-01): only where the linker's namespaces come from linkerconfig (11+, trebleLinkerConfig).
        // Android 10 has no generator: its linker reads /system/etc/ld.config.<ro.vndk.version>.txt, and with the property left
        // unset (a GSI of 10 has llndk.libraries.29.txt and no vendor build.prop, so this used to be "vndk-less") it found no
        // configuration at all - no runtime namespace, so libnativeloader.so (app_process, every zygote) and libandroidicu.so
        // (bootanimation, mediaserver, audioserver, cameraserver, drmserver...) were "not found".
        val vndkLessVendor = kernel.trebleLinkerConfig && !later.containsKey("ro.vndk.version") && llndkList &&
            (vendorProps.isNotEmpty() || File(paths.root, "apex").listFiles().orEmpty().none { it.name.startsWith("com.android.vndk.v") })
        log("props: vendor build.prop files=${vendorProps.map { it.relativeTo(paths.root).path }}, llndk list=$llndkList, vndk-less=$vndkLessVendor")
        // linkerconfig of a Baklava tree takes the vendor's API level from ro.board.api_level / ro.vendor.api_level and
        // defines its vendor sanitizer variables from it; with neither it aborts. The tree says its LLNDK level.
        if (vndkLessVendor && !later.containsKey("ro.board.api_level") && !later.containsKey("ro.vendor.api_level")) {
            val llndk = runCatching { PropArea.parseProps(File(paths.root, "system/build.prop").readText())["ro.llndk.api_level"] }.getOrNull()
                ?: kernel.props["ro.llndk.api_level"]
            if (llndk != null) { later["ro.board.api_level"] = llndk; log("props: ro.board.api_level = $llndk (taken from ro.llndk.api_level)") }
        }
        // 11+: linkerconfig reads ro.vndk.version and aborts ("Unable to access VNDK APEX at /apex/com.android.vndk.v34",
        // then a fatal check) when the tree has no com.android.vndk.v<that version>: a Wear or other non-generic image
        // may carry other snapshots or none. With no /linkerconfig nothing finds its namespaces (libc stays, but ART,
        // ICU, statsd... and every vendor program die with "library not found"). So the engine's default is moved to
        // a version the tree has; with no VNDK package at all the property stays unset (the system's unversioned LLNDK
        // list, as for a vendor built without VNDK).
        val vndkPackages: List<Int>? =
            if (engine == Engine.N64 && kernel.trebleLinkerConfig && File(paths.root, kernel.linkerConfigTool).isFile)
                File(paths.root, "apex").listFiles().orEmpty().mapNotNull { d ->
                    Regex("""com\.android\.vndk\.v(\d+)""").matchEntire(d.name)?.groupValues?.get(1)?.toIntOrNull()
                        ?.takeIf { d.isDirectory && (File(d, "lib64").isDirectory || File(d, "lib").isDirectory) }
                }.sorted()
            else null
        if (engine == Engine.N64) kernel.propDefaults.forEach { (k, v) ->
            if (k == "ro.vndk.version") {
                if (vndkLessVendor) return@forEach
                if (vndkPackages != null) {
                    val want = v.toIntOrNull()
                    if (want != null && want !in vndkPackages) {
                        val use = vndkPackages.lastOrNull { it <= want } ?: vndkPackages.firstOrNull()
                        if (use == null) log("vndk: no com.android.vndk.v* package in the tree, ro.vndk.version left unset (engine default was $v)")
                        else { log("vndk: com.android.vndk.v$v is not in the tree, ro.vndk.version = $use (has: ${vndkPackages.joinToString()})"); later.putIfAbsent(k, use.toString()) }
                        return@forEach
                    }
                }
            }
            later.putIfAbsent(k, v)
        }
        if (engine == Engine.N64 && kernel.derivedIdentity) deriveIdentity(later)
        // Without Treble's own check (it needs SELinux), system_server of 12 compares the partitions' fingerprints
        // and shows "There's an internal problem with your device" when the vendor's is of another build - which it
        // is on every phone updated from an earlier release.
        // init reads the vendor's properties after the system's and a later value wins (but for ro.*): the generic
        // system part of such a firmware says a 36 MB Java heap, the vendor's file has the phone's real sizes
        if (engine == Engine.N64 && kernel.vendorHeapProps) runCatching {
            PropArea.parseProps(File(paths.root, "vendor/build.prop").readText()).forEach { (k, v) ->
                if (k.startsWith("dalvik.vm.heap")) overrides.putIfAbsent(k, v)
            }
        }
        if (engine == Engine.N64 && kernel.mediaProfilesFallback) runCatching {
            val etc = File(paths.root, "vendor/etc")
            // (Qualcomm's libmedia opens _vendor, or the chip's name on bengal: _khaje, _scuba)
            listOf("media_profiles_V1_0.xml", "media_profiles.xml").firstOrNull { File(etc, it).isFile }?.let { have ->
                for (name in listOf("vendor", "khaje", "scuba")) File(etc, "media_profiles_$name.xml").let {
                    if (!it.exists()) runCatching { android.system.Os.symlink(have, it.absolutePath) }
                }
            }
        }
        if (engine == Engine.N64 && kernel.oneFingerprint) runCatching {
            PropArea.parseProps(File(paths.root, "system/build.prop").readText())["ro.system.build.fingerprint"]?.let { fp ->
                overrides["ro.vendor.build.fingerprint"] = fp; overrides["ro.bootimage.build.fingerprint"] = fp
            }
        }
        synchronized(this) { trebleOriginals = emptyMap() }
        if (!props.prepare(overrides, later, if (engine == Engine.N64) kernel.propAreaSize else PropArea.SIZE)) error("property area not ready")
        // Added for AEmulator Plus (2026-11-15): a pre-1.0 runtime picks its virtual machine with runtime.vm (JamVM or Dalvik).
        // The property comes from the tree's own build.prop; it is put into the area again here so that an image imported
        // before JamVM was recognised (template written without it) and a tree with no build.prop value (class-file jars and
        // libjamvm.so only) start the machine that can load them. The guest asks for it over the pre-1.0 property protocol.
        LegacyFirmware.runtimeVm(paths.root)?.let { vm ->
            if (props.get("runtime.vm") != vm) props.put("runtime.vm", vm)
            log("runtime: ${if (vm == LegacyFirmware.VM_JAM) "JamVM" else "Dalvik"} (runtime.vm=$vm)")
        }
        // Added for AEmulator Plus (2026-11-01). The generic system part of a firmware says a 36 MB Java heap
        // (dalvik.vm.heapsize=36m) and only the vendor's build.prop has the phone's real sizes (see above). A tree
        // with no vendor build.prop at all (log: "props: vendor build.prop files=[]") keeps the 36 MB, zygote starts
        // with -Xmx36m and system_server of 14+ runs out of Java heap while it starts the third-party-apps phase:
        // "Throwing OutOfMemoryError ... growth limit 37748736", then Process.killProcess(own pid), "Exit zygote
        // because system server has terminated" (zygote exits with 137). A heap that small is no real device's: raise
        // it to what a phone of this class has, unless the user picked a RAM budget (overrides already set above).
        if (engine == Engine.N64 && img.api >= 26 && !overrides.containsKey("dalvik.vm.heapsize")) {
            fun mb(v: String?) = v?.trim()?.removeSuffix("m")?.toIntOrNull() ?: 0
            val heap = mb(props.get("dalvik.vm.heapsize"))
            if (heap < MIN_JAVA_HEAP_MB) {
                val growth = mb(props.get("dalvik.vm.heapgrowthlimit"))
                props.put("dalvik.vm.heapsize", "512m")
                if (growth < 192) props.put("dalvik.vm.heapgrowthlimit", "256m")
                log("props: dalvik.vm.heapsize was ${heap}m, too small for system_server: heapsize 512m, " +
                    "heapgrowthlimit ${props.get("dalvik.vm.heapgrowthlimit")}")
            }
        }
        // Added for AEmulator Plus (2026-11-05). x86 / x86-64 firmware: its 32-bit zygote (app_process32 under libqemu_i386.so,
        // -B 0, reserved_va left at 0 by tools/patch_i386_translator_reserved_va.py) dies on startup with
        // "Failed anonymous mmap(0x0, 1074003968, ...): Out of memory" / "Check failed: region_space_mem_map.IsValid()".
        // ART's concurrent-copying region space maps TWICE -Xmx (-Xmx512m -> 1024 MB) and prefers 0x12c00000. Without a
        // reservation QEMU's guest mmap tries only two spots (after the last mapping, then TASK_UNMAPPED_BASE 0x40000000)
        // and the guest stack and linker sit at 0x40000000, so the room below is 724 MB from 0x12c00000: 512m never fits.
        // 320m (a 640 MB mapping, growth limit stays <= 256m) lands at ART's own preferred address.
        if (engine == Engine.N64 && img.arch.foreign) {
            fun mb(v: String?) = v?.trim()?.removeSuffix("m")?.toIntOrNull() ?: 0
            val heap = mb(props.get("dalvik.vm.heapsize"))
            if (heap > FOREIGN_MAX_JAVA_HEAP_MB) {
                props.put("dalvik.vm.heapsize", "${FOREIGN_MAX_JAVA_HEAP_MB}m")
                if (mb(props.get("dalvik.vm.heapgrowthlimit")) > FOREIGN_MAX_JAVA_HEAP_MB)
                    props.put("dalvik.vm.heapgrowthlimit", "${FOREIGN_MAX_JAVA_HEAP_MB}m")
                log("props: dalvik.vm.heapsize was ${heap}m, ${FOREIGN_MAX_JAVA_HEAP_MB}m for an ${img.arch.name} firmware " +
                    "(the 32-bit zygote's 2 x Xmx region space has to fit below the guest stack at 0x40000000)")
            }
        }
        // images imported before these defaults existed (or whose init.rc lacks them): ActivityManager needs every one of them
        if (img.api <= 15) for ((k, v) in app.aemu.importer.Analyzer.LMK_DEFAULTS) if (props.get(k).isNullOrEmpty()) props.put(k, v)
        ensureMediaProfiles()
        fixer.skipPreBoot(props)
        // Do not let the older Sony migration un-provision data completed by the explicit option.
        if (SetupWizardOption.restoreSonyFlow(s.skipSetupWizard,
                File(paths.root, "data/system/aemu-setup-skip.properties").isFile))
            fixer.restoreSonySetupFlow()
        fixer.noScreenSleep()
        if (s.skipSetupWizard) fixer.provisionBeforeBoot()
        fixer.prepareGps(s.gps && gpsSupported)
        InitPlan.forgetLazyAidl()
        ctlPlan = null; zygotePlanCache = null; zygoteCtlStopped = false
        props.onSet = { k, v -> onProp(k, v) }
        props.onCtl = { start, svc, restart -> onCtl(start, svc, restart) }

        // 3. службы хоста
        props.serve()
        input.rateHz = s.touchHz
        input.mtMode = effectiveMtMode(s)
        input.legacyMouseButton = LegacyFirmware.isPreRelease(img.release)
        input.touchEnabled = !LegacyFirmware.isPreRelease(img.release)
        input.detectHome(paths.root)
        input.trackballEnabled = settings.trackball
        input.mouseEnabled = mouseActive
        input.keyboardEnabled = keyboardActive
        input.spenEnabled = spenActive
        input.xperiaPlayEnabled = xperiaPlayActive
        input.api = img.api
        // 64-bit firmware on the native engine reads 24-byte events; a 32-bit-only one (qemu-arm) reads 16-byte ones
        input.wide = InputService.wideFor(engine, isPure32Tree(paths.root))
        input.serve()
        if (engine != Engine.N64) vibration.serve()   // 64-bit guests get vibration through Sensors
        motion.serve()
        if (s.camera && cameraSupported) camera.serve()
        if (s.microphone && microphoneSupported) microphone.serve()
        if (btMode() != BtMode.OFF) bluetooth.serve()
        if (s.nfc && nfcSupported) nfc.serve()
        if (s.gps && gpsSupported) gps.serve()
        frames.serve()
        if (s.radio) {
            if (cdmaPlan.cdma) log("radio: CDMA emulation on (" + (if (cdmaPlan.lteOnCdma) "firmware is LTE on CDMA" else "CDMA-only phone") + ")")
            else if (cdmaPlan.firmwareLteOnCdma) log("radio: firmware declares LTE on CDMA, CDMA emulation is off in settings: telephony.lteOnCdmaDevice cleared, GSM phone")
            if (img.api >= 26) TreeFixer(ctx, paths, img, ::log).writeRadioHalConfig(secondaryRil?.let { r -> { r.halConfig(false) } }) { ril.halConfig(it, secondaryRil) }
            ril.serve()
            secondaryRil?.serve()
        } else log("radio: emulation disabled in settings")
        vold.serve()
        // 1.0-1.5: the framework talks to mountd, not vold; the real daemon is not started (InitPlan.SKIP)
        if (img.api in 1..3) VoldStub(paths, img.sdcardPath, ::log, "mountd", api = img.api, onStorageState = ::setStorageState)
            .also { it.serve(); extraStubs.add(it) }
        // у vold производителей бывают дополнительные сокеты (Samsung: usbstorage, enc_report) — отвечаем «ладно»
        runCatching {
            // 7.0+ keeps vold (with its cryptd socket) in /system/etc/init
            val rcFiles = listOf(paths.root, File(paths.root, "system/etc/init"))
                .flatMap { d -> d.listFiles()?.filter { it.isFile && it.name.endsWith(".rc") } ?: emptyList() }
            val rc = InitPlan.parse(rcFiles)
            rc.services["vold"]?.sockets?.keys?.filter { it != "vold" }?.forEach { name ->
                VoldStub(paths, img.sdcardPath, ::log, name).also { it.serve(); extraStubs.add(it) }
            }
        }
        // MediaTek: libaudioflinger сам работает с устройством /dev/eac (звуковой драйвер MTK) и читает из
        // него — наш канал звука под тем же именем его вешает, а за ним mediaserver и всю систему.
        // Для MTK /dev/eac ведёт в /dev/null: без звука, но без зависания.
        if (TreeFixer.isMtkAudio(paths.root)) {
            runCatching {
                val eac = audio.fifo
                if (!isLinkTo(eac, "/dev/null")) { eac.delete(); android.system.Os.symlink("/dev/null", eac.absolutePath) }
                // голосовой канал модема (CCCI): без него AudioMTKHardware бесконечно ждёт модем
                for (n in listOf("ccci_pcm_rx", "ccci_pcm_tx")) {
                    val f = File(paths.root, "dev/$n")
                    if (!isLinkTo(f, "/dev/null")) { f.delete(); android.system.Os.symlink("/dev/null", f.absolutePath) }
                }
            }
            // our HAL replaces the MTK one (TreeFixer) and plays through its own channel
            audio.makeFifo(); audio.start()
            log("audio: MediaTek, emulator HAL via /dev/aemu_pcm")
        } else { audio.makeFifo(); audio.start() }
        events.start()
        // LPW39 (L preview, API 20) already logs through logd's /dev/socket/logdw; without the host receiver every ART message is lost
        if (img.api >= 21 || isLpw39) logd.start()
        lights.start()
        if (engine == Engine.N64) { sensors.start(); mic.start(); cameraFeed.start() }
        if (img.api >= 14) runCatching { dns.ensure() }
        // the RAM the guest is told it has (its /proc/meminfo, scaled by the kernel): the framework sizes its background by it
        if (engine == Engine.N64) runCatching {
            val f = File(paths.root, "dev/.aemu-ram")
            if (kernel.ramBudget) f.writeText((GuestRunner.guestRamMb(img.api, s.ramMb) * 1024L).toString()) else f.delete()
        }
        // the disk size the guest reports (the free space is the phone's own, see StorageSpoof)
        if (engine == Engine.N64) StorageSpoof.writeNode(paths.root, s.storageGb)
        // the SD card's size and paths for the 64-bit engines (Added for AEmulator Plus, 2026-12-07)
        if (engine == Engine.N64) SdCardSpoof.writeNode(paths.root, SdCardSpoof.config(s), img)
        lmk = GuestLmk(paths.root, s.lowRam, ::log, RamChoice.resolve(s.ramMb), MemoryMode.parse(s.memoryMode)).also { it.start() }
        val netCfg = startNetDebug(s) ?: if (s.netProxy) net.start() else GuestRunner.NetConfig()
        runner.sdcardHost = sd
        val r = GuestRunner(paths, img.copy(settings = settings), netCfg.copy(glPath = if (s.gpu) "/dev/socket/gl" else null)).also {
            it.sdcardHost = sd
            it.singleTouch = singleTouchWanted(s)
            // отладка: файл run/binder.verbose включает полную трассировку binder в binder-warn.log
            it.binderVerbose = File(paths.bin, "binder.verbose").exists()
            it.userQemuArgs = s.qemuArgs
        }
        runnerRef = r
        Keeper.hold(ctx, img.name)

        watchFb0()
        bootAt = System.currentTimeMillis()
        bootDoneAt = 0
        everBooted = false; zygoteRestarts = 0; imeRetried = false; heapAbortRetries = 0; geofenceRetried = false
        bootAnimCheckRunning.set(false); bootAnimFixes = 0; peripheralClaimReleased = false
        touchWizMediaStarted = false
        noteBoot.interrupted()
        pendingNote = ImageStore.get(ctx, img.id)?.oneTimeNote ?: img.oneTimeNote
        screenUpAt = 0; zygoteCrashes.clear()
        setState(State.BOOTING)

        // 4. binder
        paths.binderSock.delete()
        paths.hwbinderSock.delete()
        paths.vndbinderSock.delete()
        paths.creds.let { d -> d.listFiles()?.forEach { it.delete() }; d.mkdirs() }
        startBinder()
        if (!waitFor("binder socket", 15_000) { paths.binderSock.exists() }) error("binderd failed to start")
        startTund(s)
        if (engine == Engine.N64 && kernel.treble) {
            waitFor("hwbinder socket", 5_000) { paths.hwbinderSock.exists() }
            waitFor("vndbinder socket", 5_000) { paths.vndbinderSock.exists() }
        }

        // 11+: the linker takes its library namespaces (which APEX module gives which library to whom) from
        // /linkerconfig, written at every boot by the firmware's own generator; init runs it before any service
        if (engine == Engine.N64 && File(paths.root, kernel.linkerConfigTool).isFile) runCatching {
            apexInfoList()
            File(paths.root, "linkerconfig").mkdirs()
            // (a generator that writes the one-namespace configuration of a device before Treble for
            // ro.treble.enabled=false - MIUI 12.5's does, and no vendor program finds its VNDK - reads "true" here)
            val own = if (kernel.trebleLinkerConfig) props.privateCopy("linkerconfig", mapOf("ro.treble.enabled" to "true")) else null
            val (code, out) = r.run(listOf("/" + kernel.linkerConfigTool, "--target", "/linkerconfig"), 30_000,
                if (own != null) mapOf("AEMU64_PROPS_FILE" to own.absolutePath) else emptyMap())
            log("linkerconfig: exit $code, ld.config.txt=${File(paths.root, "linkerconfig/ld.config.txt").isFile}")
            if (code != 0 || !File(paths.root, "linkerconfig/ld.config.txt").isFile) log("linkerconfig: exit $code ${out.trim().let { if (it.length > 700) it.take(400) + " ... " + it.takeLast(300) else it }}")
        }

        r.derivedExports = emptyMap()
        // Modified for AEmulator Plus (2026-11-19): derive_classpath aborts on anything below Android 12 ("Check failed:
        // android::modules::sdklevel::IsAtLeastS() derive_classpath must only be run on Android 12 or above", exit 134): a
        // firmware of 11 (API 30) whose sdkext module was updated carries the tool but its own init.environ.rc has the class paths
        if (engine == Engine.N64 && img.api < 31 && File(paths.root, "apex/com.android.sdkext/bin/derive_classpath").isFile)
            log("derive_classpath: skipped (api ${img.api}, the firmware's own class paths from init.environ.rc are used)")
        if (engine == Engine.N64 && img.api >= 31 && File(paths.root, "apex/com.android.sdkext/bin/derive_classpath").isFile) runCatching {
            val out = File(paths.root, "data/system/environ/classpath")
            out.parentFile?.mkdirs(); out.delete()
            // Modified for AEmulator Plus (2026-10-31): this tree is Android 15 (sdk 35) built from the branch that became
            // Baklava, and its class path fragments name six platform/apex jars with min_sdk_version "Baklava"
            // (framework-graphics, -location, -nfc, -ranging, -virtualization, -crashrecovery, service-crashrecovery).
            // derive_classpath leaves them out at sdk 35 ("not installing ... with min_sdk_version Baklava"), BOOTCLASSPATH
            // lacks them, zygote dies in SystemServiceRegistry (NoClassDefFoundError, no stack trace) and app_process
            // ends with exit code 0. Faking the sdk or codename for the tool does not help (tried: the property copy is
            // ignored), and the tree stays what it is: sdk 35. What is fixed is the data: the jars are in the tree, so the
            // fragments' own "Baklava" requirement is switched off: its protobuf tag is changed to an unused field number
            // (same length, nothing else moves), so derive_classpath reads the jar as having no minimum. (Rewriting the value
            // to "0000000" was tried: derive_classpath aborts with "negative version".)
            val baklavaJars = baklavaClasspathJars()
            val fixed = if (baklavaJars.isEmpty()) 0 else patchBaklavaFragments()
            log("derive_classpath: sdk=${props.get("ro.build.version.sdk")} codename=${props.get("ro.build.version.codename")}, " +
                "${baklavaJars.size} jar(s) with a pre-release min_sdk_version (Baklava / DEV) in the fragments, $fixed requirement(s) rewritten")
            val (code, msg) = r.run(listOf("/apex/com.android.sdkext/bin/derive_classpath", "/data/system/environ/classpath"), 30_000)
            if (code != 0 || !out.isFile) log("derive_classpath: exit $code ${msg.trim().takeLast(300)}")
            else r.derivedExports = out.readLines().mapNotNull { l -> l.trim().split(' ', limit = 3).takeIf { it.size == 3 && it[0] == "export" }?.let { it[1] to it[2] } }.toMap()
            // proof: every jar that was held back and is on disk must now be in one of the class paths
            val exported = r.derivedExports.values.joinToString(":")
            val left = baklavaJars.filter { File(paths.root, it.removePrefix("/")).isFile && it !in exported }
            if (baklavaJars.isNotEmpty())
                log(if (left.isEmpty()) "derive_classpath: all ${baklavaJars.size} held-back jars are in the class paths"
                    else "✖ derive_classpath: still left out: ${left.joinToString()}; zygote will fail in SystemServiceRegistry")
        }.onFailure { log("✖ derive_classpath: ${it.javaClass.simpleName}: ${it.message}") }

        // CC boot image (see CcBootImage): needs the class paths derive_classpath just wrote
        val primary64 = primaryZygoteIs64()
        if (ccRebuild) {
            val res = runCatching { CcBootImage.rebuild(paths.root, r, r.derivedExports, { props.get(it) }, ::log, is64 = primary64) }
                .getOrElse { CcBootImage.Result(false, it.message ?: it.toString()) }
            if (!res.ok) {
                log("art: falling back to the libart patch (${res.note})")
                applyNoReadBarrierFallback({ props.get(it) }, { k, v -> props.put(k, v) })
            }
        }
        // Added for AEmulator Plus (2026-11-01): a firmware with no boot image at all (a GSI): the image is built here, in place,
        // instead of by zygote in memory (see CcBootImage.ensureScratch)
        if (bootImageOn && primary64) {
            val res = runCatching { CcBootImage.ensureScratch(paths.root, r, r.derivedExports, { props.get(it) }, ::log) }
                .getOrElse { CcBootImage.Result(false, it.message ?: it.toString()) }
            if (!res.ok) {
                // (the same way the setting's "off" does it: an image that could not be made must not be left for zygote to
                // compile in memory and fail on)
                log("art: no boot image (${res.note}); the guest runs without one")
                runWithoutBootImage { k, v -> props.put(k, v) }
            }
        }

        // partition seat, layer 2: the ramdisk /init is the boot; the service plan below
        // stands down, the host keeps the session furniture (the binder core above, the
        // screen, input, power via the watchdog)
        if (seatMode) { startSeatInit(r); return }
        // 5. службы гостя по плану из init.rc прошивки
        val basePlan = servicePlan().filter { it.name !in InitPlan.NEVER_START }.ifEmpty { InitPlan.fallback(img, paths.root) }
        // Samsung 2.x boot logo + PowerOn sound (playlogos1); images imported earlier have no such entry in their saved plan
        val logoPlan = if (File(paths.bin, BootMediaServices.LEGACY_LOGO_OFF).exists()) basePlan
                       else BootMediaServices.withLegacyLogo(basePlan, paths.root, img.api)
        // Added for AEmulator Plus (2026-11-14): an x86 / x86-64 firmware with no keymaster HAL service of its own (a system-only
        // image such as the Android 10 SDK one: /vendor has no HAL at all, and the engine's keymaster services are ARM programs that
        // are not installed for a translated firmware). The real keystore daemon then asks hwservicemanager for
        // android.hardware.keymaster@4.0 and @3.0, finds neither, and aborts ("Check failed: kmDevices[TRUSTED_ENVIRONMENT]
        // Error no viable keymaster device found", exit 134); it was restarted twelve times and each start cost seconds of
        // translated start-up. It is not started at all: the stand-in below (aemu-keystore, which registers
        // "android.security.keystore" and answers "no error") is what system_server needs to come up, as on a 32-bit board
        // without a keymaster HAL. A firmware that does bring a keymaster service keeps its keystore.
        // Modified for AEmulator Plus (2026-11-23): a 32-bit-only firmware is the same case. The engine has no 32-bit software keymaster
        // for 8.0 ("keymaster: the engine has no 32-bit software keymaster for this release") and the board's QSEE one is set aside,
        // so the keystore daemon exited with code 255 in every start (restarted 12 times) while aemu-keystore already answered.
        val plan = if (engine == Engine.N64 && (img.arch.foreign || isPure32Tree(paths.root)) && img.api in 23..32 && logoPlan.any { it.name == "keystore" } &&
            logoPlan.none { s -> isKeymasterHal(s.name) || isKeymasterHal(s.argv.firstOrNull().orEmpty()) }) {
            log("keymaster: the firmware has no keymaster HAL service, so the keystore daemon is not started (it would exit in every start); the stand-in serves \"android.security.keystore\"")
            logoPlan.filter { it.name != "keystore" }
        } else logoPlan
        if (plan.any { it.name == BootMediaServices.LEGACY_LOGO }) log("boot logo: playlogos1 will run (Samsung 2.x boot animation and sound)")
        var glDone = false
        val wifiOn = settings.wifi && wifiSupported && File(paths.root, WifiEmu.JAR_PATH).isFile
        if (settings.wifi && wifiSupported && !wifiOn) log("wifi: ${WifiEmu.JAR_NAME} is not installed (build guest-wifi/build.sh), the guest keeps its normal network")
        WifiEmu.write(paths.root, settings, wifiOn, img.api)
        // TCL (TCT) Android 12+: the firmware's default hotspot config throws on an empty passphrase and takes system_server (and zygote) down
        runCatching { if (SoftApSeed.seed(paths.root, img.api)) log("wifi: hotspot config seeded (TCT firmware would crash system_server building its default)") }
            .onFailure { log("wifi: hotspot config seed failed: ${it.message}") }
        if (wifiOn) log("wifi: emulated network \"${settings.wifiSsid}\" (${if (WifiEmu.secured(settings)) settings.wifiSecurity.id else "open"})")
        // (debugging, see Kernel64.syncLog: only the first N services are started, then the guest is left as it is)
        val stopAfter = if (engine == Engine.N64 && kernel.syncLog) runCatching { File(paths.root, "dev/.aemu-stop-after").readText().trim().toInt() }.getOrNull() else null
        if (stopAfter != null) log("stop-after $stopAfter of: " + plan.filter { !it.onDemand }.mapIndexed { i, s -> "$i ${s.name}" }.joinToString())
        var started = 0
        if (!stopping) LegacyRootPackage.forMethod(activeRootMethod)?.let { startLegacyRoot(it, r) }
        // The guest's adbd is initialized here: binder is up, the linker config and class paths are written, the runner exists,
        // so `sh` and everything it execs start. Real init starts adbd at this point (before zygote); from now on the shell is
        // offered, however the rest of the boot goes.
        if (!stopping) {
            setAdbd(true)
            if (adb.savedEnabled()) { log("adb: network ADB was on for this VM, starting it"); adb.start() }
            log("★ adbd initialized ${(System.currentTimeMillis() - bootAt) / 1000} s after start: adb shell is available before the system finishes booting")
        }
        // Magisk post-fs-data stage, run by the host before the first service starts - except that real
        // init has servicemanager running by then (it is started in `on init`, post-fs-data comes later). A module daemon started
        // from a post-fs-data script (LSPosed's lspd) talks to servicemanager at once; with none yet, every transaction on its
        // handle 0 failed with DeadObjectException for good ("error in addService", "service package is not started, wait 1s",
        // then "Fail to get binder for system server": the module installed fine but never worked). So the stage runs right after
        // servicemanager has been started; a plan without one keeps the old place.
        var magiskStageDone = false
        fun magiskStage() { if (!magiskStageDone) { magiskStageDone = true; if (!stopping) magiskPostFsData() } }
        if (plan.none { !it.onDemand && it.name == "servicemanager" }) magiskStage()
        for (svc in plan) {
            if (stopping) return
            if (activeRootMethod == RootMethod.SUPERSU &&
                svc.argv.firstOrNull()?.substringAfterLast('/') in setOf("su", "daemonsu") &&
                (svc.name == "su_daemon" || svc.argv.any { it in setOf("--daemon", "--auto-daemon", "-d", "-ad") })) {
                props.put("init.svc.${svc.name}", "stopped")
                log("supersu: replaced firmware service ${svc.name}")
                continue
            }
            if (svc.onDemand) { props.put("init.svc.${svc.name}", "stopped"); continue }
            if (stopAfter != null && started++ >= stopAfter) {
                log("stop-after $stopAfter: holding before ${svc.name}")
                Thread.sleep(60_000)
                log("stop-after $stopAfter: 60 s passed, alive: ${alive().joinToString()}")
                return
            }
            // GL-мост должен ждать гостя до SurfaceFlinger/zygote
            if (!glDone && (svc.name == "surfaceflinger" || svc.name == "zygote" || svc.name == "bootanim")) {
                glUp(); glDone = true
            }
            // (not on API 1, Pre-1.0 and 1.0: the placeholder services crash system_server there, see TreeFixer.installEngineFiles)
            // Samsung: native SensorService/libsensorhub wait for "sensorhubservice" forever; a placeholder binder ends the wait
            if (svc.name == "zygote" && !legacyFw && img.api >= 2 && engine == Engine.KK && File(paths.root, "system/framework/aemu-sensorhub.jar").isFile) {
                synchronized(procs) { procs.remove("aemu-sensorhub") }?.let { runCatching { it.destroyForcibly() } }
                startService(GuestService("aemu-sensorhub", listOf(appProcess,
                    "-Djava.class.path=/system/framework/aemu-sensorhub.jar", "/system/bin",
                    "app.aemu.stub.SensorHubStub", "sensorhubservice"), optional = true))
            }
            // 1.5–2.1: system_server's BluetoothA2dpService needs the BlueZ D-Bus socket, which the guest does not have, so it
            // fails to start ("Could not init BluetoothA2dpService") and "bluetooth_a2dp" is never registered. Vendor Bluetooth
            // apps then die in BluetoothA2dp.<init> ("Bluetooth A2DP service not available!", com.android.WizBTsettings
            // crashing at every BOOT_COMPLETED). The same placeholder binder answers every call "empty"; it exits at once
            // when a real service is already registered.
            if (svc.name == "zygote" && !legacyFw && img.api in 2..8 && engine == Engine.KK && File(paths.root, "system/framework/aemu-stubs.jar").isFile) {
                synchronized(procs) { procs.remove("aemu-a2dp") }?.let { runCatching { it.destroyForcibly() } }
                startStub(GuestService("aemu-a2dp", listOf(appProcess,
                    "-Djava.class.path=/system/framework/aemu-stubs.jar", "/system/bin",
                    "app.aemu.stub.BtStub", "bluetooth_a2dp"), optional = true))
            }
            // 10+: the package manager requires apexd's binder service, which is there once apexd reports "ready"
            if (svc.name == "zygote" && engine == Engine.N64 && plan.any { it.name == "apexd" })
                waitFor("apexd", 15_000) { props.get("apexd.status") == "ready" }
            // 4.2+: заглушка bluetooth_manager до зиготы (system_server с ro.kernel.qemu=1 свою не поднимает)
            if (svc.name == "zygote" && !legacyFw && img.api >= (if (engine == Engine.N64) 9 else 5) && engine != Engine.GB && File(paths.root, "system/framework/aemu-stubs.jar").isFile) {
                // 2.0–4.1 look up "bluetooth" instead; without it BluetoothAdapter is null and the vendor's code crashes. On
                // 2.0/2.1 (API 5-7, Samsung GT-I5500) that is StatusBarService.readQuickPanelSetting, called from systemReady()
                // in system_server: the NullPointerException kills it and zygote exits with 137.
                val btName = if (img.api >= 17) "bluetooth_manager" else "bluetooth"
                // 4.4 and 4.4W (API 19-20, incl. Wear): the typed bridge client (classic + BLE). 4.1-4.3 and 5.0-7.1: the generic
                // client, which reads the guest framework's own interfaces (classic only; 4.1 has no RFCOMM to bridge). It has
                // the placeholder on its class path and falls back to it if it cannot start. Older versions keep the placeholder.
                val bridgeJar = img.api in 19..20 && File(paths.root, "system/framework/aemu-bt.jar").isFile
                val anyJar = !bridgeJar && img.api in 16..25 && File(paths.root, "system/framework/aemu-bt-any.jar").isFile
                synchronized(procs) { procs.remove("aemu-bt") }?.let { runCatching { it.destroyForcibly() } }
                startStub(GuestService("aemu-bt", listOf(appProcess,
                    "-Djava.class.path=/system/framework/${when { bridgeJar -> "aemu-bt.jar"; anyJar -> "aemu-bt-any.jar:/system/framework/aemu-stubs.jar"; else -> "aemu-stubs.jar" }}", "/system/bin",
                    when { bridgeJar -> "app.aemu.stub.BtService"; anyJar -> "app.aemu.stub.AnyBtService"; else -> "app.aemu.stub.BtStub" }, btName), optional = true))
                // aemu-bt and aemu-net load the same aemu-stubs.jar. On 5.0+ the first ART start of that jar creates its
                // compiled copy in dalvik-cache; two processes doing it at once made one of them SIGBUS (exit 135) and the
                // guest then had no bluetooth_manager (BluetoothAdapter null, Wear home crash-loop). Let the first finish.
                if (!bridgeJar && img.api >= 21) {      // (the generic client also compiles a dex copy on its first ART start)
                    val t0 = SystemClock.uptimeMillis()
                    waitFor("aemu-bt first start", 4_000) { SystemClock.uptimeMillis() - t0 > 2_500 || !alive().contains("aemu-bt") }
                }
            }
            // emulated NFC: the guest's "nfc" service (tags come from the NFC manager, see NfcBridge); the firmware's own NFC app is parked
            if (svc.name == "zygote" && !legacyFw && nfcActive && File(paths.root, NfcEmu.JAR_PATH).isFile) {
                synchronized(procs) { procs.remove("aemu-nfc") }?.let { runCatching { it.destroyForcibly() } }
                startService(GuestService("aemu-nfc", listOf(appProcess,
                    "-Djava.class.path=/${NfcEmu.JAR_PATH}", "/system/bin", "app.aemu.stub.NfcStub", "nfc"), optional = true))
            } else if (svc.name == "zygote" && nfcActive) log("nfc: ${NfcEmu.JAR_NAME} is not installed, the guest keeps no NFC")
            // emulated GPS on Android 1.0 - 2.2: no receiver HAL there, the fixes go in as the "gps" test provider (GpsStub, aemu-wifi.jar)
            if (svc.name == "zygote" && !legacyFw && gpsActive && GpsEmu.stubApplies(engine, img.api) && File(paths.root, WifiEmu.JAR_PATH).isFile) {
                synchronized(procs) { procs.remove("aemu-gps") }?.let { runCatching { it.destroyForcibly() } }
                startService(GuestService("aemu-gps", listOf(appProcess,
                    "-Djava.class.path=/${WifiEmu.JAR_PATH}", "/system/bin", GpsEmu.STUB_CLASS), optional = true))
            } else if (svc.name == "zygote" && gpsActive && GpsEmu.stubApplies(engine, img.api)) log("gps: ${WifiEmu.JAR_NAME} is not installed or the firmware has no zygote, the guest keeps no GPS")
            // emulated Wi-Fi: the guest service answers WifiManager as a connected access point and, on 5.0+, registers the
            // Wi-Fi network itself (instead of the Ethernet placeholder below)
            if (svc.name == "zygote" && !legacyFw && wifiOn) {
                synchronized(procs) { procs.remove("aemu-wifi") }?.let { runCatching { it.destroyForcibly() } }
                startService(GuestService("aemu-wifi", listOf(appProcess,
                    "-Djava.class.path=/${WifiEmu.JAR_PATH}", "/system/bin", "app.aemu.stub.WifiStub"), optional = true))
            }
            // (well before zygote: apexd of 10+ looks for vold first and only then registers its own service, which the
            // package manager requires)
            if (svc.name == "surfaceflinger" && engine == Engine.N64 && kernel.binderVold && File(paths.root, "system/framework/aemu-stubs.jar").isFile) {
                synchronized(procs) { procs.remove("aemu-vold") }?.let { runCatching { it.destroyForcibly() } }
                startService(GuestService("aemu-vold", listOf("/system/bin/app_process",
                    "-Djava.class.path=/system/framework/aemu-stubs.jar", "/system/bin", "app.aemu.stub.VoldStub") + (if (kernel.volumeAtUserStart) listOf("userstart") else emptyList()), optional = true))
            }
            // 5.0–7.x: a registered network, otherwise ConnectivityService says "no active network" and browsers stay offline
            if (svc.name == "zygote" && !legacyFw && !wifiOn && (if (engine == Engine.N64) kernel.registeredNetwork else img.api in 21..25) && engine != Engine.GB && File(paths.root, "system/framework/aemu-stubs.jar").isFile) {
                synchronized(procs) { procs.remove("aemu-net") }?.let { runCatching { it.destroyForcibly() } }
                startStub(GuestService("aemu-net", listOf(appProcess,
                    "-Djava.class.path=/system/framework/aemu-stubs.jar", "/system/bin", "app.aemu.stub.NetStub") + (if (engine == Engine.N64 && Kernel64.forApi(img.api).ethernetStandIn) listOf("ethernet") else emptyList()), optional = true))
            }
            if (svc.name == "zygote" && engine == Engine.N64 && kernel.apexStandIn && File(paths.root, "system/framework/aemu-stubs.jar").isFile) {
                apexStandInList()
                synchronized(procs) { procs.remove("aemu-apex") }?.let { runCatching { it.destroyForcibly() } }
                startService(GuestService("aemu-apex", listOf("/system/bin/app_process",
                    "-Djava.class.path=/system/framework/aemu-stubs.jar", "/system/bin", "app.aemu.stub.ApexStub"), optional = true))
            }
            // services the firmware's programs call unchecked and nothing here registers
            if (svc.name == "zygote" && engine == Engine.N64 && File(paths.root, "system/framework/aemu-stubs.jar").isFile) {
                val names = Kernel64.standInServices(img.api).filter { (name, user) ->
                    runCatching { String(File(paths.root, user.substringBefore('#')).readBytes(), Charsets.ISO_8859_1).contains(user.substringAfter('#', name)) }.getOrDefault(false) }.keys
                synchronized(procs) { procs.remove("aemu-standin") }?.let { runCatching { it.destroyForcibly() } }
                if (names.isNotEmpty()) startService(GuestService("aemu-standin", listOf("/system/bin/app_process",
                    "-Djava.class.path=/system/framework/aemu-stubs.jar", "/system/bin", "app.aemu.stub.StandIn") + names, optional = true))
            }
            // 6.0-12: system_server's TrustManagerService calls KeyStore.onUserLockedStateChanged at boot phase 600 without a
            // null check. With no keymaster HAL (a 32-bit Qualcomm firmware: the engine's software keymaster cannot load its
            // libraries) keystore never registers "android.security.keystore", the call hits a null IKeystoreService,
            // system_server dies ("Failure starting system services") and zygote exits with 137. A stand-in answers
            // "no error" to every call so the system can come up (keys cannot be created without a real keymaster); a name
            // that a real keystore registered is left alone, and a real keystore that comes later replaces the stand-in.
            if (svc.name == "zygote" && engine == Engine.N64 && img.api in 23..32 &&
                File(paths.root, "system/framework/aemu-stubs.jar").isFile &&
                synchronized(procs) { procs.filter { (n, _) -> n.startsWith("keymaster") }.none { (_, p) -> p.isAlive } }) {
                log("keymaster: no keymaster HAL is running, so keystore cannot register; a stand-in answers the \"android.security.keystore\" calls")
                synchronized(procs) { procs.remove("aemu-keystore") }?.let { runCatching { it.destroyForcibly() } }
                startService(GuestService("aemu-keystore", listOf("/system/bin/app_process",
                    "-Djava.class.path=/system/framework/aemu-stubs.jar", "/system/bin", "app.aemu.stub.StandIn", "android.security.keystore"), optional = true))
            }
            // 4.4+: BatteryService.onStart dies on a null "batteryproperties" (healthd publishes it), and without the
            // battery state healthd pushes to its listener, the first isPowered() kills system_server. A 32-bit
            // firmware's static /sbin/healthd (linked at 0x8000) can fail to load under qemu-arm ("requires virtual
            // address space that is in use"): BatteryStub then serves the service from the guest's power_supply nodes.
            // (a name that is registered is left alone, so a healthd that did come up keeps its place)
            if (svc.name == "zygote" && engine == Engine.N64 && img.api >= 21 &&
                File(paths.root, "system/framework/aemu-stubs.jar").isFile &&
                synchronized(procs) { procs["healthd"]?.isAlive != true }) {
                log("healthd is not running: the battery service is served by the engine")
                synchronized(procs) { procs.remove("aemu-battery") }?.let { runCatching { it.destroyForcibly() } }
                startService(GuestService("aemu-battery", listOf("/system/bin/app_process",
                    "-Djava.class.path=/system/framework/aemu-stubs.jar", "/system/bin", "app.aemu.stub.BatteryStub"), optional = true))
            }
            if (svc.name == BootMediaServices.LEGACY_LOGO) { LegacyLogoPatch.apply(paths.root, ::log); LegacyLogoPatch.provideHeadsetState(paths.root, ::log) }
            // Samsung 2.x libaudiopolicy runs the same boot-sound thread inside mediaserver and, when
            // /sys/class/switch/h2w/state cannot be opened, calls fclose(NULL) -> SIGSEGV on every start (mediaserver
            // exit 139, restarted 12 times). playlogos1 may not exist or run on a given firmware, so the headset state
            // must be provided before mediaserver starts too, not only with the boot logo.
            if (svc.name == "mediaserver" && img.api < 16) LegacyLogoPatch.provideHeadsetState(paths.root, ::log)
            if (svc.name == "zygote" && needsBatteryPropertiesGuard) ensureBatteryProperties(plan)
            startService(svc)
            if (svc.name == "servicemanager") {
                waitFor("servicemanager", 5_000) { alive().contains("servicemanager") }
                Thread.sleep(700)           // it has to have taken the context-manager role before a module daemon calls it
                magiskStage()
            }
            svc.waitSocket?.let { sock -> waitFor("socket $sock", 20_000) { paths.socket(sock).exists() } }
            // The socket file only proves that dhdrun bound it. Do not start zygote (and with it system_server's NetdConnector)
            // until netd itself answers, and give a netd that never does a fresh start: see NetdProbe
            // Added for AEmulator Plus (2026-11-30): Windows 10 Mobile's AoW netd links librat and does not serve until the RunningAppTable
            // service exists, which system_server registers (com.microsoft.rat); with zygote held back for netd's first answer neither side
            // moved ("Waiting for service runningapptable..." for ever, the engine's three 15 s attempts killing and restarting netd). A real
            // init starts both at once, so for such a netd zygote follows the socket, as it does on every phone.
            if (svc.name == "netd" && svc.waitSocket == "netd" && img.api < 29 && !netdNeedsSystemServer()) ensureNetdServing(svc)
            else if (svc.name == "netd" && svc.waitSocket == "netd" && img.api < 29) log("netd: needs system_server (RunningAppTable), zygote is not held back for its first answer")
            if (svc.delayMs > 0) Thread.sleep(svc.delayMs)
            if (svc.name == "surfaceflinger") startTouchWizBootMedia()
            if (svc.name == "installd") watchUserZeroLink()
        }
        if (!glDone) glUp()
        startTouchWizBootMedia() // no-op if already started above (e.g. a plan without surfaceflinger)
        log("system started: ${alive().joinToString()}")
        magiskService()
        watchLegacyBoot()
        if (SetupWizardOption.runHelper(settings.skipSetupWizard,
                File(paths.root, "data/system/aemu-setup-skip.properties").isFile)) {
            val setupRunner = guestRunner
            Thread({
                if (!stopping) runCatching {
                    val (code, output) = setupRunner.run(listOf(appProcess,
                        "-Djava.class.path=/system/framework/aemu-setup.jar", "/system/bin",
                        "app.aemu.setup.SetupCtl", if (settings.skipSetupWizard) "skip" else "restore"), 180_000,
                        mapOf("DHD_UID" to "1000", "DHD_GID" to "1000"))
                    log("setup option: exit=$code ${output.trim()}")
                    // Wear OS 1.x: Clockwork Home throws "Bluetooth mode should not be unknown" on userdebug builds when the
                    // settings provider's bluetooth_mode is still 0 and setup_skipped is not set. The skip above never touches that
                    // provider, so seed non-alt mode (1; 2 = alt/iOS) once the system can serve it. Clockwork images only.
                    if (settings.skipSetupWizard) {
                        val seeded = guestShell(
                            "if [ -f /system/priv-app/ClockworkSettings/ClockworkSettings.apk ]; then " +
                                "content update --uri content://com.google.android.wearable.settings/bluetooth_mode --bind bluetooth_mode:i:1 2>&1; " +
                                "content query --uri content://com.google.android.wearable.settings/bluetooth_mode 2>&1; " +
                                "else echo not-a-clockwork-image; fi", 180_000)
                        log("wear: bluetooth_mode seed (non-alt=1): $seeded")
                    }
                }.onFailure { log("setup option failed: ${it.message}") }
            }, "setup-option").start()
        }
        if (GoogleAppsOption.runHelper(img.api, settings.disableGoogleApps,
                File(paths.root, "data/system/aemu-google-disabled.properties").isFile, recoveryMode, lowPowerBoot)) {
            val googleRunner = guestRunner
            Thread({
                if (!stopping) runCatching {
                    val (code, output) = googleRunner.run(listOf(appProcess,
                        "-Djava.class.path=/system/framework/aemu-setup.jar", "/system/bin", "app.aemu.setup.GoogleCtl",
                        if (settings.disableGoogleApps) "disable" else "restore"), 180_000,
                        mapOf("DHD_UID" to "1000", "DHD_GID" to "1000"))
                    log("Google-app option: exit=$code ${output.trim()}")
                }.onFailure { log("Google-app option failed: ${it.message}") }
            }, "google-app-option").start()
        }
        watchdog()
    }

    /**
     * The guest's installd (4.2+) rewrites /data/user/0 as the absolute link "/data/data/" on every start. qemu resolves an
     * absolute link target on the HOST (the phone's own /data/data), so every app path /data/user/0/<pkg> lands in a
     * directory the guest cannot enter: "Unable to create cache directory", contacts2.db / gservices.db EACCES, and the
     * acore, gapps and dialer crash loops. The relative link "../data" resolves inside the guest tree, so put it back
     * whenever installd (also after its restarts) replaces it.
     */
    @Volatile private var user0Watcher: Thread? = null
    private fun watchUserZeroLink() {
        if (img.api < 14 || user0Watcher?.isAlive == true) return
        user0Watcher = Thread({
            val link = File(paths.root, "data/user/0").absolutePath
            while (!stopping) {
                runCatching {
                    val cur = android.system.Os.readlink(link)
                    if (cur != "../data") {
                        android.system.Os.remove(link)
                        android.system.Os.symlink("../data", link)
                        log("data/user/0: link was \"$cur\", restored ../data")
                    }
                }
                try { Thread.sleep(200) } catch (_: InterruptedException) { return@Thread }
            }
        }, "user0-link").apply { isDaemon = true; start() }
    }

    @Volatile private var runnerRef: GuestRunner? = null
    val guestRunner: GuestRunner get() = runnerRef ?: runner

    /** true when the primary zygote of this tree is a 64-bit program (the runtime that loads the boot image is then arm64) */
    private fun primaryZygoteIs64(): Boolean {
        val argv0 = img.services.firstOrNull { it.name == "zygote" }?.argv?.firstOrNull()
        return if (argv0 != null) argv0.endsWith("app_process64") else File(paths.root, "system/bin/app_process64").isFile
    }

    /**
     * Added for AEmulator Plus (2026-11-01). Android 14+, setting "Use ART boot image" off (or no image could be made):
     * zygote starts without a boot image. Two properties do it, both read by AndroidRuntime::startVm:
     *  - dalvik.vm.boot-image -> -Ximage:<file that does not exist>, so the firmware's own image (valid or not) is not used;
     *  - dalvik.vm.image-dex2oat-flags -> -Ximage-compiler-option <unknown flag>, so the compile zygote would otherwise run in
     *    memory when it finds no image (the one that dies relocating it) is refused by dex2oat at once, and ART takes the
     *    path it takes whenever that compile fails: imageless running ("Attempting to fall back to imageless running").
     * Classes are then loaded from the dex files, which makes start-up slower; the system watchdog setting helps a slow boot.
     */
    private fun runWithoutBootImage(put: (String, String) -> Unit) {
        put("dalvik.vm.boot-image", "/system/framework/aemu-no-boot-image.art")
        put("dalvik.vm.image-dex2oat-flags", "--aemu-no-boot-image")
        log("art: boot image off: the guest runs without one (setting \"Use ART boot image\")")
    }

    /**
     * The libart patch route for a 14+ firmware whose boot image has no read barrier (what CcBootImage replaces):
     * libart accepts the image, the runtime stays interpreter-only (-Xint, no JIT) and the heap collects less often.
     * [get]/[put] are the property overrides before the property area exists, or the area itself after it.
     */
    private fun applyNoReadBarrierFallback(get: (String) -> String?, put: (String, String) -> Unit) {
        val n = LibArtReadBarrierPatch.install(paths.root)
        if (n > 0) log("art: boot image is built without a read barrier; libart accepts it now ($n library patched)")
        if (!LibArtReadBarrierPatch.isInstalled(paths.root)) {
            log("art: boot image is built without a read barrier and libart has no known check to switch off")
            return
        }
        // "dalvik.vm.execution-mode" is a Dalvik property: ART's zygote turns it into "-Xint:fast", which does not make
        // the runtime interpreter-only (the log of a failed boot still shows -Xusejit:true and the JIT's "Cache flush
        // failed triggering code allocation failure"). The boot image's compiled code and the JIT's code have no read
        // barriers, and under CC they read stale class pointers: system_server dies in Watchdog /
        // PackageManagerService with "X cannot be cast to X", and zygote exits with it. ART's own switches: no JIT and
        // -Xint, which also stops the runtime from entering AOT code.
        put("dalvik.vm.execution-mode", "int:fast")
        put("dalvik.vm.usejit", "false")
        put("dalvik.vm.extra-opts", LibArtReadBarrierPatch.withInterpretOnly(get("dalvik.vm.extra-opts")))
        log("art: no read barrier in the boot image: runtime kept interpreter-only (-Xint, no JIT)")
        // Even interpreter-only, the boot image's own compiled JNI stubs still run without read barriers, so every
        // concurrent-copying GC is a chance for a stale reference to survive the flip; system_server then aborts in the
        // collector ("GC tried to mark invalid reference 0x0", holder klass=0x0) and zygote follows with 137. The stock
        // low-RAM heap (Xms8m, 2m..8m free after a GC) collects every few MB, ~15 times during one boot. Fewer, bigger
        // collections make that rare (it does not remove the cause). Values the user's firmware sets itself are kept
        // only where they are already larger.
        fun mb(v: String?) = v?.trim()?.removeSuffix("m")?.toIntOrNull() ?: 0
        val growth = mb(get("dalvik.vm.heapgrowthlimit")).takeIf { it > 0 } ?: 192
        put("dalvik.vm.heapstartsize", "${maxOf(mb(get("dalvik.vm.heapstartsize")), 32).coerceAtMost(growth)}m")
        put("dalvik.vm.heapminfree", "${maxOf(mb(get("dalvik.vm.heapminfree")), 8)}m")
        put("dalvik.vm.heapmaxfree", "${maxOf(mb(get("dalvik.vm.heapmaxfree")), 32)}m")
        log("art: fewer GCs while the boot image has no read barrier (heapstartsize ${get("dalvik.vm.heapstartsize")}, " +
            "minfree ${get("dalvik.vm.heapminfree")}, maxfree ${get("dalvik.vm.heapmaxfree")})")
    }

    /** the binder guard's decision is tied to the build of the binder daemon this engine runs (see [BinderGuard]) */
    private val binderdId: String by lazy { BinderGuard.binderdId(paths.nativeBin(img.engine.binderd)) }
    private val binderGuardDone = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var binderGuardAtBoot = false
    /** the tree's ro.build.fingerprint names MocorDroid2.3.5, the only firmware the guard (and its restart) is for */
    @Volatile private var binderGuardFirmware = false
    private var binderdLogLen = -1L

    /** once per boot, before any guest program starts: is the guard to be preloaded into this boot? */
    private fun prepareBinderGuard() {
        if (engine == Engine.N64 || img.engine.binderd.isEmpty()) return
        BinderGuard.resetLog(paths.bin)
        binderGuardDone.set(false); binderdLogLen = -1L
        binderGuardFirmware = BinderGuard.firmwareMatches(paths.root)
        // not the firmware it was made for: nothing is preloaded, even if an earlier run of this VM armed it, and the
        // log is not read afterwards (checkBinderGuard), so it can never restart the system
        val on = binderGuardFirmware && BinderGuard.armed(paths.bin, binderdId)
        binderGuardAtBoot = on
        runner.guardArmed = on
        runnerRef?.guardArmed = on
        if (on) {
            val st = BinderGuard.state(paths.bin)
            log("· binder guard on: this firmware's binder daemon (${binderdId}) delivered bare objects before (since ${st?.since ?: "?"}), libaemubinderguard.so contains them")
        }
    }

    /** how far into dev/log/main the track-exhaustion check has read; -1 until the first look (older lines are not news) */
    private var audioLogPos = -1L
    private val audioTrackBudget = AudioTrackGuard.Budget()

    /**
     * Added for AEmulator Plus (2026-11-28): see [AudioTrackGuard]. AudioFlinger ran out of its 32 mixer track names, so no
     * AudioTrack can be created any more and the guest has no sound until the VM is restarted. Restart mediaserver (it
     * hosts AudioFlinger and AudioPolicy on every release up to 6.0) the moment the guest log says so.
     */
    private fun checkAudioTrackExhaustion() {
        if (stopping || state != State.RUNNING || recoveryMode) return
        val f = File(paths.root, "dev/log/main")
        val len = f.length()
        if (audioLogPos < 0 || len < audioLogPos) { audioLogPos = len; return }   // first look, or the log was cleared
        if (len == audioLogPos) return
        val from = maxOf(audioLogPos, len - 256 * 1024)
        val data = java.io.RandomAccessFile(f, "r").use { r ->
            r.seek(from)
            ByteArray((len - from).toInt()).also { r.readFully(it) }
        }
        audioLogPos = len
        if (!audioTrackBudget.verdict(data, SystemClock.elapsedRealtime())) return
        val svc = storedServices().firstOrNull { it.name == "mediaserver" } ?: return
        // take it out of supervision first: its death is meant, and must not be counted as a crash (or, with code 137,
        // left unanswered) by the loop above
        val old = synchronized(procs) { procs.remove("mediaserver") } ?: return
        log("✖ audio: AudioFlinger has no free track names (\"${AudioTrackGuard.NEEDLE}\"): sound is dead until its tracks are freed; " +
            "restarting mediaserver (${audioTrackBudget.restarts}/${AudioTrackGuard.MAX_RESTARTS})")
        runCatching { old.destroyForcibly(); old.waitFor(3, java.util.concurrent.TimeUnit.SECONDS) }
        runCatching { startService(svc) }
    }

    /**
     * Reads the daemon's own log (the daemon is a binary without source, its fault report is the only evidence): a bare-object
     * reply together with a hung transaction in the current run means this VM runs into the fault. The first time that is
     * remembered and the system is started once more with the guard preloaded; if the guard was already on and never fired,
     * it is not what is missing: it is marked ineffective and left off for this daemon build.
     */
    private fun checkBinderGuard() {
        if (engine == Engine.N64 || img.engine.binderd.isEmpty() || binderGuardDone.get()) return
        if (!binderGuardFirmware) return
        val f = paths.log("binderd")
        val len = f.length()
        if (!f.isFile || len == binderdLogLen) return
        binderdLogLen = len
        val run = QemuFallback.lastRun(f.readText(), "binderd")
        if (!BinderGuard.detect(run)) return
        if (!binderGuardDone.compareAndSet(false, true)) return
        val bare = BinderGuard.bareCount(run)
        val since = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val known = BinderGuard.known(paths.bin, binderdId)
        when {
            binderGuardAtBoot -> {
                val ev = BinderGuard.events(paths.bin)
                if (ev == 0) {
                    BinderGuard.markIneffective(paths.bin, binderdId, since, bare)
                    log("✖ binder: hung transaction again with the guard on, and the guard saw no foreign object (the daemon counts $bare bare replies): it is not the cause here, guard switched off for this daemon build")
                } else log("✖ binder: hung transaction although the guard cleared $ev foreign object(s) (daemon: $bare bare replies); see run/${BinderGuard.LOG}")
            }
            known != null -> log("✖ binder: bare-object replies and a hung transaction, but the guard was already ${if (known.ineffective) "found useless" else "tried"} for this daemon build (${binderdId}); not armed again")
            else -> {
                BinderGuard.arm(paths.bin, binderdId, since, bare)
                log("✖ binder: the daemon reports bare-object replies ($bare) and a hung transaction; remembered for this firmware (run/binder.guard), starting the system again with the binder guard")
                onPower?.invoke(true, "")
            }
        }
    }
    /**
     * The HTTP debugger (setting "HTTP debugger"): starts the proxy and the DNS answerer, puts the CA into the guest's trust
     * store and returns the network settings that point the engine at them; null when the setting is off (the CA is taken out
     * of the store again then). Native engine: the runner sends every outgoing TCP connection to the header door and UDP port 53 to
     * the DNS port. qemu engine: qemu's own redirect of ports 80, 443 and 53, with loopback stand-in addresses for names.
     */
    private fun startNetDebug(s: VmSettings): GuestRunner.NetConfig? {
        if (!s.netDebug) {
            runCatching { app.aemu.netdebug.GuestTrust.uninstall(paths.root, netDebug.ca) }
            dns.debugger = null
            return null
        }
        return runCatching {
            val qemu = engine != Engine.N64
            val ports = netDebug.start(qemuNames = qemu, dnsUdp = true)
            val done = app.aemu.netdebug.GuestTrust.install(paths.root, netDebug.ca, ::log)
            log("netdebug: CA installed in " + (done.joinToString().ifEmpty { "no trust store found" }))
            dns.debugger = netDebug
            if (qemu) GuestRunner.NetConfig(http80 = ports.http80, https443 = ports.https443, dns53 = ports.dnsUdp)
            else GuestRunner.NetConfig(netDbg = ports.header, netDns = ports.dnsUdp)
        }.onFailure { log("netdebug: cannot start: $it") }.getOrNull()
    }


    /**
     * Added for AEmulator Plus (2026-11-28): the emulated TUN hub, so that a VPN app running inside the guest can open /dev/net/tun
     * and bring up its tunnel without the phone's VpnService (native/tund, native/guest64/tunemu.h). A per-VM setting (VmSettings.vpn, on by default). While a VPN app's tunnel is up, the guest's TCP, UDP and DNS go through it (stack engine); see docs/emulated-vpn.md.
     */
    private fun startTund(s: VmSettings) {
        paths.tundSock.delete(); paths.tundFlag.delete(); paths.tundPorts.delete()
        if (engine != Engine.N64) return
        // say why when it is off: a VPN app's "Cannot allocate TUN" is all the guest can tell
        if (!s.vpn) { log("· emulated VPN is off (this VM's settings): a VPN app in the guest cannot create its tunnel"); return }
        if (!paths.tunActive) { log("⚠ emulated VPN is off: libtund64.so is not part of this build"); return }
        if (s.netDebug) { log("⚠ emulated VPN is off: it uses the same connection redirect as the HTTP debugger, turn the debugger off"); return }
        val dns = runCatching { paths.tunDns.readText().trim() }.getOrNull()?.takeIf { Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(it) } ?: "1.1.1.1"
        // an IPv6 literal only (the characters are checked first, so nothing is ever looked up by name)
        val dns6 = runCatching { paths.tunDns6.readText().trim() }.getOrNull()
            ?.takeIf { it.contains(':') && Regex("[0-9a-fA-F:.]{2,45}").matches(it) && runCatching { java.net.InetAddress.getByName(it) is java.net.Inet6Address }.getOrDefault(false) }
        val args = mutableListOf(paths.tundBin.absolutePath, "-e", "stack", "--dns", dns)
        if (dns6 != null) { args += "--dns6"; args += dns6 }
        args += listOf("--flag", paths.tundFlag.absolutePath, "--ports", paths.tundPorts.absolutePath, paths.tundSock.absolutePath)
        spawn("tund", args, emptyMap())
        if (!waitFor("tund ready", 5_000) { paths.tundSock.exists() && paths.tundPorts.exists() }) { log("⚠ tund did not start: no emulated VPN in this boot"); return }
        log("· emulated VPN hub started: while a VPN app's tunnel is up, the guest's TCP, UDP and DNS (IPv4 and IPv6, as far as the tunnel has an address) go through it (resolver $dns); ICMP is refused")
    }

    private fun startBinder() {
        prepareBinderGuard()
        val sock = paths.binderSock.absolutePath
        when (engine) {
            Engine.KK -> spawn("binderd", listOf(paths.nativeBin(engine.binderd).absolutePath, "-s", sock), emptyMap())
            Engine.N64 -> {
                val env = LinkedHashMap<String, String>()
                if (File(paths.bin, "binder.verbose").exists()) env["AEMU_BINDER_VERBOSE"] = "1"
                // the version this firmware's libbinder was seen to insist on (see BinderProtocol); none yet: the daemon's own
                BinderProtocol.saved(paths.bin)?.let { env[BinderProtocol.ENV] = it.toString(); log("· binder protocol $it (learned from this firmware)") }
                val bin = paths.nativeBin(kernel.binderd).absolutePath
                spawn("binderd", listOf(bin, sock), env)
                if (kernel.treble) {
                    spawn("hwbinderd", listOf(bin, paths.hwbinderSock.absolutePath), env)
                    spawn("vndbinderd", listOf(bin, paths.vndbinderSock.absolutePath), env)
                    log("· Treble hwbinder and vndbinder daemons started")
                }
            }
            Engine.GB -> if (File(paths.bin, "binderd.kk").exists()) {
                // эксперимент: более новый binderd движка KK
                spawn("binderd", listOf(paths.nativeBin(Engine.KK.binderd).absolutePath, "-s", sock), emptyMap())
            } else {
                Slot.start(ctx, VmSlots.binderSlotClass(slot), listOf("binderd", "-s", sock), emptyMap(), paths.log("binderd"))
                log("· binderd started (:binder service)")
            }
        }
    }

    /** Added for AEmulator Plus (2026-11-19): GL_VENDOR / GL_RENDERER the chip of this boot gives the guest (blank = the phone's own), see [GlIdentity] */
    private var gpuVendor = ""
    private var gpuRenderer = ""

    private fun glUp() {
        if (!settings.gpu) { log("GPU bridge off, software rendering"); return }
        val (w, h) = if (engine == Engine.GB) 480 to 800 else settings.width to settings.height
        paths.glSock.parentFile?.mkdirs()
        paths.glSock.delete()
        when (engine) {
            Engine.N64 -> {
                log("native arm64: graphics are served by the engine's own HALs")
                // ...except for 32-bit programs, which draw through the 4.4 engine's GPU bridge (its frame file is not shown)
                // (Modified for AEmulator Plus, 2026-11-25: not when the 32-bit programs' driver is the open bridge, which GlHost serves; the closed
                // server had nothing to do there)
                if (kernel.gpuBridge32 != null && !kernel.gpuBridge32Open && n64Has32) {
                    spawn("glserverd", listOf(paths.nativeBin(Engine.KK.glserverd).absolutePath,
                        "-s", paths.glSock.absolutePath, "-fb", File(paths.bin, "gl32.fb").absolutePath, "-w", "$w", "-h", "$h"), glServerEnv())
                    waitFor("GL bridge socket", 10_000) { paths.glSock.exists() }
                }
            }
            Engine.GB -> {
                if (openBridge) {
                    // Added for AEmulator Plus (2026-11-25): the host renderer (GlHost) was started in settings preparation; there is no glserverd
                    // slot and no fb0 writer of its own: frames go into the guest's window buffers and its gralloc posts them to fb0
                    log("GPU bridge: open bridge, served by the host renderer (no glserverd)")
                    return
                }
                // (Modified for AEmulator Plus, 2026-11-19: the slot's environment carries the GPU names of the chip, see glServerEnv)
                Slot.start(ctx, VmSlots.glSlotClass(slot),
                    listOf("glserverd", "-s", paths.glSock.absolutePath, "-fb", paths.fb.absolutePath, "-w", "$w", "-h", "$h"),
                    gpuEnv(emptyMap()), paths.log("glserverd"))
                waitFor("GL bridge socket", 10_000) { paths.glSock.exists() }
            }
            Engine.KK -> {
                if (openBridge) {
                    // the host renderer (GlHost) was started in settings preparation; it needs the screen surface before the first frame
                    // (no wait for the screen surface: the setter above hands it to GlHost whenever it arrives, and a boot that held
                    // SurfaceFlinger back for 10 s waiting for it timed out)
                    log("GPU bridge: open bridge (${img.arch.id}), served by the host renderer (no glserverd)")
                    surface?.let { GlHost.surface(it) }
                    return
                }
                if (surface == null) waitFor("screen surface", 10_000) { surface != null }
                val sf = surface
                HostNative.relaxFdsanSafe()
                // 5.0+: hwui's GL stream has crashed the in-app bridge (SIGSEGV in serve_one_raw took the whole app down);
                // the standalone glserverd keeps such a crash inside its own process
                // Mali: the in-app bridge puts an app's ES2 context into the share group of SurfaceFlinger's ES1 context, and the
                // driver then hands the app an ES 1.1 context: every glCreateProgram/glUseProgram fails (glserverd log: "OpenGL ES-CM 1.1"
                // for system_server, driver refused 0x502). Sense 3's Rosie launcher and the lockscreen are ES2 and stay invisible
                // (only the ES1 wallpaper shows). The standalone *_mali server keeps ES2 contexts out of that group, so Mali uses it
                // for old images too.
                val mali = HostInfo.gpu().contains("mali")
                // Added for AEmulator Plus (2026-11-19): the in-app bridge lives in the app's own process, where the GPU names cannot be
                // put in front of the driver's (no preload), so a VM that reports a GPU uses the standalone server, which can.
                val spoofGpu = GlIdentity.active(gpuVendor, gpuRenderer) && paths.nativeBin(GlIdentity.LIB).isFile
                if (img.api < 21 && !mali && !spoofGpu && sf != null && GlBridge.start(sf, paths.glSock.absolutePath, paths.log("glbridge").absolutePath, w, h, false)) {
                    log("★ GPU bridge running in-app: frames render straight to the surface")
                    waitFor("GL bridge socket", 5_000) { paths.glSock.exists() }
                    return
                }
                log(when {
                    img.api >= 21 -> "GPU bridge: standalone glserverd"
                    spoofGpu -> "GPU bridge: standalone glserverd (the VM reports a GPU: the in-app bridge cannot rename it)"
                    mali -> "GPU bridge: standalone glserverd (Mali: the in-app bridge hands ES2 apps an ES 1.1 context)"
                    else -> "in-app GPU bridge failed, falling back to standalone glserverd"
                })
                spawn("glserverd", listOf(paths.nativeBin(engine.glserverdFor(HostInfo.gpu())).absolutePath,
                    "-s", paths.glSock.absolutePath, "-fb", paths.fb.absolutePath,
                    "-notify", paths.frameSock.absolutePath, "-w", "$w", "-h", "$h"), glServerEnv())
                waitFor("GL bridge socket", 10_000) { paths.glSock.exists() }
            }
        }
    }

    /** the 4.4 engine's GL server reads every GL call of a client with its own system calls; native/glbuf reads the
     *  client sockets in large chunks instead (7.1 GLES 2/3 scenes were bound by those reads) */
    private fun glServerEnv(): Map<String, String> {
        val buf = paths.nativeBin("libglbuf.so")
        return gpuEnv(if (buf.isFile) mapOf("LD_PRELOAD" to buf.absolutePath) else emptyMap())
    }

    /**
     * Added for AEmulator Plus (2026-11-19): [base] plus the preload that gives the guest the GPU names of the chip this VM
     * reports (native/glid, see [GlIdentity]); [base] itself when the chip names no GPU or the library is not in this build.
     * Logged once per start, so run/aemu.log shows whether the guest is told the VM's GPU or the phone's.
     */
    private fun gpuEnv(base: Map<String, String>): Map<String, String> {
        if (!GlIdentity.active(gpuVendor, gpuRenderer)) return base
        val env = GlIdentity.env(gpuVendor, gpuRenderer, paths.nativeBin(GlIdentity.LIB), base)
        if (!gpuLogged) {
            gpuLogged = true
            log(if (GlIdentity.applied(env)) "GPU bridge: guest sees $gpuVendor / $gpuRenderer"
                else "GPU bridge: the VM reports $gpuVendor / $gpuRenderer but ${GlIdentity.LIB} is not in this build: the guest sees the phone's GPU")
        }
        return env
    }
    private var gpuLogged = false

    /** guest files this kernel ships (asset names) */
    /**
     * Modified for AEmulator Plus (2026-11-14): a service of the firmware's plan that is a keymaster HAL. /system/bin/wait_for_keymaster
     * (system/etc/init/wait_for_keymaster.rc, which every Android 9+ tree has) carries the word too but is only a program that waits
     * for a keymaster HAL; it made the check above think the firmware had one, so the keystore daemon was started and aborted in every
     * start (\"Check failed: kmDevices[TRUSTED_ENVIRONMENT]\", twelve times) on a system-only x86 image.
     */
    private fun isKeymasterHal(nameOrPath: String): Boolean = nameOrPath.contains("keymaster") && !nameOrPath.contains("wait_for_keymaster")

    private val engineFiles: Set<String> by lazy { listOf("engines/n64-${kernel.tag}", kernel.gsiAssets).flatMap { runCatching { EngineAssets.layerNames(ctx, it) }.getOrNull().orEmpty() }.toSet() }

    /**
     * libmedia's MediaProfiles CHECK()s that the file media.settings.xml names can be opened, and aborts when it cannot:
     * zygote dies in libmedia_jni's preload, mediaserver in its start (MediaProfiles.cpp: CHECK((fp = fopen(xml, "r")))).
     * A vendor image can name a file its vendor partition does not have (a Wear 9 build: /vendor/etc/media_profiles_vendor.xml).
     * The name then becomes a link to the firmware's own profiles; with none at all the property is emptied, and libmedia
     * builds its built-in default.
     */
    private fun ensureMediaProfiles() = runCatching {
        val want = props.get("media.settings.xml")?.trim().orEmpty()
        if (!want.startsWith("/")) return@runCatching
        val f = File(paths.root, want.removePrefix("/"))
        if (f.exists()) return@runCatching        // (a link to nothing is not "exists": below it is replaced)
        val have = listOf("vendor/etc/media_profiles_V1_0.xml", "vendor/etc/media_profiles.xml",
            "system/etc/media_profiles_V1_0.xml", "system/etc/media_profiles.xml").map { File(paths.root, it) }.firstOrNull { it.isFile }
        if (have != null) {
            f.parentFile?.mkdirs()
            runCatching { android.system.Os.remove(f.absolutePath) }
            android.system.Os.symlink(f.parentFile!!.toPath().relativize(have.toPath()).toString(), f.absolutePath)
            log("media: $want was missing, now a link to ${have.relativeTo(paths.root).path}")
        } else {
            props.put("media.settings.xml", "")
            log("media: $want was missing and the firmware has no media_profiles.xml: libmedia's defaults")
        }
    }

    private val n64Has32: Boolean get() = paths.nativeBin(img.arch.n64Lib32.ifEmpty { "libqemu_arm.so" }).canExecute() &&
            File(paths.root, "system/bin/app_process32").isFile

    val glInApp: Boolean get() = engine == Engine.KK && GlBridge.running()

    /** LPW39: writes system/framework/aemu-imgclasses.zip holding a core-library-only copy of framework.jar's preloaded-classes. */
    private fun writeLpw39ImageClasses(): Boolean = runCatching {
        val fw = File(paths.root, "system/framework/framework.jar")
        val out = File(paths.root, "system/framework/aemu-imgclasses.zip")
        val keep = listOf("java.", "javax.", "libcore.", "dalvik.", "sun.", "org.apache.harmony.", "com.android.org.",
            "org.json.", "org.w3c.", "org.xml.", "org.kxml2.", "org.xmlpull.", "org.apache.xml.", "junit.")
        val text = java.util.zip.ZipFile(fw).use { z ->
            val e = z.getEntry("preloaded-classes") ?: return@runCatching false
            z.getInputStream(e).bufferedReader().readText()
        }
        val lines = text.lineSequence().map { it.trim() }.filter { l -> l.isNotEmpty() && !l.startsWith("#") && keep.any { l.startsWith(it) } }.toList()
        if (lines.isEmpty()) return@runCatching false
        java.util.zip.ZipOutputStream(out.outputStream().buffered()).use { zo ->
            zo.putNextEntry(java.util.zip.ZipEntry("preloaded-classes"))
            zo.write((lines.joinToString("\n") + "\n").toByteArray())
            zo.closeEntry()
        }
        log("LPW39: boot image classes limited to the core libraries (${lines.size} of the preloaded classes)")
        true
    }.getOrDefault(false)

    /**
     * Android L preview build LPW39 (Google ADT-1 / molly). It reports API 20 but, unlike 4.4W (also API 20), is ART-only:
     * every L-preview workaround is keyed on this exact ro.build.id so Dalvik-based 4.4 / 4.4W images are untouched.
     */
    private val isLpw39: Boolean by lazy { img.buildId.trim().equals("LPW39", ignoreCase = true) }

    /**
     * Added for AEmulator Plus (2026-11-24): any Android L preview whose ART has no boot image and has to build one on
     * first boot: LPW39 (API 20) and the older AOSP "L" builds that still report API 19 (AAU70, aosp_x86 "IA Emulator";
     * libdvm.so and libart.so side by side, ART chosen by persist.sys.dalvik.vm.lib.1). See [LPreviewArt].
     */
    private val isLPreviewArt: Boolean by lazy {
        (isLpw39 && img.api == 20) || LPreviewArt.appliesTo(img.release, img.api,
            File(paths.root, "system/lib/libart.so").isFile, File(paths.root, "system/bin/dex2oat").isFile || File(paths.root, "system/bin/dex2oat.real").isFile)
    }

    /** app_process, or app_process32 on firmware that has only that. */
    private val appProcess: String get() = AppProcess.path(paths.root)

    /** Helper services that are not in the firmware's init plan; the watchdog restarts them after a signal death. */
    private val stubServices = java.util.concurrent.ConcurrentHashMap<String, GuestService>()

    private fun startStub(svc: GuestService) {
        stubServices[svc.name] = svc
        startService(svc)
    }

    /**
     * The services to start, read from the firmware's init.rc at every boot: the list stored at import was made by the
     * rules of the version that imported it, and fixes to those rules must reach firmware imported earlier. (InitPlan
     * ignores MediaTek's advanced_meta_init.rc, so images imported before that was learned need no re-import.)
     */
    private fun servicePlan(): List<GuestService> =
        // pre-1.0: the runtime of the tree's own init.rc, never the generic planner's zygote (see LegacyFirmware.bootPlan)
        LegacyFirmware.bootPlan(paths.root)?.takeIf { it.isNotEmpty() } ?: genericServicePlan()

    /**
     * Pre-11 firmware (GSI 9/10) ships every init.zygote*.rc in its root and init takes the one ro.zygote names; the parser
     * keeps the LAST definition, so directory order could leave a 32-bit primary zygote (never starts under qemu-arm).
     * Keep only the variant that fits the engine; if that file is absent, leave the list as it was.
     */
    private fun zygoteRcFilter(root: File, props: Map<String, String>, files: List<File>): List<File> {
        if (files.none { it.name.startsWith("init.zygote") }) return files
        val wanted = listOfNotNull(
            props["ro.zygote"],
            if (engine != Engine.N64) null else if (isPure32Tree(root)) "zygote32" else if (n64Has32) "zygote64_32" else "zygote64",
            if (engine == Engine.N64) "zygote64_32" else null,
        ).map { "init.$it.rc" }
        val keep = wanted.firstOrNull { w -> files.any { it.name == w } } ?: return files
        return files.filter { !it.name.startsWith("init.zygote") || it.name == keep }
    }

    private fun genericServicePlan(): List<GuestService> = (runCatching {
        val root = paths.root
        val props = HashMap<String, String>()
        for (n in listOf("default.prop", "system/build.prop")) runCatching {
            File(root, n).forEachLine { l -> val i = l.indexOf('='); if (i > 0 && !l.startsWith("#")) props[l.substring(0, i).trim()] = l.substring(i + 1).trim() }
        }
        val rcFiles = (zygoteRcFilter(root, props, root.listFiles()?.filter { it.isFile && it.name.endsWith(".rc") } ?: emptyList()).sortedBy { if (it.name == "init.rc") 0 else 1 }) +
            InitPlan.hwRcFiles(root, props) +
            // (system_ext: the HIDL allocator's rc, see InitPlan.isHidlAllocator; the plan starts nothing else from there)
            listOf("system/etc/init", "system_ext/etc/init", "system/system_ext/etc/init", "vendor/etc/init").flatMap { d -> File(root, d).listFiles()?.filter { it.name.endsWith(".rc") }?.sortedBy { it.name } ?: emptyList() } +
            // 11+: a module's services are declared inside the module (the software codec service)
            (File(root, "apex").listFiles()?.sortedBy { it.name }?.flatMap { m -> File(m, "etc").listFiles()?.filter { it.isFile && it.name.endsWith(".rc") }?.sortedBy { it.name } ?: emptyList() } ?: emptyList())
        InitPlan.plan(InitPlan.parse(rcFiles, props), img.api, root).takeIf { p -> p.any { it.name == "zygote" } }
    }.getOrNull() ?: img.services.ifEmpty { InitPlan.fallback(img, paths.root) }).map { InitPlan.normalHealthd(it) }


    /** the Pixel's EdgeTPU / Tachyon / Darwinn programs (vendor.google.edgetpu_*, com.google.edgetpu.tachyon-service, android.hardware.neuralnetworks@service-darwinn) */
    private fun edgeTpuIdentity(svc: GuestService): Boolean {
        val prog = svc.argv.firstOrNull()?.substringAfterLast('/')?.lowercase() ?: return false
        return "edgetpu" in prog || "tachyon" in prog || "darwinn" in prog
    }

    private fun startService(svc0: GuestService, propsFile: File? = null) {
        // The second zygote is of the other word size than the first. A firmware that ships all three zygote rc files
        // and does not name one (GSI 10: no ro.zygote) can leave both 64-bit in the plan - then 32-bit apps have no
        // zygote and system_server dies at boot ("Unsupported zygote ABI: armeabi-v7a").
        fun is64(path: String?): Boolean = path != null && runCatching {
            File(paths.root, path.removePrefix("/")).inputStream().use { i -> ByteArray(5).also { i.read(it) }[4].toInt() == 2 }
        }.getOrDefault(false)
        val svc = if (svc0.name == "zygote_secondary" && is64(svc0.argv.firstOrNull()) &&
            is64(zygoteServices().firstOrNull { it.name == "zygote" }?.argv?.firstOrNull()) &&
            File(paths.root, "system/bin/app_process32").isFile)
            svc0.copy(argv = listOf("/system/bin/app_process32") + svc0.argv.drop(1)) else svc0
        if (!File(paths.root, svc.argv.first().removePrefix("/")).isFile) {
            log("· ${svc.name}: ${svc.argv.first()} missing, skipping")
            return
        }
        // Samsung's boot sound reads the headset state first and plays nothing when it cannot (see LegacyLogoPatch.provideEarphoneState)
        if (svc.name in BootMediaServices.SOUND_SERVICES)
            LegacyLogoPatch.provideEarphoneState(paths.root, File(paths.root, svc.argv.first().removePrefix("/")), ::log)
        // a TEE KeyMint (MediaTek/Trustonic/OP-TEE client) aborts at once without a secure world, and a keymint left declared
        // in the manifests makes keystore2 panic: the program is never started, keystore2 runs its software KeyMint
        if (engine == Engine.N64 && kernel.treble && TreeFixer.TEE_KEYMINT_SERVICE
                .matches(svc.argv.first().substringAfterLast('/'))) {
            log("· ${svc.name}: TEE KeyMint, skipped (keystore2 uses its software KeyMint)")
            return
        }
        // The board's own composer (MediaTek composer@3.x, composer3 AIDL, Qualcomm) next to the engine's composer@2.1 service: the
        // engine's HWC 1.2 hwcomposer.default.so is what the screen is drawn through, and the board's service dies on it (SIGSEGV in
        // FunctionDispatcher::initFunctionPointer). Only when the engine's service is in the tree; otherwise the board's stays.
        if (engine == Engine.N64 && kernel.treble && TreeFixer.BOARD_COMPOSER_SERVICE.matches(svc.argv.first().substringAfterLast('/')) &&
            listOf("vendor/bin/hw", "system/vendor/bin/hw").any { File(paths.root, "$it/android.hardware.graphics.composer@2.1-service").isFile }) {
            log("· ${svc.name}: the board's composer, skipped (the engine's composer@2.1 service serves IComposer)")
            return
        }
        // The board's own power HAL (MediaTek mtkpower-service) would replace the engine's IPower/default and then never answer
        // (no binder thread pool): system_server blocks in PowerManagerService for ever. Only when the engine's is in the tree.
        if (engine == Engine.N64 && kernel.treble && TreeFixer.BOARD_POWER_SERVICE.matches(svc.argv.first().substringAfterLast('/')) &&
            listOf("vendor/bin/hw", "system/vendor/bin/hw").any { d ->
                File(paths.root, "$d/android.hardware.power-service.aemu").isFile || File(paths.root, "$d/android.hardware.power@1.0-service").isFile } &&
            svc.argv.first().substringAfterLast('/') != "android.hardware.power-service.aemu" &&
            svc.argv.first().substringAfterLast('/') != "android.hardware.power@1.0-service") {
            log("· ${svc.name}: the board's power HAL, skipped (the engine's power service serves IPower)")
            return
        }
        // The board's AIDL audio services (MediaTek IMtkAudio, audio_input_service) cannot register here (VINTF declaration error, -3)
        // and abort; the engine's HIDL audio service is the audio HAL. Only when that one is in the tree.
        if (engine == Engine.N64 && kernel.treble && TreeFixer.BOARD_AIDL_AUDIO_SERVICE.matches(svc.argv.first().substringAfterLast('/')) &&
            listOf("vendor/bin/hw", "system/vendor/bin/hw").any { File(paths.root, "$it/android.hardware.audio.service").isFile }) {
            log("· ${svc.name}: the board's AIDL audio service, skipped (the engine's audio HAL serves audio)")
            return
        }
        // GNSS HAL (android.hardware.gnss-aidl-service-qti, gnss_service): the guest has no GNSS hardware and the service
        // dies at once on its vendor libraries; its manifest entry is dropped too (TreeFixer.dropGnssHal)
        // (Modified 2026-12-08: not the emulated receiver's own service, android.hardware.gnss*-service.aemu, TreeFixer.installGnssService)
        if (engine == Engine.N64 && svc.argv.first().substringAfterLast('/').let { it.startsWith("android.hardware.gnss") && !it.endsWith(".aemu") }) {
            log("· ${svc.name}: GNSS HAL, skipped")
            return
        }
        // Context Hub HAL (android.hardware.contexthub-service.qmi, vendor.contexthub-default): needs the sensor hub / QMI hardware;
        // its manifest entry is dropped too (TreeFixer.dropGnssHal), otherwise system_server's main thread waits for it until the
        // Watchdog kills it (zygote exit 137)
        if (engine == Engine.N64 && svc.argv.first().substringAfterLast('/').startsWith("android.hardware.contexthub")) {
            log("· ${svc.name}: Context Hub HAL, skipped")
            return
        }
        if (engine == Engine.N64 && ((svc.name == "zygote_secondary" && !n64Has32) || svc.argv.first().substringAfterLast('/') in N64_SKIP)) return
        if (engine == Engine.N64 && !paths.nativeBin(img.arch.n64Lib32.ifEmpty { "libqemu_arm.so" }).canExecute() && !runsNatively(File(paths.root, svc.argv.first().removePrefix("/")))) {
            log("· ${svc.name}: 32-bit program, skipped by the native arm64 engine")
            return
        }
        val extra = LinkedHashMap<String, String>()
        for ((sock, mode) in svc.sockets) extra["DHD_SOCK_$sock"] = "${paths.socket(sock).absolutePath},${if (engine == Engine.N64) mode else mode.substringBefore(',')}"
        if (svc.uid != 0) { extra["DHD_UID"] = svc.uid.toString(); extra["DHD_GID"] = svc.gid.toString() }
        var props = propsFile
        // звук: с ro.kernel.qemu=1 mediaserver берёт эмуляторный вывод в /dev/eac
        // (the only process that sees 1: everything else, system_server and the apps included, reads 0)
        if (svc.name == "mediaserver") props = this.props.privateCopy("media", mapOf("ro.kernel.qemu" to "1"))
        // Added for AEmulator Plus (2026-12-06): the Pixel's EdgeTPU / Tachyon / Darwinn services read the chip from ro.soc.model,
        // ro.board.platform and ro.hardware.chipname, and abort on anything but a Tensor ("Unknown platform ID on Android: 9" with the
        // host's Snapdragon: the NPU manager then lost IScheduling and system_server ended with zygote, exit 137). Giving the whole VM the
        // Tensor G3 identity instead switches on Pixel-only services that have no hardware here (com.android.pixeldisplayservice crashed
        // 569 times in one boot, SystemUI slowed to a crawl), so only these services get it, in a private copy of the property area
        // (the same way as mediaserver above).
        // (Android 16+ only: the Tachyon / NPU manager stack that needs it is not in older firmware)
        if (engine == Engine.N64 && img.api >= 36 && edgeTpuIdentity(svc)) {
            SocProfiles.preset("tensor_g3")?.let { g3 ->
                val id = LinkedHashMap<String, String>()
                id["ro.board.platform"] = g3.platform; id["ro.soc.manufacturer"] = g3.manufacturer; id["ro.soc.model"] = g3.model
                g3.extraProps["ro.boot.hardware.platform"]?.let { id["ro.boot.hardware.platform"] = it }
                this.props.privateCopy("edgetpu-" + svc.name, id)?.let { props = it; log("· ${svc.name}: reports ${g3.label} (private properties)") }
            }
        }
        // (-Xint:fast is an option of app_process' VM; the pre-1.0 runtime takes no options, with or without the legacy layout:
        // "Unrecognized option '-Xint:fast'", JNI_CreateJavaVM failed, zygote exits with code 0)
        val argv = if (svc.name == "zygote" && !legacyFw && img.api >= 2 && !settings.jit && img.runtime == "dalvik")
            svc.argv.take(1) + "-Xint:fast" + svc.argv.drop(1) else svc.argv
        if (svc.name == "zygote") log("zygote argv: " + argv.joinToString(" "))
        // отладка: файл run/strace.<служба> включает трассировку системных вызовов qemu
        // tracing slows a service down and fills its log: only for the services named in the VM settings
        // ("mediaserver,zygote"), or by the debugging file run/strace.<service>
        if (svc.name in VmSettings.straceNames(settings.straceServices) || File(paths.bin, "strace.${svc.name}").exists())
            extra["QEMU_STRACE"] = "1"
        // Added for AEmulator Plus (2026-11-05). x86 / x86-64 firmware: QEMU_STRACE slows the translator so much that the
        // firmware does not boot, so a guest that dies with "qemu: uncaught target signal 11" leaves no account of why.
        // QEMU's own log of what it does not implement (unsupported syscalls, ioctls, prctls) and of guest errors costs
        // nothing; it goes to stderr, i.e. into run/<service>.log like the strace output.
        if (engine == Engine.N64 && img.arch.foreign) extra["QEMU_LOG"] = "unimp,guest_errors"
        // Added for AEmulator Plus (2026-12-08). Bluetooth is an optional VM setting and the guest has no D-Bus daemon ("dbus" is
        // never started, see InitPlan). With ro.kernel.qemu now 0 for system_server, the 1.x/2.x framework starts its own Bluetooth
        // service; it cannot reach /dev/socket/dbus, hands libdbus a NULL connection, and libdbus' failed-check handler calls
        // abort() ("assertion connection != NULL failed ... dbus-connection.c", then "libc-abort: abort() called" in system_server,
        // zygote exit 137). DBUS_FATAL_WARNINGS=0 turns that abort into a warning: the service fails to initialise and Bluetooth
        // simply stays off, as it should unless the user enabled it. Zygote's environment is what system_server inherits.
        if (svc.name == "zygote" && engine != Engine.N64) extra["DHD_ENV_DBUS_FATAL_WARNINGS"] = "0"
        if (engine == Engine.N64 && props != null) extra["AEMU64_PROPS_FILE"] = props.absolutePath
        // (8.0, for as long as its keymaster HAL does not register: the linker's own account of every library the
        // service loads, errors included, goes to the guest log in the diagnostics)
        if (engine == Engine.N64 && kernel.tag == "26" && svc.name == "keymaster-3-0") extra["LD_DEBUG"] = "2"
        // the engine's own 64-bit HAL service over a vendor's firmware: its libraries are the engine's copy of its VNDK
        if (engine == Engine.N64) kernel.ownVndkDir?.let { dir ->
            val name = svc.argv.first().removePrefix("/").replace('/', '#')
            if (name.startsWith("vendor#bin#") && name !in kernel.firmwareOwn && File(paths.root, dir).isDirectory &&
                name in engineFiles && runsNatively(File(paths.root, svc.argv.first().removePrefix("/")))) extra["AEMU64_LIBPATH"] = "/$dir"
        }
        if (engine == Engine.N64) kernel.ownLibDirs[svc.argv.first().removePrefix("/").replace('/', '#')]?.let { dir ->
            // (several directories: "a:b", searched in that order)
            val dirs = dir.split(':').filter { File(paths.root, it).isDirectory }
            if (dirs.isNotEmpty()) extra["AEMU64_LIBPATH"] = dirs.joinToString(":") { "/$it" }
            // Added for AEmulator Plus (2026-10-31). The audio@7.0 impl links to libhidlbase functions the 15+ firmware no longer
            // exports (details::check, logError, errorWriteLog): the engine's dependency-free stand-in (native/audiohal/hidlcompat.c)
            // is preloaded into this one service so that the impl's dlopen finds them
            dirs.map { "$it/libaemu_hidlcompat.so" }.firstOrNull { File(paths.root, it).isFile }?.let { extra["LD_PRELOAD"] = "/$it" }
        }
        spawn(svc.name, guestRunner.cmdline(argv, props), guestRunner.env(extra, svc.argv.first()))
    }

    /** a 64-bit ELF or a script */
    private fun runsNatively(f: File): Boolean = runCatching {
        f.inputStream().use { i ->
            val b = ByteArray(20)
            val n = i.read(b)
            // a 64-bit x86 program of an x86-64 firmware goes to qemu-x86_64 (Added for AEmulator Plus, 2026-11-04): it runs where that translator is
            val x64 = n == 20 && b[0] == 0x7f.toByte() && b[4] == 2.toByte() && (b[18].toInt() and 0xff) == GuestArch.EM_X86_64
            if (x64) img.arch.n64Lib64?.let { paths.nativeBin(it).canExecute() } == true
            else n >= 5 && ((b[0] == 0x7f.toByte() && b[4] == 2.toByte()) || b[0] == 0x23.toByte())
        }
    }.getOrDefault(false)

    private fun spawn(name: String, cmd: List<String>, env: Map<String, String>): Process {
        val log = paths.log(name)
        // A real init starts services with cwd "/", and some firmware daemons open relative paths (MediaTek netd does
        // fopen("proc/cpuinfo")). qemu only remaps absolute guest paths, so netd must start inside the guest root,
        // otherwise the open fails, netd calls feof(NULL) and dies, and system_server then fails to start.
        // Added for AEmulator Plus (2026-11-17). Samsung's boot sound (libsamsungpowersound) hands MediaPlayer a path without a leading
        // slash ("system/media/audio/ui/PowerOn.ogg"), and mediaserver opens it relative to ITS cwd: from the bin directory that is
        // ENOENT (the strace of mediaserver shows it), setDataSource fails, "playback complete" never arrives and powersnd loops
        // for ever without a sound. powersnd and the media servers start in the guest root, as init runs them.
        val cwd = if (name == "netd" || name in BootMediaServices.SOUND_SERVICES || name == "mediaserver" || name == "audioserver") paths.root else paths.bin
        val pb = ProcessBuilder(cmd).directory(cwd).redirectErrorStream(true)
        pb.environment().clear()
        pb.environment().putAll(if (env.isEmpty()) mapOf("PATH" to "/system/bin") else env)
        // 7.0+ zygote refuses to fork with pipes among its descriptors (it only reopens files and devices):
        // its stdio go straight to the log file and /dev/null, which the guest shim shows as /dev/null
        val direct = name == "zygote" && img.api >= 24
        if (direct) {
            runCatching { log.appendText("\n=== $name ${stamp()} ===\n") }
            pb.redirectInput(File("/dev/null")).redirectOutput(ProcessBuilder.Redirect.appendTo(log))
        }
        // debugging: an empty file AEmulator/trace-native on the phone's shared storage makes the native runner trace
        // zygote (and system_server, which inherits it) into dev/.aemu-trace.log of the guest root. The runner reads the
        // marker only when a process starts, so it is there for this one start and removed at once: the other services stay untraced.
        // Modified for AEmulator Plus (2026-11-11): hyos_spawner is traced the same way, but with EVERY syscall (marker
        // dev/.aemu-trace-all), because its failure ("failed to own inherited FDs", ENOENT) comes from a call the runner
        // does not handle itself; its lines are appended to the same log (each one names its program).
        // Modified for AEmulator Plus (2026-11-29): the VM setting "Trace system calls of services" works for the native runner too (it only
        // set QEMU_STRACE, which the native runner does not read): a service named there is traced the same way, "name:all" with every
        // syscall (marker dev/.aemu-trace-all) instead of only the calls the runner intercepts (dev/.aemu-trace). The AEmulator/trace-native
        // file keeps working for zygote and hyos_spawner. Whatever a traced service forks is traced with it (zygote: every app).
        val traceSpawner = name == "hyos_spawner"
        val nativeArm = engine == Engine.N64 && !img.arch.foreign
        val traceFile = (name == "zygote" || traceSpawner) && engine == Engine.N64 &&
            runCatching { File(android.os.Environment.getExternalStorageDirectory(), "AEmulator/trace-native").exists() }.getOrDefault(false)
        val traceNamed = nativeArm && name in VmSettings.straceNames(settings.straceServices)
        val traceZygote = traceFile || traceNamed
        val traceAll = (traceFile && traceSpawner) || (traceNamed && name in VmSettings.straceAllNames(settings.straceServices))
        val traceMarker = File(paths.root, if (traceAll) "dev/.aemu-trace-all" else "dev/.aemu-trace")
        if (traceZygote) runCatching {
            if (!traceSpawner && !traceLogReset) { traceLogReset = true; File(paths.root, "dev/.aemu-trace.log").delete() }
            traceMarker.createNewFile()
        }
        val p = pb.start()
        if (traceZygote) { runCatching { Thread.sleep(1500) }; runCatching { traceMarker.delete() }; log("native syscall trace of $name on${if (traceAll) " (every syscall)" else ""}: dev/.aemu-trace.log") }
        synchronized(procs) { procs[name] = p }
        pidOf(p)?.let { pgids.add(it) }
        log("· $name started")
        if (name == "zygote") { watchSocketDeletes(); if (img.api >= 37) zygoteCompat.start(::log); if (img.api >= 29) tombstonedTrace.start(::log) }
        // init publishes every service's state; the framework waits on it (SystemService.waitForState: the WebView
        // zygote, the boot animation)
        props.put("init.svc.$name", "running")
        Thread({
            if (!direct) runCatching {
                OutputStreamWriter(FileOutputStream(log, true)).use { w ->
                    w.write("\n=== $name ${stamp()} ===\n")
                    p.inputStream.bufferedReader().forEachLine { w.write(it); w.write("\n"); w.flush() }
                }
            }
            val code = runCatching { p.waitFor() }.getOrDefault(-1)
            if (!stopping) log("· $name exited, code $code")
            if (!stopping && code != 0) learnBinderProtocol(name, log)
            if (!stopping && code != 0 && !QemuFallback.enabled(paths) &&
                runCatching { QemuFallback.isLinkFailure(QemuFallback.lastRun(log.readText(), name)) }.getOrDefault(false))
                fallbackToPatchedQemu(name)
            if (!stopping && name == "surfaceflinger" && HwcFallback.isCrashExit(code)) fallbackWithoutHwc()
            // a restarted service is already running again under this name
            synchronized(procs) { if (procs[name].let { it == null || it === p }) props.put("init.svc.$name", "stopped") }
        }, "log-$name").apply { isDaemon = true; start() }
        return p
    }

    @Volatile private var socketDirObserver: android.os.FileObserver? = null

    /**
     * Logs every zygote socket file that leaves the guest's dev/socket while the system runs. The sockets are bound by
     * the guest runner when the service starts; if one is unlinked later, system_server's connect fails with ENOENT
     * (boot_completed, new apps) and the system is killed. The log line carries the time, to be matched with the guest log.
     */
    private fun watchSocketDeletes() {
        runCatching {
            socketDirObserver?.stopWatching()
            val dir = File(paths.root, "dev/socket")
            if (!dir.isDirectory) return
            val mask = android.os.FileObserver.DELETE or android.os.FileObserver.MOVED_FROM
            @Suppress("DEPRECATION")
            val o = object : android.os.FileObserver(dir.path, mask) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == null || stopping) return
                    // (the guest runner unlinks a stale file just before it binds the socket at service start: that one is normal)
                    if (path.startsWith("zygote") || path.startsWith("usap_pool"))
                        log("dev/socket: removed $path")
                }
            }
            o.startWatching()
            socketDirObserver = o
        }
    }

    /** run/binder.proto already said 8 when this boot began: a refusal now is not news, and restarting again would loop */
    @Volatile private var x86Proto8AtBoot = false

    private val binderProtocolRetried = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * A program that died on "binder driver version (8) differs from user space version (7)" tells which protocol the
     * firmware wants. Remember it and start the system again once, with the binder daemons answering that version.
     */
    private fun learnBinderProtocol(name: String, log: File) {
        // x86 guest on the universal engine: the translator already wrote run/binder.proto itself when the guest refused
        // protocol 7, but the programs that refused are gone. Start the system again once so they get 8 from the first call.
        if (engine != Engine.N64 && img.arch == GuestArch.X86) {
            if (!x86Proto8AtBoot && BinderProtocol.x86Learned8(paths.bin) && binderProtocolRetried.compareAndSet(false, true)) {
                log("✖ $name: the x86 guest refused binder protocol 7; the translator remembered 8 (run/binder.proto), starting the system again")
                onPower?.invoke(true, "")
            }
            return
        }
        if (engine != Engine.N64) {
            // the universal engine's binder daemon speaks protocol 7; a 32-bit firmware built for the 64-bit binder structs
            // (protocol 8) cannot start on it. The native engine with qemu-arm can: remember it and start again on that.
            val (driver, wanted) = runCatching { BinderProtocol.parseMismatch(QemuFallback.lastRun(log.readText(), name)) }.getOrNull() ?: return
            if (wanted != 8 || !img.abi.startsWith("armeabi") || !img.settings.translate32 || !paths.nativeBin("libqemu_arm.so").canExecute()) return
            if (!binderProtocolRetried.compareAndSet(false, true)) return
            BinderProtocol.save(paths.bin, wanted)
            log("✖ $name: binder driver speaks protocol $driver, the firmware wants $wanted; remembered, starting the system again on the native engine (qemu-arm)")
            onPower?.invoke(true, "")
            return
        }
        val (driver, wanted) = runCatching { BinderProtocol.parseMismatch(QemuFallback.lastRun(log.readText(), name)) }.getOrNull() ?: return
        if (BinderProtocol.saved(paths.bin) == wanted) {
            log("✖ $name still wants binder protocol $wanted although ${BinderProtocol.ENV}=$wanted was set: the guest runner of this Android version (libaemu64_${kernel.tag}) does not honour ${BinderProtocol.GUEST_ENV} (only the 8.x kernels 26/27 translate protocol 7)")
            return
        }
        if (!binderProtocolRetried.compareAndSet(false, true)) return
        BinderProtocol.save(paths.bin, wanted)
        log("✖ $name: binder driver speaks protocol $driver, the firmware wants $wanted; remembered, starting the system again with protocol $wanted")
        onPower?.invoke(true, "")
    }

    private val hwcFallbackStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * surfaceflinger crashed before the system had booted while the engine's stand-in hwcomposer (TreeFixer.framebufferComposer)
     * was in the tree: remember that this image does not take it, take it out and start the system again, once.
     */
    private fun fallbackWithoutHwc() {
        if (bootDoneAt != 0L || everBooted || !HwcFallback.installed(paths.root)) return
        if (!hwcFallbackStarted.compareAndSet(false, true)) return
        if (!HwcFallback.disable(paths)) { log("surfaceflinger: cannot remember the composer choice"); return }
        log("✖ surfaceflinger crashed with the stand-in hwcomposer; it is left out of this image from now on, starting the system again")
        HwcFallback.remove(paths.root)
        onPower?.invoke(true, "")
    }

    private val qemuFallbackStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    private val swGlFallbackStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The last zygote run ended in a SIGSEGV with libGLES_android.so (the software GL) on the stack. */
    private fun softwareGlCrashed(): Boolean = runCatching {
        val last = paths.log("zygote").readText().substringAfterLast("=== zygote")
        (last.contains("SIGSEGV") || last.contains("Segmentation fault")) && last.contains("libGLES_android.so")
    }.getOrDefault(false)

    /** A 2.x guest linker could not map its first library (stock qemu holds 0x40000000): reboot in play mode (GUEST_MMAP_BASE, same translator). */
    private fun fallbackToPatchedQemu(service: String) {
        if (!qemuFallbackStarted.compareAndSet(false, true)) return
        if (!QemuFallback.enable(paths)) { log("$service: cannot remember the translator choice"); return }
        log("$service: guest linker reported \"${QemuFallback.ERROR}\", restarting with the guest mmap base at ${QemuFallback.MMAP_BASE}")
        onPower?.invoke(true, "")
    }

    private fun alive(): List<String> = synchronized(procs) { procs.filterValues { it.isAlive }.keys.toList() }

    /** run/logo-format (a single digit 0..2) pins the boot logo's pixel format for testing; null = not pinned. */
    private val logoFormatPinned: Int? get() = runCatching { File(paths.bin, "logo-format").readText().trim().toInt() }.getOrNull()?.takeIf { it in 0..2 }

    /**
     * Pixel format the boot logo uses in fb0 (0 = RGB565, 1 = RGBA_8888, 2 = BGRA_8888). libQmageDecoder always writes 32-bit BGRA,
     * and playlogos1 sizes its buffers from the bits_per_pixel it reads: told 16 (what every other process needs) it allocated half
     * of what the decoder wrote, copied half of each frame into fb0 (the noise in the top half) and aborted in libc. The translator
     * (qemu-x86 guest_fb.c) therefore answers playlogos1 alone with 32 bpp BGRA, so what it paints is BGRA_8888: 2. run/logo-format
     * still pins another value for testing.
     */
    val logoFormat: Int get() = logoFormatPinned ?: 2

    /** The format is known (see [logoFormat]), so the screen no longer has to guess it from what the logo writes (GuestScreen.logoAuto). */
    val logoFormatAuto: Boolean get() = false

    /** True while Samsung's playlogos1 paints the boot animation into fb0 (the UI then shows fb0 instead of the GL surface). */
    fun legacyLogoRunning(): Boolean = bootDoneAt == 0L && synchronized(procs) { procs[BootMediaServices.LEGACY_LOGO]?.isAlive == true }

    /** The healthd/batteryproperties guard is limited to Samsung firmware on Android 5.0+ (API 21); other devices are left alone. */
    private val isSamsungImage: Boolean by lazy {
        img.brand.equals("samsung", ignoreCase = true) || img.skin.contains("touchwiz", ignoreCase = true)
    }
    private val needsBatteryPropertiesGuard: Boolean by lazy { img.api >= 21 && isSamsungImage }

    /**
     * 4.4+: BatteryService.onStart looks up "batteryproperties" (published by healthd) and dies with a
     * NullPointerException when it is missing; that kills system_server and zygote exits with 137. Check the
     * registration before zygote starts and give healthd another start if it is absent, so the boot does not
     * fail on a healthd that came up without registering. Never blocks the boot when the guest cannot be queried.
     */
    private fun ensureBatteryProperties(plan: List<GuestService>) {
        // only the healthd that the device's own plan started; nothing is started or invented here
        val hd = plan.firstOrNull { it.name == "healthd" }?.let { InitPlan.normalHealthd(it) } ?: return
        val running = synchronized(procs) { procs["healthd"] }?.takeIf { it.isAlive } ?: return
        log("healthd: command ${hd.argv.joinToString(" ")}, pid ${pidOf(running) ?: "?"}")
        for (attempt in 1..3) {
            if (stopping) return
            val until = SystemClock.uptimeMillis() + 6_000
            var verdict: Boolean? = null
            var lastCheck = ""
            do {
                val out = runCatching {
                    guestRunner.run(listOf("/system/bin/service", "check", "batteryproperties"), 10_000).second
                }.getOrDefault("")
                lastCheck = out.lines().map { it.trim() }.lastOrNull { it.isNotEmpty() && !it.startsWith("WARNING: linker") } ?: "(no output)"
                verdict = when {
                    out.contains("not found", true) -> false
                    out.contains("found", true) -> true
                    else -> null
                }
                if (verdict != false) break
                Thread.sleep(500)
            } while (SystemClock.uptimeMillis() < until && !stopping)
            log("healthd: service check batteryproperties -> \"${lastCheck.take(160)}\" ($attempt/3)")
            if (verdict == true) {
                if (attempt > 1) log("healthd: batteryproperties registered after restart ($attempt/3)")
                File(paths.bin, "strace.healthd").delete()
                return
            }
            if (verdict == null) { log("healthd: batteryproperties cannot be queried (no guest 'service' tool), continuing"); return }
            val alive = synchronized(procs) { procs["healthd"]?.isAlive == true }
            log("⚠ healthd (running=$alive) has not registered batteryproperties ($attempt/3)")
            if (attempt == 3) break
            // the next start is traced into the healthd log (qemu strace), to see where it stops
            runCatching { File(paths.bin, "strace.healthd").createNewFile() }
            synchronized(procs) { procs.remove("healthd") }?.let { runCatching { it.destroyForcibly() } }
            Thread.sleep(300)
            runCatching { startService(hd) }
        }
        File(paths.bin, "strace.healthd").delete()
        log("✖ batteryproperties is still missing, system_server will fail in BatteryService; healthd command: ${hd.argv.joinToString(" ")}")
    }

    /**
     * Added for AEmulator Plus (2026-11-17). Returns once netd answers a command; a netd that stays silent is killed and
     * started again (its socket is re-bound by dhdrun), up to [attempts] times. After the last attempt the boot goes on as
     * it always did, so a netd that cannot be fixed costs the wait and nothing more.
     */
    private fun ensureNetdServing(svc: GuestService, attempts: Int = 3, perAttemptMs: Long = 15_000) {
        val sock = paths.socket("netd")
        val t0 = SystemClock.uptimeMillis()
        for (n in 1..attempts) {
            if (stopping) return
            if (NetdProbe.waitServing(sock, perAttemptMs, stopped = { stopping })) {
                log("netd answers (attempt $n, ${SystemClock.uptimeMillis() - t0} ms after its start)")
                return
            }
            if (stopping) return
            if (n == attempts) break
            log("⚠ netd did not answer within ${perAttemptMs / 1000} s (attempt $n of $attempts): starting it again")
            // (killed by us: exit 137 is not restarted by the watcher, so the one start below is the only one)
            synchronized(procs) { procs.remove("netd") }?.let { runCatching { it.destroyForcibly().waitFor() } }
            startService(svc)
            waitFor("socket netd", 20_000) { paths.socket("netd").exists() }
        }
        log("⚠ netd never answered ${SystemClock.uptimeMillis() - t0} ms after its start; booting on (ConnectivityService may fail)")
    }

    /** the firmware's netd asks the RunningAppTable service (librat) at start: it is served by system_server, so it cannot be waited for before zygote */
    private fun netdNeedsSystemServer(): Boolean = runCatching {
        val f = File(paths.root, "system/bin/netd")
        f.isFile && String(f.readBytes(), Charsets.ISO_8859_1).contains("IRunningAppTable")
    }.getOrDefault(false)

    private fun waitFor(what: String, ms: Long, cond: () -> Boolean): Boolean {
        val until = SystemClock.uptimeMillis() + ms
        while (SystemClock.uptimeMillis() < until && !stopping) {
            if (cond()) return true
            Thread.sleep(100)
        }
        val ok = cond()
        if (!ok) log("⚠ timed out waiting for: $what")
        return ok
    }

    // ------------------------------------------------------------------ присмотр

    /** Guest asked to reboot / power off ("reboot", "reboot,recovery", "shutdown"); the UI restarts or stops the VM. */
    @Volatile var onPower: ((reboot: Boolean, reason: String) -> Unit)? = null
    @Volatile private var powerHandled = false

    private fun powerRequest(v: String) {
        if (powerHandled || v.isEmpty()) return
        powerHandled = true
        val reboot = v.startsWith("reboot")
        val reason = v.substringAfter(',', "")
        log("guest requested ${if (reboot) "reboot" else "power off"}${if (reason.isNotEmpty()) " ($reason)" else ""}")
        if (recoveryEarlyExit()) {
            // nobody could have chosen that from a menu this fast: the recovery gave up on its own
            recoveryEnded("recovery asked to ${if (reboot) "reboot" else "power off"} ${(System.currentTimeMillis() - bootAt) / 1000.0} s after it started",
                "it asked to ${if (reboot) "reboot" else "power off"} right away")
            return
        }
        if (reason == "recovery" && !RecoveryImage.installed(paths)) log("no recovery installed, booting the system again")
        onPower?.invoke(reboot, reason)
    }

    /**
     * The jars that the tree's class path fragments (system/etc/classpaths, apex/<name>/etc/classpaths) declare with
     * min_sdk_version "Baklava". Those are the ones derive_classpath leaves out on a tree whose properties are not
     * Baklava. The fragments are protobuf: a message of jars, each jar a message holding its strings (path, min sdk).
     */
    private val UNUSED_FIELD_TAG = (15 shl 3) or 2

    private fun classpathFragments(): List<File> =
        (listOf(File(paths.root, "system/etc/classpaths")) +
            File(paths.root, "apex").listFiles().orEmpty().map { File(it, "etc/classpaths") })
            .flatMap { d -> d.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".pb") } }

    private fun baklavaClasspathJars(): List<String> {
        val out = LinkedHashSet<String>()
        for (f in classpathFragments()) {
            val b = runCatching { f.readBytes() }.getOrNull() ?: continue
            collectBaklavaJars(b, 0, b.size, 0, out, null)
        }
        return out.toList()
    }

    /** Turns every min_sdk_version "Baklava" (or the "0000000" an earlier build wrote) into an unknown protobuf field; returns how many were changed. */
    private fun patchBaklavaFragments(): Int {
        var n = 0
        for (f in classpathFragments()) {
            val b = runCatching { f.readBytes() }.getOrNull() ?: continue
            val fixed = IntArray(1)
            collectBaklavaJars(b, 0, b.size, 0, LinkedHashSet(), fixed)
            if (fixed[0] > 0 && runCatching { f.writeBytes(b) }.isSuccess) n += fixed[0]
        }
        return n
    }

    private fun collectBaklavaJars(b: ByteArray, from: Int, to: Int, depth: Int, out: MutableSet<String>, fixed: IntArray?) {
        var i = from
        fun varint(): Long {
            var v = 0L; var sh = 0
            while (i < to && sh < 64) { val c = b[i++].toInt(); v = v or ((c and 0x7f).toLong() shl sh); sh += 7; if (c and 0x80 == 0) return v }
            return -1
        }
        val fields = ArrayList<IntArray>()
        while (i < to) {
            val tagAt = i
            val tag = varint(); if (tag < 0) return
            when ((tag and 7).toInt()) {
                0 -> if (varint() < 0) return
                1 -> i += 8
                5 -> i += 4
                2 -> { val n = varint(); if (n < 0 || i + n > to) return; fields.add(intArrayOf(i, i + n.toInt(), tagAt)); i += n.toInt() }
                else -> return
            }
        }
        val strings = fields.map { String(b, it[0], it[1] - it[0], Charsets.ISO_8859_1) }
        // Modified for AEmulator Plus (2026-12-05): the Android 17 / "18" developer previews (DP21, sdk 37.2) declare their pre-release jars
        // (framework-location, -graphics, -ondeviceintelligence-platform, -files-platform, -virtualization) with min_sdk_version "DEV"
        // instead of a codename. derive_classpath logs "not installing /system/framework/framework-location.jar with min_sdk_version DEV",
        // BOOTCLASSPATH lacks framework-location.jar and zygote dies in SystemServiceRegistry (NoClassDefFoundError:
        // android.location.CountryDetector), app_process ends with exit code 0. Same cure as for "Baklava": the requirement is switched off.
        val marked = strings.indices.filter { strings[it] == "Baklava" || strings[it] == "0000000" || strings[it] == "DEV" }
        if (marked.isNotEmpty()) {
            strings.filter { it.startsWith("/") && it.endsWith(".jar") }.forEach { out.add(it) }
            if (fixed != null) for (k in marked) {
                // a one-byte tag (field number < 16) of wire type 2; field 15 is not used by the jar message
                val at = fields[k][2]; val tag = b[at].toInt() and 0xff
                if (tag == UNUSED_FIELD_TAG || tag >= 0x80 || (tag and 7) != 2) continue
                b[at] = UNUSED_FIELD_TAG.toByte(); fixed[0]++
            }
        }
        if (depth < 3) for (fl in fields) if (fl[1] > fl[0]) collectBaklavaJars(b, fl[0], fl[1], depth + 1, out, fixed)
    }

    /**
     * 12+: the generator of the linker's namespaces takes the active modules from /apex/apex-info-list.xml, which
     * apexd writes when it mounts them; here they are plain directories, so the list is written from their manifests.
     */
    private fun apexInfoList() {
        val apex = File(paths.root, "apex")
        val mods = apex.listFiles()?.filter { it.isDirectory && '@' !in it.name && File(it, "apex_manifest.pb").isFile }?.sortedBy { it.name } ?: return
        if (mods.isEmpty()) return
        val pre = File(paths.root, "system/apex").list() ?: emptyArray()
        val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<apex-info-list>\n")
        for (m in mods) {
            // apex_manifest.pb: field 1 the name, field 2 the version (a varint)
            val b = File(m, "apex_manifest.pb").readBytes()
            var i = 0; var version = 1L
            fun varint(): Long { var v = 0L; var sh = 0; while (i < b.size) { val c = b[i++].toInt(); v = v or ((c and 0x7f).toLong() shl sh); sh += 7; if (c and 0x80 == 0) break }; return v }
            while (i < b.size) {
                val tag = varint().toInt()
                when (tag and 7) { 0 -> { val v = varint(); if (tag shr 3 == 2) version = v }; 2 -> i += varint().toInt(); 1 -> i += 8; 5 -> i += 4; else -> i = b.size }
            }
            val file = pre.firstOrNull { it == m.name || it.substringBeforeLast('.') == m.name || it.startsWith(m.name + ".") } ?: m.name
            sb.append("  <apex-info moduleName=\"${m.name}\" modulePath=\"/system/apex/$file\" preinstalledModulePath=\"/system/apex/$file\" versionCode=\"$version\" versionName=\"\" isFactory=\"true\" isActive=\"true\" />\n")
        }
        sb.append("</apex-info-list>\n")
        File(apex, "apex-info-list.xml").writeText(sb.toString())
    }

    private fun clientComposition() {
        runCatching { guestShell("service call SurfaceFlinger 1008 i32 1", 15_000) }
    }

    private fun onProp(k: String, v: String) {
        if (k == "sys.powerctl") { powerRequest(v); return }
        if (k == "service.bootanim.exit") {
            for ((start, name) in BootMediaServices.triggers(paths.root, k, v)) onCtl(start, name)
            if (v == "1") onCtl(false, "bootanim")
        }
        // SurfaceFlinger has just come up (it resets this before starting the boot animation)
        if (k == "service.bootanim.exit" && v == "0" && engine == Engine.N64 && kernel.clientComposition)
            Thread { clientComposition() }.start()
        if (k == "service.bootanim.exit" && v == "1" && screenUpAt == 0L) screenUpAt = System.currentTimeMillis()
        if ((k == "sys.boot_completed" || k == "dev.bootcomplete") && v == "1" && bootDoneAt == 0L)
            completeBoot("guest reported boot completion")
    }

    /**
     * system_server sends "--boot-completed" to the zygotes from AMS.finishBooting, which sets sys.boot_completed only
     * afterwards. When something in finishBooting stalls (the android.display thread blocks for 15 s in the logs), the
     * property is never written and the guest stays in BOOTING for ever. If the flag has not arrived a while after the
     * zygotes were told boot was over, it is applied here, the way the guest would have.
     */
    private fun forceBootFlagIfStuck() {
        val gen = bootAt
        Thread({
            val deadline = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < deadline) {
                if (stopping || bootDoneAt != 0L || bootAt != gen) return@Thread
                Thread.sleep(500)
            }
            if (stopping || bootDoneAt != 0L || bootAt != gen) return@Thread
            if (props.get("sys.boot_completed") == "1") { completeBoot("sys.boot_completed was already set"); return@Thread }
            log("boot flag: sys.boot_completed not set 20 s after the zygotes got --boot-completed (finishBooting stalled), applying it from the host")
            props.put("sys.boot_completed", "1")
            props.put("dev.bootcomplete", "1")
            completeBoot("boot flag applied by the host")
        }, "boot-flag-fallback").apply { isDaemon = true; start() }
    }

    /** Boot is over: state RUNNING (touch, adb, the library status and the rest wait for it), afterBoot() once. */
    @Synchronized private fun completeBoot(why: String) {
        if (bootDoneAt != 0L) return
        if (!recoveryMode && !lowPowerBoot) noteBoot.reported(SystemClock.elapsedRealtime())
        bootDoneAt = System.currentTimeMillis()
        everBooted = true
        log("★ $why in ${(bootDoneAt - bootAt) / 1000} s (UI not verified)")
        applyTrebleSpoof()
        setState(State.RUNNING)
        Thread {
            LegacyRootPackage.forMethod(activeRootMethod)?.let { installLegacyRootManager(it) }
            magiskBootComplete()
        }.start()
        Thread { afterBoot() }.start()
    }

    /** What the properties held before [applyTrebleSpoof]; empty while the spoof is not applied. */
    private var trebleOriginals: Map<String, String> = emptyMap()

    @Synchronized private fun applyTrebleSpoof() {
        if (recoveryMode || lowPowerBoot || trebleOriginals.isNotEmpty()) return
        val spoof = TrebleSpoof.trebleProps(img.api, settings.spoofTreble) { props.get(it) }
        if (spoof.isEmpty()) return
        trebleOriginals = spoof.keys.associateWith { props.get(it).orEmpty() }
        spoof.forEach { (k, v) -> if (!props.put(k, v)) log("props: cannot write $k (Treble spoof)") }
        log("props: Treble spoof on: " + spoof.entries.joinToString(", ") { "${it.key}=${it.value}" })
    }

    @Synchronized private fun removeTrebleSpoof() {
        trebleOriginals.forEach { (k, v) -> props.put(k, v) }
        trebleOriginals = emptyMap()
    }

    @Volatile private var legacyBootObservers: List<android.os.FileObserver> = emptyList()

    /** Generation of the BOOT_COMPLETED log poller; bumping it stops the running poller thread. */
    private val legacyBootLogGen = java.util.concurrent.atomic.AtomicInteger()

    private fun stopLegacyBootWatch() {
        legacyBootLogGen.incrementAndGet()
        legacyBootObservers.forEach { runCatching { it.stopWatching() } }
        legacyBootObservers = emptyList()
    }

    /**
     * Added for AEmulator Plus (2026-11-17). m3 builds log the ACTION_BOOT_COMPLETED broadcast itself (ActivityManager:
     * "Timeout of broadcast BroadcastRecord{... android.intent.action.BOOT_COMPLETED}"), while the file watches in
     * [watchLegacyBoot] only fire when something opens /system/media or media.db (on m3 that was an export of the logs listing
     * the tree, not the media scanner). The guest's main log is followed from its current end, so lines of an earlier run
     * do not count; [onHit] runs once, on the first line that names the action. The earlier builds (20645, 29386) never log
     * it, so for them the media scanner watches stay the only signal.
     */
    private fun pollBootCompletedInLog(gen: Int, onHit: () -> Unit) {
        Thread {
            val needle = "android.intent.action.BOOT_COMPLETED".toByteArray(Charsets.ISO_8859_1)
            val f = File(paths.root, "dev/log/main")
            var pos = if (f.isFile) f.length() else 0L
            var carry = ByteArray(0)
            while (legacyBootLogGen.get() == gen && !stopping && bootDoneAt == 0L) {
                runCatching {
                    val len = f.length()
                    if (len < pos) { pos = 0L; carry = ByteArray(0) }   // the log was recreated
                    if (len > pos) {
                        java.io.RandomAccessFile(f, "r").use { r ->
                            r.seek(pos)
                            val n = minOf(len - pos, 262_144L).toInt()
                            val b = ByteArray(n); r.readFully(b)
                            pos += n
                            val all = carry + b
                            var hit = false
                            var i = 0
                            while (i <= all.size - needle.size && !hit) {
                                var k = 0
                                while (k < needle.size && all[i + k] == needle[k]) k++
                                if (k == needle.size) hit = true else i++
                            }
                            // keep the tail, a line may be cut in the middle of the action name
                            carry = all.copyOfRange(maxOf(0, all.size - (needle.size - 1)), all.size)
                            if (hit && legacyBootLogGen.get() == gen) onHit()
                        }
                    }
                }
                try { Thread.sleep(1000) } catch (_: InterruptedException) { return@Thread }
            }
        }.apply { isDaemon = true; name = "boot-completed-log" }.start()
    }

    /**
     * Pre-1.0 builds (HTC 20645 and the like) never set sys.boot_completed or dev.bootcomplete: the property did not exist
     * yet, so the app stayed in BOOTING for ever and touch, adb and everything else that waits for RUNNING never came up.
     *
     * What the runtime does do is deliver ACTION_BOOT_COMPLETED: the receivers of the installed apps are instantiated and
     * the media scanner answers by scanning the internal volume. The 20645 trace shows media.db being opened and then
     * open("/system/media"), open(".../audio"), open(".../audio/ringtones"), once, and nothing else touches that directory
     * at boot. An inotify watch on it (FileObserver) reports the first open / read, and that is the boot-completed event of
     * these builds. The watch starts once the system is started, after every fix-up the app itself does to the tree.
     * No event, no completion: nothing here fires on a clock.
     */
    private fun watchLegacyBoot() {
        if (recoveryMode || lowPowerBoot || !LegacyFirmware.isPreRelease(img.release)) return
        stopLegacyBootWatch()
        val observers = ArrayList<android.os.FileObserver>()
        fun fire(what: String) {
            if (bootDoneAt != 0L || stopping) return
            if (alive().none { it != "binderd" }) return    // the runtime is gone: that is a failure, not a boot
            completeBoot("pre-1.0 build: $what (BOOT_COMPLETED was delivered)")
            stopLegacyBootWatch()
        }
        // 1. builds whose media scanner scans the internal volume: it opens /system/media (HTC 20645)
        val dir = File(paths.root, LegacyFirmware.BOOT_SCAN_DIR)
        if (dir.isDirectory) {
            @Suppress("DEPRECATION")
            observers += object : android.os.FileObserver(dir.absolutePath, android.os.FileObserver.OPEN or android.os.FileObserver.ACCESS) {
                override fun onEvent(event: Int, path: String?) = fire("the media scanner opened /${LegacyFirmware.BOOT_SCAN_DIR}")
            }
        } else log("pre-1.0 boot watch: ${LegacyFirmware.BOOT_SCAN_DIR} is not in this tree")
        // 2. builds whose scanner only knows the card ("start scanning /sdcard", media.db in /sdcard/android; the yx7js9 image):
        //    it never touches /system/media, so the watch above stayed silent and the VM sat in BOOTING for ever.
        //    The scan ends by opening <sdcard>/android/media.db; a file of that name appearing is the same event.
        runCatching {
            val cardAndroid = File(paths.root, "sdcard/android")
            if (!cardAndroid.isDirectory) cardAndroid.mkdirs()
            if (cardAndroid.isDirectory) {
                @Suppress("DEPRECATION")
                observers += object : android.os.FileObserver(cardAndroid.absolutePath, android.os.FileObserver.CREATE or android.os.FileObserver.OPEN) {
                    override fun onEvent(event: Int, path: String?) { if (path == "media.db") fire("the media scanner opened /sdcard/android/media.db") }
                }
            }
        }.onFailure { log("pre-1.0 boot watch: cannot watch /sdcard/android: ${it.message}") }
        // 3. builds that log the broadcast: the first mention of android.intent.action.BOOT_COMPLETED in the guest's main log
        pollBootCompletedInLog(legacyBootLogGen.get()) { fire("the guest logged android.intent.action.BOOT_COMPLETED") }
        if (observers.isEmpty()) log("pre-1.0 boot watch: no file to watch, waiting for android.intent.action.BOOT_COMPLETED in the guest log only")
        observers.forEach { it.startWatching() }
        legacyBootObservers = observers
        log("pre-1.0 boot watch: waiting for android.intent.action.BOOT_COMPLETED in the guest log, or the guest to open /${LegacyFirmware.BOOT_SCAN_DIR} or /sdcard/android/media.db (media scanner, after BOOT_COMPLETED)")
    }

    @Volatile private var touchWizMediaStarted = false

    /**
     * TouchWiz only: if /system/bin has samsungani (boot animation) and/or playsound / powersnd (boot sound; powersnd only when init declares it), run them during
     * boot. Missing binaries are skipped without an error, and nothing here can fail the boot.
     */
    private fun startTouchWizBootMedia() {
        if (touchWizMediaStarted || stopping || recoveryMode || lowPowerBoot) return
        touchWizMediaStarted = true
        runCatching {
            for (name in BootMediaServices.touchWizBootMedia(paths.root, img.skin)) {
                // below 4.1 the animation never quits on its own (see onCtl), so don't force it there
                if (name == "samsungani" && img.api < 16) { log("TouchWiz boot media: samsungani skipped on API ${img.api}"); continue }
                val key = if (name in BootMediaServices.SOUND_SERVICES) name else "bootanim"
                if (synchronized(procs) { procs[key]?.isAlive == true }) continue
                val def = BootMediaServices.resolve(paths.root, name) ?: continue
                if (name in BootMediaServices.SOUND_SERVICES) {
                    // started with surfaceflinger, the sound ran 4 s before mediaserver (AudioFlinger) existed and played nothing
                    startBootSoundWhenAudioUp(def)
                    log("TouchWiz boot media: $name queued until the audio server is up")
                    continue
                }
                Thread { runCatching { startService(def) } }.start()
                log("TouchWiz boot media: $name started")
            }
        }.onFailure { log("TouchWiz boot media: ${it.message}") }
    }

    private val bootSoundPending: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Added for AEmulator Plus (2026-11-17). Samsung's boot sound (powersnd / playsound) is started by the boot animation, and on a real
     * phone mediaserver (AudioFlinger, AudioPolicy) has long been up by then. Here the animation, and with it the sound, start with
     * SurfaceFlinger, seconds before mediaserver: the sound program is alive, holds binder threads, sleeps in a retry loop and plays
     * nothing (Galaxy S6 edge, no MediaPlayerService client from its pid). So the start waits for mediaserver / audioserver (at most 25 s)
     * and a few seconds more for AudioFlinger and AudioPolicy to register, and is dropped when the boot has finished by then.
     */
    private fun startBootSoundWhenAudioUp(def: GuestService) {
        if (!bootSoundPending.add(def.name)) return
        Thread {
            runCatching {
                fun audioUp() = synchronized(procs) { listOf("audioserver", "mediaserver").any { procs[it]?.isAlive == true } }
                val t0 = System.currentTimeMillis()
                while (!stopping && bootSoundPending.contains(def.name) && !audioUp() && System.currentTimeMillis() - t0 < 25_000) Thread.sleep(200)
                if (audioUp()) Thread.sleep(3_000)
                val running = synchronized(procs) { procs[def.name]?.isAlive == true }
                if (!stopping && bootSoundPending.remove(def.name) && bootDoneAt == 0L && !running) {
                    log("boot sound: ${def.name} starts now (audio server up: ${audioUp()})")
                    startService(def)
                }
            }.onFailure { log("boot sound: ${def.name}: ${it.message}") }
            bootSoundPending.remove(def.name)
        }.apply { isDaemon = true; start() }
    }

    /**
     * The modules ApexStub reports (<root>/apex/.aemu-apexes): name, package file, preinstalled path, version. The
     * package manager parses the package file itself (its AndroidManifest.xml), so it is the one the importer set
     * aside when it unpacked the module; the preinstalled path tells it the partition.
     */
    private fun apexStandInList() = runCatching {
        val apex = File(paths.root, "apex")
        val out = File(apex, ".aemu-apexes")
        val parked = File(paths.root, "system/.aemu-parked").listFiles()?.filter { it.name.endsWith(".apex") || it.name.endsWith(".capex") }?.sortedBy { it.name } ?: emptyList()
        if (out.isFile && out.lastModified() >= (parked.maxOfOrNull { it.lastModified() } ?: 0L) && out.length() > 0) return@runCatching
        fun fields(b: ByteArray): Pair<String?, Long> {
            var i = 0; var name: String? = null; var version = 1L
            fun varint(): Long { var v = 0L; var sh = 0; while (i < b.size) { val c = b[i++].toInt(); v = v or ((c and 0x7f).toLong() shl sh); sh += 7; if (c and 0x80 == 0) break }; return v }
            while (i < b.size) {
                val tag = varint().toInt()
                when (tag and 7) {
                    0 -> { val v = varint(); if (tag shr 3 == 2) version = v }
                    2 -> { val n = varint().toInt(); if (tag shr 3 == 1 && i + n <= b.size) name = String(b, i, n); i += n }
                    1 -> i += 8; 5 -> i += 4; else -> i = b.size
                }
            }
            return name to version
        }
        val sb = StringBuilder(); val seen = HashSet<String>()
        for (f in parked) runCatching {
            val (name, version) = java.util.zip.ZipFile(f).use { z -> fields(z.getInputStream(z.getEntry("apex_manifest.pb")).use { it.readBytes() }) }
            if (name == null || !seen.add(name) || !File(apex, "$name/apex_manifest.pb").isFile) return@runCatching
            // "system#apex#x.apex" is where the package was: /system/apex/x.apex
            val was = "/" + f.name.replace('#', '/')
            sb.append("$name\t/system/.aemu-parked/${f.name}\t$was\t$version\n")
        }
        out.writeText(sb.toString())
        log("apex stand-in: ${seen.size} modules")
    }.onFailure { log("apex stand-in: ${it.message}") }

    @Volatile private var ctlPlan: List<GuestService>? = null
    @Volatile private var zygotePlanCache: List<GuestService>? = null
    /** the zygote was stopped with ctl.stop (the whole system with it) and no ctl.start has brought it back yet */
    @Volatile private var zygoteCtlStopped = false

    /**
     * Added for AEmulator Plus (2026-11-28): the zygotes of this boot's plan, the primary first (every app_process service
     * named zygote / zygote_*, other than the on-demand child zygotes): the definitions the boot started, with the variant
     * ro.zygote / the engine chose. [restartZygote] and the word-size check in [startService] used img.services, the list
     * stored at import: a tree whose rc directory held several init.zygote*.rc could have its 32-bit entry there, so the
     * restarted "zygote" was a 32-bit one, the real zygote_secondary was never told apart from it and died with 143 on
     * the next restart, and the 64-bit side never came up.
     */
    private fun zygoteServices(): List<GuestService> = zygotePlanCache ?: servicePlan().filter { sv ->
        !sv.onDemand && (sv.name == "zygote" || sv.name.startsWith("zygote_")) &&
            sv.argv.firstOrNull()?.substringAfterLast('/')?.startsWith("app_process") == true
    }.sortedBy { if (it.name == "zygote") 0 else 1 }
        .ifEmpty { img.services.filter { it.name == "zygote" || it.name == "zygote_secondary" } }
        .also { zygotePlanCache = it }

    private fun bootAnimationHasOnlyBinderWorkers(pid: Int): Boolean {
        val threads = File("/proc/$pid/task").listFiles() ?: return false
        val workers = threads.filter { it.name != pid.toString() }

        return workers.isNotEmpty() && threads.size == workers.size + 1 && workers.all { thread ->
            runCatching {
                val name = File(thread, "comm").readText().trim()

                name.startsWith("Binder_") || name.startsWith("Binder:")
            }.getOrDefault(false)
        }
    }

    /** Read-only snapshot for the log: each thread of the stuck boot animation (state, host syscall, wait channel) and its open files. */
    private fun logBootAnimationThreads(pid: Int?) {
        if (pid == null) { log("boot animation threads: pid unknown"); return }
        val sb = StringBuilder("boot animation (pid $pid) is still alive, threads (tid:comm:state:syscall:wchan):")
        File("/proc/$pid/task").listFiles()?.sortedBy { it.name.toIntOrNull() ?: 0 }?.forEach { t ->
            val name = runCatching { File(t, "comm").readText().trim() }.getOrDefault("?")
            val st = runCatching { File(t, "stat").readText().substringAfterLast(')').trim().firstOrNull() }.getOrNull() ?: '?'
            val sc = runCatching { File(t, "syscall").readText().trim().substringBefore(' ') }.getOrDefault("?")
            val wc = runCatching { File(t, "wchan").readText().trim() }.getOrDefault("?")
            sb.append("\n   ${t.name}:$name:$st:$sc:$wc")
        } ?: sb.append(" (task list not readable)")
        runCatching {
            File("/proc/$pid/fd").listFiles()?.sortedBy { it.name.toIntOrNull() ?: 0 }?.take(40)?.forEach { f ->
                sb.append("\n   fd ${f.name} -> ").append(runCatching { android.system.Os.readlink(f.path) }.getOrDefault("?"))
            }
        }
        log(sb.toString())
    }

    private fun standardBootAnimationPid(process: Process): Int? {
        val pid = pidOf(process) ?: return null

        if (img.api !in 21..25) return null
        return pid.takeIf {
            runCatching {
                File("/proc/$pid/cmdline").readText().split('\u0000').any { arg ->
                    arg.substringAfterLast('/') == "bootanimation"
                }
            }.getOrDefault(false)
        }
    }

    private fun onCtl(start: Boolean, svc: String, restart: Boolean = false) {
        // Added for AEmulator Plus (2026-11-27): Android 5.0 to 6.0 reboot to recovery in two steps. PowerManagerService.lowLevelReboot
        // does not set sys.powerctl for "recovery": it sets "ctl.start pre-recovery", a service that runs /system/bin/uncrypt (turns the
        // package into a block map) and only then asks init for "reboot,recovery". Here that service is missing from the plan, the log
        // said "ctl.start pre-recovery: no such service", sys.powerctl never came and the OTA installer (OtaRecovery) was never reached,
        // so the update did nothing on 5.x (4.4 sets sys.powerctl itself). uncrypt is skipped: the package is read from the command file.
        if (start && !restart && svc == "pre-recovery") {
            log("ctl.start pre-recovery: uncrypt skipped, rebooting to recovery")
            powerRequest("reboot,recovery")
            return
        }
        if (svc.startsWith("aidl/")) {
            // a lazy AIDL service (artd of 14+, a skin's daemon): started when servicemanager is asked for it, and
            // a few times at most, as the question comes every second for as long as the client waits
            if (!kernel.lazyAidlServices) return
            if (kernel.apexStandIn && svc == "aidl/apexservice") return
            val def = InitPlan.lazyAidl(svc.removePrefix("aidl/"), paths.root) ?: return
            synchronized(procs) {
                if (procs[def.name]?.isAlive == true) return
                val n = lazyStarts[def.name] ?: 0
                if (n >= 3) return
                lazyStarts[def.name] = n + 1
            }
            log("lazy service ${def.name} asked for ($svc)")
            Thread { runCatching { startService(def) } }.start()
            return
        }
        // (the plan is worked out once per boot: it parses every .rc of the tree, and ctl.* comes by the dozen)
        val plan = ctlPlan ?: servicePlan().filter { it.name !in InitPlan.NEVER_START }.ifEmpty { InitPlan.fallback(img, paths.root) }.also { ctlPlan = it }
        if (svc == "bootanim" || svc == "bootanimation" || svc == "samsungani") {
            if (!start) {
                // 4.x sets service.bootanim.exit first and the animation quits on its own, closing its audio.
                // Killing it outright left Samsung's boot sound track half-open: mediaserver hung and every
                // app creating a sound (the phone process, ToneGenerator) got an ANR.
                // Never kill it: a bootanim that is signalled (SIGTERM 143 / SIGKILL 137) dies without releasing its
                // SurfaceFlinger layer, which then stays on top of the UI. Leave it in `procs` and just wait: it
                // leaves by itself (exit 0) once its loop sees the property and calls stopProcess().
                val p = synchronized(procs) { procs["bootanim"] } ?: return
                Thread {
                    val animationPid = standardBootAnimationPid(p)
                    var waited = 0
                    var binderOnlyPreviously = false

                    while (!stopping && p.isAlive) {
                        val binderOnly: Boolean

                        if (p.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) break
                        waited++
                        if (animationPid != null && props.get("init.svc.bootanim") == "stopped") return@Thread
                        binderOnly = animationPid != null && props.get("service.bootanim.exit") == "1" &&
                            bootAnimationHasOnlyBinderWorkers(animationPid)
                        if (binderOnly && binderOnlyPreviously) {
                            val published = synchronized(procs) {
                                procs["bootanim"] === p && props.get("service.bootanim.exit") == "1" &&
                                    props.get("init.svc.bootanim") == "running" && props.put("init.svc.bootanim", "stopped")
                            }
                            if (published) {
                                log("boot animation renderer exited, publishing init.svc.bootanim=stopped")
                                return@Thread
                            }
                        }
                        binderOnlyPreviously = binderOnly
                        // Watchdog: the guest reported boot completion and set the exit property, yet the animation keeps drawing.
                        // Record what the guest can actually read, re-assert the property once, and only then give up waiting:
                        // a layer that is already stuck on top of a finished UI cannot be made worse by killing its owner.
                        if (waited == 10) {
                            val seen = props.get("service.bootanim.exit")
                            log("boot animation watchdog: still alive 10 s after exit=1; area value=\"$seen\", re-asserting")
                            props.put("service.bootanim.exit", "1")
                        }
                        // Android Things: the boot animation drives the board's LED array through peripheralman and keeps its
                        // claim on I2C1 until it exits. The animation finishes its work and starts to tear down, but the process never dies (no binder death, so peripheralman keeps the claim), and the IoT launcher's default app
                        // (OemService) dies with "I2C1 is already in use" and is restarted for ever. The animation is not
                        // touched: the claim lives in peripheralman, so it is the daemon that is started afresh.
                        if (waited >= 20 && bootDoneAt != 0L && !recoveryMode) releaseStuckPeripheralClaim()
                        // Where is it stuck? The log of 2026-12-02 (RCA RCT6303W87DK, api 21) showed an animation that never drew a frame
                        // (no eglSwapBuffers, no queueBuffer) and never left; nothing recorded what its threads were waiting for.
                        if (waited == 15) logBootAnimationThreads(animationPid ?: pidOf(p))
                        if (waited == 30) log("boot animation is still running 30 s after service.bootanim.exit=1, waiting")
                        // a stuck animation on a Things image is never killed (its layer would stay on top, see above)
                        if (waited == 60 && bootDoneAt != 0L && !recoveryMode && !hasPeripheralman()) {
                            log("boot animation did not exit 60 s after boot completion (area value=\"${props.get("service.bootanim.exit")}\"), stopping it")
                            p.destroy()
                            if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly()
                        }
                    }
                    // the watchdog reaps the exited process and checks the layer if the exit code was non-zero
                    // (only 2.3 / MIUI ICS animations never poll the property; see the api < 16 note below)
                }.apply { isDaemon = true; start() }
                return
            }
            // below 4.1 (2.3, MIUI ICS) the animation does not quit by itself: killed, it leaves the GL bridge on its last frame
            if (img.api < 16 || bootDoneAt != 0L || synchronized(procs) { procs.containsKey("bootanim") }) return
            InitPlan.optional(svc, img, paths.root)?.let { def ->
                Thread { runCatching { startService(def) } }.start()
                log("boot animation started")
            }
            return
        }
        val def = plan.firstOrNull { it.name == svc } ?: InitPlan.optional(svc, img, paths.root) ?: InitPlan.childZygote(svc, paths.root)
        if (svc in BootMediaServices.SOUND_SERVICES && start && (bootDoneAt != 0L || synchronized(procs) { procs[svc]?.isAlive == true })) return
        if (def == null) { log("ctl.${if (start) "start" else "stop"} $svc: no such service"); return }
        if (svc in BootMediaServices.SOUND_SERVICES) {
            if (start) { startBootSoundWhenAudioUp(def); return }
            bootSoundPending.remove(svc)
        }
        // Added for AEmulator Plus (2026-11-28): `adb shell stop && start` (and ctl.restart zygote). init stops a service together with its
        // whole process group, so stopping the zygote takes system_server and every app down with it, and starting it again is a boot of
        // the system. Here the zygote alone was killed: the old system_server and the apps lived on holding their binder registrations,
        // the new zygote's system_server died with 137 a few seconds after (it found its own services taken), and only the crash
        // handler's restart - which killed the Magisk daemon on its way - brought the system back, with su and Zygisk gone.
        // The stop now ends the zygotes and their children, and the start is [restartZygote]: the sockets, the screen surface, healthd,
        // "magisk --zygote-restart" and every zygote of the plan, as for a crash.
        if (!stopping && def.name in zygoteServices().map { it.name }) {
            if (!start && def.name == "zygote" && (bootDoneAt > 0 || everBooted)) {
                zygoteCtlStopped = true
                for (z in zygoteServices()) synchronized(procs) { procs.remove(z.name) }?.let { runCatching { it.destroyForcibly() } }
                val n = killZygoteChildren()
                log("ctl.stop zygote: the system is down with it ($n processes ended)")
                return
            }
            if (start && def.name == "zygote" && (restart || zygoteCtlStopped) && (bootDoneAt > 0 || everBooted)) {
                zygoteCtlStopped = false
                log("ctl.${if (restart) "restart" else "start"} zygote: starting the system again")
                Thread { runCatching { restartZygote() }.onFailure { log("zygote restart failed: ${it.message}") } }.start()
                return
            }
            // (the other zygotes come up with the primary one, restartZygote starts them; a start of one by itself is an ordinary start)
            if (start && def.name != "zygote" && zygoteCtlStopped) return
        }
        // Added for AEmulator Plus (2026-11-23): init treats "ctl.start" of a service that is already running as a no-op; only
        // "ctl.restart" (and "ctl.stop") ends the running process. Here every start was a restart: the running copy was killed
        // and a new one launched. idmap2d showed it: it is started with the other main services, system_server's IdmapDaemon
        // then asks for it with ctl.start, and the copy it had just connected to was killed under it (aemu.log: "idmap2d exited,
        // code 143" / "started" right as the system comes up). OverlayManagerService, still in its constructor, then failed every
        // overlay with DeadObjectException ("service 'idmap' died", "failed to check if idmap exists for GoogleConfigOverlay.apk"),
        // so no overlay was applied by that boot. A service that has exited (the process is gone) is still started again.
        if (start && !restart && synchronized(procs) { procs[svc]?.isAlive == true }) return
        synchronized(procs) { procs.remove(svc) }?.destroyForcibly()
        if (start) Thread { runCatching { startService(def) } }.start()
    }

    private fun hasPeripheralman() = servicePlan().any { it.name == "peripheralman" }

    /** user + system CPU ticks of a host process, or -1 */
    private fun cpuTicks(pid: Int): Long = runCatching {
        val f = File("/proc/$pid/stat").readText().substringAfterLast(')').trim().split(' ')
        f[11].toLong() + f[12].toLong()   // utime, stime (fields 14 and 15 of the line)
    }.getOrDefault(-1L)

    private var peripheralClaimReleased = false

    /**
     * The boot animation is still alive 20 s after it was told to leave, on an image with Android Things' peripheralman.
     * Records peripheralman's CPU use, then
     * starts peripheralman afresh: its table of who holds which pin/bus goes with it, so OemService can open I2C1 again,
     * Once per boot. The boot
     * animation itself is never signalled.
     */
    private fun releaseStuckPeripheralClaim() {
        if (peripheralClaimReleased) return
        val old = synchronized(procs) { procs["peripheralman"] } ?: return
        if (!old.isAlive) return
        val def = servicePlan().firstOrNull { it.name == "peripheralman" } ?: return
        peripheralClaimReleased = true
        val pid = pidOf(old)
        val before = pid?.let { cpuTicks(it) } ?: -1L
        try { Thread.sleep(1000) } catch (_: InterruptedException) { return }
        val after = pid?.let { cpuTicks(it) } ?: -1L
        val bus = File(paths.root, "dev/i2c-1")
        log("I2C1 is held by the boot animation which is still running; peripheralman (pid $pid) used " +
            "${if (before >= 0 && after >= 0) "${after - before} ticks of CPU in 1 s" else "an unknown amount of CPU"}; " +
            "bus file ${bus.length()} bytes. Starting peripheralman afresh (the boot animation is left alone)")
        synchronized(procs) { procs.remove("peripheralman", old) }
        old.destroyForcibly()
        props.put("init.svc.peripheralman", "stopped")
        runCatching { startService(def) }.onFailure { log("peripheralman: restart failed: ${it.message}") }
    }

    /**
     * Read-only diagnostics: during the first two minutes, note in the log when the guest first puts a non-black pixel
     * into fb0 (e.g. the boot logo or the lock screen). A framebuffer that is zero at the end of the boot can mean "never
     * written" or "a black frame was written"; this tells the two apart. Never writes to the file.
     */
    private fun watchFb0() {
        if (recoveryMode) return
        val f = paths.fb
        Thread({
            val start = System.currentTimeMillis()
            val buf = ByteArray(64 * 1024)
            var seen = false
            while (!stopping && System.currentTimeMillis() - start < 120_000 && !seen) {
                runCatching {
                    java.io.RandomAccessFile(f, "r").use { r ->
                        val total = minOf(r.length(), 4L shl 20)
                        var pos = 0L; var nz = 0L; var firstAt = -1L
                        while (pos < total) {
                            val n = r.read(buf); if (n <= 0) break
                            for (i in 0 until n) if (buf[i].toInt() != 0) { nz++; if (firstAt < 0) firstAt = pos + i }
                            pos += n
                        }
                        if (nz > 0) {
                            seen = true
                            log("fb0: first non-black pixels ${(System.currentTimeMillis() - start) / 1000.0} s after boot start ($nz non-zero bytes, first at offset $firstAt)")
                        }
                    }
                }
                if (!seen) try { Thread.sleep(300) } catch (_: InterruptedException) { return@Thread }
            }
            if (!seen && !stopping) log("fb0: no non-black pixel in the first 120 s (guest wrote nothing, or only black frames)")
        }, "fb0-watch").apply { isDaemon = true; start() }
    }

    private fun afterBoot() {
        val r = guestRunner
        if (LegacyFirmware.isPreRelease(img.release)) {   // no sh, no svc, no settings database, no wizard on a pre-1.0 build: only the statistics
            runCatching {
                ImageStore.update(ctx, img.id) { it.copy(lastBootMs = bootDoneAt - bootAt, bootCount = it.bootCount + 1) }
            }.onFailure { log("boot statistics: could not save: ${it.message}") }
            return
        }
        if (skipWizardNow()) return   // the system comes up again and gets here once more
        // (again: something in the first seconds after the boot completes turns it back off, and it is not known what;
        // a call made half a minute later stays)
        if (engine == Engine.N64 && kernel.clientComposition) Thread {
            for (wait in longArrayOf(0, 10_000, 20_000)) {
                Thread.sleep(wait)
                if (state != State.RUNNING) return@Thread
                clientComposition()
            }
        }.start()
        r.run(listOf("/system/bin/sh", "-c", "export PATH=/system/bin:/system/xbin:\$PATH; svc power stayon true"), 60_000)
        // Added for AEmulator Plus (2026-11-07), a test: an Android TV image restarted by itself 5 minutes into a run; the TV idle
        // path (screensaver, then sleep / standby) is the suspect, so on a TV build (ro.build.characteristics) both timers are switched off for the run
        if (isTvBuild()) runCatching {
            val out = guestShell("settings put secure screensaver_enabled 0; settings put secure sleep_timeout 0; svc power stayon true", 60_000)
            log("tv: screensaver_enabled 0, sleep_timeout 0, svc power stayon true" + if (out.isNotBlank()) " (${out.trim().take(200)})" else "")
        }.onFailure { log("tv: could not switch the idle timers off: ${it.message}") }
        // Added for AEmulator Plus (2026-11-21): Android 10+ caps the render rate of a screen at 60 Hz unless the user turned on a
        // higher refresh setting (DisplayModeDirector: the default vote is render [0, 60]). SurfaceFlinger then picks the best whole
        // divisor of the vsync under that cap: on a 144 Hz display that is 144 / 3 = 48 Hz (a log of an Android 17 image said
        // "renderRate=48.00 Hz" with the mode at 144 Hz). A minimum refresh rate setting above the cap outranks the default vote and
        // lifts it, so the guest is told its own composer's vsync rate as the minimum and peak. Only when the composer ticks above 60.
        if (img.api >= 29) runCatching {
            val tick = guestShell("getprop ro.aemu.refresh_tick_hz", 30_000).trim().toIntOrNull() ?: 0
            if (tick > RefreshRate.DEFAULT_HZ) {
                val out = guestShell("settings put system min_refresh_rate $tick.0; settings put system peak_refresh_rate $tick.0", 60_000)
                log("display: min and peak refresh rate set to $tick Hz so the guest renders above 60 Hz" + if (out.isNotBlank()) " (${out.trim().take(200)})" else "")
            }
        }.onFailure { log("display: could not set the guest refresh rate: ${it.message}") }
        if (engine == Engine.N64 && kernel.webViewSingleProcess)
            runCatching { guestShell("cmd webviewupdate disable-multiprocess", 30_000) }
        TreeFixer(ctx, paths, img, ::log).noScreenSleep()
        disableBrokenComponents()
        disableSharedConnectivity()
        skipInternetCheck()
        if (settings.radio && settings.sim.present && ril.modernHal) configureEmulatedMobileNetwork()
        stopCrashLoopReboot()
        if (img.api >= 34) runCatching { switchToFullUserOnHsum() }.onFailure { log("headless system user check failed: $it") }
        ensureDialerRole()
        if (img.api >= 24) runCatching { enableHome() }.onFailure { log("home screen check failed: $it") }
        runCatching {
            ImageStore.update(ctx, img.id) { it.copy(lastBootMs = bootDoneAt - bootAt, bootCount = it.bootCount + 1) }
        }.onFailure { log("boot statistics: could not save: ${it.message}") }
    }

    /**
     * Added for AEmulator Plus (2026-11-07): the guest is an Android TV build when its ro.build.characteristics says "tv" (the
     * test the importer's form-factor tag is made from; a line with "watch" too is not a TV). Read from the property area the
     * guest sees, else from the build.prop files of the tree.
     */
    private fun isTvBuild(): Boolean {
        val line = props.get("ro.build.characteristics")?.takeIf { it.isNotBlank() }
            ?: listOf("system/build.prop", "vendor/build.prop", "system/vendor/build.prop", "odm/etc/build.prop", "odm/build.prop",
                "product/etc/build.prop", "system/product/etc/build.prop").firstNotNullOfOrNull { n ->
                runCatching { PropArea.parseProps(File(paths.root, n).readText())["ro.build.characteristics"] }.getOrNull()
            }
        return app.aemu.importer.Analyzer.isTvCharacteristics(line)
    }

    /**
     * The first boot ends in the vendor's setup wizard: the package list it has to be switched off in exists only
     * now, and the running system keeps its own copy of the settings. Several wizards cannot be passed here at all
     * (Sony's 4.0 one shows an empty screen, Samsung's waits for the network time), so the system is restarted once,
     * with the wizard disabled and the device marked as set up while it is down.
     */
    private fun skipWizardNow(): Boolean {
        // only when the person asked for it (Settings > Skip setup wizard): the restart used to happen on every first boot
        if (!img.settings.skipSetupWizard || wizardSkipped || zygoteRestarts > 0 || img.bootCount > 0) return false
        // MIUI ships its own wizard under the AOSP provisioner's name, and it does not finish by itself
        val wizards = TreeFixer.FIRST_RUN_WIZARDS + (if (File(paths.root, "system/app/miui/miui.apk").isFile) listOf("com.android.provision") else emptyList())
        val pkgFile = File(paths.root, "data/system/packages.xml")
        // 12+ keeps its package lists in binary XML (ABX) - and a text one written by request (persist.sys.binary_xml)
        // is not read back by 14 ("illegal attribute name: :strings"). There the running system is asked instead.
        if (runCatching { pkgFile.inputStream().use { i -> ByteArray(3).also { i.read(it) } }.contentEquals("ABX".toByteArray()) }.getOrDefault(false)) {
            val listed = runCatching { guestShell("pm list packages", 60_000) }.getOrDefault("")
            val wizard = wizards.firstOrNull { listed.lines().any { l -> l.trim() == "package:$it" } } ?: return false
            wizardSkipped = true
            plannedRestart = true
            log("first boot: setup wizard ($wizard) switched off in the running system, restarting it")
            runCatching { guestShell("settings put global device_provisioned 1; settings put secure user_setup_complete 1; pm disable-user --user 0 $wizard", 60_000) }
            synchronized(procs) { procs["zygote"] }?.let { z -> pidOf(z)?.let { runCatching { AProcess.sendSignal(it, 9) } } }
            return true
        }
        val pkgs = runCatching { pkgFile.readText() }.getOrNull() ?: return false
        val restr = runCatching { File(paths.root, "data/system/users/0/package-restrictions.xml").readText() }.getOrDefault("")
        val wizard = wizards.firstOrNull {
            pkgs.contains("<package name=\"$it\"") && !Regex("<pkg name=\"${Regex.escape(it)}\"[^>]*enabled=\"2\"").containsMatchIn(restr)
        } ?: return false
        wizardSkipped = true
        plannedRestart = true
        log("first boot: restarting the system past the setup wizard ($wizard)")
        synchronized(procs) { procs["zygote"] }?.let { z -> pidOf(z)?.let { runCatching { AProcess.sendSignal(it, 9) } } }
        return true
    }

    /**
     * Modified for AEmulator Plus (2026-10-31): a firmware in headless system user mode (HSUM: Android desktop / Googlebook
     * images) keeps the system user (0) for services only, and the system refuses every activity of it: "Activity
     * com.google.android.apps.nexuslauncher/.NexusLauncherActivity not allowed for system user" (START result code -88).
     * The people-facing user is a full user (10 here) that a real device switches to at its login screen; here nothing logs
     * in, the guest stays on user 0 and no app can start (it looks like a permission error, but no file permission is
     * involved). The system is asked for the HSUM mode, and when it is on and the current user is the system user, the
     * first full, usable user is switched to. With no such user nothing is created here: that is said in the log.
     */
    private fun switchToFullUserOnHsum() {
        val hsum = guestShell("cmd user is-headless-system-user-mode 2>/dev/null; getprop ro.fw.mu.headless_system_user", 30_000)
            .lines().any { it.trim() == "true" }
        if (!hsum) return
        val cur = guestShell("am get-current-user", 30_000).trim().toIntOrNull() ?: return
        if (cur != 0) return
        // "\tUserInfo{10:Name:4c13} running": the number after the second colon is the flag word (hex)
        val flagsOf = Regex("""UserInfo\{(\d+):[^:}]*:([0-9a-fA-F]+)\}""")
        val full = 0x400; val guest = 0x4; val profile = 0x1000; val disabled = 0x40; val demo = 0x200; val system = 0x800
        val candidates = flagsOf.findAll(guestShell("pm list users", 30_000)).mapNotNull { m ->
            val id = m.groupValues[1].toInt(); val f = m.groupValues[2].toInt(16)
            if (id == 0 || f and full == 0 || f and (guest or profile or disabled or demo or system) != 0) null else id to f
        }.toList()
        // (the main user first, then an admin, then the lowest id)
        val pick = candidates.sortedWith(compareByDescending<Pair<Int, Int>> { it.second and 0x4000 != 0 }
            .thenByDescending { it.second and 0x2 != 0 }.thenBy { it.first }).firstOrNull()?.first
        if (pick == null) { log("headless system user mode: the system user is current and there is no full user to switch to"); return }
        log("headless system user mode: the system user cannot run activities, switching to user $pick")
        prepareUserDirs(pick)
        val out = guestShell("am switch-user -w $pick", 90_000).trim()
        if (out.isNotEmpty()) log("switch-user $pick: ${out.lines().take(3).joinToString(" | ")}")
        reportUserState(pick)
    }

    /**
     * Added for AEmulator Plus (2026-10-31): the per-user directories that TreeFixer.makeUserZeroLink() makes for user 0 (the
     * guest has no vold to prepare them), made for the full user picked above. Only called for a user that "pm list users"
     * reported, so a tree without such a user gets nothing. Without them installd fails with "Failed to prepare
     * /data/misc/profiles/cur/10/<pkg>: No such file or directory" for every package of that user.
     */
    private fun prepareUserDirs(id: Int) {
        val data = File(paths.root, "data")
        val made = ArrayList<String>()
        for (d in listOf("user/$id", "user_de/$id", "misc_ce/$id", "misc_de/$id", "system_ce/$id", "system_de/$id", "media/$id",
                "misc/profiles/cur/$id")) {
            val dir = File(data, d)
            val existed = dir.isDirectory
            runCatching { dir.mkdirs() }
            if (!dir.isDirectory) { log("user $id: /data/$d could not be created"); continue }
            // every parent up to data/ must stay traversable for app uids as well (the guest reads the host mode bits)
            var p: File? = dir
            while (p != null && p != data) { TreeFixer.makeTraversable(p); p = p.parentFile }
            if (!existed) made += d
        }
        log("user $id: per-user directories " + if (made.isEmpty()) "already there" else "created (${made.joinToString(", ")})")
    }

    /** Diagnostics: whether the user the guest switched to reached the unlocked state, and what its state looks like if not. */
    private fun reportUserState(id: Int) {
        var state = ""
        for (i in 0 until 10) {
            state = guestShell("am get-started-user-state $id 2>&1", 15_000).trim().lines().lastOrNull().orEmpty()
            if (state.contains("RUNNING_UNLOCKED")) break
            // Added for AEmulator Plus (2026-11-01): UserController should unlock a user without a credential by itself right
            // after the switch (maybeUnlockUser with an empty token). On the Googlebook image it does not: user 10 stays
            // RUNNING_LOCKED, no "Unlocking user 10" is ever logged, and the launcher / SystemUI of that user wait for ever
            // ("User 10 is locked. Cannot load recents", "user not unlocked"). Asked once, after the automatic path had
            // 6 s; what the system answers goes to the log, so a refusal can be read there.
            if (i == 3) {
                log("user $id: still ${state.ifEmpty { "unknown" }} 6 s after the switch, asking for the unlock: " +
                    guestShell("am unlock-user $id 2>&1", 30_000).trim().lines().take(3).joinToString(" | ").ifEmpty { "(no output)" })
            }
            Thread.sleep(2_000)
        }
        if (state.contains("RUNNING_UNLOCKED")) { log("user $id: unlocked ($state)"); return }
        log("user $id: NOT unlocked after the switch (state: ${state.ifEmpty { "unknown" }})")
        val dirs = listOf("user/$id", "user_de/$id", "misc_ce/$id", "misc_de/$id", "system_ce/$id", "system_de/$id", "media/$id", "misc/profiles/cur/$id")
            .joinToString(" ") { "/data/$it" }
        log("user $id: " + guestShell("pm list users 2>&1 | tr '\\n' ' '; echo; ls -ld $dirs 2>&1; " +
            "getprop sys.user.$id.ce_available; getprop sys.boot_completed; getprop ro.crypto.state", 30_000).trim().lines().joinToString(" | "))
        log("user $id: " + guestShell("logcat -d -v brief -t 4000 2>&1 | grep -i -E 'user $id|userId=$id|UserController|unlockUserKey|StorageManagerService|UserDataPreparer|onBeforeUnlockUser' | tail -25", 30_000)
            .trim().lines().joinToString("\n  "))
    }

    /**
     * The home screen of a firmware can ship switched off and be switched on by its setup wizard or by an app that
     * runs during it (the Google app's launcher activity on Nexus 8.0, turned on for the GoogleHome stub). With the
     * wizard skipped the only home left is Settings' FallbackHome, a black screen. Then every home activity the
     * package manager knows of but does not resolve, in a package that has an entry in the app list, is switched on.
     */
    private fun enableHome() {
        val resolved = guestShell("cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.HOME", 30_000)
        val homes = Regex("""\S+/\S+""").findAll(resolved).map { it.value }.toSet()
        if (homes.any { !it.endsWith("FallbackHome") }) return
        val table = guestShell("dumpsys package -f r", 90_000).lines()
        val off = LinkedHashSet<String>()
        for (i in table.indices) {
            if (!table[i].contains("\"android.intent.category.HOME\"")) continue
            // the component line is the one above the filter's action/category lines
            val comp = (i downTo maxOf(0, i - 8)).firstNotNullOfOrNull { j -> Regex("""\s[0-9a-f]+ (\S+/\S+) filter""").find(table[j])?.groupValues?.get(1) } ?: continue
            if (comp !in homes) off += comp
        }
        // (not the system's own fallbacks, and not a setup or recovery flow: a launcher's package shows in the app list)
        val own = homes.map { it.substringBefore('/') }.toSet() + "android"
        val listed = Regex("""(\S+)/\S+""").findAll(guestShell("cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER", 30_000))
            .map { it.groupValues[1] }.toSet()
        val c = off.firstOrNull { it.substringBefore('/') !in own && it.substringBefore('/') in listed } ?: return
        log("home screen $c was switched off, switching it on")
        guestShell("pm enable $c; am start -a android.intent.action.MAIN -c android.intent.category.HOME", 30_000)
    }

    /**
     * 2.2–4.1 Google network location (in Play services and in Maps) calls TelephonyRegistry.listen with notifyNow at
     * start: the reply of that call is lost between the nested oneway callback and the reply, and the service dies with
     * "Unknown exception code" and a "has stopped" dialog on every boot. Nothing here needs network location.
     */
    /**
     * Added for AEmulator Plus (2026-11-08), "reboots by itself a few minutes after booting": on the Amlogic Android TV image
     * com.droidlogic (a persistent system app) crashes at every start with a NullPointerException, because the board's
     * vendor.amlogic.hardware.systemcontrol HAL does not exist here (ISystemControl.getService() returns null). ActivityManager
     * restarts a persistent app for ever, PackageWatchdog counts every crash, and RescueParty then escalates until it reboots the
     * guest (the logs show the guest's zygote ending with signal 6 right after). Two steps: the app is disabled (nothing in it
     * can work without the HAL), and RescueParty is switched off for this guest (persist.sys.disable_rescue) so another crash
     * loop cannot reboot it either. Both are done once the system is up.
     */
    private fun stopCrashLoopReboot() {
        if (img.api < 30) return
        runCatching {
            val sh = "export PATH=/system/bin:/system/xbin:\$PATH; "
            val out = guestShell(sh + "setprop persist.sys.disable_rescue true; " +
                "if pm path com.droidlogic >/dev/null 2>&1; then pm disable-user --user 0 com.droidlogic; else echo no-droidlogic; fi", 60_000)
            log("crash loops: RescueParty off, com.droidlogic: " + out.trim().lines().lastOrNull().orEmpty())
        }.onFailure { log("crash loops: ${it.message}") }
    }

    /**
     * Added for AEmulator Plus (2026-11-08), "Wi-Fi connection failed": the emulated Wi-Fi registers with ConnectivityService and
     * connects, but ConnectivityService's NetworkMonitor then marks it "validation failed" for good: every probe socket it binds to
     * the network is refused (EPERM) and DNS through the network answers ENONET, because netd cannot attach the interface to the
     * network here (networkAddInterface(wlan0) -> "Permission denied", the guest's netlink only knows one stand-in interface).
     * Internet itself works (the app's own DNS/HTTP proxy answers the guest), so the check is switched off: with
     * captive_portal_mode = 0 (IGNORE) NetworkMonitor reports the network as validated without probing it.
     * NetworkMonitor reads the setting when it is made, i.e. when the network is registered: a network already registered keeps
     * its old verdict until the guest's Wi-Fi is turned off and on once (or the image is restarted).
     */
    private fun skipInternetCheck() {
        if (img.api < 21) return
        runCatching {
            val result = guestShell("settings get global captive_portal_mode; " +
                "settings put global captive_portal_mode 0; settings put global captive_portal_detection_enabled 0; " +
                "settings get global captive_portal_mode", 60_000).lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

            if (result.lastOrNull() != "0") return@runCatching
            log("network: captive portal probes off for emulated networking")
            if (settings.radio && settings.sim.present && ril.modernHal && result.firstOrNull() != "0") {
                guestShell("if [ \"\$(settings get global mobile_data)\" = 1 ]; then svc data disable; sleep 1; svc data enable; fi", 20_000)
            }
        }.onFailure { log("network: could not configure the captive portal check: ${it.message}") }
    }

    fun setReportedNetworkType(tech: Int) {
        if (ril.setNetworkType(tech) && ril.modernHal && settings.sim.present) applyPreferredNetworkType()
    }

    private fun applyPreferredNetworkType() {
        val tech = ril.networkType
        val policy = File(paths.bin, "radio-preferred-network")
        val selection = "${ril.simIccid}:$tech"
        val networkMask = NetworkType.preferredNetworkMask(tech).toString(2)

        runCatching {
            if (policy.isFile && policy.readText() == selection) return@runCatching
            val result = guestShell("cmd phone set-allowed-network-types-for-users -s 0 $networkMask 2>&1", 15_000)

            if (result.lineSequence().any { it.trim() == "set-allowed-network-types-for-users completed" }) {
                policy.writeText(selection)
                log("radio: guest preferred network updated for ${NetworkType.label(tech)}")
            } else log("radio: guest preferred network was not updated: ${result.trim().take(240)}")
        }.onFailure { log("radio: could not update the preferred network: ${it.message}") }
    }

    private fun configureEmulatedMobileNetwork() {
        val simLoaded = waitFor("emulated SIM records", 10_000) {
            props.get("gsm.sim.state").orEmpty().substringBefore(',') in setOf("LOADED", "READY")
        }
        val carrierDefaults = listOf(
            "force_home_network_bool" to "true",
            "data_warning_threshold_bytes_long" to "-2",
            "data_limit_threshold_bytes_long" to "-2",
            "hide_preferred_network_type_bool" to "false",
            "prefer_2g_bool" to "true",
            "prefer_3g_visibility_bool" to "true",
            "lte_enabled_bool" to "true",
            "carrier_nr_availabilities_int_array" to "1",
        )
        val carrierConfigXml = carrierDefaults.joinToString("\n", "<bundle>\n", "\n</bundle>") { (key, value) ->
            when {
                key.endsWith("_bool") -> "<boolean name=\"$key\" value=\"$value\" />"
                key.endsWith("_long") -> "<long name=\"$key\" value=\"$value\" />"
                else -> "<int-array name=\"$key\" num=\"1\"><item value=\"$value\" /></int-array>"
            }
        }

        if (!simLoaded) return
        runCatching {
            var result = guestShell(
                "cmd phone cc set-values-from-xml -s 0 2>&1 <<'AEMU_CARRIER_CONFIG'\n" +
                    "$carrierConfigXml\nAEMU_CARRIER_CONFIG\n",
                30_000,
            )

            if (result.lineSequence().none { it.trim() == "New value:" }) {
                log("radio: carrier config batch failed: ${result.trim().ifEmpty { "no response" }.take(280)}")
                result = guestShell(
                    carrierDefaults.joinToString("; ") { (key, value) -> "cmd phone cc set-value -s 0 $key $value 2>&1" },
                    30_000,
                )
            }
            if (result.lineSequence().count { it.trim() == "New value:" } == carrierDefaults.size) {
                log("radio: emulated SIM carrier defaults applied")
            } else log("radio: guest carrier overrides unavailable: ${result.trim().take(280)}")
        }.onFailure { log("radio: could not apply guest carrier defaults: ${it.message}") }
        applyPreferredNetworkType()
    }

    /**
     * Added for AEmulator Plus (2026-11-23), "calls do not work, everything else on the radio does" (Android 12 Google image): the
     * radio side is fine (SIM loaded, registered, GET_CURRENT_CALLS returns the call, Telecom adds it), but nobody shows the call.
     * Telecom asks the role manager for the DIALER role holder and gets null ("DefaultDialerCache: ... now null", "defaultDialer:
     * null"). The image's dialer is com.android.dialer, but the role's default holder is com.google.android.dialer, which is not
     * installed ("Role: Cannot get ApplicationInfo for default holder: com.google.android.dialer"), and unlike SMS (which fell back
     * to com.android.messaging) the DIALER role gets no fallback holder. So the in-call screen is never bound: an incoming call
     * rings with no UI, an outgoing one dies silently, and the dialer logs "not currently set to be default dialer". A fresh boot
     * with idmap2d fixed (overlays applied) still ended the same way, so this is not an overlay problem.
     * Once the system is up the holder is read and, when empty, the installed app that answers both ACTION_DIAL and InCallService
     * becomes the holder. A holder the person chose is never touched.
     */
    private fun ensureDialerRole() {
        if (img.api < 29) return   // the role manager is Android 10+; older systems read the default dialer from a setting
        runCatching {
            val sh = "export PATH=/system/bin:/system/xbin:\$PATH; "
            val role = "android.app.role.DIALER"
            val user = guestShell(sh + "am get-current-user", 15_000).trim().toIntOrNull() ?: 0
            val holders = guestShell(sh + "cmd role get-role-holders --user $user $role 2>&1", 30_000).trim()
            val pkgLine = Regex("^[\\w.]+$")
            val comp = Regex("^([\\w.]+)/\\S+$")

            if (holders.lines().any { pkgLine.matches(it.trim()) }) {
                log("dialer role: held by ${holders.lines().first().trim()}")
            } else {
                fun owners(cmd: String) = guestShell(sh + cmd + " 2>&1", 60_000).lines()
                    .mapNotNull { comp.matchEntire(it.trim())?.groupValues?.get(1) }.toSet()
                val dial = owners("cmd package query-activities --user $user --brief -a android.intent.action.DIAL")
                val incall = owners("cmd package query-services --user $user --brief -a android.telecom.InCallService")
                val both = dial intersect incall
                val pick = listOf("com.google.android.dialer", "com.android.dialer").firstOrNull { it in both } ?: both.firstOrNull()

                if (pick == null) {
                    log("dialer role: no holder and no installed app answers both DIAL and InCallService (dial=$dial, incall=$incall)")
                } else {
                    val out = guestShell(sh + "cmd role add-role-holder --user $user $role $pick 0 2>&1", 60_000).trim()
                    val now = guestShell(sh + "cmd role get-role-holders --user $user $role 2>&1", 30_000).trim()

                    log("dialer role: no holder, $pick made the holder" + (if (out.isNotBlank()) " ($out)" else "") + "; now: ${now.ifEmpty { "none" }}")
                }
            }
        }.onFailure { log("dialer role: ${it.message}") }
    }

    /**
     * Android 14+ with Google Play services: SystemUI binds the shared-connectivity service (Instant Hotspot / Nearby) and calls
     * registerCallback on it. Play services has no Chimera module config on a first boot here, so the call comes back as
     * IllegalStateException("Service without Chimera impl"), SharedConnectivityManager does not catch it on SystemUI's main thread,
     * and SystemUI dies and restarts every 30-60 s (the screen never gets past the setup wizard). Without a bindable service the
     * manager just stays unconnected, so every component that answers the service's action is disabled, once.
     */
    private fun disableSharedConnectivity() {
        if (img.api < 34) return
        val marker = File(paths.root, "data/.aemu-sharedconn-disabled")
        if (marker.isFile) return
        runCatching {
            val action = "android.service.sharedconnectivity.SharedConnectivityService"
            val pre = "export PATH=/system/bin:/system/xbin:\$PATH; "
            val comp = Regex("[\\w.]+/[\\w.$]+")
            // The first query came back empty on a Samsung + Play services image: the service is direct-boot-unaware and Play
            // services registers it late, so a plain query (no flags, no user) at this point misses it while SystemUI still binds
            // it after the user unlocks. Ask for every kind of component (direct-boot aware/unaware, disabled, all users) and
            // wait for Play services to show up before giving up.
            val flags = "0xC0020000" // MATCH_DIRECT_BOOT_AWARE|UNAWARE|MATCH_ALL
            fun parse(out: String) = out.lines().map { it.trim() }.filter { comp.matches(it) }
            fun discover(): List<String> {
                val found = LinkedHashSet<String>()
                found += parse(guestShell(pre + "cmd package query-services --brief --user 0 --flags $flags -a $action", 60_000))
                if (found.isEmpty()) found += parse(guestShell(pre + "cmd package query-services --brief -a $action", 60_000))
                if (found.isEmpty()) {
                    // last resort: the package manager's own service resolver table lists every filter with its action
                    val dump = guestShell(pre + "dumpsys package r s 2>/dev/null | grep -A3 '$action'", 60_000)
                    found += Regex("([\\w.]+/[\\w.$]+)").findAll(dump).map { it.value }.filter { comp.matches(it) }
                }
                return found.toList()
            }
            var comps = discover()
            var tries = 0
            // Play services (com.google.android.gms) is what answers the action; wait up to ~90 s for its package to be indexed
            while (comps.isEmpty() && tries < 6 && !stopping) {
                val gms = guestShell(pre + "pm path com.google.android.gms", 30_000).trim()
                if (gms.isEmpty()) { log("shared connectivity: no Play services package on this image, nothing to disable"); return@runCatching }
                try { Thread.sleep(15_000) } catch (_: InterruptedException) { break }
                comps = discover()
                tries++
            }
            log("shared connectivity: services answering the action: ${comps.ifEmpty { listOf("none") }.joinToString(", ")}" +
                if (tries > 0) " (after $tries retries)" else "")
            for (c in comps) {
                val r = guestShell(pre + "pm disable --user 0 $c", 60_000).trim().lines().lastOrNull().orEmpty()
                log("shared connectivity: pm disable $c -> $r")
            }
            if (comps.isNotEmpty()) marker.writeText("1")
        }.onFailure { log("shared connectivity: ${it.message}") }
    }

    private fun disableBrokenComponents() {
        if (img.api !in 9..16) return
        val marker = File(paths.root, "data/.aemu-components-disabled2")
        if (marker.isFile) return
        val list = listOf(
            "com.google.android.location/com.google.android.location.NetworkLocationService",
            "com.google.android.location/com.google.android.location.internal.server.NetworkLocationService",
            "com.google.android.apps.maps/com.google.android.location.internal.server.NetworkLocationService",
            "com.google.android.apps.maps/com.google.android.location.NetworkLocationService",
        )
        // PATH of 2.2–4.x starts with /sbin: the pm script's "app_process" is then looked up there and qemu gives up
        // Glass needs the "network" provider (settings' NewTimeZoneService requests it at boot and dies without it)
        val glass = GlassLocationPolicy.isGlass(img.name, img.model, File(paths.root, "system/app/GlassBluetooth.apk").isFile ||
            File(paths.root, "system/.aemu-parked/system#app#GlassBluetooth.apk").isFile)
        for (c in list) if (!GlassLocationPolicy.keepEnabled(c, glass)) runCatching { guestRunner.run(listOf("/system/bin/sh", "-c", "export PATH=/system/bin:/system/xbin:\$PATH; pm disable $c"), 120_000) }
        runCatching { marker.writeText("1") }
    }

    /** qemu maps a guest path into the tree only if the file exists there, so the shim's request file is pre-made */
    private val power: File get() = File(paths.root, "dev/aemu_power")

    private fun watchdog() {
        runCatching { power.writeText(""); power.setWritable(true, false) }
        // 7.0+: the guest deletes the host-path alias of the root that the linker stats at start-up (see TreeFixer);
        // a program started without it aborts, so it is checked far more often than the supervision loop below
        if (img.api >= 24) Thread({
            val fixer = TreeFixer(ctx, paths, img, ::log)
            while (!stopping) {
                runCatching { fixer.ensureHostPathAlias() }
                try { Thread.sleep(200) } catch (_: InterruptedException) { break }
            }
        }, "host-path-alias").apply { isDaemon = true; start() }
        Thread({
            var restarts = HashMap<String, Int>()
            while (!stopping) {
                Thread.sleep(3000)
                if (power.length() > 0) { val v = runCatching { power.readText().trim() }.getOrDefault("reboot"); power.writeText(""); powerRequest(v) }
                if (img.api >= 14) runCatching { dns.ensure() }
                runCatching { checkBinderGuard() }
                runCatching { checkAudioTrackExhaustion() }
                val dead = synchronized(procs) { procs.filter { !it.value.isAlive }.toList() }
                for ((name, p) in dead) {
                    if (stopping) break
                    // Consume this exact dead instance before spawning a replacement. Removing
                    // by name after restartZygote() erased the newly started zygote from supervision.
                    if (!synchronized(procs) { procs.remove(name, p) }) continue
                    val code = runCatching { p.exitValue() }.getOrDefault(-1)
                    if (name in setOf("zygote", "surfaceflinger", "mediaserver")) noteBoot.interrupted()
                    // a clean exit (code 0) is the normal end of the animation; anything else is a crash or a kill
                    if (name == "bootanim" && code != 0) checkDeadBootAnimLayer(code)
                    if (name == "zygote" || name == "zygote_secondary") {
                        // which init sockets are still on disk when a zygote dies (system_server's connect to one of them
                        // can fail with ENOENT at boot completion): name, type, size, last change
                        runCatching {
                            val d = File(paths.root, "dev/socket")
                            val rows = d.listFiles()?.sortedBy { it.name }?.joinToString("; ") { f ->
                                val st = runCatching { android.system.Os.lstat(f.path) }.getOrNull()
                                val kind = if (st == null) "?" else when (st.st_mode and 0xF000) { 0xC000 -> "sock"; 0x8000 -> "file"; 0xA000 -> "link"; else -> "other" }
                                "${f.name}[$kind ${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(f.lastModified()))}]"
                            }
                            log("dev/socket when $name exited (code $code): ${rows ?: "directory missing"}")
                        }
                        // app_process leaves with 0 when ZygoteInit.main ended in an uncaught Java exception (AndroidRuntime::start
                        // returns normally after it), so "code 0" here means "see the zygote log", not "a clean exit"
                        if (code == 0) log("zygote: exit code 0 is how app_process ends after an uncaught exception in ZygoteInit; the cause is in the guest log (zygote.log), e.g. NoClassDefFoundError = a jar missing from BOOTCLASSPATH")
                        // 2.x with "Phone GPU" off: the firmware's software renderer (pixelflinger, libGLES_android.so) crashes
                        // under qemu inside SurfaceFlinger, which lives in system_server, so zygote dies with 137 on every boot
                        // and the loop never ends. The GL bridge is the working path: switch it on and restart the VM once.
                        if (state != State.FAILED && engine == Engine.GB && !settings.gpu && softwareGlCrashed() &&
                            swGlFallbackStarted.compareAndSet(false, true)) {
                            log("✖ software renderer (libGLES_android.so) crashed in SurfaceFlinger; turning the Phone GPU bridge on and restarting the VM")
                            ImageStore.update(ctx, img.id) { it.copy(settings = it.settings.copy(gpu = true)) }
                            onPower?.invoke(true, "")
                            continue
                        }
                        // Glass 4.4 first boot: IMMS fails without a selected IME; settings.db now exists, so seed it and boot again once
                        if (state != State.FAILED && !everBooted && !imeRetried && guestLogHas(GlassImePolicy.FAILURE_MARK)) {
                            imeRetried = true
                            if (TreeFixer(ctx, paths, img, ::log).seedDefaultIme()) {
                                log("✖ system_server failed in InputMethodManagerService, default input method set, starting the system again")
                                restartZygote()
                                continue
                            }
                        }
                        // system_server's GC found a null class pointer and aborted (the boot image has no read barrier but the runtime
                        // runs CC, see BootImageGc). Which GC trips on it is a matter of timing, so a second boot usually gets further.
                        val heapAbort = code == 137 && guestLogHas("GC tried to mark invalid reference", 3_000_000L)
                        if (state != State.FAILED && !everBooted && heapAbort && heapAbortRetries < 2) {
                            heapAbortRetries++
                            log("✖ system_server aborted: the garbage collector met a corrupt heap (boot image without read barrier); starting the system again ($heapAbortRetries/2)")
                            restartZygote()
                            continue
                        }
                        // Added for AEmulator Plus (2026-11-30): system_server's main looper met IllegalStateException("Service without Chimera
                        // impl") from Play services' geofence provider proxy (GeofenceProxy catches nothing) and ended; zygote's 137 is the
                        // end of that chain. The class that answers the geofence action is switched off, then the system starts once more.
                        if (state != State.FAILED && code == 137 && !geofenceRetried &&
                            guestLogHas(GeofenceProviderPolicy.CRASH_MARK, 1_000_000L) && guestLogHas(GeofenceProviderPolicy.CRASH_FRAME, 1_000_000L)) {
                            geofenceRetried = true
                            val text = guestLogText(1_000_000L)
                            if (GeofenceProviderPolicy.crashed(text) && TreeFixer(ctx, paths, img, ::log).disableGeofenceProvider(text)) {
                                log("✖ system_server died in GeofenceProxy (Play services has no Chimera module for the geofence provider); the provider is switched off, starting the system again")
                                restartZygote()
                                continue
                            }
                        }
                        if (state != State.FAILED && bootDoneAt == 0L && !(everBooted && zygoteRestarts < 6)) {
                            failure = if (name != "zygote") Msg("$name exited (code $code)" + if (code == 137) " — killed: the phone ran out of memory, or system_server died and took zygote with it (see the guest log)" else "")
                                else if (code == 137) Msg("zygote exited (code $code) — SIGKILL (cause not established)", R.string.vmfail_zygote_exited_sigkill, code)
                                else Msg("zygote exited (code $code)", R.string.vmfail_zygote_exited, code)
                            // zygote kills itself with SIGKILL when system_server dies, so 137 is only the end of the chain
                            if (heapAbort)
                                failure = Msg("system_server aborted: its garbage collector found a corrupt heap (GC tried to mark invalid reference). This firmware's boot image was built without a read barrier but the guest runs the concurrent-copying collector; zygote exited with 137 as a result. See the first \"Runtime aborting\" in the guest log")
                            if (code == 137 && guestLogHas("Required services extension package is missing"))
                                failure = Msg("system_server died in PackageManagerService: the services extension package (ExtServices) was not installed" +
                                    if (guestLogHas("errorCode=-113")) " because its native libraries match none of the guest's ABIs (INSTALL_FAILED_NO_MATCHING_ABIS); see ro.product.cpu.abilist in the props lines of this log" else "; see the PackageManager lines of the guest log")
                            if (code == 137 && guestLogHas("Failure starting system services"))
                                failure = Msg("system_server failed to start its services (zygote exited with 137 as a result); see the first BOOT FAILURE in the guest log", R.string.vmfail_system_server_services)
                            // Added for AEmulator Plus (2026-11-17): Android 17 boards declare consumerir in the ODM; the board's IR HAL cannot
                            // register here, ConsumerIrService throws and system_server ends (this is the more precise account of the line above)
                            if (code == 137 && guestLogHas("FEATURE_CONSUMER_IR present, but no IR HAL loaded"))
                                failure = Msg("system_server died in ConsumerIrService: the firmware declares android.hardware.consumerir but its IR HAL (android.hardware.ir-service) cannot register here, so zygote exited with 137; see the \"ir:\" lines of this log")
                            // Added for AEmulator Plus (2026-11-30): the retry above did not apply (or the crash came back)
                            if (code == 137 && guestLogHas(GeofenceProviderPolicy.CRASH_MARK, 1_000_000L) && guestLogHas(GeofenceProviderPolicy.CRASH_FRAME, 1_000_000L))
                                failure = Msg("system_server died in GeofenceProxy: Play services answered the geofence provider with \"Service without Chimera impl\", so zygote exited with 137; see \"geofence provider:\" lines of this log")
                            if (code == 137 && guestLogHas("IKeystoreService"))
                                failure = Msg("system_server died because the keystore service does not exist (no keymaster HAL registered); see the \"keymaster:\" lines of this log")
                            if (code == 137 && guestLogHas("IBatteryPropertiesRegistrar.registerListener")) {
                                // registered but not found by system_server, or never registered? record what the guest says now
                                runCatching {
                                    val r = guestRunner.run(listOf("/system/bin/service", "check", "batteryproperties"), 8_000).second
                                    log("healthd: after the failure, service check batteryproperties -> \"${r.lines().map { it.trim() }.lastOrNull { it.isNotEmpty() && !it.startsWith("WARNING: linker") }.orEmpty().take(160)}\"")
                                }
                            }
                            if (code == 137 && guestLogHas("IBatteryPropertiesRegistrar.registerListener"))
                                failure = Msg("system_server cannot start: healthd did not register the \"batteryproperties\" service (BatteryService got null); see the healthd log in the VM log folder", R.string.vmfail_system_server_healthd)
                            if (code == 137 && guestLogHas("No original dex files found"))
                                failure = Msg("system_server cannot start: the precompiled code of the framework (system/framework/oat) is missing from this container — import the firmware again", R.string.vmfail_system_server_oat_missing)
                            // system_server's last act of the boot is to tell both zygotes "--boot-completed"; when the connect to a
                            // zygote socket fails (ENOENT: the socket file is gone from the guest's dev/socket) it throws
                            // "Failed to inform zygote of boot_completed" on the android.display thread, dies, and zygote follows with 137
                            if (code == 137 && guestLogHas("Failed to inform zygote of boot_completed"))
                                failure = Msg("system_server died at the end of the boot: its connect to a zygote socket failed with ENOENT (\"Failed to inform zygote of boot_completed\") although the socket files exist, so the boot finished but the system was killed; zygote exited with 137 as a result. Run with strace on to see which path the connect used")
                            if (code == 137 && guestLogHas("WiFi display was requested, but there is no WiFi Direct feature"))
                                failure = Msg("system_server died in WifiDisplayAdapter: WiFi display is enabled by the firmware but android.hardware.wifi.direct is not declared (zygote exited with 137 as a result)")
                            log("✖ $failure"); setState(State.FAILED)
                        } else if (plannedRestart) {
                            plannedRestart = false
                            killZygoteChildren()
                            TreeFixer(ctx, paths, img, ::log).noScreenSleep()
                            restartZygote()
                        } else if (state != State.FAILED && (bootDoneAt > 0 || everBooted)) {
                            zygoteRestarts++
                            val now = System.currentTimeMillis()
                            zygoteCrashes.addLast(now)
                            while (zygoteCrashes.isNotEmpty() && zygoteCrashes.first() < now - 600_000) zygoteCrashes.removeFirst()
                            val recentCrashesIn1Min = zygoteCrashes.count { it >= now - 60_000 }
                            if (recentCrashesIn1Min >= 5 || zygoteCrashes.size > 6) {
                                failure = Msg("system keeps crashing: $name exited $recentCrashesIn1Min times in 1 min (${zygoteCrashes.size} times in 10 min, last code $code)")
                                log("✖ $failure"); setState(State.FAILED)
                            } else {
                                // (system_server's LockSettingsService thread died on KeyStore.state(): AssertionError(1) is what it throws
                                // when the keystore service answers getState with anything but NO_ERROR / LOCKED / UNINITIALIZED)
                                if (code == 137 && guestLogHas("android.security.KeyStore.state"))
                                    log("keymaster: system_server died in KeyStore.state(): the \"android.security.keystore\" service gave getState an answer " +
                                        "it does not know (the stand-in must say NO_ERROR; the real keystore needs the keymaster HAL, see the \"keymaster:\" lines)")
                                log("✖ $name crashed (code $code), restarting system ($zygoteRestarts)")
                                restartZygote()
                            }
                        }
                        continue
                    }
                    // aemu-bt / aemu-net died on a signal (SIGBUS 135, SIGSEGV 139, SIGABRT 134): start the same stub again, the
                    // second start finds the compiled jar already in place. A clean exit or a deliberate kill is left alone.
                    val stub = stubServices[name]
                    if (stub != null) {
                        val k = restarts.getOrDefault(name, 0)
                        if (code in 129..159 && code != 137 && code != 143 && k < 3) {
                            restarts[name] = k + 1
                            log("service $name crashed (code $code), restarting (${k + 1}/3)")
                            runCatching { startService(stub) }
                        }
                        continue
                    }
                    val n = restarts.getOrDefault(name, 0)
                    val svc = storedServices().firstOrNull { it.name == name }
                        ?: if (name.contains("-hal-") && n < 3) servicePlan().firstOrNull { it.name == name } else null
                    // The engine's composer ("hwcomposer-2-1") is not a "-hal-" service and nothing started it again: after its
                    // crash SurfaceFlinger (which aborts on the DEAD_OBJECT) waited for IComposer for ever. Start it again;
                    // SurfaceFlinger, restarted below, finds it.
                    if (engine == Engine.N64 && (name.startsWith("hwcomposer") || name.contains("graphics.composer")) &&
                        (code == 139 || code == 135 || code == 134) && n < 6) {
                        val composer = svc ?: servicePlan().firstOrNull { it.name == name }
                        if (composer != null) {
                            restarts[name] = n + 1
                            log("service $name crashed (code $code), restarting (${n + 1}/6)")
                            runCatching { startService(composer) }
                            continue
                        }
                    }
                    // init restarts surfaceflinger and then zygote ("onrestart restart zygote"); without that a
                    // crashed compositor leaves the last frame on screen forever
                    // The engine's SurfaceFlinger (AOSP) died during the boot: with a libgui whose BufferItem is laid out
                    // differently (Google Jamboard, Tegra) FramebufferSurface::nextBuffer reads a garbage slot out of the
                    // item on the very first frame. The firmware's own SurfaceFlinger goes with its own libgui: put it back.
                    // Modified for AEmulator Plus (2026-11-04): the swap only replaces two files. Everything else the tree fixer
                    // decides from "which SurfaceFlinger is this" (the gralloc/handle libraries, the graphics HAL set, the
                    // libgui side) is laid out at the start, so starting SurfaceFlinger again inside this boot ran the
                    // firmware's compositor against the engine's libraries and the fix only worked after the user started
                    // the VM by hand, with nothing on screen saying so. Restart the whole VM at once instead; the marker the
                    // swap leaves makes the tree fixer lay the tree out for the firmware's own SurfaceFlinger.
                    // Added for AEmulator Plus (2026-11-15): a build of 16 whose libui serves no HIDL mapper (aconfig flag
                    // require_gralloc4_or_newer) aborts before its first frame with "gralloc-mapper is missing". Seen, not guessed: only
                    // then the engine's gralloc5 is laid into the tree (TreeFixer, marker gralloc5) and the VM starts again at once, so
                    // firmware that works on the engine's mapper@2.0 is never touched.
                    if (name == "surfaceflinger" && code == 134 && bootDoneAt == 0L && engine == Engine.N64 && kernel == Kernel64.A16 &&
                        needsGralloc5()) {
                        if (restartForGralloc5.compareAndSet(false, true)) {
                            log("✖ surfaceflinger: no graphics mapper 4/5 (gralloc-mapper is missing), restarting the VM now with the engine's gralloc5")
                            onPower?.invoke(true, "")
                        }
                        continue
                    }
                    if (name == "surfaceflinger" && code == 139 && bootDoneAt == 0L && engine == Engine.N64 && useFirmwareSurfaceFlinger()) {
                        if (restartForFirmwareSurfaceFlinger.compareAndSet(false, true)) {
                            log("✖ surfaceflinger: restarting the VM now so the whole tree is set up for the firmware's own SurfaceFlinger")
                            onPower?.invoke(true, "")
                        }
                        continue
                    }
                    if (name == "surfaceflinger" && svc != null && bootDoneAt > 0 && n < 12) {
                        restarts[name] = n + 1
                        log("✖ surfaceflinger crashed (code $code), restarting it and the system (${n + 1}/12)")
                        runCatching { startService(svc) }
                        synchronized(procs) { procs["zygote"] }?.let { z -> pidOf(z)?.let { runCatching { AProcess.sendSignal(it, 9) } } }
                        continue
                    }
                    // родной audio_policy производителя может падать с нашим HAL — подменяем на AOSP
                    if (name == "mediaserver" && (code == 139 || code == 134) && n == 1) swapAudioPolicy()
                    // the AOSP stand-in crashed as well (different service ABI): keep the firmware's own policy for good
                    if (name == "mediaserver" && (code == 139 || code == 134) && n == 2) abandonAospPolicy()
                    // Modified for AEmulator Plus (2026-10-30): the firmware's own policy behind the wrapper (ROM mode) crashed as well
                    if (name == "mediaserver" && (code == 139 || code == 134) && n == 3) abandonRomPolicy()
                    // (init restarts every service that is not oneshot; a HAL that leaves when its only client, system_server, is
                    // restarted would otherwise keep the new system_server waiting for it forever)
                    val hal = name.contains("-hal-") && n < 3
                    if (svc != null && (svc.restart || name in ALWAYS_RESTART || hal) && code != 137 && code != 143 && n < 12) {
                        restarts[name] = n + 1
                        log("service $name crashed (code $code), restarting (${n + 1}/12)")
                        runCatching { startService(svc) }
                    }
                }
                if (pendingNote.isNotBlank() && !recoveryMode && !lowPowerBoot && !stopping) {
                    val healthy = synchronized(procs) {
                        listOf("zygote", "surfaceflinger").all { procs[it]?.isAlive == true }
                    }
                    if (noteBoot.ready(SystemClock.elapsedRealtime(), state == State.RUNNING, healthy)) {
                        runCatching {
                            val saved = ImageStore.update(ctx, img.id) { it.copy(oneTimeNote = "") }
                            if (saved != null) pendingNote = ""
                        }.onFailure { log("ROM note: could not save completion: ${it.message}") }
                    }
                }
            }
        }, "vm-watchdog").apply { isDaemon = true; start() }
    }

    /**
     * Ставит политику AOSP 4.3 за обёрткой: родная сохраняется, лишние потоки производителя
     * (Samsung: 0..14 против 0..9 в AOSP) обёртка сводит к MUSIC, чтобы AOSP-код не писал за массив.
     */
    private fun swapAudioPolicy(crashed: Boolean = false) {
        if (img.api < 16) return
        val f = File(paths.root, "system/lib/hw/audio_policy.default.so")
        val aosp = File(paths.root, "system/lib/libaemu_apaosp.so")
        val parked = File(paths.root, "system/.aemu-parked/system#lib#hw#audio_policy.default.so")
        val failedMark = File(paths.root, "system/.aemu-parked/audio-aosp-failed")
        // Modified for AEmulator Plus (2026-11-20): decided before the failed-marker below. An image that crashed under the old
        // stream-tail bug (mediaserver SIGSEGV pc=2) carries audio-aosp-failed, and that branch would keep it on the ROM-policy
        // wrapper instead of the firmware's own policy this build needs.
        // The previous stream-tail bug made mediaserver crash and triggered a
        // policy fallback. ZR's stock policy itself was not the origin of PC=2;
        // the AOSP fallback has a different service ABI and crashes at 0x98.
        val directTrack = AudioHalAbi.directTrackApi(img.api) && runCatching {
            AudioHalAbi.usesDirectTrackTail(File(paths.root, "system/lib/libnbaio.so").readBytes())
        }.getOrDefault(false)
        if (directTrack) {
            log("audio: CAF direct-track build, the AOSP policy stand-in is not used")
            if (parked.isFile) runCatching {
                parked.copyTo(f, overwrite = true) // retain saved stock binary
                log("audio: CAF direct-track, restored firmware audio policy")
            }.onFailure { log("audio: policy restore failed: ${it.message}") }
            return
        }
        if (failedMark.isFile) { // the AOSP stand-in already crashed on this firmware: never install it again
            // Modified for AEmulator Plus (2026-10-30): this used to put the firmware's own policy back on every boot, silently,
            // and nothing else was ever tried (mediaserver crashed 12 times in a row, in the policy's constructor). The wrapper
            // has a ROM mode for exactly this (the firmware's own policy behind it, binder thread pool started first):
            // use it, and only when that crashes too (abandonRomPolicy) fall back to the bare firmware policy.
            if (!File(paths.root, "system/.aemu-parked/audio-rom-failed").isFile && installRomPolicy()) return
            if (parked.isFile) runCatching { parked.copyTo(f, overwrite = true); aosp.delete(); File(paths.root, "system/lib/libaemu_approm.so").delete() }
                .onFailure { log("audio: cannot restore the firmware audio policy: ${it.message}") }
            return
        }
        // MediaTek: AudioPolicyService переделан (другие ops и слоты), политика AOSP в нём падает.
        // Родная политика MTK падала только из-за проверки DRVB, которую теперь снимает TreeFixer
        if (TreeFixer.isMtkPlatform(paths.root)) {
            if (parked.isFile) runCatching {
                parked.copyTo(f, overwrite = true); parked.delete(); aosp.delete()
                log("audio: MediaTek, restored stock audio_policy")
            }
            return
        }
        // the AOSP policy itself crashes in some vendors' audio services (Samsung 4.4: its first output is not found
        // right after it is added): after three more crashes in a row it is taken out again for good, and mediaserver
        // runs as it did before the swap
        val bad = File(paths.root, "system/.aemu-parked/audio_policy.aosp-bad")
        if (bad.isFile) { log("audio: the AOSP policy stand-in was taken out earlier (audio_policy.aosp-bad), the firmware's policy stays"); return }
        fun assetSize(n: String) = runCatching { EngineAssets.size(ctx, "engines/kk/$n") }.getOrDefault(-1L)
        if (aosp.length() == assetSize("audio_policy.default.so") && f.length() == assetSize("audio_policy.wrap.so")) {
            fixAospPolicyLibc(aosp) // a stand-in installed by an earlier build may still name helpers this libc lacks
            if (!crashed) return
            runCatching {
                bad.parentFile?.mkdirs(); bad.writeText("")
                aosp.delete()
                if (parked.isFile) { parked.copyTo(f, overwrite = true); parked.delete() } else f.delete()
                log("audio: the AOSP audio_policy crashes here too, removed it")
            }
            return
        }
        runCatching {
            parked.parentFile?.mkdirs()
            if (!parked.isFile && f.isFile) f.copyTo(parked, overwrite = true)
            EngineAssets.open(ctx, "engines/kk/audio_policy.default.so").use { i -> aosp.outputStream().use { o -> i.copyTo(o) } }
            EngineAssets.open(ctx, "engines/kk/audio_policy.wrap.so").use { i -> f.outputStream().use { o -> i.copyTo(o) } }
            fixAospPolicyLibc(aosp)
            log("audio: firmware audio_policy crashes, installed AOSP one (stock kept)")
        }.onFailure { log("audio: cannot install the AOSP policy stand-in: ${it.message}") }
    }

    /**
     * The AOSP policy stand-in is built for a newer libc than Android 4.1 has (no __strlen_chk): its linker then refuses
     * the library, the wrapper answers -EINVAL and the whole audio service is left without a policy (see ElfAlias).
     * References to fortify helpers this firmware's libc lacks are pointed at the plain functions, and whatever else is
     * still unresolved is logged so the next missing symbol is named in the log instead of found by trial.
     */
    private fun fixAospPolicyLibc(aosp: File) {
        runCatching {
            val libc = File(paths.root, "system/lib/libc.so")
            if (!aosp.isFile || !libc.isFile) return@runCatching
            var bytes = aosp.readBytes()
            val fixed = ElfAlias.aliasMissing(bytes, libc.readBytes())
            if (fixed != null) {
                aosp.writeBytes(fixed.bytes)
                bytes = fixed.bytes
                log("audio: AOSP policy stand-in pointed at plain functions this libc has (${fixed.renamed.joinToString()})")
            }
            val left = ElfAlias.unresolved(bytes, File(paths.root, "system/lib"))
            if (left.isNotEmpty()) log("audio: AOSP policy stand-in still has symbols this firmware does not define: ${left.take(12).joinToString()}")
        }.onFailure { log("audio: AOSP policy libc check failed: ${it.message}") }
    }

    /**
     * Puts the firmware's own SurfaceFlinger (set aside when the engine's was installed) back and remembers that the
     * engine's does not work with this firmware's libgui (see TreeFixer: the marker keeps it from being replaced again).
     * False when that was already done or there is nothing to put back.
     */
    private val restartForFirmwareSurfaceFlinger = java.util.concurrent.atomic.AtomicBoolean(false)
    private val restartForGralloc5 = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Added for AEmulator Plus (2026-11-15). True once, when SurfaceFlinger's own log says it died for want of a graphics mapper and the
     * engine's gralloc5 is not yet in the tree: leaves the marker the tree fixer lays the layer out for. False when the marker is
     * already there (the mapper is served and something else is wrong) or the log says something else.
     */
    private fun needsGralloc5(): Boolean {
        val dir = File(paths.root, "system/.aemu-parked")
        val marker = File(dir, "gralloc5")
        if (marker.exists()) { log("surfaceflinger: aborted without a mapper although the engine's gralloc5 is in use; nothing left to try"); return false }
        val said = runCatching {
            val f = File(paths.bin, "surfaceflinger.log")
            val t = f.readText(Charsets.ISO_8859_1)
            t.substring(maxOf(0, t.length - 65536)).contains("gralloc-mapper is missing")
        }.getOrDefault(false)
        if (!said) return false
        return runCatching { dir.mkdirs(); marker.writeText("1"); true }.getOrElse { log("gralloc5: marker not written: ${it.message}"); false }
    }

    private fun useFirmwareSurfaceFlinger(): Boolean {
        val dir = File(paths.root, "system/.aemu-parked")
        val marker = File(dir, "firmware-sf")
        if (marker.exists()) {
            log("surfaceflinger: crashed on the first frame although the firmware's own SurfaceFlinger is already in use; nothing left to swap")
            return false
        }
        val pairs = listOf("system#bin#surfaceflinger" to "system/bin/surfaceflinger",
            "system#lib64#libsurfaceflinger.so" to "system/lib64/libsurfaceflinger.so")
        val missing = pairs.filter { !File(dir, it.first).isFile }.map { it.first }
        if (missing.isNotEmpty()) {
            log("surfaceflinger: crashed on the first frame, but the firmware's own copy was not kept aside (missing: ${missing.joinToString()}); cannot swap")
            return false
        }
        return runCatching {
            for ((parked, live) in pairs) {
                val dst = File(paths.root, live)
                dst.delete()
                if (!File(dir, parked).renameTo(dst)) File(dir, parked).copyTo(dst, overwrite = true)
                dst.setReadable(true, false); dst.setExecutable(true, false)
            }
            marker.writeText("1")
            log("surfaceflinger: the engine's build crashed on the first frame (libgui mismatch), the firmware's own SurfaceFlinger takes over")
            true
        }.getOrElse { log("surfaceflinger: cannot put the firmware's own back: ${it.message}"); false }
    }

    /** Puts the firmware's own audio policy back and remembers that the AOSP stand-in does not work here. */
    private fun abandonAospPolicy() {
        val f = File(paths.root, "system/lib/hw/audio_policy.default.so")
        val aosp = File(paths.root, "system/lib/libaemu_apaosp.so")
        val parked = File(paths.root, "system/.aemu-parked/system#lib#hw#audio_policy.default.so")
        if (!parked.isFile || !aosp.isFile) return
        runCatching {
            parked.copyTo(f, overwrite = true)
            aosp.delete()
            File(paths.root, "system/.aemu-parked/audio-aosp-failed").writeText("1")
            log("audio: AOSP policy crashed too, restored the firmware's own audio policy")
        }.onFailure { log("audio: cannot restore firmware audio policy: ${it.message}") }
        // Modified for AEmulator Plus (2026-10-30): the next start runs the firmware's policy behind the wrapper's ROM mode
        installRomPolicy()
    }

    /**
     * Added for AEmulator Plus, 2026-10-30. Runs the firmware's own audio policy behind the engine's wrapper in ROM mode:
     * the firmware's library goes to /system/lib/libaemu_approm.so (the name the wrapper dlopen()s first, see
     * native/apwrap/apwrap.c) and the wrapper becomes hw/audio_policy.default.so. In that mode every slot goes straight to
     * the firmware's policy, but the binder thread pool is started before the policy's constructor runs: the policy
     * calls AudioFlinger of the same process (binderd hands a process its own service as a proxy) while it builds its
     * outputs, and without a pool thread to answer those calls the constructor works on half-initialised state.
     * Nothing installed this file before: ROM mode was never reached, and a firmware whose policy crashes in its
     * constructor (Samsung GT-I8260 4.1.2: SIGSEGV in audio_policy.default.so +0x9d98, NULL object, every start, 12 restarts)
     * was left with the bare firmware policy for good. Returns true when the wrapper is in place.
     */
    private fun installRomPolicy(): Boolean {
        val dir = File(paths.root, "system/.aemu-parked")
        val f = File(paths.root, "system/lib/hw/audio_policy.default.so")
        val parked = File(dir, "system#lib#hw#audio_policy.default.so")
        val approm = File(paths.root, "system/lib/libaemu_approm.so")
        val marker = File(dir, "audio-rom-wrap")
        return runCatching {
            val wrapSize = runCatching { EngineAssets.size(ctx, "engines/kk/audio_policy.wrap.so") }.getOrDefault(-1L)
            if (wrapSize <= 0) error("the engine has no audio_policy.wrap.so")
            dir.mkdirs()
            // the firmware's own library: the parked copy, or the live file when nothing was parked yet and it is not the wrapper
            if (!parked.isFile) {
                if (f.isFile && f.length() != wrapSize) f.copyTo(parked, overwrite = true)
                else error("no firmware audio policy to run")
            }
            if (marker.isFile && f.length() == wrapSize && approm.isFile && approm.length() == parked.length()) return@runCatching true
            parked.copyTo(approm, overwrite = true)
            approm.setReadable(true, false); approm.setExecutable(true, false)
            EngineAssets.open(ctx, "engines/kk/audio_policy.wrap.so").use { i -> f.outputStream().use { o -> i.copyTo(o) } }
            f.setReadable(true, false); f.setExecutable(true, false)
            File(paths.root, "system/lib/libaemu_apaosp.so").delete()
            marker.writeText("1")
            log("audio: firmware audio policy runs behind the engine wrapper (binder thread pool started before the policy)")
            true
        }.getOrElse { log("audio: cannot put the firmware audio policy behind the wrapper: ${it.message}"); false }
    }

    /** The wrapper's ROM mode crashed too: the bare firmware policy goes back for good, and the reason is in the log. */
    private fun abandonRomPolicy() {
        val dir = File(paths.root, "system/.aemu-parked")
        if (!File(dir, "audio-rom-wrap").isFile) return
        val f = File(paths.root, "system/lib/hw/audio_policy.default.so")
        val parked = File(dir, "system#lib#hw#audio_policy.default.so")
        runCatching {
            if (parked.isFile) parked.copyTo(f, overwrite = true)
            File(paths.root, "system/lib/libaemu_approm.so").delete()
            File(dir, "audio-rom-wrap").delete()
            File(dir, "audio-rom-failed").writeText("1")
            log("audio: the firmware policy crashed behind the wrapper as well, its own library is back (no wrapper, no AOSP stand-in)")
        }.onFailure { log("audio: cannot take the policy wrapper out: ${it.message}") }
    }

    private val bootAnimCheckRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var bootAnimFixes = 0

    /**
     * bootanim died abnormally. If SurfaceFlinger still keeps its layer on top once the system is up (the dead
     * client's layer is never reaped here), the screen stays black on top of the real UI. Restart SurfaceFlinger
     * and the system through the usual crash path of the watchdog, which drops that layer.
     */
    private fun checkDeadBootAnimLayer(code: Int) {
        if (!bootAnimCheckRunning.compareAndSet(false, true)) return
        log("boot animation died (code $code), will check the top SurfaceFlinger layer after boot")
        Thread({
            try {
                while (!stopping && bootAnimFixes < 2) {
                    // while booting the animation layer is legitimately on top
                    if (!waitFor("boot completion (bootanim check)", 300_000) { bootDoneAt != 0L }) return@Thread
                    Thread.sleep(5000)
                    if (stopping) return@Thread
                    val (_, dump) = guestRunner.run(listOf("/system/bin/sh", "-c",
                        "export PATH=/system/bin:/system/xbin:\$PATH; dumpsys SurfaceFlinger"), 30_000)
                    val layers = BootAnimLayer.layers(dump)
                    if (layers.isEmpty() || !BootAnimLayer.isBootAnim(layers.last().name)) {
                        log("boot animation died, top layer is ${layers.lastOrNull()?.name ?: "unknown"}: nothing to fix")
                        return@Thread
                    }
                    // SurfaceFlinger lists hidden, transparent and buffer-less layers too: last in the list is not the same as
                    // seen. Only a layer that SurfaceFlinger really draws can hide the UI; the rest is harmless.
                    val top = layers.last()
                    val cov = BootAnimLayer.coverage(top)
                    val excerpt = top.detail.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" | ").take(700)
                    if (cov.covers == false) {
                        log("boot animation died, it is the last layer in the list but is not drawn (${cov.reason}): nothing to fix. $excerpt")
                        return@Thread
                    }
                    log("boot animation layer details: ${cov.reason}. $excerpt")
                    bootAnimFixes++
                    log("✖ dead boot animation is still the top layer, restarting SurfaceFlinger ($bootAnimFixes/2)")
                    val sf = synchronized(procs) { procs["surfaceflinger"] }
                    val pid = sf?.let { pidOf(it) }
                    if (pid == null) { log("surfaceflinger is not running, cannot restart it"); return@Thread }
                    // the watchdog sees it die, starts it again and restarts zygote
                    runCatching { AProcess.sendSignal(pid, 9) }
                    Thread.sleep(10_000) // let the watchdog reset bootDoneAt before waiting for the next boot
                }
            } catch (_: InterruptedException) {
            } finally { bootAnimCheckRunning.set(false) }
        }, "bootanim-layer-check").apply { isDaemon = true; start() }
    }
    @Volatile private var plannedRestart = false
    private var wizardSkipped = false

    /** Set by the screen: destroys the view's Surface and creates a new one (a new native window). */
    @Volatile var resurface: (() -> Unit)? = null

    /**
     * The in-app GPU bridge (API < 21) holds one EGL window surface on the app's native window, made for the guest's
     * system_server. When that process is SIGKILLed (planned first-boot restart, crash) the surface stays alive in the
     * bridge, the window is still connected, and the next system_server cannot create its own on it (EGL_BAD_ALLOC
     * 0x3003 in glbridge.log: "window did not accept the surface"): the screen stays black. Handing the bridge the
     * same Surface again changes nothing (same native window), so the view's Surface itself is recreated: the bridge
     * gets a different native window and drops the old one.
     */
    private fun reseatGlSurface() {
        if (!glInApp) return
        val cycle = resurface ?: return
        val old = surface
        runCatching {
            cycle()
            val end = SystemClock.elapsedRealtime() + 4_000
            while (SystemClock.elapsedRealtime() < end && (surface == null || surface === old)) Thread.sleep(50)
            log("GPU bridge: screen surface recreated before the system restarts (${if (surface != null && surface !== old) "ok" else "no new surface"})")
        }
    }

    private fun restartZygote() {
        val zs = if (legacyFw) storedServices().filter { it.name == "zygote" || it.name == "zygote_secondary" } else zygoteServices()
        val z = zs.firstOrNull { it.name == "zygote" } ?: return
        val others = zs.filter { it.name != "zygote" }
        if (img.api >= 24) runCatching { TreeFixer(ctx, paths, img, ::log).ensureHostPathAlias() }
        bootDoneAt = 0
        removeTrebleSpoof()
        setState(State.BOOTING)
        reseatGlSurface()
        // the other zygotes are taken out of supervision before they are killed with the children (killZygoteChildren): a dead
        // zygote_secondary found by the watchdog would count as one more crash of the system
        for (o in others) synchronized(procs) { procs.remove(o.name) }?.let { runCatching { it.destroyForcibly() } }
        for (sv in zs) paths.socket(sv.name).delete()
        paths.socket("zygote").delete()
        paths.socket("zygote_secondary").delete()
        // на настоящем ядре дети зиготы гибнут вместе с system_server; здесь они остаются жить и
        // держат ссылки на мёртвые службы (телефония отказывает новому system_server в правах)
        val n = killZygoteChildren()
        if (n > 0) log("killed apps of previous zygote: $n")
        if (img.arch == GuestArch.ARM && BroadcomGpu.v3dFirmware(paths.root) && BroadcomGpu.resetPoolHeader(paths.root)) log("gememalloc: pool allocator reset for the new system")
        // healthd keeps the battery listener of the dead system_server and stops answering the new one:
        // BatteryService.onStart then blocks in registerListener forever
        servicePlan().firstOrNull { it.name == "healthd" }?.let { h ->
            synchronized(procs) { procs.remove("healthd") }?.let { runCatching { it.destroyForcibly() } }
            runCatching { startService(h) }
        }
        // Zygisk: the daemon counts zygote restarts and takes itself out of the zygote after 3 crashes (init's "onrestart exec magisk --zygote-restart")
        if (magiskOn) runCatching { log("magisk: zygote-restart -> ${magiskExec("--zygote-restart", 10_000)}") }
        runCatching { startService(z) }
        watchLegacyBoot()   // (a pre-1.0 build never reports boot completion by itself)
        for (z2 in others) {
            synchronized(procs) { procs.remove(z2.name) }?.let { runCatching { it.destroyForcibly() } }
            runCatching { startService(z2) }
        }
    }

    private fun guestLogText(window: Long): String = runCatching {
        val f = File(paths.root, "dev/log/main")
        val len = f.length()
        java.io.RandomAccessFile(f, "r").use { r ->
            val n = minOf(len, window).toInt(); r.seek(len - n)
            val b = ByteArray(n); r.readFully(b)
            String(b, Charsets.ISO_8859_1)
        }
    }.getOrDefault("")

    private fun guestLogHas(text: String, window: Long = 400_000L): Boolean = runCatching {
        val f = File(paths.root, "dev/log/main")
        val len = f.length()
        java.io.RandomAccessFile(f, "r").use { r ->
            val n = minOf(len, window).toInt(); r.seek(len - n)
            val b = ByteArray(n); r.readFully(b)
            String(b, Charsets.ISO_8859_1).contains(text)
        }
    }.getOrDefault(false)

    private fun killZygoteChildren(): Int {
        val marker = "/images/${img.id}/"
        var n = 0
        File("/proc").listFiles()?.forEach { d ->
            val pid = d.name.toIntOrNull() ?: return@forEach
            val cmd = runCatching { String(File(d, "cmdline").readBytes(), Charsets.ISO_8859_1) }.getOrNull() ?: return@forEach
            // app_process с aemu-stubs.jar — наша заглушка bluetooth_manager, не приложение зиготы
            if (cmd.contains(marker) && cmd.contains("/system/bin/app_process") && !cmd.contains("aemu-stubs.jar") && !cmd.contains("aemu-bt.jar") && !cmd.contains(WifiEmu.JAR_NAME) && !cmd.contains(NfcEmu.JAR_NAME) && !cmd.contains("aemu-sensorhub.jar")) {
                runCatching { AProcess.sendSignal(pid, 9) }; n++
            } else if (isMagiskDaemon(cmd)) {
                // Added for AEmulator Plus (2026-11-28): magiskd daemonizes (its parent is init), carries the root in its environment
                // and so looked like a leftover of the dead zygote: every zygote restart killed it, and then "magisk --zygote-restart",
                // --boot-complete and every su answered "Cannot connect to daemon". On a real device the daemon is not in the zygote's
                // process group and outlives it (so do the daemons the modules start, which are left alone below the same way).
            } else if (orphanOfThisImage(d)) {
                // 7.0+: a zygote child rewrites its whole command line ("system_server"), so the path is gone from it;
                // what is left of a dead zygote is known by the root in its environment and by having no parent
                runCatching { AProcess.sendSignal(pid, 9) }; n++
            }
        }
        return n
    }

    /** Magisk's daemon (or its stage processes): a program of the magisk tmpfs, never an app (an app's command line is its package name). */
    private fun isMagiskDaemon(cmd: String): Boolean {
        val argv0 = cmd.substringBefore(0.toChar())
        val base = argv0.substringAfterLast('/')
        return base in setOf("magisk", "magiskd", "magisk64", "magisk32", "magiskinit") ||
            argv0.startsWith("/${MagiskCore.TMP}/") || argv0.startsWith("/sbin/magisk")
    }

    /** a guest program of this image whose parent has exited (init of the host adopted it) */
    private fun orphanOfThisImage(proc: File): Boolean {
        val status = runCatching { File(proc, "status").readLines() }.getOrNull() ?: return false
        if (status.none { it.startsWith("PPid:") && it.substringAfter(':').trim() == "1" }) return false
        val env = runCatching { String(File(proc, "environ").readBytes(), Charsets.ISO_8859_1) }.getOrNull() ?: return false
        return env.split(0.toChar()).any { it == "AEMU64_ROOT=${paths.root.absolutePath}" || it == "AEMU64_ROOT=${paths.root.canonicalPath}" }
    }

    // ------------------------------------------------------------------ остановка

    /**
     * Runs one teardown step on its own thread and gives up on it after [timeoutMs]: a component that hangs (a FIFO
     * nobody reads, a native call) must not keep the whole VM on "stopping system" forever.
     */
    private fun step(name: String, timeoutMs: Long = 4_000, action: () -> Unit) {
        val t = Thread({ runCatching { action() }.onFailure { log("stop: $name failed: $it") } }, "stop-$name").apply { isDaemon = true; start() }
        t.join(timeoutMs)
        if (t.isAlive) log("stop: $name did not finish in ${timeoutMs / 1000} s, skipped")
    }

    fun stop() {
        if (state == State.STOPPED) return
        stopping = true
        setState(State.STOPPING)
        log("stopping system")
        try {
            step("vibration") { vibration.stop() }
            step("battery", 8_000) { battery.stop() }
            step("folderShare", 8_000) { folderShare?.stop(); folderShare = null }
            step("camera") { camera.stop() }
            step("microphone") { microphone.stop() }
            step("bluetooth") { bluetooth.stop() }
            step("nfc") { nfc.stop() }
            step("gps") { gps.stop() }
            step("motion") { motion.stop() }
            step("sync", 8_000) { guestRunner.run(listOf("/system/bin/sync"), 5_000) }
            step("legacyBootWatch") { stopLegacyBootWatch() }
            step("kill") { killAll() }
            step("adb") { adb.stop() }
            setAdbd(false)
            step("props") { props.stop() }
            step("zygoteCompat") { zygoteCompat.stop() }
            step("tombstonedTrace") { tombstonedTrace.stop() }
            step("input") { input.stop() }
            step("frames") { frames.stop() }
            step("ril") { ril.stop(); secondaryRil?.stop() }
            step("vold") { vold.stop() }
            step("audio") { audio.stop() }
            step("net") { net.stop() }
            step("netdebug") { netDebug.stop(); dns.debugger = null }
            step("dns") { dns.stop() }
            step("events") { events.stop() }
            step("logd") { logd.stop() }
            step("lights") { lights.stop() }
            step("sensors") { sensors.stop() }
            step("mic") { mic.stop() }
            step("cameraFeed") { cameraFeed.stop() }
            step("gl") { GlHost.stop() }
            step("vk") { if (vkBridge) VulkanBridge.stop(); vkBridge = false }
            step("stubs") { extraStubs.forEach { it.stop() }; extraStubs.clear() }
            step("lmk") { lmk?.stop(); lmk = null }
        } finally {
            runCatching { Keeper.release(ctx) }
            setState(State.STOPPED)
        }
    }

    private fun killAll() {
        val list = synchronized(procs) { procs.values.toList() }
        for (g in pgids) runCatching { android.system.Os.kill(-g, android.system.OsConstants.SIGKILL) }
        list.forEach { runCatching { it.destroyForcibly() } }
        synchronized(procs) { procs.clear() }
        pgids.clear()
        killLeftovers()
    }

    /**
     * Добивает процессы гостя, оставшиеся от прошлых запусков (qemu, binderd, dhdrun).
     * Modified for AEmulator Plus (2026-11-09): only this machine's own. Other machines run at the same time in their own
     * processes and must be left alone: a process counts if its command line or its AEMU64_ROOT is this machine's
     * directory, or if it is this slot's :binder / :gl helper.
     */
    fun killLeftovers(): Int {
        val mine = AProcess.myPid()
        val marker = "/images/${img.id}/"
        val roots = setOf("AEMU64_ROOT=${paths.root.absolutePath}", "AEMU64_ROOT=${paths.root.canonicalPath}")
        val helpers = setOf(VmSlots.binderProcessName(ctx, slot), VmSlots.glProcessName(ctx, slot))
        var n = 0
        File("/proc").listFiles()?.forEach { d ->
            val pid = d.name.toIntOrNull() ?: return@forEach
            if (pid == mine) return@forEach
            val cmd = runCatching { String(File(d, "cmdline").readBytes(), Charsets.ISO_8859_1).replace('\u0000', ' ') }.getOrNull() ?: return@forEach
            val helper = cmd.trim() in helpers
            val engine = cmd.contains("libaemu64") || cmd.contains("libbinderd64") ||
                (cmd.contains("/images/") && (cmd.contains("libqemu") || cmd.contains("libbinderd") || cmd.contains("libdhdrun") || cmd.contains("libglserverd")))
            val ours = helper || (engine && (cmd.contains(marker) || runCatching {
                String(File(d, "environ").readBytes(), Charsets.ISO_8859_1).split(0.toChar()).any { it in roots }
            }.getOrDefault(false)))
            if (ours) { runCatching { AProcess.sendSignal(pid, 9) }; n++ }
        }
        if (n > 0) log("cleaned up processes from previous run: $n")
        return n
    }

    // ------------------------------------------------------------------ служебное

    fun bootSeconds(): Long = if (bootAt == 0L) 0 else ((if (bootDoneAt > 0) bootDoneAt else System.currentTimeMillis()) - bootAt) / 1000

    /**
     * One-shot `sh -c` in the guest. Same setup as the adb shell: /system/bin first in PATH and shell functions for
     * script tools (am, pm, content, settings...), because qemu cannot exec a script directly and sh then reports
     * "<tool>: not found".
     */
    fun guestShell(cmd: String, timeoutMs: Long = 60_000): String {
        if (engine == Engine.N64) return guestRunner.run(listOf("/system/bin/sh", "-c", shellPrefix + cmd), timeoutMs).second
        val r = guestRunner
        val path = GuestRunner.shellPath(r.env()["PATH"])
        // Modified for AEmulator Plus (2026-11-18): the 32-bit engines ran the firmware's tools through plain `sh <script>`
        // only (scriptFns). Those tools (pm, am, settings...) finish their work but their VM never exits (main() has
        // returned, "Shutting down VM" is logged, then DestroyJavaVM waits for the binder thread forever), so every
        // call ran into its full timeout: "Activity launcher" sat on its spinner for two minutes and the app list never
        // appeared. toolWrappers (app.aemu.stub.Run, which calls System.exit) comes after scriptFns, so where a tool has a
        // wrapper it replaces the plain function of the same name.
        return r.run(listOf("/system/bin/sh", "-c", GuestRunner.scriptFns(paths.root) + toolWrappers + cmd), timeoutMs, mapOf("PATH" to path)).second
    }

    fun rotateGuest(): Pair<Int, String> = guestRunner.run(listOf(appProcess,
        "-Djava.class.path=/system/framework/aemu-setup.jar", "/system/bin", "app.aemu.setup.RotationCtl"),
        15_000, mapOf("DHD_UID" to "1000", "DHD_GID" to "1000"))

    /** Put in front of every guest shell command (menu, adb, terminal): PATH order and the tool wrappers. */
    val shellPrefix: String get() = "export PATH=/system/bin:/system/xbin:\$PATH; $toolWrappers"

    /**
     * Shell functions that run the firmware's Java tools (am, pm, input, svc…) through app.aemu.stub.Run, which
     * calls System.exit() after main(): left alone, the tool's VM waits forever for its binder thread and the command
     * never returns. Jar and class come from each tool's own script in /system/bin.
     */
    private val toolWrappers: String by lazy {
        val stubs = "/system/framework/aemu-stubs.jar"
        if (!File(paths.root, stubs.removePrefix("/")).isFile) return@lazy ""
        val sb = StringBuilder()
        File(paths.root, "system/bin").listFiles()?.forEach { f ->
            if (!f.isFile || f.length() > 8_000 || !f.name.matches(Regex("[a-z][a-z0-9_]*"))) return@forEach
            val text = runCatching { f.readText(Charsets.ISO_8859_1) }.getOrNull() ?: return@forEach
            val cls = Regex("app_process\\S*\\s+\\S+\\s+([A-Za-z_][\\w.$]*\\.[A-Z][\\w$]*)").find(text)?.groupValues?.get(1) ?: return@forEach
            val jar = Regex("framework/([\\w.-]+\\.jar)").find(text)?.groupValues?.get(1) ?: return@forEach
            sb.append("${f.name}() { CLASSPATH=/system/framework/$jar:$stubs app_process /system/bin app.aemu.stub.Run $cls \"\$@\"; }; ")
        }
        sb.toString()
    }

    /**
     * Android 2.x/3.x stage the package in a secure container (/mnt/asec, made by vold) when the install location is "auto"
     * or the app prefers the card; the emulator has no such container and the copy fails ("Failed to copy ... to
     * /mnt/asec/smdl2tmp1/pkg.apk"). -f installs on internal flash, which skips the container.
     */
    // Modified for AEmulator Plus (2026-11-29): Android 16+ (ART Service) reports an install as finished only after the package's
    // dexopt. With dex2oat running under emulation the Play Store's own self-update was being compiled (64 MB, minutes) at the
    // time of the JumpJumpVPN install, whose dexopt had not even started (no oat/ directory) when the log was taken: `pm
    // install-commit` sat in LocalIntentReceiver.getResult and the host showed no result at all. "skip" keeps the install itself
    // out of dexopt (the app runs from its dex through the interpreter / JIT, as on a freshly restored device; background dexopt
    // compiles it later). Not for older guests: the option does not exist there and `pm` would refuse the whole command.
    val pmInstallFlags: String get() = if (img.api < 14) "-f -r" else if (img.api >= 36) "-r --dexopt-compiler-filter skip" else "-r"

    fun installApk(apkOnSdcard: String): String {
        val flags = pmInstallFlags
        val result = guestShell("pm install $flags $apkOnSdcard", 600_000)

        if (flags.startsWith("-f ") && result.contains("unknown option: -f", ignoreCase = true)) {
            return guestShell("pm install ${flags.removePrefix("-f ")} $apkOnSdcard", 600_000)
        }
        return result
    }

    private fun startLegacyRoot(provider: LegacyRootPackage, r: GuestRunner) {
        runCatching {
            require(provider.offered(img) && provider.installed(paths.root)) {
                "This VM needs a compatible ${provider.method.id} package"
            }
            check(provider.runnerSupported(provider.runner(paths, img), engine)) {
                "${provider.method.id} requires the updated guest runner"
            }
            when (provider) {
                LegacyRootPackage.SUPERSU -> {
                    r.superSuQemu = engine == Engine.KK
                    try {
                        launchSuperSu(r, useArm32 = false)
                    } catch (failure: Exception) {
                        if (stopping || !provider.canRetryWithArm32(paths.root, img)) throw failure
                        log("supersu: ${failure.message}; trying the ARMv7 payload")
                        provider.deactivate(paths.root)
                        launchSuperSu(r, useArm32 = true)
                    }
                }
                LegacyRootPackage.CHAINSDD -> {
                    provider.activate(paths.root, img)
                    r.chainsDdSu = provider.activeSu(paths.root)
                }
            }
            recordLegacyRootStatus(provider, LegacyRootPackage.BootStage.WAITING_FOR_ANDROID)
        }.onFailure {
            activeRootMethod = RootMethod.NONE
            r.chainsDdSu = null
            r.superSuQemu = false
            recordLegacyRootStatus(provider, LegacyRootPackage.BootStage.FAILED, it.message.orEmpty())
            log("${provider.method.id}: setup failed: ${it.message}")
            provider.deactivate(paths.root)
        }
    }

    private fun launchSuperSu(r: GuestRunner, useArm32: Boolean) {
        val argv = listOf(LegacyRootPackage.SUPERSU_DAEMON, "--auto-daemon")
        val rootEnv = mapOf("DHD_UID" to "0", "DHD_GID" to "0", "AEMU64_CRASH" to "1")
        val version: Pair<Int, String>
        val daemon: Process

        LegacyRootPackage.SUPERSU.activate(paths.root, img, useArm32)
        version = r.run(listOf("/system/xbin/su", "-v"), 10_000, rootEnv)
        check(version.first == 0 && version.second.isNotBlank()) {
            "SuperSU's su -v failed (exit ${version.first}) ${version.second.trim().take(250)}".trimEnd()
        }
        log("supersu: su -v -> ${version.second.trim().take(250)}")
        daemon = spawn("aemu-supersu", r.cmdline(argv),
            r.env(rootEnv + ("AEMU64_SUPERSU_CONTEXT" to "1"), argv.first()))
        if (daemon.waitFor(1_000, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            check(daemon.exitValue() == 0) { "SuperSU daemon exited with code ${daemon.exitValue()}" }
        }
    }

    private fun installLegacyRootManager(provider: LegacyRootPackage) {
        val apk = provider.managerApk(paths.root)
        val tempDir = MagiskCore.resolveInRoot(paths.root, "/data/local/tmp")

        if (stopping) return
        runCatching {
            val staged: File
            val result: String

            require(apk.isFile) { "The root manager APK is missing" }
            checkNotNull(tempDir) { "Cannot resolve /data/local/tmp in the VM" }
            if (!provider.managerInstallPending(paths.root) &&
                guestShell("pm path ${provider.packageName}").contains("package:")) {
                recordLegacyRootStatus(provider, LegacyRootPackage.BootStage.MANAGER_INSTALLED)
                return
            }
            java.nio.file.Files.createDirectories(tempDir.toPath())
            staged = java.nio.file.Files.createTempFile(tempDir.toPath(), "aemu-${provider.method.id}-", ".apk").toFile()
            try {
                apk.copyTo(staged, overwrite = true)
                staged.setReadable(true, false)
                result = installApk("/data/local/tmp/${staged.name}").trim()
                log("${provider.method.id}: manager install: ${result.take(300)}")
                check(result.lineSequence().any { it.trim() == "Success" }) {
                    result.ifBlank { "Package Manager returned no result" }
                }
                provider.clearManagerInstall(paths.root)
                recordLegacyRootStatus(provider, LegacyRootPackage.BootStage.MANAGER_INSTALLED)
            } finally {
                staged.delete()
            }
        }.onFailure {
            recordLegacyRootStatus(provider, LegacyRootPackage.BootStage.FAILED, it.message.orEmpty())
            log("${provider.method.id}: manager install failed: ${it.message}")
        }
    }

    private fun recordLegacyRootStatus(provider: LegacyRootPackage, stage: LegacyRootPackage.BootStage, detail: String = "") {
        runCatching { provider.recordBootStatus(paths, stage, detail) }
            .onFailure { log("${provider.method.id}: cannot save root status: ${it.message}") }
    }

    private val magiskOn: Boolean get() =
        activeRootMethod == RootMethod.MAGISK && engine == Engine.N64 && !recoveryMode && !lowPowerBoot &&
            MagiskCore.info(paths.root) != null && MagiskCore.hasArm64Userland(paths.root)

    /** Runs a magisk command the way init's "exec" would, without letting the daemon it may start keep our pipe open. */
    private fun magiskExec(args: String, timeoutMs: Long): String =
        guestShell("/${MagiskCore.TMP}/magisk $args </dev/null >/dev/null 2>&1; echo exit=$?", timeoutMs).trim()

    private fun magiskLogTail(): String =
        runCatching { File(paths.root, "cache/magisk.log").readLines().takeLast(12).joinToString(" | ") }.getOrDefault("")

    /** Before the first service: the stand-in tmpfs and the su links, "magisk --post-fs-data" (starts the daemon, merges
     * module updates, runs post-fs-data scripts), then the modules' files are copied into the tree. Never fails the boot. */
    private fun magiskPostFsData() {
        if (!magiskOn) return
        runCatching {
            // Added for AEmulator Plus (2026-12-02): remember the su grants of user apps before the daemon can touch magisk.db
            MagiskPolicyGuard.snapshot(paths.root, ctx.cacheDir, ::log)
            MagiskCore.Overlay.revert(paths.root, ::log)
            MagiskCore.prepareTmp(paths.root)
            MagiskCore.linkSystem(paths.root, ::log)
            log("magisk: post-fs-data -> ${magiskExec("--post-fs-data", 45_000)}")
            MagiskCore.unlockTmp(paths.root)    // its magic mount leaves directories at mode 000
            val version = guestShell("/${MagiskCore.TMP}/magisk -v; /${MagiskCore.TMP}/magisk -V", 15_000).trim().replace('\n', ' ')
            log("magisk: daemon answers \"$version\"")
            // Added for AEmulator Plus (2026-12-06): the supervisor staged the daemon's mounts while the
            // stage ran and publishes them when the stage command exits; if it died without exiting
            // cleanly, this marker tells the next process that initialises to publish in its place.
            runCatching { File(paths.root, "dev/.aemu-stage-done").writeText(""); log("magisk: stage-done marker planted") }
            // Zygisk (docs/magisk.md): with it on in magisk.db the daemon's post-fs-data sets the native-bridge property to libzygisk.so;
            // its magic mount is ignored by the shim, so Overlay.apply copies the magisk binary into /system/lib64 under that name
            val zygiskLib = MagiskCore.zygiskLibName(guestShell("getprop ${MagiskCore.NATIVE_BRIDGE_PROP}", 15_000))
            log(if (zygiskLib != null) "magisk: zygisk on ($zygiskLib)" else "magisk: zygisk off")
            val n = MagiskCore.Overlay.apply(paths.root, zygiskLib, ::log)
            if (n > 0) log("magisk: $n module file(s) copied into the system")
            if (!version.any { it.isDigit() }) log("magisk: the daemon did not answer; /cache/magisk.log: ${magiskLogTail()}")
        }.onFailure { log("magisk: post-fs-data stage failed: ${it.message}") }
    }

    /** init's late_start: service.d and the modules' service.sh. */
    private fun magiskService() {
        if (!magiskOn) return
        Thread {
            runCatching { log("magisk: service -> ${magiskExec("--service", 60_000)}"); MagiskCore.unlockTmp(paths.root); if (MagiskCore.fixDbMode(paths.root)) log("magisk: magisk.db was mode 000, gave the owner access") }
                .onFailure { log("magisk: service stage failed: ${it.message}") }
        }.start()
    }

    /** sys.boot_completed: boot-completed.d / the modules' boot-completed.sh, and the Magisk app if it is not installed yet. */
    private fun magiskBootComplete() {
        val info = MagiskCore.info(paths.root) ?: return
        val on = magiskOn
        val apk = File(paths.root, MagiskCore.APK_COPY)

        if (stopping || engine != Engine.N64 || recoveryMode || lowPowerBoot || !MagiskCore.hasArm64Userland(paths.root)) return
        if (activeRootMethod != RootMethod.NONE && activeRootMethod != RootMethod.MAGISK) return
        runCatching {
            val pending: Boolean

            if (on) {
                // Added for AEmulator Plus (2026-12-02): the daemon prunes the policy of every app whose directory does not read as
                // that app's own (see MagiskPolicyGuard), so the owners are put right before its boot stage runs
                runCatching {
                    val fixed = guestShell(MagiskPolicyGuard.repairOwnersScript, 60_000).trim()
                    if (fixed.isNotEmpty()) log("magisk: app directory owners repaired: ${fixed.lines().size} (${fixed.lines().take(3).joinToString("; ")})")
                }.onFailure { log("magisk: owner repair failed: ${it.message}") }
                log("magisk: boot-complete -> ${magiskExec("--boot-complete", 60_000)}")
                if (MagiskCore.fixDbMode(paths.root)) log("magisk: magisk.db was mode 000, gave the owner access")
                // Added for AEmulator Plus (2026-12-07): the daemon decides who the manager is the first time it is
                // asked and after that only re-checks when /data/system/packages.xml changes (it tracks the file's
                // ctime). Its first check runs long before the guest's /data/app is fully presented, so on some boots
                // it caches "no manager" for the whole session and the app shows Zygisk as off while zygisk itself
                // works. Bump the file's timestamps (the content is not touched; setting mtime also moves ctime on
                // the host file, which is the ctime the guest sees) so the next check re-reads the tree as it stands.
                runCatching {
                    val pkgXml = File(paths.root, "data/system/packages.xml")
                    if (pkgXml.isFile && pkgXml.setLastModified(System.currentTimeMillis()))
                        log("magisk: packages.xml nudged for manager recheck")
                }.onFailure { log("magisk: packages.xml nudge failed: ${it.message}") }
                // and whatever the daemon still dropped for an installed app is written back from the snapshot
                runCatching {
                    MagiskCore.fixDbMode(paths.root)
                    val sql = MagiskPolicyGuard.missingStatements(paths.root, ctx.cacheDir)
                    for (q in sql) guestShell("/${MagiskCore.TMP}/magisk --sqlite '$q'", 15_000)
                    if (sql.isNotEmpty()) { MagiskCore.fixDbMode(paths.root); log("magisk: ${sql.size} su grant(s) restored for installed apps") }
                }.onFailure { log("magisk: su grant restore failed: ${it.message}") }
            }
            pending = MagiskCore.appInstallPending(paths.root)
            if (pending || on) {
                val have = guestShell("pm path ${info.packageName}", 60_000).contains("package:")
                if (!apk.isFile) {
                    if (pending) { MagiskCore.clearAppInstall(paths.root); log("magisk: queued app install dropped, the APK copy is gone") }
                } else if (pending || !have) {
                    val staged = File(paths.root, "data/local/tmp").apply { mkdirs() }.let { File(it, "aemu-magisk.apk") }
                    java.nio.file.Files.copy(apk.toPath(), staged.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    staged.setReadable(true, false)
                    // the queue entry goes as soon as the install has been called (whatever pm answered, even if the call threw):
                    // it is a one-shot request, not retried at every boot
                    try {
                        val out = installApk("/data/local/tmp/aemu-magisk.apk").trim()
                        log("magisk: app install${if (pending) " (queued by the import)" else ""} -> ${out.take(300)}")
                    } finally {
                        staged.delete()
                        if (pending) {
                            MagiskCore.clearAppInstall(paths.root)
                            log("magisk: queued app install removed (${if (MagiskCore.appInstallPending(paths.root)) "STILL THERE" else "gone"})")
                        }
                    }
                }
            }
            if (on) {
                MagiskCore.unlockTmp(paths.root)
                magiskManagerSetup(info.packageName)
            }
        }.onFailure { log("magisk: boot-complete stage failed: ${it.message}") }
    }

    /**
     * Makes the Magisk app recognisable as the manager, then proves that its su works.
     *
     * The daemon finds the manager by the owner of /data/user_de/0/<package> (not /data/data/<package>). The shim answers
     * a stat with the owner the guest gave the file (a chown leaves it in an extended attribute) and with root for the
     * rest, so a directory nobody chowned reads as uid 0 and the real app (10132 in the logs) is a stranger to the
     * daemon: its su ended in "Accessed denied" (the check that ran right after boot showed it). Not verified on a device
     * which of the two the user_de directory was; the steps below are safe either way and log what they found.
     * So: copy the owner of the data directory onto the device-encrypted one, and test again. If su still answers
     * "denied", write the app's uid into magisk.db as an allowed policy: the daemon reads that table whatever it
     * thinks of the manager (a request from any other app still goes through the prompt, which needs the manager).
     */
    private fun magiskManagerSetup(pkg: String) {
        val t = MagiskCore.TMP
        fun sh(cmd: String, ms: Long = 30_000) = guestShell(cmd, ms).trim().replace("\n", " | ")
        val uid = sh("stat -c %u /data/data/$pkg").toIntOrNull()
        if (uid == null || uid < 10000) { log("magisk: the app's uid is unknown (\"$uid\"): is $pkg installed?"); return }
        val before = sh("stat -c %u /data/user_de/0/$pkg")
        if (before != uid.toString()) {
            log("magisk: /data/user_de/0/$pkg belongs to uid \"$before\", the manager is $uid: chown -> " +
                sh("chown $uid:$uid /data/user_de/0/$pkg 2>&1; stat -c %u /data/user_de/0/$pkg"))
        }
        fun trySu() = sh("su $uid -c 'su -c id' 2>&1 | head -3")
        var answer = trySu()
        if (!answer.contains("uid=0")) {
            // the daemon keeps what it learnt about a uid for a few seconds
            Thread.sleep(3_500)
            answer = trySu()
        }
        if (!answer.contains("uid=0")) {
            log("magisk: su for uid $uid still answers \"$answer\": adding an allow policy for it (policy 2 = allow)")
            sh("/$t/magisk --sqlite 'REPLACE INTO policies (uid,policy,until,logging,notification) VALUES($uid,2,0,1,1)'")
            MagiskCore.fixDbMode(paths.root)
            Thread.sleep(3_500)
            answer = trySu()
        }
        log("magisk: check -> app-uid=$uid, db: " + sh("ls -ln /data/adb/magisk.db") +
            " | policies: " + sh("/$t/magisk --sqlite 'select uid,policy from policies'") + " | su as the app: $answer")
        if (!answer.contains("uid=0")) log("magisk: su still fails for the app; /cache/magisk.log: ${magiskLogTail()}")
    }

    private fun pidOf(p: Process): Int? {
        var c: Class<*>? = p.javaClass
        while (c != null) {
            val f = c.declaredFields.firstOrNull { it.name == "pid" }
            if (f != null) { f.isAccessible = true; return f.getInt(p) }
            c = c.superclass
        }
        return null
    }

    /** The 32-bit ABI list of a firmware with no 64-bit side: its own flat property if it has one, else the partition's
     *  (what init of 10+ derives it from), else its 32-bit entries of the combined list or its primary ABI. */
    private fun pure32Abilist32(): String {
        val all = HashMap<String, String>()
        for (n in listOf("system/build.prop", "vendor/default.prop", "vendor/build.prop", "odm/etc/build.prop", "odm/build.prop",
            "product/etc/build.prop", "product/build.prop", "system_ext/etc/build.prop", "system_ext/build.prop")) runCatching {
            File(paths.root, n).takeIf { it.isFile }?.let { f -> PropArea.parseProps(f.readText()).forEach { (k, v) -> if (v.isNotBlank()) all.putIfAbsent(k, v.trim()) } }
        }
        val order = (all["ro.product.property_source_order"] ?: "product,product_services,odm,vendor,system").split(',').map { it.trim() }
        val direct = all["ro.product.cpu.abilist32"]
            ?: all["ro.vendor.product.cpu.abilist32"]
            ?: order.firstNotNullOfOrNull { all["ro.product.$it.cpu.abilist32"] }
        if (direct != null) return direct
        fun is32(a: String) = !a.contains("64")
        val combined = (all["ro.product.cpu.abilist"] ?: order.firstNotNullOfOrNull { all["ro.product.$it.cpu.abilist"] })
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() && is32(it) }
        if (!combined.isNullOrEmpty()) return combined.joinToString(",")
        val abi = (all["ro.product.cpu.abi"] ?: all["ro.product.cpu.abi2"])?.takeIf { is32(it) }
        return if (abi != null) NativeAbiLists.pure32FromAbi(img.arch, abi) else NativeAbiLists.pure32Fallback(img.arch)
    }

    /** What init of 10+ does after reading the property files: ro.product.<what> from the first partition that has
     *  ro.product.<partition>.<what>, and the fingerprint from its parts. Only where the firmware does not say. */
    private fun deriveIdentity(later: MutableMap<String, String>) {
        val all = LinkedHashMap<String, String>()
        for (n in listOf("system/build.prop", "vendor/default.prop", "vendor/build.prop", "odm/etc/build.prop", "odm/build.prop",
            "product/etc/build.prop", "product/build.prop", "product_services/build.prop", "system_ext/etc/build.prop", "system_ext/build.prop")) runCatching {
            File(paths.root, n).takeIf { it.isFile }?.let { f -> PropArea.parseProps(f.readText()).forEach { (k, v) -> all.putIfAbsent(k, v) } }
        }
        // (the files init of 10 reads besides the ones above: the odm's and the product's)
        for (n in listOf("odm/etc/build.prop", "odm/build.prop", "product/etc/build.prop", "product/build.prop", "product_services/build.prop",
            "system_ext/etc/build.prop", "system_ext/build.prop", "mi_ext/etc/build.prop")) runCatching {
            File(paths.root, n).takeIf { it.isFile }?.let { f -> PropArea.parseProps(f.readText()).forEach { (k, v) -> later.putIfAbsent(k, v) } }
        }
        val order = (all["ro.product.property_source_order"] ?: "product,product_services,odm,vendor,system").split(',')
        for (what in listOf("brand", "device", "manufacturer", "model", "name")) {
            if (all.containsKey("ro.product.$what")) continue
            val v = order.firstNotNullOfOrNull { all["ro.product.${it.trim()}.$what"]?.takeIf { s -> s.isNotEmpty() } } ?: continue
            all["ro.product.$what"] = v; later.putIfAbsent("ro.product.$what", v)
        }
        // Added for AEmulator Plus (2026-11-01): ro.board.platform comes from the vendor partition's build.prop, and an image
        // without one (a system-only One UI image) has it empty. Samsung's libautils ChipVendor::getVendorName() reads it
        // and aborts when it cannot name the chip ("ChipVendor.cpp:44 ... couldn't get chipname"): the media player of
        // SystemUI (libaplayer, MediaCodecOutputGenerator) died on that in a loop, so SystemUI never stayed up and no
        // activity could be shown. Where the firmware says nothing, the name is taken from its other board properties,
        // and for the Snapdragon Galaxy S23 family (dm1q, dm2q, dm3q / SM-S911, S916, S918) from the SoC of that family.
        if (all["ro.board.platform"].isNullOrEmpty() && later["ro.board.platform"].isNullOrEmpty()) {
            val board = listOf("ro.product.board", "ro.hardware.chipname", "ro.boot.hardware.platform", "ro.vendor.product.board")
                .firstNotNullOfOrNull { k -> (all[k] ?: later[k])?.takeIf { it.isNotEmpty() } }
            // (a qssi build names the phone in ro.product.name / the model, not in ro.product.device: "samsung/dm1qxxx/qssi")
            val ids = listOf("ro.product.device", "ro.product.name", "ro.product.system.device", "ro.product.system.name", "ro.product.model", "ro.product.system.model")
                .mapNotNull { k -> (all[k] ?: later[k])?.takeIf { it.isNotEmpty() } }
            val kalama = ids.any { id -> listOf("dm1q", "dm2q", "dm3q", "SM-S911", "SM-S916", "SM-S918").any { id.startsWith(it) } }
            // Galaxy S22 family, international (Exynos 2200, "s5e9925"): r0s/g0s/b0s = SM-S901B/E, S906B/E, S908B/E. The same
            // devices' Snapdragon (taro) models carry other suffixes and keep the generic path
            val exynos2200 = ids.any { id -> listOf("r0s", "g0s", "b0s").any { id.startsWith(it) } ||
                Regex("^SM-S90[168][BE]").containsMatchIn(id) }
            val soc = board ?: if (kalama) "kalama" else if (exynos2200) "exynos2200" else null
            if (soc != null) { later["ro.board.platform"] = soc; log("props: no ro.board.platform in the firmware, set to $soc") }
            // ro.board.platform alone did not stop it (the property reads back as kalama and ChipVendor still aborts), so
            // it asks for another name of the chip. The usual Qualcomm ones, where the firmware has none: the chip's
            // part number (kalama is the Snapdragon 8 Gen 2, SM8550) and the SoC manufacturer.
            if (kalama) {
                for ((k, v) in listOf("ro.hardware.chipname" to "SM8550", "ro.soc.manufacturer" to "QTI", "ro.soc.model" to "SM8550"))
                    if ((all[k] ?: later[k]).isNullOrEmpty()) { later[k] = v; log("props: $k=$v (the firmware has none)") }
            }
            else if (exynos2200) {
                // the names an Exynos 2200 gives itself (SoC part s5e9925); the firmware has none on a system-only image
                for ((k, v) in listOf("ro.hardware.chipname" to "exynos2200", "ro.soc.manufacturer" to "Samsung", "ro.soc.model" to "S5E9925",
                    "ro.hardware" to "s5e9925", "ro.product.board" to "exynos2200"))
                    if ((all[k] ?: later[k]).isNullOrEmpty()) { later[k] = v; log("props: $k=$v (the firmware has none)") }
            }
            else log("props: no ro.board.platform in the firmware and no board property to take it from")
        }
        if (!all.containsKey("ro.build.fingerprint")) {
            fun p(k: String) = all[k] ?: "unknown"
            later.putIfAbsent("ro.build.fingerprint", p("ro.product.brand") + "/" + p("ro.product.name") + "/" + p("ro.product.device") + ":" +
                p("ro.build.version.release") + "/" + p("ro.build.id") + "/" + p("ro.build.version.incremental") + ":" + p("ro.build.type") + "/" + p("ro.build.tags"))
        }
    }

    private fun gmtZone(): String {
        val h = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 3_600_000
        return if (h == 0) "Etc/GMT" else "Etc/GMT" + (if (h > 0) "-$h" else "+${-h}")
    }

    private fun isLinkTo(f: File, target: String) = runCatching { android.system.Os.readlink(f.absolutePath) == target }.getOrDefault(false)

    private fun stamp() = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
}

/** A recovery that asks to reboot or exits within this long after it started did not get a person to choose anything. */
private const val RECOVERY_EARLY_MS = 8_000L
