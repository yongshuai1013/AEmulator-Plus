/* Modified for AEmulator Sunset, 2026-10-03: optional firmware boot media services.
 * Modified for AEmulator Plus, 2026-11-24: Marvell FileMonitorService.
 * GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.File

/**
 * Разбор init*.rc прошивки и построение плана загрузки: какие службы и в каком порядке запускать
 * вместо init, какие сокеты им создать, какие переменные окружения и каталоги нужны.
 * Порядок — как у настоящего Android: servicemanager → surfaceflinger → … → zygote.
 */
object InitPlan {

    data class RcService(
        val name: String,
        val argv: List<String>,
        val sockets: MutableMap<String, String> = LinkedHashMap(),
        var user: String = "root",
        var group: String = "root",
        var oneshot: Boolean = false,
        var disabled: Boolean = false,
        var cls: String = "default",
    )

    data class Rc(
        val services: Map<String, RcService>,
        val exports: Map<String, String>,
        val dirs: List<String>,
        /** setprop из секций init/boot (не из триггеров по свойствам) */
        val setprops: Map<String, String> = emptyMap(),
        /** Added for AEmulator Plus (2026-11-09): the definitions a later one of the same service name replaced, oldest first (see [withProgramsInTree]) */
        val shadowed: Map<String, List<RcService>> = emptyMap(),
    )

    /** Разбирает набор .rc-файлов (корень рамдиска и /system/etc/init, если есть). */
    /**
     * @param props свойства прошивки: export внутри «on property:x=y» / «on early_property:x=y» учитывается,
     *   только если условие выполняется, и перекрывает безусловные (так init применяет их позже, чем on init) —
     *   MIUI/MTK так задают BOOTCLASSPATH для user-сборки.
     */
    /**
     * 11+: init.rc and what it imports live in /system/etc/init/hw, all the zygote variants side by side; init takes
     * the one ro.zygote names. (Before that they are in the root directory, the right variant only.)
     */
    fun hwRcFiles(root: File, props: Map<String, String>): List<File> {
        val zygote = "init.${props["ro.zygote"] ?: "zygote64_32"}.rc"
        return File(root, "system/etc/init/hw").listFiles()
            ?.filter { it.isFile && it.name.endsWith(".rc") && (!it.name.startsWith("init.zygote") || it.name == zygote) }
            ?.sortedBy { if (it.name == "init.rc") "" else it.name } ?: emptyList()
    }

    fun parse(files: List<File>, props: Map<String, String> = emptyMap(), includeCharging: Boolean = false): Rc {
        val services = LinkedHashMap<String, RcService>()
        val shadowed = LinkedHashMap<String, MutableList<RcService>>()
        val exports = LinkedHashMap<String, String>()
        val condExports = LinkedHashMap<String, String>()
        // режимы, в которые эмулятор не грузится: заводской, зарядка, восстановление
        // (MediaTek: advanced_meta_init.rc is the META/engineering-mode copy of init.rc; it redefines zygote, netd, installd,
        // keystore, vold… with other sockets and must never override the normal definitions)
        val skip = Regex("""(?i)^(factory_init|(advanced_)?meta_init|init[.]charging|init[.]recovery|lpm|fota|FWUpgradeInit).*[.]rc$""")
        val dirs = ArrayList<String>()
        val setprops = LinkedHashMap<String, String>()
        for (f in files) {
            val chargingRc = f.name.startsWith("init.charging", true) || f.name.startsWith("lpm", true)
            if (!f.isFile || (skip.matches(f.name) && !(includeCharging && chargingRc))) continue
            var cur: RcService? = null
            var propTrigger = false
            var condOk: Boolean? = null
            for (raw in f.readLines()) {
                val ln = raw.trim()
                if (ln.isEmpty() || ln.startsWith("#")) continue
                val t = ln.split(Regex("\\s+"))
                when (t[0]) {
                    "service" -> {
                        cur = if (t.size >= 3) RcService(t[1], t.drop(2)).also {
                            // (the later definition still wins; the one it replaces is kept for withProgramsInTree)
                            services[t[1]]?.let { old -> shadowed.getOrPut(t[1]) { ArrayList() }.add(old) }
                            services[t[1]] = it
                        } else null
                    }
                    "on" -> {
                        cur = null
                        val conds = t.drop(1).filter { it.startsWith("property:") || it.startsWith("early_property:") }
                        propTrigger = conds.isNotEmpty()
                        condOk = if (conds.isEmpty()) null else conds.all { c ->
                            val kv = c.substringAfter(':'); val k = kv.substringBefore('='); val v = kv.substringAfter('=', "*")
                            props[k]?.let { v == "*" || it == v } ?: false
                        }
                    }
                    "import" -> cur = null
                    "setprop" -> if (cur == null && !propTrigger && t.size >= 3 && !t[2].startsWith("$")) setprops.putIfAbsent(t[1], t.drop(2).joinToString(" ").removeSurrounding("\""))   // init takes "" as an empty value (11: sys.shutdown.requested)
                    "export" -> if (t.size >= 3) when (condOk) {
                        null -> if (f == files.first() || t[1] !in exports) exports[t[1]] = t.drop(2).joinToString(" ")
                        true -> condExports[t[1]] = t.drop(2).joinToString(" ")
                        false -> {}
                    }
                    "mkdir" -> if (t.size >= 2) dirs.add(t[1])
                    // "<mode>", or "<mode>,<type>" for a socket that is not a stream one (tombstoned: seqpacket)
                    "socket" -> cur?.let { if (t.size >= 4) it.sockets[t[1]] = if (t[2] == "stream") t[3] else "${t[3]},${t[2]}" }
                    "user" -> cur?.let { if (t.size >= 2) it.user = t[1] }
                    "group" -> cur?.let { if (t.size >= 2) it.group = t[1] }
                    "oneshot" -> cur?.oneshot = true
                    "disabled" -> cur?.disabled = true
                    "class" -> cur?.let { if (t.size >= 2) it.cls = t[1] }
                }
            }
        }
        exports.putAll(condExports)
        return Rc(services, exports, dirs, setprops, shadowed)
    }

    /**
     * Added for AEmulator Plus (2026-11-09). parse() keeps the LAST definition of a service name (init itself keeps the first and
     * ignores the rest). On a 32-bit MediaTek board two rc files define "power-hal-1-0": the board's own
     * android.hardware.power@1.0-service-mediatek.rc and the engine's android.hardware.power@1.0-service.rc (an rc is no ELF, so it
     * goes into a 32-bit tree although the engine's 64-bit program does not). The engine's one sorts last and wins, names a program
     * that is not in the tree, and plan() drops the service without a word: nothing registered
     * android.hardware.power@1.0::IPower/default and system_server stayed in StartPowerManager for ever (zygote: "Waited one second
     * for android.hardware.power@1.0::IPower/default").
     *
     * Where the winning definition's program is not in the tree, the latest earlier definition whose program is takes its place.
     * Where the program is there nothing changes: the last definition still wins (the audio and zygote rcs rely on that).
     */
    private fun withProgramsInTree(rc: Rc, root: File): Rc {
        if (rc.shadowed.isEmpty()) return rc
        fun inTree(s: RcService) = File(root, s.argv.first().removePrefix("/")).isFile
        val services = LinkedHashMap(rc.services)
        for ((name, earlier) in rc.shadowed) {
            val last = services[name] ?: continue
            if (inTree(last)) continue
            earlier.lastOrNull { inTree(it) }?.let { services[name] = it }
        }
        return rc.copy(services = services)
    }

    private val AID = mapOf(
        "root" to 0, "system" to 1000, "radio" to 1001, "bluetooth" to 1002, "graphics" to 1003,
        "input" to 1004, "audio" to 1005, "camera" to 1006, "log" to 1007, "compass" to 1008,
        "mount" to 1009, "wifi" to 1010, "adb" to 1011, "install" to 1012, "media" to 1013,
        "dhcp" to 1014, "sdcard_rw" to 1015, "vpn" to 1016, "keystore" to 1017, "usb" to 1018,
        "drm" to 1019, "mdnsr" to 1020, "gps" to 1021, "media_rw" to 1023, "shell" to 2000, "net_bt_admin" to 3001,
        "inet" to 3003, "nobody" to 9999,
    )

    /**
     * Порядок и правила запуска известных служб. Остальные службы init (вендорские демоны,
     * rild, vold, adbd, debuggerd…) не запускаем: их роль играет хост или они трогают железо.
     */
    private data class Rule(val name: String, val alt: List<String> = emptyList(), val waitSocket: String? = null,
                            val delayMs: Long = 0, val restart: Boolean = false, val minApi: Int = 0)

    private val ORDER = listOf(
        Rule("servicemanager", delayMs = 1500),
        Rule("hwservicemanager", delayMs = 800, minApi = 26),
        Rule("vndservicemanager", delayMs = 500, minApi = 26),
        Rule("surfaceflinger", delayMs = 2000, minApi = 14),
        Rule("healthd", delayMs = 500, minApi = 19),
        Rule("keystore", delayMs = 300),
        Rule("installd", waitSocket = "installd"),
        Rule("netd", waitSocket = "netd"),
        Rule("drm", alt = listOf("drmserver"), delayMs = 500),
        Rule("media", alt = listOf("mediaserver"), delayMs = 1000, restart = true),
        Rule("zygote"),
        Rule("zygote_secondary", minApi = 21),
    )

    /** Строит план загрузки из разобранных rc-файлов; для отсутствующих служб берёт умолчания. */
    fun plan(parsed: Rc, api: Int, root: File): List<GuestService> {
        val rc = withProgramsInTree(parsed, root)
        val out = ArrayList<GuestService>()
        for (r in ORDER) {
            if (r.name == "zygote_secondary" && (rc.setprops["ro.zygote"] == "zygote64" || !File(root, "system/bin/app_process32").isFile)) continue
            val found = (listOf(r.name) + r.alt).firstNotNullOfOrNull { rc.services[it] }
            // Honeycomb (3.x) ROMs run surfaceflinger as an init service (init.rc sets system_init.startsurfaceflinger 0),
            // so system_server waits for it forever; honour the service when the ROM declares it
            if (api in 1 until r.minApi && found == null) continue
            // Some firmware exports lack the app_process -> app_process32 symlink, but init.zygote32.rc still names
            // /system/bin/app_process. If only app_process32 exists, ignore the ramdisk's zygote definition and
            // launch app_process32 (defaults() already builds that command line).
            val zygote32Only = r.name == "zygote" &&
                !File(root, "system/bin/app_process").isFile && File(root, "system/bin/app_process32").isFile
            var def = found?.takeUnless { zygote32Only }?.let { toService(it, r) } ?: defaults(r.name, api, root)?.let {
                it.copy(waitSocket = r.waitSocket, delayMs = r.delayMs, restart = r.restart)
            } ?: continue
            // 8.0+ installd is a binder service: there is no socket to wait for
            if (r.name == "installd" && api >= 26) def = def.copy(waitSocket = null, delayMs = 300)
            // 10+: netd is reached over binder too
            if (r.name == "netd" && api >= 29) def = def.copy(waitSocket = null, delayMs = 500)
            if (!File(root, def.argv.first().removePrefix("/")).isFile) continue
            out.add(normalHealthd(def))
        }
        // вендорские демоны: system_server прошивок Samsung/HTC/LG ждёт их службы (tvout и т.п.)
        val known = ORDER.flatMap { listOf(it.name) + it.alt }.toSet() + setOf("surfaceflinger")
        val extras = rc.services.values.filter { sv ->
            val bin = sv.argv.first()
            val base = bin.substringAfterLast('/')
            // (a HAL marked oneshot is one its client restarts: the audio service)
            (!sv.disabled || isStartedDisabledHal(sv)) && (!sv.oneshot || bin.substringBeforeLast('/').endsWith("/bin/hw") || isOplusMmList(bin)) && sv.cls != "charger" && !isLpm(sv.name, base, sv.cls) &&
                sv.name !in known && sv.name !in SKIP && base !in SKIP_BIN &&
                // префиксом совпадают только явные «xxx_» и длинные имена: иначе «sh» отсекал бы shelld (MIUI) и т.п.
                // Samsung's sensorhubservice is a binder service system_server waits for without a timeout (S4/S5 TouchWiz), not a sensor daemon
                (base == "sensorhubservice" || SKIP_BIN.none { base == it || ((it.endsWith("_") || it.length >= 5) && base.startsWith(it)) }) && !base.endsWith(".sh") &&
                // (10+: the software codec service is a program of its APEX module)
                // Modified for AEmulator Plus (2026-11-01): 12+ keeps the HIDL ashmem allocator in system_ext. Nothing started it, so
                // AudioFlinger waited for android.hidl.allocator@1.0::IAllocator/ashmem inside its effects factory (879 "Waited one
                // second" lines), audioserver never answered, system_server's main thread hung in AudioSystem.setMasterBalance and
                // the watchdog killed it after 65 s; zygote leaves with its system_server (exit 137).
                (bin.startsWith("/system/bin/") || bin.startsWith("/system/xbin/") || bin.startsWith("/vendor/bin/") || bin.startsWith("/apex/") ||
                    isHidlAllocator(bin) || isOplusMmList(bin)) &&
                File(root, bin.removePrefix("/")).isFile
        }.map { sv -> GuestService(sv.name, sv.argv, sv.sockets.toMap(), delayMs = 200, optional = true,
            // the camera service connects to itself (the API 1 parameters of each camera) and trusts that call only
            // from its own uid or the media one, never from root
            // (the program exists from 7.0 on, and 7.x checks the same way)
            uid = if (sv.name == "cameraserver") 1047 else 0, gid = if (sv.name == "cameraserver") 1047 else 0,
            // 8.0+: a service without a class is in none of the classes init starts (the WebView zygotes, which
            // system_server starts itself for the ABI of the WebView package)
            onDemand = api >= 26 && sv.cls == "default") }
        // Added for AEmulator Plus (2026-12-04): see healthHalFallback
        val extrasWithHealth = healthHalFallback(extras + out, root, api)?.let { extras + it } ?: extras
        // Treble (8.0+): the HALs are programs of their own (/vendor/bin/hw), and surfaceflinger, keystore and
        // system_server wait for the ones the vendor manifest lists: they go up right after the service managers
        // (Added 2026-11-18: Oplus's MMListService goes up with the HALs: audioserver asks for it for every playback thread)
        val (mmList, extras2) = extrasWithHealth.partition { isOplusMmList(it.argv.first()) }
        val (hals, rest) = extras2.partition { it.argv.first().substringBeforeLast('/').endsWith("/bin/hw") }
        val sf = out.indexOfFirst { it.name == "surfaceflinger" }.let { if (it < 0) out.size else it }
        out.addAll(sf, hals.map { it.copy(delayMs = 100, optional = false) })
        out.addAll(sf + hals.size, mmList.map { it.copy(delayMs = 100) })
        val z = out.indexOfFirst { it.name == "zygote" }.let { if (it < 0) out.size else it }
        out.addAll(z, rest)
        // Added for AEmulator Plus (2026-11-24): Marvell PXA Samsung firmware (GT-I8250, 2.3.6). Its mediaserver's audio calibration
        // thread asks the service manager for com.marvell.FileMonitorService once a second, for ever ("Waiting for service
        // com.marvell.FileMonitorService..." 90+ times in a minute, "Reload audio calibration file failed!"). The daemon that
        // registers it is in the tree, but the rc entry is oneshot/disabled or missing, so the filter above never started it.
        marvellFileMonitor(root, out)?.let { fm ->
            val at = listOf("mediaserver", "zygote").firstNotNullOfOrNull { n -> out.indexOfFirst { it.name == n }.takeIf { it >= 0 } } ?: out.size
            out.add(at, fm)
        }
        // Added for AEmulator Plus (2026-11-10): HyperOS 3 "Rust runtime". The launcher (com.miui.home) is started through
        // hyos_spawner's socket, not through zygote (its package has no dex of its own); init.hyos_spawner.rc starts the
        // service once zygote runs. Last in the plan, so after zygote. See HyperOsCompat.
        rc.services["hyos_spawner"]?.takeIf { api >= 34 && File(root, it.argv.first().removePrefix("/")).isFile }?.let { sv ->
            out.add(GuestService(sv.name, sv.argv, sv.sockets.toMap(), uid = 0, gid = AID[sv.group] ?: 1000, delayMs = 500, optional = true))
        }
        // Samsung 2.x boot logo + sound (playlogos1 is a oneshot, so the filter above never picks it up)
        return BootMediaServices.withLegacyLogo(out, root, api)
    }

    /**
     * Added for AEmulator Plus (2026-12-04). Android 17's BatteryService.onStart asks for the health HAL the vendor manifest declares
     * (android.hardware.health.IHealth/default, AIDL) with waitForDeclaredService, which has no timeout, on system_server's main
     * thread: "Waited one second for android.hardware.health.IHealth/default" for ever, the watchdog kills system_server after about
     * a minute and zygote leaves with it (exit 137, OnePlus PLR110 / HyperOS 4.0, "WATCHDOG" stack: HealthServiceWrapperAidl.<init>
     * from BatteryService.onStart). The firmware ships the program (android.hardware.health-service.example) and declares it, but
     * nothing here ever started it: its init entry is not one of the services this plan picks up. Same cure as the thermal, vibrator
     * and Wi-Fi HALs above: start the program when the tree has one and no health service is planned. It reads
     * /sys/class/power_supply, which the engine keeps current (the host battery). Not a charger-mode or recovery variant.
     */
    internal fun healthHalFallback(planned: List<GuestService>, root: File, api: Int): GuestService? {
        if (api < 29) return null
        fun isHealth(base: String) = base.startsWith("android.hardware.health") || base.startsWith("vendor.lineage.health")
        if (planned.any { isHealth(it.argv.firstOrNull()?.substringAfterLast('/').orEmpty()) }) return null
        for (d in listOf("vendor/bin/hw", "system/vendor/bin/hw", "odm/bin/hw")) {
            val f = File(root, d).listFiles()?.filter {
                it.isFile && it.name.startsWith("android.hardware.health") && "charger" !in it.name && "recovery" !in it.name
            }?.minWithOrNull(compareBy<File>({ !it.name.startsWith("android.hardware.health-service") }, { it.name })) ?: continue
            return GuestService("vendor.health-default", listOf("/$d/${f.name}"), delayMs = 200, optional = true)
        }
        return null
    }

    /** Marvell's file monitor binder service, when the tree has the daemon and its library and nothing in [planned] runs it already */
    internal fun marvellFileMonitor(root: File, planned: List<GuestService>): GuestService? {
        val bin = "/system/bin/FileMonitorService"
        if (!File(root, bin.removePrefix("/")).isFile || !File(root, "system/lib/libFileMonitorService.so").isFile) return null
        if (planned.any { it.argv.firstOrNull() == bin || it.name == "FileMonitorService" }) return null
        return GuestService("FileMonitorService", listOf(bin), delayMs = 200, optional = true)
    }

    /**
     * The thermal HAL (android.hardware.thermal-service.*, service vendor.thermal-hal) is declared "disabled" in its rc:
     * the vendor init starts it by name from its own init.<board>.rc, and this plan never runs those triggers. Android 14's
     * system_server (ThermalManagerService) waits for android.hardware.thermal.IThermal/default with no timeout,
     * so it logged "Waited one second for ...IThermal/default" forever and the boot never went on. The binary only
     * reads /sys/devices/virtual/thermal (served by ThermalSysfs), so it is started like the other HALs of /bin/hw.
     */
    private fun isThermalHal(sv: RcService): Boolean {
        val bin = sv.argv.first()
        return bin.substringBeforeLast('/').endsWith("/bin/hw") &&
            (sv.name.contains("thermal", true) || bin.substringAfterLast('/').contains("thermal-service", true))
    }

    /**
     * The AIDL vibrator HAL (android.hardware.vibrator-service.*, service vendor.vibrator.*) is "disabled" in its rc too
     * (Pixel Watch / Wear 11: cs40l25): the vendor init starts it from its own init.<board>.rc or lazily, and neither
     * happens here. The VINTF manifest still declares android.hardware.vibrator.IVibrator/default, so servicemanager
     * logged "trying to start it as a lazy AIDL service" and system_server (VibratorManagerService) logged "Waited one
     * second for ...IVibrator/default" for ever. It is started at boot like the other HALs of /bin/hw.
     */
    private fun isVibratorHal(sv: RcService): Boolean {
        val bin = sv.argv.first()
        return bin.substringBeforeLast('/').endsWith("/bin/hw") &&
            (sv.name.contains("vibrator", true) || bin.substringAfterLast('/').contains("vibrator-service", true))
    }

    /**
     * The Wi-Fi HAL (android.hardware.wifi@1.0-service-lazy, service vendor.wifi_hal_legacy) is a lazy HIDL service:
     * "oneshot disabled" in its rc, started by init when hwservicemanager asks for IWifi/default (ctl.interface_start,
     * which PropService drops for HIDL interfaces). WifiService of 11 then logged "Waited one second for
     * android.hardware.wifi@1.0::IWifi/default" for ever and "mWifi is null", so Wi-Fi never came up. It is started
     * at boot like the other HALs of /bin/hw; where the board has no wireless chip the HAL still registers and Wi-Fi
     * reports a failed start instead of waiting without end.
     */
    private fun isWifiHal(sv: RcService): Boolean {
        val bin = sv.argv.first()
        return bin.substringBeforeLast('/').endsWith("/bin/hw") &&
            (sv.name.startsWith("vendor.wifi_hal", true) || bin.substringAfterLast('/').startsWith("android.hardware.wifi@", true))
    }

    private fun isStartedDisabledHal(sv: RcService) = isThermalHal(sv) || isVibratorHal(sv) || isWifiHal(sv)

    /** Службы init, которые не запускаем: их роль играет хост, или они лезут в железо. */
    /**
     * Samsung low-power-mode (offline charging) daemons: "lpm", "playlpm", "lpmkey", ... The service name, its binary
     * and its init class can each differ between devices (e.g. service "xyz" running /system/bin/lpm), so match all three.
     */
    private val LPM = Regex("""(?i)^(play)?lpm([_.-]?\w*)?$""")
    private fun isLpm(name: String, base: String, cls: String?) =
        LPM.matches(name) || LPM.matches(base) || cls.equals("lpm", true)

    /** Services saved in older imported images that must never run (crash on null binder client). */
    val NEVER_START = setOf("common_time", "tf_daemon")

    private val HEALTHD_MODE_FLAGS = Regex("^-[rcn]+$")

    /**
     * healthd flags select other modes: -r recovery, -c charger, -n "do not register with servicemanager". A ROM's rc
     * can leave such a definition under the name "healthd" (it then overrides the normal one), and healthd started that
     * way never publishes "batteryproperties", so system_server dies in BatteryService. The boot plan needs the plain
     * daemon.
     */
    fun normalHealthd(s: GuestService): GuestService =
        if (s.name == "healthd" && s.argv.drop(1).any { HEALTHD_MODE_FLAGS.matches(it) })
            s.copy(argv = s.argv.take(1) + s.argv.drop(1).filterNot { HEALTHD_MODE_FLAGS.matches(it) })
        else s

    /** The HIDL allocator service of 12+ (system_ext/bin/hw/android.hidl.allocator@1.0-service): the only system_ext program the plan starts. */
    fun isHidlAllocator(bin: String): Boolean =
        bin.startsWith("/system_ext/bin/hw/android.hidl.allocator@") || bin.startsWith("/system/system_ext/bin/hw/android.hidl.allocator@")

    /**
     * Added 2026-11-18. ColorOS / OxygenOS 15+ keep Oplus's MMListService (/system_ext/bin/mmlistservice, class core, binder
     * service "MMListService") in system_ext, a place the plan did not start programs from. Its client is audioserver
     * (OplusMMListWrapper, ListServiceUtils::init, run for every playback thread AudioFlinger opens): with no service it logged
     * "Waiting for service 'MMListService'" and gave up only after several seconds, once per output, so AudioPolicyService
     * registered minutes late and system_server's main thread stayed in AudioService.<init> (AudioSystem.isCallScreeningModeSupported,
     * getService<IAudioPolicyService>) while the boot animation looped.
     */
    fun isOplusMmList(bin: String): Boolean =
        bin == "/system_ext/bin/mmlistservice" || bin == "/system/system_ext/bin/mmlistservice"

    private val SKIP = setOf(
        // lpm: Samsung's charging screen of a phone that is off; started like a service it powers the guest off
        "lpm",
        // kpoc_charger: the same on MediaTek firmware (kernel power-off charging)
        "kpoc_charger",
        // mtkbt: MediaTek's Bluetooth stack daemon; without its chip it fills the log with thousands of lines a second
        "mtkbt",
        // aal: MediaTek's adaptive ambient-light display daemon. Its ioctl on the display driver always fails here and it
        // retries without a pause: "E AALService: DISP_IOCTL_GET_AALSTATISTICS error" 3,000,000 times in 30 s (a 214 MB log),
        // which starves system_server, the window manager's input dispatch stays off ("Dropped event because input dispatch is
        // disabled") and touch never reaches the UI (Android 4.2 MT65xx image, 2026-11-06). Nothing depends on it.
        "aal",
        // mdpd: MediaTek's display-processor (MDP bitblt) daemon. There is no MDP kernel driver here, so its wait loop
        // ("MDP device driver is not opened!" / "MDPK_BITBLT_G_WAIT_REQUEST failed") retries with no pause: it was the only
        // running thread of the whole guest (~60% of a core) and wrote ~1.8 million log lines in two minutes (a 1.3 GB
        // dev/log/main), so system_server never got to finish SurfaceFlinger's start (Android 2.3 MT6575, 2026-11-18).
        // Nothing waits for it: the callers (mediaserver, camera HAL) fall back when the driver is missing.
        "mdpd", "dpfd",
        // mountd (1.0-1.5): cannot mount a block device here; the host answers on its socket instead (VoldStub)
        "mountd",
        "ueventd", "vold", "rild", "ril-daemon", "adbd", "debuggerd", "debuggerd64", "console", "dbus", "bluetoothd",
        "btld", "wpa_supplicant", "p2p_supplicant", "dhcpcd", "racoon", "mtpd", "qemud", "goldfish-setup", "goldfish-logcat",
        "dumpstate", "flash_recovery", "recovery", "redbend_ua", "sreadaheadd", "lpm", "lpmkey", "playlpm", "charger", "macloader",
        "mfgloader", "wlandutservice", "bt_dut_cmd", "bootanim", "samsungani", "playsound", "powersnd", BootMediaServices.LEGACY_LOGO, "sdcard", "fuse_sdcard0",
        "healthd", "logd", "lmkd", "watchdogd", "ril-daemon1", "ril-daemon2", "fota", "gpsd", "sensors", "akmd",
        "rmt_storage", "qmuxd", "netmgrd", "thermald", "mpdecision", "thermal-engine", "time_daemon", "diag", "common_time", "tf_daemon",
    )
    private val SKIP_BIN = setOf(
        "logwrapper", "aal", "mdpd", "dpfd", "sh", "rild", "vold", "wpa_supplicant", "dhcpcd", "bluetoothd", "hciattach", "btld", "adbd",
        "sdcard", "gpsd", "gps", "akmd", "orientationd", "geomagneticd", "sensor", "charging", "playlpm", "lpm", "lpmkey", "bootanimation",
        "rmt_storage", "qmuxd", "netmgrd", "thermald", "mpdecision", "thermal-engine", "fm_", "wifi", "wifi_", "gps_", "hostapd", "mediaserver",
        "common_time", "tf_daemon", "drexe", "npsmobex", "immvibed", "cbd", "smdexe", "ddexe", "mdm_helper", "rilproxy",
        // Qualcomm: камера, TrustZone, модем — лезут в /dev своего железа и сыплют ошибками
        "mm-qcamera", "qcamerasvr", "qseecomd", "bridgemgrd", "irsc_util", "mm-pp-daemon", "ks", "qcks", "efsks",
        "sensors.qcom", "location-mq", "xtwifi", "quipc", "usf_", "adsprpcd", "subsystem_ramdump",
    )

    private fun toService(s: RcService, r: Rule): GuestService {
        val name = when (r.name) { "media" -> "mediaserver"; "drm" -> "drmserver"; else -> r.name }
        return GuestService(
            name = name,
            argv = s.argv,
            sockets = s.sockets.toMap(),
            // службы идут от «root» гостя, как в эталонном стенде: qemu подделывает uid только по запросу
            uid = 0,
            gid = 0,
            waitSocket = r.waitSocket,
            delayMs = r.delayMs,
            restart = r.restart,
        )
    }

    /** Умолчания для образов без init.rc (например, только /system из прошивки). */
    fun defaults(name: String, api: Int, root: File): GuestService? = when (name) {
        "servicemanager" -> GuestService("servicemanager", listOf("/system/bin/servicemanager"))
        "hwservicemanager" -> if (File(root, "system/bin/hwservicemanager").isFile)
            GuestService("hwservicemanager", listOf("/system/bin/hwservicemanager"), mapOf("hwservicemanager" to "0660")) else null
        "vndservicemanager" -> if (File(root, "system/bin/vndservicemanager").isFile)
            GuestService("vndservicemanager", listOf("/system/bin/vndservicemanager", "/dev/vndbinder")) else null
        "surfaceflinger" -> if (api >= 14) GuestService("surfaceflinger", listOf("/system/bin/surfaceflinger")) else null
        // (8.0+: in /system, with its service line in the ramdisk's init.rc a system-only image comes without)
        "healthd" -> listOf("/sbin/healthd", "/system/bin/healthd").firstOrNull { File(root, it.drop(1)).isFile }?.let { GuestService("healthd", listOf(it)) }
        // up to 4.2 keystore serves its own control socket and exits at once without it (4.3+: binder)
        "keystore" -> GuestService("keystore", listOf("/system/bin/keystore", "/data/misc/keystore"),
            if (api <= 17) mapOf("keystore" to "0666") else emptyMap())
        "installd" -> GuestService("installd", listOf("/system/bin/installd"), mapOf("installd" to "0600"))
        "netd" -> GuestService("netd", listOf("/system/bin/netd"),
            if (api >= 14) mapOf("netd" to "0660", "dnsproxyd" to "0660", "mdns" to "0660") else mapOf("netd" to "0660"))
        "media", "mediaserver" -> GuestService("mediaserver", listOf("/system/bin/mediaserver"))
        "drm", "drmserver" -> if (api >= 11) GuestService("drmserver", listOf("/system/bin/drmserver")) else null
        "zygote" -> {
            val app = when {
                File(root, "system/bin/app_process64").isFile -> "/system/bin/app_process64"
                File(root, "system/bin/app_process32").isFile && !File(root, "system/bin/app_process").isFile -> "/system/bin/app_process32"
                else -> "/system/bin/app_process"
            }
            // 10+: zygote takes a second socket from init, for its pool of spare app processes, and stops without it
            GuestService("zygote", listOf(app, "-Xzygote", "/system/bin", "--zygote", "--start-system-server") + (if (api >= 29) listOf("--socket-name=zygote") else emptyList()),
                mapOf("zygote" to "0666") + (if (api >= 29) mapOf("usap_pool_primary" to "0660") else emptyMap()))
        }
        "zygote_secondary" -> {
            val app = if (File(root, "system/bin/app_process32").isFile) "/system/bin/app_process32" else null
            if (app != null && File(root, "system/bin/app_process64").isFile) {
                GuestService("zygote_secondary", listOf(app, "-Xzygote", "/system/bin", "--zygote", "--socket-name=zygote_secondary"), mapOf("zygote_secondary" to "0666") + (if (api >= 29) mapOf("usap_pool_secondary" to "0660") else emptyMap()))
            } else null
        }
        else -> null
    }

    /** Служба, которую гость может попросить через ctl.start (например bootanim). */
    fun optional(name: String, img: GuestImage, root: File): GuestService? = when (name) {
        "bootanim", "bootanimation", "samsungani", "playsound", "powersnd", BootMediaServices.LEGACY_LOGO -> BootMediaServices.resolve(root, name)
        else -> null
    }

    /**
     * Added for AEmulator Plus (2026-11-28): a child zygote that system_server starts with ctl.start (Android 17: zygote_next,
     * the "app zygote" of Chrome's GPU / utility processes, WebView's isolated services and every app with
     * android:useAppZygote). Its rc entry is disabled / oneshot, so [plan] never lists it and the ctl.start found "no such
     * service": NativeZygoteProcess.connectToZygote waited out its timeout ("Timed out to start zygote_next", 20 times in a
     * session) before every one of those processes, on the thread that starts all processes - Chrome's GPU process came up
     * after the browser's 10 s wait ("Timed out waiting for GPU channel", FATAL) and WebView pages hung.
     * Only an app_process service named zygote_* is taken from the rc files, as init would start it.
     */
    fun childZygote(name: String, root: File): GuestService? {
        if (!name.startsWith("zygote_")) return null
        val files = listOf("system/etc/init", "system_ext/etc/init", "system/system_ext/etc/init", "vendor/etc/init", "system/vendor/etc/init")
            .flatMap { d -> File(root, d).listFiles()?.filter { it.isFile && it.name.endsWith(".rc") }?.sortedBy { it.name } ?: emptyList() }
        val sv = runCatching { parse(files).services[name] }.getOrNull()
        // Modified for AEmulator Plus (2026-11-29): the check below used to demand an app_process binary, but on Android 17 zygote_next
        // is its own native executable (/system/bin/zygote_next, init/zygote_next64.rc), so every ctl.start still found "no such
        // service" and system_server kept timing out in NativeZygoteProcess.connectToZygote. A zygote_* service is now taken when its
        // binary is app_process* or a zygote* executable that is in the tree. If the rc entry could not be read at all, the service is
        // built from the executable of the same name with a socket of that name, as the 17 rc entry declares it.
        if (sv == null || sv.argv.isEmpty()) {
            val bin = File(root, "system/bin/$name")
            if (!bin.isFile) return null
            return GuestService(name, listOf("/system/bin/$name"), mapOf(name to "0660"), uid = 0, gid = 0, onDemand = true)
        }
        val exe = sv.argv.first().substringAfterLast('/')
        val inTree = File(root, sv.argv.first().removePrefix("/")).isFile || File(root, "system/" + sv.argv.first().removePrefix("/")).isFile
        if (!exe.startsWith("app_process") && !(exe.startsWith("zygote") && inTree)) return null
        val sockets = if (sv.sockets.isEmpty() && !exe.startsWith("app_process")) mapOf(name to "0660") else sv.sockets.toMap()
        return GuestService(sv.name, sv.argv, sockets, uid = 0, gid = 0, onDemand = true)
    }

    /**
     * The service init would start when servicemanager is asked for a lazy AIDL interface ("interface aidl <name>" in
     * its .rc entry): artd of 14+, which system_server waits for at the first boot, or a skin's own daemon.
     */
    fun lazyAidl(iface: String, root: File): GuestService? {
        // Modified for AEmulator Plus (2026-11-19): the index of every "interface aidl" entry is built once per boot and kept
        // (misses included). servicemanager asks once a second for each lazy name a client waits on, and this used to read all
        // ~400 .rc files line by line on every question, inside the property service lock: system_server's setprop calls
        // starved, the watchdog killed it and SystemUI went with it.
        val key = root.absolutePath
        val idx = lazyAidlIndex.get(key) ?: buildLazyAidlIndex(root).also { lazyAidlIndex[key] = it }
        return idx[iface]
    }

    private val lazyAidlIndex = java.util.concurrent.ConcurrentHashMap<String, Map<String, GuestService>>()

    /** Forgets the index: called at the start of every boot, the tree may have changed since. */
    fun forgetLazyAidl() = lazyAidlIndex.clear()

    private fun buildLazyAidlIndex(root: File): Map<String, GuestService> {
        val dirs = listOf("system/etc/init", "system_ext/etc/init", "system/system_ext/etc/init", "product/etc/init", "system/product/etc/init",
            // the board's lazy AIDL services live in the vendor partition (Android 17 desktop: vpd_executor, futility, i2c...)
            "vendor/etc/init", "system/vendor/etc/init", "odm/etc/init", "system/odm/etc/init").map { File(root, it) } +
            File(root, "apex").listFiles().orEmpty().map { File(it, "etc") }
        val ws = Regex("\\s+")
        val out = HashMap<String, GuestService>()
        for (f in dirs.flatMap { d -> d.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".rc") }.sortedBy { it.name } }) {
            var name = ""; var argv = emptyList<String>()
            for (raw in runCatching { f.readLines() }.getOrDefault(emptyList())) {
                if (!raw.contains("service") && !raw.contains("interface") && !raw.trimStart().startsWith("on")) continue
                val t = raw.trim().split(ws)
                if (t[0] == "service" && t.size >= 3) { name = t[1]; argv = t.drop(2) }
                else if (t[0] == "on") name = ""
                else if (t[0] == "interface" && t.size >= 3 && t[1] == "aidl" && name.isNotEmpty() &&
                    File(root, argv.first().removePrefix("/")).isFile) out.putIfAbsent(t[2], GuestService(name, argv, uid = 0, gid = 0))
            }
        }
        return out
    }

    fun fallback(img: GuestImage, root: File): List<GuestService> =
        plan(Rc(emptyMap(), emptyMap(), emptyList()), img.api, root)
}
