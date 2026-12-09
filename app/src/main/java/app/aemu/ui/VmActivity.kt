/* Modified for AEmulator Plus, 2026-12-05: Bluetooth manager menu entry (emulated Bluetooth).
 * Modified for AEmulator Plus, 2026-11-25: Xperia Play slider button and gamepad window.
 * Modified for AEmulator Plus, 2026-11-09: two machines on one tab (split screen).
 * Modified for AEmulator Plus, 2026-11-09: several machines at once (one process slot each), one window with a tab bar.
 * Modified for AEmulator Sunset through 2026-10-03: natural-edge controls, cutout and
 * compatibility and camera integration.
 * Modified for AEmulator Plus, 2026-10-12: VM screen themes, device skins (merged from Super Plus).
 * Modified for AEmulator Plus, 2026-11-24: system updates the guest asks its recovery to install are applied by the app (OtaRecovery).
 * Modified for AEmulator Plus, 2026-10-25: emulated wireless emergency alerts. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

import app.aemu.R
import android.util.Log
import app.aemu.core.userMessage
import java.io.File
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.semantics.role
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import android.annotation.SuppressLint
import android.content.Context
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.viewinterop.AndroidView
import app.aemu.core.SmsStore
import app.aemu.core.LegacyFirmware
import app.aemu.core.LegacyKeys
import app.aemu.core.VirtualKeyboardLayout
import app.aemu.core.PadGroup
import app.aemu.core.SkinAction
import app.aemu.core.AlertType
import app.aemu.core.WirelessAlert
import app.aemu.core.NavButton
import app.aemu.core.NavControls
import app.aemu.core.HeldNavKeys
import app.aemu.core.VmUiPolicy
import app.aemu.core.TrackballMotion
import app.aemu.core.FoldState
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.TextButton
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.BatteryStd
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.VerticalAlignBottom
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.InstallMobile
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Screenshot
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Gamepad
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import android.view.ViewParent
import android.view.Window
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Minimize
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.VolumeDown
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.aemu.core.BluetoothPermissions
import app.aemu.core.Engine
import app.aemu.core.GuestLog
import app.aemu.core.GuestVm
import app.aemu.core.NetworkType
import app.aemu.core.ImageStore
import app.aemu.core.InputService
import app.aemu.core.SplitLayout
import app.aemu.core.TabRegistry
import app.aemu.core.VmSlots
import app.aemu.core.Keeper
import kotlinx.coroutines.delay
import kotlin.concurrent.thread
import app.aemu.core.DisplayGeometry
import androidx.compose.runtime.DisposableEffect
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.FitScreen
import androidx.compose.material.icons.rounded.ZoomInMap

/** Каждый процесс :vm / :vmN держит ровно одну машину (у каждой машины свой процесс, см. VmSlots). */
object VmHost {
    @Volatile var vm: GuestVm? = null

    /**
     * Turns this process's machine off and takes the process with it. Works without the machine's window (a tab minimized,
     * or a shutdown asked for from another tab): the window, if there is one, is told to close first.
     */
    fun shutdown(ctx: Context) {
        val v = vm
        val id = v?.img?.id
        val app = ctx.applicationContext
        if (id != null) TabRegistry.close(app, id)
        thread(name = "vm-shutdown") {
            runCatching { v?.stop() }
            vm = null
            // GL-мост нельзя поднять повторно в том же процессе — процесс уходит вместе с машиной
            Thread.sleep(300)
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }
}

open class VmActivity : ComponentActivity() {
    private lateinit var vm: GuestVm
    private val endingVm = java.util.concurrent.atomic.AtomicBoolean(false)
    private val processLifetime = android.os.Binder()
    private val heldNavKeys = HeldNavKeys { code, down -> if (::vm.isInitialized) vm.input.key(code, down) }
    private lateinit var surfaceView: SurfaceView
    /**
     * Shows the GPU's frames instead of [surfaceView] while a skin turns the guest's display (a SurfaceView cannot be rotated, a TextureView
     * can). It is the same guest picture on the same GPU path; only the host view it lands in differs.
     */
    private var textureView: android.view.TextureView? = null
    private var texSurface: android.view.Surface? = null
    /** the GPU frames go to [textureView] now (and [surfaceView] is hidden) */
    @Volatile private var guestOnTexture = false
    /** the guest's frames reach the host through a surface at all (the in-app GPU bridge or the GLES bridge), not through fb0 */
    private var guestGpuView = false
    /** the skin picture as the frame view shows it: the round screen draws its bezel from it */
    private var skinBitmap: android.graphics.Bitmap? = null
    private lateinit var guest: GuestScreen
    // VNC server of the running guest (menu: Start/Stop VNC server)
    private var vnc: app.aemu.core.VncServer? = null
    private var vncOn by mutableStateOf(false)
    // screen recording of the running guest (menu: Record screen / Stop recording)
    private var recorder: app.aemu.core.ScreenRecorder? = null
    private var recOn by mutableStateOf(false)
    private var grabScratch: android.graphics.Bitmap? = null
    private var grabOut: android.graphics.Bitmap? = null
    private val grabThread by lazy { android.os.HandlerThread("frame-grab").apply { start() } }
    /** the guest's screen size, for what takes frames off it (VNC, recording) */
    private var guestW = 0
    private var guestH = 0
    private lateinit var box: FrameLayout
    private var state by mutableStateOf(GuestVm.State.STOPPED)
    /** the guest's adbd has initialized: shell and adb are offered before the boot is over (see GuestVm.adbdUp) */
    private var adbdUp by mutableStateOf(false)
    /** the guest's notification LED and where the guest screen starts (the LED sits just above it) */
    private var led by mutableStateOf<app.aemu.core.Lights.Led?>(null)
    /** this system's setting "Notification light" (the settings sheet changes it while the system runs) */
    private var showLed by mutableStateOf(true)
    private var guestTopPx by mutableStateOf(0)
    private val logLines = mutableStateListOf<String>()
    private var controlsHeightPx = 0
    private var iconTurns by mutableStateOf(0)
    private var windowTurns by mutableStateOf(0)
    private var tablet = false
    private val controlsTurns get() = app.aemu.core.HostDisplayPolicy.controlsTurns(tablet, hostUi.tabletNavbarRotation, windowTurns)
    private var hostUi by mutableStateOf(app.aemu.AppPrefs.HostUiOptions())
    /** VM screen theme (core/VmTheme.kt): navigation bar look, frame behind the guest, screen corners */
    private var vmTheme by mutableStateOf(app.aemu.core.VmThemes.BUILT_IN[1])
    private var frameView: android.widget.ImageView? = null
    /** camera cutout / picture laid over the guest screen of a device skin (see [app.aemu.core.SkinCutoutView]) */
    private var cutoutView: app.aemu.core.SkinCutoutView? = null
    private var cutoutWanted = false
    private var vmRoot: FrameLayout? = null
    /** the tab bar above the guest (the same bar is in the library and in every machine's window) */
    private var tabStripView: ComposeView? = null
    /** Added for AEmulator Plus, 2026-11-12: the tab bar is folded away (full screen, the guest goes up under the camera cut-out) */
    private var tabBarHidden by mutableStateOf(false)
    /** true in the translucent windows (VmOverlayActivity*): the machine on top in a tab of two */
    protected open val overlayVariant: Boolean get() = false
    /** the side of the screen this window covers when it shares the tab with another machine ('T','B','L','R'); null: all of it */
    private var panePos by mutableStateOf<Char?>(null)
    private var dropView: SplitDropView? = null
    private var tabCloseReceiver: android.content.BroadcastReceiver? = null
    private var stateListener: ((GuestVm.State) -> Unit)? = null
    private var adbdListener: ((Boolean) -> Unit)? = null
    private var logListener: ((String) -> Unit)? = null
    private var frameCallback: (() -> Unit)? = null
    private var screenTimingCallback: (() -> String)? = null
    private var ledListener: ((app.aemu.core.Lights.Led?) -> Unit)? = null
    private var cutoutInsets = androidx.core.graphics.Insets.NONE
    private var orientationListener: android.view.OrientationEventListener? = null
    /** size of the decoded skin picture while the selected theme is a device skin */
    private var skinSize: Pair<Int, Int>? = null
    /** where the skin, its screen and its keys are right now; null = no skin shown (none, or sideways) */
    private var skinLayout by mutableStateOf<app.aemu.core.DeviceSkin.Layout?>(null)
    /** which display mode of the skin shows: 0 = its first look, 1 = its second (see [VmTheme.skinAlt]); always 0 for a skin with one look */
    private var skinMode by mutableStateOf(0)
    private var updateGuestLayout: (() -> Unit)? = null
    /** Guest screen placed by the person (corner dragging), as fractions of the free area; null = automatic fit */
    private var userFrac by mutableStateOf<app.aemu.core.DisplayGeometry.Frac?>(null)
    private var scale1x by mutableStateOf(false)
    private var lastStoredScale1x = false
    private var resizeMode by mutableStateOf(false)
    private var resizeOverlay: ScreenResizeOverlay? = null
    /** Camera, microphone and Bluetooth are requested together so the VM boots once, after the person has answered. */
    private val hostPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (::vm.isInitialized) {
            result[android.Manifest.permission.CAMERA]?.let { granted ->
                vm.log("camera: host permission ${if (granted) "granted" else "denied"}")
                if (!granted) toast(getString(R.string.camera_permission_denied))
            }
            result[android.Manifest.permission.RECORD_AUDIO]?.let { granted ->
                vm.log("microphone: host permission ${if (granted) "granted" else "denied"}")
                if (!granted) toast(getString(R.string.microphone_permission_denied))
            }
            val bluetooth = result.filterKeys { it in BluetoothPermissions.required() }
            if (bluetooth.isNotEmpty()) {
                val granted = bluetooth.values.all { it }
                vm.log("bluetooth: host permission ${if (granted) "granted" else "denied"}")
                vm.btEmu?.store?.log("phone Bluetooth permission ${if (granted) "granted" else "denied"}")   // refreshes the manager's phone list
                if (!granted) toast(getString(R.string.bluetooth_permission_denied))
            }
            bootIfStopped()
        }
    }

    private fun bootIfStopped() {
        if (vm.state == GuestVm.State.STOPPED || vm.state == GuestVm.State.FAILED) {
            if (vm.recoveryMode) app.aemu.core.OtaRecovery.pending(vm.paths)?.let { installPendingOta(it); return }
            thread(name = "vm-boot") { vm.boot() }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun attachBaseContext(base: Context) = super.attachBaseContext(app.aemu.AppPrefs.wrap(base))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val point = android.graphics.Point()
        windowManager.defaultDisplay.getRealSize(point)
        val natural = DisplayGeometry.natural(point.x, point.y, windowManager.defaultDisplay.rotation)
        // The whole window (tab bar, guest screen, navigation bar, floating pads) follows the host's rotation, on a phone as on a
        // tablet, without rotating or resizing the guest framebuffer: Guest Android owns its display orientation. UNSPECIFIED
        // keeps the system's auto-rotate lock in charge (locked: the window stays in the orientation the host is locked to).
        tablet = app.aemu.core.HostDisplayPolicy.rotateWindow(resources.configuration.smallestScreenWidthDp)
        // the translucent window of a split takes the orientation of the window beneath it (and must not ask for one: API 26/27 throw)
        if (!overlayVariant) requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        if (overlayVariant) window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        windowTurns = windowManager.defaultDisplay.rotation
        hostUi = app.aemu.AppPrefs.hostUiOptions(this)
        tabBarHidden = app.aemu.AppPrefs.tabBarHidden(this)
        applyVmTheme()
        orientationListener = object : android.view.OrientationEventListener(this, android.hardware.SensorManager.SENSOR_DELAY_NORMAL) {
            override fun onOrientationChanged(angle: Int) {
                if (angle != ORIENTATION_UNKNOWN) iconTurns = app.aemu.core.HostDisplayPolicy.iconTurns(angle, iconTurns)
                windowTurns = windowManager.defaultDisplay.rotation
            }
        }
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        if (android.os.Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (android.os.Build.VERSION.SDK_INT >= 30)
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
        val id = intent.getStringExtra(EXTRA_ID)
        val cur = VmHost.vm
        val stored = (if (id != null) ImageStore.get(this, id) else null) ?: cur?.img
        if (stored == null) { finish(); return }
        try { app.aemu.core.VmStorageLease.forVm(filesDir).acquire() }
        catch (_: Exception) { toast(getString(R.string.vm_storage_busy)); finish(); return }
        val img = if (cur?.img?.id == stored.id) stored else app.aemu.importer.Analyzer.refresh(this, stored).let { it.effective(app.aemu.core.BinderProtocol.wants8(app.aemu.core.VmPaths(this, it.id))) }
        if (cur != null && ((cur.img.id != img.id && cur.state != GuestVm.State.STOPPED) || cur.state == GuestVm.State.FAILED)) {
            // в процессе уже живёт другая машина — её надо сначала остановить
            cur.stop()
            restartProcess(img.id, intent.getBooleanExtra(EXTRA_RECOVERY, false), intent.getBooleanExtra(EXTRA_LOW_POWER, false))
            return
        }
        val resolved = if (img.settings.hostResolution && img.engine != Engine.GB) {
            val (width, height) = app.aemu.core.DisplayGeometry.hostGuestSize(natural.first, natural.second)
            img.copy(settings = img.settings.copy(width = width, height = height,
                density = resources.displayMetrics.densityDpi))
        } else if (img.settings.skinResolution && img.engine != Engine.GB) {
            // the guest screen is the size of the phone or tablet the machine's skin shows
            img.copy(settings = app.aemu.core.VmThemes.withSkinResolution(this, img.settings,
                app.aemu.core.ResolutionPreset.buildPropDensity(app.aemu.core.VmPaths(this, img.id).root)))
        } else img
        vm = if (cur != null && cur.img.id == img.id) cur
            else GuestVm(applicationContext, resolved, intent.getBooleanExtra(EXTRA_LOW_POWER, false)).also { it.recoveryMode = intent.getBooleanExtra(EXTRA_RECOVERY, false); VmHost.vm = it }
        vm.onPower = { reboot, reason -> runOnUiThread {
            // an update the guest downloaded asks for a reboot to recovery: the app installs it itself instead of running a recovery
            val update = if (reboot && reason == "recovery" && !vm.recoveryMode) app.aemu.core.OtaRecovery.pending(vm.paths) else null
            if (update != null) installPendingOta(update) else if (reboot) rebootVm(reason == "recovery") else stopVm()
        } }
        // this window is a tab; the slot file says which machine this process runs
        VmSlots.adopt(applicationContext, vm.img.id)
        TabRegistry.open(applicationContext, vm.img.id)
        TabRegistry.entryOf(applicationContext, vm.img.id)?.let { tab ->
            if (tab.isOverlay(vm.img.id) != overlayVariant) { TabNav.openTab(this, tab); finish(); return }
        }
        registerTabCloseReceiver()
        val s = vm.settings
        userFrac = loadScreenFrac(vm.img.id)
        scale1x = s.scale1x
        lastStoredScale1x = s.scale1x
        loadNavFloat(vm.img.id)
        showLed = s.showLed
        if (s.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val (gw, gh) = if (vm.engine == Engine.GB) 480 to 800 else s.width to s.height
        val root = FrameLayout(this).apply { setBackgroundColor(0xff000000.toInt()) }
        vmRoot = root
        box = FrameLayout(this)
        surfaceView = SurfaceView(this)
        // Added for AEmulator Plus (2026-11-20): the phone's display is asked to run at the rate the guest ticks at (a guest at 90 Hz on a
        // phone that idles at 60), for the window and, from Android 11, for the guest's own surface.
        val refreshTick = app.aemu.core.RefreshRate.resolve(s.fbHz, app.aemu.core.RefreshRate.hostHz(this), s.gpu).tick
        val hostDisplay = windowManager.defaultDisplay
        window.attributes = window.attributes.apply { preferredRefreshRate = refreshTick.toFloat() }
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            private fun hintRate(h: SurfaceHolder) {
                if (android.os.Build.VERSION.SDK_INT >= 30) runCatching {
                    h.surface.setFrameRate(refreshTick.toFloat(), android.view.Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
                }
            }
            override fun surfaceCreated(h: SurfaceHolder) { vm.surface = h.surface; hintRate(h) }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) { vm.surface = h.surface; hintRate(h) }
            override fun surfaceDestroyed(h: SurfaceHolder) { if (vm.surface === h.surface) vm.surface = null }
        })
        // the guest's restart needs a fresh native window for the in-app GPU bridge (see GuestVm.reseatGlSurface)
        vm.resurface = {
            runOnUiThread {
                val tv = textureView
                if (guestOnTexture && tv != null) {
                    // a TextureView keeps its surface while hidden: taking it out of the window and putting it back makes a new one
                    (tv.parent as? ViewGroup)?.let { parent ->
                        val at = parent.indexOfChild(tv); val lp = tv.layoutParams
                        parent.removeView(tv); parent.addView(tv, at, lp)
                    }
                } else if (surfaceView.visibility == View.VISIBLE) {
                    surfaceView.visibility = View.GONE
                    surfaceView.post { surfaceView.visibility = View.VISIBLE }
                }
            }
        }
        guestW = gw; guestH = gh
        guest = GuestScreen(this, gw, gh).apply {
            input = vm.input
            hostRefreshRate = { hostDisplay.mode.refreshRate }
            fb = if (vm.recoveryMode) app.aemu.core.RecoveryImage.fb(vm.paths) else vm.paths.fb
            if (vm.recoveryMode) framebufferPage = app.aemu.core.RecoveryImage.framebufferPage(vm.paths)
            if (vm.recoveryMode || vm.nativeUi) pages = 2
            // Android 0.9 / 1.0 / 1.1: libagl pages between two halves of fb0 (the translator reports yres_virtual = 2 * yres, see LegacyFirmware.API1_TRANSLATOR)
            if (!vm.recoveryMode && !vm.nativeUi && vm.engine == app.aemu.core.Engine.KK && vm.img.arch == app.aemu.core.GuestArch.ARM && vm.img.api in 1..2) pages = 2
            // Broadcom V3D firmware: SurfaceFlinger draws into whichever page of fb0 it panned to, not always the first
            if (!vm.recoveryMode && !vm.nativeUi && vm.img.arch == app.aemu.core.GuestArch.ARM && app.aemu.core.BroadcomGpu.v3dFirmware(vm.paths.root)) autoPages = true
        }
        // 5.0+ renders through the standalone glserverd into fb0 (see GuestVm.glUp), shown like the software path
        val useBridge = vm.engine == Engine.KK && s.gpu && !vm.recoveryMode && !vm.nativeUi && vm.img.api < 21
        // the arm64 engine's GLES bridge shows SurfaceFlinger's frames in the same view, straight from the GPU; until
        // the first of them (and with the software renderer) the screen is fb0 as before
        val direct = vm.engine == Engine.N64 && vm.supportsNativeGpuBridge && s.gpu && !vm.recoveryMode
        if (direct) { surfaceView.holder.setFixedSize(gw, gh); guest.direct = { app.aemu.core.GlHost.presented() } }
        guestGpuView = useBridge || direct
        surfaceView.visibility = if (guestGpuView) View.VISIBLE else View.GONE
        guest.passthrough = useBridge
        guest.bridgeMode = useBridge
        box.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
        // the twin of the SurfaceView for a skin that turns the display: hidden (and without a surface) until one does
        textureView = android.view.TextureView(this).apply {
            visibility = View.GONE
            surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: android.graphics.SurfaceTexture, w: Int, h: Int) {
                    // the guest draws at its own size, whatever size the view has (the SurfaceView's fixed size does the same)
                    st.setDefaultBufferSize(gw, gh)
                    val surf = android.view.Surface(st)
                    texSurface = surf
                    if (android.os.Build.VERSION.SDK_INT >= 30) runCatching {
                        surf.setFrameRate(refreshTick.toFloat(), android.view.Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
                    }
                    if (guestOnTexture) vm.surface = surf
                }
                override fun onSurfaceTextureSizeChanged(st: android.graphics.SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean {
                    texSurface?.let { if (vm.surface === it) vm.surface = null; it.release() }
                    texSurface = null
                    return true
                }
                override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) {}
            }
        }
        box.addView(textureView, FrameLayout.LayoutParams(-1, -1))
        box.addView(guest, FrameLayout.LayoutParams(-1, -1))
        // the theme's frame picture, behind the guest screen
        frameView = android.widget.ImageView(this).apply { scaleType = android.widget.ImageView.ScaleType.CENTER_CROP }
        root.addView(frameView, FrameLayout.LayoutParams(-1, -1))
        root.addView(box, FrameLayout.LayoutParams(0, 0))
        cutoutView = app.aemu.core.SkinCutoutView(this).apply { visibility = View.GONE }
        root.addView(cutoutView, FrameLayout.LayoutParams(0, 0))
        applyVmTheme()
        val overlay = ComposeView(this).apply { setContent { AemuTheme(forceDark = true) { Overlay() } } }
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        // corner grips of the resize mode: above everything, only touches that start on a grip are taken
        resizeOverlay = ScreenResizeOverlay(this).apply {
            visibility = if (resizeMode) View.VISIBLE else View.GONE
            onResize = { r, finished ->
                val area = this.area
                if (scale1x) scale1x = false
                userFrac = app.aemu.core.DisplayGeometry.fractions(area, r)
                updateGuestLayout?.invoke()
                if (finished) {
                    saveScreenFrac(vm.img.id)
                    if (lastStoredScale1x) {
                        lastStoredScale1x = false
                        val ctx = applicationContext
                        val id = vm.img.id
                        thread { ImageStore.update(ctx, id) { it.copy(settings = it.settings.copy(scale1x = false)) } }
                    }
                }
            }
        }
        root.addView(resizeOverlay, FrameLayout.LayoutParams(-1, -1))
        // the window: the tab bar on top, the machine's screen below it
        val strip = ComposeView(this).apply {
            setContent { AemuTheme(forceDark = true) { TabBarHost() } }
        }
        tabStripView = strip
        val wrapper = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(0xff000000.toInt())
            addView(strip, android.widget.LinearLayout.LayoutParams(-1, -2))
            addView(root, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
        }
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(wrapper) { _, insets ->
            cutoutInsets = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.displayCutout())
            applyCutoutBarrier()
            insets
        }
        // a tab dragged over the window offers to share the screen (windows of a split don't take drops: two machines at most)
        val drop = SplitDropView(this) { id, pos -> splitWith(id, pos) }
        dropView = drop
        val stack = FrameLayout(this).apply {
            addView(wrapper, FrameLayout.LayoutParams(-1, -1))
            addView(drop, FrameLayout.LayoutParams(-1, -1))
        }
        setContentView(stack)
        applyPane(TabRegistry.entryOf(applicationContext, vm.img.id)?.paneOf(vm.img.id))

        // экран гостя вписываем с сохранением пропорций над панелью кнопок
        updateGuestLayout = layout@{
            if (root.width <= 0 || root.height <= 0) return@layout
            val aw = root.width - root.paddingLeft - root.paddingRight
            val ah = root.height - root.paddingTop - root.paddingBottom
            val look = vmTheme.inMode(skinMode)
            val skin = look.skinScreen.takeIf { look.isSkin }
            val skinPic = skinSize
            val fv = frameView
            // A device skin fits the room the bar leaves, whichever way the host is held: the bar sits at the bottom, or (a host turned to
            // landscape with the bar kept on the device's own edge) at a side. The picture is never stretched to the window.
            if (skin != null && skinPic != null && fv != null) {
                val room = DisplayGeometry.available(aw, ah, controlsHeightPx, controlsTurns, false)
                val turns = look.skinTurns
                val l = app.aemu.core.DeviceSkin.layout(room.width, room.height, skinPic.first, skinPic.second,
                    skin, look.skinKeys, gw, gh, offsetX = room.left, offsetY = room.top,
                    led = look.skinLed ?: app.aemu.core.SkinPoint.aboveScreen(skin), guestTurns = turns)
                fun place(v: View, b: app.aemu.core.DeviceSkin.Box) {
                    val p = v.layoutParams as FrameLayout.LayoutParams
                    if (p.width != b.width || p.height != b.height || p.leftMargin != b.left || p.topMargin != b.top || p.gravity != (Gravity.LEFT or Gravity.TOP)) {
                        p.width = b.width; p.height = b.height; p.gravity = Gravity.LEFT or Gravity.TOP
                        p.leftMargin = b.left; p.topMargin = b.top
                        v.layoutParams = p
                    }
                }
                place(fv, l.image)
                // the guest's own view is laid out in its own shape and turned: its touches (and the picture on the GPU path) turn with it
                place(box, l.guestView)
                box.rotation = turns * 90f
                syncGuestSurface(turns != 0)
                guest.roundTouch = look.skinRound
                cutoutView?.let { cv ->
                    // the cutout, the overlay and the round bezel stay as the phone has them: they lie over the turned screen, unturned
                    place(cv, l.guest)
                    cv.round = look.skinRound
                    cv.bezelColor = vmTheme.frameColor
                    cv.bezel = if (look.skinRound) skinBitmap else null
                    if (look.skinRound && l.image.width > 0 && l.image.height > 0) cv.bezelSrc = android.graphics.RectF(
                        (l.guest.left - l.image.left).toFloat() / l.image.width, (l.guest.top - l.image.top).toFloat() / l.image.height,
                        (l.guest.right - l.image.left).toFloat() / l.image.width, (l.guest.bottom - l.image.top).toFloat() / l.image.height)
                    cv.visibility = if (cutoutWanted || look.skinRound) View.VISIBLE else View.GONE
                }
                if (guestTopPx != l.guest.top) guestTopPx = l.guest.top
                if (skinLayout != l) skinLayout = l
                return@layout
            }
            if (skinLayout != null) skinLayout = null
            cutoutView?.let { it.visibility = View.GONE; it.round = false; it.bezel = null }  // the cutout belongs to the skin picture: without the skin there is nothing to match
            guest.roundTouch = false
            syncGuestSurface(false)
            fv?.let { v ->
                val p = v.layoutParams as FrameLayout.LayoutParams
                if (p.width != -1 || p.height != -1 || p.leftMargin != 0 || p.topMargin != 0) {
                    p.width = -1; p.height = -1; p.leftMargin = 0; p.topMargin = 0
                    v.layoutParams = p
                }
            }
            val rw = root.width - root.paddingLeft - root.paddingRight
            val rh = root.height - root.paddingTop - root.paddingBottom
            val area = DisplayGeometry.available(rw, rh, controlsHeightPx, controlsTurns, s.hostResolution)
            val minW = maxOf((96 * resources.displayMetrics.density).toInt(), area.width / 5)
            val minH = maxOf((96 * resources.displayMetrics.density).toInt(), area.height / 5)
            val frac = userFrac
            val fit = when {
                scale1x -> DisplayGeometry.fit(rw, rh, gw, gh, controlsHeightPx, controlsTurns, s.hostResolution, scale1x = true)
                frac != null -> DisplayGeometry.place(area, frac, minW, minH)
                else -> DisplayGeometry.fit(rw, rh, gw, gh, controlsHeightPx, controlsTurns, s.hostResolution)
            }
            val overlayMinW = minOf(minW, fit.width)
            val overlayMinH = minOf(minH, fit.height)
            resizeOverlay?.let { o ->
                if (o.area != area || o.screen != fit || o.minWidth != overlayMinW || o.minHeight != overlayMinH) {
                    o.area = area; o.screen = fit; o.minWidth = overlayMinW; o.minHeight = overlayMinH; o.invalidate()
                }
            }
            val w = fit.width
            val h = fit.height
            val lp = box.layoutParams as FrameLayout.LayoutParams
            val left = fit.left
            val top = fit.top
            if (guestTopPx != top) guestTopPx = top
            box.rotation = 0f
            if (lp.width != w || lp.height != h || lp.topMargin != top || lp.leftMargin != left) {
                lp.width = w; lp.height = h
                lp.gravity = Gravity.LEFT or Gravity.TOP
                lp.leftMargin = left; lp.topMargin = top
                box.layoutParams = lp
            }
        }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateGuestLayout?.invoke() }

        frameCallback = guest::framePosted
        vm.onFrame = frameCallback
        screenTimingCallback = { "requested_hz=$refreshTick\n" + guest.frameTiming() }
        vm.screenTiming = screenTimingCallback
        state = vm.state
        logLines.addAll(vm.lines().takeLast(200))
        stateListener = { st: GuestVm.State -> runOnUiThread { state = st } }
        vm.onState(stateListener!!)
        adbdUp = vm.adbdUp
        adbdListener = { up: Boolean -> runOnUiThread { adbdUp = up } }
        vm.onAdbd(adbdListener!!)
        vm.mic.onPermissionNeeded = { runOnUiThread { askMic.launch(android.Manifest.permission.RECORD_AUDIO) } }
        vm.cameraFeed.onPermissionNeeded = { runOnUiThread { askCamera.launch(android.Manifest.permission.CAMERA) } }
        led = vm.lights.current
        ledListener = { l: app.aemu.core.Lights.Led? -> runOnUiThread { led = l } }
        vm.lights.onChange(ledListener!!)
        logListener = { line: String -> runOnUiThread { logLines.add(line); if (logLines.size > 400) logLines.removeRange(0, logLines.size - 400) } }
        vm.onLog(logListener!!)
        guest.start()
        resetMenuOffset() // every start of the emulator puts the menu button back in its corner

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when (VmUiPolicy.back(showLog, vm.settings.hideMenuButton)) {
                    VmUiPolicy.BackAction.CLOSE_LOG -> { showLog = false; menuOpen = false }
                    VmUiPolicy.BackAction.OPEN_MENU -> menuOpen = true
                    VmUiPolicy.BackAction.GUEST_BACK -> vm.input.press(InputService.KEY_BACK)
                }
            }
        })

        registerShell()
        val needed = buildList {
            if (s.camera && vm.cameraSupported &&
                checkSelfPermission(android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                add(android.Manifest.permission.CAMERA)
            if (s.microphone && vm.microphoneSupported &&
                checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                add(android.Manifest.permission.RECORD_AUDIO)
            if (vm.bluetoothWantsHostPermission) addAll(BluetoothPermissions.missing(this@VmActivity))
        }
        if (needed.isNotEmpty() && (vm.state == GuestVm.State.STOPPED || vm.state == GuestVm.State.FAILED)) {
            hostPermissions.launch(needed.toTypedArray())
        } else bootIfStopped()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!::vm.isInitialized) return
        resetMenuOffset() // the emulator is opened again: menu button back in its corner
        val id = intent.getStringExtra(EXTRA_ID) ?: vm.img.id
        val charging = intent.getBooleanExtra(EXTRA_LOW_POWER, false)
        val recovery = intent.getBooleanExtra(EXTRA_RECOVERY, false)
        if (id != vm.img.id || (charging && !vm.lowPowerBoot) || (recovery && !vm.recoveryMode)) {
            if (!endingVm.compareAndSet(false, true)) return
            heldNavKeys.releaseAll()
            thread { vm.stop(); VmHost.vm = null; runOnUiThread { restartProcess(id, recovery, charging) } }
        }
    }

    override fun onResume() {
        super.onResume()
        windowTurns = windowManager.defaultDisplay.rotation
        hostUi = app.aemu.AppPrefs.hostUiOptions(this)
        tabBarHidden = app.aemu.AppPrefs.tabBarHidden(this) // another machine's window may have changed it
        applyTabBar()
        applyVmTheme()
        applyCutoutBarrier()
        if (::vm.isInitialized) {
            val storedScale1x = runCatching { ImageStore.get(this, vm.img.id)?.settings?.scale1x }.getOrNull()
            if (storedScale1x != null && storedScale1x != lastStoredScale1x) {
                lastStoredScale1x = storedScale1x
                scale1x = storedScale1x
                if (storedScale1x) {
                    if (resizeMode) applyResizeMode(false)
                    if (userFrac != null) { userFrac = null; saveScreenFrac(vm.img.id) }
                }
                updateGuestLayout?.invoke()
            }
        }
        if (::vm.isInitialized && guestOnTexture) texSurface?.let { if (it.isValid && vm.surface == null) vm.surface = it }
        orientationListener?.enable()
        if (::vm.isInitialized && vm.nfcActive) vm.nfc.attach(this)
        if (::vm.isInitialized) { vm.cameraVisible(true); vm.micVisible(true); vm.motionVisible(true); if (vm.engine == Engine.N64) vm.sensors.resume(true) }
    }

    override fun onPause() {
        if (::vm.isInitialized && vm.nfcActive) vm.nfc.detach(this)
        captureThumbnail()
        orientationListener?.disable()
        heldNavKeys.releaseAll()
        // a window of a split stays on screen (paused, not stopped) while the other is in front: its machine keeps its feeds
        if (::vm.isInitialized && panePos == null) hideFeeds()
        super.onPause()
    }

    override fun onStop() {
        if (::vm.isInitialized && panePos != null) hideFeeds()
        // a SurfaceView loses its surface when the window goes away and the guest's frames are dropped; a TextureView keeps its own, and
        // nothing would take the frames from it: let go of it here, the guest takes it again in onResume
        if (::vm.isInitialized && guestOnTexture && texSurface != null && vm.surface === texSurface) vm.surface = null
        super.onStop()
    }

    private fun hideFeeds() {
        vm.cameraVisible(false); vm.micVisible(false); vm.motionVisible(false)
        if (vm.engine == Engine.N64) vm.sensors.resume(false)
    }

    override fun onConfigurationChanged(config: android.content.res.Configuration) {
        super.onConfigurationChanged(config)
        windowTurns = windowManager.defaultDisplay.rotation
        heldNavKeys.releaseAll()
        // a screen rectangle the person dragged out is kept per orientation: fractions of a portrait area do not suit a landscape one
        if (::vm.isInitialized) userFrac = loadScreenFrac(vm.img.id)
        applyPane(panePos) // the halves follow the screen's new shape
        updateGuestLayout?.invoke()
    }

    private fun rotateScreen() {
        if (!vm.simulateRotation()) toast(getString(R.string.m_rotate_failed))
        else toast(getString(R.string.m_rotate_simulated))
    }

    private fun simulateFold(targetState: FoldState? = null) {
        if (!::vm.isInitialized) return
        val newFold = vm.simulateFold(targetState)
        if (vmTheme.skinAlt != null) {
            skinMode = if (newFold == FoldState.FOLDED) 1 else 0
            applyVmTheme()
        }
        val label = when (newFold) {
            FoldState.UNFOLDED -> getString(R.string.m_fold_unfolded)
            FoldState.HALF_OPENED -> getString(R.string.m_fold_half)
            FoldState.FOLDED -> getString(R.string.m_fold_closed)
        }
        toast(getString(R.string.m_fold_simulated, label))
    }

    private fun applyCutoutBarrier() {
        val root = vmRoot ?: return
        val inset = if (hostUi.cutoutBarrier) cutoutInsets else androidx.core.graphics.Insets.NONE
        // the tab bar sits at the very top of the window and takes the top cutout itself; with the bar folded away the guest
        // goes up to the edge of the screen (under the camera hole) unless the cutout barrier is switched on
        val top = if (tabBarShown() || !hostUi.cutoutBarrier) 0 else cutoutInsets.top
        root.setPadding(inset.left, top, inset.right, inset.bottom)
        tabStripView?.setPadding(cutoutInsets.left, cutoutInsets.top, cutoutInsets.right, 0)
        updateGuestLayout?.invoke()
    }

    /** Отладка: adb shell am broadcast -a app.aemu.SHELL --es cmd "dumpsys power" → run/shell.out */
    private var shellRx: android.content.BroadcastReceiver? = null
    private fun registerShell() {
        if (!app.aemu.BuildConfig.DEBUG) return
        val rx = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                // --es keys "116d 115 116u": raw guest key codes, d/u = down/up only, bare = press
                i.getStringExtra("keys")?.let { ks ->
                    thread {
                        for (k in ks.split(' ').filter { it.isNotBlank() }) {
                            val code = k.trimEnd('d', 'u').toIntOrNull() ?: continue
                            when { k.endsWith("d") -> vm.input.key(code, true); k.endsWith("u") -> vm.input.key(code, false)
                                else -> { vm.input.key(code, true); Thread.sleep(80); vm.input.key(code, false) } }
                            Thread.sleep(150)
                        }
                    }
                    return
                }
                i.getStringExtra("sms")?.let { sendSms("+15550001234", it); return }
                // --es wea "text" [--ei weatype 0..4]: wireless emergency alert (presidential, extreme, severe, AMBER, test)
                i.getStringExtra("wea")?.let { sendAlert(AlertType.values().getOrElse(i.getIntExtra("weatype", 0)) { AlertType.PRESIDENTIAL }, it); return }
                if (i.getBooleanExtra("shot", false)) { runOnUiThread { screenshot() }; return }
                // --ez frames true --es out <name>: the count of frames shown and the clock, for the testers
                if (i.getBooleanExtra("frames", false)) {
                    val name = i.getStringExtra("out")?.takeIf { it.matches(Regex("[A-Za-z0-9_.-]+")) } ?: "frames.out"
                    java.io.File(vm.paths.bin, name).writeText("shown=${guest.shown} direct=${guest.passthrough} ms=${android.os.SystemClock.uptimeMillis()}\n")
                    return
                }
                if (i.hasExtra("adb")) { vm.adb.setEnabled(i.getBooleanExtra("adb", false)); return }
                val cmd = i.getStringExtra("cmd") ?: return
                // своё имя файла на каждую команду: медленная предыдущая команда не затрёт ответ
                val name = i.getStringExtra("out")?.takeIf { it.matches(Regex("[A-Za-z0-9_.-]+")) } ?: "shell.out"
                thread {
                    val out = runCatching { vm.guestShell(cmd, 120_000) }.getOrElse { it.toString() }
                    val tmp = java.io.File(vm.paths.bin, "$name.tmp")
                    tmp.writeText(out + "\n<<done>>\n"); tmp.renameTo(java.io.File(vm.paths.bin, name))
                }
            }
        }
        shellRx = rx
        val f = android.content.IntentFilter("app.aemu.SHELL")
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(rx, f, Context.RECEIVER_EXPORTED) else registerReceiver(rx, f)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val code = map(keyCode) ?: return super.onKeyDown(keyCode, event)
        if (event.repeatCount == 0) vm.input.key(code, true)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        val code = map(keyCode) ?: return super.onKeyUp(keyCode, event)
        vm.input.key(code, false)
        return true
    }

    private fun recoveryKeys() = ::vm.isInitialized && vm.recoveryMode

    private fun map(k: Int): Int? = if (::vm.isInitialized && LegacyFirmware.isPreRelease(vm.img.release)) LegacyKeys.fromAndroid(k) else when (k) {
        KeyEvent.KEYCODE_VOLUME_UP -> InputService.KEY_VOLUMEUP
        KeyEvent.KEYCODE_VOLUME_DOWN -> InputService.KEY_VOLUMEDOWN
        KeyEvent.KEYCODE_MENU -> InputService.KEY_MENU
        KeyEvent.KEYCODE_SEARCH -> InputService.KEY_SEARCH
        // a keyboard or D-pad on the host drives the recovery's menu (CWM and stock take arrows/Enter as well as volume/power)
        KeyEvent.KEYCODE_DPAD_UP -> if (recoveryKeys()) InputService.KEY_UP else null
        KeyEvent.KEYCODE_DPAD_DOWN -> if (recoveryKeys()) InputService.KEY_DOWN else null
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER ->
            if (recoveryKeys()) InputService.KEY_ENTER else null
        else -> null
    }

    override fun onDestroy() {
        if (::vm.isInitialized) {
            // a window that goes (tab minimized) leaves the machine running: take this window's hooks off it
            vm.resurface = null
            if (vm.onFrame === frameCallback) vm.onFrame = null
            if (vm.screenTiming === screenTimingCallback) vm.screenTiming = null
            stateListener?.let { vm.removeOnState(it) }
            adbdListener?.let { vm.removeOnAdbd(it) }
            logListener?.let { vm.removeOnLog(it) }
            ledListener?.let { vm.lights.removeOnChange(it) }
        }
        tabCloseReceiver?.let { runCatching { unregisterReceiver(it) } }
        tabCloseReceiver = null
        tabStripView = null
        orientationListener?.disable()
        vmRoot = null
        heldNavKeys.releaseAll()
        vnc?.stop(); vnc = null; vncOn = false
        recorder?.let { r -> recorder = null; recOn = false; thread { r.stop() } }
        if (::guest.isInitialized) guest.stop()
        shellRx?.let { runCatching { unregisterReceiver(it) } }
        guestShellSession?.close()
        super.onDestroy()
    }

    /** The tab bar of this window; this machine's own tab is the selected one. */
    @Composable
    private fun TabBarHost() {
        val tabs by rememberVmTabs()
        VmTabStrip(
            tabs = tabs, current = vm.img.id, topInset = false, allowSplitDrag = panePos == null, inSplit = panePos != null,
            onCloseCurrent = { shutdown -> if (shutdown) stopVm() else minimizeTab() },
            onHide = { foldTabBar(true) },
        )
    }

    /**
     * Fits this window to its tab. In a tab of two machines each machine has a window of its own, half of the screen, with
     * its own tab bar, navigation bar and menu button: the base window is a normal fullscreen-type window made smaller, the
     * overlay window is a translucent one on top of the other half (the base window stays visible beneath it).
     */
    private fun applyPane(pos: Char?) {
        panePos = pos
        val real = android.graphics.Point()
        windowManager.defaultDisplay.getRealSize(real)
        val gap = (2 * resources.displayMetrics.density).toInt().coerceAtLeast(2)
        val (w, h) = SplitLayout.paneSize(pos, real.x, real.y, gap)
        window.setGravity(when (pos) {
            'T' -> android.view.Gravity.TOP
            'B' -> android.view.Gravity.BOTTOM
            'L' -> android.view.Gravity.LEFT
            'R' -> android.view.Gravity.RIGHT
            else -> android.view.Gravity.NO_GRAVITY
        })
        window.setLayout(w, h)
        dropView?.accepting = pos == null
        applyTabBar()
    }

    /** one tab bar per screen: the bottom half has none (left and right halves both touch the top); the person can fold it away */
    private fun tabBarShown() = panePos != 'B' && !tabBarHidden

    private fun applyTabBar() {
        tabStripView?.visibility = if (tabBarShown()) android.view.View.VISIBLE else android.view.View.GONE
        applyCutoutBarrier() // also fits the guest screen to the room that is left
    }

    private fun foldTabBar(hidden: Boolean) {
        if (tabBarHidden == hidden) return
        tabBarHidden = hidden
        runCatching { app.aemu.AppPrefs.setTabBarHidden(applicationContext, hidden) }
        applyTabBar()
    }

    /** The list of tabs changed: follow it (this machine's tab may have become a split, or stopped being one, or gone). */
    private fun onTabsChanged() {
        if (!::vm.isInitialized || isFinishing || isDestroyed) return
        val id = vm.img.id
        val tab = TabRegistry.entryOf(applicationContext, id)
        if (tab == null) { finish(); return }
        if (tab.isOverlay(id) != overlayVariant) {
            // the other kind of window is the right one now: open it (only if this one is on screen; else it is made when the tab is opened)
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) TabNav.openTab(this, tab)
            finish()
            return
        }
        applyPane(tab.paneOf(id))
    }

    /** A tab was dropped on the [pos] edge of this window: its machine takes that half, this one the other. */
    private fun splitWith(draggedId: String, pos: Char) {
        val app = applicationContext
        val me = vm.img.id
        if (VmSlots.slotOf(app, draggedId) == null || !TabRegistry.split(app, me, draggedId, pos)) {
            toast(getString(R.string.tab_split_failed)); return
        }
        TabRegistry.entryOf(app, me)?.let { tab ->
            applyPane(tab.paneOf(me)) // at once: this window is paused as soon as the other comes up
            TabNav.openTab(this, tab)
        }
    }

    /** Closes this tab; the machine keeps running in its process and can be opened again from the library. */
    private fun minimizeTab() {
        heldNavKeys.releaseAll()
        val id = vm.img.id
        TabNav.go(this, TabNav.neighbor(applicationContext, id))
        TabRegistry.close(applicationContext, id)
        finish()
    }

    /** Another window (a tab's close button) asks this machine's window to go. */
    private fun registerTabCloseReceiver() {
        val rx = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { onTabsChanged() }
        }
        tabCloseReceiver = rx
        val filter = android.content.IntentFilter(TabRegistry.ACTION_CHANGED)
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(rx, filter, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(rx, filter)
    }

    private fun stopVm() {
        if (!endingVm.compareAndSet(false, true)) return
        val id = vm.img.id
        val app = applicationContext
        val inFront = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) && !isFinishing && !isDestroyed
        val next = TabNav.neighbor(app, id)
        thread {
            runCatching { vm.stop() }
            VmHost.vm = null
            TabRegistry.close(app, id)
            // only this window goes (the other tabs and the library share the task): show a neighbour, then close this one
            runOnUiThread { if (!isDestroyed) { if (inFront) TabNav.go(this, next); finish() } }
            Thread.sleep(300)
            // GL-мост нельзя поднять повторно в том же процессе — процесс :vm уходит вместе с машиной
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    private enum class Dlg { NONE, NFC, GPS, SMS, CALL, WEA, BATTERY, FINGERPRINT, ADB, SHELL, ACTIVITIES, DEVICE, THERMAL, NETDEBUG, INSTALL_APP, BLUETOOTH, CAMERA }

    // position of the floating menu button; only lasts until the emulator is started again (see resetMenuOffset)
    private var menuOffset by mutableStateOf(Offset.Zero)
    // the "border" the button cannot be dragged past: the screen area (minus a margin) and the button's own size, in px
    private var menuArea by mutableStateOf(androidx.compose.ui.unit.IntSize.Zero)
    private var menuSize by mutableStateOf(androidx.compose.ui.unit.IntSize.Zero)
    private var menuOpen by mutableStateOf(false)
    private var showLog by mutableStateOf(false)
    /** [o] pulled back inside the screen border; also fixes a saved position that no longer fits (rotation, other screen size) */
    private fun clampMenuOffset(o: Offset): Offset {
        val (x, y) = VmUiPolicy.clampMenuOffset(o.x, o.y, menuArea.width, menuArea.height, menuSize.width, menuSize.height)
        return Offset(x, y)
    }
    /** Puts the button back in its corner; done every time the emulator is started or opened again. */
    private fun resetMenuOffset() { menuOffset = Offset.Zero }

    // Mini floating button bar (hold the bar, move it away; dock it again from the menu). Kept per machine, as fractions of
    // the area it may travel in, so it comes back where it was left and never ends up off screen.
    private var navFloating by mutableStateOf(false)
    private var navFloatFrac by mutableStateOf(Offset(0.5f, 0.85f))
    private var navFloatArea by mutableStateOf(androidx.compose.ui.unit.IntSize.Zero)
    private var navFloatAreaRoot by mutableStateOf(Offset.Zero)
    private var navFloatSize by mutableStateOf(androidx.compose.ui.unit.IntSize.Zero)
    private var navTrackballBounds: androidx.compose.ui.geometry.Rect? = null
    private fun loadNavFloat(id: String) {
        val v = app.aemu.core.FloatingNavPolicy.decode(getSharedPreferences("vm_nav_float", MODE_PRIVATE).getString(id, null)) ?: return
        navFloating = v.first; navFloatFrac = Offset(v.second, v.third)
    }
    private fun saveNavFloat(id: String) {
        getSharedPreferences("vm_nav_float", MODE_PRIVATE).edit()
            .putString(id, app.aemu.core.FloatingNavPolicy.encode(navFloating, navFloatFrac.x, navFloatFrac.y)).apply()
    }
    /** The finger (in root pixels) carries the pill's centre: pulled inside the area by the pill's measured size. */
    private fun moveNavFloatTo(rootX: Float, rootY: Float) {
        val (fx, fy) = app.aemu.core.FloatingNavPolicy.fractionOf(rootX - navFloatAreaRoot.x, rootY - navFloatAreaRoot.y, navFloatArea.width, navFloatArea.height)
        val (cx, cy) = app.aemu.core.FloatingNavPolicy.clampFraction(fx, fy, navFloatArea.width, navFloatArea.height, navFloatSize.width, navFloatSize.height)
        navFloatFrac = Offset(cx, cy)
    }
    private fun dragNavFloat(d: Offset) {
        val w = navFloatArea.width.toFloat().coerceAtLeast(1f); val h = navFloatArea.height.toFloat().coerceAtLeast(1f)
        val (cx, cy) = app.aemu.core.FloatingNavPolicy.clampFraction(navFloatFrac.x + d.x / w, navFloatFrac.y + d.y / h,
            navFloatArea.width, navFloatArea.height, navFloatSize.width, navFloatSize.height)
        navFloatFrac = Offset(cx, cy)
    }

    private var navCollapsed by mutableStateOf(false)
    private var navHandleEdge by mutableStateOf(0)
    private var navHandleOffset by mutableStateOf(Offset.Zero)
    private var navHandlePlaced = false
    private var navHandleArea by mutableStateOf(androidx.compose.ui.unit.IntSize.Zero)
    private var navHandleSize by mutableStateOf(androidx.compose.ui.unit.IntSize.Zero)
    private fun clampNavHandle(o: Offset): Offset {
        val maxX = (navHandleArea.width - navHandleSize.width).coerceAtLeast(0).toFloat()
        val maxY = (navHandleArea.height - navHandleSize.height).coerceAtLeast(0).toFloat()
        val x = if (o.x.isFinite()) o.x.coerceIn(0f, maxX) else maxX / 2f
        val y = if (o.y.isFinite()) o.y.coerceIn(0f, maxY) else maxY
        return Offset(x, y)
    }
    private fun snapNavHandle(o: Offset): Offset {
        val w = navHandleArea.width.toFloat()
        val h = navHandleArea.height.toFloat()
        val bw = navHandleSize.width.toFloat()
        val bh = navHandleSize.height.toFloat()
        val dBottom = h - o.y - bh
        val dTop = o.y
        val dStart = o.x
        val dEnd = w - o.x - bw
        navHandleEdge = when (minOf(minOf(dBottom, dTop), minOf(dStart, dEnd))) {
            dBottom -> 0
            dTop -> 1
            dStart -> 2
            else -> 3
        }
        return when (navHandleEdge) {
            0 -> Offset(o.x, h - bh)
            1 -> Offset(o.x, 0f)
            2 -> Offset(0f, o.y)
            else -> Offset(w - bw, o.y)
        }
    }

    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) vm.mic.permissionGranted() }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private fun toast(msg: String) = runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }

    private fun applyResizeMode(on: Boolean) {
        resizeMode = on
        resizeOverlay?.visibility = if (on) View.VISIBLE else View.GONE
        if (on) { updateGuestLayout?.invoke(); toast(getString(R.string.vi_resize_hint)) }
    }

    private fun applyScale1x(on: Boolean) {
        if (!::vm.isInitialized) return
        scale1x = on
        lastStoredScale1x = on
        if (on) {
            if (resizeMode) applyResizeMode(false)
            if (userFrac != null) { userFrac = null; saveScreenFrac(vm.img.id) }
        }
        val ctx = applicationContext
        val id = vm.img.id
        thread { ImageStore.update(ctx, id) { it.copy(settings = it.settings.copy(scale1x = on)) } }
        updateGuestLayout?.invoke()
    }

    /** The key of the saved screen rectangle: one per window orientation (portrait keeps the plain id, so saved ones stay valid). */
    private fun screenFracKey(id: String) =
        if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) "$id#land" else id

    private fun loadScreenFrac(id: String): app.aemu.core.DisplayGeometry.Frac? = runCatching {
        val v = getSharedPreferences("vm_screen_rect", MODE_PRIVATE).getString(screenFracKey(id), null)?.split(',')?.map { it.toFloat() }
        if (v != null && v.size == 4 && v.all { it.isFinite() } && v[2] > 0f && v[3] > 0f)
            app.aemu.core.DisplayGeometry.Frac(v[0], v[1], v[2], v[3]) else null
    }.getOrNull()

    private fun saveScreenFrac(id: String) {
        val f = userFrac
        getSharedPreferences("vm_screen_rect", MODE_PRIVATE).edit().apply {
            if (f == null) remove(screenFracKey(id)) else putString(screenFracKey(id), "${f.left},${f.top},${f.width},${f.height}")
        }.apply()
    }

    private fun guestAsync(cmd: String, done: ((String) -> Unit)? = null) {
        thread { val out = runCatching { vm.guestShell(cmd, 60_000) }.getOrElse { it.toString() }; done?.invoke(out) }
    }

    /** Quote for the guest's /system/bin/sh. */
    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    private fun pasteToGuest() {
        val text = getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isEmpty()) { toast(getString(R.string.m_clip_empty)); return }
        // Normalize line endings and truncate extreme paste payloads
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val safeLines = if (lines.size > 150) lines.take(150) else lines
        val script = buildString {
            for ((i, line) in safeLines.withIndex()) {
                if (line.isNotEmpty()) {
                    val escaped = line.replace(" ", "%s")
                    append("input text ").append(q(escaped)).append("; ")
                }
                if (i < safeLines.lastIndex) {
                    append("input keyevent 66; ")
                }
            }
        }
        guestAsync(script)
    }

    /** Packs all host/guest logs + a state snapshot into a zip in Downloads (works without root and without a running guest). */
    private fun saveLogs() {
        toast(getString(R.string.m_save_logs_start))
        thread {
            val r = runCatching { app.aemu.core.DiagExport.export(applicationContext, vm) }
            runOnUiThread {
                Toast.makeText(this, r.fold({ getString(R.string.m_save_logs_ok, it) }, { getString(R.string.m_save_logs_fail, it.toString().take(160)) }), Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Modified for AEmulator Plus: the same zip as [saveLogs], written to the file the save picker returned. */
    private fun saveLogsTo(uri: android.net.Uri) {
        toast(getString(R.string.m_save_logs_start))
        thread {
            val r = runCatching {
                val out = contentResolver.openOutputStream(uri, "wt") ?: error("cannot open the file")
                app.aemu.core.DiagExport.exportTo(applicationContext, vm, out)
                uri.path ?: uri.toString()
            }
            runOnUiThread {
                Toast.makeText(this, r.fold({ getString(R.string.m_save_logs_ok, it) }, { getString(R.string.m_save_logs_fail, it.toString().take(160)) }), Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Where the GPU's frames of the guest land: the [surfaceView] normally, the [textureView] while the guest's display is turned on a skin
     * (only a TextureView can be rotated). Nothing happens for a guest that does not draw through a surface (fb0 is turned like any view).
     */
    private fun syncGuestSurface(wantTexture: Boolean) {
        val tv = textureView ?: return
        if (!::surfaceView.isInitialized || !guestGpuView) return
        if (wantTexture == guestOnTexture) return
        guestOnTexture = wantTexture
        if (wantTexture) {
            // the texture's surface is handed over as soon as it exists; the SurfaceView's old one is dropped only if it is still the guest's
            surfaceView.visibility = View.GONE
            tv.visibility = View.VISIBLE
            texSurface?.let { if (it.isValid) vm.surface = it }
        } else {
            surfaceView.visibility = View.VISIBLE
            tv.visibility = View.GONE
            if (surfaceView.holder.surface.isValid) vm.surface = surfaceView.holder.surface
        }
    }

    /** the view that shows the GPU's frames is there and has a size (see [copyGpuFrame]) */
    private fun gpuFrameReady(): Boolean {
        val tv = textureView
        return if (guestOnTexture && tv != null) tv.isAvailable && tv.width > 0 && tv.height > 0
        else surfaceView.width > 0 && surfaceView.height > 0 && surfaceView.holder.surface.isValid
    }

    private fun gpuFrameWidth() = if (guestOnTexture) textureView?.width ?: 0 else surfaceView.width
    private fun gpuFrameHeight() = if (guestOnTexture) textureView?.height ?: 0 else surfaceView.height

    /**
     * Copies the GPU's current frame of the guest into [into] (scaled to it), however it is shown: PixelCopy of the SurfaceView, or the
     * TextureView's own copy. The frame is the guest's own, never the turned one a skin shows. [done] runs on [handler]'s thread.
     */
    private fun copyGpuFrame(into: android.graphics.Bitmap, handler: android.os.Handler, done: (Boolean) -> Unit) {
        val tv = textureView
        if (guestOnTexture && tv != null) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val ok = runCatching { tv.isAvailable && tv.getBitmap(into) != null }.getOrDefault(false)
                handler.post { done(ok) }
            }
        } else {
            android.view.PixelCopy.request(surfaceView, into, { res -> done(res == android.view.PixelCopy.SUCCESS) }, handler)
        }
    }

    /** Switches the skin to its other display mode (a key zone "mode" of the skin does this). */
    private fun switchSkinMode() {
        if (vmTheme.skinAlt == null) return
        heldNavKeys.releaseAll()
        skinMode = 1 - skinMode
        applyVmTheme()
        if (::vm.isInitialized) {
            val targetFold = if (skinMode == 1) FoldState.FOLDED else FoldState.UNFOLDED
            simulateFold(targetFold)
        }
    }

    /** Reads the selected VM theme: the bar follows [vmTheme]; the frame (colour or picture) and screen corners are set here. */
    private fun applyVmTheme() {
        // the machine's own skin, else the one chosen in the app settings; read from the store so a choice made while it runs is seen on resume
        val themeId = if (::vm.isInitialized) vm.img.id else intent.getStringExtra(EXTRA_ID) ?: VmHost.vm?.img?.id
        val themeSettings = runCatching { themeId?.let { ImageStore.get(this, it)?.settings } }.getOrNull()
            ?: if (::vm.isInitialized) vm.settings else VmHost.vm?.img?.settings
        val t = runCatching { app.aemu.core.VmThemes.forVm(this, themeSettings) }.getOrDefault(app.aemu.core.VmThemes.BUILT_IN[1])
        vmTheme = t
        if (t.skinAlt == null) skinMode = 0
        // what the skin wears now: its first look, or its second display mode
        val look = t.inMode(skinMode)
        val root = vmRoot ?: return
        root.setBackgroundColor(t.frameColor)
        frameView?.let { fv ->
            val bmp = app.aemu.core.VmThemes.imageFile(this, look)?.let { f ->
                runCatching {
                    // decoded no larger than about twice the screen: a phone photo would otherwise take tens of MB
                    val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(f.path, o)
                    val target = resources.displayMetrics.widthPixels.coerceAtLeast(1) * 2
                    var sample = 1
                    while (o.outWidth / (sample * 2) >= target) sample *= 2
                    android.graphics.BitmapFactory.decodeFile(f.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
                }.getOrNull()
            }
            fv.setImageBitmap(bmp)
            fv.visibility = if (bmp != null) View.VISIBLE else View.GONE
            fv.scaleType = if (look.isSkin) android.widget.ImageView.ScaleType.FIT_XY else android.widget.ImageView.ScaleType.CENTER_CROP
            skinSize = if (look.isSkin && bmp != null) bmp.width to bmp.height else null
            skinBitmap = if (look.isSkin) bmp else null
            root.post { updateGuestLayout?.invoke() }
        }
        cutoutView?.let { cv ->
            cv.cutout = if (look.isSkin) look.skinCutout else app.aemu.core.SkinCutout.NONE
            val pic = if (!look.isSkin) null else app.aemu.core.VmThemes.overlayFile(this, look)?.let { f ->
                runCatching {
                    val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(f.path, o)
                    var sample = 1
                    while (o.outWidth / (sample * 2) >= 2048) sample *= 2
                    android.graphics.BitmapFactory.decodeFile(f.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
                }.getOrNull()
            }
            cv.picture = pic
            cutoutWanted = look.isSkin && (look.skinCutout != app.aemu.core.SkinCutout.NONE || pic != null)
            if (!cutoutWanted) cv.visibility = View.GONE
        }
        if (::box.isInitialized) {
            val r = t.screenCorner * resources.displayMetrics.density
            box.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, r) }
            }
            box.clipToOutline = r > 0f
            box.invalidateOutline()
        }
    }

    /** The screen as it is now, for the phone of this firmware in the 3D library (only once the system has booted). */
    private fun captureThumbnail() {
        if (!::vm.isInitialized || vm.recoveryMode || vm.bootDoneAt == 0L) return
        val g = guest
        val dir = app.aemu.core.VmPaths(this, vm.img.id).dir
        if (g.w <= 0 || g.h <= 0) return
        if (g.passthrough && gpuFrameReady()) {
            // the copy scales into the (small) bitmap it is given
            val bmp = android.graphics.Bitmap.createBitmap(270, (270L * g.h / g.w).toInt().coerceIn(1, 810), android.graphics.Bitmap.Config.ARGB_8888)
            runCatching {
                copyGpuFrame(bmp, android.os.Handler(android.os.Looper.getMainLooper())) { ok ->
                    thread {
                        if (ok && !app.aemu.core.Screenshot.isBlank(bmp)) app.aemu.core.Screenshot.saveThumbnail(dir, bmp)
                        bmp.recycle()
                    }
                }
            }.onFailure { bmp.recycle() }
            return
        }
        val fb = g.fb; val fmt = g.format; val pages = g.pages; val page = g.shownPage
        thread { runCatching { app.aemu.core.Screenshot.thumbnailFromFb(dir, fb, g.w, g.h, fmt, pages, page) } }
    }

    /** raw fb0 → PNG in /sdcard/Pictures/AEmulator (see core/Screenshot.kt) */
    private fun screenshot() {
        val g = guest
        val vmId = vm.img.id
        val fmt = if (vm.recoveryMode) vm.recoveryFormat else g.format
        // in-app GPU bridge: the guest never writes fb0, the frame only exists on the SurfaceView
        if (g.passthrough && gpuFrameReady()) {
            val bmp = android.graphics.Bitmap.createBitmap(gpuFrameWidth(), gpuFrameHeight(), android.graphics.Bitmap.Config.ARGB_8888)
            val h = android.os.Handler(android.os.Looper.getMainLooper())
            runCatching {
                copyGpuFrame(bmp, h) { ok ->
                    thread {
                        val saved = if (ok)
                            runCatching { app.aemu.core.Screenshot.takeBitmap(this, vmId, bmp, g.w, g.h) }.getOrNull() else null
                        bmp.recycle()
                        toast(if (saved != null) getString(R.string.m_screenshot_saved, saved) else getString(R.string.m_failed))
                    }
                }
            }.onFailure { bmp.recycle(); toast(getString(R.string.m_failed)) }
            return
        }
        thread {
            val saved = runCatching { app.aemu.core.Screenshot.take(this, vmId, g.fb, g.w, g.h, fmt, g.pages, g.shownPage) }.getOrNull()
            toast(if (saved != null) getString(R.string.m_screenshot_saved, saved) else getString(R.string.m_failed))
        }
    }

    /**
     * The current frame at the guest's resolution as ARGB pixels: the fb0 file, or (in-app GPU bridge, where fb0 stays
     * empty) the SurfaceView through PixelCopy. Waits for the copy, so never call it on the main thread.
     */
    private fun grabFrame(px: IntArray): Boolean {
        val g = guest
        if (g.w <= 0 || g.h <= 0) return false
        // the screen can change size while the guest boots: a recording or VNC session keeps its size, so frames of another size are skipped
        if (px.size != g.w * g.h) return false
        if (!g.passthrough) {
            val fmt = if (vm.recoveryMode) vm.recoveryFormat else g.format
            return runCatching { app.aemu.core.Screenshot.readFrame(g.fb, g.w, g.h, fmt, g.pages, g.shownPage, px) }.getOrDefault(false)
        }
        val sw = gpuFrameWidth()
        val sh = gpuFrameHeight()
        if (sw <= 0 || sh <= 0 || !gpuFrameReady()) return false
        val tmp = grabScratch?.takeIf { it.width == sw && it.height == sh }
            ?: android.graphics.Bitmap.createBitmap(sw, sh, android.graphics.Bitmap.Config.ARGB_8888).also { grabScratch = it }
        val out = grabOut?.takeIf { it.width == g.w && it.height == g.h }
            ?: android.graphics.Bitmap.createBitmap(g.w, g.h, android.graphics.Bitmap.Config.ARGB_8888).also { grabOut = it }
        val done = java.util.concurrent.CountDownLatch(1)
        var ok = false
        runCatching {
            copyGpuFrame(tmp, android.os.Handler(grabThread.looper)) { r -> ok = r; done.countDown() }
        }.onFailure { return false }
        if (!done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS) || !ok) return false
        android.graphics.Canvas(out).drawBitmap(tmp, null, android.graphics.Rect(0, 0, out.width, out.height), null)
        out.getPixels(px, 0, g.w, 0, 0, g.w, g.h)
        return true
    }

    /** VNC on/off. Each session gets a password of its own, shown here and in the log. */
    private fun toggleVnc() {
        vnc?.let { it.stop(); vnc = null; vncOn = false; return }
        val w = guest.w
        val h = guest.h
        if (w <= 0 || h <= 0) { toast(getString(R.string.m_failed)); return }
        val password = (1..8).map { "abcdefghijkmnpqrstuvwxyz23456789".random() }.joinToString("")
        // another machine running at the same time may already hold the default port
        var vncPort = app.aemu.core.VncServer.DEFAULT_PORT
        var server: app.aemu.core.VncServer? = null
        for (p in vncPort until vncPort + 10) {
            val candidate = app.aemu.core.VncServer(p, password, w, h, vm.img.name, { px -> grabFrame(px) }, vm.input, vm::log)
            if (candidate.start()) { server = candidate; vncPort = p; break }
        }
        if (server == null) { toast(getString(R.string.m_failed)); return }
        vnc = server; vncOn = true
        val ip = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().asSequence().filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.asSequence() }.firstOrNull { it is java.net.Inet4Address }?.hostAddress
        }.getOrNull() ?: "127.0.0.1"
        val where = getString(R.string.m_vnc_started, "$ip:$vncPort", password)
        vm.log("vnc: $where")
        runOnUiThread { Toast.makeText(this, where, Toast.LENGTH_LONG).show() }
    }

    /** Screen recording on/off: an MP4 in the Movies folder of the guest's card (the phone's shared folder). */
    private fun toggleRecording() {
        recorder?.let { r ->
            recorder = null; recOn = false
            thread {
                r.stop()
                toast(getString(R.string.m_screenshot_saved, vm.img.sdcardPath.trimEnd('/') + "/Movies/" + r.file.name))
                // the guest's media scanner needs a booted Android; a file recorded earlier is picked up by its boot scan
                if (state == GuestVm.State.RUNNING && !vm.recoveryMode)
                    guestAsync("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file://${vm.img.sdcardPath.trimEnd('/')}/Movies/${r.file.name}")
            }
            return
        }
        val dir = app.aemu.core.Sdcard.hostDir(vm.paths)?.let { java.io.File(it, "Movies") }
        val w = guest.w
        val h = guest.h
        if (dir == null || w <= 0 || h <= 0) { toast(getString(R.string.m_failed)); return }
        val name = "aemu-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date()) + ".mp4"
        val r = app.aemu.core.ScreenRecorder(java.io.File(dir, name), w, h, { px -> grabFrame(px) }, vm::log, vm.audio)
        if (!r.start()) { toast(getString(R.string.m_failed)); return }
        recorder = r; recOn = true
    }

    // integrated adb shell: one persistent guest sh, history survives closing the dialog
    private var shellOut by mutableStateOf("")
    private var guestShellSession: app.aemu.core.GuestShell? = null
    private fun shellSession(): app.aemu.core.GuestShell =
        guestShellSession ?: app.aemu.core.GuestShell(vm) { chunk ->
            runOnUiThread { shellOut = (shellOut + chunk).takeLast(60_000) }
        }.also { guestShellSession = it }

    private fun runShellLine(raw: String) {
        var line = raw.trim()
        if (line.startsWith("adb shell")) line = line.removePrefix("adb shell").trim()
        shellOut = (shellOut + "$ $raw\n").takeLast(60_000)
        when (line) {
            "" -> return
            "clear" -> { shellOut = ""; return }
        }
        thread { shellSession().send(line) }
    }

    // APK, XAPK, APKS or APKM picked on the host: staged in the shared card folder, then installed by the guest's package
    // manager (Modified for AEmulator Plus: bundles and split APKs, see ApkInstaller; the file comes from the built-in file
    // browser, see rememberFilePicker in the overlay)
    private fun installApk(uri: android.net.Uri) {
        toast(getString(R.string.m_install_apk_start))
        thread { toast(app.aemu.core.ApkInstaller(this, vm).installUri(uri) { toast(it) }) }
    }

    // An app from the phone's own list: its base APK and the config splits that fit the guest (guests from Android 5.0) are
    // staged in the shared card and installed in one session by the guest's package manager, see ApkInstaller
    private fun installHostApp(hostApp: HostApp) {
        toast(getString(R.string.m_install_app_start, hostApp.label))
        thread {
            val files = hostAppApkFiles(this, hostApp.packageName, withSplits = vm.img.api >= 21)
            if (files.isEmpty()) { toast(getString(R.string.m_install_app_no_apk)); return@thread }
            toast(app.aemu.core.ApkInstaller(this, vm).installHostApp(files, hostApp.label))
        }
    }

    private fun sendSms(from: String, body: String) {
        thread {
            val sender = from.trim()
            val t0 = System.currentTimeMillis()
            val cmd = "content insert --uri content://sms/inbox " +
                "--bind address:s:${smsContentValue(sender)} --bind body:s:${smsContentValue(body)} " +
                "--bind read:i:0 --bind date:l:$t0"
            val out: String

            if (vm.ril.deliverSms(sender, body)) {
                toast(getString(R.string.m_sms_sent))
                Thread.sleep(12_000)
                SmsStore.ensureStored(vm.paths.root, sender, body, t0, vm::log)
                return@thread
            }
            if (vm.img.api < 16) {
                toast(getString(if (SmsStore.ensureStored(vm.paths.root, sender, body, t0, vm::log))
                    R.string.m_sms_inbox_saved else R.string.m_failed))
                return@thread
            }
            out = runCatching { vm.guestShell(cmd, 60_000) }.getOrElse { it.toString() }
            toast(if (out.isBlank()) getString(R.string.m_sms_inbox_saved) else out.trim().take(200))
        }
    }

    private fun smsContentValue(value: String): String =
        q(if (vm.img.api >= 30) value.replace("\\", "\\\\").replace(":", "\\:") else value)

    @Composable
    private fun SmsDialog(onDone: () -> Unit) {
        var from by remember { mutableStateOf("+10000000000") }
        var body by remember { mutableStateOf(getString(R.string.sms_default_body)) }
        AlertDialog(onDismissRequest = onDone,
            title = {
                VmDialogWindowConfig()
                Text(stringResource(R.string.m_sms))
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(from, { from = it },
                        label = { Text(stringResource(R.string.m_sms_from)) },
                        supportingText = { Text(stringResource(R.string.m_sms_sender_hint)) },
                        singleLine = true)
                    OutlinedTextField(body, { body = it }, label = { Text(stringResource(R.string.m_sms_body)) })
                }
            },
            confirmButton = { Button(onClick = { sendSms(from, body); onDone() }) { Text(stringResource(R.string.m_send)) } },
            dismissButton = { OutlinedButton(onClick = onDone) { Text(stringResource(R.string.close)) } })
    }

    private fun sendAlert(type: AlertType, text: String) {
        thread { toast(getString(if (vm.ril.deliverAlert(type, text.trim())) R.string.m_wea_sent else R.string.m_wea_failed)) }
    }

    private fun alertLabel(t: AlertType): String = getString(when (t) {
        AlertType.PRESIDENTIAL -> R.string.wea_presidential
        AlertType.EXTREME -> R.string.wea_extreme
        AlertType.SEVERE -> R.string.wea_severe
        AlertType.AMBER -> R.string.wea_amber
        AlertType.TEST -> R.string.wea_test
    })

    /** the text a new alert of this class starts with, until the user types their own */
    private fun alertDefaultBody(t: AlertType): String = getString(when (t) {
        AlertType.PRESIDENTIAL -> R.string.wea_body_presidential
        AlertType.EXTREME -> R.string.wea_body_extreme
        AlertType.SEVERE -> R.string.wea_body_severe
        AlertType.AMBER -> R.string.wea_body_amber
        AlertType.TEST -> R.string.wea_body_test
    })

    @Composable
    private fun WeaDialog(onDone: () -> Unit) {
        var type by remember { mutableStateOf(AlertType.PRESIDENTIAL) }
        var body by remember { mutableStateOf(alertDefaultBody(AlertType.PRESIDENTIAL)) }
        var edited by remember { mutableStateOf(false) }   // once the text is the user's own, picking another class leaves it alone
        var open by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = onDone,
            title = {
                VmDialogWindowConfig()
                Text(stringResource(R.string.m_wea))
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.m_wea_type), Modifier.weight(1f))
                        Box {
                            TextButton(onClick = { open = true }) { Text(alertLabel(type)) }
                            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                                AlertType.values().forEach { t ->
                                    DropdownMenuItem(text = { Text(alertLabel(t)) }, onClick = {
                                        open = false
                                        type = t
                                        if (!edited) body = alertDefaultBody(t)
                                    })
                                }
                            }
                        }
                    }
                    OutlinedTextField(body, { body = it.take(WirelessAlert.MAX_TEXT); edited = true }, Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.m_sms_body)) }, minLines = 3, maxLines = 6)
                }
            },
            confirmButton = { Button(enabled = body.isNotBlank(), onClick = { sendAlert(type, body); onDone() }) { Text(stringResource(R.string.m_send)) } },
            dismissButton = { OutlinedButton(onClick = onDone) { Text(stringResource(R.string.close)) } })
    }

    @Composable
    private fun DeviceDialog(onDone: () -> Unit) {
        var airplane by remember { mutableStateOf(false) }
        var awake by remember { mutableStateOf(false) }
        val ns = if (vm.img.api >= 17) "global" else "system"
        // the switches show what the guest has now
        LaunchedEffect(Unit) {
            guestAsync("settings get $ns airplane_mode_on; settings get $ns stay_on_while_plugged_in") { out ->
                val v = out.lines().map { it.trim() }.filter { it.isNotEmpty() }
                runOnUiThread { airplane = v.getOrNull(0) == "1"; awake = (v.getOrNull(1)?.toIntOrNull() ?: 0) != 0 }
            }
        }
        AlertDialog(onDismissRequest = onDone,
            title = {
                VmDialogWindowConfig()
                Text(stringResource(R.string.m_device))
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.m_airplane), Modifier.weight(1f))
                        Switch(airplane, { v ->
                            airplane = v
                            guestAsync("settings put $ns airplane_mode_on ${if (v) 1 else 0}; " +
                                "am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $v")
                        })
                    }
                    if (vm.img.settings.radio) {
                        var net by remember { mutableStateOf(vm.ril.networkType) }
                        var open by remember { mutableStateOf(false) }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.m_network), Modifier.weight(1f))
                            Box {
                                TextButton(onClick = { open = true }) { Text(NetworkType.label(net)) }
                                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                                    NetworkType.available(vm.img.api, vm.ril.cdma, vm.ril.lteOnCdma, vm.ril.modernHal).forEach { e ->
                                        DropdownMenuItem(text = { Text(e.label) },
                                            onClick = { open = false; net = e.tech; thread { vm.setReportedNetworkType(e.tech) } })
                                    }
                                }
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.m_stay_awake), Modifier.weight(1f))
                        Switch(awake, { v ->
                            awake = v
                            guestAsync("settings put $ns stay_on_while_plugged_in ${if (v) 7 else 0}; svc power stayon ${if (v) "true" else "false"}")
                        })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.m_fold_title), Modifier.weight(1f))
                        var foldOpen by remember { mutableStateOf(false) }
                        var currentFold by remember { mutableStateOf(vm.foldState) }
                        Box {
                            TextButton(onClick = { foldOpen = true }) {
                                Text(when (currentFold) {
                                    FoldState.UNFOLDED -> stringResource(R.string.m_fold_unfolded)
                                    FoldState.HALF_OPENED -> stringResource(R.string.m_fold_half)
                                    FoldState.FOLDED -> stringResource(R.string.m_fold_closed)
                                })
                            }
                            DropdownMenu(expanded = foldOpen, onDismissRequest = { foldOpen = false }) {
                                FoldState.entries.forEach { e ->
                                    DropdownMenuItem(text = {
                                        Text(when (e) {
                                            FoldState.UNFOLDED -> stringResource(R.string.m_fold_unfolded)
                                            FoldState.HALF_OPENED -> stringResource(R.string.m_fold_half)
                                            FoldState.FOLDED -> stringResource(R.string.m_fold_closed)
                                        })
                                    }, onClick = {
                                        foldOpen = false
                                        currentFold = e
                                        simulateFold(e)
                                    })
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { Button(onClick = onDone) { Text(stringResource(R.string.close)) } })
    }

    @Composable
    private fun AdbDialog(onDone: () -> Unit) {
        var on by remember { mutableStateOf(vm.adb.running) }
        AlertDialog(onDismissRequest = onDone,
            title = {
                VmDialogWindowConfig()
                Text(stringResource(R.string.m_adb))
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.m_adb_enable), Modifier.weight(1f))
                        Switch(on, { v -> vm.adb.setEnabled(v); on = vm.adb.running })
                    }
                    if (on) {
                        val ips = app.aemu.core.AdbServer.addresses()
                        for (ip in ips.ifEmpty { listOf("127.0.0.1") })
                            Text("adb connect $ip:${vm.adb.port}", style = MaterialTheme.typography.bodyLarge,
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                    }
                    Text(stringResource(R.string.m_adb_hint), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { Button(onClick = onDone) { Text(stringResource(R.string.close)) } })
    }

    @Composable
    private fun ShellDialog(onDone: () -> Unit) {
        var input by remember { mutableStateOf("") }
        val scroll = rememberScrollState()
        LaunchedEffect(Unit) { thread { shellSession().start() } }
        LaunchedEffect(shellOut) { delay(30); scroll.scrollTo(scroll.maxValue) }
        val submit: () -> Unit = {
            if (input.isNotBlank()) { runShellLine(input); input = "" }
        }
        androidx.compose.ui.window.Dialog(onDismissRequest = onDone,
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
            VmDialogWindowConfig()
            Surface(Modifier.fillMaxWidth(0.96f).fillMaxHeight(0.85f).imePadding(),
                shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.m_shell), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        TextButton(onClick = { thread { shellSession().interrupt() } }) { Text(stringResource(R.string.m_shell_ctrlc)) }
                        TextButton(onClick = { shellOut = "" }) { Text(stringResource(R.string.m_shell_clear)) }
                        IconButton(onClick = onDone) { Icon(Icons.Rounded.Close, stringResource(R.string.close)) }
                    }
                    Surface(Modifier.weight(1f).fillMaxWidth(), color = Color(0xFF101010), shape = MaterialTheme.shapes.medium) {
                        SelectionContainer {
                            Text(shellOut.ifEmpty { stringResource(R.string.vm_root_shell_hint) },
                                Modifier.verticalScroll(scroll).padding(8.dp),
                                color = Color(0xFFD0D0D0), fontSize = 12.sp, lineHeight = 15.sp,
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                        }
                    }
                    OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(R.string.m_shell_input)) },
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            autoCorrectEnabled = false, imeAction = androidx.compose.ui.text.input.ImeAction.Send),
                        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSend = { submit() }),
                        trailingIcon = { TextButton(onClick = { submit() }) { Text(stringResource(R.string.m_send)) } })
                }
            }
        }
    }

    @Composable
    private fun CallDialog(onDone: () -> Unit) {
        var from by remember { mutableStateOf("+10000000000") }
        AlertDialog(onDismissRequest = onDone,
            title = {
                VmDialogWindowConfig()
                Text(stringResource(R.string.m_call))
            },
            text = { OutlinedTextField(from, { from = it }, label = { Text(stringResource(R.string.m_sms_from)) }, singleLine = true) },
            confirmButton = { Button(onClick = {
                if (!vm.ril.ring(from.trim())) toast(getString(R.string.m_failed))
                onDone()
            }) { Text(stringResource(R.string.m_call_ring)) } },
            dismissButton = { OutlinedButton(onClick = onDone) { Text(stringResource(R.string.close)) } })
    }

    @Composable
    private fun BatteryDialog(onDone: () -> Unit) {
        var following by remember { mutableStateOf(vm.hostBatteryFollowing) }
        var level by remember { mutableStateOf(vm.hostBatteryLevel.toFloat()) }
        var charging by remember { mutableStateOf(vm.hostBatteryCharging) }
        LaunchedEffect(following) {
            if (following) while (true) {
                level = vm.hostBatteryLevel.toFloat()
                charging = vm.hostBatteryCharging
                delay(500)
            }
        }
        val dim = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        AlertDialog(onDismissRequest = onDone,
            title = {
                VmDialogWindowConfig()
                Text(stringResource(R.string.m_battery))
            },
            text = {
                Column {
                    Text("${level.toInt()}%")
                    // 2.3 - 4.1: live through the kernel-uevent socket (libaemushim, HostBatteryBridge.GuestUevents); before 2.3 there is no LD_PRELOAD
                    if (vm.img.api < 9) Text(stringResource(R.string.m_battery_old_note), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Slider(level, { level = it }, valueRange = 0f..100f, enabled = !following)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.m_charging), Modifier.weight(1f),
                            color = if (following) dim else Color.Unspecified)
                        Switch(charging, { charging = it }, enabled = !following)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.m_host_battery), Modifier.weight(1f))
                        Switch(following, { on ->
                            following = on
                            vm.setHostBatteryFollowing(on)
                            val ctx = this@VmActivity
                            val id = vm.img.id
                            thread { ImageStore.update(ctx, id) { it.copy(settings = it.settings.copy(hostBattery = on)) } }
                        })
                    }
                }
            },
            confirmButton = { Button(onClick = {
                if (!following) vm.setManualBattery(level.toInt(), charging)
                onDone()
            }) { Text(stringResource(R.string.m_apply)) } },
            dismissButton = { OutlinedButton(onClick = { vm.resetBattery(); onDone() }) { Text(stringResource(R.string.m_reset)) } })
    }

    @Composable
    private fun FingerprintDialog(onDone: () -> Unit) {
        var fingerId by remember { mutableStateOf("1") }
        var statusMsg by remember { mutableStateOf<String?>(null) }
        AlertDialog(onDismissRequest = onDone,
            title = {
                VmDialogWindowConfig()
                Text(stringResource(R.string.m_fingerprint))
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.m_fingerprint_hint), style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = fingerId,
                        onValueChange = { fingerId = it.filter { c -> c.isDigit() } },
                        label = { Text(stringResource(R.string.m_fingerprint_id)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                val fid = fingerId.toIntOrNull() ?: 1
                                vm.fingerprint.touch(fid) { ok ->
                                    runOnUiThread {
                                        statusMsg = if (ok) getString(R.string.m_fingerprint_match_sent, fid) else getString(R.string.m_failed)
                                    }
                                }
                            }
                        ) { Text(stringResource(R.string.m_fingerprint_match)) }

                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                vm.fingerprint.touchReject { ok ->
                                    runOnUiThread {
                                        statusMsg = if (ok) getString(R.string.m_fingerprint_reject_sent) else getString(R.string.m_failed)
                                    }
                                }
                            }
                        ) { Text(stringResource(R.string.m_fingerprint_reject)) }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        TextButton(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                val fid = fingerId.toIntOrNull() ?: 1
                                vm.fingerprint.enroll(fid) { ok ->
                                    runOnUiThread {
                                        statusMsg = if (ok) getString(R.string.m_fingerprint_enrolled, fid) else getString(R.string.m_failed)
                                    }
                                }
                            }
                        ) { Text(stringResource(R.string.m_fingerprint_enroll)) }

                        TextButton(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                val fid = fingerId.toIntOrNull() ?: 1
                                vm.fingerprint.remove(fid) { ok ->
                                    runOnUiThread {
                                        statusMsg = if (ok) getString(R.string.m_fingerprint_removed, fid) else getString(R.string.m_failed)
                                    }
                                }
                            }
                        ) { Text(stringResource(R.string.m_fingerprint_remove)) }
                    }
                    statusMsg?.let { msg ->
                        Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            },
            confirmButton = { Button(onClick = onDone) { Text(stringResource(R.string.close)) } })
    }

    private fun rebootVm(recovery: Boolean = false) {
        if (!endingVm.compareAndSet(false, true)) return
        heldNavKeys.releaseAll()
        val id = vm.img.id
        thread {
            runCatching { vm.stop() }
            VmHost.vm = null
            // the GL bridge cannot come up twice in one process, so a reboot restarts the :vm process
            runOnUiThread { restartProcess(id, recovery) }
        }
    }

    /** What the update dialog shows: the step in progress, or why the update could not be installed. */
    private sealed interface OtaUi {
        data class Working(val text: String) : OtaUi
        data class Failed(val message: String, val update: app.aemu.core.OtaRecovery.Pending) : OtaUi
    }
    private var otaUi by mutableStateOf<OtaUi?>(null)

    /**
     * The guest asked its recovery to install a downloaded update (see [app.aemu.core.OtaRecovery]). The machine is stopped, the
     * package is checked against this VM's build and applied by [app.aemu.core.DeltaOta], the leftovers of the request are
     * cleared, and the system starts again by itself. A package that cannot be applied leaves the system as it was: the person
     * then starts it as it is, or opens the recovery.
     */
    private fun installPendingOta(update: app.aemu.core.OtaRecovery.Pending) {
        if (!endingVm.compareAndSet(false, true)) return
        heldNavKeys.releaseAll()
        val id = vm.img.id
        val ctx = applicationContext
        otaUi = OtaUi.Working(getString(R.string.ota_auto_preparing))
        thread(name = "ota-install") {
            vm.log("update: installing ${update.zip.name} (asked for by the guest's recovery command)")
            runCatching { vm.stop() }
            VmHost.vm = null
            // this process still holds its slot's storage lease; the installer takes every slot's, and a lock this process
            // already holds would make it fail with OverlappingFileLockException. The process restarts after the install.
            runCatching { app.aemu.core.VmStorageLease.releaseVm() }
            val result = runCatching {
                app.aemu.core.DeltaOta.prepare(ctx, id, android.net.Uri.fromFile(update.zip)).use { prepared ->
                    app.aemu.core.DeltaOta.install(ctx, id, prepared) { stage ->
                        otaUi = OtaUi.Working(ctx.getString(R.string.ota_auto_working, stage.text(ctx)))
                    }
                }
            }
            result.onSuccess {
                Log.i("OtaRecovery", "installed ${it.fromBuild} -> ${it.toBuild}")
                app.aemu.core.OtaRecovery.finish(app.aemu.core.VmPaths(ctx, id), update)
                runOnUiThread { otaUi = null; restartProcess(id, false) }
            }.onFailure {
                Log.w("OtaRecovery", "update failed", it)
                runOnUiThread { otaUi = OtaUi.Failed(it.userMessage(ctx), update) }
            }
        }
    }

    @Composable
    private fun OtaInstallDialog() {
        val ui = otaUi ?: return
        val id = vm.img.id
        when (ui) {
            is OtaUi.Working -> AlertDialog(
                onDismissRequest = {},
                title = {
                    VmDialogWindowConfig()
                    Text(stringResource(R.string.ota_auto_title))
                },
                text = {
                    Column {
                        Text(ui.text)
                        Spacer(Modifier.height(16.dp))
                        androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                },
                confirmButton = {},
            )
            is OtaUi.Failed -> AlertDialog(
                onDismissRequest = {},
                title = {
                    VmDialogWindowConfig()
                    Text(stringResource(R.string.ota_auto_failed_title))
                },
                text = { Text(stringResource(R.string.ota_auto_failed, ui.message)) },
                // nothing was changed: start the system as it is (the request is dropped, or it would be tried again at every start)...
                confirmButton = { TextButton(onClick = {
                    app.aemu.core.OtaRecovery.dismiss(ui.update); otaUi = null; restartProcess(id, false)
                }) { Text(stringResource(R.string.ota_auto_boot)) } },
                // ...or leave the request where it is for the recovery to read
                dismissButton = { TextButton(onClick = { otaUi = null; restartProcess(id, true) }) { Text(stringResource(R.string.ota_auto_recovery)) } },
            )
        }
    }

    private fun restartProcess(id: String, recovery: Boolean = false, lowPower: Boolean = false) {
        // Hand off while still foreground, then wait for Binder death in the main process.
        // Removing the whole task here could also remove the new restart activity.
        try { VmRestartActivity.handoff(applicationContext, id, recovery, processLifetime, lowPower) }
        catch (_: Exception) { endingVm.set(false); toast(getString(R.string.vm_restart_failed)); return }
        finish()
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    // ------------------------------------------------------------------ интерфейс поверх экрана

    @Composable
    private fun Overlay() {
        CompositionLocalProvider(LocalPanePos provides panePos) {
        var menu by ::menuOpen
        var dialog by remember { mutableStateOf(Dlg.NONE) }
        val apkPicker = rememberSingleFilePicker { uri -> if (uri != null) installApk(uri) }
        val density = LocalDensity.current
        val maxMenuHeightDp = remember(panePos) {
            if (panePos != null) {
                val real = android.graphics.Point()
                windowManager.defaultDisplay.getRealSize(real)
                val gap = (2 * density.density).toInt().coerceAtLeast(2)
                val (_, h) = SplitLayout.paneSize(panePos, real.x, real.y, gap)
                val paneH = if (h == SplitLayout.MATCH) real.y else h
                ((paneH - 32) / density.density).dp.coerceAtLeast(120.dp)
            } else {
                Dp.Unspecified
            }
        }
        // recovery is "running" too, but has no Android behind am/pm/settings
        val running = state == GuestVm.State.RUNNING && !vm.recoveryMode
        // shell and adb only need the guest's adbd, which is up long before the boot is over
        val adbReady = app.aemu.core.VmUiPolicy.adbAvailable(state.name, adbdUp, vm.recoveryMode)
        // screenshots and recordings only read the frame that is on the screen (fb0 or the GL surface): they need no booted Android,
        // so they work through the boot animation and in recovery too
        val canCapture = state == GuestVm.State.BOOTING || state == GuestVm.State.RUNNING
        var seconds by remember { mutableStateOf(0L) }
        var romNote by remember { mutableStateOf(vm.pendingNote) }
        LaunchedEffect(vm) { while (true) { romNote = vm.pendingNote; delay(500) } }
        // Samsung 2.x boot animation: playlogos1 writes straight into fb0, which the GL-surface mode never shows
        LaunchedEffect(vm) {
            var onFb = false
            var savedFormat = guest.format
            var savedPages = guest.pages
            while (true) {
                val want = vm.legacyLogoRunning()
                if (want != onFb && (guest.passthrough || onFb)) {
                    onFb = want
                    if (want) {
                        // the logo paints into the 16-bit single-page fb0 the guest was told about (see GuestVm.logoFormat); remember what
                        // the screen used before so the composer's frames are read the way they were once the logo is gone
                        savedFormat = guest.format; savedPages = guest.pages
                        val fmt = vm.logoFormat
                        if (!guest.autoPages) guest.pages = if (fmt == 0) 1 else 2
                        guest.format = fmt
                        guest.logoAuto = vm.logoFormatAuto
                    } else {
                        guest.logoAuto = false
                        if (!guest.autoPages) guest.pages = savedPages
                        guest.format = savedFormat
                    }
                    guest.passthrough = !want; guest.poke()
                }
                // Added for AEmulator Plus (2026-11-19): the screen starts out transparent for the in-app GPU bridge, but with a spoofed
                // GPU (and on Mali) glUp runs the standalone glserverd, which writes fb0 and never draws into the SurfaceView: the
                // screen stayed empty. Follow whether the in-app bridge is really running; otherwise show fb0 like the software path.
                if (guest.bridgeMode && !onFb) {
                    val live = vm.glInApp
                    if (guest.passthrough != live) { guest.passthrough = live; guest.poke() }
                }
                delay(200)
            }
        }
        LaunchedEffect(Unit) { while (true) { if (vm.recoveryMode) guest.format = vm.recoveryFormat else if (vm.engine == app.aemu.core.Engine.N64) guest.format = 1; seconds = vm.bootSeconds(); delay(500) } }
        // null = automatic; true/false = the person minimized or restored it
        var cardOverride by remember { mutableStateOf<Boolean?>(null) }
        LaunchedEffect(state) { if (state == GuestVm.State.RUNNING || state == GuestVm.State.FAILED || state == GuestVm.State.STOPPED) cardOverride = null }
        val preparing = state == GuestVm.State.PREPARING
        val booting = state == GuestVm.State.BOOTING
        val preparationMinimized = preparing && cardOverride == true
        val bootCard = state != GuestVm.State.RUNNING && !showLog && !preparationMinimized
        // MMI/FTM builds ignore Back/Home/Recents/Menu: unless the user chose buttons, show volume + power
        // Recovery is driven by hardware keys too (and the strip must exist even when the user hid the navbar)
        val navSetting = when {
            vm.recoveryMode && vm.settings.navButtons == NavControls.DEFAULT_BUTTONS -> NavControls.RECOVERY_BUTTONS
            vm.nativeBoot && vm.settings.navButtons == NavControls.DEFAULT_BUTTONS -> NavControls.MMI_BUTTONS
            else -> vm.settings.navButtons
        }
        val buttons = NavControls.parse(navSetting).filter {
            it != NavButton.RECENTS || vm.img.api >= 11
        }
        val skinKeys = skinLayout?.keys.orEmpty()
        // what the skin draws on its picture, in either display mode, while it is shown: those keys replace the bar and the floating windows
        val skinShown = skinLayout != null
        val themeKeys = if (skinShown) vmTheme.allKeys().map { it.action } else emptyList()
        // software buttons mode: the skin has no keys of the app's own, and the bar is on whenever the skin is shown
        val softButtons = skinShown && vmTheme.skinSoftButtons
        val skinNav = !softButtons && themeKeys.any { it is SkinAction.Nav }
        val skinKbd = themeKeys.any { it is SkinAction.Pad && it.group == PadGroup.KEYBOARD }
        val skinKeypad = themeKeys.any { it is SkinAction.Pad && it.group == PadGroup.KEYPAD }
        val skinGamepad = themeKeys.any { it is SkinAction.Pad && it.group == PadGroup.GAMEPAD }
        val skinSpen = themeKeys.any { it is SkinAction.SPen || it is SkinAction.SPenButton }
        val showButtons = (vm.settings.showNavBar || vm.recoveryMode || softButtons) && buttons.isNotEmpty() && (!skinNav || vm.recoveryMode)
        // "Go to recovery" (leave the stock recovery's "No command" screen): only in a stock recovery, whatever the settings
        val stockRecovery = remember(vm.recoveryMode) { vm.recoveryMode && app.aemu.core.RecoveryImage.kind(vm.paths) == app.aemu.core.RecoveryImage.Kind.STOCK }
        // Extra input methods (VM settings): the keypad is always available; mouse and keyboard needs the shim engine
        val preOne = LegacyFirmware.isPreRelease(vm.img.release)
        // a pre-1.0 build has no touch screen here: its keyboard is the ordinary key device (event0), not the mouse-and-keyboard nodes
        val extraKeyboard = (vm.keyboardActive || preOne) && !vm.recoveryMode
        val extraKeypad = vm.settings.keypad && !vm.recoveryMode && !vm.nativeUi && !preOne   // pre-1.0: the keyboard window carries the keypad
        // S-Pen (VM settings > Controls): a button that switches S-Pen mode, the guest's pen digitizer is there from boot
        // (the button needs the digitizer registered at this boot: switching the setting on in a running VM waits for the next boot)
        val extraSpen = vm.spenActive && vm.input.spenEnabled && !vm.recoveryMode
        val extraPlay = vm.xperiaPlayActive && vm.input.xperiaPlayEnabled && !vm.recoveryMode
        // the buttons of the floating windows and of S-Pen: not offered when the skin draws those keys itself
        val showKeyboardBtn = extraKeyboard && !skinKbd
        val showKeypadBtn = extraKeypad && !skinKeypad
        val showSpenBtn = extraSpen && !skinSpen
        val showPlayBtn = extraPlay && !skinGamepad
        val showStrip = showButtons || stockRecovery || showKeyboardBtn || showKeypadBtn || showSpenBtn || showPlayBtn
        var keyboardOpen by remember { mutableStateOf(false) }
        var keypadOpen by remember { mutableStateOf(false) }
        LaunchedEffect(showKeyboardBtn) { if (!showKeyboardBtn) keyboardOpen = false }
        LaunchedEffect(showKeypadBtn) { if (!showKeypadBtn) keypadOpen = false }
        var spenOn by remember { mutableStateOf(vm.input.spenMode) }
        LaunchedEffect(extraSpen) { if (!extraSpen) spenOn = false }
        LaunchedEffect(spenOn, extraSpen) { vm.input.setSpenMode(spenOn && extraSpen) }
        // Xperia Play: the slider is a switch the guest reads; the gamepad window shows while it is out
        var sliderOut by remember { mutableStateOf(vm.input.sliderOpen) }
        LaunchedEffect(extraPlay) { if (!extraPlay) sliderOut = false }
        LaunchedEffect(sliderOut, extraPlay) { vm.input.setSlider(sliderOut && extraPlay) }
        // a skin that draws the gamepad: the slider is out exactly while the look that has the gamepad keys shows
        val gamepadLookShown = skinKeys.any { (a, _) -> a is SkinAction.Pad && a.group == PadGroup.GAMEPAD }
        LaunchedEffect(skinGamepad, gamepadLookShown, extraPlay) { if (skinGamepad && extraPlay) sliderOut = gamepadLookShown }
        Box(Modifier.fillMaxSize()) {
            led?.takeIf { it.lit && showLed && !vmTheme.inMode(skinMode).let { it.isSkin && it.skinLedHidden } }?.let { l ->
                // on a device skin the LED sits where the skin puts it; otherwise it stays above the screen, top centre
                val spot = skinLayout?.led
                LedIndicator(l, Modifier.align(if (spot != null) Alignment.TopStart else Alignment.TopCenter), spot)
            }
            if (!showLog) skinKeys.forEach { (action, area) ->
                key(action.id, area) {
                    when (action) {
                        is SkinAction.Nav -> if (!softButtons) SkinKeyZone(action.button, area)
                        // a key of the keyboard, keypad or gamepad drawn on the picture: held like a bar key, no window opens
                        is SkinAction.Pad -> {
                            val usable = when (action.group) { PadGroup.KEYBOARD -> extraKeyboard; PadGroup.KEYPAD -> extraKeypad; PadGroup.GAMEPAD -> extraPlay }
                            if (usable) SkinTouchZone(action.id, area, onDown = {
                                if (action.group == PadGroup.KEYBOARD) vm.input.typeKey(action.code, true) else vm.input.key(action.code, true)
                            }, onUp = {
                                if (action.group == PadGroup.KEYBOARD) vm.input.typeKey(action.code, false) else vm.input.key(action.code, false)
                            })
                        }
                        SkinAction.SPen -> if (extraSpen) SkinTouchZone(action.id, area, onDown = { spenOn = !spenOn })
                        SkinAction.SPenButton -> if (extraSpen) SkinTouchZone(action.id, area, onDown = { vm.input.penButtonClick() })
                        SkinAction.Mode -> if (vmTheme.skinAlt != null) SkinTouchZone(action.id, area, onDown = { switchSkinMode() })
                    }
                    Unit
                }
            }
            if (romNote.isNotBlank() && !vm.recoveryMode && !vm.lowPowerBoot && !showLog && !menu) {
                Surface(shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.95f),
                    modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 56.dp, start = 16.dp, end = 16.dp)
                        .widthIn(max = 360.dp).heightIn(max = 200.dp)) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                        Text(stringResource(R.string.vm_rom_note), style = MaterialTheme.typography.titleSmall)
                        Text(romNote, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            if (!booting) AnimatedVisibility(
                visible = bootCard,
                enter = fadeIn(), exit = fadeOut(),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    BootCard(if (preparing) ({ cardOverride = true }) else null)
                }
            }

            if (!showLog && (preparationMinimized || (booting && vm.screenUpAt == 0L))) {
                val expandPreparation = if (preparationMinimized) Modifier.clickable { cardOverride = false } else Modifier

                Row(
                    modifier = Modifier.align(Alignment.TopStart).displayCutoutPadding().statusBarsPadding().padding(8.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.9f))
                        .then(expandPreparation)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LoadingIndicator(Modifier.size(24.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.vm_booting_short, seconds.toInt()), style = MaterialTheme.typography.labelMedium)
                }
            }

            // журнал
            AnimatedVisibility(visible = showLog, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
                LogPanel(onClose = { showLog = false })
            }

            // top menu button (hidden while the log is open so it does not cover the log toolbar); drag to move it
            // The outer box is the border: the whole screen minus the status bar and an 8dp margin. It takes no touches itself.
            if (!showLog || vm.settings.hideMenuButton) Box(Modifier.fillMaxSize().statusBarsPadding().padding(8.dp)
                .onSizeChanged { menuArea = it }) {
            Box(Modifier.align(Alignment.TopEnd)
                .offset { clampMenuOffset(menuOffset).let { IntOffset(it.x.roundToInt(), it.y.roundToInt()) } }
                .pointerInput(Unit) {
                    detectDragGestures { ch, d ->
                        ch.consume()
                        // start from where the button is actually drawn, and never store a spot outside the border
                        menuOffset = clampMenuOffset(clampMenuOffset(menuOffset) + d)
                    }
                }
                .onSizeChanged { menuSize = it }) {
                if (!vm.settings.hideMenuButton) {
                    FilledTonalIconButton(onClick = { menu = true }, modifier = Modifier.size(40.dp)) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.menu))
                    }
                } else {
                    // Keep a stable, non-interactive dropdown anchor when the button is hidden.
                    Spacer(Modifier.size(1.dp))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false },
                    modifier = if (maxMenuHeightDp != Dp.Unspecified) Modifier.heightIn(max = maxMenuHeightDp) else Modifier) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.log)) }, leadingIcon = { Icon(Icons.Rounded.Terminal, null) },
                        onClick = { menu = false; showLog = true })
                    if (tabBarHidden && panePos != 'B') DropdownMenuItem(text = { Text(stringResource(R.string.m_multitask)) }, leadingIcon = { Icon(Icons.Rounded.Apps, null) },
                        onClick = { menu = false; foldTabBar(false) })
                    // the Android button bar no longer folds away on every tap: fold it (and bring it back) from here
                    if ((showStrip || vm.settings.trackball) && !showLog) DropdownMenuItem(
                        text = { Text(stringResource(if (navCollapsed) R.string.nav_show else R.string.nav_hide)) },
                        leadingIcon = { Icon(if (navCollapsed) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown, null) },
                        onClick = { menu = false; navCollapsed = !navCollapsed })
                    // the mini floating bar goes back to the edge (it is made by holding the bar and moving it away)
                    if (navFloating && showStrip && !showLog) DropdownMenuItem(
                        text = { Text(stringResource(R.string.nav_dock)) },
                        leadingIcon = { Icon(Icons.Rounded.VerticalAlignBottom, null) },
                        onClick = { menu = false; navFloating = false; saveNavFloat(vm.img.id) })
                    // the tab closes, the machine keeps running (open it again from the library)
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_minimize)) }, leadingIcon = { Icon(Icons.Rounded.Close, null) },
                        onClick = { menu = false; minimizeTab() })
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text(stringResource(R.string.vol_up)) }, leadingIcon = { Icon(Icons.Rounded.VolumeUp, null) },
                        onClick = { vm.input.press(InputService.KEY_VOLUMEUP) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.vol_down)) }, leadingIcon = { Icon(Icons.Rounded.VolumeDown, null) },
                        onClick = { vm.input.press(InputService.KEY_VOLUMEDOWN) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.power)) }, leadingIcon = { Icon(Icons.Rounded.PowerSettingsNew, null) },
                        onClick = { menu = false; vm.input.press(InputService.KEY_POWER) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_power_menu)) }, leadingIcon = { Icon(Icons.Rounded.PowerSettingsNew, null) },
                        onClick = { menu = false; vm.input.press(InputService.KEY_POWER, 1500) })
                    if (!vm.settings.motionSensors) DropdownMenuItem(text = { Text(stringResource(R.string.m_rotate_screen)) }, leadingIcon = { Icon(Icons.Rounded.ScreenRotation, null) },
                        enabled = running && vm.img.api in 9..25 && !vm.img.sensorsOff && !vm.recoveryMode && !vm.nativeUi,
                        onClick = { menu = false; rotateScreen() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_fold_screen)) }, leadingIcon = { Icon(Icons.Rounded.PhoneAndroid, null) },
                        enabled = running && !vm.recoveryMode && !vm.nativeUi,
                        onClick = { menu = false; simulateFold() })
                    DropdownMenuItem(text = { Text(stringResource(if (resizeMode) R.string.m_resize_done else R.string.m_resize_screen)) },
                        leadingIcon = { Icon(Icons.Rounded.AspectRatio, null) },
                        enabled = skinLayout == null, onClick = { menu = false; applyResizeMode(!resizeMode) })
                    DropdownMenuItem(text = { Text(stringResource(if (scale1x) R.string.m_scale_1x_off else R.string.m_scale_1x_on)) },
                        leadingIcon = { Icon(if (scale1x) Icons.Rounded.FitScreen else Icons.Rounded.ZoomInMap, null) },
                        enabled = skinLayout == null, onClick = { menu = false; applyScale1x(!scale1x) })
                    if (userFrac != null && !scale1x) DropdownMenuItem(text = { Text(stringResource(R.string.m_resize_reset)) },
                        leadingIcon = { Icon(Icons.Rounded.RestartAlt, null) },
                        onClick = { menu = false; userFrac = null; saveScreenFrac(vm.img.id); updateGuestLayout?.invoke() })
                    // long-press Menu makes 2.x–4.x call InputMethodManager.toggleSoftInput: the firmware's own keyboard
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_keyboard)) }, leadingIcon = { Icon(Icons.Rounded.Keyboard, null) },
                        enabled = running, onClick = {
                            menu = false
                            // 5.0+ hides the soft keyboard while it sees hardware keys and has no long-Menu toggle
                            if (vm.img.api >= 21) guestAsync("settings put secure show_ime_with_hard_keyboard 1")
                            else vm.input.press(InputService.KEY_MENU, 1000)
                        })
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_paste)) }, leadingIcon = { Icon(Icons.Rounded.ContentPaste, null) },
                        enabled = running, onClick = { menu = false; pasteToGuest() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_sms)) }, leadingIcon = { Icon(Icons.Rounded.Sms, null) },
                        enabled = running, onClick = { menu = false; dialog = Dlg.SMS })
                    if (vm.nfcActive) DropdownMenuItem(text = { Text(stringResource(R.string.m_nfc)) }, leadingIcon = { Icon(Icons.Rounded.Nfc, null) },
                        enabled = running, onClick = { menu = false; dialog = Dlg.NFC })
                    if (vm.gpsActive) DropdownMenuItem(text = { Text(stringResource(R.string.m_gps)) }, leadingIcon = { Icon(Icons.Rounded.LocationOn, null) },
                        enabled = running, onClick = { menu = false; dialog = Dlg.GPS })
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_call)) }, leadingIcon = { Icon(Icons.Rounded.Call, null) },
                        enabled = running, onClick = { menu = false; dialog = Dlg.CALL })
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_wea)) }, leadingIcon = { Icon(Icons.Rounded.Warning, null) },
                        enabled = running && vm.img.api >= 17, onClick = { menu = false; dialog = Dlg.WEA })   // CMAS exists since 4.2
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_battery)) }, leadingIcon = { Icon(Icons.Rounded.BatteryStd, null) },
                        enabled = running, onClick = { menu = false; dialog = Dlg.BATTERY })   // all APIs: <17 uses the sysfs nodes + a uevent (2.3+), before 2.3 only at the next start
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_fingerprint)) }, leadingIcon = { Icon(Icons.Rounded.Fingerprint, null) },
                        enabled = running && vm.img.api >= 23, onClick = { menu = false; dialog = Dlg.FINGERPRINT })
                    if (vm.btManagerAvailable) DropdownMenuItem(text = { Text(stringResource(R.string.m_bt_manager)) }, leadingIcon = { Icon(Icons.Rounded.Bluetooth, null) },
                        enabled = running && vm.btEmu != null, onClick = { menu = false; dialog = Dlg.BLUETOOTH })
                    if (vm.cameraManagerAvailable) DropdownMenuItem(text = { Text(stringResource(R.string.m_camera_manager)) }, leadingIcon = { Icon(Icons.Rounded.PhotoCamera, null) },
                        enabled = running, onClick = { menu = false; dialog = Dlg.CAMERA })
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_install_apk)) }, leadingIcon = { Icon(Icons.Rounded.InstallMobile, null) },
                        enabled = running, onClick = { menu = false; apkPicker.launch() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_install_app)) }, leadingIcon = { Icon(Icons.Rounded.PhoneAndroid, null) },
                        enabled = running, onClick = { menu = false; dialog = Dlg.INSTALL_APP })
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_device)) }, leadingIcon = { Icon(Icons.Rounded.Tune, null) },
                        enabled = running && vm.img.api >= 17, onClick = { menu = false; dialog = Dlg.DEVICE })
                    DropdownMenuItem(text = { Text(stringResource(R.string.thermal_menu)) }, leadingIcon = { Icon(Icons.Rounded.Thermostat, null) },
                        onClick = { menu = false; dialog = Dlg.THERMAL })
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_netdebug)) }, leadingIcon = { Icon(Icons.Rounded.Lan, null) },
                        enabled = vm.settings.netDebug, onClick = { menu = false; dialog = Dlg.NETDEBUG })
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_adb)) }, leadingIcon = { Icon(Icons.Rounded.Lan, null) },
                        enabled = adbReady, onClick = { menu = false; dialog = Dlg.ADB })
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_shell)) }, leadingIcon = { Icon(Icons.Rounded.Terminal, null) },
                        enabled = adbReady, onClick = { menu = false; dialog = Dlg.SHELL })
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_activities)) }, leadingIcon = { Icon(Icons.Rounded.Apps, null) },
                        enabled = adbReady, onClick = { menu = false; dialog = Dlg.ACTIVITIES })
                    if (guest.autoPages) {
                        // Broadcom V3D firmware only: how its frames are shown (see GuestScreen.fbMode); for finding out what flickers
                        var fbModeShown by remember { mutableStateOf(guest.fbMode) }
                        DropdownMenuItem(text = { Text("Screen mode: $fbModeShown (tap to change)") }, leadingIcon = { Icon(Icons.Rounded.Tune, null) },
                            onClick = { guest.fbMode = (guest.fbMode + 1) % 4; fbModeShown = guest.fbMode; menu = false })
                    }
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_screenshot)) }, leadingIcon = { Icon(Icons.Rounded.Screenshot, null) },
                        enabled = canCapture, onClick = { menu = false; screenshot() })
                    DropdownMenuItem(text = { Text(stringResource(if (vncOn) R.string.m_vnc_stop else R.string.m_vnc)) },
                        leadingIcon = { Icon(Icons.Rounded.Cast, null) },
                        enabled = running || vncOn, onClick = { menu = false; toggleVnc() })
                    DropdownMenuItem(text = { Text(stringResource(if (recOn) R.string.m_record_stop else R.string.m_record)) },
                        leadingIcon = { Icon(Icons.Rounded.Videocam, null) },
                        enabled = canCapture || recOn, onClick = { menu = false; toggleRecording() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_save_logs)) }, leadingIcon = { Icon(Icons.Rounded.Download, null) },
                        onClick = { menu = false; saveLogs() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_settings)) }, leadingIcon = { Icon(Icons.Rounded.Settings, null) },
                        enabled = running, onClick = { menu = false; guestAsync("am start -a android.settings.SETTINGS") })
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_minimize)) }, leadingIcon = { Icon(Icons.Rounded.Minimize, null) },
                        onClick = {
                            menu = false
                            heldNavKeys.releaseAll()
                            TabNav.openHome(this@VmActivity)
                        })
                    DropdownMenuItem(text = { Text(stringResource(R.string.m_reboot)) }, leadingIcon = { Icon(Icons.Rounded.RestartAlt, null) },
                        onClick = { menu = false; rebootVm(vm.recoveryMode) })
                    DropdownMenuItem(text = { Text(stringResource(if (vm.recoveryMode) R.string.m_reboot_system else R.string.m_reboot_recovery)) },
                        leadingIcon = { Icon(Icons.Rounded.RestartAlt, null) },
                        enabled = vm.recoveryMode || app.aemu.core.RecoveryImage.installed(vm.paths),
                        onClick = { menu = false; rebootVm(!vm.recoveryMode) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.shutdown)) }, leadingIcon = { Icon(Icons.Rounded.Close, null) },
                        onClick = { menu = false; stopVm() })
                }
            }
            }

            OtaInstallDialog()

            when (dialog) {
                Dlg.NFC -> NfcManagerDialog(vm) { dialog = Dlg.NONE }
                Dlg.GPS -> GpsManagerDialog(vm) { dialog = Dlg.NONE }
                Dlg.SMS -> SmsDialog { dialog = Dlg.NONE }
                Dlg.CALL -> CallDialog { dialog = Dlg.NONE }
                Dlg.WEA -> WeaDialog { dialog = Dlg.NONE }
                Dlg.BATTERY -> BatteryDialog { dialog = Dlg.NONE }
                Dlg.FINGERPRINT -> FingerprintDialog { dialog = Dlg.NONE }
                Dlg.BLUETOOTH -> vm.btEmu?.let { emu ->
                    BluetoothManagerDialog(emu, { hostPermissions.launch(BluetoothPermissions.required().toTypedArray()) }) { dialog = Dlg.NONE }
                }
                Dlg.CAMERA -> CameraManagerDialog(vm, { askCamera.launch(android.Manifest.permission.CAMERA) }) { dialog = Dlg.NONE }
                Dlg.ADB -> AdbDialog { dialog = Dlg.NONE }
                Dlg.SHELL -> ShellDialog { dialog = Dlg.NONE }
                Dlg.ACTIVITIES -> ActivityLauncherDialog(vm) { dialog = Dlg.NONE }
                Dlg.DEVICE -> DeviceDialog { dialog = Dlg.NONE }
                Dlg.THERMAL -> ThermalDialog(vm.img) { dialog = Dlg.NONE }
                Dlg.NETDEBUG -> NetDebugDialog(vm.netDebug, vm.img.id) { dialog = Dlg.NONE }
                Dlg.INSTALL_APP -> InstalledAppsDialog({ dialog = Dlg.NONE }) { hostApp ->
                    dialog = Dlg.NONE
                    installHostApp(hostApp)
                }
                Dlg.NONE -> {}
            }

            val stripTurns = controlsTurns
            val sideways = stripTurns % 2 != 0
            val stripAlignment = when (DisplayGeometry.edge(stripTurns)) {
                DisplayGeometry.Edge.RIGHT -> Alignment.CenterEnd
                DisplayGeometry.Edge.LEFT -> Alignment.CenterStart
                DisplayGeometry.Edge.TOP -> Alignment.TopCenter
                DisplayGeometry.Edge.BOTTOM -> Alignment.BottomCenter
            }
            DisposableEffect(showStrip, vm.settings.trackball, showLog, stripTurns, navCollapsed, navFloating) {
                heldNavKeys.releaseAll()
                box.post { updateGuestLayout?.invoke() }
                if ((!showStrip && !vm.settings.trackball) || showLog || navCollapsed) {
                    controlsHeightPx = 0; box.post { updateGuestLayout?.invoke() }
                }
                onDispose { }
            }
            // The keys of the bar: the docked strip draws them full size along its edge, the mini floating bar at 40dp in a row.
            @Composable fun NavKeys(sideways: Boolean, reversed: Boolean, extrasFirst: Boolean, keyRotation: Float, compact: Float) {
                @Composable fun ExtraButtons() {
                    if (showKeyboardBtn) ExtraNavButton(KeyboardIcon, stringResource(R.string.vi_open_keyboard), keyboardOpen, vmTheme, keyRotation, compact) { keyboardOpen = !keyboardOpen }
                    if (showKeypadBtn) ExtraNavButton(KeypadIcon, stringResource(R.string.vi_open_keypad), keypadOpen, vmTheme, keyRotation, compact) { keypadOpen = !keypadOpen }
                    if (showSpenBtn) ExtraNavButton(SPenIcon, stringResource(R.string.vi_spen_toggle), spenOn, vmTheme, keyRotation, compact) { spenOn = !spenOn }
                    if (showPlayBtn) ExtraNavButton(XperiaPlayIcon, stringResource(R.string.vi_xperia_play_toggle), sliderOut, vmTheme, keyRotation, compact) { sliderOut = !sliderOut }
                    if (showSpenBtn) ExtraNavButton(SPenButtonIcon, stringResource(R.string.vi_spen_button), false, vmTheme, keyRotation, compact) { vm.input.penButtonClick() }
                }
                if (extrasFirst) ExtraButtons()
                if (stockRecovery && reversed) GoToRecoveryButton(sideways, compact)
                (if (!showButtons) emptyList() else if (reversed) buttons.asReversed() else buttons).forEach { button ->
                    val code = when (button) {
                        NavButton.HOME -> vm.input.homeCode
                        NavButton.CENTER -> vm.input.centerCode
                        else -> button.scanCode
                    }
                    key(button, code) {
                        HoloNavButton(button, stringResource(button.labelRes()),
                            onClick = { vm.input.press(code) },
                            onDown = { heldNavKeys.down(code) }, onUp = { heldNavKeys.up(code) },
                            iconRotation = keyRotation, theme = vmTheme, compact = compact)
                    }
                }
                if (stockRecovery && !reversed) GoToRecoveryButton(sideways, compact)
                if (!extrasFirst) ExtraButtons()
            }
            // Hold the bar for a moment and move it away: it comes loose and becomes the mini floating bar (see FloatingNavGesture)
            val navCanFloat = showStrip && !showLog && !navCollapsed
            if ((showStrip || vm.settings.trackball) && !showLog && !navCollapsed) {
                // This box stays while the bar floats (it is empty then, and zero size): it carries the gesture of the drag that
                // pulled the bar loose, which must not be cut off when the docked bar leaves the tree.
                Box(Modifier.align(stripAlignment).onSizeChanged { size ->
                    controlsHeightPx = if (sideways) size.width else size.height
                    box.post { updateGuestLayout?.invoke() }
                }.holdAndDrag(
                    enabled = navCanFloat && !navFloating,
                    excluded = { navTrackballBounds },
                    onGrab = { finger ->
                        heldNavKeys.releaseAll()
                        navFloating = true
                        moveNavFloatTo(finger.x, finger.y)
                    },
                    onDrag = { dragNavFloat(it) },
                    onRelease = { saveNavFloat(vm.img.id) },
                )) {
                if (!navFloating || vm.settings.trackball) Surface(
                    color = vmTheme.barColor?.let { Color(it) } ?: MaterialTheme.colorScheme.secondaryContainer,
                    shape = if (vmTheme.roundedBar) androidx.compose.foundation.shape.RoundedCornerShape(28.dp) else androidx.compose.ui.graphics.RectangleShape,
                    modifier = (if (sideways) Modifier.fillMaxHeight() else Modifier.fillMaxWidth())
                        .padding(if (vmTheme.roundedBar) 6.dp else 0.dp),
                ) {
                    ControlStrip(stripTurns, Modifier.navigationBarsPadding(), trackball = {
                        if (vm.settings.trackball) Column(
                            if (sideways) Modifier.width(112.dp) else Modifier,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            val dpad = vm.settings.trackballDpad
                            val motion = remember(vm.settings.trackballStepDp, dpad) { TrackballMotion(vm.settings.trackballStepDp.toFloat()) }
                            val description = stringResource(R.string.nav_trackball)
                            AndroidView(
                                factory = { ctx -> TrackballView(ctx) },
                                modifier = Modifier.padding(vertical = 8.dp).size(72.dp)
                                    .onGloballyPositioned { navTrackballBounds = it.boundsInRoot() },
                                update = { view ->
                                    view.contentDescription = description
                                    view.motion = motion; view.dpad = dpad
                                    view.onRoll = { dx, dy ->
                                        if (dpad) vm.input.dpadMotion(dx, dy) else vm.input.trackball(dx, dy)
                                    }
                                    view.onSelect = {
                                        if (dpad) vm.input.press(vm.input.centerCode) else vm.input.trackballClick()
                                    }
                                },
                            )
                            DisposableEffect(Unit) { onDispose { navTrackballBounds = null } }
                            var connected by remember { mutableStateOf(false) }
                            LaunchedEffect(Unit) { while (true) { connected = vm.input.trackballConnected > 0; delay(500) } }
                            if (!dpad && (!connected || vm.recoveryMode)) {
                                Text(stringResource(if (vm.recoveryMode) R.string.nav_trackball_recovery else R.string.nav_trackball_waiting),
                                    style = MaterialTheme.typography.labelSmall, color = Color.LightGray)
                            }
                        }
                    }, buttons = {
                        if (showStrip && !navFloating) ControlButtons(sideways) {
                            NavKeys(sideways, reversed = stripTurns == 1 || stripTurns == 2, extrasFirst = stripTurns == 1 || stripTurns == 2,
                                keyRotation = app.aemu.core.HostDisplayPolicy.controlIconRotation(tablet, hostUi.tabletNavbarRotation, iconTurns, windowTurns),
                                compact = 1f)
                        }
                        // Trackball-only layouts (and a trackball whose keys float away) still keep it above a navbar-sized safety zone.
                        if ((!showStrip || navFloating) && vm.settings.trackball) Spacer(if (sideways) Modifier.width(52.dp) else Modifier.height(52.dp))
                    })
                }
                }
            }

            // The mini floating button bar: the pill of the menu button, with as many keys as the bar has. Hold it and move it to
            // drag it; "Dock the button bar" in the menu puts it back. The box is only the area it may travel in (no touches).
            Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(8.dp)
                .onSizeChanged { navFloatArea = it }
                .onGloballyPositioned { navFloatAreaRoot = it.positionInRoot() }) {
                if (navFloating && navCanFloat) {
                    val (left, top) = app.aemu.core.FloatingNavPolicy.topLeft(navFloatFrac.x, navFloatFrac.y,
                        navFloatArea.width, navFloatArea.height, navFloatSize.width, navFloatSize.height)
                    Surface(
                        color = vmTheme.barColor?.let { Color(it) } ?: MaterialTheme.colorScheme.secondaryContainer,
                        shape = CircleShape,
                        modifier = Modifier
                            .offset { IntOffset(left.roundToInt(), top.roundToInt()) }
                            .onSizeChanged { navFloatSize = it }
                            .holdAndDrag(
                                enabled = true,
                                onGrab = { },
                                onDrag = { dragNavFloat(it) },
                                onRelease = { saveNavFloat(vm.img.id) },
                            ),
                    ) {
                        Row(Modifier.padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                            NavKeys(sideways = true, reversed = false, extrasFirst = false,
                                keyRotation = app.aemu.core.HostDisplayPolicy.floatingIconRotation(tablet, iconTurns, windowTurns),
                                compact = 40f / 48f)
                        }
                    }
                }
            }

            // Floating input windows sit above the guest screen and the bar; the empty Box below has no pointer handler
            Box(Modifier.fillMaxSize()) {
                if (keyboardOpen && extraKeyboard) VirtualKeyboardWindow({ code, down -> vm.input.typeKey(code, down) }, if (preOne) LegacyKeys.rows else VirtualKeyboardLayout.rows) { keyboardOpen = false }
                if (keypadOpen && extraKeypad) KeypadWindow({ code, down -> vm.input.key(code, down) }, vm.input.homeCode) { keypadOpen = false }
                if (sliderOut && extraPlay && !skinGamepad) XperiaPlayWindow({ code, down -> vm.input.key(code, down) }) { sliderOut = false }
            }

            if (navCollapsed && (showStrip || vm.settings.trackball) && !showLog) Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(8.dp)
                .onSizeChanged { navHandleArea = it }) {
                LaunchedEffect(navHandleArea, navHandleSize) {
                    if (!navHandlePlaced && navHandleArea.width > 0 && navHandleSize.width > 0) {
                        navHandlePlaced = true
                        navHandleOffset = clampNavHandle(Offset((navHandleArea.width - navHandleSize.width) / 2f,
                            (navHandleArea.height - navHandleSize.height).toFloat()))
                    }
                }
                Box(Modifier
                    .offset { IntOffset(navHandleOffset.x.roundToInt(), navHandleOffset.y.roundToInt()) }
                    .pointerInput(Unit) {
                        detectDragGestures(onDrag = { ch, d ->
                            ch.consume()
                            navHandleOffset = clampNavHandle(clampNavHandle(navHandleOffset) + d)
                        }, onDragEnd = { navHandleOffset = snapNavHandle(navHandleOffset) })
                    }
                    .onSizeChanged { navHandleSize = it }) {
                    FilledTonalIconButton(onClick = { navCollapsed = false }, modifier = Modifier.size(40.dp)) {
                        Icon(when (navHandleEdge) {
                            1 -> Icons.Rounded.KeyboardArrowDown
                            2 -> Icons.Rounded.KeyboardArrowRight
                            3 -> Icons.Rounded.KeyboardArrowLeft
                            else -> Icons.Rounded.KeyboardArrowUp
                        }, contentDescription = stringResource(R.string.nav_show))
                    }
                }
            }
        }
        }
    }

    /** A hardware key drawn on the device skin: pressed and held like the bar's keys. */
    @Composable
    private fun SkinKeyZone(button: NavButton, area: app.aemu.core.DeviceSkin.Box) {
        val code = when (button) {
            NavButton.HOME -> vm.input.homeCode
            NavButton.CENTER -> vm.input.centerCode
            else -> button.scanCode
        }
        val view = androidx.compose.ui.platform.LocalView.current
        val density = androidx.compose.ui.platform.LocalDensity.current
        val label = stringResource(button.labelRes())
        Box(Modifier
            .offset { androidx.compose.ui.unit.IntOffset(area.left, area.top) }
            .size(with(density) { area.width.toDp() }, with(density) { area.height.toDp() })
            .semantics { contentDescription = label; role = androidx.compose.ui.semantics.Role.Button }
            .pointerInput(code) {
                detectTapGestures(onPress = {
                    view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    heldNavKeys.down(code)
                    try { tryAwaitRelease() } finally { heldNavKeys.up(code) }
                })
            })
    }

    /** A zone of a skin's picture that does something while touched: [onDown] when pressed, [onUp] when let go (or the touch is lost). */
    @Composable
    private fun SkinTouchZone(id: String, area: app.aemu.core.DeviceSkin.Box, onDown: () -> Unit, onUp: () -> Unit = {}) {
        val view = androidx.compose.ui.platform.LocalView.current
        val density = androidx.compose.ui.platform.LocalDensity.current
        val down = androidx.compose.runtime.rememberUpdatedState(onDown)
        val up = androidx.compose.runtime.rememberUpdatedState(onUp)
        Box(Modifier
            .offset { androidx.compose.ui.unit.IntOffset(area.left, area.top) }
            .size(with(density) { area.width.toDp() }, with(density) { area.height.toDp() })
            .semantics { contentDescription = id; role = androidx.compose.ui.semantics.Role.Button }
            .pointerInput(id) {
                detectTapGestures(onPress = {
                    view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    down.value()
                    try { tryAwaitRelease() } finally { up.value() }
                })
            })
    }

    /** Stock recovery "No command" screen: hold Power, tap Volume Up, release Power. */
    @Composable
    private fun GoToRecoveryButton(sideways: Boolean, compact: Float = 1f) {
        val label = stringResource(R.string.nav_go_to_recovery)
        if (sideways) IconButton(onClick = { vm.input.enterStockRecoveryMenu() }, modifier = Modifier.size(48.dp * compact)) {
            Icon(Icons.Rounded.RestartAlt, label, tint = Color.White)
        } else TextButton(onClick = { vm.input.enterStockRecoveryMenu() },
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp)) {
            Text(label, color = Color.White, maxLines = 1, style = MaterialTheme.typography.labelLarge)
        }
    }

    /**
     * The guest's LED above its screen: Sony's illumination bar as a glowing strip, other phones' notification LED as
     * a dot. Blinks with the guest's on/off times.
     */
    @Composable
    private fun LedIndicator(l: app.aemu.core.Lights.Led, modifier: Modifier, spot: Pair<Int, Int>? = null) {
        var on by remember(l) { mutableStateOf(true) }
        LaunchedEffect(l) {
            if (l.onMs > 0 && l.offMs > 0) while (true) { on = true; delay(l.onMs.toLong()); on = false; delay(l.offMs.toLong()) }
        }
        val alpha by androidx.compose.animation.core.animateFloatAsState(if (on) 1f else 0.08f,
            androidx.compose.animation.core.tween(if (on) 120 else 260), label = "led")
        val c = Color(0xff000000.toInt() or (l.color and 0xffffff))
        val sony = vm.img.skin.contains("Xperia", true) || vm.img.brand.contains("Sony", true)
        val density = androidx.compose.ui.platform.LocalDensity.current
        val y = with(density) { (guestTopPx.toDp() - 10.dp).coerceAtLeast(4.dp) }
        // with a skin the LED is centred on its spot; without one it keeps its place above the guest screen
        fun placed(w: androidx.compose.ui.unit.Dp, h: androidx.compose.ui.unit.Dp): Modifier =
            if (spot == null) modifier.offset(y = y)
            else modifier.offset { androidx.compose.ui.unit.IntOffset(spot.first - w.roundToPx() / 2, spot.second - h.roundToPx() / 2) }
        if (sony) {
            Box(
                placed(160.dp, 6.dp)
                    .width(160.dp)
                    .height(6.dp)
                    .alpha(alpha)
                    .clip(RoundedCornerShape(3.dp))
                    .background(
                        androidx.compose.ui.graphics.Brush.horizontalGradient(
                            listOf(Color.Transparent, c.copy(alpha = 0.4f), c, c.copy(alpha = 0.4f), Color.Transparent)
                        )
                    )
            )
        } else {
            Box(
                placed(14.dp, 14.dp).size(14.dp)
                    .alpha(alpha)
                    .background(androidx.compose.ui.graphics.Brush.radialGradient(listOf(c, c.copy(alpha = 0.55f), Color.Transparent)), CircleShape)
            )
        }
    }

    @Composable
    private fun BootCard(minimize: (() -> Unit)?) {
        val interaction = if (minimize == null) Modifier else Modifier.pointerInput(minimize) {
            detectTapGestures { minimize() }
        }

        Card(
            modifier = Modifier.widthIn(max = 360.dp).padding(24.dp).then(interaction),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
                contentColor = MaterialTheme.colorScheme.onSurface),
            shape = MaterialTheme.shapes.extraLarge,
        ) {
            Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (state == GuestVm.State.FAILED) {
                    Text(stringResource(R.string.failed_start), style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(8.dp))
                    Text(vm.failure?.text(androidx.compose.ui.platform.LocalContext.current) ?: "", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.height(16.dp))
                    if (vm.recoveryMode) {
                        // the recovery quit: let the person read why, try again, or go on to Android
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { thread { vm.stop(); vm.boot() } }, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.vm_recovery_retry))
                            }
                            FilledTonalButton(onClick = { rebootVm(false) }, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.vm_boot_system))
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { showLog = true }) { Text(stringResource(R.string.log)) }
                                OutlinedButton(onClick = { stopVm() }) { Text(stringResource(R.string.close)) }
                            }
                        }
                    } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { stopVm() }) { Text(stringResource(R.string.close)) }
                        Button(onClick = { thread { vm.stop(); vm.boot() } }) { Text(stringResource(R.string.retry)) }
                    }
                } else {
                    LoadingIndicator(Modifier.size(64.dp))
                    Spacer(Modifier.height(16.dp))
                    Text(vm.img.name, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(vm.img.displayVersion, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(12.dp))
                    val phase = when (state) {
                        GuestVm.State.PREPARING -> stringResource(R.string.st_preparing)
                        GuestVm.State.STOPPING -> stringResource(R.string.st_stopping)
                        else -> "…"
                    }
                    Text(phase, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    if (vm.img.bootCount == 0 && state == GuestVm.State.PREPARING) {
                        Spacer(Modifier.height(6.dp))
                        Text(stringResource(R.string.first_boot_hint),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(logLines.lastOrNull()?.substringAfter(' ') ?: "", style = Mono, maxLines = 2,
                        overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    @Composable
    private fun LogPanel(onClose: () -> Unit) {
        var guestTab by remember { mutableStateOf(false) }
        // Modified for AEmulator Plus: the save button writes the full DiagExport zip to a place the person picks in the built-in browser
        val saveZip = rememberSaveFilePicker("application/zip") { uri -> if (uri != null) saveLogsTo(uri) }
        val guestLines = remember { mutableStateListOf<String>() }
        LaunchedEffect(guestTab) {
            while (guestTab) {
                val recs = GuestLog.tail(vm.paths.root, 128 * 1024).takeLast(300)
                guestLines.clear(); guestLines.addAll(recs.map { "${it.prio} ${it.tag}: ${it.msg}" })
                delay(1500)
            }
        }
        val list = if (guestTab) guestLines else logLines
        Surface(Modifier.fillMaxSize(), color = Color(0xF0101410), contentColor = Color(0xFFE2E3DD)) {
            Column(Modifier.statusBarsPadding().navigationBarsPadding().imePadding().padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.log), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    IconButton(onClick = { copyLog(list.toList()) }) { Icon(Icons.Rounded.ContentCopy, stringResource(R.string.log_copy)) }
                    IconButton(onClick = { saveZip.launch(app.aemu.core.DiagExport.suggestedName(vm)) }) {
                        Icon(Icons.Rounded.Download, stringResource(R.string.log_export))
                    }
                    FilledTonalIconButton(onClick = onClose) { Icon(Icons.Rounded.Close, stringResource(R.string.close)) }
                }
                Spacer(Modifier.height(8.dp))
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    SegmentedButton(selected = !guestTab, onClick = { guestTab = false }, shape = SegmentedButtonDefaults.itemShape(0, 2)) {
                        Text(stringResource(R.string.host), maxLines = 1)
                    }
                    SegmentedButton(selected = guestTab, onClick = { guestTab = true }, shape = SegmentedButtonDefaults.itemShape(1, 2)) {
                        Text(stringResource(R.string.guest_log), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Spacer(Modifier.height(8.dp))
                val st = rememberLazyListState()
                LaunchedEffect(list.size) { if (list.isNotEmpty()) st.scrollToItem(list.size - 1) }
                SelectionContainer {
                    LazyColumn(state = st, modifier = Modifier.fillMaxSize()) {
                        items(list) { Text(it, style = Mono, color = Color(0xFFCFE8CF)) }
                    }
                }
            }
        }
    }

    private fun copyLog(lines: List<String>) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("AEmulator log", lines.joinToString("\n")))
        Toast.makeText(this, R.string.log_copied, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_ID = "id"
        const val EXTRA_RECOVERY = "recovery"
        const val EXTRA_LOW_POWER = "low_power"

        /** The window of machine [id] in process slot [slot]. */
        fun intentFor(ctx: Context, slot: Int, id: String?, recovery: Boolean = false, lowPower: Boolean = false, overlay: Boolean = false): Intent =
            Intent(ctx, VmSlots.activityClass(slot, overlay)).apply {
                if (id != null) putExtra(EXTRA_ID, id)
                putExtra(EXTRA_RECOVERY, recovery); putExtra(EXTRA_LOW_POWER, lowPower)
            }

        /**
         * Opens machine [id] as a tab of the one app window. Machines run side by side, each in a process slot of its own:
         * one that is already running keeps its slot and is simply brought to the front; a new one takes a free slot.
         * False when every slot is taken.
         */
        fun start(ctx: Context, id: String, recovery: Boolean = false, lowPower: Boolean = false): Boolean {
            runCatching { TabRegistry.live(ctx) } // drops tabs of machines that are gone
            val running = VmSlots.slotOf(ctx, id) != null
            val slot = VmSlots.allocate(ctx, id)
            if (slot < 0) {
                Toast.makeText(ctx, ctx.getString(R.string.vm_slots_full, VmSlots.COUNT), Toast.LENGTH_LONG).show()
                return false
            }
            TabRegistry.open(ctx, id)
            // a machine that already runs in a tab of two comes back with its partner
            val tab = if (running) TabRegistry.entryOf(ctx, id) else null
            if (tab != null && tab.isGroup) TabNav.openTab(ctx, tab)
            else TabNav.show(ctx, intentFor(ctx, slot, id, recovery, lowPower))
            return true
        }
    }
}

val LocalPanePos = staticCompositionLocalOf<Char?> { null }

@Composable
fun VmDialogWindowConfig(panePos: Char? = LocalPanePos.current) {
    val view = LocalView.current
    DisposableEffect(view, panePos) {
        val window = findDialogWindow(view)
        if (window != null) {
            val dm = view.resources.displayMetrics
            val density = dm.density
            val screenW = dm.widthPixels
            val screenH = dm.heightPixels
            val gap = (2 * density).toInt().coerceAtLeast(2)
            val (paneW, paneH) = app.aemu.core.SplitLayout.paneSize(panePos, screenW, screenH, gap)
            val realW = if (paneW == app.aemu.core.SplitLayout.MATCH) screenW else paneW
            val realH = if (paneH == app.aemu.core.SplitLayout.MATCH) screenH else paneH

            when (panePos) {
                'T' -> {
                    window.setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                    window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, realH)
                }
                'B' -> {
                    window.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                    window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, realH)
                }
                'L' -> {
                    window.setGravity(Gravity.LEFT or Gravity.CENTER_VERTICAL)
                    window.setLayout(realW, WindowManager.LayoutParams.MATCH_PARENT)
                }
                'R' -> {
                    window.setGravity(Gravity.RIGHT or Gravity.CENTER_VERTICAL)
                    window.setLayout(realW, WindowManager.LayoutParams.MATCH_PARENT)
                }
                else -> {
                    window.setGravity(Gravity.CENTER)
                    window.setLayout(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT)
                }
            }
        }
        onDispose {}
    }
}

private fun findDialogWindow(view: View): Window? {
    var p: ViewParent? = view.parent
    while (p != null) {
        if (p is DialogWindowProvider) return p.window
        p = p.parent
    }
    return null
}

