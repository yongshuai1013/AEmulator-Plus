/* Host test of gnss_hidl_service.c with a fake hwbinder kernel: no Android, no threads. The service's libc calls (open, ioctl,
 * poll, socket, read, send ...) are answered by this file: it plays hwservicemanager, the framework's IGnssCallback and the host
 * bridge, captures every transaction the service sends (with its scatter-gather buffers, checking the parent pointers the way the
 * driver does) and decodes it against the .hal layouts. No system headers: the service declares its own libc. */
#include <stdint.h>
#include <stddef.h>
#include <stdarg.h>
#define AEMU_HOST_TEST 1
#define GNSS_QUIET
#include "../gnss_hidl_service.c"

extern int printf(const char *, ...);
extern void *calloc(size_t, size_t);
extern void *malloc(size_t);
extern void free(void *);
extern int setvbuf(void *, char *, int, size_t);
extern void *stdout;
extern int nanosleep(const void *, void *);
extern long time(long *);
extern double fabs(double);
extern int sscanf(const char *, const char *, ...);

static int failures;
#define CHECK(c, ...) do { if (!(c)) { failures++; printf("FAIL line %d: ", __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

int __system_property_get(const char *k, char *v) { if (!strncmp(k, "ro.build.version.sdk", 20)) { memcpy(v, "30", 3); return 2; } v[0] = 0; return 0; }
int __android_log_print(int p, const char *t, const char *f, ...) { (void)p; (void)t; (void)f; return 0; }

/* ---- captured transactions ----------------------------------------------------------------------------------- */
#define MAXO 12
struct txn {
    int reply, sg;
    u32 target, code, flags;
    u8 data[1024]; size_t dl;
    u64 offs[MAXO]; size_t no;
    u8 *buf[MAXO]; u64 len[MAXO]; i64 parent[MAXO]; u64 poff[MAXO]; int isptr[MAXO];
    u64 buffers_size;
};
static struct txn txns[2048]; static int ntx;
static int cnt_incref, cnt_acquire, cnt_release, cnt_decref, cnt_clear, cnt_death, cnt_dead_done, cnt_enter;

/* ---- the fake kernel ----------------------------------------------------------------------------------------- */
#define HWFD 5
#define LINKFD 7
static u8 inq[1 << 16]; static size_t inq_len;
static u8 pool[1 << 20]; static size_t pool_p;
static int cb_handle = 42, fail_replies;
static void q(const void *b, size_t n) { memcpy(inq + inq_len, b, n); inq_len += n; }
static void q_cmd(u32 cmd, const void *payload, size_t n) { q(&cmd, 4); if (n) q(payload, n); }
static u8 *pool_alloc(size_t n) { n = (n + 15) & ~(size_t)15; u8 *p = pool + pool_p; pool_p += n; if (pool_p > sizeof pool) pool_p = 0; memset(p, 0, n); return p; }
static void q_reply(const void *data, size_t n) {
    struct btd tr; memset(&tr, 0, sizeof tr);
    u8 *b = pool_alloc(n + 8); memcpy(b, data, n);
    tr.data_size = n; tr.buffer = (u64)(uptr)b; tr.offsets = (u64)(uptr)b;
    q_cmd(BR_REPLY, &tr, sizeof tr);
}

static void capture(u32 cmd, const u8 *p, size_t sz) {
    struct txn *t = &txns[ntx];
    memset(t, 0, sizeof *t);
    struct btd tr; memcpy(&tr, p, sizeof tr);
    t->reply = cmd == BC_REPLY || cmd == BC_REPLY_SG; t->sg = cmd == BC_TRANSACTION_SG || cmd == BC_REPLY_SG;
    t->target = (u32)tr.target; t->code = tr.code; t->flags = tr.flags;
    if (t->sg) memcpy(&t->buffers_size, p + sizeof tr, 8);
    (void)sz;
    if (tr.flags & TF_STATUS_CODE) { t->dl = 4; memcpy(t->data, (const void *)(uptr)tr.buffer, 4); ntx++; return; }
    t->dl = (size_t)tr.data_size; if (t->dl > sizeof t->data) { failures++; t->dl = sizeof t->data; }
    memcpy(t->data, (const void *)(uptr)tr.buffer, t->dl);
    t->no = (size_t)(tr.offsets_size / 8); if (t->no > MAXO) { failures++; t->no = MAXO; }
    memcpy(t->offs, (const void *)(uptr)tr.offsets, t->no * 8);
    u64 sum = 0;
    for (size_t i = 0; i < t->no; i++) {
        struct bbo b; memcpy(&b, t->data + t->offs[i], sizeof b);
        if (b.type == T_PTR) {
            t->isptr[i] = 1; t->len[i] = b.length; t->parent[i] = (b.flags & 1) ? (i64)b.parent : -1; t->poff[i] = b.parent_offset;
            t->buf[i] = malloc(b.length + 8); memcpy(t->buf[i], (const void *)(uptr)b.buffer, b.length);
            sum += (b.length + 7) & ~7ULL;
            if (b.flags & 1) {   /* the driver patches the parent's pointer: it must point at this buffer in the sender's memory */
                if (b.parent >= i) { failures++; printf("FAIL: parent %llu not before child %zu\n", (unsigned long long)b.parent, i); }
                else { u64 pv; memcpy(&pv, t->buf[b.parent] + b.parent_offset, 8); if (pv != b.buffer) { failures++; printf("FAIL: object %zu: parent pointer %llx != buffer %llx\n", i, (unsigned long long)pv, (unsigned long long)b.buffer); } if (b.parent_offset + 8 > t->len[b.parent]) { failures++; printf("FAIL: parent offset out of range\n"); } }
            }
        }
    }
    if (t->sg && sum != t->buffers_size) { failures++; printf("FAIL: buffers_size %llu != sum %llu\n", (unsigned long long)t->buffers_size, (unsigned long long)sum); }
    if (!t->sg && sum) { failures++; printf("FAIL: buffer objects without SG command\n"); }
    ntx++;
}

int open(const char *path, int flags, ...) { (void)flags; return !strncmp(path, "/dev/hwbinder", 13) ? HWFD : -1; }
int close(int fd) { (void)fd; return 0; }
void *mmap(void *a, size_t l, int p, int f, int fd, long o) { (void)a; (void)l; (void)p; (void)f; (void)fd; (void)o; return pool; }
int usleep(unsigned us) { (void)us; return 0; }
int ioctl(int fd, int req, ...) {
    va_list ap; va_start(ap, req); void *arg = va_arg(ap, void *); va_end(ap);
    (void)fd;
    if ((u32)req == BINDER_VERSION) { ((i32 *)arg)[0] = 8; return 0; }
    if ((u32)req == BINDER_SET_MAX_THREADS) return 0;
    if ((u32)req != BINDER_WRITE_READ) return -1;
    struct bwr *b = arg;
    const u8 *w = (const u8 *)(uptr)b->write_buffer; size_t off = 0;
    while (off + 4 <= b->write_size) {
        u32 cmd; memcpy(&cmd, w + off, 4); size_t sz = (cmd >> 16) & 0x3fff; off += 4;
        const u8 *p = w + off;
        switch (cmd) {
        case BC_TRANSACTION: case BC_TRANSACTION_SG: case BC_REPLY: case BC_REPLY_SG: {
            capture(cmd, p, sz);
            struct txn *t = &txns[ntx - 1];
            if (!t->reply) {
                if (t->target == 0) { i32 r[2] = { 0, 1 }; q_reply(r, 8); }                    /* hwservicemanager: add() -> true */
                else if (fail_replies) q_cmd(BR_DEAD_REPLY, NULL, 0);
                else { i32 r = 0; q_reply(&r, 4); }                                          /* the callback answers */
            }
            break; }
        case BC_INCREFS: cnt_incref++; break;
        case BC_ACQUIRE: cnt_acquire++; break;
        case BC_RELEASE: cnt_release++; break;
        case BC_DECREFS: cnt_decref++; break;
        case BC_REQUEST_DEATH_NOTIFICATION: cnt_death++; break;
        case BC_CLEAR_DEATH_NOTIFICATION: cnt_clear++; break;
        case BC_DEAD_BINDER_DONE: cnt_dead_done++; break;
        case BC_ENTER_LOOPER: cnt_enter++; break;
        default: break;
        }
        off += sz;
    }
    b->write_consumed = b->write_size;
    b->read_consumed = 0;
    if (b->read_size && inq_len) {
        size_t n = inq_len < b->read_size ? inq_len : (size_t)b->read_size;
        memcpy((void *)(uptr)b->read_buffer, inq, n);
        memmove(inq, inq + n, inq_len - n); inq_len -= n; b->read_consumed = n;
    }
    return 0;
}

/* ---- the fake host bridge (link fd) ----------------------------------------------------------------------------- */
static u8 link_rx[4096]; static size_t link_rx_len; static int link_up; static u8 link_tx[8192]; static size_t link_tx_len; static int hello_ok;
static char host_status[256]; static int host_state = -1;
static void link_put(u8 op, u32 id, const void *pl, u32 n) { u8 h[9]; gn_put32(h, 5 + n); h[4] = op; gn_put32(h + 5, id); memcpy(link_rx + link_rx_len, h, 9); link_rx_len += 9; if (n) { memcpy(link_rx + link_rx_len, pl, n); link_rx_len += n; } }
static void link_fix(double lat, double lon, double alt, float acc, float speed, float bearing) { u8 p[36]; memcpy(p, &lat, 8); memcpy(p + 8, &lon, 8); memcpy(p + 16, &alt, 8); memcpy(p + 24, &acc, 4); memcpy(p + 28, &speed, 4); memcpy(p + 32, &bearing, 4); link_put(GN_EV_FIX, 0, p, 36); }
int socket(int d, int t, int p) { (void)d; (void)t; (void)p; return LINKFD; }
int connect(int fd, const void *a, unsigned l) { (void)fd; (void)l; if (strncmp((const char *)a + 2, "/dev/aemu_gps", 14)) return -1; link_up = 1; return 0; }
int fcntl(int fd, int c, ...) { (void)fd; (void)c; return 0; }
long send(int fd, const void *b, size_t n, int f) {
    (void)fd; (void)f; memcpy(link_tx + link_tx_len, b, n); link_tx_len += n;
    while (link_tx_len >= 4) {          /* frames from the guest */
        u32 len = gn_get32(link_tx); if (link_tx_len < 4 + len) break;
        u8 op = link_tx[4]; u32 id = gn_get32(link_tx + 5);
        if (op == GN_OP_HELLO) { hello_ok = !memcmp(link_tx + 9, "GPS1", 4) && link_tx[13] == 1; u8 r[6] = { 0, 0, 0, 0, 1, 1 }; link_put(GN_OP_RESP, id, r, 6); link_fix(37.4220, -122.0841, 5.0, 10.0f, -1.0f, -1.0f); }
        else if (op == GN_OP_STATUS) { u16 sl = (u16)(link_tx[10] | (link_tx[11] << 8)); host_state = link_tx[9]; memcpy(host_status, link_tx + 12, sl); host_status[sl] = 0; u8 r[4] = { 0 }; link_put(GN_OP_RESP, id, r, 4); }
        memmove(link_tx, link_tx + 4 + len, link_tx_len - 4 - len); link_tx_len -= 4 + len;
    }
    return (long)n;
}
long read(int fd, void *b, size_t n) {
    if (fd != LINKFD || !link_rx_len) return -1;
    size_t k = link_rx_len < n ? link_rx_len : n; memcpy(b, link_rx, k); memmove(link_rx, link_rx + k, link_rx_len - k); link_rx_len -= k; return (long)k;
}
int poll(void *pf, unsigned long nf, int ms) {
    struct { int fd; short events, revents; } *f = pf; int ready = 0;
    for (unsigned long i = 0; i < nf; i++) { f[i].revents = 0; if (f[i].fd == HWFD && inq_len) f[i].revents = 1; if (f[i].fd == LINKFD && link_rx_len) f[i].revents = 1; ready += f[i].revents != 0; }
    if (!ready) { struct { long s, n; } ts = { 0, (ms > 20 ? 20 : ms) * 1000000L }; nanosleep(&ts, 0); }
    return ready;
}

/* ---- injecting framework requests ---------------------------------------------------------------------------- */
struct req_b { u8 d[256]; size_t dl; u64 o[4]; size_t no; };
static void rb_init(struct req_b *r, const char *token) { memset(r, 0, sizeof *r); size_t n = strlen(token) + 1; memcpy(r->d, token, n); r->dl = (n + 3) & ~(size_t)3; }
static void rb_i32(struct req_b *r, i32 v) { memcpy(r->d + r->dl, &v, 4); r->dl += 4; }
static void rb_handle(struct req_b *r, u32 h) { struct fbo f; memset(&f, 0, sizeof f); f.type = T_HANDLE; f.flags = 0x7f; f.binder = h; r->o[r->no++] = r->dl; memcpy(r->d + r->dl, &f, sizeof f); r->dl += sizeof f; }
static void inject(u32 code, struct req_b *r, int oneway) {
    static u8 hold[8][512]; static int hi; u8 *b = hold[hi++ & 7];
    memcpy(b, r->d, r->dl);
    u64 *offs = (u64 *)(b + 256); memcpy(offs, r->o, r->no * 8);
    struct btd tr; memset(&tr, 0, sizeof tr);
    tr.target = (u64)(uptr)&g_node; tr.cookie = (u64)(uptr)&g_node; tr.code = code; tr.flags = oneway ? 1 : 0;
    tr.data_size = r->dl; tr.offsets_size = r->no * 8; tr.buffer = (u64)(uptr)b; tr.offsets = (u64)(uptr)offs;
    q_cmd(BR_TRANSACTION, &tr, sizeof tr);
}
static void step(int ms) { long end = gn_mono_ms() + ms; while (gn_mono_ms() < end) loop_once(); }
static void settle(void) { for (int i = 0; i < 3; i++) loop_once(); }

/* the answer the service gave to the last injected request */
static struct txn *last_reply(void) { for (int i = ntx - 1; i >= 0; i--) if (txns[i].reply) return &txns[i]; return NULL; }
static int count_to_cb(u32 code, int from) { int n = 0; for (int i = from; i < ntx; i++) n += !txns[i].reply && txns[i].target == (u32)cb_handle && txns[i].code == code; return n; }
static struct txn *last_to_cb(u32 code) { for (int i = ntx - 1; i >= 0; i--) if (!txns[i].reply && txns[i].target == (u32)cb_handle && txns[i].code == code) return &txns[i]; return NULL; }
static const char *token_of(const struct txn *t) { return (const char *)t->data; }
static size_t after_token(const struct txn *t) { return ((strlen(token_of(t)) + 1) + 3) & ~(size_t)3; }
static i32 rd_i32(const struct txn *t, size_t off) { i32 v; memcpy(&v, t->data + off, 4); return v; }
static double f64(const u8 *b, size_t o) { double v; memcpy(&v, b + o, 8); return v; }
static float f32(const u8 *b, size_t o) { float v; memcpy(&v, b + o, 4); return v; }
static int u16v(const u8 *b, size_t o) { return b[o] | (b[o + 1] << 8); }

static int count_all(int from) { return ntx - from; }

int main(void) {
    setvbuf(stdout, 0, 1 /* _IOLBF */, 0);
    CHECK(svc_open() == 0 && cnt_enter == 1 && g_fd == HWFD, "open");
    CHECK(register_node("default") == 1, "registered");
    {   /* the add() call to hwservicemanager */
        struct txn *t = &txns[0];
        CHECK(!t->reply && t->target == 0 && t->code == SM_ADD && t->sg, "add transaction");
        CHECK(!strcmp(token_of(t), "android.hidl.manager@1.0::IServiceManager"), "manager token");
        size_t o = after_token(t); (void)o;
        CHECK(t->no == 3 && t->isptr[0] && t->isptr[1] && t->parent[1] == 0 && !strcmp((char *)t->buf[1], "default"), "instance name string");
        struct fbo f; memcpy(&f, t->data + t->offs[2], sizeof f);
        CHECK(f.type == T_BINDER && f.binder == (u64)(uptr)&g_node && f.cookie == (u64)(uptr)&g_node, "node object");
    }
    g_next = gn_mono_ms();

    /* IBase */
    struct req_b r;
    rb_init(&r, "android.hidl.base@1.0::IBase"); inject(IB_PING, &r, 0); settle();
    { struct txn *t = last_reply(); CHECK(t && t->reply && !t->sg && t->dl == 4 && rd_i32(t, 0) == 0, "ping"); }
    rb_init(&r, "android.hidl.base@1.0::IBase"); inject(IB_CHAIN, &r, 0); settle();
    { struct txn *t = last_reply(); CHECK(t && t->sg && t->no == 7, "chain: %zu objects", t ? t->no : 0);
      if (t && t->no == 7) {
        const char *want[5] = { "android.hardware.gnss@2.1::IGnss", "android.hardware.gnss@2.0::IGnss", "android.hardware.gnss@1.1::IGnss", "android.hardware.gnss@1.0::IGnss", "android.hidl.base@1.0::IBase" };
        u32 n; memcpy(&n, t->buf[0] + 8, 4); CHECK(n == 5 && t->len[1] == 80, "chain vec size %u", n);
        for (int i = 0; i < 5; i++) CHECK(t->parent[2 + i] == 1 && t->poff[2 + i] == (u64)i * 16 && !strcmp((char *)t->buf[2 + i], want[i]), "chain[%d]", i);
      } }
    rb_init(&r, "android.hidl.base@1.0::IBase"); inject(IB_DESCRIPTOR, &r, 0); settle();
    { struct txn *t = last_reply(); CHECK(t && t->no == 2 && !strcmp((char *)t->buf[1], "android.hardware.gnss@2.1::IGnss"), "descriptor"); }
    rb_init(&r, "android.hidl.base@1.0::IBase"); inject(IB_HASH_CHAIN, &r, 0); settle();
    { struct txn *t = last_reply(); CHECK(t && t->no == 2, "hash chain"); }

    /* extensions and unknown codes fail the transaction, the framework goes on without */
    for (u32 c = 9; c <= 18; c++) { int from = ntx; rb_init(&r, D_GNSS_10); inject(c, &r, 0); settle(); struct txn *t = last_reply(); CHECK(count_all(from) == 1 && t && (t->flags & TF_STATUS_CODE) && rd_i32(t, 0) == UNKNOWN_TRANSACTION, "extension %u", c); }
    { u32 ex[] = { 21, 22, 25, 26, 27, 28, 29, 30, 31, 32, 35, 36, 37, 38 }; for (unsigned i = 0; i < sizeof ex / sizeof *ex; i++) { rb_init(&r, D_GNSS_21); inject(ex[i], &r, 0); settle(); struct txn *t = last_reply(); CHECK(t && (t->flags & TF_STATUS_CODE), "extension %u", ex[i]); } }
    rb_init(&r, D_GNSS_21); inject(39, &r, 0); settle(); { struct txn *t = last_reply(); CHECK(t && (t->flags & TF_STATUS_CODE), "unknown code 39"); }
    rb_init(&r, D_GNSS_21); inject(0x0f000001u, &r, 1); settle();                      /* unknown IBase code, oneway: no answer */

    /* before a callback exists nothing is sent */
    { int from = ntx; rb_init(&r, D_GNSS_10); inject(RQ_start, &r, 0); settle(); step(400); struct txn *t = last_reply();
      CHECK(t && t->dl == 8 && rd_i32(t, 0) == 0 && rd_i32(t, 4) == 1, "start reply (status, true)");
      int cbs = 0; for (int i = from; i < ntx; i++) cbs += !txns[i].reply; CHECK(cbs == 0, "no callbacks without a peer (%d)", cbs);
      rb_init(&r, D_GNSS_10); inject(RQ_stop, &r, 0); settle(); }

    static const struct { int ver; u32 set; const char *tok; u32 caps, svc; } gen[] = {
        { 10, RQ_setCallback, D_GNSS_10, CB_caps, CB_svStatus }, { 11, RQ_setCallback_1_1, D_GNSS_11, CB_caps, CB_svStatus },
        { 20, RQ_setCallback_2_0, D_GNSS_20, CB_caps_20, CB_svStatus_20 }, { 21, RQ_setCallback_2_1, D_GNSS_21, CB_caps_21, CB_svStatus_21 } };
    for (unsigned gi = 0; gi < 4; gi++) {
        int v = gen[gi].ver; printf("-- callback generation %d.%d\n", v / 10, v % 10);
        int from = ntx; int acq = cnt_acquire, dth = cnt_death;
        rb_init(&r, gen[gi].tok); rb_handle(&r, (u32)cb_handle); inject(gen[gi].set, &r, 0); settle();
        { struct txn *t = last_reply(); CHECK(t && t->dl == 8 && rd_i32(t, 0) == 0 && rd_i32(t, 4) == 1, "setCallback reply"); }
        CHECK(cnt_acquire == acq + 1 && cnt_death == dth + 1 && g_cb.valid && g_cb.handle == (u32)cb_handle && g_ver == v, "peer registered (ver %d)", g_ver);
        /* capabilities, system info, name: after the reply, in this order */
        int ci = -1, si = -1, ni = -1;
        for (int i = from; i < ntx; i++) if (!txns[i].reply && txns[i].target == (u32)cb_handle) { if (txns[i].code == gen[gi].caps) ci = i; if (txns[i].code == CB_systemInfo) si = i; if (txns[i].code == CB_name) ni = i; }
        CHECK(ci >= 0 && si > ci, "capabilities then system info (%d %d)", ci, si);
        if (ci >= 0) { struct txn *t = &txns[ci]; CHECK(!t->sg && t->dl == after_token(t) + 4 && rd_i32(t, after_token(t)) == 1 && t->flags == 0, "capabilities value");
          CHECK(!strcmp(token_of(t), v >= 21 ? D_CB_21 : v >= 20 ? D_CB_20 : D_CB_10), "capabilities token %s", token_of(t)); }
        if (si >= 0) { struct txn *t = &txns[si]; CHECK(t->sg && t->no == 1 && t->len[0] == 2 && u16v(t->buf[0], 0) == 2024 && !strcmp(token_of(t), D_CB_10), "system info"); }
        if (v >= 11) { CHECK(ni > si, "name after system info"); if (ni >= 0) { struct txn *t = &txns[ni]; CHECK(t->no == 2 && !strcmp((char *)t->buf[1], "AEmulator Plus emulated GNSS") && !strcmp(token_of(t), D_CB_11), "name"); } }
        else CHECK(ni < 0, "1.0 callbacks have no name");

        /* position mode: the third word is the interval */
        rb_init(&r, gi >= 1 ? D_GNSS_11 : D_GNSS_10); rb_i32(&r, 0); rb_i32(&r, 0); rb_i32(&r, 2500); rb_i32(&r, 0); rb_i32(&r, 0); if (gi >= 1) rb_i32(&r, 0);
        inject(gi >= 1 ? RQ_setPositionMode_1_1 : RQ_setPositionMode, &r, 0); settle(); CHECK(g_interval == 2500, "interval %u", g_interval);
        rb_init(&r, D_GNSS_10); rb_i32(&r, 0); rb_i32(&r, 0); rb_i32(&r, 1000); rb_i32(&r, 0); rb_i32(&r, 0); inject(RQ_setPositionMode, &r, 0); settle();

        /* start: status, satellites, location, NMEA from the host's position */
        from = ntx; rb_init(&r, D_GNSS_10); inject(RQ_start, &r, 0); settle(); step(1500);
        { struct txn *a = NULL, *b2 = NULL; int n = 0; for (int i = from; i < ntx; i++) if (!txns[i].reply && txns[i].code == CB_status && txns[i].target == (u32)cb_handle) { if (n == 0) a = &txns[i]; if (n == 1) b2 = &txns[i]; n++; }
          CHECK(a && b2 && rd_i32(a, after_token(a)) == 3 && rd_i32(b2, after_token(b2)) == 1 && !strcmp(token_of(a), D_CB_10), "ENGINE_ON then SESSION_BEGIN"); }
        u32 loc_code = v >= 20 ? CB_location_20 : CB_location;
        CHECK(count_to_cb(loc_code, from) >= 1 && count_to_cb(gen[gi].svc, from) >= 1 && count_to_cb(CB_nmea, from) >= 5, "callbacks: loc %d sv %d nmea %d", count_to_cb(loc_code, from), count_to_cb(gen[gi].svc, from), count_to_cb(CB_nmea, from));
        { struct txn *t = last_to_cb(loc_code);
          if (t) { size_t want = v >= 20 ? 88 : 64; const u8 *l = t->buf[0];
            CHECK(t->sg && t->no == 1 && t->len[0] == want && t->parent[0] == -1, "location buffer %llu (want %zu)", t->len[0], want);
            CHECK(!strcmp(token_of(t), v >= 20 ? D_CB_20 : D_CB_10), "location token");
            CHECK(u16v(l, 0) == (1 | 2 | 16), "location flags %d", u16v(l, 0));
            CHECK(fabs(f64(l, 8) - 37.4220) < 1e-9 && fabs(f64(l, 16) + 122.0841) < 1e-9 && fabs(f64(l, 24) - 5.0) < 1e-9 && f32(l, 40) == 10.0f, "location values");
            i64 ts; memcpy(&ts, l + 56, 8); CHECK(ts / 1000 - time(0) < 3 && time(0) - ts / 1000 < 3, "timestamp");
            if (v >= 20) { i64 ens; memcpy(&ens, l + 72, 8); CHECK(u16v(l, 64) == 1 && ens > 0, "elapsed realtime"); } } }
        { struct txn *t = last_to_cb(gen[gi].svc);
          if (t) {
            if (v < 20) {
                CHECK(t->sg && t->no == 1 && t->len[0] == 1540, "GnssSvStatus %llu", t->len[0]);
                u32 n; memcpy(&n, t->buf[0], 4); int used = 0; CHECK(n >= 6 && n <= 12, "numSvs %u", n);
                for (u32 i = 0; i < n; i++) { const u8 *e = t->buf[0] + 4 + i * 24; int svid = u16v(e, 0); float cn0 = f32(e, 4), el = f32(e, 8), az = f32(e, 12), fq = f32(e, 16); int fl = e[20];
                  CHECK(svid >= 1 && svid <= 32 && e[2] == 1 && cn0 > 10 && cn0 < 60 && el >= 0 && el <= 90 && az >= 0 && az < 360 && fq == 1575420000.0f && (fl & 11) == 11, "sv %u", i); used += (fl & 4) != 0; }
                CHECK(used >= 4 && used <= 9, "used %d", used);
            } else {
                size_t esz = v >= 21 ? 40 : 28; CHECK(t->sg && t->no == 2 && t->len[0] == 16 && t->parent[1] == 0 && t->poff[1] == 0 && !strcmp(token_of(t), v >= 21 ? D_CB_21 : D_CB_20), "sv vec framing");
                u32 n; memcpy(&n, t->buf[0] + 8, 4); CHECK(n >= 6 && n <= 12 && t->len[1] == n * esz, "sv vec %u elements, %llu bytes", n, t->len[1]);
                int used = 0; for (u32 i = 0; i < n && i * esz < t->len[1]; i++) { const u8 *e = t->buf[1] + i * esz; int svid = u16v(e, 0); float cn0 = f32(e, 4); int fl = e[20];
                  CHECK(svid >= 1 && svid <= 32 && e[2] == 1 && e[24] == 1 && cn0 > 10 && cn0 < 60 && (fl & 11) == 11, "sv %u", i);
                  if (v >= 21) CHECK(fabs(f64(e, 32) - (cn0 - 2.0)) < 1e-4, "baseband cn0 %u", i);
                  used += (fl & 4) != 0; }
                CHECK(used >= 4 && used <= 9, "used %d", used); } } }
        { int ok = 0, gga = 0, tot = 0; for (int i = from; i < ntx; i++) if (!txns[i].reply && txns[i].target == (u32)cb_handle && txns[i].code == CB_nmea) { struct txn *t = &txns[i]; tot++;
            const char *s = (const char *)t->buf[1]; u8 cs = 0; const char *p = s + 1; while (*p && *p != 0x2a) cs ^= (u8)*p++; unsigned want = 0; sscanf(p + 1, "%2x", &want);
            ok += s[0] == 0x24 && want == cs && !strcmp(p + 3, "\r\n"); gga += !strncmp(s, "$GPGGA", 6);
            CHECK(t->no == 2 && t->len[0] == 16 && t->parent[1] == 0 && t->len[1] == strlen(s) + 1 && !strcmp(token_of(t), D_CB_10), "nmea framing");
            i64 ts; memcpy(&ts, t->data + after_token(t), 8); CHECK(ts / 1000 - time(0) < 3 && time(0) - ts / 1000 < 3, "nmea timestamp"); }
          CHECK(ok == tot && gga >= 1, "NMEA %d of %d valid, GGA %d", ok, tot, gga); }
        for (int i = from; i < ntx; i++) if (!txns[i].reply && txns[i].target == (u32)cb_handle) CHECK(txns[i].flags == 0, "callback %u must not be oneway", txns[i].code);

        /* the host sees the state */
        { for (int i = 0; i < 5; i++) { if (host_state == GN_ST_ACTIVE && !strncmp(host_status, "reporting", 9)) break; step(200); }
          CHECK(host_state == GN_ST_ACTIVE && !strncmp(host_status, "reporting 37.42200, -122.08410", 30), "host status \"%s\"", host_status); }

        if (gi == 0) {
            /* moving fix, signal off and on */
            link_fix(48.8566, 2.3522, __builtin_nan(""), 5.0f, 13.9f, 90.0f); step(1400);
            struct txn *t = last_to_cb(loc_code); CHECK(t && u16v(t->buf[0], 0) == (1 | 4 | 8 | 16) && fabs(f64(t->buf[0], 8) - 48.8566) < 1e-9 && fabs(f32(t->buf[0], 32) - 13.9) < 1e-4 && f32(t->buf[0], 36) == 90.0f, "moving fix");
            u8 off = 0, on = 1; link_put(GN_EV_SIGNAL, 0, &off, 1); step(1200); int f2 = ntx; step(2500);
            CHECK(count_to_cb(loc_code, f2) == 0 && count_to_cb(CB_nmea, f2) == 0 && count_to_cb(gen[gi].svc, f2) >= 1, "signal off: loc %d nmea %d sv %d", count_to_cb(loc_code, f2), count_to_cb(CB_nmea, f2), count_to_cb(gen[gi].svc, f2));
            t = last_to_cb(gen[gi].svc); { u32 n; memcpy(&n, t->buf[0], 4); CHECK(n == 0, "empty sky"); }
            link_put(GN_EV_SIGNAL, 0, &on, 1); step(1500); CHECK(count_to_cb(loc_code, f2) >= 1, "signal back");
            link_fix(37.4220, -122.0841, 5.0, 10.0f, -1.0f, -1.0f); step(1200);
        }

        /* stop: session end, engine off, then silence */
        from = ntx; rb_init(&r, D_GNSS_10); inject(RQ_stop, &r, 0); settle(); step(800);
        { struct txn *a = NULL, *b2 = NULL; int n = 0; for (int i = from; i < ntx; i++) if (!txns[i].reply && txns[i].code == CB_status) { if (n == 0) a = &txns[i]; if (n == 1) b2 = &txns[i]; n++; }
          CHECK(a && b2 && rd_i32(a, after_token(a)) == 2 && rd_i32(b2, after_token(b2)) == 4, "SESSION_END then ENGINE_OFF"); }
        from = ntx; step(1500); { int cbs = 0; for (int i = from; i < ntx; i++) cbs += !txns[i].reply; CHECK(cbs == 0, "silent after stop (%d)", cbs); }

        /* cleanup drops the callback */
        { int rel = cnt_release, clr = cnt_clear; rb_init(&r, D_GNSS_10); inject(RQ_cleanup, &r, 0); settle(); CHECK(!g_cb.valid && cnt_release == rel + 1 && cnt_clear == clr + 1 && !g_started, "cleanup"); }
    }

    /* a callback that dies, a callback that stops answering */
    rb_init(&r, D_GNSS_21); rb_handle(&r, (u32)cb_handle); inject(RQ_setCallback_2_1, &r, 0); settle(); step(200);
    rb_init(&r, D_GNSS_10); inject(RQ_start, &r, 0); settle(); step(1200);
    { u64 cookie = g_cb.cookie; q_cmd(BR_DEAD_BINDER, &cookie, 8); settle(); CHECK(!g_cb.valid && cnt_dead_done >= 1, "death notification drops the peer"); }
    { int from = ntx; step(1500); int cbs = 0; for (int i = from; i < ntx; i++) cbs += !txns[i].reply; CHECK(cbs == 0, "no callbacks without a peer (%d)", cbs); }
    rb_init(&r, D_GNSS_21); rb_handle(&r, (u32)cb_handle); inject(RQ_setCallback_2_1, &r, 0); settle(); step(1800);
    CHECK(g_cb.valid && count_to_cb(CB_location_20, 0) >= 1, "reconnect works");
    fail_replies = 1; step(1500); fail_replies = 0; CHECK(!g_cb.valid, "unanswered callback ends the session");
    rb_init(&r, D_GNSS_10); inject(RQ_setCallback, &r, 0); settle(); { struct txn *t = last_reply(); CHECK(t && rd_i32(t, 4) == 0, "setCallback without a binder says false"); }

    CHECK(hello_ok, "host link HELLO");
    printf(failures ? "FAILED (%d)\n" : "all checks passed\n", failures);
    return failures != 0;
}
