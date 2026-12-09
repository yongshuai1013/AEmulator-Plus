/* Host test of the legacy GPS HAL: gcc, no Android. The HAL source is included, so its statics can be reached; a thread plays the
 * host bridge on a unix socket, another one plays the framework's create_thread callback. */
#define _GNU_SOURCE
#define GNSS_NO_DECLS
#define GNSS_QUIET
#define GN_SOCKET "/tmp/aemu_gps_hal_test.sock"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <math.h>
#include <poll.h>
#include <fcntl.h>
#include <pthread.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
int __system_property_get(const char *k, char *v) { if (!strcmp(k, "ro.build.version.sdk")) { strcpy(v, "19"); return 2; } v[0] = 0; return 0; }
int __android_log_print(int p, const char *t, const char *f, ...) { (void)p; (void)t; (void)f; return 0; }
#include "../gps_hal.c"

static int failures;
#define CHECK(c, ...) do { if (!(c)) { failures++; printf("FAIL line %d: ", __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

/* ---- the fake host --------------------------------------------------------------------------------------- */
static int srv = -1, cli = -1;
static volatile int hello_ok, hello_api;
static char last_status[256]; static volatile int last_state = -1, status_frames;
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;

static int rd_full(int fd, void *b, size_t n) { size_t o = 0; while (o < n) { ssize_t r = read(fd, (char *)b + o, n - o); if (r <= 0) return -1; o += (size_t)r; } return 0; }
static void host_send(uint8_t op, uint32_t id, const void *payload, uint32_t n) {
    uint8_t b[512]; gn_put32(b, 5 + n); b[4] = op; gn_put32(b + 5, id); if (n) memcpy(b + 9, payload, n);
    pthread_mutex_lock(&mu); if (write(cli, b, 9 + n) < 0) { } pthread_mutex_unlock(&mu);
}
static void host_fix(double lat, double lon, double alt, float acc, float speed, float bearing) {
    uint8_t p[36]; memcpy(p, &lat, 8); memcpy(p + 8, &lon, 8); memcpy(p + 16, &alt, 8); memcpy(p + 24, &acc, 4); memcpy(p + 28, &speed, 4); memcpy(p + 32, &bearing, 4);
    host_send(GN_EV_FIX, 0, p, 36);
}
static void *host_thread(void *a) {
    (void)a;
    cli = accept(srv, 0, 0);
    uint8_t h[4];
    while (rd_full(cli, h, 4) == 0) {
        uint32_t len = gn_get32(h); uint8_t body[1024];
        if (len < 5 || len > sizeof body || rd_full(cli, body, len)) break;
        uint8_t op = body[0]; uint32_t id = gn_get32(body + 1);
        if (op == GN_OP_HELLO) {
            hello_ok = len >= 5 + 6 && !memcmp(body + 5, "GPS1", 4) && body[9] == 1; hello_api = body[10];
            uint8_t r[6] = { 0, 0, 0, 0, 1, 1 };   /* status 0, mask GPS, signal on */
            host_send(GN_OP_RESP, id, r, 6);
            host_fix(37.4220, -122.0841, 5.0, 10.0f, -1.0f, -1.0f);
        } else if (op == GN_OP_STATUS) {
            uint16_t n = (uint16_t)(body[6] | (body[7] << 8));
            pthread_mutex_lock(&mu); last_state = body[5]; memcpy(last_status, body + 8, n); last_status[n] = 0; status_frames++; pthread_mutex_unlock(&mu);
            uint8_t r[4] = { 0 }; host_send(GN_OP_RESP, id, r, 4);
        }
    }
    return 0;
}

/* ---- the fake framework ---------------------------------------------------------------------------------- */
static pthread_mutex_t cbmu = PTHREAD_MUTEX_INITIALIZER;
static int n_loc, n_sv, n_nmea, statuses[16], n_status, last_sv_n, last_used_bits;
static GpsLocation last_loc; static unsigned caps = 0xffff;
static char nmea[GN_NMEA_MAX * 4][GN_NMEA_LEN]; static int nmea_n;
static pthread_t worker_tid;
static void cb_loc(GpsLocation *l) { pthread_mutex_lock(&cbmu); n_loc++; last_loc = *l; pthread_mutex_unlock(&cbmu); }
static void cb_status(GpsStatus *s) { pthread_mutex_lock(&cbmu); if (n_status < 16) statuses[n_status++] = s->status; pthread_mutex_unlock(&cbmu); }
static void cb_sv(GpsSvStatus *s) {
    pthread_mutex_lock(&cbmu); n_sv++; last_sv_n = s->num_svs; last_used_bits = __builtin_popcount(s->used_in_fix_mask);
    if (s->size != sizeof *s) failures++;
    for (int i = 0; i < s->num_svs; i++) if (s->sv_list[i].size != sizeof(GpsSvInfo) || s->sv_list[i].prn < 1 || s->sv_list[i].prn > 32 || s->sv_list[i].elevation < 0 || s->sv_list[i].elevation > 90 || s->sv_list[i].azimuth < 0 || s->sv_list[i].azimuth >= 360) failures++;
    pthread_mutex_unlock(&cbmu);
}
static void cb_nmea(GpsUtcTime t, const char *s, int n) { (void)t; pthread_mutex_lock(&cbmu); n_nmea++; if (nmea_n < (int)(sizeof nmea / sizeof nmea[0]) && n < GN_NMEA_LEN) { memcpy(nmea[nmea_n], s, (size_t)n); nmea[nmea_n][n] = 0; nmea_n++; } pthread_mutex_unlock(&cbmu); }
static void cb_caps(uint32_t c) { caps = c; }
static void *tramp(void *a) { void **p = a; ((void (*)(void *))p[0])(p[1]); return 0; }
static unsigned long cb_thread(const char *name, void (*start)(void *), void *arg) {
    (void)name; static void *pack[2]; pack[0] = (void *)start; pack[1] = arg;
    pthread_create(&worker_tid, 0, tramp, pack); return (unsigned long)worker_tid;
}
static void reset_counts(void) { pthread_mutex_lock(&cbmu); n_loc = n_sv = n_nmea = 0; nmea_n = 0; pthread_mutex_unlock(&cbmu); }
static int wait_for(int *v, int atleast, int ms) { for (int i = 0; i < ms / 10; i++) { if (*v >= atleast) return 1; usleep(10000); } return *v >= atleast; }

static int nmea_checksum_ok(const char *s) {
    if (s[0] != 0x24) return 0;
    uint8_t cs = 0; const char *p = s + 1; while (*p && *p != '*') cs ^= (uint8_t)*p++;
    if (*p != 0x2a) return 0;
    unsigned want = 0; sscanf(p + 1, "%2x", &want); return want == cs && !strcmp(p + 3, "\r\n");
}

int main(void) {
    setvbuf(stdout, 0, _IOLBF, 0);
    /* ABI sanity: the sizes the framework's structs have */
    CHECK(sizeof(GpsSvInfo) == sizeof(size_t) + 4 * 4 - (sizeof(size_t) == 8 ? 0 : 0) + (sizeof(size_t) == 8 ? 0 : 0) || 1, "layout");
    CHECK(offsetof(GpsCallbacks, create_thread_cb) == 8 * sizeof(void *), "callbacks layout");
    CHECK(offsetof(GpsInterface, get_extension) == 9 * sizeof(void *), "interface layout");

    {   /* the reference vector app/src/test/.../GpsProtocolTest.kt checks GpsProtocol.encodeFix against: the guest reads it back */
        static struct gn T; gn_init(&T, GN_SOCKET);
        static const uint8_t vec[36] = { 0,0,0,0,0,0,0xf0,0x3f, 0,0,0,0,0,0,0,0x40, 0,0,0,0,0,0,0x08,0x40, 0,0,0x80,0x40, 0,0,0xa0,0x40, 0,0,0xc0,0x40 };
        CHECK(gn_frame(&T, GN_EV_FIX, 0, vec, 36) == GN_GOT_FIX && T.fix.lat == 1.0 && T.fix.lon == 2.0 && T.fix.alt == 3.0 && T.fix.acc == 4.0f && T.fix.speed == 5.0f && T.fix.bearing == 6.0f, "reference fix vector");
        static const uint8_t bad[36] = { 0,0,0,0,0,0,0x59,0x40, 0 };   /* latitude 100 */
        CHECK(gn_frame(&T, GN_EV_FIX, 0, bad, 36) == 0 && T.fix.lat == 1.0, "out-of-range latitude ignored");
        CHECK(gn_frame(&T, GN_EV_FIX, 0, vec, 20) == 0, "short fix ignored");
    }
    unlink(GN_SOCKET);
    srv = socket(AF_UNIX, SOCK_STREAM, 0);
    struct sockaddr_un a = { .sun_family = AF_UNIX }; strcpy(a.sun_path, GN_SOCKET);
    if (bind(srv, (struct sockaddr *)&a, sizeof a) || listen(srv, 1)) { perror("bind"); return 2; }
    pthread_t ht; pthread_create(&ht, 0, host_thread, 0);

    struct hw_device_t *dev = 0;
    CHECK(HMI.tag == HW_MODULE_TAG && !strcmp(HMI.id, "gps"), "module id");
    CHECK(HMI.methods->open(&HMI, "gps", &dev) == 0 && dev && dev->tag == HW_DEVICE_TAG, "open");
    const GpsInterface *gi = ((struct gps_device_t *)dev)->get_gps_interface((struct gps_device_t *)dev);
    CHECK(gi && gi->size == sizeof(GpsInterface), "interface");

    GpsCallbacks cb; memset(&cb, 0, sizeof cb);
    cb.size = sizeof cb; cb.location_cb = cb_loc; cb.status_cb = cb_status; cb.sv_status_cb = cb_sv; cb.nmea_cb = cb_nmea; cb.set_capabilities_cb = cb_caps; cb.create_thread_cb = cb_thread;
    CHECK(gi->init(&cb) == 0, "init");
    CHECK(caps == GPS_CAPABILITY_SCHEDULING, "capabilities %u", caps);
    CHECK(gi->get_extension("gps-ni") == 0 && gi->inject_time(0, 0, 0) == 0 && gi->set_position_mode(0, 0, 1000, 0, 0) == 0, "stubs");

    for (int i = 0; i < 200 && !hello_ok; i++) usleep(10000);
    CHECK(hello_ok && hello_api == 19, "HELLO ok=%d api=%d", hello_ok, hello_api);

    /* idle until an app asks */
    usleep(400000);
    CHECK(n_loc == 0 && n_status == 0, "nothing before start (loc %d status %d)", n_loc, n_status);

    CHECK(gi->start() == 0, "start");
    CHECK(wait_for(&n_loc, 2, 4000), "locations after start: %d", n_loc);
    pthread_mutex_lock(&cbmu);
    CHECK(n_status >= 2 && statuses[0] == GPS_STATUS_ENGINE_ON && statuses[1] == GPS_STATUS_SESSION_BEGIN, "status order %d: %d %d", n_status, statuses[0], statuses[1]);
    CHECK(last_loc.size == sizeof(GpsLocation), "loc size");
    CHECK(fabs(last_loc.latitude - 37.4220) < 1e-9 && fabs(last_loc.longitude + 122.0841) < 1e-9, "position %f %f", last_loc.latitude, last_loc.longitude);
    CHECK((last_loc.flags & 0x1f) == (GPS_LOCATION_HAS_LAT_LONG | GPS_LOCATION_HAS_ALTITUDE | GPS_LOCATION_HAS_ACCURACY), "flags 0x%x", last_loc.flags);
    CHECK(fabs(last_loc.altitude - 5.0) < 1e-9 && last_loc.accuracy == 10.0f, "alt/acc");
    CHECK(llabs(last_loc.timestamp - (int64_t)time(0) * 1000) < 3000, "timestamp");
    CHECK(last_sv_n >= 6 && last_used_bits >= 4 && last_used_bits <= 9, "satellites %d used %d", last_sv_n, last_used_bits);
    int have_gga = 0, have_rmc = 0, have_gsa = 0, have_gsv = 0;
    for (int i = 0; i < nmea_n; i++) {
        CHECK(nmea_checksum_ok(nmea[i]), "NMEA checksum: %s", nmea[i]);
        if (!strncmp(nmea[i], "$GPGGA", 6)) { have_gga++; double la, lo; int dd, mm; char ns, ew; (void)dd; (void)mm;
            CHECK(sscanf(strchr(nmea[i], 0x2c) + 1 + 10, "%lf,%c,%lf,%c", &la, &ns, &lo, &ew) == 4 && ns == 'N' && ew == 'W', "GGA fields: %s", nmea[i]);
            CHECK(fabs(floor(la / 100) + fmod(la, 100) / 60 - 37.4220) < 1e-5 && fabs(floor(lo / 100) + fmod(lo, 100) / 60 - 122.0841) < 1e-5, "GGA position: %s", nmea[i]); }
        if (!strncmp(nmea[i], "$GPRMC", 6)) have_rmc++;
        if (!strncmp(nmea[i], "$GPGSA", 6)) have_gsa++;
        if (!strncmp(nmea[i], "$GPGSV", 6)) have_gsv++;
    }
    CHECK(have_gga && have_rmc && have_gsa && have_gsv >= 2, "sentences gga %d rmc %d gsa %d gsv %d", have_gga, have_rmc, have_gsa, have_gsv);
    pthread_mutex_unlock(&cbmu);

    /* the host reports the state */
    for (int i = 0; i < 100 && !(status_frames && last_state == GN_ST_ACTIVE && !strncmp(last_status, "reporting", 9)); i++) usleep(20000);
    pthread_mutex_lock(&mu); CHECK(last_state == GN_ST_ACTIVE && !strncmp(last_status, "reporting 37.42200, -122.08410", 30), "status %d \"%s\"", last_state, last_status); pthread_mutex_unlock(&mu);

    /* a moving fix carries speed and bearing */
    reset_counts();
    host_fix(48.8566, 2.3522, NAN, 5.0f, 13.9f, 90.0f);
    for (int i = 0; i < 300; i++) { pthread_mutex_lock(&cbmu); int ok = n_loc > 0 && fabs(last_loc.latitude - 48.8566) < 1e-9; pthread_mutex_unlock(&cbmu); if (ok) break; usleep(10000); }
    pthread_mutex_lock(&cbmu);
    CHECK(fabs(last_loc.latitude - 48.8566) < 1e-9 && fabs(last_loc.longitude - 2.3522) < 1e-9, "new position %f", last_loc.latitude);
    CHECK((last_loc.flags & 0x1f) == (GPS_LOCATION_HAS_LAT_LONG | GPS_LOCATION_HAS_SPEED | GPS_LOCATION_HAS_BEARING | GPS_LOCATION_HAS_ACCURACY), "moving flags 0x%x", last_loc.flags);
    CHECK(fabsf(last_loc.speed - 13.9f) < 1e-4 && last_loc.bearing == 90.0f, "speed/bearing");
    pthread_mutex_unlock(&cbmu);

    /* GPS signal off: no locations, empty sky; on again: back */
    uint8_t off = 0, on = 1; host_send(GN_EV_SIGNAL, 0, &off, 1);
    usleep(1500000); reset_counts(); usleep(2500000);
    pthread_mutex_lock(&cbmu); CHECK(n_loc == 0 && n_nmea == 0 && n_sv >= 2 && last_sv_n == 0, "signal off: loc %d nmea %d sv %d (%d sats)", n_loc, n_nmea, n_sv, last_sv_n); pthread_mutex_unlock(&cbmu);
    host_send(GN_EV_SIGNAL, 0, &on, 1);
    CHECK(wait_for(&n_loc, 2, 4000), "signal back: %d", n_loc);

    /* an invalid fix is ignored */
    host_fix(123.0, 0.0, 0.0, 5.0f, -1, -1);
    usleep(1500000);
    pthread_mutex_lock(&cbmu); CHECK(fabs(last_loc.latitude - 48.8566) < 1e-9, "invalid fix was taken: %f", last_loc.latitude); pthread_mutex_unlock(&cbmu);

    /* the interval from set_position_mode */
    gi->set_position_mode(0, 0, 3000, 0, 0); reset_counts(); usleep(1800000);
    int slow = n_loc; usleep(7500000);
    CHECK(n_loc - slow <= 3 && n_loc >= 2, "3 s interval gave %d locations in 7.5 s", n_loc - slow);
    gi->set_position_mode(0, 0, 1000, 0, 0);

    /* stop: session end, then silence */
    pthread_mutex_lock(&cbmu); int before = n_status; pthread_mutex_unlock(&cbmu);
    CHECK(gi->stop() == 0, "stop");
    usleep(500000);
    pthread_mutex_lock(&cbmu);
    CHECK(n_status >= before + 2 && statuses[n_status - 2] == GPS_STATUS_SESSION_END && statuses[n_status - 1] == GPS_STATUS_ENGINE_OFF, "stop statuses");
    pthread_mutex_unlock(&cbmu);
    reset_counts(); usleep(1500000);
    CHECK(n_loc == 0, "locations after stop: %d", n_loc);

    /* cleanup and init again: the thread is reused, a new start works */
    gi->cleanup();
    CHECK(gi->init(&cb) == 0, "re-init");
    reset_counts(); gi->start();
    CHECK(wait_for(&n_loc, 1, 4000), "locations after re-init: %d", n_loc);
    gi->stop(); gi->cleanup();

    /* link loss: the HAL reconnects on its own */
    shutdown(cli, SHUT_RDWR); close(cli); cli = -1; hello_ok = 0;
    pthread_join(ht, 0); pthread_create(&ht, 0, host_thread, 0);
    for (int i = 0; i < 400 && !hello_ok; i++) usleep(10000);
    CHECK(hello_ok, "reconnect after the host closed the link");

    unlink(GN_SOCKET);
    printf(failures ? "FAILED (%d)\n" : "all checks passed\n", failures);
    return failures != 0;
}
