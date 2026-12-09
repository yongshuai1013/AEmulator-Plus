/* AEmulator Plus, 2026-12-07. GPL-3.0.
 * Emulated GNSS receiver as the HIDL HAL android.hardware.gnss@2.1::IGnss (served to @2.0, @1.1 and @1.0 clients too, the
 * interfaces inherit): what the framework's GnssLocationProvider talks to on Android 8 - 13. Same receiver as the AIDL service
 * and the legacy HAL (gnss_core.h): where it is comes from the GPS manager over /dev/aemu_gps, and the guest sees a real "gps"
 * provider with satellites and NMEA, no mock flag, no mock setting.
 * Like the HIDL radio HAL it speaks hwbinder by hand (radio_binder.h: no libhidl, no C++), one thread, one node registered as
 * default under every interface of the chain. Transaction codes are FIRST_CALL_TRANSACTION + position among all methods of the
 * interface, inherited ones first (IGnss 1.0: 1..18, 1.1: 19..23, 2.0: 24..33, 2.1: 34..38; IGnssCallback 1.0: 1..9, 1.1: 10..11,
 * 2.0: 12..15, 2.1: 16..17). Struct layouts are the C layouts of the .hal files (64-bit), sent as parcel buffer objects.
 * The callback methods are synchronous in HIDL (not oneway): they are sent and the reply is awaited, never from inside the
 * handling of a request, so the framework thread that is waiting for us is not the one we wait for.
 * Extensions (measurements, batching, AGNSS, configuration ...) are answered with a failed transaction, which the framework
 * treats as "not supported". */
#include "../radiohal/radio_binder.h"
#include "gnss_core.h"
#undef LOG
typedef int64_t i64;
#ifdef GNSS_QUIET
#define LOG(prio, ...) ((void)0)
#else
#define LOG(prio, ...) __android_log_print(prio, "aemu-gnss", __VA_ARGS__)
#endif

#define D_GNSS_21 "android.hardware.gnss@2.1::IGnss"
#define D_GNSS_20 "android.hardware.gnss@2.0::IGnss"
#define D_GNSS_11 "android.hardware.gnss@1.1::IGnss"
#define D_GNSS_10 "android.hardware.gnss@1.0::IGnss"
#define D_BASE "android.hidl.base@1.0::IBase"
#define D_CB_10 "android.hardware.gnss@1.0::IGnssCallback"
#define D_CB_11 "android.hardware.gnss@1.1::IGnssCallback"
#define D_CB_20 "android.hardware.gnss@2.0::IGnssCallback"
#define D_CB_21 "android.hardware.gnss@2.1::IGnssCallback"

/* IGnss */
enum { RQ_setCallback = 1, RQ_start = 2, RQ_stop = 3, RQ_cleanup = 4, RQ_injectTime = 5, RQ_injectLocation = 6, RQ_deleteAidingData = 7,
       RQ_setPositionMode = 8, RQ_EXT10_FIRST = 9, RQ_EXT10_LAST = 18,
       RQ_setCallback_1_1 = 19, RQ_setPositionMode_1_1 = 20, RQ_EXT11_FIRST = 21, RQ_EXT11_LAST = 22, RQ_injectBestLocation = 23,
       RQ_setCallback_2_0 = 24, RQ_EXT20_FIRST = 25, RQ_EXT20_LAST = 32, RQ_injectBestLocation_2_0 = 33,
       RQ_setCallback_2_1 = 34, RQ_EXT21_FIRST = 35, RQ_EXT21_LAST = 38 };
/* IGnssCallback */
enum { CB_location = 1, CB_status = 2, CB_svStatus = 3, CB_nmea = 4, CB_caps = 5, CB_acquireWakelock = 6, CB_releaseWakelock = 7, CB_requestTime = 8, CB_systemInfo = 9,
       CB_name = 10, CB_requestLocation = 11, CB_caps_20 = 12, CB_location_20 = 13, CB_requestLocation_20 = 14, CB_svStatus_20 = 15, CB_caps_21 = 16, CB_svStatus_21 = 17 };

#define CAP_SCHEDULING 1u
#define MAX_SVS 64

static u8 g_node;
struct peer { u32 handle; int valid; u64 cookie; };
static struct peer g_cb = { 0, 0, 1 };
static int g_ver;                 /* callback generation: 10, 11, 20, 21 */
static int g_pending_init;        /* send capabilities and system info after the reply */
static int g_started, g_announced;
static u32 g_interval = 1000;
static int64_t g_next;
static struct gn G;

/* ---- peers --------------------------------------------------------------------------------------------------------- */
static void peer_drop(struct peer *x) {
    if (!x->valid) return;
    w_hc(BC_CLEAR_DEATH_NOTIFICATION, x->handle, x->cookie);
    w_u32(BC_RELEASE, x->handle);
    w_u32(BC_DECREFS, x->handle);
    x->valid = 0;
    g_announced = 0;
}
static void peer_set(struct peer *x, u32 handle) {
    peer_drop(x);
    w_u32(BC_INCREFS, handle);
    w_u32(BC_ACQUIRE, handle);
    w_hc(BC_REQUEST_DEATH_NOTIFICATION, handle, x->cookie);
    x->handle = handle;
    x->valid = 1;
}
static void peer_died(u64 cookie) {
    w_cmd(BC_DEAD_BINDER_DONE, &cookie, 8);
    if (cookie == g_cb.cookie && g_cb.valid) { LOG(L_INFO, "the framework's callback died"); peer_drop(&g_cb); }
}

/* ---- synchronous calls to the framework --------------------------------------------------------------------------- */
struct sync { int state; struct btd tr; };
static void process_br(const u8 *buf, size_t len, struct sync *s);

static int wait_reply(struct sync *s) {
    u8 rb[2048] __attribute__((aligned(8)));
    memset(s, 0, sizeof *s);
    int tries = 0;
    while (!s->state) {
        size_t n = 0;
        if (rw(rb, sizeof rb, &n) < 0) {
            struct { int fd; short events, revents; } f = { g_fd, 1, 0 };
            poll(&f, 1, 500);
            if (++tries > 40) s->state = 2;
            continue;
        }
        process_br(rb, n, s);
    }
    return s->state == 1 ? 0 : -1;
}

/* sends p to the callback and waits for the answer; a failure to deliver ends the session */
static void cb_call(const char *token, u32 code, struct pb *p) {
    (void)token;
    send_txn(BC_TRANSACTION, g_cb.handle, code, 0, p);
    struct sync s;
    int r = wait_reply(&s);
    if (r == 0) { u64 buf = s.tr.buffer; w_cmd(BC_FREE_BUFFER, &buf, 8); }
    else { LOG(L_WARN, "callback %u was not answered", code); peer_drop(&g_cb); }
    rw(NULL, 0, NULL);
    g_ap = 0;
}
static void cb_begin(struct pb *p, const char *token, size_t data, size_t objs) { pb_init(p, data, objs); pb_cstr(p, token); }

static const char *cb_token(u32 code) {
    return code <= 9 ? D_CB_10 : code <= 11 ? D_CB_11 : code <= 15 ? D_CB_20 : D_CB_21;
}

static void cb_caps_send(void) {
    struct pb p;
    u32 code = g_ver >= 21 ? CB_caps_21 : g_ver >= 20 ? CB_caps_20 : CB_caps;
    cb_begin(&p, cb_token(code), 64, 1);
    pb_i32(&p, (i32)CAP_SCHEDULING);
    cb_call(NULL, code, &p);
}
static void cb_system_info(void) {
    struct pb p;
    cb_begin(&p, D_CB_10, 128, 4);
    u8 *info = aalloc(8);
    info[0] = 0xe8; info[1] = 0x07;      /* yearOfHw 2024 */
    pb_ptr(&p, info, 2, -1, 0);
    cb_call(NULL, CB_systemInfo, &p);
}
static void cb_name(void) {
    if (g_ver < 11) return;
    struct pb p;
    cb_begin(&p, D_CB_11, 256, 4);
    pb_string(&p, "AEmulator Plus emulated GNSS");
    cb_call(NULL, CB_name, &p);
}
static void cb_status(int v) {
    struct pb p;
    cb_begin(&p, D_CB_10, 64, 1);
    pb_i32(&p, v);
    cb_call(NULL, CB_status, &p);
}
static void cb_nmea_line(i64 ts, const char *s) {
    struct pb p;
    cb_begin(&p, D_CB_10, 256, 4);
    pb_raw(&p, &ts, 8);
    pb_string(&p, s);
    cb_call(NULL, CB_nmea, &p);
}

/* C layouts of the HIDL structs */
static void put_u16(u8 *b, size_t o, u32 v) { b[o] = (u8)v; b[o + 1] = (u8)(v >> 8); }
static void put_f32(u8 *b, size_t o, float v) { memcpy(b + o, &v, 4); }
static void put_f64(u8 *b, size_t o, double v) { memcpy(b + o, &v, 8); }
static void put_i64(u8 *b, size_t o, i64 v) { memcpy(b + o, &v, 8); }

static void sv_info_10(u8 *b, const struct gn_sat *s) {     /* GnssSvInfo 1.0, 24 bytes */
    put_u16(b, 0, (u32)s->prn);
    b[2] = 1;                                               /* constellation GPS */
    put_f32(b, 4, s->snr); put_f32(b, 8, s->elev); put_f32(b, 12, s->azim);
    put_f32(b, 16, 1575420000.0f);
    b[20] = 1 | 2 | (s->used ? 4 : 0) | 8;
}

static void cb_sv(const struct gn_sat *sat, int n) {
    struct pb p;
    if (g_ver < 20) {
        cb_begin(&p, D_CB_10, 256, 2);
        u8 *st = aalloc(4 + MAX_SVS * 24 + 8);           /* GnssSvStatus: numSvs, svList[64] */
        u32 cnt = (u32)n;
        memcpy(st, &cnt, 4);
        for (int i = 0; i < n; i++) sv_info_10(st + 4 + i * 24, &sat[i]);
        pb_ptr(&p, st, 4 + MAX_SVS * 24, -1, 0);
        cb_call(NULL, CB_svStatus, &p);
        return;
    }
    size_t esz = g_ver >= 21 ? 40 : 28;
    cb_begin(&p, g_ver >= 21 ? D_CB_21 : D_CB_20, 256, 4);
    struct hstr *vec = aalloc(sizeof *vec);
    u8 *arr = aalloc((size_t)n * esz + 16);
    vec->ptr = (u64)(uptr)arr; vec->size = (u32)n;
    for (int i = 0; i < n; i++) {
        u8 *e = arr + (size_t)i * esz;
        sv_info_10(e, &sat[i]);
        e[24] = 1;                                           /* 2.0: constellation GPS */
        if (g_ver >= 21) put_f64(e, 32, (double)sat[i].snr - 2.0);
    }
    int pv = pb_ptr(&p, vec, sizeof *vec, -1, 0);
    pb_ptr(&p, arr, (u64)n * esz, pv, 0);
    cb_call(NULL, g_ver >= 21 ? CB_svStatus_21 : CB_svStatus_20, &p);
}

static void cb_location(int64_t wall_ms) {
    struct pb p;
    const struct gn_fix *f = &G.fix;
    u32 flags = 1 | 16;                                      /* lat/long, horizontal accuracy */
    if (gn_finite(f->alt)) flags |= 2;
    if (f->speed >= 0) flags |= 4;
    if (f->bearing >= 0) flags |= 8;
    int v2 = g_ver >= 20;
    size_t sz = v2 ? 88 : 64;
    u8 *l = aalloc(sz + 8);                                  /* GnssLocation (2.0: + ElapsedRealtime) */
    put_u16(l, 0, flags);
    put_f64(l, 8, f->lat); put_f64(l, 16, f->lon); put_f64(l, 24, gn_finite(f->alt) ? f->alt : 0.0);
    put_f32(l, 32, f->speed >= 0 ? f->speed : 0.0f);
    put_f32(l, 36, f->bearing >= 0 ? f->bearing : 0.0f);
    put_f32(l, 40, f->acc);
    put_i64(l, 56, wall_ms);
    if (v2) { put_u16(l, 64, 1); put_i64(l, 72, gn_boot_ns()); }
    cb_begin(&p, v2 ? D_CB_20 : D_CB_10, 256, 2);
    pb_ptr(&p, l, sz, -1, 0);
    cb_call(NULL, v2 ? CB_location_20 : CB_location, &p);
}

/* ---- one second of receiver --------------------------------------------------------------------------------------- */
static void emit(int64_t wall) {
    struct gn_sat sat[GN_NSAT];
    uint32_t used_mask = 0;
    int nsat = gn_sky(wall, sat, &used_mask), used = 0;
    for (int i = 0; i < nsat; i++) used += sat[i].used;
    if (!G.signal) {
        cb_sv(sat, 0);
        gn_status(&G, GN_ST_ACTIVE, "GPS signal off: the receiver sees no satellites and reports no fix");
        return;
    }
    cb_sv(sat, nsat);
    if (g_cb.valid) cb_location(wall);
    char s[GN_NMEA_MAX][GN_NMEA_LEN];
    int n = gn_nmea(&G.fix, wall, sat, nsat, s);
    for (int i = 0; i < n && g_cb.valid; i++) cb_nmea_line(wall, s[i]);
    char msg[160];
    gn_describe(&G.fix, nsat, used, msg, sizeof msg);
    gn_status(&G, GN_ST_ACTIVE, msg);
}

static void tick(int64_t now) {
    if (g_pending_init && g_cb.valid) {
        g_pending_init = 0;
        cb_caps_send(); if (g_cb.valid) cb_system_info(); if (g_cb.valid) cb_name();
        LOG(L_INFO, "framework connected (callback %d.%d)", g_ver / 10, g_ver % 10);
    }
    int want = g_started && g_cb.valid;
    if (want && !g_announced) { cb_status(3); if (g_cb.valid) cb_status(1); g_announced = 1; g_next = now; }
    if (!want && g_announced) { if (g_cb.valid) { cb_status(2); if (g_cb.valid) cb_status(4); } g_announced = 0; }
    if (now < g_next) return;
    u32 iv = g_interval < 200 ? 200 : g_interval > 10000 ? 10000 : g_interval;
    g_next = now + (int64_t)iv;
    if (!g_cb.valid) { gn_status(&G, GN_ST_WAITING, "receiver idle: the framework has not connected yet"); return; }
    if (!want) { gn_status(&G, GN_ST_WAITING, "receiver idle: no app has asked the guest for GPS yet"); return; }
    if (!G.have_fix) { gn_status(&G, GN_ST_ACTIVE, "waiting for a position from the host"); return; }
    emit(gn_wall_ms());
}

/* ---- requests ----------------------------------------------------------------------------------------------------- */
static void reply_bool(int v) {
    struct pb p;
    pb_init(&p, 16, 1);
    pb_i32(&p, 0);
    pb_i32(&p, v);
    send_txn(BC_REPLY, 0, 0, 0, &p);
}
static void ibase(u32 code, int oneway) {
    static const char *const chain[] = { D_GNSS_21, D_GNSS_20, D_GNSS_11, D_GNSS_10, D_BASE };
    struct pb p;
    switch (code) {
    case IB_PING: case IB_DEBUG: reply_ok_empty(); break;
    case IB_CHAIN:
        pb_init(&p, 512, 8);
        pb_i32(&p, 0);
        pb_string_vec(&p, chain, 5);
        send_txn(BC_REPLY, 0, 0, 0, &p);
        break;
    case IB_DESCRIPTOR:
        pb_init(&p, 256, 4);
        pb_i32(&p, 0);
        pb_string(&p, D_GNSS_21);
        send_txn(BC_REPLY, 0, 0, 0, &p);
        break;
    case IB_HASH_CHAIN:
        pb_init(&p, 128, 4);
        pb_i32(&p, 0);
        pb_empty_vec(&p);
        send_txn(BC_REPLY, 0, 0, 0, &p);
        break;
    case IB_SYSPROPS: case IB_INSTRUMENTATION: break;
    default: if (!oneway) reply_status(UNKNOWN_TRANSACTION); break;
    }
}

static void set_callback(int ver, const struct req *r) {
    if (r->n < 1 || !r->o[0].f || r->o[0].type != T_HANDLE) { LOG(L_WARN, "setCallback without a callback"); reply_bool(0); return; }
    peer_set(&g_cb, (u32)r->o[0].f->binder);
    g_ver = ver;
    g_pending_init = 1;
    g_announced = 0;
    reply_bool(1);
}

static void on_request(u32 code, const u8 *data, u32 len, const struct req *r) {
    size_t pos = 0;
    while (pos < len && data[pos]) pos++;                    /* the interface token */
    pos = (pos + 1 + 3) & ~(size_t)3;
    int ext = (code >= RQ_EXT10_FIRST && code <= RQ_EXT10_LAST) || (code >= RQ_EXT11_FIRST && code <= RQ_EXT11_LAST) ||
              (code >= RQ_EXT20_FIRST && code <= RQ_EXT20_LAST) || (code >= RQ_EXT21_FIRST && code <= RQ_EXT21_LAST);
    if (ext) { reply_status(UNKNOWN_TRANSACTION); return; }   /* the framework checks isOk() on every extension and goes on without */
    switch (code) {
    case RQ_setCallback: set_callback(10, r); break;
    case RQ_setCallback_1_1: set_callback(11, r); break;
    case RQ_setCallback_2_0: set_callback(20, r); break;
    case RQ_setCallback_2_1: set_callback(21, r); break;
    case RQ_start: g_started = 1; reply_bool(1); break;
    case RQ_stop: g_started = 0; reply_bool(1); break;
    case RQ_cleanup: g_started = 0; peer_drop(&g_cb); reply_ok_empty(); break;
    case RQ_deleteAidingData: reply_ok_empty(); break;
    case RQ_injectTime: case RQ_injectLocation: case RQ_injectBestLocation: case RQ_injectBestLocation_2_0: reply_bool(1); break;
    case RQ_setPositionMode: case RQ_setPositionMode_1_1:   /* mode, recurrence, minIntervalMs, accuracy, time [, lowPower] */
        if (len >= pos + 12) { u32 iv; memcpy(&iv, data + pos + 8, 4); if (iv > 0) g_interval = iv; }
        reply_bool(1);
        break;
    default: reply_status(UNKNOWN_TRANSACTION); break;
    }
}

static void handle_txn(const struct btd *tr) {
    int oneway = (tr->flags & TF_ONE_WAY) != 0;
    struct req r;
    int bad = req_parse(tr, &r) < 0;
    u64 buf = tr->buffer;
    if (bad || tr->cookie != (u64)(uptr)&g_node) {
        if (!oneway) reply_status(UNKNOWN_TRANSACTION);
    } else if (tr->code >= 0x0f000000u) {
        ibase(tr->code, oneway);
    } else if (tr->code >= 1 && tr->code <= RQ_EXT21_LAST) {
        on_request(tr->code, (const u8 *)(uptr)tr->buffer, (u32)tr->data_size, &r);
    } else if (!oneway) {
        reply_status(UNKNOWN_TRANSACTION);
    }
    w_cmd(BC_FREE_BUFFER, &buf, 8);
}

static void process_br(const u8 *buf, size_t len, struct sync *s) {
    const u8 *p = buf, *end = buf + len;
    while (p + 4 <= end) {
        u32 cmd;
        memcpy(&cmd, p, 4);
        u32 sz = (cmd >> 16) & 0x3fff;
        p += 4;
        if (p + sz > end) break;
        switch (cmd) {
        case BR_TRANSACTION: case BR_TRANSACTION_SEC_CTX: {
            struct btd tr;
            memcpy(&tr, p, sizeof tr);
            handle_txn(&tr);
            break;
        }
        case BR_REPLY: {
            struct btd tr;
            memcpy(&tr, p, sizeof tr);
            if (s && !s->state) { s->tr = tr; s->state = 1; }
            else { u64 b = tr.buffer; w_cmd(BC_FREE_BUFFER, &b, 8); }
            break;
        }
        case BR_DEAD_REPLY: case BR_FAILED_REPLY:
            if (s && !s->state) s->state = 2;
            break;
        case BR_INCREFS: case BR_ACQUIRE: {
            u8 b[16];
            memcpy(b, p, 16);
            w_cmd(cmd == BR_INCREFS ? BC_INCREFS_DONE : BC_ACQUIRE_DONE, b, 16);
            break;
        }
        case BR_DEAD_BINDER: { u64 cookie; memcpy(&cookie, p, 8); peer_died(cookie); break; }
        default: break;
        }
        p += sz;
    }
}

/* ---- start-up ----------------------------------------------------------------------------------------------------- */
static int register_node(const char *name) {
    struct pb p;
    pb_init(&p, 512, 8);
    pb_cstr(&p, "android.hidl.manager@1.0::IServiceManager");
    pb_string(&p, name);
    pb_node(&p, &g_node);
    send_txn(BC_TRANSACTION, 0, SM_ADD, 0, &p);
    struct sync s;
    int ok = 0;
    if (wait_reply(&s) == 0) {
        const struct btd *tr = &s.tr;
        if (!(tr->flags & TF_STATUS_CODE) && tr->data_size >= 8) {
            i32 status, val;
            memcpy(&status, (const void *)(uptr)tr->buffer, 4);
            memcpy(&val, (const void *)(uptr)(tr->buffer + 4), 4);
            ok = status == 0 && val != 0;
        }
        u64 buf = tr->buffer;
        w_cmd(BC_FREE_BUFFER, &buf, 8);
    }
    rw(NULL, 0, NULL);
    g_ap = 0;
    return ok;
}

static int svc_open(void) {
    i32 version[2] = { 0, 0 };
    u32 zero = 0;
    g_fd = open("/dev/hwbinder", O_RDWR | O_CLOEXEC | 04000);
    if (g_fd < 0) { LOG(L_ERR, "cannot open /dev/hwbinder"); return -1; }
    if (ioctl(g_fd, (int)BINDER_VERSION, version) < 0 || version[0] != 8) LOG(L_WARN, "binder protocol version %d (expected 8)", version[0]);
    if (mmap(NULL, 1024 * 1024 - 8192, PROT_READ, MAP_PRIVATE | MAP_NORESERVE, g_fd, 0) == (void *)-1) { LOG(L_ERR, "cannot map the transaction buffer"); return -1; }
    ioctl(g_fd, (int)BINDER_SET_MAX_THREADS, &zero);
    w_cmd(BC_ENTER_LOOPER, NULL, 0);
    rw(NULL, 0, NULL);
    gn_init(&G, GN_SOCKET);
    return 0;
}

/* one turn of the loop: wait for binder or the host link, handle what came, run the receiver */
static void loop_once(void) {
    u8 rb[8192] __attribute__((aligned(8)));
    struct { int fd; short events, revents; } f[2];
    rw(NULL, 0, NULL);
    g_ap = 0;
    gn_ensure(&G);
    int64_t now = gn_mono_ms();
    int64_t wait = g_next - now;
    if (G.fd < 0 && G.retry_at - now < wait) wait = G.retry_at - now;
    if (wait < 0) wait = 0;
    if (wait > 1000) wait = 1000;
    memset(f, 0, sizeof f);
    f[0].fd = g_fd; f[0].events = 1;
    f[1].fd = G.fd; f[1].events = 1;
    int pr = poll(f, G.fd >= 0 ? 2 : 1, (int)wait);
    if (pr < 0) { usleep(50000); return; }
    if (pr > 0 && (f[0].revents & 1)) {
        size_t n = 0;
        if (rw(rb, sizeof rb, &n) == 0) { process_br(rb, n, NULL); rw(NULL, 0, NULL); g_ap = 0; }
    }
    if (pr > 0 && G.fd >= 0 && (f[1].revents & (1 | 8 | 16))) gn_readable(&G);
    tick(gn_mono_ms());
    rw(NULL, 0, NULL);
    g_ap = 0;
}

#ifndef AEMU_HOST_TEST
int main(int argc, char **argv, char **envp) {
    (void)argc; (void)argv; (void)envp;
    if (svc_open() < 0) return 1;
    int ok = 0;
    for (int i = 0; i < 240 && !ok; i++) { ok = register_node("default"); if (!ok) usleep(500000); }
    if (!ok) { LOG(L_ERR, D_GNSS_21 "/default was not accepted by hwservicemanager (not declared in the VINTF manifest?)"); return 1; }
    LOG(L_INFO, "registered " D_GNSS_21 "/default");
    g_next = gn_mono_ms();
    for (;;) loop_once();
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
