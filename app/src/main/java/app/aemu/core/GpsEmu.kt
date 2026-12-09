/* Added for AEmulator Plus (2026-12-06): emulated GPS. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt

/**
 * Emulated GPS: the guest gets a GPS receiver, like the emulated modem gets a cellular one. Where it is comes from the GPS manager
 * in the VM menu ([GpsBridge]) and can be changed while the VM runs. The receiver is native code on the guest's own hardware
 * interface (native/gnsshal), so the guest's location service loads it as it would a chip's driver: a real "gps" provider, a
 * satellite list, NMEA, locations that are not flagged as mock, no mock-location setting. Which interface depends on the release:
 *  - [Path.STUB] Android 1.0 - 2.2: no receiver, a guest process feeds the "gps" test provider (see [STUB_MIN_API])
 *  - [Path.LEGACY] Android 2.3 - 7.1 (3.x included): the libhardware GPS module gps.default.so, loaded by GpsLocationProvider (also what the
 *    stock gnss@1.0 wrapper loads on 8 - 9, and the fallback where a service cannot run)
 *  - [Path.HIDL] Android 8 - 13: the HIDL service android.hardware.gnss@2.1::IGnss (also answers @2.0, @1.1 and @1.0 clients)
 *  - [Path.AIDL] Android 14 and later: the AIDL service android.hardware.gnss.IGnss (version 2)
 * Not offered: recovery and native-UI VMs. A "network" (Wi-Fi / cell) location provider is not part of a GPS receiver and is not
 * emulated (docs/emulated-gps.md).
 */
object GpsEmu {
    const val MIN_API = 9
    const val MAX_API = 37

    /**
     * Added for AEmulator Plus, 2026-12-08: Android 1.0 - 2.2 (API 1 - 8) on the universal engine. Those releases have no libhardware GPS
     * module: GpsLocationProvider gets its chip from gps_get_interface() of the firmware's own libhardware_legacy.so (five interface
     * generations from 1.0 to 2.2, and nothing of ours can stand in for a function inside that library), so the position goes in
     * the other way: the guest process app.aemu.stub.GpsStub (in aemu-wifi.jar) is a client of the same host bridge and hands each fix to
     * LocationManagerService as the "gps" test provider (API 1). Those releases cannot tell a test provider from a receiver
     * (isFromMockProvider() is API 18); what is missing is the satellite list (GpsStatus) and NMEA. Android 3.x (API 11 - 13) is served
     * by the libhardware module like 2.3 (its GpsLocationProvider loads hw_get_module("gps")).
     */
    const val STUB_MIN_API = 1
    const val STUB_MAX_API = 8
    const val STUB_CLASS = "app.aemu.stub.GpsStub"

    /** the releases served by the test provider process instead of a native receiver */
    fun stubApplies(engine: Engine, api: Int) = engine == Engine.KK && api in STUB_MIN_API..STUB_MAX_API
    const val FEATURE_FILE = "system/etc/permissions/aemu-gps.xml"

    /** the first release served by a GNSS HAL service (the HIDL one), and the first served by the AIDL one */
    const val SERVICE_MIN_API = 26
    const val AIDL_MIN_API = 34
    /** up to this release the legacy module is installed even where a service is (the stock gnss@1.0 wrapper of 8 - 9 loads it) */
    const val LEGACY_ALSO_MAX_API = 28

    const val HAL_NAME = "gps.default.so"
    /** engine assets of the legacy module, per guest architecture (native/gnsshal/build-hal-zig.sh) */
    const val HAL_ARM32 = "engines/common/gps.aemu_host.so"
    const val HAL_ARM64 = "engines/common/gps.aemu_host64.so"
    const val HAL_X86 = "engines/common-x86/gps.aemu_host.so"
    const val HAL_X86_64 = "engines/common-x86_64/gps.aemu_host.so"
    /** the GNSS services (native/gnsshal/build-hidl-zig.sh, build-aidl-zig.sh), in the files' guest path with # for / */
    const val HIDL_BIN = "android.hardware.gnss@2.1-service.aemu"
    const val AIDL_BIN = "android.hardware.gnss-service.aemu"
    const val SERVICE_DIR = "engines/gnss-hal"
    const val SERVICE_DIR_X86_64 = "engines/gnss-hal-x86_64"

    enum class Path { STUB, LEGACY, HIDL, AIDL }

    /** Which hardware interface carries the receiver; [serviceable] = the tree can run a GNSS service (treble, 64-bit side, a vendor partition). */
    fun path(api: Int, serviceable: Boolean): Path = when {
        api <= STUB_MAX_API -> Path.STUB
        !serviceable || api < SERVICE_MIN_API -> Path.LEGACY
        api >= AIDL_MIN_API -> Path.AIDL
        else -> Path.HIDL
    }

    /** Declares the hardware, or apps that ask hasSystemFeature(FEATURE_LOCATION_GPS) say the phone has no GPS. */
    const val FEATURE_XML = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<permissions>\n" +
        "    <feature name=\"android.hardware.location\" />\n" +
        "    <feature name=\"android.hardware.location.gps\" />\n</permissions>\n"

    fun supported(engine: Engine, api: Int, recovery: Boolean, nativeUi: Boolean) =
        ((engine == Engine.KK || engine == Engine.N64) && api in MIN_API..MAX_API || stubApplies(engine, api)) && !recovery && !nativeUi

    /** Whether the settings screen offers the switch for [img] (asks the engine the VM will really run on, like [NfcEmu.offered]). */
    fun offered(img: GuestImage, binder64: Boolean = false) =
        supported(img.effective(binder64).engine, img.api, recovery = false, nativeUi = false)

    /** Up to Android 11 the secure settings live in settings.db, which the host can write before the guest starts; later ones are XML the guest owns. */
    fun settingsInDb(api: Int) = api <= 30

    /** What a movement of the given kind moves at, in metres per second. */
    enum class Pace(val id: String, val mps: Float) {
        WALK("walk", 1.4f), RUN("run", 3.0f), BIKE("bike", 5.5f), CITY("city", 13.9f), HIGHWAY("highway", 27.8f), TRAIN("train", 55.0f);
        val kmh get() = mps * 3.6f
    }
}

/** One position the guest is told it is at. */
data class GpsFix(
    val lat: Double,
    val lon: Double,
    /** metres above sea level; NaN = not reported */
    val alt: Double = Double.NaN,
    /** horizontal accuracy in metres */
    val accuracy: Float = DEFAULT_ACCURACY,
    /** metres per second; negative = not reported */
    val speed: Float = -1f,
    /** degrees clockwise from north; negative = not reported */
    val bearing: Float = -1f,
) {
    val valid: Boolean
        get() = lat.isFinite() && lon.isFinite() && abs(lat) <= 90.0 && abs(lon) <= 180.0 && accuracy.isFinite() && accuracy >= 0f

    /** The stored form, "lat,lon,alt,accuracy" (alt left empty when unknown). Speed and bearing belong to a movement, not to a place. */
    fun encode(): String = String.format(Locale.US, "%.7f,%.7f,%s,%.1f", lat, lon, if (alt.isNaN()) "" else String.format(Locale.US, "%.1f", alt), accuracy)

    companion object {
        const val DEFAULT_ACCURACY = 10f
        /** The Googleplex, the position the Android SDK emulator starts at. */
        val DEFAULT = GpsFix(37.4220, -122.0841, 5.0, DEFAULT_ACCURACY)

        fun decode(text: String?): GpsFix? {
            val p = text?.split(',') ?: return null
            if (p.size < 2) return null
            val lat = p[0].trim().toDoubleOrNull() ?: return null
            val lon = p[1].trim().toDoubleOrNull() ?: return null
            val alt = p.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }?.toDoubleOrNull() ?: Double.NaN
            val acc = p.getOrNull(3)?.trim()?.toFloatOrNull() ?: DEFAULT_ACCURACY
            return GpsFix(lat, lon, alt, acc).takeIf { it.valid }
        }
    }
}

/** A named place for the quick-jump list. */
class GpsPlace(val name: String, val lat: Double, val lon: Double)

object GpsPlaces {
    val ALL: List<GpsPlace> = listOf(
        GpsPlace("Googleplex, Mountain View", 37.4220, -122.0841), GpsPlace("San Francisco", 37.7749, -122.4194),
        GpsPlace("Los Angeles", 34.0522, -118.2437), GpsPlace("New York", 40.7128, -74.0060), GpsPlace("Chicago", 41.8781, -87.6298),
        GpsPlace("Toronto", 43.6532, -79.3832), GpsPlace("Vancouver", 49.2827, -123.1207), GpsPlace("Honolulu", 21.3069, -157.8583),
        GpsPlace("Mexico City", 19.4326, -99.1332), GpsPlace("São Paulo", -23.5505, -46.6333), GpsPlace("Buenos Aires", -34.6037, -58.3816),
        GpsPlace("Reykjavik", 64.1466, -21.9426), GpsPlace("London", 51.5074, -0.1278), GpsPlace("Paris", 48.8566, 2.3522),
        GpsPlace("Amsterdam", 52.3676, 4.9041), GpsPlace("Berlin", 52.5200, 13.4050), GpsPlace("Madrid", 40.4168, -3.7038),
        GpsPlace("Rome", 41.9028, 12.4964), GpsPlace("Istanbul", 41.0082, 28.9784), GpsPlace("Kyiv", 50.4501, 30.5234),
        GpsPlace("Moscow", 55.7558, 37.6173), GpsPlace("Cairo", 30.0444, 31.2357), GpsPlace("Lagos", 6.5244, 3.3792),
        GpsPlace("Nairobi", -1.2921, 36.8219), GpsPlace("Johannesburg", -26.2041, 28.0473), GpsPlace("Dubai", 25.2048, 55.2708),
        GpsPlace("Delhi", 28.6139, 77.2090), GpsPlace("Mumbai", 19.0760, 72.8777), GpsPlace("Bangkok", 13.7563, 100.5018),
        GpsPlace("Singapore", 1.3521, 103.8198), GpsPlace("Jakarta", -6.2088, 106.8456), GpsPlace("Hong Kong", 22.3193, 114.1694),
        GpsPlace("Shanghai", 31.2304, 121.4737), GpsPlace("Beijing", 39.9042, 116.4074), GpsPlace("Seoul", 37.5665, 126.9780),
        GpsPlace("Tokyo", 35.6762, 139.6503), GpsPlace("Sydney", -33.8688, 151.2093), GpsPlace("Auckland", -36.8485, 174.7633),
        GpsPlace("Mount Everest", 27.9881, 86.9250), GpsPlace("Null Island (0°, 0°)", 0.0, 0.0),
    )
}

/** Coordinate parsing and formatting, great-circle movement and the Web Mercator maths of the map picker. */
object GpsGeo {
    const val EARTH_RADIUS_M = 6_371_008.8
    /** The Web Mercator square ends here; the map cannot show the poles. */
    const val MAX_MERCATOR_LAT = 85.05112878

    fun normalizeLon(lon: Double): Double {
        if (!lon.isFinite()) return 0.0
        var l = (lon + 180.0) % 360.0
        if (l < 0) l += 360.0
        return if (l == 0.0 && lon > 0) 180.0 else l - 180.0
    }

    fun clampLat(lat: Double) = lat.coerceIn(-90.0, 90.0)

    fun format(lat: Double, lon: Double): String = String.format(Locale.US, "%.6f, %.6f", lat, lon)

    /** 37°25'19.20"N 122°05'02.76"W */
    fun dms(lat: Double, lon: Double): String = "${dmsPart(lat, 'N', 'S')} ${dmsPart(lon, 'E', 'W')}"

    private fun dmsPart(v: Double, pos: Char, neg: Char): String {
        val a = abs(v)
        var d = floor(a).toInt()
        var m = floor((a - d) * 60).toInt()
        var s = ((a - d) * 60 - m) * 60
        if (s >= 59.995) { s = 0.0; m++ }
        if (m >= 60) { m = 0; d++ }
        return String.format(Locale.US, "%d°%02d'%05.2f\"%c", d, m, s, if (v < 0) neg else pos)
    }

    // ---- parsing ---------------------------------------------------------------------------------------------

    private const val N = "-?\\d+(?:\\.\\d+)?"
    private val URL_PATTERNS = listOf(
        Regex("geo:($N),($N)"),                                 // geo: URI
        Regex("@($N),($N)"),                                    // Google Maps  .../@37.42,-122.08,15z
        Regex("!3d($N)!4d($N)"),                                // Google Maps place data
        Regex("[?&](?:q|ll|query|center|sll|destination|daddr)=($N)\\s*,\\s*($N)"),
        Regex("#map=\\d+/($N)/($N)"),                           // openstreetmap.org/#map=15/37.42/-122.08
        Regex("mlat=($N)&(?:amp;)?mlon=($N)"),                  // openstreetmap.org/?mlat=..&mlon=..
    )
    private val DECIMAL_PAIR = Regex("^\\(?\\s*([-+]?\\d+(?:\\.\\d+)?)\\s*°?\\s*[,;\\s]\\s*([-+]?\\d+(?:\\.\\d+)?)\\s*°?\\s*\\)?$")
    private val HEMI_AFTER = Regex("^(.*?[NSns])\\s*[,;]?\\s*(.*[EWew].*)$")
    private val HEMI_BEFORE = Regex("^([NSns][^NSEWnsew]*?)\\s*[,;]?\\s+([EWew].*)$")
    private val COMPONENT_CHARS = Regex("^[\\d\\s.+\\-−°'′\"″NSEWnsew]+$")
    private val NUMBER = Regex("\\d+(?:\\.\\d+)?")

    /**
     * Reads a latitude/longitude pair from what a person pastes: "37.4220, -122.0841", "37.4220 -122.0841", "37°25'19.2\"N
     * 122°05'02.8\"W", "N 37 25.32 W 122 5.05", a geo: URI, or a Google Maps / OpenStreetMap link. Null when there is no
     * pair, or when it is out of range (latitude beyond ±90, longitude beyond ±180).
     */
    fun parse(text: String): Pair<Double, Double>? {
        val s = text.trim()
        if (s.isEmpty()) return null
        val decoded = runCatching { java.net.URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
        if (decoded.contains("://") || decoded.startsWith("geo:") || decoded.contains('@') || decoded.contains("!3d") || decoded.contains("#map=")) {
            for (re in URL_PATTERNS) {
                val m = re.find(decoded) ?: continue
                val lat = m.groupValues[1].toDoubleOrNull() ?: continue
                val lon = m.groupValues[2].toDoubleOrNull() ?: continue
                return checked(lat, lon)
            }
            if (decoded.contains("://")) return null
        }
        DECIMAL_PAIR.find(s)?.let { m ->
            return checked(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())
        }
        val leading = s[0].uppercaseChar().let { it == 'N' || it == 'S' }     // "N 37 25.3 W 122 5.0" vs "37 25.3 N 122 5.0 W"
        val parts = (if (leading) HEMI_BEFORE.find(s) ?: HEMI_AFTER.find(s) else HEMI_AFTER.find(s) ?: HEMI_BEFORE.find(s))?.let { it.groupValues[1] to it.groupValues[2] } ?: return null
        val lat = component(parts.first, 'N', 'S') ?: return null
        val lon = component(parts.second, 'E', 'W') ?: return null
        return checked(lat, lon)
    }

    private fun checked(lat: Double, lon: Double): Pair<Double, Double>? =
        if (lat.isFinite() && lon.isFinite() && abs(lat) <= 90.0 && abs(lon) <= 180.0) lat to lon else null

    /** One coordinate: degrees, optionally minutes and seconds, with a sign or a hemisphere letter. */
    private fun component(token: String, pos: Char, neg: Char): Double? {
        val t = token.trim()
        if (!COMPONENT_CHARS.matches(t)) return null
        val letters = t.filter { it.isLetter() }.uppercase()
        if (letters.length > 1 || letters.any { it != pos && it != neg }) return null
        val nums = NUMBER.findAll(t).map { it.value.toDouble() }.toList()
        if (nums.isEmpty() || nums.size > 3) return null
        if (nums.size > 1 && nums[1] >= 60.0) return null
        if (nums.size > 2 && nums[2] >= 60.0) return null
        val v = nums[0] + (nums.getOrNull(1) ?: 0.0) / 60.0 + (nums.getOrNull(2) ?: 0.0) / 3600.0
        val negative = t.startsWith("-") || t.startsWith("−") || letters == neg.toString()
        return if (negative) -v else v
    }

    // ---- movement --------------------------------------------------------------------------------------------

    /** The point [meters] from (lat, lon) along the great circle that leaves at [bearingDeg]. */
    fun destination(lat: Double, lon: Double, bearingDeg: Double, meters: Double): Pair<Double, Double> {
        val d = meters / EARTH_RADIUS_M
        val b = Math.toRadians(bearingDeg)
        val p1 = Math.toRadians(lat)
        val l1 = Math.toRadians(lon)
        val p2 = asin((sin(p1) * cos(d) + cos(p1) * sin(d) * cos(b)).coerceIn(-1.0, 1.0))
        val l2 = l1 + atan2(sin(b) * sin(d) * cos(p1), cos(d) - sin(p1) * sin(p2))
        return Math.toDegrees(p2) to normalizeLon(Math.toDegrees(l2))
    }

    /** Great-circle distance in metres. */
    fun distance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = p2 - p1
        val dl = Math.toRadians(lon2 - lon1)
        val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
        return 2 * EARTH_RADIUS_M * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    /** Initial bearing from point 1 to point 2, 0..360 degrees clockwise from north. */
    fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dl = Math.toRadians(lon2 - lon1)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    // ---- Web Mercator (the map picker) -------------------------------------------------------------------------

    /** 0..1 across the world, west to east */
    fun mercX(lon: Double) = (lon + 180.0) / 360.0

    /** 0..1 down the world, north to south */
    fun mercY(lat: Double): Double {
        val s = sin(Math.toRadians(lat.coerceIn(-MAX_MERCATOR_LAT, MAX_MERCATOR_LAT)))
        return 0.5 - ln((1 + s) / (1 - s)) / (4 * PI)
    }

    fun lonOfX(x: Double) = x * 360.0 - 180.0

    fun latOfY(y: Double) = Math.toDegrees(atan(sinh((0.5 - y) * 2 * PI)))
}
