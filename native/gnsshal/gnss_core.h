/* AEmulator Plus, 2026-12-07. GPL-3.0.
 * Emulated GNSS receiver, the part every front-end shares (legacy gps.h HAL, HIDL and AIDL GNSS services):
 *   - the client of the host GPS bridge (/dev/aemu_gps, docs/emulated-gps.md): where the guest is, whether satellites are in view;
 *   - a small satellite model and the NMEA sentences of a receiver that has a fix.
 * Header only and freestanding: libc comes in through the externs below (GNSS_NO_DECLS: the host test includes the real headers).
 * Single threaded: one caller pumps the link and reads the state. */
#ifndef AEMU_GNSS_CORE_H
#define AEMU_GNSS_CORE_H

#include <stdint.h>
#include <stddef.h>

#ifndef GNSS_NO_DECLS
extern void *memcpy(void *, const void *, size_t);
extern void *memset(void *, int, size_t);
extern size_t strlen(const char *);
extern int memcmp(const void *, const void *, size_t);
extern int snprintf(char *, size_t, const char *, ...);
extern int socket(int, int, int);
extern int connect(int, const void *, unsigned);
extern int close(int);
extern long read(int, void *, size_t);
extern long send(int, const void *, size_t, int);
extern int poll(void *, unsigned long, int);
extern int fcntl(int, int, ...);
extern int clock_gettime(int, void *);
extern int __android_log_print(int, const char *, const char *, ...);
extern int __system_property_get(const char *, char *);
#endif

#ifndef GNSS_TAG
#define GNSS_TAG "aemu-gps"
#endif
#ifdef GNSS_QUIET
#define GN_LOG(...) ((void)0)
#else
#define GN_LOG(...) __android_log_print(4, GNSS_TAG, __VA_ARGS__)
#endif

#ifndef GN_SOCKET
#define GN_SOCKET "/dev/aemu_gps"
#endif
#define GN_PROTO_VERSION 1
#define GN_MAX_FRAME 65536

/* guest -> host */
#define GN_OP_HELLO 0x01
#define GN_OP_STATUS 0x02
#define GN_OP_RESP 0x7F
/* host -> guest */
#define GN_EV_FIX 0x80
#define GN_EV_SIGNAL 0x81
#define GN_EV_CONFIG 0x82

/* what gn_status() reports (GpsProtocol.ST_*) */
#define GN_ST_STARTING 0
#define GN_ST_WAITING 1
#define GN_ST_PREPARING 2
#define GN_ST_ACTIVE 3
#define GN_ST_ERROR 4

/* what gn_pump() returns */
#define GN_GOT_FIX 1
#define GN_GOT_SIGNAL 2
#define GN_LINK_UP 4
#define GN_LINK_DOWN 8

struct gn_fix {
    double lat, lon, alt;   /* alt: NaN = none */
    float acc, speed, bearing;   /* speed, bearing: < 0 = none */
};

struct gn {
    int fd;
    int api;
    int hello_pending;      /* HELLO sent, answer not read yet */
    int linked;             /* HELLO answered */
    uint32_t hello_id, next_id;
    int have_fix, signal;
    struct gn_fix fix;
    uint32_t rxn;
    int64_t retry_at;       /* monotonic ms */
    int status_state, status_sent;
    char status_msg[200];
    const char *path;
    uint8_t rx[GN_MAX_FRAME + 16];
};

/* ---- clocks ------------------------------------------------------------------------------------------------ */

struct gn_ts { long sec, nsec; };

static inline int64_t gn_clock_ms(int clock) {
    struct gn_ts t;
    if (clock_gettime(clock, (void *)&t) != 0) return 0;
    return (int64_t)t.sec * 1000 + t.nsec / 1000000;
}
static inline int64_t gn_mono_ms(void) { return gn_clock_ms(1); }          /* CLOCK_MONOTONIC */
static inline int64_t gn_wall_ms(void) { return gn_clock_ms(0); }          /* CLOCK_REALTIME */
static inline int64_t gn_boot_ns(void) {                                    /* CLOCK_BOOTTIME */
    struct gn_ts t;
    if (clock_gettime(7, (void *)&t) != 0 && clock_gettime(1, (void *)&t) != 0) return 0;
    return (int64_t)t.sec * 1000000000LL + t.nsec;
}

/* ---- the link ---------------------------------------------------------------------------------------------- */

static inline void gn_init(struct gn *g, const char *path) {
    memset(g, 0, sizeof *g);
    g->fd = -1;
    g->signal = 1;
    g->next_id = 1;
    g->path = path ? path : GN_SOCKET;
    g->status_state = GN_ST_STARTING;
    snprintf(g->status_msg, sizeof g->status_msg, "starting");
    char v[96];
    v[0] = 0;
    if (__system_property_get("ro.build.version.sdk", v) > 0) {
        int n = 0;
        for (const char *p = v; *p >= '0' && *p <= '9'; p++) n = n * 10 + (*p - '0');
        g->api = n;
    }
}

static inline void gn_put32(uint8_t *p, uint32_t v) { p[0] = (uint8_t)v; p[1] = (uint8_t)(v >> 8); p[2] = (uint8_t)(v >> 16); p[3] = (uint8_t)(v >> 24); }
static inline uint32_t gn_get32(const uint8_t *p) { return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24); }

static inline int gn_send_frame(struct gn *g, uint8_t op, uint32_t id, const uint8_t *payload, uint32_t n) {
    uint8_t buf[300];
    if (g->fd < 0 || n + 9 > sizeof buf) return -1;
    gn_put32(buf, 5 + n);
    buf[4] = op;
    gn_put32(buf + 5, id);
    if (n) memcpy(buf + 9, payload, n);
    size_t off = 0, total = 9 + n;
    while (off < total) {
        long r = send(g->fd, buf + off, total - off, 0x4000 /* MSG_NOSIGNAL */);
        if (r <= 0) return -1;
        off += (size_t)r;
    }
    return 0;
}

static inline void gn_drop(struct gn *g, int64_t now) {
    if (g->fd >= 0) close(g->fd);
    g->fd = -1; g->linked = 0; g->hello_pending = 0; g->rxn = 0;
    g->status_sent = 0;
    g->retry_at = now + 1000;
}

static inline int gn_open(struct gn *g, int64_t now) {
    struct { uint16_t family; char path[108]; } a;
    memset(&a, 0, sizeof a);
    a.family = 1;   /* AF_UNIX */
    size_t n = strlen(g->path);
    if (n >= sizeof a.path) return -1;
    memcpy(a.path, g->path, n);
    int fd = socket(1, 1 /* SOCK_STREAM */, 0);
    if (fd < 0) { g->retry_at = now + 1000; return -1; }
    fcntl(fd, 2 /* F_SETFD */, 1 /* FD_CLOEXEC */);
    if (connect(fd, (void *)&a, (unsigned)(2 + n + 1)) != 0) { close(fd); g->retry_at = now + 1000; return -1; }
    g->fd = fd;
    uint8_t hello[6] = { 'G', 'P', 'S', '1', GN_PROTO_VERSION, (uint8_t)g->api };
    g->hello_id = g->next_id++;
    if (gn_send_frame(g, GN_OP_HELLO, g->hello_id, hello, sizeof hello) != 0) { gn_drop(g, now); return -1; }
    g->hello_pending = 1;
    return 0;
}

static inline int gn_finite(double v) { return v == v && v - v == 0; }

static inline int gn_fix_valid(const struct gn_fix *f) {
    return gn_finite(f->lat) && gn_finite(f->lon) && f->lat >= -90.0 && f->lat <= 90.0 && f->lon >= -180.0 && f->lon <= 180.0 &&
           gn_finite((double)f->acc) && f->acc >= 0.0f;
}

/* One frame from the host; returns GN_GOT_* bits. */
static inline int gn_frame(struct gn *g, uint8_t op, uint32_t id, const uint8_t *p, uint32_t n) {
    int ev = 0;
    if (op == GN_EV_FIX && n >= 36) {
        struct gn_fix f;
        memcpy(&f.lat, p, 8); memcpy(&f.lon, p + 8, 8); memcpy(&f.alt, p + 16, 8);
        memcpy(&f.acc, p + 24, 4); memcpy(&f.speed, p + 28, 4); memcpy(&f.bearing, p + 32, 4);
        if (gn_fix_valid(&f)) { g->fix = f; g->have_fix = 1; ev |= GN_GOT_FIX; }
    } else if (op == GN_EV_SIGNAL && n >= 1) {
        g->signal = p[0] != 0;
        ev |= GN_GOT_SIGNAL;
    } else if (op == GN_OP_RESP && g->hello_pending && id == g->hello_id && n >= 4) {
        g->hello_pending = 0;
        if ((int32_t)gn_get32(p) == 0) {
            g->linked = 1;
            if (n >= 6) g->signal = p[5] != 0;
            ev |= GN_LINK_UP | GN_GOT_SIGNAL;
        }
    }
    return ev;
}

static inline void gn_send_status(struct gn *g) {
    if (!g->linked || g->status_sent) return;
    uint8_t b[260];
    size_t n = strlen(g->status_msg);
    if (n > 200) n = 200;
    b[0] = (uint8_t)g->status_state;
    b[1] = (uint8_t)n; b[2] = (uint8_t)(n >> 8);
    memcpy(b + 3, g->status_msg, n);
    if (gn_send_frame(g, GN_OP_STATUS, g->next_id++, b, (uint32_t)(3 + n)) == 0) g->status_sent = 1;
}

/* Reports what the HAL is doing; the host shows it in the GPS manager. Repeats are not sent twice. */
static inline void gn_status(struct gn *g, int state, const char *msg) {
    size_t n = strlen(msg);
    if (n >= sizeof g->status_msg) n = sizeof g->status_msg - 1;
    if (state == g->status_state && strlen(g->status_msg) == n && !memcmp(g->status_msg, msg, n)) { gn_send_status(g); return; }
    g->status_state = state;
    memcpy(g->status_msg, msg, n);
    g->status_msg[n] = 0;
    g->status_sent = 0;
    gn_send_status(g);
}

/* Reconnects when the link is down and the retry time has come. */
static inline void gn_ensure(struct gn *g) {
    int64_t now = gn_mono_ms();
    if (g->fd < 0 && now >= g->retry_at) gn_open(g, now);
}

/* Reads what the host sent (call when the link's fd is readable); returns GN_GOT_* / GN_LINK_* bits. */
static inline int gn_readable(struct gn *g) {
    int ev = 0;
    if (g->fd < 0) return 0;
    if (g->rxn >= sizeof g->rx) { int was = g->linked; gn_drop(g, gn_mono_ms()); return was ? GN_LINK_DOWN : 0; }
    long got = read(g->fd, g->rx + g->rxn, sizeof g->rx - g->rxn);
    if (got <= 0) { int was = g->linked; gn_drop(g, gn_mono_ms()); return was ? GN_LINK_DOWN : 0; }
    g->rxn += (uint32_t)got;
    uint32_t off = 0;
    while (g->rxn - off >= 4) {
        uint32_t len = gn_get32(g->rx + off);
        if (len < 5 || len > GN_MAX_FRAME) { int was = g->linked; gn_drop(g, gn_mono_ms()); return was ? GN_LINK_DOWN : 0; }
        if (g->rxn - off < 4 + len) break;
        const uint8_t *f = g->rx + off + 4;
        ev |= gn_frame(g, f[0], gn_get32(f + 1), f + 5, len - 5);
        off += 4 + len;
    }
    if (off) { for (uint32_t i = off; i < g->rxn; i++) g->rx[i - off] = g->rx[i]; g->rxn -= off; }
    if (ev & GN_LINK_UP) gn_send_status(g);   /* the host forgets the last report when its end restarts */
    return ev;
}

/* Waits up to timeout_ms for the host (reconnecting when the link is down) and reads what arrived: for a caller that has
 * nothing else to wait for. */
static inline int gn_pump(struct gn *g, int timeout_ms) {
    gn_ensure(g);
    if (g->fd < 0) {
        int64_t wait = g->retry_at - gn_mono_ms();
        if (wait > timeout_ms) wait = timeout_ms;
        if (wait > 0) poll((void *)0, 0, (int)wait);
        return 0;
    }
    struct { int fd; short events, revents; } p = { g->fd, 1 /* POLLIN */, 0 };
    int r = poll((void *)&p, 1, timeout_ms);
    if (r <= 0 || !(p.revents & (1 | 8 | 16))) return 0;   /* POLLIN | POLLERR | POLLHUP */
    return gn_readable(g);
}

/* ---- the sky ----------------------------------------------------------------------------------------------- */

#define GN_NSAT 12
struct gn_sat { int prn; float snr, elev, azim; int used; };

static const uint8_t gn_prn[GN_NSAT] = { 2, 5, 6, 9, 12, 13, 15, 17, 19, 24, 25, 29 };
static const uint16_t gn_az0[GN_NSAT] = { 12, 47, 95, 130, 171, 205, 238, 266, 295, 322, 345, 70 };
static const uint8_t gn_ph0[GN_NSAT] = { 5, 22, 41, 58, 73, 11, 30, 49, 66, 80, 3, 36 };

/* A deterministic sky: satellites drift slowly across it, the ones above 15 degrees (at most nine) are used in the fix.
 * Returns how many are in view; used_mask has bit (prn - 1) set for every satellite used. */
static inline int gn_sky(int64_t wall_ms, struct gn_sat *out, uint32_t *used_mask) {
    int64_t s = wall_ms / 1000;
    int n = 0, used = 0;
    uint32_t mask = 0;
    for (int i = 0; i < GN_NSAT; i++) {
        int ph = (int)((s / 15 + gn_ph0[i]) % 160);
        int el = ph < 80 ? ph : 160 - ph;     /* 0..80, up and down */
        el += 5;
        if (el < 8) continue;
        struct gn_sat *t = &out[n++];
        t->prn = gn_prn[i];
        t->elev = (float)el;
        t->azim = (float)((gn_az0[i] + (int)(s / 6)) % 360);
        t->snr = 22.0f + (float)el * 0.28f + (float)((i * 7 + (int)(s / 3)) % 5);
        t->used = (el >= 15 && used < 9);
        if (t->used) { used++; mask |= 1u << (t->prn - 1); }
    }
    if (used_mask) *used_mask = mask;
    return n;
}

/* ---- NMEA -------------------------------------------------------------------------------------------------- */

static inline void gn_utc(int64_t ms, int *y, int *mo, int *d, int *h, int *mi, int *s, int *cs) {
    int64_t secs = ms / 1000;
    int64_t days = secs / 86400;
    int rem = (int)(secs % 86400);
    *h = rem / 3600; *mi = (rem % 3600) / 60; *s = rem % 60; *cs = (int)((ms % 1000) / 10);
    days += 719468;   /* civil from days (Howard Hinnant) */
    int64_t era = (days >= 0 ? days : days - 146096) / 146097;
    int64_t doe = days - era * 146097;
    int64_t yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    int64_t yy = yoe + era * 400;
    int64_t doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    int64_t mp = (5 * doy + 2) / 153;
    *d = (int)(doy - (153 * mp + 2) / 5 + 1);
    *mo = (int)(mp < 10 ? mp + 3 : mp - 9);
    *y = (int)(yy + (*mo <= 2));
}

static inline int gn_nmea_close(char *buf, int n, int cap) {
    uint8_t cs = 0;
    for (int i = 1; i < n; i++) cs ^= (uint8_t)buf[i];
    return n + snprintf(buf + n, (size_t)(cap - n), "*%02X\r\n", cs);
}

static inline int gn_nmea_lat(char *b, size_t cap, double lat) {
    double a = lat < 0 ? -lat : lat;
    int deg = (int)a;
    return snprintf(b, cap, "%02d%07.4f,%c", deg, (a - deg) * 60.0, lat < 0 ? 'S' : 'N');
}
static inline int gn_nmea_lon(char *b, size_t cap, double lon) {
    double a = lon < 0 ? -lon : lon;
    int deg = (int)a;
    return snprintf(b, cap, "%03d%07.4f,%c", deg, (a - deg) * 60.0, lon < 0 ? 'W' : 'E');
}

#define GN_NMEA_MAX 10
#define GN_NMEA_LEN 120

/* GGA, GSA, RMC and the GSV pages of a receiver with a 3D fix; returns the number of sentences written. */
static inline int gn_nmea(const struct gn_fix *f, int64_t wall_ms, const struct gn_sat *sat, int nsat, char out[GN_NMEA_MAX][GN_NMEA_LEN]) {
    int y, mo, d, h, mi, s, cs;
    gn_utc(wall_ms, &y, &mo, &d, &h, &mi, &s, &cs);
    int used = 0;
    for (int i = 0; i < nsat; i++) used += sat[i].used;
    double hdop = f->acc / 5.0;
    if (hdop < 0.6) hdop = 0.6;
    if (hdop > 50.0) hdop = 50.0;
    int k = 0, n;
    char la[32], lo[32];
    gn_nmea_lat(la, sizeof la, f->lat);
    gn_nmea_lon(lo, sizeof lo, f->lon);

    n = snprintf(out[k], GN_NMEA_LEN, "$GPGGA,%02d%02d%02d.%02d,%s,%s,1,%02d,%.1f,%.1f,M,0.0,M,,", h, mi, s, cs, la, lo, used, hdop, gn_finite(f->alt) ? f->alt : 0.0);
    gn_nmea_close(out[k], n, GN_NMEA_LEN); k++;

    n = snprintf(out[k], GN_NMEA_LEN, "$GPGSA,A,3,");
    int slot = 0;
    for (int i = 0; i < nsat && slot < 12; i++) if (sat[i].used) { n += snprintf(out[k] + n, GN_NMEA_LEN - n, "%02d,", sat[i].prn); slot++; }
    for (; slot < 12; slot++) n += snprintf(out[k] + n, GN_NMEA_LEN - n, ",");
    n += snprintf(out[k] + n, GN_NMEA_LEN - n, "%.1f,%.1f,%.1f", hdop * 1.4, hdop, hdop * 1.0);
    gn_nmea_close(out[k], n, GN_NMEA_LEN); k++;

    {
        double knots = f->speed > 0 ? f->speed * 1.943844 : 0.0;
        double course = f->bearing >= 0 ? f->bearing : 0.0;
        n = snprintf(out[k], GN_NMEA_LEN, "$GPRMC,%02d%02d%02d.%02d,A,%s,%s,%.2f,%.1f,%02d%02d%02d,,,A", h, mi, s, cs, la, lo, knots, course, d, mo, y % 100);
        gn_nmea_close(out[k], n, GN_NMEA_LEN); k++;
    }

    int pages = (nsat + 3) / 4;
    for (int pg = 0; pg < pages && k < GN_NMEA_MAX; pg++) {
        n = snprintf(out[k], GN_NMEA_LEN, "$GPGSV,%d,%d,%02d", pages, pg + 1, nsat);
        for (int i = pg * 4; i < nsat && i < pg * 4 + 4; i++)
            n += snprintf(out[k] + n, GN_NMEA_LEN - n, ",%02d,%02d,%03d,%02d", sat[i].prn, (int)sat[i].elev, (int)sat[i].azim, (int)sat[i].snr);
        gn_nmea_close(out[k], n, GN_NMEA_LEN); k++;
    }
    return k;
}

/* the text the manager shows while fixes are being delivered (it starts with "reporting": see GpsBridge.handleStatus) */
static inline void gn_describe(const struct gn_fix *f, int nsat, int used, char *out, size_t cap) {
    snprintf(out, cap, "reporting %.5f, %.5f to the guest's GPS (%d satellites in view, %d used)", f->lat, f->lon, nsat, used);
}

#endif
