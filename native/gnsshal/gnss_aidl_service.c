/* AEmulator Plus, 2026-12-07. GPL-3.0.
 * Emulated GNSS receiver as the AIDL HAL android.hardware.gnss.IGnss (version 2, Android 14 and newer): what the framework's
 * GnssLocationProvider talks to. It registers IGnss/default (declared by the VINTF fragment TreeFixer writes), accepts the
 * framework's IGnssCallback and reports capabilities, system info, status, satellites, NMEA and locations once navigation is
 * started, so the guest has a real "gps" provider: no mock flag, no mock setting. Where the receiver is comes from the host (GPS
 * manager) over /dev/aemu_gps, see gnss_core.h.
 * Like the AIDL radio HAL it talks to binder only through libbinder_ndk's C API, in one thread: the process polls the binder fd
 * and the host link together (ABinderProcess_setupPolling), so there is no locking. Interface text: AOSP hardware/interfaces
 * gnss/aidl, frozen version 2 (Apache-2.0). The extension getters are all answered "unsupported" (never with a null binder, which the framework dereferences): there is
 * no measurement, batching, geofence, AGNSS or configuration back end behind this receiver.
 * Wire format (Parcel, NDK compatible): reply = status header + result; a parcelable argument = [int32 1][int32 size incl. itself]
 * [fields]; an array = int32 length, then the elements framed like a parcelable; String = UTF-16 (writeString). */
#ifdef AEMU_HOST_TEST
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <poll.h>
#include <fcntl.h>
#include <time.h>
#include <sys/socket.h>
#include <sys/un.h>
#define GNSS_NO_DECLS
#define GNSS_QUIET
#define LOG(prio, ...) ((void)0)
#else
extern int usleep(unsigned);
__attribute__((noreturn)) extern void _exit(int);
__attribute__((noreturn)) extern void __libc_init(void *raw_args, void (*onexit)(void), int (*slingshot)(int, char **, char **), const void *structors);
#define LOG(prio, ...) __android_log_print(prio, "aemu-gnss", __VA_ARGS__)
struct pollfd { int fd; short events, revents; };
#endif
#include "gnss_core.h"
#define L_INFO 4
#define L_WARN 5
#define L_ERR 6

typedef int32_t i32;
typedef int64_t i64;
typedef uint32_t u32;
typedef uintptr_t uptr;

/* ---- libbinder_ndk (C API, opaque types) -------------------------------------------------------------------------- */
typedef struct AIBinder AIBinder;
typedef struct AIBinder_Class AIBinder_Class;
typedef struct AIBinder_DeathRecipient AIBinder_DeathRecipient;
typedef struct AParcel AParcel;
typedef struct AStatus AStatus;
extern AIBinder_Class *AIBinder_Class_define(const char *, void *(*)(void *), void (*)(void *), i32 (*)(AIBinder *, u32, const AParcel *, AParcel *));
extern AIBinder *AIBinder_new(const AIBinder_Class *, void *);
extern void AIBinder_markVintfStability(AIBinder *);
extern _Bool AIBinder_associateClass(AIBinder *, const AIBinder_Class *);
extern i32 AIBinder_prepareTransaction(AIBinder *, AParcel **);
extern i32 AIBinder_transact(AIBinder *, u32, AParcel **, AParcel **, u32);
extern void AIBinder_decStrong(AIBinder *);
extern AIBinder_DeathRecipient *AIBinder_DeathRecipient_new(void (*)(void *));
extern i32 AIBinder_linkToDeath(AIBinder *, AIBinder_DeathRecipient *, void *);
extern i32 AServiceManager_addService(AIBinder *, const char *);
extern i32 ABinderProcess_setupPolling(int *);
extern i32 ABinderProcess_handlePolledCommands(void);
extern void AParcel_delete(AParcel *);
extern i32 AParcel_setDataPosition(const AParcel *, i32);
extern i32 AParcel_getDataPosition(const AParcel *);
extern i32 AParcel_writeInt32(AParcel *, i32);
extern i32 AParcel_writeInt64(AParcel *, i64);
extern i32 AParcel_writeFloat(AParcel *, float);
extern i32 AParcel_writeDouble(AParcel *, double);
extern i32 AParcel_writeString(AParcel *, const char *, i32);
extern i32 AParcel_writeStrongBinder(AParcel *, AIBinder *);
extern i32 AParcel_writeStatusHeader(AParcel *, const AStatus *);
extern i32 AParcel_readInt32(const AParcel *, i32 *);
extern i32 AParcel_readStrongBinder(const AParcel *, AIBinder **);
extern AStatus *AStatus_newOk(void);
extern AStatus *AStatus_fromExceptionCode(i32);
extern void AStatus_delete(AStatus *);
#define STATUS_UNKNOWN_TRANSACTION (-74)
#define EX_UNSUPPORTED_OPERATION (-7)

#define IGNSS_DESC "android.hardware.gnss.IGnss"
#define ICB_DESC "android.hardware.gnss.IGnssCallback"
#define SERVICE_NAME IGNSS_DESC "/default"
#define IFACE_VERSION 2
#define IFACE_HASH "fc957f1d3d261d065ff5e5415f2d21caa79c310f"

/* IGnss transaction codes: FIRST_CALL_TRANSACTION + position in IGnss.aidl (version 2) */
enum {
    RQ_setCallback = 1, RQ_close, RQ_getExtensionPsds, RQ_getExtensionGnssConfiguration, RQ_getExtensionGnssMeasurement,
    RQ_getExtensionGnssPowerIndication, RQ_getExtensionGnssBatching, RQ_getExtensionGnssGeofence, RQ_getExtensionGnssNavigationMessage,
    RQ_getExtensionAGnss, RQ_getExtensionAGnssRil, RQ_getExtensionGnssDebug, RQ_getExtensionGnssVisibilityControl, RQ_start, RQ_stop,
    RQ_injectTime, RQ_injectLocation, RQ_injectBestLocation, RQ_deleteAidingData, RQ_setPositionMode, RQ_getExtensionGnssAntennaInfo,
    RQ_getExtensionMeasurementCorrections, RQ_startSvStatus, RQ_stopSvStatus, RQ_startNmea, RQ_stopNmea, RQ_LAST = RQ_stopNmea
};
/* IGnssCallback transaction codes */
enum { CB_setCapabilities = 1, CB_status, CB_svStatus, CB_location, CB_nmea, CB_acquireWakelock, CB_releaseWakelock, CB_systemInfo, CB_requestTime, CB_requestLocation };

#define CAPABILITY_SCHEDULING 1
#define STATUS_SESSION_BEGIN 1
#define STATUS_SESSION_END 2
#define STATUS_ENGINE_ON 3
#define STATUS_ENGINE_OFF 4

/* ---- state -------------------------------------------------------------------------------------------------------- */
static struct gn G;
static AIBinder_Class *g_svc_class, *g_cb_class;
static AIBinder *g_svc, *g_cb;
static AIBinder_DeathRecipient *g_dr;
static int g_started, g_announced, g_sv_on = 1, g_nmea_on = 1;
static u32 g_interval = 1000;
static int64_t g_next;

/* ---- parcel writing ----------------------------------------------------------------------------------------------- */
static void w_i32(AParcel *p, i32 v) { AParcel_writeInt32(p, v); }
static void w_i64(AParcel *p, i64 v) { AParcel_writeInt64(p, v); }
static void w_f32(AParcel *p, float v) { AParcel_writeFloat(p, v); }
static void w_f64(AParcel *p, double v) { AParcel_writeDouble(p, v); }
static void w_str(AParcel *p, const char *s) { AParcel_writeString(p, s, s ? (i32)strlen(s) : -1); }
static i32 pc_begin(AParcel *p) { i32 pos = AParcel_getDataPosition(p); w_i32(p, 0); return pos; }
static void pc_end(AParcel *p, i32 pos) {
    i32 end = AParcel_getDataPosition(p);
    AParcel_setDataPosition(p, pos);
    w_i32(p, end - pos);
    AParcel_setDataPosition(p, end);
}
static i32 obj_begin(AParcel *p) { w_i32(p, 1); return pc_begin(p); }

/* ---- callbacks to the framework ----------------------------------------------------------------------------------- */
static void cb_drop(void) { if (g_cb) { AIBinder_decStrong(g_cb); g_cb = NULL; } g_announced = 0; }
static void on_died(void *cookie) { (void)cookie; LOG(L_INFO, "the framework's callback died"); cb_drop(); }

static AParcel *cb_begin(void) {
    AParcel *p = NULL;
    if (!g_cb || AIBinder_prepareTransaction(g_cb, &p) != 0) return NULL;
    return p;
}
/* every IGnssCallback method is synchronous: wait for the reply, a dead peer ends the session */
static void cb_send(u32 code, AParcel *p) {
    AParcel *out = NULL;
    i32 r = AIBinder_transact(g_cb, code, &p, &out, 0);
    if (out) AParcel_delete(out);
    if (r == -32 /* DEAD_OBJECT */) cb_drop();
}
static void cb_caps(i32 caps) { AParcel *p = cb_begin(); if (!p) return; w_i32(p, caps); cb_send(CB_setCapabilities, p); }
static void cb_status(i32 s) { AParcel *p = cb_begin(); if (!p) return; w_i32(p, s); cb_send(CB_status, p); }
static void cb_system_info(void) {
    AParcel *p = cb_begin();
    if (!p) return;
    i32 o = obj_begin(p);
    w_i32(p, 2024);
    w_str(p, "AEmulator Plus emulated GNSS");
    pc_end(p, o);
    cb_send(CB_systemInfo, p);
}
static void cb_nmea_line(i64 ts, const char *s) { AParcel *p = cb_begin(); if (!p) return; w_i64(p, ts); w_str(p, s); cb_send(CB_nmea, p); }

static void cb_sv(const struct gn_sat *sat, int n) {
    AParcel *p = cb_begin();
    if (!p) return;
    w_i32(p, n);
    for (int i = 0; i < n; i++) {
        i32 o = obj_begin(p);
        w_i32(p, sat[i].prn);
        w_i32(p, 1);                                   /* GnssConstellationType.GPS */
        w_f32(p, sat[i].snr);
        w_f32(p, sat[i].snr - 2.0f);                   /* baseband C/N0 */
        w_f32(p, sat[i].elev);
        w_f32(p, sat[i].azim);
        w_i64(p, 1575420000LL);                        /* L1 */
        w_i32(p, 1 | 2 | (sat[i].used ? 4 : 0) | 8);   /* ephemeris, almanac, used in fix, has carrier frequency */
        pc_end(p, o);
    }
    cb_send(CB_svStatus, p);
}

static void cb_location(int64_t wall_ms) {
    AParcel *p = cb_begin();
    if (!p) return;
    const struct gn_fix *f = &G.fix;
    i32 flags = 1 | 16;                                 /* HAS_LAT_LONG | HAS_HORIZONTAL_ACCURACY */
    if (gn_finite(f->alt)) flags |= 2;
    if (f->speed >= 0) flags |= 4;
    if (f->bearing >= 0) flags |= 8;
    i32 o = obj_begin(p);
    w_i32(p, flags);
    w_f64(p, f->lat); w_f64(p, f->lon);
    w_f64(p, gn_finite(f->alt) ? f->alt : 0.0);
    w_f64(p, f->speed >= 0 ? (double)f->speed : 0.0);
    w_f64(p, f->bearing >= 0 ? (double)f->bearing : 0.0);
    w_f64(p, (double)f->acc);
    w_f64(p, 0.0); w_f64(p, 0.0); w_f64(p, 0.0);       /* vertical, speed, bearing accuracy: not reported */
    w_i64(p, wall_ms);
    i32 e = obj_begin(p);                               /* ElapsedRealtime */
    w_i32(p, 1);                                        /* HAS_TIMESTAMP_NS */
    w_i64(p, gn_boot_ns());
    w_f64(p, 0.0);
    pc_end(p, e);
    pc_end(p, o);
    cb_send(CB_location, p);
}

/* ---- one second of receiver --------------------------------------------------------------------------------------- */
static void emit(int64_t wall) {
    struct gn_sat sat[GN_NSAT];
    uint32_t used_mask = 0;
    int nsat = gn_sky(wall, sat, &used_mask), used = 0;
    for (int i = 0; i < nsat; i++) used += sat[i].used;
    if (!G.signal) {
        if (g_sv_on) cb_sv(sat, 0);
        gn_status(&G, GN_ST_ACTIVE, "GPS signal off: the receiver sees no satellites and reports no fix");
        return;
    }
    if (g_sv_on) cb_sv(sat, nsat);
    cb_location(wall);
    if (g_nmea_on) {
        char s[GN_NMEA_MAX][GN_NMEA_LEN];
        int n = gn_nmea(&G.fix, wall, sat, nsat, s);
        for (int i = 0; i < n && g_cb; i++) cb_nmea_line(wall, s[i]);
    }
    char msg[160];
    gn_describe(&G.fix, nsat, used, msg, sizeof msg);
    gn_status(&G, GN_ST_ACTIVE, msg);
}

static void tick(int64_t now) {
    int want = g_started && g_cb;
    if (want && !g_announced) { cb_status(STATUS_ENGINE_ON); cb_status(STATUS_SESSION_BEGIN); g_announced = 1; g_next = now; }
    if (!want && g_announced) { if (g_cb) { cb_status(STATUS_SESSION_END); cb_status(STATUS_ENGINE_OFF); } g_announced = 0; }
    if (now < g_next) return;
    u32 iv = g_interval < 200 ? 200 : g_interval > 10000 ? 10000 : g_interval;
    g_next = now + (int64_t)iv;
    if (!g_cb) { gn_status(&G, GN_ST_WAITING, "receiver idle: the framework has not connected yet"); return; }
    if (!want) { gn_status(&G, GN_ST_WAITING, "receiver idle: no app has asked the guest for GPS yet"); return; }
    if (!G.have_fix) { gn_status(&G, GN_ST_ACTIVE, "waiting for a position from the host"); return; }
    emit(gn_wall_ms());
}

/* ---- binder entry points ------------------------------------------------------------------------------------------ */
static void reply_ok(AParcel *out) { AStatus *st = AStatus_newOk(); AParcel_writeStatusHeader(out, st); AStatus_delete(st); }
static void reply_unsupported(AParcel *out) { AStatus *st = AStatus_fromExceptionCode(EX_UNSUPPORTED_OPERATION); AParcel_writeStatusHeader(out, st); AStatus_delete(st); }

static void set_callback(const AParcel *in, AParcel *out) {
    AIBinder *cb = NULL;
    AParcel_readStrongBinder(in, &cb);
    if (!cb) { AStatus *st = AStatus_fromExceptionCode(-3 /* EX_ILLEGAL_ARGUMENT */); AParcel_writeStatusHeader(out, st); AStatus_delete(st); return; }
    if (!AIBinder_associateClass(cb, g_cb_class)) LOG(L_WARN, "callback descriptor mismatch");
    cb_drop();
    g_cb = cb;
    AIBinder_linkToDeath(cb, g_dr, 0);
    reply_ok(out);
    /* what a receiver tells the framework when it is connected */
    cb_caps(CAPABILITY_SCHEDULING);
    cb_system_info();
    LOG(L_INFO, "framework connected");
}

static i32 on_transact(AIBinder *b, u32 code, const AParcel *in, AParcel *out) {
    (void)b;
    if (code == 0x00ffffffu) { reply_ok(out); w_i32(out, IFACE_VERSION); return 0; }                       /* getInterfaceVersion */
    if (code == 0x00fffffeu) { reply_ok(out); w_str(out, IFACE_HASH); return 0; }                          /* getInterfaceHash */
    if (code < 1 || code > RQ_LAST) return STATUS_UNKNOWN_TRANSACTION;
    switch (code) {
    case RQ_setCallback: set_callback(in, out); return 0;
    case RQ_close: cb_drop(); g_started = 0; reply_ok(out); return 0;
    case RQ_start: g_started = 1; reply_ok(out); return 0;
    case RQ_stop: g_started = 0; reply_ok(out); return 0;
    case RQ_startSvStatus: g_sv_on = 1; reply_ok(out); return 0;
    case RQ_stopSvStatus: g_sv_on = 0; reply_ok(out); return 0;
    case RQ_startNmea: g_nmea_on = 1; reply_ok(out); return 0;
    case RQ_stopNmea: g_nmea_on = 0; reply_ok(out); return 0;
    case RQ_setPositionMode: {      /* PositionModeOptions: [1][size] mode recurrence minIntervalMs ... */
        i32 nn = 0, size = 0, mode = 0, rec = 0, iv = 0;
        if (AParcel_readInt32(in, &nn) == 0 && nn && AParcel_readInt32(in, &size) == 0 && AParcel_readInt32(in, &mode) == 0 &&
            AParcel_readInt32(in, &rec) == 0 && AParcel_readInt32(in, &iv) == 0 && iv > 0) g_interval = (u32)iv;
        reply_ok(out);
        return 0;
    }
    case RQ_injectTime: case RQ_injectLocation: case RQ_injectBestLocation: case RQ_deleteAidingData: reply_ok(out); return 0;
    /* Every extension getter answers EX_UNSUPPORTED_OPERATION, nullable or not. Answering "OK, null binder" to a nullable one is
     * legal AIDL, but the framework (Android 17 GnssNative_init) then wraps the null interface anyway and calls through it:
     * GnssPsdsAidl::setCallback dereferenced null and took system_server down (and zygote with it) as soon as GPS was on.
     * An error status makes the framework log "Unable to get a handle" and leave that extension out, as it does for the rest. */
    default: reply_unsupported(out); return 0;
    }
}
static void *on_create(void *args) { return args; }
static void on_destroy(void *data) { (void)data; }
static i32 on_transact_peer(AIBinder *b, u32 code, const AParcel *in, AParcel *out) { (void)b; (void)code; (void)in; (void)out; return STATUS_UNKNOWN_TRANSACTION; }

static void svc_init(void) {
    gn_init(&G, GN_SOCKET);
    g_dr = AIBinder_DeathRecipient_new(on_died);
    g_svc_class = AIBinder_Class_define(IGNSS_DESC, on_create, on_destroy, on_transact);
    g_cb_class = AIBinder_Class_define(ICB_DESC, on_create, on_destroy, on_transact_peer);
    g_svc = AIBinder_new(g_svc_class, NULL);
    AIBinder_markVintfStability(g_svc);
}
static int svc_register(void) { return AServiceManager_addService(g_svc, SERVICE_NAME) == 0; }

#ifndef AEMU_HOST_TEST
int main(int argc, char **argv, char **envp) {
    (void)argc; (void)argv; (void)envp;
    int bfd = -1;
    if (ABinderProcess_setupPolling(&bfd) != 0) { LOG(L_ERR, "binder polling is not available"); return 1; }
    svc_init();
    int ok = 0;
    for (int t = 0; t < 240 && !ok; t++) { ok = svc_register(); if (!ok) usleep(500000); }
    if (!ok) { LOG(L_ERR, SERVICE_NAME " was not accepted by servicemanager (not declared in the VINTF manifest?)"); return 1; }
    LOG(L_INFO, "registered " SERVICE_NAME);
    g_next = gn_mono_ms();
    for (;;) {
        gn_ensure(&G);
        int64_t now = gn_mono_ms();
        int64_t wait = g_next - now;
        if (G.fd < 0 && G.retry_at - now < wait) wait = G.retry_at - now;
        if (wait < 0) wait = 0;
        if (wait > 1000) wait = 1000;
        struct pollfd f[2];
        memset(f, 0, sizeof f);
        f[0].fd = bfd; f[0].events = 1;
        f[1].fd = G.fd; f[1].events = 1;
        int pr = poll(f, G.fd >= 0 ? 2 : 1, (int)wait);
        if (pr < 0) { usleep(50000); continue; }
        if (pr > 0 && (f[0].revents & 1)) ABinderProcess_handlePolledCommands();
        if (pr > 0 && G.fd >= 0 && (f[1].revents & (1 | 8 | 16))) gn_readable(&G);
        tick(gn_mono_ms());
    }
}
typedef void init_func_t(int, char *[], char *[]);
typedef void fini_func_t(void);
__attribute__((section(".preinit_array"), used)) init_func_t *__PREINIT_ARRAY__[2] = { (init_func_t *)-1, 0 };
__attribute__((section(".init_array.0"), used)) init_func_t *__INIT_ARRAY__[2] = { (init_func_t *)-1, 0 };
__attribute__((section(".fini_array.0"), used)) fini_func_t *__FINI_ARRAY__[2] = { (fini_func_t *)-1, 0 };
__attribute__((used)) void *__dso_handle = 0;
__attribute__((used)) static void _start_main(void *raw_args) {
    struct { init_func_t **preinit_array; init_func_t **init_array; fini_func_t **fini_array; } array;
    array.preinit_array = __PREINIT_ARRAY__;
    array.init_array = __INIT_ARRAY__;
    array.fini_array = __FINI_ARRAY__;
    __libc_init(raw_args, 0, main, &array);
}
#if defined(__aarch64__)
__asm__(".text; .global _start; .type _start,%function; _start:"
        "bti j; mov x29,#0; mov x30,#0; mov x0,sp; b _start_main; .size _start, .-_start");
#elif defined(__x86_64__)
__asm__(".text; .global _start; .type _start,@function; _start:"
        "xor %ebp,%ebp; mov %rsp,%rdi; and $-16,%rsp; call _start_main; .size _start, .-_start");
#else
#error "no process entry point for this architecture"
#endif
#endif
