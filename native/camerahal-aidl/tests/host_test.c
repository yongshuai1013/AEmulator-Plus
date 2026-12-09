/*
 * Host test of camera_aidl_service.c (gcc/clang + libcamera_metadata built from AOSP system/media, see run.sh).
 * The service is compiled into this file with AEMU_HOST_TEST; what is faked:
 *   - libbinder_ndk: parcels are byte buffers, a "transaction" is a direct call of the class's handler (no interface token);
 *   - libnativewindow: AHardwareBuffer with padded strides (Y rows, semi-planar chroma with pixel stride 2, RGBA rows) so a wrong
 *     stride/plane use is visible;
 *   - the host: a CAM2 bridge on a unix socket (INF1, PRM2, FRM2 stream, JPG2 still, ACK2) in this process.
 * Everything the service writes is decoded here by an independent decoder of the frozen AIDL layout (marker, size, fields; the
 * position after the last field must be exactly the parcelable's end), everything it reads is encoded here the same way.
 * This proves framing and behaviour against the AIDL as read from the .aidl files; it does not run inside a guest.
 */
#define AEMU_HOST_TEST 1
#include "../camera_aidl_service.c"
#include <assert.h>
#include <signal.h>
#include <sys/stat.h>
#include <fcntl.h>
#include <sys/un.h>

#define CHECK(c) do { if (!(c)) { fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #c); abort(); } } while (0)

/* ================================================================================================ fake libbinder_ndk */
struct AParcel { uint8_t *d; size_t size, cap, pos; };
struct AStatus { int32_t ex, svc; };
struct AIBinder_Class { const char *desc; void *(*create)(void *); void (*destroy)(void *); binder_status_t (*tx)(AIBinder *, uint32_t, const AParcel *, AParcel *); };
struct AIBinder { struct AIBinder_Class *cls; void *data; int refs; };
static struct AParcel *pnew(void) { struct AParcel *p = calloc(1, sizeof(*p)); return p; }
static void pput(struct AParcel *p, const void *b, size_t n) {
    if (p->pos + n > p->cap) { p->cap = (p->pos + n) * 2 + 64; p->d = realloc(p->d, p->cap); }
    memcpy(p->d + p->pos, b, n); p->pos += n; if (p->pos > p->size) p->size = p->pos;
}
static int pget(const AParcel *cp, void *b, size_t n) {
    struct AParcel *p = (struct AParcel *)cp;
    if (p->pos + n > p->size) return -1;
    memcpy(b, p->d + p->pos, n); p->pos += n; return 0;
}
AIBinder_Class *AIBinder_Class_define(const char *d, void *(*c)(void *), void (*x)(void *), binder_status_t (*t)(AIBinder *, uint32_t, const AParcel *, AParcel *)) {
    struct AIBinder_Class *k = calloc(1, sizeof(*k)); k->desc = d; k->create = c; k->destroy = x; k->tx = t; return (AIBinder_Class *)k;
}
static int g_live_binders;
AIBinder *AIBinder_new(const AIBinder_Class *c, void *args) {
    struct AIBinder *b = calloc(1, sizeof(*b)); b->cls = (struct AIBinder_Class *)c; b->data = b->cls->create ? b->cls->create(args) : args; b->refs = 1; g_live_binders++; return (AIBinder *)b;
}
void *AIBinder_getUserData(AIBinder *b) { return ((struct AIBinder *)b)->data; }
void AIBinder_markVintfStability(AIBinder *b) { (void)b; }
void AIBinder_incStrong(AIBinder *b) { ((struct AIBinder *)b)->refs++; }
void AIBinder_decStrong(AIBinder *bb) {
    struct AIBinder *b = (struct AIBinder *)bb;
    if (--b->refs == 0) { if (b->cls->destroy) b->cls->destroy(b->data); free(b); g_live_binders--; }
}
binder_status_t AIBinder_prepareTransaction(AIBinder *b, AParcel **in) { (void)b; *in = (AParcel *)pnew(); return 0; }
binder_status_t AIBinder_transact(AIBinder *bb, uint32_t code, AParcel **in, AParcel **out, uint32_t flags) {
    struct AIBinder *b = (struct AIBinder *)bb; (void)flags;
    struct AParcel *i = (struct AParcel *)*in, *o = pnew();
    i->pos = 0;
    int32_t r = b->cls->tx(bb, code, (AParcel *)i, (AParcel *)o);
    o->pos = 0;
    free(i->d); free(i); *in = 0;
    *out = (AParcel *)o;
    return r;
}
void AParcel_delete(AParcel *p) { if (p) { free(((struct AParcel *)p)->d); free(p); } }
int32_t AParcel_getDataPosition(const AParcel *p) { return (int32_t)((struct AParcel *)p)->pos; }
int32_t AParcel_setDataPosition(const AParcel *p, int32_t pos) { ((struct AParcel *)p)->pos = (size_t)pos; return 0; }
int32_t AParcel_getDataSize(const AParcel *p) { return (int32_t)((struct AParcel *)p)->size; }
int32_t AParcel_writeInt32(AParcel *p, int32_t v) { pput((struct AParcel *)p, &v, 4); return 0; }
int32_t AParcel_writeInt64(AParcel *p, int64_t v) { pput((struct AParcel *)p, &v, 8); return 0; }
int32_t AParcel_writeString(AParcel *p, const char *s, int32_t len) {
    AParcel_writeInt32(p, len); pput((struct AParcel *)p, s, (size_t)len);
    uint8_t z[4] = { 0 }; pput((struct AParcel *)p, z, 4 - ((size_t)len & 3));   /* NUL + pad to 4 */
    return 0;
}
int32_t AParcel_writeByteArray(AParcel *p, const int8_t *a, int32_t len) {
    AParcel_writeInt32(p, len);
    if (len > 0) { pput((struct AParcel *)p, a, (size_t)len); uint8_t z[4] = { 0 }; if (len & 3) pput((struct AParcel *)p, z, 4 - ((size_t)len & 3)); }
    return 0;
}
static AIBinder *g_table[64]; static int g_ntable;
int32_t AParcel_writeStrongBinder(AParcel *p, AIBinder *b) { AIBinder_incStrong(b); g_table[g_ntable] = b; AParcel_writeInt32(p, g_ntable++); return 0; }
int32_t AParcel_readStrongBinder(const AParcel *p, AIBinder **b) { int32_t i; if (pget(p, &i, 4) || i < 0 || i >= g_ntable) return -1; *b = g_table[i]; AIBinder_incStrong(*b); return 0; }
int32_t AParcel_writeStatusHeader(AParcel *p, const AStatus *s) { const struct AStatus *x = (const struct AStatus *)s; AParcel_writeInt32(p, x->ex); if (x->ex == -8) AParcel_writeInt32(p, x->svc); return 0; }
int32_t AParcel_readInt32(const AParcel *p, int32_t *v) { return pget(p, v, 4); }
int32_t AParcel_readInt64(const AParcel *p, int64_t *v) { return pget(p, v, 8); }
int32_t AParcel_readString(const AParcel *p, void *data, bool (*alloc)(void *, int32_t, char **)) {
    int32_t len; if (pget(p, &len, 4)) return -1;
    char *buf = 0;
    if (len < 0) return alloc(data, -1, &buf) ? 0 : -1;
    if (!alloc(data, len + 1, &buf) || !buf) return -1;
    if (pget(p, buf, (size_t)len)) return -1;
    buf[len] = 0;
    ((struct AParcel *)p)->pos += 4 - ((size_t)len & 3);
    return 0;
}
int32_t AParcel_readParcelFileDescriptor(const AParcel *p, int *fd) { int32_t v; if (pget(p, &v, 4)) return -1; *fd = v >= 0 ? dup(v) : -1; return 0; }
static AStatus *mk(int32_t ex, int32_t svc) { struct AStatus *s = malloc(sizeof(*s)); s->ex = ex; s->svc = svc; return (AStatus *)s; }
AStatus *AStatus_newOk(void) { return mk(0, 0); }
AStatus *AStatus_fromExceptionCode(int32_t c) { return mk(c, 0); }
AStatus *AStatus_fromServiceSpecificError(int32_t c) { return mk(-8, c); }
void AStatus_delete(AStatus *s) { free(s); }
int32_t AServiceManager_addService(AIBinder *b, const char *n) { (void)b; (void)n; return 0; }
bool ABinderProcess_setThreadPoolMaxThreadCount(uint32_t n) { (void)n; return true; }
void ABinderProcess_joinThreadPool(void) {}

/* ================================================================================================ fake libnativewindow */
struct fake_ahb { struct ahb_desc desc; uint8_t *mem; size_t size; int token; int refs; int locked; };
static struct fake_ahb *g_ahbs[64]; static int g_nahbs, g_ahb_live;
#define YPAD 16
#define RGBAPAD 8
int AHardwareBuffer_createFromHandle(const struct ahb_desc *desc, const void *handle, int32_t method, void **out) {
    const int32_t *h = handle;
    if (method != AHB_CLONE || h[0] != 12 || h[1] < 0 || h[2] < 1) return -22;
    struct fake_ahb *b = calloc(1, sizeof(*b));
    b->desc = *desc; b->token = h[3 + h[1]]; b->refs = 1;
    if (desc->format == FORMAT_BLOB) b->size = desc->width;
    else if (desc->format == FORMAT_YCBCR_420_888) b->size = (size_t)(desc->width + YPAD) * desc->height * 3 / 2 + 64;
    else b->size = (size_t)(desc->width + RGBAPAD) * 4 * desc->height;
    b->mem = malloc(b->size); memset(b->mem, 0xAA, b->size);
    g_ahbs[g_nahbs++] = b; g_ahb_live++;
    *out = b; return 0;
}
void AHardwareBuffer_acquire(void *p) { ((struct fake_ahb *)p)->refs++; }
void AHardwareBuffer_release(void *p) { struct fake_ahb *b = p; if (--b->refs == 0) { g_ahb_live--; b->mem = b->mem; } }
int AHardwareBuffer_lock(void *p, uint64_t usage, int32_t fence, const void *rect, void **out) {
    struct fake_ahb *b = p; (void)fence; (void)rect;
    if (!(usage & 0x30) || b->locked) return -22;
    b->locked = 1; *out = b->mem; return 0;
}
int AHardwareBuffer_lockPlanes(void *p, uint64_t usage, int32_t fence, const void *rect, struct ahb_planes *out) {
    struct fake_ahb *b = p; (void)fence; (void)rect;
    if (!(usage & 0x30) || b->locked) return -22;
    b->locked = 1;
    uint32_t w = b->desc.width, h = b->desc.height;
    if (b->desc.format == FORMAT_YCBCR_420_888) {
        out->count = 3;
        out->planes[0] = (struct ahb_plane){ b->mem, 1, w + YPAD };
        uint8_t *uv = b->mem + (size_t)(w + YPAD) * h;
        out->planes[1] = (struct ahb_plane){ uv, 2, w + YPAD };         /* Cb */
        out->planes[2] = (struct ahb_plane){ uv + 1, 2, w + YPAD };     /* Cr */
    } else { out->count = 1; out->planes[0] = (struct ahb_plane){ b->mem, 4, (w + RGBAPAD) * 4 }; }
    return 0;
}
int AHardwareBuffer_unlock(void *p, int32_t *fence) { struct fake_ahb *b = p; (void)fence; if (!b->locked) return -22; b->locked = 0; return 0; }
static struct fake_ahb *ahb_by_token(int t) { for (int i = 0; i < g_nahbs; i++) if (g_ahbs[i]->token == t) return g_ahbs[i]; return 0; }

/* ================================================================================================ fake host (CAM2 bridge) */
#define HOST_W 640
#define HOST_H 480
#define FY 120
#define FU 60
#define FV 200
static const char *PARAMS_BASE =
    "preview-size-values=1280x720,640x480,320x240;video-size-values=1280x720,640x480;picture-size-values=8192x6144,2048x1536,1280x960,640x480;"
    "preview-fps-range-values=(15000,30000),(30000,30000);zoom-ratios=100,200,400,1000;focus-mode-values=auto,continuous-picture,continuous-video;"
    "flash-mode-values=off,on,torch;min-exposure-compensation=-12;max-exposure-compensation=12;exposure-compensation-step=0.166667;"
    "focal-length=4.2;aemu-sensor-mm=6.4x4.8";
/* camera 0 is the rich rear lens of a phone with all the Camera2 extras, 1 a front lens without focus, 2 and 3 more rear lenses */
static const char *RICH =
    ";aemu-aperture=1.88;aemu-iso=100-6400;aemu-cfa=3;aemu-hwlevel=3;aemu-maxres=8192x6144;"
    "aemu-focus-modes=infinity,auto,macro,continuous-video,continuous-picture,edof";
static const unsigned char JPEG_FAKE[3000] = { 0xff, 0xd8, 1, 2, 3, 4, 5 };
static volatile int g_host_zoom, g_host_focus;
static volatile int g_host_ok = 1, g_host_still_w, g_host_still_h, g_host_preview_w, g_host_preview_h, g_host_controls, g_host_af;
static int hio(int fd, void *b, size_t n, int w) {
    size_t o = 0;
    while (o < n) { ssize_t r = w ? send(fd, (char *)b + o, n - o, MSG_NOSIGNAL) : read(fd, (char *)b + o, n - o); if (r <= 0) return -1; o += (size_t)r; }
    return 0;
}
static void put32(unsigned char *p, uint32_t v) { for (int i = 0; i < 4; i++) p[i] = (unsigned char)(v >> (8 * i)); }
static void *host_conn(void *arg) {
    int fd = (int)(intptr_t)arg;
    unsigned char q[60];
    if (hio(fd, q, 16, 0)) { close(fd); return 0; }
    if (!memcmp(q, "CAM1", 4)) {
        unsigned char r[24] = "INF1";
        put32(r + 4, 2); put32(r + 8, 0); put32(r + 12, 90); put32(r + 16, 1); put32(r + 20, 270);
        hio(fd, r, 24, 1); close(fd); return 0;
    }
    if (memcmp(q, "CAM2", 4) || hio(fd, q + 16, 44, 0)) { close(fd); return 0; }
    uint32_t v[14]; for (int i = 0; i < 14; i++) v[i] = cam_le32(q + 4 + 4 * i);
    uint32_t op = v[0];
    if (op == 6) {                                              /* the lens list; a bridge without it just hangs up (AEMU_TEST_LEGACY) */
        if (getenv("AEMU_TEST_LEGACY")) { close(fd); return 0; }
        unsigned char r[8 + 4 * 8] = "INF2"; put32(r + 4, 4);
        static const int fo[4][2] = { {0, 90}, {1, 270}, {0, 90}, {0, 90} };
        for (int i = 0; i < 4; i++) { put32(r + 8 + 8 * i, (uint32_t)fo[i][0]); put32(r + 12 + 8 * i, (uint32_t)fo[i][1]); }
        hio(fd, r, sizeof(r), 1);
    } else if (op == 3) {
        char text[4096]; snprintf(text, sizeof(text), "%s%s", PARAMS_BASE, v[1] == 0 ? RICH : "");
        size_t n = strlen(text); unsigned char *r = malloc(8 + n); memcpy(r, "PRM2", 4); put32(r + 4, (uint32_t)n); memcpy(r + 8, text, n);
        hio(fd, r, 8 + n, 1); free(r);
    } else if (op == 1) {
        uint32_t w = v[3], h = v[4], bytes = w * h * 3 / 2;
        g_host_preview_w = (int)w; g_host_preview_h = (int)h;
        unsigned char *f = malloc(24 + bytes); memcpy(f, "FRM2", 4); put32(f + 4, bytes); put32(f + 8, w); put32(f + 12, h); memset(f + 16, 0, 8);
        memset(f + 24, FY, (size_t)w * h);
        for (uint32_t i = 0; i < w * h / 2; i += 2) { f[24 + w * h + i] = FV; f[24 + w * h + i + 1] = FU; }     /* NV21: V first */
        while (g_host_ok) { if (hio(fd, f, 24 + bytes, 1)) break; usleep(15000); }
        free(f);
    } else if (op == 2) {
        g_host_still_w = (int)v[5]; g_host_still_h = (int)v[6];
        unsigned char h[24] = "JPG2"; put32(h + 4, sizeof(JPEG_FAKE)); put32(h + 8, v[5]); put32(h + 12, v[6]);
        hio(fd, h, 24, 1); hio(fd, (void *)JPEG_FAKE, sizeof(JPEG_FAKE), 1);
    } else if (op == 4 || op == 5) {
        if (op == 4) { g_host_controls++; g_host_zoom = (int)v[9]; g_host_focus = (int)v[11]; } else g_host_af++;
        unsigned char a[16] = "ACK2"; put32(a + 4, 1); hio(fd, a, 16, 1);
    }
    close(fd); return 0;
}
static void *host_accept(void *arg) {
    int s = (int)(intptr_t)arg;
    for (;;) { int c = accept(s, 0, 0); if (c < 0) return 0; pthread_t t; pthread_create(&t, 0, host_conn, (void *)(intptr_t)c); pthread_detach(t); }
}
static void start_host(void) {
    unlink(CAMERA_SOCKET);
    int s = socket(AF_UNIX, SOCK_STREAM, 0);
    struct sockaddr_un a; memset(&a, 0, sizeof(a)); a.sun_family = AF_UNIX; strcpy(a.sun_path, CAMERA_SOCKET);
    CHECK(!bind(s, (struct sockaddr *)&a, sizeof(a)) && !listen(s, 16));
    pthread_t t; pthread_create(&t, 0, host_accept, (void *)(intptr_t)s); pthread_detach(t);
}

/* ================================================================================================ the test's callback binder (cameraserver's side) */
struct rec { uint32_t code; struct AParcel *p; };
static struct rec g_recs[64]; static int g_nrecs; static pthread_mutex_t g_rl = PTHREAD_MUTEX_INITIALIZER;
static int32_t cb_tx(AIBinder *b, uint32_t code, const AParcel *in, AParcel *out) {
    (void)b;
    struct AParcel *src = (struct AParcel *)in, *c = pnew();
    c->d = malloc(src->size + 1); memcpy(c->d, src->d, src->size); c->size = c->cap = src->size;
    pthread_mutex_lock(&g_rl); g_recs[g_nrecs].code = code; g_recs[g_nrecs++].p = c; pthread_mutex_unlock(&g_rl);
    AStatus *s = AStatus_newOk(); AParcel_writeStatusHeader(out, s); AStatus_delete(s);
    return 0;
}
static struct rec wait_rec(uint32_t code, int from, int *index) {
    for (int i = 0; i < 4000; i++) {
        pthread_mutex_lock(&g_rl);
        for (int k = from; k < g_nrecs; k++) if (g_recs[k].code == code) { struct rec r = g_recs[k]; pthread_mutex_unlock(&g_rl); *index = k; r.p->pos = 0; return r; }
        pthread_mutex_unlock(&g_rl);
        usleep(2000);
    }
    fprintf(stderr, "FAIL: no callback %u\n", code); exit(1);
}

/* ================================================================================================ encoders / decoders */
static struct AParcel *P(void) { return pnew(); }
static void w32(struct AParcel *p, int32_t v) { AParcel_writeInt32((AParcel *)p, v); }
static void w64(struct AParcel *p, int64_t v) { AParcel_writeInt64((AParcel *)p, v); }
static int32_t r32(struct AParcel *p) { int32_t v; CHECK(!pget((AParcel *)p, &v, 4)); return v; }
static int64_t r64(struct AParcel *p) { int64_t v; CHECK(!pget((AParcel *)p, &v, 8)); return v; }
static size_t open_p(struct AParcel *p) { CHECK(r32(p) == 1); size_t s = p->pos; int32_t sz = r32(p); CHECK(sz >= 4 && s + (size_t)sz <= p->size); return s + (size_t)sz; }
static void close_p(struct AParcel *p, size_t end) { if (p->pos != end) { fprintf(stderr, "FAIL framing: parcelable ends at %zu, fields stop at %zu\n", end, p->pos); exit(1); } }
static void wstr(struct AParcel *p, const char *s) { AParcel_writeString((AParcel *)p, s, (int32_t)strlen(s)); }
static void w_handle(struct AParcel *p, int nfds, const int *fds, int nints, const int *ints) {
    w32(p, 1); size_t s = p->pos; w32(p, 0);
    w32(p, nfds); for (int i = 0; i < nfds; i++) w32(p, fds[i]);
    w32(p, nints); for (int i = 0; i < nints; i++) w32(p, ints[i]);
    int32_t sz = (int32_t)(p->pos - s); size_t e = p->pos; p->pos = s; w32(p, sz); p->pos = e;
}
static void w_stream_buffer(struct AParcel *p, int stream, int64_t id, int token, int acquire_fd) {
    w32(p, 1); size_t s = p->pos; w32(p, 0);
    w32(p, stream); w64(p, id);
    if (token >= 0) { int fd = open("/dev/null", O_RDONLY); int ints[3] = { token, 7, 9 }; w_handle(p, 1, &fd, 3, ints); close(fd); }
    else w_handle(p, 0, 0, 0, 0);
    w32(p, 0);
    if (acquire_fd >= 0) w_handle(p, 1, &acquire_fd, 0, 0); else w_handle(p, 0, 0, 0, 0);
    w_handle(p, 0, 0, 0, 0);
    int32_t sz = (int32_t)(p->pos - s); size_t e = p->pos; p->pos = s; w32(p, sz); p->pos = e;
}
static void w_stream(struct AParcel *p, int id, int type, int w, int h, int format, int64_t usage, int bufsize) {
    w32(p, 1); size_t s = p->pos; w32(p, 0);
    w32(p, id); w32(p, type); w32(p, w); w32(p, h); w32(p, format); w64(p, usage); w32(p, 0 /* dataspace */); w32(p, 0 /* rotation */);
    wstr(p, ""); w32(p, bufsize); w32(p, -1); w32(p, 0); w64(p, 1); w64(p, 0); w32(p, 0);           /* physical id, size, group, sensor modes[], dynamic range, use case, color space */
    int32_t sz = (int32_t)(p->pos - s); size_t e = p->pos; p->pos = s; w32(p, sz); p->pos = e;
}
struct cfgs { int id, type, w, h, format; int64_t usage; int bufsize; };
static void w_config(struct AParcel *p, const struct cfgs *c, int n) {
    w32(p, 1); size_t s = p->pos; w32(p, 0);
    w32(p, n); for (int i = 0; i < n; i++) w_stream(p, c[i].id, c[i].type, c[i].w, c[i].h, c[i].format, c[i].usage, c[i].bufsize);
    w32(p, 0);                          /* operationMode NORMAL */
    w32(p, 1); { size_t s2 = p->pos; w32(p, 0); w32(p, 0); int32_t sz = (int32_t)(p->pos - s2); size_t e = p->pos; p->pos = s2; w32(p, sz); p->pos = e; }   /* sessionParams: empty */
    w32(p, 5);                          /* streamConfigCounter */
    w32(p, 0); w64(p, 0);               /* multiResolutionInputImage, logId */
    int32_t sz = (int32_t)(p->pos - s); size_t e = p->pos; p->pos = s; w32(p, sz); p->pos = e;
}
static void w_metadata(struct AParcel *p, const void *m, size_t len) {
    w32(p, 1); size_t s = p->pos; w32(p, 0);
    w32(p, (int32_t)len); pput(p, m, len); { uint8_t z[4] = { 0 }; if (len & 3) pput(p, z, 4 - (len & 3)); }
    int32_t sz = (int32_t)(p->pos - s); size_t e = p->pos; p->pos = s; w32(p, sz); p->pos = e;
}
/* a reply: the status header must be OK (or the expected error); returns the out parcel positioned after it */
static struct AParcel *call(AIBinder *b, uint32_t code, struct AParcel *in, int expect_ex, int expect_svc) {
    struct AParcel *i = in ? in : P(), *o = 0;
    AParcel *ip = (AParcel *)i, *op = 0;
    binder_status_t r = AIBinder_transact(b, code, &ip, &op, 0);
    (void)o;
    o = (struct AParcel *)op;
    if (r != 0) { CHECK(expect_ex == r); return o; }
    int32_t ex = r32(o);
    if (ex != expect_ex) fprintf(stderr, "call code %u: ex %d (want %d)\n", code, ex, expect_ex);
    CHECK(ex == expect_ex);
    if (ex == -8) CHECK(r32(o) == expect_svc);
    return o;
}
static struct AParcel *call_ok(AIBinder *b, uint32_t code, struct AParcel *in) { return call(b, code, in, 0, 0); }
static void *meta_get(const uint8_t *bytes, size_t len) { void *m = malloc(len + 16); memcpy(m, bytes, len); size_t l = len; CHECK(md_extras() && md_validate(m, &l) == 0); return m; }
static void *read_metadata(struct AParcel *o, size_t *len) {
    size_t end = open_p(o);
    int32_t n = r32(o); CHECK(n >= 0);
    uint8_t *b = malloc((size_t)n + 4); CHECK(o->pos + (size_t)((n + 3) & ~3) <= o->size);
    memcpy(b, o->d + o->pos, (size_t)n); o->pos += (size_t)((n + 3) & ~3);
    close_p(o, end);
    *len = (size_t)n; return b;
}

/* ================================================================================================ the test */
static void expect_yuv(struct fake_ahb *b, int w, int h) {
    uint32_t ys = (uint32_t)(w + YPAD);
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) CHECK(b->mem[(size_t)y * ys + (size_t)x] == FY);
        for (int x = w; x < (int)ys; x++) CHECK(b->mem[(size_t)y * ys + (size_t)x] == 0xAA);          /* the padding is untouched */
    }
    uint8_t *uv = b->mem + (size_t)ys * (uint32_t)h;
    for (int y = 0; y < h / 2; y++) for (int x = 0; x < w / 2; x++) { CHECK(uv[(size_t)y * ys + (size_t)x * 2] == FU); CHECK(uv[(size_t)y * ys + (size_t)x * 2 + 1] == FV); }
}
static void expect_rgba(struct fake_ahb *b, int w, int h) {
    int yy = FY - 16, v = FV - 128, u = FU - 128;
    uint8_t er = clamp8((298 * yy + 409 * v + 128) >> 8), eg = clamp8((298 * yy - 100 * u - 208 * v + 128) >> 8), eb = clamp8((298 * yy + 516 * u + 128) >> 8);
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) { uint8_t *o = b->mem + ((size_t)y * (w + RGBAPAD) + (size_t)x) * 4; CHECK(o[0] == er && o[1] == eg && o[2] == eb && o[3] == 255); }
        for (int x = w; x < w + RGBAPAD; x++) CHECK(b->mem[((size_t)y * (w + RGBAPAD) + (size_t)x) * 4] == 0xAA);
    }
}
static int g_rec_base;
static void check_result(uint32_t frame, int nbuf, const int *streams, const int64_t *ids, int expect_ok) {
    int idx;
    struct rec s = wait_rec(1, g_rec_base, &idx);                /* notify */
    struct AParcel *p = s.p;
    CHECK(r32(p) == 1); CHECK(r32(p) == 1); CHECK(r32(p) == 1);  /* one message, non-null, union tag shutter */
    size_t e = open_p(p);
    CHECK((uint32_t)r32(p) == frame); int64_t ts = r64(p); CHECK(ts > 0); CHECK(r64(p) == ts); CHECK(r32(p) == 0);
    close_p(p, e); CHECK(p->pos == p->size);
    int idx2;
    struct rec r = wait_rec(2, idx, &idx2);                      /* processCaptureResult, after the shutter */
    CHECK(idx2 > idx);
    p = r.p;
    CHECK(r32(p) == 1);
    e = open_p(p);
    CHECK((uint32_t)r32(p) == frame); CHECK(r64(p) == 0);        /* fmqResultSize 0: inline */
    size_t mlen; uint8_t *mb = read_metadata(p, &mlen);
    void *m = meta_get(mb, mlen);
    struct ro_entry re;
    CHECK(md_find(m, SENSOR_TIMESTAMP, &re) == 0 && re.count == 1);
    CHECK(md_find(m, CONTROL_AF_STATE, &re) == 0);
    free(m); free(mb);
    CHECK(r32(p) == nbuf);
    for (int i = 0; i < nbuf; i++) {
        size_t be = open_p(p);
        CHECK(r32(p) == streams[i]); CHECK(r64(p) == ids[i]);
        size_t he = open_p(p); CHECK(r32(p) == 0); CHECK(r32(p) == 0); close_p(p, he);           /* no handle */
        int st = r32(p); CHECK(st == (expect_ok ? 0 : 1));
        he = open_p(p); CHECK(r32(p) == 0); CHECK(r32(p) == 0); close_p(p, he);
        he = open_p(p); CHECK(r32(p) == 0); CHECK(r32(p) == 0); close_p(p, he);
        close_p(p, be);
    }
    { size_t ie = open_p(p); CHECK(r32(p) == -1); r64(p); size_t he = open_p(p); r32(p); r32(p); close_p(p, he); r32(p);
      he = open_p(p); r32(p); r32(p); close_p(p, he); he = open_p(p); r32(p); r32(p); close_p(p, he); close_p(p, ie); }     /* inputBuffer: streamId -1 */
    CHECK(r32(p) == 1);                                          /* partialResult */
    CHECK(r32(p) == 0);                                          /* physicalCameraMetadata[] */
    close_p(p, e); CHECK(p->pos == p->size);
    g_rec_base = idx2 + 1;
}
static void request(AIBinder *sess, uint32_t frame, const void *settings, size_t slen, int nbuf, const int *streams, const int64_t *ids, const int *tokens, int acquire_fd, int expect_ex, int expect_svc, int expect_n) {
    struct AParcel *in = P();
    w32(in, 1);
    w32(in, 1); size_t s = in->pos; w32(in, 0);
    w32(in, (int32_t)frame); w64(in, 0);
    if (settings) w_metadata(in, settings, slen); else w_metadata(in, "", 0);
    w_stream_buffer(in, -1, 0, -1, -1);                         /* inputBuffer: none */
    w32(in, 0); w32(in, 0);                                     /* inputWidth, inputHeight */
    w32(in, nbuf);
    for (int i = 0; i < nbuf; i++) w_stream_buffer(in, streams[i], ids[i], tokens[i], i == 0 ? acquire_fd : -1);
    w32(in, 0);                                                 /* physicalCameraSettings[] */
    int32_t sz = (int32_t)(in->pos - s); size_t e = in->pos; in->pos = s; w32(in, sz); in->pos = e;
    w32(in, 0);                                                 /* cachesToRemove[] */
    struct AParcel *o = call(sess, 8, in, expect_ex, expect_svc);
    if (expect_ex == 0) CHECK(r32(o) == expect_n);
    AParcel_delete((AParcel *)o);
}

int main(void) {
    signal(SIGPIPE, SIG_IGN);
    
    start_host();
    g_provider_class = AIBinder_Class_define("android.hardware.camera.provider.ICameraProvider", noop_create, noop_destroy, aemu_provider_transact);
    g_device_class = AIBinder_Class_define("android.hardware.camera.device.ICameraDevice", noop_create, noop_destroy, aemu_device_transact);
    g_session_class = AIBinder_Class_define("android.hardware.camera.device.ICameraDeviceSession", session_create, session_destroy, aemu_session_transact);
    AIBinder_Class *cbclass = AIBinder_Class_define("android.hardware.camera.device.ICameraDeviceCallback", 0, 0, cb_tx);
    AIBinder *provider = AIBinder_new(g_provider_class, 0);
    struct AParcel *o;

    /* meta transactions on every interface */
    o = call_ok(provider, T_VERSION, 0); CHECK(r32(o) == CAM_AIDL_VERSION);
    o = call(provider, 99, 0, UNKNOWN_TRANSACTION, 0);

    /* provider */
    { struct AParcel *in = P(); AIBinder *cb = AIBinder_new(cbclass, 0); w32(in, 0); in->pos = 0; AParcel_writeStrongBinder((AParcel *)in, cb); in->pos = 0; call_ok(provider, 1, in); }
    o = call_ok(provider, 2, 0); CHECK(r32(o) == 0);
    o = call_ok(provider, 3, 0);
    int nlens = r32(o);
    if (getenv("AEMU_TEST_LEGACY")) { CHECK(nlens == 2); printf("host_test (legacy bridge): 2 cameras, passed\n"); return 0; }
    CHECK(nlens == 4);
    for (int i = 0; i < 4; i++) { int32_t n = r32(o); char nm[64] = ""; CHECK(n > 0 && n < 60); memcpy(nm, o->d + o->pos, (size_t)n); o->pos += (size_t)(n + 4 - (n & 3)); char want[40]; snprintf(want, sizeof(want), "device@1.1/internal/%d", i); CHECK(!strcmp(nm, want)); }
    o = call_ok(provider, 6, 0); CHECK(r32(o) == 0);
    { struct AParcel *in = P(); w32(in, 0); o = call_ok(provider, 7, in); CHECK(r32(o) == 0); }
    { struct AParcel *in = P(); wstr(in, "device@1.1/internal/5"); call(provider, 4, in, -8, CS_ILLEGAL_ARGUMENT); }
    { struct AParcel *in = P(); wstr(in, "device@3.5/external/0"); call(provider, 4, in, -8, CS_ILLEGAL_ARGUMENT); }
    AIBinder *dev;
    { struct AParcel *in = P(); wstr(in, "device@1.1/internal/0"); o = call_ok(provider, 4, in); int32_t i = r32(o); dev = g_table[i]; CHECK(dev); }

    /* device */
    o = call_ok(dev, 1, 0);
    size_t clen; uint8_t *cb = read_metadata(o, &clen); void *chars = meta_get(cb, clen);
    { struct ro_entry e;
      CHECK(md_find(chars, LENS_FACING, &e) == 0 && ((uint8_t *)e.data)[0] == 1);                 /* host facing 0 = back = LENS_FACING_BACK 1 */
      CHECK(md_find(chars, SENSOR_ORIENTATION, &e) == 0 && ((int32_t *)e.data)[0] == 90);
      CHECK(md_find(chars, SCALER_AVAILABLE_STREAM_CONFIGURATIONS, &e) == 0 && e.count % 4 == 0 && e.count >= 4 * 8);
      CHECK(md_find(chars, JPEG_MAX_SIZE, &e) == 0);
      CHECK(md_find(chars, INFO_SUPPORTED_HARDWARE_LEVEL, &e) == 0);
      CHECK(md_find(chars, REQUEST_PARTIAL_RESULT_COUNT, &e) == 0 && ((int32_t *)e.data)[0] == 1);
      /* the Camera2 extras of the host lens */
      CHECK(md_find(chars, LENS_INFO_AVAILABLE_APERTURES, &e) == 0 && e.count == 1 && ((float *)e.data)[0] > 1.87f && ((float *)e.data)[0] < 1.89f);
      CHECK(md_find(chars, SENSOR_INFO_SENSITIVITY_RANGE, &e) == 0 && ((int32_t *)e.data)[0] == 100 && ((int32_t *)e.data)[1] == 6400);
      CHECK(md_find(chars, SENSOR_MAX_ANALOG_SENSITIVITY, &e) == 0 && ((int32_t *)e.data)[0] == 6400);
      CHECK(md_find(chars, SENSOR_INFO_COLOR_FILTER_ARRANGEMENT, &e) == 0 && ((uint8_t *)e.data)[0] == 3);
      CHECK(md_find(chars, INFO_SUPPORTED_HARDWARE_LEVEL, &e) == 0 && e.count == 1 && ((uint8_t *)e.data)[0] == 3);
      CHECK(md_find(chars, CONTROL_AF_AVAILABLE_MODES, &e) == 0 && e.count == 6);               /* off, auto, macro, video, picture, edof */
      { const uint8_t *m = e.data; CHECK(m[2] == 2 && m[5] == 5); }
      CHECK(md_find(chars, CONTROL_ZOOM_RATIO_RANGE, &e) == 0 && e.count == 2 && ((float *)e.data)[0] == 1.0f && ((float *)e.data)[1] == 10.0f);
      CHECK(md_find(chars, SENSOR_INFO_PIXEL_ARRAY_SIZE, &e) == 0 && ((int32_t *)e.data)[0] == 8192 && ((int32_t *)e.data)[1] == 6144);
      CHECK(md_find(chars, REQUEST_AVAILABLE_CHARACTERISTICS_KEYS, &e) == 0);
      { int zr = 0, cf = 0, ap = 0; const int32_t *k = e.data; for (size_t i = 0; i < e.count; i++) { zr += k[i] == CONTROL_ZOOM_RATIO_RANGE; cf += k[i] == SENSOR_INFO_COLOR_FILTER_ARRANGEMENT; ap += k[i] == LENS_INFO_AVAILABLE_APERTURES; }
        CHECK(zr == 1 && cf == 1 && ap == 1); }                                               /* listed once each, so getKeys() shows them */
      CHECK(md_find(chars, REQUEST_AVAILABLE_REQUEST_KEYS, &e) == 0);
      { int zr = 0; const int32_t *k = e.data; for (size_t i = 0; i < e.count; i++) zr += k[i] == CONTROL_ZOOM_RATIO; CHECK(zr == 1); }
      CHECK(md_find(chars, SCALER_AVAILABLE_STREAM_CONFIGURATIONS, &e) == 0);
      { int big = 0; const int32_t *k = e.data; for (size_t i = 0; i + 3 < e.count; i += 4) big += k[i] == 0x21 && k[i + 1] == 8192 && k[i + 2] == 6144; CHECK(big == 1); } }
    free(chars); free(cb);
    { /* lens 1 is the front camera without focus, lens 3 another rear one: each has its own characteristics */
      static const struct { int facing, orient; } want[3] = { { 0, 0 }, { 0, 0 }, { 0, 0 } }; (void)want;
      int lenses[2] = { 1, 3 };
      for (int k = 0; k < 2; k++) {
          char nm[40]; snprintf(nm, sizeof(nm), "device@1.1/internal/%d", lenses[k]);
          struct AParcel *in = P(); wstr(in, nm); struct AParcel *o2 = call_ok(provider, 4, in); AIBinder *d2 = g_table[r32(o2)];
          o2 = call_ok(d2, 1, 0); size_t l2; uint8_t *b2 = read_metadata(o2, &l2); void *m2 = meta_get(b2, l2); struct ro_entry e2;
          CHECK(md_find(m2, LENS_FACING, &e2) == 0 && ((uint8_t *)e2.data)[0] == (lenses[k] == 1 ? 0 : 1));       /* LENS_FACING: 0 front, 1 back */
          CHECK(md_find(m2, SENSOR_ORIENTATION, &e2) == 0 && ((int32_t *)e2.data)[0] == (lenses[k] == 1 ? 270 : 90));
          CHECK(md_find(m2, LENS_INFO_AVAILABLE_APERTURES, &e2) == 0 && ((float *)e2.data)[0] > 2.7f);               /* the table's value: nothing was reported */
          CHECK(md_find(m2, INFO_SUPPORTED_HARDWARE_LEVEL, &e2) == 0 && ((uint8_t *)e2.data)[0] == 0);              /* limited unless a level is claimed */
          free(m2); free(b2);
      }
    }
    { struct AParcel *in = P(); wstr(in, "x"); call(dev, 2, in, -8, CS_ILLEGAL_ARGUMENT); }
    o = call_ok(dev, 3, 0); { size_t e = open_p(o); CHECK(r32(o) == 50); CHECK(r32(o) == 0); close_p(o, e); }
    { struct cfgs good[2] = { { 0, 0, 640, 480, 0x23, 0, 0 }, { 1, 0, 1280, 960, 0x21, 0, 300000 } };
      struct AParcel *in = P(); w_config(in, good, 2); o = call_ok(dev, 4, in); CHECK(r32(o) == 1);
      struct cfgs bad[1] = { { 0, 0, 641, 479, 0x23, 0, 0 } };
      in = P(); w_config(in, bad, 1); o = call_ok(dev, 4, in); CHECK(r32(o) == 0);
      struct cfgs input[1] = { { 0, 1, 640, 480, 0x23, 0, 0 } };
      in = P(); w_config(in, input, 1); o = call_ok(dev, 4, in); CHECK(r32(o) == 0); }
    call(dev, 6, 0, -8, CS_OPERATION_NOT_SUPPORTED);
    call(dev, 7, 0, -8, CS_OPERATION_NOT_SUPPORTED);
    { struct AParcel *in = P(); w32(in, 1); o = call_ok(dev, 10, in); size_t l; uint8_t *b = read_metadata(o, &l); void *m = meta_get(b, l); struct ro_entry e;
      CHECK(md_find(m, CONTROL_CAPTURE_INTENT, &e) == 0 && ((uint8_t *)e.data)[0] == 1); free(m); free(b); }

    /* open: callback binder, one session at a time */
    AIBinder *cbb = AIBinder_new(cbclass, 0), *sess;
    { struct AParcel *in = P(); AParcel_writeStrongBinder((AParcel *)in, cbb); o = call_ok(dev, 5, in); int32_t i = r32(o); sess = g_table[i]; CHECK(sess); }
    { struct AParcel *in = P(); AParcel_writeStrongBinder((AParcel *)in, cbb); call(dev, 5, in, -8, CS_CAMERA_IN_USE); }
    o = call_ok(sess, T_VERSION, 0); CHECK(r32(o) == CAM_AIDL_VERSION);
    o = call_ok(sess, 5, 0); { size_t e = open_p(o); CHECK(r32(o) == 0); size_t he = open_p(o); CHECK(r32(o) == 0); CHECK(r32(o) == 0); close_p(o, he); CHECK(r32(o) == 1); CHECK(r32(o) == 0); close_p(o, e); }
    o = call_ok(sess, 6, 0);
    { struct AParcel *in = P(); w32(in, 0); o = call_ok(sess, 7, in); CHECK(r32(o) == 0); }
    call(sess, 10, 0, EX_UNSUPPORTED_OPERATION, 0);
    call_ok(sess, 11, 0);

    /* configureStreams: YCbCr preview, BLOB still, IMPLEMENTATION_DEFINED preview (RGBA), IMPLEMENTATION_DEFINED for a video encoder */
    struct cfgs cfg[4] = { { 0, 0, 640, 480, 0x23, 0, 0 }, { 1, 0, 1280, 960, 0x21, 0, 300000 }, { 2, 0, 320, 240, 0x22, 0x900, 0 }, { 3, 0, 1280, 720, 0x22, (int64_t)USAGE_VIDEO_ENCODER, 0 } };
    { struct AParcel *in = P(); w_config(in, cfg, 4); o = call_ok(sess, 2, in);
      CHECK(r32(o) == 4);
      static const int want_fmt[4] = { 0x23, 0x21, 1, 0x23 };
      for (int i = 0; i < 4; i++) {
          size_t e = open_p(o);
          CHECK(r32(o) == i); CHECK(r32(o) == want_fmt[i]);
          CHECK(r64(o) == (int64_t)(USAGE_CAMERA_OUTPUT | USAGE_CPU_WRITE_OFTEN)); CHECK(r64(o) == 0);
          CHECK(r32(o) == (i == 1 ? 2 : 4)); r32(o);
          int32_t sl = r32(o); CHECK(sl == 0); o->pos += 4;                     /* physicalCameraId "" */
          CHECK(r32(o) == 0); CHECK(r32(o) == 0); CHECK(r32(o) == -1);
          close_p(o, e);
      }
      CHECK(o->pos == o->size); }
    for (int i = 0; i < 500 && !g_host_preview_w; i++) usleep(2000);
    CHECK(g_host_preview_w == 1280 && g_host_preview_h == 720);             /* the host streams the biggest preview size */

    /* the template of the session, then a request with three buffers (one behind an acquire fence) */
    size_t tlen; uint8_t *tb;
    { struct AParcel *in = P(); w32(in, 1); o = call_ok(sess, 3, in); tb = read_metadata(o, &tlen); }
    int pipefd[2]; CHECK(!pipe(pipefd)); CHECK(write(pipefd[1], "x", 1) == 1);
    { int st[3] = { 0, 1, 2 }; int64_t id[3] = { 100, 101, 102 }; int tok[3] = { 1, 2, 3 };
      request(sess, 7, tb, tlen, 3, st, id, tok, pipefd[0], 0, 0, 1);
      check_result(7, 3, st, id, 1);
      struct fake_ahb *y = ahb_by_token(1), *j = ahb_by_token(2), *r = ahb_by_token(3);
      CHECK(y && j && r);
      CHECK(y->desc.format == 0x23 && y->desc.width == 640 && y->desc.height == 480);
      CHECK(j->desc.format == 0x21 && j->desc.width == 300000 && j->desc.height == 1);
      CHECK(r->desc.format == 1 && r->desc.width == 320);
      expect_yuv(y, 640, 480); expect_rgba(r, 320, 240);
      CHECK(!memcmp(j->mem, JPEG_FAKE, sizeof(JPEG_FAKE)));
      int32_t tail[2]; memcpy(tail, j->mem + 300000 - 8, 8);
      CHECK(tail[0] == 0xff && tail[1] == (int32_t)sizeof(JPEG_FAKE));
      CHECK(g_host_still_w == 1280 && g_host_still_h == 960);
      CHECK(!y->locked && !j->locked && !r->locked); }
    /* the second request has no settings and no handles: the cache serves the buffers by id */
    { int st[2] = { 0, 2 }; int64_t id[2] = { 100, 102 }; int tok[2] = { -1, -1 };
      request(sess, 8, 0, 0, 2, st, id, tok, -1, 0, 0, 1);
      check_result(8, 2, st, id, 1); }
    /* unknown stream and unknown buffer id are refused, nothing is queued */
    { int st[1] = { 9 }; int64_t id[1] = { 1 }; int tok[1] = { 5 };
      request(sess, 9, 0, 0, 1, st, id, tok, -1, -8, CS_ILLEGAL_ARGUMENT, 0); }
    { int st[1] = { 0 }; int64_t id[1] = { 4242 }; int tok[1] = { -1 };
      request(sess, 10, 0, 0, 1, st, id, tok, -1, -8, CS_ILLEGAL_ARGUMENT, 0); }
    /* the zoom ratio and a macro focus request reach the host as controls (settings made here: only what the HAL reads) */
    { void *m = md_alloc(8, 256); float zr = 2.5f; uint8_t af = 2; CHECK(m);
      CHECK(md_add(m, CONTROL_ZOOM_RATIO, &zr, 1) == 0 && md_add(m, CONTROL_AF_MODE, &af, 1) == 0);
      size_t l = md_size(m);
      int st[1] = { 0 }; int64_t id[1] = { 100 }; int tok[1] = { -1 };
      request(sess, 11, m, l, 1, st, id, tok, -1, 0, 0, 1);
      check_result(11, 1, st, id, 1);
      for (int i = 0; i < 500 && !(g_host_zoom == 250 && g_host_focus == 4); i++) usleep(4000);
      CHECK(g_host_zoom == 250 && g_host_focus == 4);                                    /* 2.5x, macro */
      /* above the range: held at the maximum the host list has */
      zr = 25.0f; m = md_alloc(8, 256); md_add(m, CONTROL_ZOOM_RATIO, &zr, 1); af = 0; md_add(m, CONTROL_AF_MODE, &af, 1);
      request(sess, 12, m, md_size(m), 1, st, id, tok, -1, 0, 0, 1);
      check_result(12, 1, st, id, 1);
      for (int i = 0; i < 500 && !(g_host_zoom == 1000 && g_host_focus == 6); i++) usleep(4000);
      CHECK(g_host_zoom == 1000 && g_host_focus == 6);                                   /* 10x, infinity (focus off on a lens that has infinity) */
    }
    call_ok(sess, 4, 0);                                                      /* flush */
    free(tb);
    CHECK(g_ahb_live <= 5);

    /* close frees the camera for the next open */
    o = call_ok(sess, 1, 0);
    { struct AParcel *in = P(); AParcel_writeStrongBinder((AParcel *)in, cbb); o = call_ok(dev, 5, in); int32_t i = r32(o); CHECK(g_table[i]); }
    g_host_ok = 0;
    printf("host_test: all checks passed (aidl version %d)\n", CAM_AIDL_VERSION);
    return 0;
}
