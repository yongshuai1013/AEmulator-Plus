/* AEmulator Plus, 2026-12-07. GPL-3.0.
 * Emulated GPS receiver as a legacy libhardware GPS module ("gps", hardware/gps.h): what GpsLocationProvider loads on Android
 * 2.3 - 7.1 (and what the stock android.hardware.gnss@1.0 wrapper loads on 8 - 11). The framework sees a GPS chip: a real "gps"
 * provider, satellites in view, NMEA, no mock-location flag and no mock setting. Where the receiver is comes from the host
 * (GPS manager) over /dev/aemu_gps, see gnss_core.h. Installed as gps.default.so; same source for arm, arm64, x86, x86_64.
 * ABI written from the AOSP gps.h of 2.3.7, 4.4.4 and 7.1.2 (the part the three share). */
#include "gnss_core.h"

#define EXPORT __attribute__((visibility("default")))

typedef int64_t GpsUtcTime;

#define GPS_STATUS_SESSION_BEGIN 1
#define GPS_STATUS_SESSION_END 2
#define GPS_STATUS_ENGINE_ON 3
#define GPS_STATUS_ENGINE_OFF 4
#define GPS_LOCATION_HAS_LAT_LONG 0x0001
#define GPS_LOCATION_HAS_ALTITUDE 0x0002
#define GPS_LOCATION_HAS_SPEED 0x0004
#define GPS_LOCATION_HAS_BEARING 0x0008
#define GPS_LOCATION_HAS_ACCURACY 0x0010
#define GPS_CAPABILITY_SCHEDULING 0x1
#define GPS_MAX_SVS 32

typedef struct { size_t size; uint16_t flags; double latitude, longitude, altitude; float speed, bearing, accuracy; GpsUtcTime timestamp; } GpsLocation;
typedef struct { size_t size; int status; } GpsStatus;
typedef struct { size_t size; int prn; float snr, elevation, azimuth; } GpsSvInfo;
typedef struct { size_t size; int num_svs; GpsSvInfo sv_list[GPS_MAX_SVS]; uint32_t ephemeris_mask, almanac_mask, used_in_fix_mask; } GpsSvStatus;

typedef struct {
    size_t size;
    void (*location_cb)(GpsLocation *);
    void (*status_cb)(GpsStatus *);
    void (*sv_status_cb)(GpsSvStatus *);
    void (*nmea_cb)(GpsUtcTime, const char *, int);
    void (*set_capabilities_cb)(uint32_t);
    void (*acquire_wakelock_cb)(void);
    void (*release_wakelock_cb)(void);
    unsigned long (*create_thread_cb)(const char *, void (*)(void *), void *);
    /* 4.4 and later append more callbacks: the size field says whether they are there, none is used here */
} GpsCallbacks;

typedef struct {
    size_t size;
    int (*init)(GpsCallbacks *);
    int (*start)(void);
    int (*stop)(void);
    void (*cleanup)(void);
    int (*inject_time)(GpsUtcTime, int64_t, int);
    int (*inject_location)(double, double, float);
    void (*delete_aiding_data)(uint16_t);
    int (*set_position_mode)(uint32_t, uint32_t, uint32_t, uint32_t, uint32_t);
    const void *(*get_extension)(const char *);
} GpsInterface;

/* hw_module_t / hw_device_t: the reserved arrays are pointer sized */
#if __SIZEOF_POINTER__ == 8
typedef uint64_t hw_word;
#else
typedef uint32_t hw_word;
#endif
struct hw_module_t;
struct hw_device_t { uint32_t tag, version; struct hw_module_t *module; hw_word reserved[12]; int (*close)(struct hw_device_t *); };
struct hw_module_methods_t { int (*open)(const struct hw_module_t *, const char *, struct hw_device_t **); };
struct hw_module_t { uint32_t tag; uint16_t module_api_version, hal_api_version; const char *id, *name, *author; struct hw_module_methods_t *methods; void *dso; hw_word reserved[32 - 7]; };
struct gps_device_t { struct hw_device_t common; const GpsInterface *(*get_gps_interface)(struct gps_device_t *); };

#define HW_MODULE_TAG 0x48574D54u    /* 'HWMT' */
#define HW_DEVICE_TAG 0x48574454u    /* 'HWDT' */

/* ---- state --------------------------------------------------------------------------------------------------- */

static struct gn G;
static GpsCallbacks C;            /* the framework's callbacks, copied at init */
static volatile int g_ready;      /* C is valid */
static volatile int g_started;    /* navigating */
static volatile int g_worker;     /* the worker thread exists */
static volatile uint32_t g_interval = 1000;
static volatile uint32_t g_seq;   /* odd while init rewrites C */
static int g_inited;

#define ld(x) __atomic_load_n(&(x), __ATOMIC_SEQ_CST)
#define st(x, v) __atomic_store_n(&(x), (v), __ATOMIC_SEQ_CST)

static void status_cb(const GpsCallbacks *c, int v) {
    if (!c->status_cb) return;
    GpsStatus s;
    memset(&s, 0, sizeof s);
    s.size = sizeof s; s.status = v;
    c->status_cb(&s);
}

static void emit(const GpsCallbacks *c, int64_t wall) {
    struct gn_sat sat[GN_NSAT];
    uint32_t used_mask = 0;
    int nsat = gn_sky(wall, sat, &used_mask);
    int used = 0;
    for (int i = 0; i < nsat; i++) used += sat[i].used;

    if (!G.signal) {
        /* indoors, a tunnel: the receiver searches, nothing is in view, no fix */
        if (c->sv_status_cb) {
            GpsSvStatus sv;
            memset(&sv, 0, sizeof sv);
            sv.size = sizeof sv;
            c->sv_status_cb(&sv);
        }
        gn_status(&G, GN_ST_ACTIVE, "GPS signal off: the receiver sees no satellites and reports no fix");
        return;
    }

    if (c->sv_status_cb) {
        GpsSvStatus sv;
        memset(&sv, 0, sizeof sv);
        sv.size = sizeof sv;
        sv.num_svs = nsat;
        for (int i = 0; i < nsat; i++) {
            sv.sv_list[i].size = sizeof(GpsSvInfo);
            sv.sv_list[i].prn = sat[i].prn;
            sv.sv_list[i].snr = sat[i].snr;
            sv.sv_list[i].elevation = sat[i].elev;
            sv.sv_list[i].azimuth = sat[i].azim;
            sv.ephemeris_mask |= 1u << (sat[i].prn - 1);
            sv.almanac_mask |= 1u << (sat[i].prn - 1);
        }
        sv.used_in_fix_mask = used_mask;
        c->sv_status_cb(&sv);
    }
    if (c->location_cb) {
        GpsLocation l;
        memset(&l, 0, sizeof l);
        l.size = sizeof l;
        l.flags = GPS_LOCATION_HAS_LAT_LONG | GPS_LOCATION_HAS_ACCURACY;
        l.latitude = G.fix.lat; l.longitude = G.fix.lon; l.accuracy = G.fix.acc;
        if (gn_finite(G.fix.alt)) { l.flags |= GPS_LOCATION_HAS_ALTITUDE; l.altitude = G.fix.alt; }
        if (G.fix.speed >= 0) { l.flags |= GPS_LOCATION_HAS_SPEED; l.speed = G.fix.speed; }
        if (G.fix.bearing >= 0) { l.flags |= GPS_LOCATION_HAS_BEARING; l.bearing = G.fix.bearing; }
        l.timestamp = wall;
        c->location_cb(&l);
    }
    if (c->nmea_cb) {
        char s[GN_NMEA_MAX][GN_NMEA_LEN];
        int n = gn_nmea(&G.fix, wall, sat, nsat, s);
        for (int i = 0; i < n; i++) c->nmea_cb(wall, s[i], (int)strlen(s[i]));
    }
    char msg[160];
    gn_describe(&G.fix, nsat, used, msg, sizeof msg);
    gn_status(&G, GN_ST_ACTIVE, msg);
}

/* The one thread: created by the framework (so it may call back into Java), it also reads the host link. */
static void worker(void *arg) {
    (void)arg;
    int64_t next = gn_mono_ms();
    int announced = 0;
    for (;;) {
        int64_t now = gn_mono_ms();
        int wait = (int)(next - now);
        if (wait < 0) wait = 0;
        if (wait > 100) wait = 100;
        gn_pump(&G, wait);
        now = gn_mono_ms();

        /* a snapshot of the callbacks; init may be rewriting them */
        GpsCallbacks c;
        uint32_t seq = ld(g_seq);
        int ready = ld(g_ready);
        if (ready && !(seq & 1)) { memcpy(&c, &C, sizeof c); if (ld(g_seq) != seq) ready = 0; } else ready = 0;
        int want = ld(g_started) && ready;
        if (want && !announced) { status_cb(&c, GPS_STATUS_ENGINE_ON); status_cb(&c, GPS_STATUS_SESSION_BEGIN); announced = 1; next = now; }
        if (!want && announced) { if (ready) { status_cb(&c, GPS_STATUS_SESSION_END); status_cb(&c, GPS_STATUS_ENGINE_OFF); } announced = 0; }

        if (now < next) continue;
        uint32_t iv = ld(g_interval);
        if (iv < 200) iv = 200;
        if (iv > 10000) iv = 10000;
        next = now + (int64_t)iv;
        if (!ready) continue;
        if (!want) { gn_status(&G, GN_ST_WAITING, "receiver idle: no app has asked the guest for GPS yet"); continue; }
        if (!G.have_fix) { gn_status(&G, GN_ST_ACTIVE, "waiting for a position from the host"); continue; }
        emit(&c, gn_wall_ms());
    }
}

/* ---- GpsInterface -------------------------------------------------------------------------------------------- */

static int gps_init(GpsCallbacks *cb) {
    if (!cb) return -1;
    st(g_ready, 0);
    st(g_seq, ld(g_seq) + 1);
    memset(&C, 0, sizeof C);
    size_t have = cb->size < sizeof C ? cb->size : sizeof C;
    if (have < 5 * sizeof(void *)) have = 5 * sizeof(void *);   /* the five that exist on every release */
    memcpy(&C, cb, have);
    st(g_seq, ld(g_seq) + 1);
    if (!g_inited) { gn_init(&G, GN_SOCKET); g_inited = 1; }
    st(g_ready, 1);
    if (!ld(g_worker)) {
        if (!C.create_thread_cb) { GN_LOG("the framework gave no create_thread callback"); st(g_ready, 0); return -1; }
        st(g_worker, 1);
        C.create_thread_cb("aemu-gps", worker, 0);
    }
    if (C.set_capabilities_cb) C.set_capabilities_cb(GPS_CAPABILITY_SCHEDULING);
    GN_LOG("GPS HAL initialised (api %d)", G.api);
    return 0;
}

static int gps_start(void) { st(g_started, 1); return 0; }
static int gps_stop(void) { st(g_started, 0); return 0; }
static void gps_cleanup(void) { st(g_started, 0); st(g_ready, 0); }

static int gps_inject_time(GpsUtcTime t, int64_t ref, int unc) { (void)t; (void)ref; (void)unc; return 0; }
static int gps_inject_location(double lat, double lon, float acc) { (void)lat; (void)lon; (void)acc; return 0; }
static void gps_delete_aiding_data(uint16_t flags) { (void)flags; }
static int gps_set_position_mode(uint32_t mode, uint32_t recurrence, uint32_t min_interval, uint32_t acc, uint32_t ttff) {
    (void)mode; (void)recurrence; (void)acc; (void)ttff;
    st(g_interval, min_interval ? min_interval : 1000);
    return 0;
}
static const void *gps_get_extension(const char *name) { (void)name; return 0; }

static const GpsInterface IFACE = {
    sizeof(GpsInterface), gps_init, gps_start, gps_stop, gps_cleanup, gps_inject_time, gps_inject_location,
    gps_delete_aiding_data, gps_set_position_mode, gps_get_extension,
};

/* ---- the module ---------------------------------------------------------------------------------------------- */

static const GpsInterface *dev_interface(struct gps_device_t *d) { (void)d; return &IFACE; }
static int dev_close(struct hw_device_t *d) { (void)d; return 0; }

static struct gps_device_t DEVICE;
static struct hw_module_methods_t METHODS;

static int module_open(const struct hw_module_t *m, const char *name, struct hw_device_t **out) {
    (void)name;
    if (!out) return -22;
    memset(&DEVICE, 0, sizeof DEVICE);
    DEVICE.common.tag = HW_DEVICE_TAG;
    DEVICE.common.version = 0;
    DEVICE.common.module = (struct hw_module_t *)m;
    DEVICE.common.close = dev_close;
    DEVICE.get_gps_interface = dev_interface;
    *out = &DEVICE.common;
    return 0;
}

static struct hw_module_methods_t METHODS = { module_open };

EXPORT struct hw_module_t HMI = {
    HW_MODULE_TAG, 1, 0, "gps", "AEmulator Plus emulated GPS", "AEmulator Plus", &METHODS, 0, { 0 },
};
