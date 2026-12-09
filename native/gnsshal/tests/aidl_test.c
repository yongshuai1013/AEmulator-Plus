/* Host test of gnss_aidl_service.c: gcc, no Android. A fake libbinder_ndk records every transaction the service sends to the
 * framework's callback; the test decodes each against the AIDL (framing, sizes, values), drives the service the way
 * system_server does (setCallback, start, setPositionMode, ...) and plays the host bridge on a unix socket. */
#define _GNU_SOURCE
#define AEMU_HOST_TEST 1
#define GN_SOCKET "/tmp/aemu_gps_aidl_test.sock"
#include <string.h>
#include <math.h>
#include <pthread.h>
int __system_property_get(const char *k, char *v) { if (!strcmp(k, "ro.build.version.sdk")) { strcpy(v, "34"); return 2; } v[0] = 0; return 0; }
#include "../gnss_aidl_service.c"

struct AParcel { uint8_t *d; size_t len, cap, pos; };
struct AIBinder_Class { const char *desc; };
struct AIBinder { const struct AIBinder_Class *cls; void *user; int remote; };
struct AStatus { int code; };

static AParcel *np(void) { AParcel *p = calloc(1, sizeof *p); p->cap = 4096; p->d = calloc(1, p->cap); return p; }
static void need(AParcel *p, size_t n) { while (p->pos + n > p->cap) { p->cap *= 2; p->d = realloc(p->d, p->cap); } }
static void put(AParcel *p, const void *s, size_t n) { need(p, n); memcpy(p->d + p->pos, s, n); p->pos += n; if (p->pos > p->len) p->len = p->pos; }
static int get(const AParcel *cp, void *s, size_t n) { AParcel *p = (AParcel *)cp; if (p->pos + n > p->len) return -1; memcpy(s, p->d + p->pos, n); p->pos += n; return 0; }
static void pad(AParcel *p) { while (p->pos & 3) { uint8_t z = 0; put(p, &z, 1); } }

#define MAXCLS 8
static struct AIBinder_Class classes[MAXCLS]; static int ncls;
AIBinder_Class *AIBinder_Class_define(const char *d, void *(*c)(void *), void (*x)(void *), i32 (*t)(AIBinder *, u32, const AParcel *, AParcel *)) { (void)c; (void)x; (void)t; classes[ncls].desc = d; return &classes[ncls++]; }
AIBinder *AIBinder_new(const AIBinder_Class *c, void *a) { AIBinder *b = calloc(1, sizeof *b); b->cls = c; b->user = on_create(a); return b; }
void AIBinder_markVintfStability(AIBinder *b) { (void)b; }
_Bool AIBinder_associateClass(AIBinder *b, const AIBinder_Class *c) { if (b->cls && strcmp(b->cls->desc, c->desc)) return 0; b->cls = c; return 1; }
i32 AIBinder_prepareTransaction(AIBinder *b, AParcel **in) {
    if (!b->cls) return -22;
    AParcel *p = np(); i32 v = (i32)0x80000000; put(p, &v, 4); v = -1; put(p, &v, 4); v = 0x53595354; put(p, &v, 4);
    const char *d = b->cls->desc; i32 n = (i32)strlen(d); put(p, &n, 4);
    for (i32 i = 0; i < n; i++) { uint16_t c = (uint8_t)d[i]; put(p, &c, 2); }
    uint16_t z = 0; put(p, &z, 2); pad(p); *in = p; return 0;
}
/* recorded transactions to the callback */
struct rec { u32 code, flags; uint8_t *d; size_t len; char desc[64]; };
static struct rec recs[4096]; static int nrec; static int reply_fail;
i32 AIBinder_transact(AIBinder *b, u32 code, AParcel **in, AParcel **out, u32 flags) {
    struct rec *r = &recs[nrec++]; r->code = code; r->flags = flags; r->len = (*in)->len; r->d = malloc(r->len); memcpy(r->d, (*in)->d, r->len);
    strncpy(r->desc, b->cls->desc, sizeof r->desc - 1);
    AParcel_delete(*in); *in = NULL; *out = NULL; return reply_fail ? -32 : 0;
}
static int linked, decs;
void AIBinder_decStrong(AIBinder *b) { (void)b; decs++; }
static void (*death_fn)(void *);
AIBinder_DeathRecipient *AIBinder_DeathRecipient_new(void (*f)(void *)) { death_fn = f; return (AIBinder_DeathRecipient *)1; }
i32 AIBinder_linkToDeath(AIBinder *b, AIBinder_DeathRecipient *r, void *c) { (void)b; (void)r; (void)c; linked++; return 0; }
static char added[128];
i32 AServiceManager_addService(AIBinder *b, const char *n) { (void)b; strcpy(added, n); return 0; }
i32 ABinderProcess_setupPolling(int *fd) { (void)fd; return 0; }
i32 ABinderProcess_handlePolledCommands(void) { return 0; }
void AParcel_delete(AParcel *p) { if (p) { free(p->d); free(p); } }
i32 AParcel_setDataPosition(const AParcel *p, i32 pos) { ((AParcel *)p)->pos = (size_t)pos; return 0; }
i32 AParcel_getDataPosition(const AParcel *p) { return (i32)p->pos; }
i32 AParcel_writeInt32(AParcel *p, i32 v) { put(p, &v, 4); return 0; }
i32 AParcel_writeInt64(AParcel *p, i64 v) { put(p, &v, 8); return 0; }
i32 AParcel_writeFloat(AParcel *p, float v) { put(p, &v, 4); return 0; }
i32 AParcel_writeDouble(AParcel *p, double v) { put(p, &v, 8); return 0; }
i32 AParcel_writeString(AParcel *p, const char *s, i32 n) {
    put(p, &n, 4); if (n < 0) return 0;
    for (i32 i = 0; i < n; i++) { uint16_t c = (uint8_t)s[i]; put(p, &c, 2); }
    uint16_t z = 0; put(p, &z, 2); pad(p); return 0;
}
i32 AParcel_writeStrongBinder(AParcel *p, AIBinder *b) { i32 v = b ? 0x73622a85 : 0; put(p, &v, 4); return 0; }
i32 AParcel_writeStatusHeader(AParcel *p, const AStatus *s) { i32 z = s ? s->code : 0; put(p, &z, 4); return 0; }
i32 AParcel_readInt32(const AParcel *p, i32 *v) { return get(p, v, 4); }
static AIBinder *incoming_cb;
i32 AParcel_readStrongBinder(const AParcel *p, AIBinder **b) { (void)p; *b = incoming_cb; return 0; }
AStatus *AStatus_newOk(void) { return calloc(1, sizeof(AStatus)); }
AStatus *AStatus_fromExceptionCode(i32 c) { AStatus *s = calloc(1, sizeof *s); s->code = c; return s; }
void AStatus_delete(AStatus *s) { free(s); }

static int failures;
#define CHECK(c, ...) do { if (!(c)) { failures++; printf("FAIL line %d: ", __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

/* ---- decoding a recorded transaction ------------------------------------------------------------------------- */
struct rd { const uint8_t *d; size_t len, pos; int err; };
static i32 r32(struct rd *r) { i32 v = 0; if (r->pos + 4 > r->len) { r->err = 1; return 0; } memcpy(&v, r->d + r->pos, 4); r->pos += 4; return v; }
static i64 r64(struct rd *r) { i64 v = 0; if (r->pos + 8 > r->len) { r->err = 1; return 0; } memcpy(&v, r->d + r->pos, 8); r->pos += 8; return v; }
static double rf64(struct rd *r) { double v = 0; if (r->pos + 8 > r->len) { r->err = 1; return 0; } memcpy(&v, r->d + r->pos, 8); r->pos += 8; return v; }
static float rf32(struct rd *r) { float v = 0; if (r->pos + 4 > r->len) { r->err = 1; return 0; } memcpy(&v, r->d + r->pos, 4); r->pos += 4; return v; }
static void rstr(struct rd *r, char *out, size_t cap) {
    i32 n = r32(r); size_t i = 0;
    for (; i < (size_t)n && i + 1 < cap; i++) { uint16_t c; if (r->pos + 2 > r->len) { r->err = 1; break; } memcpy(&c, r->d + r->pos, 2); r->pos += 2; out[i] = (char)c; }
    out[i] = 0; r->pos += 2; r->pos = (r->pos + 3) & ~(size_t)3;
}
static struct rd body(struct rec *t, const char *desc) {
    struct rd r = { t->d, t->len, 0, 0 };
    CHECK(r32(&r) == (i32)0x80000000 && r32(&r) == -1 && r32(&r) == 0x53595354, "header");
    char d[96]; rstr(&r, d, sizeof d);
    CHECK(!strcmp(d, desc) && !strcmp(t->desc, desc), "descriptor %s", d);
    return r;
}
/* a parcelable: [1][size]; the size covers the size field and the fields, so it must land exactly on the end */
static size_t pc_open(struct rd *r, const char *what) {
    i32 nn = r32(r); size_t start = r->pos; i32 size = r32(r);
    CHECK(nn == 1, "%s: not marked non-null", what);
    return start + (size_t)size;
}
static void pc_close(struct rd *r, size_t end, const char *what) { CHECK(r->pos == end, "%s: size says end at %zu, fields end at %zu", what, end, r->pos); }

static int count_code(u32 code, int from) { int n = 0; for (int i = from; i < nrec; i++) n += recs[i].code == code; return n; }
static struct rec *last_code(u32 code) { for (int i = nrec - 1; i >= 0; i--) if (recs[i].code == code) return &recs[i]; return NULL; }

/* ---- the fake host --------------------------------------------------------------------------------------- */
static int srv = -1, cli = -1;
static volatile int hello_ok; static char last_status[256]; static volatile int last_state = -1;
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
    (void)a; cli = accept(srv, 0, 0); uint8_t h[4];
    while (rd_full(cli, h, 4) == 0) {
        uint32_t len = gn_get32(h); uint8_t bd[1024];
        if (len < 5 || len > sizeof bd || rd_full(cli, bd, len)) break;
        uint8_t op = bd[0]; uint32_t id = gn_get32(bd + 1);
        if (op == GN_OP_HELLO) { hello_ok = !memcmp(bd + 5, "GPS1", 4) && bd[9] == 1; uint8_t r[6] = { 0, 0, 0, 0, 1, 1 }; host_send(GN_OP_RESP, id, r, 6); host_fix(37.4220, -122.0841, 5.0, 10.0f, -1.0f, -1.0f); }
        else if (op == GN_OP_STATUS) { uint16_t n = (uint16_t)(bd[6] | (bd[7] << 8)); pthread_mutex_lock(&mu); last_state = bd[5]; memcpy(last_status, bd + 8, n); last_status[n] = 0; pthread_mutex_unlock(&mu); uint8_t r[4] = { 0 }; host_send(GN_OP_RESP, id, r, 4); }
    }
    return 0;
}

/* run the service's loop body for ms milliseconds, as main() does */
static void run(int ms) {
    int64_t end = gn_mono_ms() + ms;
    while (gn_mono_ms() < end) {
        gn_ensure(&G);
        struct pollfd f = { G.fd, 1, 0 };
        if (G.fd >= 0) { if (poll(&f, 1, 20) > 0 && (f.revents & 25)) gn_readable(&G); } else usleep(20000);
        tick(gn_mono_ms());
    }
}
static AParcel *in_parcel(void) { AParcel *p = np(); AParcel_setDataPosition(p, 0); return p; }
static void rewind_p(AParcel *p) { p->pos = 0; }
static i32 call(u32 code, AParcel *in, AParcel *out) { rewind_p(in); return on_transact(NULL, code, in, out); }

int main(void) {
    setvbuf(stdout, 0, _IOLBF, 0);
    unlink(GN_SOCKET);
    srv = socket(AF_UNIX, SOCK_STREAM, 0);
    struct sockaddr_un a = { .sun_family = AF_UNIX }; strcpy(a.sun_path, GN_SOCKET);
    if (bind(srv, (struct sockaddr *)&a, sizeof a) || listen(srv, 1)) { perror("bind"); return 2; }
    pthread_t ht; pthread_create(&ht, 0, host_thread, 0);

    svc_init();
    CHECK(svc_register() && !strcmp(added, "android.hardware.gnss.IGnss/default"), "registration name %s", added);
    CHECK(ncls == 2 && !strcmp(classes[0].desc, "android.hardware.gnss.IGnss") && !strcmp(classes[1].desc, "android.hardware.gnss.IGnssCallback"), "classes");

    /* meta transactions */
    AParcel *out = np(), *in = in_parcel(); struct rd r;
    CHECK(call(0x00ffffff, in, out) == 0, "version call"); rewind_p(out); r = (struct rd){ out->d, out->len, 0, 0 };
    CHECK(r32(&r) == 0 && r32(&r) == 2, "interface version is 2");
    AParcel_delete(out); out = np(); CHECK(call(0x00fffffe, in, out) == 0, "hash call"); rewind_p(out);
    r = (struct rd){ out->d, out->len, 0, 0 }; char hs[64]; CHECK(r32(&r) == 0, "hash status"); rstr(&r, hs, sizeof hs); CHECK(!strcmp(hs, IFACE_HASH), "hash %s", hs);
    AParcel_delete(out); out = np(); CHECK(call(RQ_LAST + 1, in, out) == STATUS_UNKNOWN_TRANSACTION, "unknown code");
    AParcel_delete(out);

    /* before a callback exists nothing is sent, and start only marks the receiver */
    out = np(); call(RQ_start, in, out); AParcel_delete(out); run(300);
    CHECK(nrec == 0, "nothing sent without a callback (%d)", nrec);
    out = np(); call(RQ_stop, in, out); AParcel_delete(out);

    /* setCallback: reply, capabilities, system info */
    incoming_cb = calloc(1, sizeof(AIBinder)); incoming_cb->remote = 1; incoming_cb->cls = NULL;
    out = np(); CHECK(call(RQ_setCallback, in, out) == 0, "setCallback");
    rewind_p(out); r = (struct rd){ out->d, out->len, 0, 0 }; CHECK(r32(&r) == 0 && r.pos == out->len, "setCallback reply is a bare OK status"); AParcel_delete(out);
    CHECK(linked == 1 && incoming_cb->cls && !strcmp(incoming_cb->cls->desc, "android.hardware.gnss.IGnssCallback"), "callback bound to IGnssCallback");
    CHECK(nrec == 2 && recs[0].code == CB_setCapabilities && recs[1].code == CB_systemInfo && recs[0].flags == 0, "setCallback callbacks (%d)", nrec);
    r = body(&recs[0], ICB_DESC); CHECK(r32(&r) == CAPABILITY_SCHEDULING && r.pos == recs[0].len, "capabilities");
    r = body(&recs[1], ICB_DESC); { size_t end = pc_open(&r, "GnssSystemInfo"); CHECK(r32(&r) == 2024, "year"); char nm[64]; rstr(&r, nm, sizeof nm); CHECK(!strncmp(nm, "AEmulator Plus", 14), "name %s", nm); pc_close(&r, end, "GnssSystemInfo"); CHECK(r.pos == recs[1].len && !r.err, "system info length"); }

    /* extensions */
    out = np(); call(RQ_getExtensionGnssConfiguration, in, out); CHECK(out->len == 4 && ((i32 *)out->d)[0] == EX_UNSUPPORTED_OPERATION, "non-nullable extension is unsupported"); AParcel_delete(out);
    out = np(); call(RQ_getExtensionGnssBatching, in, out); CHECK(out->len == 4 && ((i32 *)out->d)[0] == EX_UNSUPPORTED_OPERATION, "nullable extension is unsupported, not a null binder"); AParcel_delete(out);
    out = np(); call(RQ_getExtensionPsds, in, out); CHECK(out->len == 4 && ((i32 *)out->d)[0] == EX_UNSUPPORTED_OPERATION, "PSDS is unsupported (a null binder crashed system_server)"); AParcel_delete(out);

    /* start: status, satellites, location, NMEA, with the host's position */
    for (int i = 0; i < 200 && !hello_ok; i++) usleep(10000);
    CHECK(hello_ok, "host link up");
    int base = nrec;
    out = np(); call(RQ_start, in, out); AParcel_delete(out);
    run(1500);
    CHECK(count_code(CB_location, base) >= 1 && count_code(CB_svStatus, base) >= 1 && count_code(CB_nmea, base) >= 5, "callbacks: loc %d sv %d nmea %d", count_code(CB_location, base), count_code(CB_svStatus, base), count_code(CB_nmea, base));
    CHECK(recs[base].code == CB_status && recs[base + 1].code == CB_status, "status first");
    r = body(&recs[base], ICB_DESC); CHECK(r32(&r) == 3, "ENGINE_ON"); r = body(&recs[base + 1], ICB_DESC); CHECK(r32(&r) == 1, "SESSION_BEGIN");
    for (int i = base; i < nrec; i++) CHECK(recs[i].flags == 0, "callbacks are synchronous");

    struct rec *l = last_code(CB_location); r = body(l, ICB_DESC);
    { size_t end = pc_open(&r, "GnssLocation");
      i32 flags = r32(&r); double lat = rf64(&r), lon = rf64(&r), alt = rf64(&r), spd = rf64(&r), brg = rf64(&r), hacc = rf64(&r); rf64(&r); rf64(&r); rf64(&r);
      i64 ts = r64(&r); (void)spd; (void)brg;
      CHECK(flags == (1 | 2 | 16), "location flags %d", flags);
      CHECK(fabs(lat - 37.4220) < 1e-9 && fabs(lon + 122.0841) < 1e-9 && alt == 5.0 && hacc == 10.0, "location values");
      CHECK(llabs(ts - (i64)time(0) * 1000) < 3000, "timestamp");
      size_t eend = pc_open(&r, "ElapsedRealtime"); i32 ef = r32(&r); i64 ens = r64(&r); rf64(&r); pc_close(&r, eend, "ElapsedRealtime");
      CHECK(ef == 1 && ens > 0, "elapsed realtime %d %lld", ef, (long long)ens);
      pc_close(&r, end, "GnssLocation"); CHECK(r.pos == l->len && !r.err, "location parcel has no stray bytes"); }

    struct rec *s = last_code(CB_svStatus); r = body(s, ICB_DESC);
    { i32 n = r32(&r); CHECK(n >= 6 && n <= GN_NSAT, "satellites %d", n); int used = 0;
      for (i32 i = 0; i < n; i++) { size_t end = pc_open(&r, "GnssSvInfo"); i32 svid = r32(&r), con = r32(&r); float cn0 = rf32(&r), bb = rf32(&r), el = rf32(&r), az = rf32(&r); i64 fq = r64(&r); i32 fl = r32(&r);
        CHECK(svid >= 1 && svid <= 32 && con == 1 && cn0 > 10 && cn0 < 60 && bb < cn0 && el >= 0 && el <= 90 && az >= 0 && az < 360 && fq == 1575420000LL && (fl & 11) == 11, "sv %d fields", i);
        used += (fl & 4) != 0; pc_close(&r, end, "GnssSvInfo"); }
      CHECK(used >= 4 && used <= 9 && r.pos == s->len && !r.err, "used %d, length", used); }

    int nm_ok = 0, gga = 0;
    for (int i = base; i < nrec; i++) if (recs[i].code == CB_nmea) {
        r = body(&recs[i], ICB_DESC); i64 ts = r64(&r); char line[200]; rstr(&r, line, sizeof line); (void)ts;
        uint8_t cs = 0; const char *p = line + 1; while (*p && *p != 0x2a) cs ^= (uint8_t)*p++; unsigned want = 0; sscanf(p + 1, "%2x", &want);
        nm_ok += line[0] == 0x24 && want == cs && !strcmp(p + 3, "\r\n"); gga += !strncmp(line, "$GPGGA", 6); CHECK(r.pos == recs[i].len, "nmea length");
    }
    CHECK(nm_ok == count_code(CB_nmea, base) && gga >= 1, "NMEA sentences valid %d of %d, GGA %d", nm_ok, count_code(CB_nmea, base), gga);
    for (int i = 0; i < 100 && !(last_state == GN_ST_ACTIVE && !strncmp(last_status, "reporting", 9)); i++) usleep(20000);
    CHECK(last_state == GN_ST_ACTIVE && !strncmp(last_status, "reporting 37.42200, -122.08410", 30), "host status \"%s\"", last_status);

    /* moving fix: speed and bearing flags */
    host_fix(48.8566, 2.3522, NAN, 5.0f, 13.9f, 90.0f); run(1400);
    l = last_code(CB_location); r = body(l, ICB_DESC); pc_open(&r, "GnssLocation"); { i32 flags = r32(&r); double lat = rf64(&r); rf64(&r); rf64(&r); double spd = rf64(&r), brg = rf64(&r);
      CHECK(flags == (1 | 4 | 8 | 16) && fabs(lat - 48.8566) < 1e-9 && fabs(spd - 13.9) < 1e-4 && brg == 90.0, "moving fix flags %d lat %f speed %f bearing %f", flags, lat, spd, brg); }

    /* switches: no satellites / NMEA when the framework stops them */
    base = nrec; out = np(); call(RQ_stopSvStatus, in, out); AParcel_delete(out); out = np(); call(RQ_stopNmea, in, out); AParcel_delete(out); run(1500);
    CHECK(count_code(CB_svStatus, base) == 0 && count_code(CB_nmea, base) == 0 && count_code(CB_location, base) >= 1, "stopSvStatus/stopNmea: sv %d nmea %d loc %d", count_code(CB_svStatus, base), count_code(CB_nmea, base), count_code(CB_location, base));
    out = np(); call(RQ_startSvStatus, in, out); AParcel_delete(out); out = np(); call(RQ_startNmea, in, out); AParcel_delete(out);

    /* GPS signal off: empty satellite list, no location */
    uint8_t off = 0, on = 1; host_send(GN_EV_SIGNAL, 0, &off, 1); run(1200); base = nrec; run(2500);
    CHECK(count_code(CB_location, base) == 0 && count_code(CB_nmea, base) == 0 && count_code(CB_svStatus, base) >= 1, "signal off: loc %d nmea %d sv %d", count_code(CB_location, base), count_code(CB_nmea, base), count_code(CB_svStatus, base));
    r = body(last_code(CB_svStatus), ICB_DESC); CHECK(r32(&r) == 0, "empty satellite list");
    host_send(GN_EV_SIGNAL, 0, &on, 1); run(1800); CHECK(count_code(CB_location, base) >= 1, "signal back");

    /* setPositionMode: PositionModeOptions with a 3 s interval */
    in = in_parcel(); { i32 o = obj_begin(in); w_i32(in, 0); w_i32(in, 0); w_i32(in, 3000); w_i32(in, 0); w_i32(in, 0); w_i32(in, 0); pc_end(in, o); }
    out = np(); CHECK(call(RQ_setPositionMode, in, out) == 0 && g_interval == 3000, "interval %u", g_interval); AParcel_delete(out); AParcel_delete(in); in = in_parcel();
    run(1200); base = nrec; run(6500);
    CHECK(count_code(CB_location, base) >= 1 && count_code(CB_location, base) <= 3, "3 s interval gave %d locations in 6.5 s", count_code(CB_location, base));
    g_interval = 1000; g_next = 0;

    /* stop: session end, then silence */
    base = nrec; out = np(); call(RQ_stop, in, out); AParcel_delete(out); run(800);
    CHECK(recs[base].code == CB_status && recs[base + 1].code == CB_status, "stop statuses");
    r = body(&recs[base], ICB_DESC); CHECK(r32(&r) == 2, "SESSION_END"); r = body(&recs[base + 1], ICB_DESC); CHECK(r32(&r) == 4, "ENGINE_OFF");
    base = nrec; run(1500); CHECK(nrec == base, "silent after stop (%d)", nrec - base);

    /* a second start works, a dead callback ends the session and a new setCallback reconnects */
    out = np(); call(RQ_start, in, out); AParcel_delete(out); run(1200); CHECK(count_code(CB_location, base) >= 1, "restart");
    reply_fail = 1; run(1200); reply_fail = 0; CHECK(g_cb == NULL, "dead callback dropped");
    base = nrec; run(1200); CHECK(nrec == base, "no callbacks without a peer");
    incoming_cb = calloc(1, sizeof(AIBinder)); incoming_cb->remote = 1;
    out = np(); call(RQ_setCallback, in, out); AParcel_delete(out); run(1500); CHECK(count_code(CB_location, base) >= 1, "location after reconnect");
    out = np(); call(RQ_close, in, out); AParcel_delete(out); CHECK(g_cb == NULL && !g_started, "close");

    shutdown(cli, SHUT_RDWR); close(cli); unlink(GN_SOCKET);
    printf(failures ? "FAILED (%d)\n" : "all checks passed\n", failures);
    return failures != 0;
}
