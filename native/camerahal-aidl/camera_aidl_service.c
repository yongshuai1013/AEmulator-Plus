/*
 * android.hardware.camera.provider-service.aemu - AIDL camera HAL of the native arm64 engine for Android 13 and newer.
 * Added for AEmulator Plus, 2026-12-05.
 *
 * What it is: the AIDL android.hardware.camera.provider.ICameraProvider/internal/0 (+ ICameraDevice, ICameraDeviceSession) that
 * cameraserver of Android 13..17 asks for, backed by the same host passthrough as the HIDL/HAL 3 stack: the phone's cameras over
 * the CAM2 bridge (/dev/aemu_camera, HostCameraBridge). The characteristics are what the phone reports (narrowed by the machine's
 * custom camera spec), streams come at the size the application configures, the frame rate, zoom, flash, focus mode and exposure
 * compensation of each request reach the phone, autofocus triggers run a real AF scan and BLOB streams are real Camera2 JPEGs.
 * The host side (parameter string -> characteristics, stream reader, stills, controls, templates) is the code of
 * ../camerahal-n64/camera_hal3_host.c, shared verbatim through host_core_a.h / host_core_b.h (sync-core.sh).
 *
 * What is new here, and why it is not the HIDL stack in a different coat:
 *  - no camera.device@3.x-impl / camera.provider@2.4-impl / HIDL libraries and no hwservicemanager: only libbinder_ndk, in the
 *    method of native/powerhal/power_service.c (no AOSP headers, no generated AIDL code; parcels are read and written with the
 *    parcel functions, laid out as the NDK backend lays them out, frozen android.hardware.camera.{provider,device} versions 1..4);
 *  - the application's buffers are NOT locked through the legacy gralloc module: every buffer arrives as an AIDL NativeHandle,
 *    is imported with AHardwareBuffer_createFromHandle (libnativewindow, so whatever mapper the guest has: gralloc 0 behind
 *    mapper 2, gralloc 4, the engine's gralloc 5) and written through AHardwareBuffer_lockPlanes (real plane addresses and strides);
 *  - metadata always travels inline (CameraMetadata.metadata): the request/result FMQs are answered with an empty descriptor, which
 *    cameraserver takes as "no FMQ" (fmqSettingsSize 0, fmqResultSize 0) and uses the inline path.
 *
 * Streams: IMPLEMENTATION_DEFINED is overridden to RGBA_8888 (YCbCr_420_888 when the consumer is a video encoder), YCbCr_420_888 and
 * BLOB are taken as asked. No input streams, no RAW, no offline sessions, no HAL buffer management, no physical cameras, no torch
 * (the flash is the flash mode of a request), no hot plug (cameraDeviceStatusChange is never sent). One camera per host lens (up to 8,
 * the bridge's INF2 lens list; a bridge without it gives one rear and one front camera).
 *
 * Transactions (FIRST_CALL_TRANSACTION + index in the AIDL file; the order of methods is the same in versions 1..4, newer versions
 * only append):
 *   ICameraProvider: 1 setCallback 2 getVendorTags 3 getCameraIdList 4 getCameraDeviceInterface 5 notifyDeviceStateChange
 *                    6 getConcurrentCameraIds 7 isConcurrentStreamCombinationSupported
 *   ICameraDevice:   1 getCameraCharacteristics 2 getPhysicalCameraCharacteristics 3 getResourceCost 4 isStreamCombinationSupported
 *                    5 open 6 openInjectionSession 7 setTorchMode 8 turnOnTorchWithStrengthLevel 9 getTorchStrengthLevel
 *                    (v4) 10 constructDefaultRequestSettings 11 isStreamCombinationWithSettingsSupported 12 getSessionCharacteristics
 *                    13 warmUp (oneway)
 *   ICameraDeviceSession: 1 close 2 configureStreams 3 constructDefaultRequestSettings 4 flush 5 getCaptureRequestMetadataQueue
 *                    6 getCaptureResultMetadataQueue 7 isReconfigurationRequired 8 processCaptureRequest 9 signalStreamFlush (oneway)
 *                    10 switchToOffline 11 repeatingRequestEnd (v3: 12 configureStreamsV2)
 *   0xffffff getInterfaceVersion, 0xfffffe getInterfaceHash on every interface.
 * Calls back into cameraserver: ICameraDeviceCallback 1 notify, 2 processCaptureResult.
 *
 * Not run on a device yet: the host test (tests/run.sh) checks every parcel this file writes against the AIDL layout and drives a
 * session end to end with a fake host bridge, fake binder and fake AHardwareBuffer.
 */
#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <pthread.h>
#include <dlfcn.h>
#include "../camerahal/transport.h"
#include "../camerahal-n64/camera_tags_aosp.h"

#ifndef CAM_AIDL_VERSION
#define CAM_AIDL_VERSION 1      /* interface version reported by getInterfaceVersion: 1 (Android 13) is a prefix of every later one */
#endif
#define EXPORT __attribute__((visibility("default")))
extern int cam_usleep(unsigned us) __asm__("usleep");
#define usleep cam_usleep

#define FORMAT_RGBA_8888 1
#define FORMAT_BLOB 0x21
#define FORMAT_IMPLEMENTATION_DEFINED 0x22
#define FORMAT_YCBCR_420_888 0x23
#define USAGE_CPU_WRITE_OFTEN 0x30ull
#define USAGE_VIDEO_ENCODER (1ull << 16)
#define USAGE_CAMERA_OUTPUT (1ull << 17)

/* ---------------------------------------------------------------------------------------------------------------- libbinder_ndk */
typedef struct AIBinder AIBinder;
typedef struct AIBinder_Class AIBinder_Class;
typedef struct AParcel AParcel;
typedef struct AStatus AStatus;
typedef int32_t binder_status_t;
extern AIBinder_Class *AIBinder_Class_define(const char *descriptor, void *(*on_create)(void *), void (*on_destroy)(void *),
                                             binder_status_t (*on_transact)(AIBinder *, uint32_t, const AParcel *, AParcel *));
extern AIBinder *AIBinder_new(const AIBinder_Class *c, void *args);
extern void *AIBinder_getUserData(AIBinder *b);
extern void AIBinder_markVintfStability(AIBinder *b);
extern void AIBinder_incStrong(AIBinder *b);
extern void AIBinder_decStrong(AIBinder *b);
extern binder_status_t AIBinder_prepareTransaction(AIBinder *b, AParcel **in);
extern binder_status_t AIBinder_transact(AIBinder *b, uint32_t code, AParcel **in, AParcel **out, uint32_t flags);
extern int32_t AServiceManager_addService(AIBinder *b, const char *instance);
extern bool ABinderProcess_setThreadPoolMaxThreadCount(uint32_t n);
extern void ABinderProcess_joinThreadPool(void);
extern void AParcel_delete(AParcel *p);
extern int32_t AParcel_getDataPosition(const AParcel *p);
extern int32_t AParcel_setDataPosition(const AParcel *p, int32_t pos);
extern int32_t AParcel_getDataSize(const AParcel *p);
extern int32_t AParcel_writeInt32(AParcel *p, int32_t v);
extern int32_t AParcel_writeInt64(AParcel *p, int64_t v);
extern int32_t AParcel_writeString(AParcel *p, const char *s, int32_t len);
extern int32_t AParcel_writeStrongBinder(AParcel *p, AIBinder *b);
extern int32_t AParcel_writeByteArray(AParcel *p, const int8_t *a, int32_t len);
extern int32_t AParcel_writeStatusHeader(AParcel *p, const AStatus *s);
extern int32_t AParcel_readInt32(const AParcel *p, int32_t *v);
extern int32_t AParcel_readInt64(const AParcel *p, int64_t *v);
extern int32_t AParcel_readString(const AParcel *p, void *data, bool (*alloc)(void *, int32_t, char **));
extern int32_t AParcel_readStrongBinder(const AParcel *p, AIBinder **b);
extern int32_t AParcel_readParcelFileDescriptor(const AParcel *p, int *fd);
extern AStatus *AStatus_newOk(void);
extern AStatus *AStatus_fromExceptionCode(int32_t code);
extern AStatus *AStatus_fromServiceSpecificError(int32_t code);
extern void AStatus_delete(AStatus *s);

/* ---------------------------------------------------------------------------------------------------------------- libnativewindow */
struct ahb_desc { uint32_t width, height, layers, format; uint64_t usage; uint32_t stride, rfu0; uint64_t rfu1; };
struct ahb_plane { void *data; uint32_t pixel_stride, row_stride; };
struct ahb_planes { uint32_t count; struct ahb_plane planes[4]; };
extern int AHardwareBuffer_createFromHandle(const struct ahb_desc *desc, const void *handle, int32_t method, void **out);
extern int AHardwareBuffer_lockPlanes(void *ahb, uint64_t usage, int32_t fence, const void *rect, struct ahb_planes *out);
extern int AHardwareBuffer_lock(void *ahb, uint64_t usage, int32_t fence, const void *rect, void **out);
extern int AHardwareBuffer_unlock(void *ahb, int32_t *fence);
extern void AHardwareBuffer_release(void *ahb);
extern void AHardwareBuffer_acquire(void *ahb);
#define AHB_CLONE 1

#define EX_ILLEGAL_ARGUMENT (-3)
#define EX_UNSUPPORTED_OPERATION (-7)
#define UNKNOWN_TRANSACTION (-74)
/* android.hardware.camera.common.Status, thrown as a service specific error */
#define CS_ILLEGAL_ARGUMENT 1
#define CS_CAMERA_IN_USE 2
#define CS_OPERATION_NOT_SUPPORTED 4
#define CS_INTERNAL_ERROR 6
#define T_VERSION 0xffffff
#define T_HASH 0xfffffe

/* ---------------------------------------------------------------------------------------------------------------- shared host core */
static uint32_t vendor_tag(const char *section, const char *name) { (void)section; (void)name; return 0; }
#include "host_core_a.h"

#define MAX_BUFS 8
#define QUEUE 16
#define MAX_STREAMS 8
#define CACHE 96

struct sbuf {                       /* one StreamBuffer of a request */
    int stream; int64_t id; void *ahb; int acquire;
};
struct request { uint32_t frame; int nbuf; struct sbuf bufs[MAX_BUFS]; void *settings; };
struct cache_ent { int stream; int64_t id; void *ahb; };
struct sstream { int id, format, w, h; unsigned buffer_size; int dataspace; };

/* the session of one open camera: host_core_b.h's functions use the fields up to `scratch` */
struct camera3 {
    int id, fd, hostw, hosth, picw, pich;
    volatile int running, streaming;
    pthread_t reader, worker, af;
    int reader_on, worker_on, af_on;
    pthread_mutex_t lock;
    unsigned char *frame; int fw, fh;
    volatile unsigned frame_seq;
    void *last;
    void *templates[7];
    struct ctl ctl;
    volatile int af_state;
    unsigned char *scratch;
    /* AIDL layer */
    AIBinder *cb;                    /* ICameraDeviceCallback */
    pthread_mutex_t cb_lock, q_lock, c_lock;
    struct request queue[QUEUE];
    volatile unsigned head, tail;
    struct sstream streams[MAX_STREAMS]; int nstreams;
    struct cache_ent cache[CACHE];
    volatile int closed;
};
#include "host_core_b.h"

/* ---------------------------------------------------------------------------------------------------------------- parcel helpers */
static void write_status(AParcel *out, AStatus *s) { AParcel_writeStatusHeader(out, s); AStatus_delete(s); }
static void ok(AParcel *out) { write_status(out, AStatus_newOk()); }
static void service_error(AParcel *out, int code) { write_status(out, AStatus_fromServiceSpecificError(code)); }
static void unsupported(AParcel *out) { write_status(out, AStatus_fromExceptionCode(EX_UNSUPPORTED_OPERATION)); }
static int32_t begin_parcelable(AParcel *out) { int32_t s = AParcel_getDataPosition(out); AParcel_writeInt32(out, 0); return s; }
static void end_parcelable(AParcel *out, int32_t start) {
    int32_t end = AParcel_getDataPosition(out);
    AParcel_setDataPosition(out, start); AParcel_writeInt32(out, end - start); AParcel_setDataPosition(out, end);
}
static int32_t args_left(const AParcel *in) {
    if (!in) return 0;
    int32_t size = AParcel_getDataSize(in), pos = AParcel_getDataPosition(in);
    return size > pos ? size - pos : 0;
}
static void write_bool(AParcel *out, int v) { AParcel_writeInt32(out, v ? 1 : 0); }
/* CameraMetadata: non-null marker, size, byte[] */
static void write_metadata(AParcel *out, const void *m, size_t len) {
    AParcel_writeInt32(out, 1);
    int32_t s = begin_parcelable(out);
    AParcel_writeByteArray(out, (const int8_t *)m, (int32_t)len);
    end_parcelable(out, s);
}
/* an empty android.hardware.common.NativeHandle: marker, size, fds[0], ints[0] */
static void write_empty_handle(AParcel *out) {
    AParcel_writeInt32(out, 1);
    int32_t s = begin_parcelable(out);
    AParcel_writeInt32(out, 0); AParcel_writeInt32(out, 0);
    end_parcelable(out, s);
}
/* StreamBuffer as a result carries no handle (the framework has it by bufferId) and no fences */
static void write_stream_buffer(AParcel *out, int stream, int64_t id, int status) {
    AParcel_writeInt32(out, 1);
    int32_t s = begin_parcelable(out);
    AParcel_writeInt32(out, stream); AParcel_writeInt64(out, id);
    write_empty_handle(out);
    AParcel_writeInt32(out, status);
    write_empty_handle(out); write_empty_handle(out);
    end_parcelable(out, s);
}
/* an MQDescriptor<byte, SynchronizedReadWrite> that describes no queue: grantors[0], an empty handle, quantum 1, flags 0 */
static void write_empty_queue(AParcel *out) {
    AParcel_writeInt32(out, 1);
    int32_t s = begin_parcelable(out);
    AParcel_writeInt32(out, 0);
    write_empty_handle(out);
    AParcel_writeInt32(out, 1); AParcel_writeInt32(out, 0);
    end_parcelable(out, s);
}

struct rstr { char *p; int32_t cap; };
static bool str_alloc(void *data, int32_t len, char **buf) {
    struct rstr *s = data;
    if (len <= 0 || len > s->cap) { *buf = 0; return len < 0; }       /* null string: fine, too long: failure */
    *buf = s->p; return true;
}
static int read_string(const AParcel *in, char *out, int32_t cap) {
    struct rstr s = { out, cap };
    out[0] = 0;
    return AParcel_readString(in, &s, str_alloc) == 0;
}
static int32_t rd32(const AParcel *in, int *good) { int32_t v = 0; if (*good && AParcel_readInt32(in, &v)) *good = 0; return v; }
static int64_t rd64(const AParcel *in, int *good) { int64_t v = 0; if (*good && AParcel_readInt64(in, &v)) *good = 0; return v; }
/* opens a parcelable: 1 = present ([end] is where it stops), 0 = null, -1 = broken */
static int rd_open(const AParcel *in, int *good, int32_t *end) {
    int32_t marker = rd32(in, good);
    if (!*good) return -1;
    if (!marker) return 0;
    int32_t start = AParcel_getDataPosition(in), size = rd32(in, good);
    if (!*good || size < 4 || start + size > AParcel_getDataSize(in)) { *good = 0; return -1; }
    *end = start + size;
    return 1;
}
static int more(const AParcel *in, int32_t end) { return AParcel_getDataPosition(in) < end; }
static void rd_close(const AParcel *in, int32_t end) { AParcel_setDataPosition(in, end); }

/* android.hardware.common.NativeHandle: the descriptors (dup'ed, ours to close) and the ints */
struct nhandle { int nfds, nints; int fds[8]; int ints[1024]; };
static void nh_close(struct nhandle *h) { for (int i = 0; i < h->nfds; i++) if (h->fds[i] >= 0) close(h->fds[i]); h->nfds = 0; }
static int read_handle(const AParcel *in, int *good, struct nhandle *h) {
    int32_t end;
    h->nfds = h->nints = 0;
    int o = rd_open(in, good, &end);
    if (o < 0) return 0;
    if (!o) return 1;
    int32_t nf = rd32(in, good);
    if (*good && (nf < 0 || nf > 8)) *good = 0;
    for (int i = 0; *good && i < nf; i++) {
        int fd = -1;
        if (AParcel_readParcelFileDescriptor(in, &fd)) *good = 0; else h->fds[h->nfds++] = fd;
    }
    int32_t ni = *good ? rd32(in, good) : 0;
    if (*good && (ni < 0 || ni > 1024)) *good = 0;
    for (int i = 0; *good && i < ni; i++) h->ints[h->nints++] = rd32(in, good);
    if (!*good) { nh_close(h); return 0; }
    rd_close(in, end);
    return 1;
}

/* ---------------------------------------------------------------------------------------------------------------- the host */
static int md_extra_ready;
static size_t (*md_size)(const void *m);
static int (*md_validate)(void *m, size_t *expected);
static int md_extras(void) {
    if (md_extra_ready) return md_extra_ready > 0;
    md_extra_ready = -1;
    if (!md_ready()) return 0;
    void *h = dlopen("libcamera_metadata.so", 2);
    if (!h) return 0;
    md_size = dlsym(h, "get_camera_metadata_size");
    md_validate = dlsym(h, "validate_camera_metadata_structure");
    if (!md_size || !md_validate) return 0;
    md_extra_ready = 1;
    return 1;
}
static int camera_count(void) {
    int n = count_cameras();
    if (n <= 0) { pthread_mutex_lock(&g_count_lock); g_count = -1; pthread_mutex_unlock(&g_count_lock); }   /* the bridge may come up later */
    return n < 0 ? 0 : n;
}
/* a request's settings: bytes of a camera_metadata_t, copied (aligned), validated; 0 when empty or broken */
static void *settings_from_bytes(const uint8_t *b, size_t len) {
    if (!len || len > (1u << 20) || !md_extras()) return 0;
    void *m = malloc(len + 16);
    if (!m) return 0;
    memcpy(m, b, len);
    if (md_validate(m, &len) != 0) { free(m); return 0; }
    return m;
}
static void *result_blob(const void *m, size_t *len) { *len = md_extras() && m ? md_size(m) : 0; return (void *)m; }

/* ---------------------------------------------------------------------------------------------------------------- buffers */
static void ahb_drop(void *ahb) { if (ahb) AHardwareBuffer_release(ahb); }
static struct sstream *find_stream(struct camera3 *d, int id) {
    for (int i = 0; i < d->nstreams; i++) if (d->streams[i].id == id) return &d->streams[i];
    return 0;
}
/* imports a handle for the stream; 0 on failure */
static void *import_buffer(struct camera3 *d, const struct sstream *s, struct nhandle *h) {
    int n = h->nfds + h->nints;
    int32_t *nh = malloc(12 + 4 * (size_t)n);
    if (!nh) return 0;
    nh[0] = 12; nh[1] = h->nfds; nh[2] = h->nints;
    memcpy(nh + 3, h->fds, 4 * (size_t)h->nfds);
    memcpy(nh + 3 + h->nfds, h->ints, 4 * (size_t)h->nints);
    struct ahb_desc desc;
    memset(&desc, 0, sizeof(desc));
    desc.layers = 1; desc.format = (uint32_t)s->format;
    desc.usage = USAGE_CAMERA_OUTPUT | USAGE_CPU_WRITE_OFTEN;
    if (s->format == FORMAT_BLOB) { desc.width = s->buffer_size ? s->buffer_size : (uint32_t)blob_capacity(d, s->w, s->h); desc.height = 1; desc.stride = desc.width; }
    else { desc.width = (uint32_t)s->w; desc.height = (uint32_t)s->h; desc.stride = (uint32_t)s->w; }
    void *ahb = 0;
    int e = AHardwareBuffer_createFromHandle(&desc, nh, AHB_CLONE, &ahb);
    free(nh);
    return e == 0 ? ahb : 0;
}
static void cache_put(struct camera3 *d, int stream, int64_t id, void *ahb) {
    pthread_mutex_lock(&d->c_lock);
    int free_slot = -1;
    for (int i = 0; i < CACHE; i++) {
        if (d->cache[i].ahb && d->cache[i].stream == stream && d->cache[i].id == id) { ahb_drop(d->cache[i].ahb); d->cache[i].ahb = ahb; pthread_mutex_unlock(&d->c_lock); return; }
        if (!d->cache[i].ahb && free_slot < 0) free_slot = i;
    }
    if (free_slot < 0) { free_slot = 0; ahb_drop(d->cache[0].ahb); }          /* a framework that never drops buffers: replace the oldest slot */
    d->cache[free_slot].stream = stream; d->cache[free_slot].id = id; d->cache[free_slot].ahb = ahb;
    pthread_mutex_unlock(&d->c_lock);
}
static void *cache_get(struct camera3 *d, int stream, int64_t id) {
    void *r = 0;
    pthread_mutex_lock(&d->c_lock);
    for (int i = 0; i < CACHE; i++) if (d->cache[i].ahb && d->cache[i].stream == stream && d->cache[i].id == id) { r = d->cache[i].ahb; AHardwareBuffer_acquire(r); break; }
    pthread_mutex_unlock(&d->c_lock);
    return r;
}
static void cache_remove(struct camera3 *d, int stream, int64_t id) {
    pthread_mutex_lock(&d->c_lock);
    for (int i = 0; i < CACHE; i++) if (d->cache[i].ahb && d->cache[i].stream == stream && d->cache[i].id == id) { ahb_drop(d->cache[i].ahb); d->cache[i].ahb = 0; }
    pthread_mutex_unlock(&d->c_lock);
}
static void cache_clear(struct camera3 *d) {
    pthread_mutex_lock(&d->c_lock);
    for (int i = 0; i < CACHE; i++) { ahb_drop(d->cache[i].ahb); d->cache[i].ahb = 0; }
    pthread_mutex_unlock(&d->c_lock);
}

/* ---- frames into the application's buffers, by the real plane layout ---- */
static void fill_rgba(const struct ahb_plane *p, int dw, int dh, const unsigned char *src, int sw, int sh) {
    unsigned char *base = p->data;
    if (!src) { for (int y = 0; y < dh; y++) for (int x = 0; x < dw; x++) { unsigned char *o = base + (size_t)y * p->row_stride + (size_t)x * 4; o[0] = o[1] = o[2] = 0; o[3] = 255; } return; }
    int x0, y0, cw, ch; crop_for(sw, sh, dw, dh, &x0, &y0, &cw, &ch);
    int *xmap = malloc(sizeof(int) * (size_t)dw);
    if (!xmap) return;
    for (int x = 0; x < dw; x++) xmap[x] = x0 + (int)((long)x * cw / dw);
    for (int y = 0; y < dh; y++) {
        int sy = y0 + (int)((long)y * ch / dh);
        const unsigned char *luma = src + (size_t)sy * sw, *chroma = src + (size_t)sw * sh + (size_t)(sy / 2) * sw;
        unsigned char *o = base + (size_t)y * p->row_stride;
        for (int x = 0; x < dw; x++, o += 4) {
            int sx = xmap[x];
            int yy = luma[sx] - 16; if (yy < 0) yy = 0;
            int v = chroma[sx & ~1] - 128, u = chroma[(sx & ~1) + 1] - 128;
            o[0] = clamp8((298 * yy + 409 * v + 128) >> 8);
            o[1] = clamp8((298 * yy - 100 * u - 208 * v + 128) >> 8);
            o[2] = clamp8((298 * yy + 516 * u + 128) >> 8);
            o[3] = 255;
        }
    }
    free(xmap);
}
/* planes: 0 = Y, 1 = Cb (U), 2 = Cr (V), each with its own pixel and row stride; the host frame is NV21 (V first in the chroma pairs) */
static void fill_yuv(const struct ahb_planes *pl, int dw, int dh, const unsigned char *src, int sw, int sh) {
    const struct ahb_plane *py = &pl->planes[0], *pu = &pl->planes[1], *pv = &pl->planes[2];
    if (!src) {
        for (int y = 0; y < dh; y++) memset((unsigned char *)py->data + (size_t)y * py->row_stride, 16, (size_t)dw);
        for (int y = 0; y < dh / 2; y++) for (int x = 0; x < dw / 2; x++) {
            ((unsigned char *)pu->data)[(size_t)y * pu->row_stride + (size_t)x * pu->pixel_stride] = 128;
            ((unsigned char *)pv->data)[(size_t)y * pv->row_stride + (size_t)x * pv->pixel_stride] = 128;
        }
        return;
    }
    int x0, y0, cw, ch; crop_for(sw, sh, dw, dh, &x0, &y0, &cw, &ch);
    for (int y = 0; y < dh; y++) {
        const unsigned char *row = src + (size_t)(y0 + (int)((long)y * ch / dh)) * sw + x0;
        unsigned char *o = (unsigned char *)py->data + (size_t)y * py->row_stride;
        for (int x = 0; x < dw; x++) o[x] = row[(int)((long)x * cw / dw)];
    }
    const unsigned char *suv = src + (size_t)sw * sh;
    for (int y = 0; y < dh / 2; y++) {
        const unsigned char *row = suv + (size_t)((y0 + (int)((long)(y * 2) * ch / dh)) / 2) * sw + x0;
        unsigned char *ou = (unsigned char *)pu->data + (size_t)y * pu->row_stride, *ov = (unsigned char *)pv->data + (size_t)y * pv->row_stride;
        for (int x = 0; x < dw / 2; x++) {
            int sx = ((int)((long)(x * 2) * cw / dw) / 2) * 2;
            ov[(size_t)x * pv->pixel_stride] = row[sx]; ou[(size_t)x * pu->pixel_stride] = row[sx + 1];
        }
    }
}
static int wait_fence(int fd) {
    if (fd < 0) return 1;
    struct pollfd p = { fd, POLLIN, 0 };
    int r;
    do r = poll(&p, 1, 2000); while (r < 0 && errno == EINTR);
    close(fd);
    return r > 0;
}

/* ---------------------------------------------------------------------------------------------------------------- callbacks to cameraserver */
static int callback(struct camera3 *d, uint32_t code, void (*fill)(AParcel *, void *), void *arg) {
    pthread_mutex_lock(&d->cb_lock);
    AIBinder *cb = d->cb;
    if (!cb || d->closed) { pthread_mutex_unlock(&d->cb_lock); return -1; }
    AParcel *in = 0, *out = 0;
    int e = AIBinder_prepareTransaction(cb, &in);
    if (!e) {
        fill(in, arg);
        e = AIBinder_transact(cb, code, &in, &out, 0);
        if (out) AParcel_delete(out);
    }
    pthread_mutex_unlock(&d->cb_lock);
    return e;
}
struct shutter { uint32_t frame; uint64_t ts; };
static void fill_shutter(AParcel *in, void *arg) {
    struct shutter *s = arg;
    AParcel_writeInt32(in, 1);                       /* NotifyMsg[1] */
    AParcel_writeInt32(in, 1);                       /* element: non-null */
    AParcel_writeInt32(in, 1);                       /* union tag: shutter */
    AParcel_writeInt32(in, 1);                       /* ShutterMsg: non-null */
    int32_t p = begin_parcelable(in);
    AParcel_writeInt32(in, (int32_t)s->frame); AParcel_writeInt64(in, (int64_t)s->ts); AParcel_writeInt64(in, (int64_t)s->ts);
    AParcel_writeInt32(in, 0);                       /* streamGroupState[] */
    end_parcelable(in, p);
}
struct errmsg { uint32_t frame; int stream, code; };
static void fill_error(AParcel *in, void *arg) {
    struct errmsg *e = arg;
    AParcel_writeInt32(in, 1);
    AParcel_writeInt32(in, 1);
    AParcel_writeInt32(in, 0);                       /* union tag: error */
    AParcel_writeInt32(in, 1);
    int32_t p = begin_parcelable(in);
    AParcel_writeInt32(in, (int32_t)e->frame); AParcel_writeInt32(in, e->stream); AParcel_writeInt32(in, e->code);
    end_parcelable(in, p);
}
struct result { uint32_t frame; void *meta; struct request *r; int status[MAX_BUFS]; };
static void fill_result(AParcel *in, void *arg) {
    struct result *x = arg;
    AParcel_writeInt32(in, 1);                       /* CaptureResult[1] */
    AParcel_writeInt32(in, 1);
    int32_t p = begin_parcelable(in);
    AParcel_writeInt32(in, (int32_t)x->frame);
    AParcel_writeInt64(in, 0);                       /* fmqResultSize: inline */
    size_t len = 0; const void *m = result_blob(x->meta, &len);
    write_metadata(in, m, len);
    AParcel_writeInt32(in, x->r->nbuf);
    for (int i = 0; i < x->r->nbuf; i++) write_stream_buffer(in, x->r->bufs[i].stream, x->r->bufs[i].id, x->status[i]);
    write_stream_buffer(in, -1, 0, 0);               /* inputBuffer: none */
    AParcel_writeInt32(in, 1);                       /* partialResult */
    AParcel_writeInt32(in, 0);                       /* physicalCameraMetadata[] */
    end_parcelable(in, p);
}

/* ---------------------------------------------------------------------------------------------------------------- the capture worker */
static void answer(struct camera3 *d, struct request *r) {
    int blob = 0, picw = 0, pich = 0;
    for (int i = 0; i < r->nbuf; i++) {
        struct sstream *s = find_stream(d, r->bufs[i].stream);
        if (s && s->format == FORMAT_BLOB) { blob = 1; picw = s->w; pich = s->h; }
    }
    if (r->settings) { if (d->last) md_free(d->last); d->last = r->settings; r->settings = 0; }

    /* the controls of this request: a new frame rate needs a new stream, the others go to the running one */
    struct ctl want = d->ctl; int trigger = 0;
    read_controls(d, d->last, &want, &trigger);
    int restart = want.fps_lo != d->ctl.fps_lo || want.fps_hi != d->ctl.fps_hi;
    int changed = want.zoom != d->ctl.zoom || want.flash != d->ctl.flash || want.focus != d->ctl.focus || want.ev != d->ctl.ev;
    d->ctl = want;
    if (restart && d->hostw) start_stream(d, d->hostw, d->hosth);
    else if (changed && d->fd >= 0) send_controls(d);
    if (trigger == 1 && cam_of(d)->af_auto && d->fd >= 0) {
        if (d->af_on) { pthread_join(d->af, 0); d->af_on = 0; }
        d->af_state = 3;        /* ACTIVE_SCAN */
        if (!pthread_create(&d->af, 0, af_worker, d)) d->af_on = 1; else d->af_state = 4;
    } else if (trigger == 2) d->af_state = 0;
    else if (!trigger && d->af_state != 3 && d->af_state != 4 && d->af_state != 5)
        d->af_state = (d->ctl.focus == 2 || d->ctl.focus == 3) ? 2 : 0;     /* continuous: PASSIVE_FOCUSED */

    unsigned fseq = d->frame_seq;
    unsigned char *jpeg = 0; unsigned jlen = 0; int jok = 0;
    if (blob) jok = take_still(d, picw, pich, &jpeg, &jlen) == 0;
    /* a third of a second at most for the next frame (nothing comes while the phone's camera permission is being asked) */
    for (int i = 0; i < 300 && d->running && d->frame_seq == fseq && d->fd >= 0; i++) usleep(1000);

    uint64_t ts = now_ns();
    struct shutter sh = { r->frame, ts };
    callback(d, 1, fill_shutter, &sh);                                  /* ICameraDeviceCallback.notify: before the result */

    struct result res;
    memset(&res, 0, sizeof(res));
    res.frame = r->frame; res.r = r;
    pthread_mutex_lock(&d->lock);
    for (int i = 0; i < r->nbuf; i++) {
        struct sbuf *b = &r->bufs[i];
        struct sstream *s = find_stream(d, b->stream);
        res.status[i] = 1;      /* BufferStatus.ERROR until filled */
        if (!s || !b->ahb) goto done;
        if (!wait_fence(b->acquire)) { b->acquire = -1; goto done; }
        b->acquire = -1;
        if (s->format == FORMAT_BLOB) {
            void *va = 0;
            unsigned cap = s->buffer_size ? s->buffer_size : blob_capacity(d, s->w, s->h);
            if (!jok || !jpeg || cap < jlen + 8) goto done;
            if (AHardwareBuffer_lock(b->ahb, USAGE_CPU_WRITE_OFTEN, -1, 0, &va) != 0 || !va) goto done;
            memcpy(va, jpeg, jlen);
            /* at the very end of the buffer: CameraBlob { int32 blobId = JPEG (0xff), int32 blobSizeBytes } */
            int32_t tail[2] = { 0x00ff, (int32_t)jlen };
            memcpy((char *)va + cap - sizeof(tail), tail, sizeof(tail));
            AHardwareBuffer_unlock(b->ahb, 0);
            res.status[i] = 0;
        } else {
            struct ahb_planes pl;
            memset(&pl, 0, sizeof(pl));
            if (AHardwareBuffer_lockPlanes(b->ahb, USAGE_CPU_WRITE_OFTEN, -1, 0, &pl) != 0) goto done;
            if (s->format == FORMAT_YCBCR_420_888) {
                if (pl.count >= 3 && pl.planes[0].data && pl.planes[1].data && pl.planes[2].data) { fill_yuv(&pl, s->w, s->h, d->frame, d->fw, d->fh); res.status[i] = 0; }
            } else if (pl.count >= 1 && pl.planes[0].data) { fill_rgba(&pl.planes[0], s->w, s->h, d->frame, d->fw, d->fh); res.status[i] = 0; }
            AHardwareBuffer_unlock(b->ahb, 0);
        }
        continue;
    done:
        ;
    }
    pthread_mutex_unlock(&d->lock);
    free(jpeg);
    for (int i = 0; i < r->nbuf; i++) { if (r->bufs[i].acquire >= 0) close(r->bufs[i].acquire); r->bufs[i].acquire = -1; }

    res.meta = result_metadata(d, ts);
    if (!res.meta) { struct errmsg e = { r->frame, -1, 3 }; callback(d, 1, fill_error, &e); }     /* ERROR_RESULT */
    callback(d, 2, fill_result, &res);                                   /* processCaptureResult */
    if (res.meta) md_free(res.meta);
    for (int i = 0; i < r->nbuf; i++) { ahb_drop(r->bufs[i].ahb); r->bufs[i].ahb = 0; }
}
static void *worker(void *arg) {
    struct camera3 *d = arg;
    while (d->running) {
        if (d->head == d->tail) { usleep(1000); continue; }
        struct request *r = &d->queue[d->head % QUEUE];
        answer(d, r);
        d->head++;
    }
    return 0;
}

/* ---------------------------------------------------------------------------------------------------------------- session */
static void session_defaults(struct camera3 *d, int id) {
    struct hostcam *h = &g_cam[id];
    d->id = id; d->fd = -1; d->running = 1;
    pthread_mutex_init(&d->lock, 0); pthread_mutex_init(&d->cb_lock, 0); pthread_mutex_init(&d->q_lock, 0); pthread_mutex_init(&d->c_lock, 0);
    /* the host's defaults: its own rate nearest 30 fps, no zoom, no flash, its focus mode, quality 90 */
    d->ctl.fps_lo = 15000; d->ctl.fps_hi = 30000;
    for (int i = 0; i < h->nfps; i++) if (h->fps[i][0] == h->fps[i][1] && h->fps[i][1] <= 30) { d->ctl.fps_lo = h->fps[i][0] * 1000; d->ctl.fps_hi = h->fps[i][1] * 1000; }
    d->ctl.zoom = 100; d->ctl.focus = h->af_pic ? 2 : h->af_auto ? 1 : 0; d->ctl.quality = 90;
}
static void session_stop(struct camera3 *d) {
    if (d->closed) return;
    d->closed = 1;
    d->running = 0;
    if (d->worker_on) { pthread_join(d->worker, 0); d->worker_on = 0; }
    if (d->af_on) { pthread_join(d->af, 0); d->af_on = 0; }
    stop_stream(d);
    for (unsigned i = d->head; i != d->tail; i++) {
        struct request *r = &d->queue[i % QUEUE];
        if (r->settings) md_free(r->settings);
        for (int k = 0; k < r->nbuf; k++) { ahb_drop(r->bufs[k].ahb); if (r->bufs[k].acquire >= 0) close(r->bufs[k].acquire); }
    }
    d->head = d->tail = 0;
    cache_clear(d);
    pthread_mutex_lock(&d->cb_lock);
    if (d->cb) { AIBinder_decStrong(d->cb); d->cb = 0; }
    pthread_mutex_unlock(&d->cb_lock);
}
static void session_free(struct camera3 *d) {
    session_stop(d);
    for (int i = 0; i < 7; i++) if (d->templates[i]) md_free(d->templates[i]);
    if (d->last) md_free(d->last);
    pthread_mutex_destroy(&d->lock); pthread_mutex_destroy(&d->cb_lock); pthread_mutex_destroy(&d->q_lock); pthread_mutex_destroy(&d->c_lock);
    free(d);
}

struct device { int id; volatile int in_use; struct camera3 tmpl; AIBinder *binder; };
struct session { struct camera3 *d; struct device *dev; };
static AIBinder_Class *g_provider_class, *g_device_class, *g_session_class;
static struct device g_devices[MAXCAM];

/* a Stream of StreamConfiguration (only what this HAL looks at) */
struct sconfig { int n; struct sstream s[MAX_STREAMS]; int bad; int mode; };
static int read_config(const AParcel *in, struct sconfig *c) {
    int good = 1; int32_t end;
    memset(c, 0, sizeof(*c));
    if (rd_open(in, &good, &end) != 1) return 0;
    int32_t n = rd32(in, &good);
    if (good && (n < 0 || n > MAX_STREAMS)) { c->bad = 1; n = 0; good = 0; }
    for (int i = 0; good && i < n; i++) {
        int32_t send;
        if (rd_open(in, &good, &send) != 1) { good = 0; break; }
        struct sstream *s = &c->s[c->n];
        int32_t type;
        s->id = rd32(in, &good); type = rd32(in, &good); s->w = rd32(in, &good); s->h = rd32(in, &good); s->format = rd32(in, &good);
        int64_t usage = rd64(in, &good); s->dataspace = rd32(in, &good); (void)rd32(in, &good) /* rotation */;
        char phys[64]; if (good && !read_string(in, phys, sizeof(phys))) good = 0;
        s->buffer_size = (uint32_t)rd32(in, &good);
        rd_close(in, send);
        if (!good) break;
        if (type != 0) c->bad = 1;
        if (s->format == FORMAT_IMPLEMENTATION_DEFINED) s->format = (usage & (int64_t)USAGE_VIDEO_ENCODER) ? FORMAT_YCBCR_420_888 : FORMAT_RGBA_8888;
        c->n++;
    }
    if (good) c->mode = rd32(in, &good);          /* operationMode comes after the streams */
    if (!good) { c->bad = 1; return 0; }
    if (c->mode == 1) c->bad = 1;                 /* constrained high speed: not offered */
    rd_close(in, end);
    return 1;
}
/* is every stream one the host camera offers; fills [hs] with the host-side view */
static int config_known(int id, const struct sconfig *c) {
    struct hostcam *h = &g_cam[id];
    if (c->bad || !c->n) return 0;
    for (int i = 0; i < c->n; i++) {
        const struct sstream *s = &c->s[i];
        int known = 0;
        if (s->format == FORMAT_BLOB) { for (int k = 0; k < h->njpg; k++) if (h->jpg[k].w == s->w && h->jpg[k].h == s->h) known = 1; }
        else if (s->format == FORMAT_RGBA_8888 || s->format == FORMAT_YCBCR_420_888) { for (int k = 0; k < h->nyuv; k++) if (h->yuv[k].w == s->w && h->yuv[k].h == s->h) known = 1; }
        if (!known) return 0;
    }
    return 1;
}
/* configure_streams of camera_hal3_host.c: the host streams the biggest preview size, stills are taken at the picture size */
static int configure(struct camera3 *d, const struct sconfig *c) {
    struct hostcam *h = cam_of(d);
    for (int i = 0; i < 500 && d->head != d->tail; i++) usleep(2000);
    int best_w = 0, best_h = 0, pw = 0, ph = 0;
    for (int i = 0; i < c->n; i++) {
        const struct sstream *s = &c->s[i];
        if (s->format == FORMAT_BLOB) { if ((long)s->w * s->h > (long)pw * ph) { pw = s->w; ph = s->h; } }
        else if ((long)s->w * s->h > (long)best_w * best_h) { best_w = s->w; best_h = s->h; }
    }
    if (!best_w) { best_w = h->yuv[h->nyuv - 1].w; best_h = h->yuv[h->nyuv - 1].h; }       /* only a picture: a small preview keeps the host light */
    if (!pw) { pw = h->jpg[h->njpg - 1].w; ph = h->jpg[h->njpg - 1].h; }
    int same = d->fd >= 0 && d->hostw == best_w && d->hosth == best_h && d->picw == pw && d->pich == ph;
    d->picw = pw; d->pich = ph;
    d->nstreams = c->n;
    memcpy(d->streams, c->s, sizeof(struct sstream) * (size_t)c->n);
    if (!same) { int e = start_stream(d, best_w, best_h); if (e) return e; }
    return 0;
}
static void write_hal_streams(AParcel *out, const struct sconfig *c) {
    AParcel_writeInt32(out, c->n);
    for (int i = 0; i < c->n; i++) {
        const struct sstream *s = &c->s[i];
        AParcel_writeInt32(out, 1);
        int32_t p = begin_parcelable(out);
        AParcel_writeInt32(out, s->id);
        AParcel_writeInt32(out, s->format);                                          /* overrideFormat */
        AParcel_writeInt64(out, (int64_t)(USAGE_CAMERA_OUTPUT | USAGE_CPU_WRITE_OFTEN));   /* producerUsage */
        AParcel_writeInt64(out, 0);                                                  /* consumerUsage */
        AParcel_writeInt32(out, s->format == FORMAT_BLOB ? 2 : 4);                   /* maxBuffers */
        AParcel_writeInt32(out, s->dataspace);                                       /* overrideDataSpace */
        AParcel_writeString(out, "", 0);                                             /* physicalCameraId */
        write_bool(out, 0);                                                          /* supportOffline */
        write_bool(out, 0);                                                          /* enableHalBufferManager */
        AParcel_writeInt32(out, -1);                                                 /* additionalOptions: null */
        end_parcelable(out, p);
    }
}
static void write_template(AParcel *out, struct camera3 *d, int type) {
    const void *t = type >= 1 && type <= 6 && md_extras() ? d_template(d, type) : 0;
    if (!t) { service_error(out, CS_ILLEGAL_ARGUMENT); return; }
    ok(out);
    write_metadata(out, t, md_size(t));
}

/* processCaptureRequest: parses every request, takes its buffers into the cache, queues it */
static int read_stream_buffer(const AParcel *in, int *good, struct camera3 *d, struct sbuf *b, int keep) {
    int32_t end;
    memset(b, 0, sizeof(*b)); b->acquire = -1;
    int o = rd_open(in, good, &end);
    if (o != 1) { *good = 0; return 0; }
    struct nhandle *h = malloc(sizeof(*h)), *af = malloc(sizeof(*af)), *rf = malloc(sizeof(*rf));
    int r = 0;
    if (!h || !af || !rf) goto out;
    b->stream = rd32(in, good); b->id = rd64(in, good);
    if (!*good || !read_handle(in, good, h)) goto out;
    (void)rd32(in, good);                                   /* status */
    if (!*good || !read_handle(in, good, af)) { nh_close(h); goto out; }
    if (!*good || !read_handle(in, good, rf)) { nh_close(h); nh_close(af); goto out; }
    nh_close(rf);                                           /* the release fence is the HAL's to give, not the framework's */
    if (af->nfds > 0) { b->acquire = af->fds[0]; for (int i = 1; i < af->nfds; i++) close(af->fds[i]); }
    if (h->nfds || h->nints) {
        struct sstream *s = find_stream(d, b->stream);
        void *ahb = s ? import_buffer(d, s, h) : 0;
        nh_close(h);
        if (ahb) { cache_put(d, b->stream, b->id, ahb); }
    }
    b->ahb = keep ? cache_get(d, b->stream, b->id) : 0;
    rd_close(in, end);
    r = 1;
out:
    free(h); free(af); free(rf);
    return r;
}
static int process_requests(const AParcel *in, struct camera3 *d, int *processed) {
    int good = 1;
    *processed = 0;
    int32_t n = rd32(in, &good);
    if (!good || n < 0 || n > QUEUE) return 0;
    pthread_mutex_lock(&d->q_lock);
    int result = 1;
    for (int i = 0; i < n && result; i++) {
        int32_t end;
        if (rd_open(in, &good, &end) != 1) { result = 0; break; }
        struct request q;
        memset(&q, 0, sizeof(q));
        q.frame = (uint32_t)rd32(in, &good);
        (void)rd64(in, &good);                              /* fmqSettingsSize: 0, the settings are inline */
        uint8_t *mb = 0; int32_t mlen = 0;
        int32_t mend;
        int mo = good ? rd_open(in, &good, &mend) : -1;
        if (mo == 1) {
            mlen = rd32(in, &good);
            if (good && mlen > 0 && mlen <= (1 << 20)) {
                mb = malloc((size_t)mlen + 4);
                for (int32_t k = 0; mb && good && k < mlen; k += 4) { int32_t w = rd32(in, &good); memcpy(mb + k, &w, (size_t)(mlen - k < 4 ? mlen - k : 4)); }
            } else if (good && mlen != 0 && mlen != -1) good = 0;
            rd_close(in, mend);
        } else if (mo < 0) good = 0;
        if (good) {
            struct sbuf ib;
            if (!read_stream_buffer(in, &good, d, &ib, 0)) good = 0;     /* inputBuffer: ignored, never asked for (no input streams) */
            else if (ib.acquire >= 0) close(ib.acquire);
        }
        (void)rd32(in, &good); (void)rd32(in, &good);                    /* inputWidth, inputHeight */
        int32_t nout = good ? rd32(in, &good) : 0;
        if (good && (nout < 1 || nout > MAX_BUFS)) good = 0;
        for (int k = 0; good && k < nout; k++) {
            if (!read_stream_buffer(in, &good, d, &q.bufs[k], 1)) { good = 0; break; }
            q.nbuf = k + 1;
        }
        if (good) {
            for (int k = 0; k < q.nbuf; k++) if (!q.bufs[k].ahb) { good = 0; break; }
        }
        if (good) {
            q.settings = mb ? settings_from_bytes(mb, (size_t)mlen) : 0;
            if (mb && !q.settings && mlen > 0) good = 0;
            if (!q.settings && !d->last && !d_template(d, 1)) good = 0;
        }
        free(mb);
        if (!good) {
            for (int k = 0; k < q.nbuf; k++) { ahb_drop(q.bufs[k].ahb); if (q.bufs[k].acquire >= 0) close(q.bufs[k].acquire); }
            result = 0; break;
        }
        rd_close(in, end);
        for (int w = 0; w < 2000 && d->tail - d->head >= QUEUE - 1 && !d->closed; w++) usleep(2000);
        if (d->tail - d->head >= QUEUE - 1) {
            for (int k = 0; k < q.nbuf; k++) { ahb_drop(q.bufs[k].ahb); if (q.bufs[k].acquire >= 0) close(q.bufs[k].acquire); }
            if (q.settings) md_free(q.settings);
            result = 0; break;
        }
        d->queue[d->tail % QUEUE] = q;
        d->tail++;
        (*processed)++;
    }
    pthread_mutex_unlock(&d->q_lock);
    return result;
}

/* ---------------------------------------------------------------------------------------------------------------- ICameraDeviceSession */
binder_status_t aemu_session_transact(AIBinder *b, uint32_t code, const AParcel *in, AParcel *out) {
    struct session *s = AIBinder_getUserData(b);
    struct camera3 *d = s ? s->d : 0;
    switch (code) {
    case T_VERSION: ok(out); AParcel_writeInt32(out, CAM_AIDL_VERSION); return 0;
    case T_HASH: ok(out); AParcel_writeString(out, "notfrozen", 9); return 0;
    }
    if (!d) { service_error(out, CS_INTERNAL_ERROR); return 0; }
    switch (code) {
    case 1:                                                 /* close */
        session_stop(d);
        if (s->dev) s->dev->in_use = 0;
        ok(out);
        return 0;
    case 2: case 12: {                                      /* configureStreams, configureStreamsV2 */
        struct sconfig c;
        if (d->closed || !read_config(in, &c) || !config_known(d->id, &c) || configure(d, &c)) { service_error(out, CS_ILLEGAL_ARGUMENT); return 0; }
        ok(out);
        if (code == 12) { AParcel_writeInt32(out, 1); int32_t p = begin_parcelable(out); write_hal_streams(out, &c); end_parcelable(out, p); }
        else write_hal_streams(out, &c);
        return 0;
    }
    case 3: {                                               /* constructDefaultRequestSettings(RequestTemplate) */
        int good = 1; int32_t type = rd32(in, &good);
        if (!good) { service_error(out, CS_ILLEGAL_ARGUMENT); return 0; }
        write_template(out, d, type);
        return 0;
    }
    case 4:                                                 /* flush: what is queued is answered, then it returns */
        for (int i = 0; i < 1000 && d->head != d->tail && !d->closed; i++) usleep(2000);
        ok(out);
        return 0;
    case 5: case 6:                                         /* the FMQs: none, everything goes inline */
        ok(out); write_empty_queue(out);
        return 0;
    case 7:                                                 /* isReconfigurationRequired: the session keys never matter here */
        ok(out); write_bool(out, 0);
        return 0;
    case 8: {                                               /* processCaptureRequest(CaptureRequest[], BufferCache[]) */
        int processed = 0;
        if (d->closed) { service_error(out, CS_INTERNAL_ERROR); return 0; }
        int good = process_requests(in, d, &processed);
        if (good) {                                          /* cachesToRemove, after the requests that may still use them */
            int g = 1; int32_t n = rd32(in, &g);
            for (int i = 0; g && i < n && i < 4096; i++) {
                int32_t end;
                if (rd_open(in, &g, &end) != 1) break;
                int32_t sid = rd32(in, &g); int64_t bid = rd64(in, &g);
                if (g) cache_remove(d, sid, bid);
                rd_close(in, end);
            }
        }
        if (!good && !processed) { service_error(out, CS_ILLEGAL_ARGUMENT); return 0; }
        ok(out); AParcel_writeInt32(out, processed);
        return 0;
    }
    case 9:                                                 /* signalStreamFlush (oneway): nothing to flush, no HAL buffer manager */
        return 0;
    case 10: unsupported(out); return 0;                    /* switchToOffline: no offline streams */
    case 11: ok(out); return 0;                             /* repeatingRequestEnd: the host streams on its own */
    }
    return UNKNOWN_TRANSACTION;
}
static void *session_create(void *args) { return args; }
static void session_destroy(void *data) {
    struct session *s = data;
    if (!s) return;
    if (s->d) session_free(s->d);
    if (s->dev) s->dev->in_use = 0;
    free(s);
}

/* ---------------------------------------------------------------------------------------------------------------- ICameraDevice */
static struct device *device_of(AIBinder *b) { return AIBinder_getUserData(b); }
static int streams_supported(int id, const AParcel *in) {
    struct sconfig c;
    return read_config(in, &c) && config_known(id, &c);
}
binder_status_t aemu_device_transact(AIBinder *b, uint32_t code, const AParcel *in, AParcel *out) {
    struct device *dev = device_of(b);
    switch (code) {
    case T_VERSION: ok(out); AParcel_writeInt32(out, CAM_AIDL_VERSION); return 0;
    case T_HASH: ok(out); AParcel_writeString(out, "notfrozen", 9); return 0;
    }
    if (!dev) { service_error(out, CS_INTERNAL_ERROR); return 0; }
    switch (code) {
    case 1: {                                               /* getCameraCharacteristics */
        const void *m = md_extras() ? static_info(dev->id) : 0;
        if (!m) { service_error(out, CS_INTERNAL_ERROR); return 0; }
        ok(out); write_metadata(out, m, md_size(m));
        return 0;
    }
    case 2: service_error(out, CS_ILLEGAL_ARGUMENT); return 0;      /* getPhysicalCameraCharacteristics: no physical cameras */
    case 3:                                                         /* getResourceCost */
        ok(out); AParcel_writeInt32(out, 1);
        { int32_t p = begin_parcelable(out); AParcel_writeInt32(out, 50); AParcel_writeInt32(out, 0); end_parcelable(out, p); }
        return 0;
    case 4: case 11:                                                /* isStreamCombinationSupported / ...WithSettings */
        ok(out); write_bool(out, streams_supported(dev->id, in));
        return 0;
    case 5: {                                                       /* open(ICameraDeviceCallback) */
        AIBinder *cb = 0;
        if (AParcel_readStrongBinder(in, &cb) || !cb) { service_error(out, CS_ILLEGAL_ARGUMENT); return 0; }
        if (!md_extras() || __sync_lock_test_and_set(&dev->in_use, 1)) { AIBinder_decStrong(cb); service_error(out, dev->in_use ? CS_CAMERA_IN_USE : CS_INTERNAL_ERROR); return 0; }
        struct session *s = calloc(1, sizeof(*s));
        struct camera3 *d = calloc(1, sizeof(*d));
        if (!s || !d) { free(s); free(d); dev->in_use = 0; AIBinder_decStrong(cb); service_error(out, CS_INTERNAL_ERROR); return 0; }
        session_defaults(d, dev->id);
        d->cb = cb;
        if (pthread_create(&d->worker, 0, worker, d)) { d->cb = 0; AIBinder_decStrong(cb); session_free(d); free(s); dev->in_use = 0; service_error(out, CS_INTERNAL_ERROR); return 0; }
        d->worker_on = 1;
        s->d = d; s->dev = dev;
        AIBinder *sb = AIBinder_new(g_session_class, s);
        if (!sb) { session_free(d); free(s); dev->in_use = 0; service_error(out, CS_INTERNAL_ERROR); return 0; }
        AIBinder_markVintfStability(sb);
        ok(out); AParcel_writeStrongBinder(out, sb);
        AIBinder_decStrong(sb);                                      /* the reply holds the reference that matters */
        return 0;
    }
    case 6: service_error(out, CS_OPERATION_NOT_SUPPORTED); return 0;          /* openInjectionSession */
    case 7: case 8: case 9: service_error(out, CS_OPERATION_NOT_SUPPORTED); return 0;   /* torch: the flash is a request's flash mode */
    case 10: {                                                      /* constructDefaultRequestSettings (v4) */
        int good = 1; int32_t type = rd32(in, &good);
        if (!good) { service_error(out, CS_ILLEGAL_ARGUMENT); return 0; }
        dev->tmpl.id = dev->id;
        write_template(out, &dev->tmpl, type);
        return 0;
    }
    case 12: unsupported(out); return 0;                            /* getSessionCharacteristics (v4) */
    case 13: return 0;                                              /* warmUp (v4, oneway) */
    }
    return UNKNOWN_TRANSACTION;
}
static void *noop_create(void *args) { return args; }
static void noop_destroy(void *data) { (void)data; }

/* ---------------------------------------------------------------------------------------------------------------- ICameraProvider */
#define NAME_FMT_PREFIX "device@1.1/internal/"
static int parse_name(const char *name) {
    size_t n = sizeof(NAME_FMT_PREFIX) - 1;
    if (strncmp(name, NAME_FMT_PREFIX, n)) return -1;
    const char *p = name + n;
    if (p[0] < '0' || p[0] > '9' || p[1]) return -1;
    return p[0] - '0';
}
binder_status_t aemu_provider_transact(AIBinder *b, uint32_t code, const AParcel *in, AParcel *out) {
    (void)b;
    switch (code) {
    case T_VERSION: ok(out); AParcel_writeInt32(out, CAM_AIDL_VERSION); return 0;
    case T_HASH: ok(out); AParcel_writeString(out, "notfrozen", 9); return 0;
    case 1: {                                               /* setCallback: no hot plug, no torch changes, the binder is not kept */
        AIBinder *cb = 0;
        if (AParcel_readStrongBinder(in, &cb) == 0 && cb) AIBinder_decStrong(cb);
        ok(out);
        return 0;
    }
    case 2: ok(out); AParcel_writeInt32(out, 0); return 0;                   /* getVendorTags */
    case 3: {                                               /* getCameraIdList */
        int n = camera_count();
        ok(out);
        AParcel_writeInt32(out, n);
        for (int i = 0; i < n; i++) { char nm[40]; memcpy(nm, NAME_FMT_PREFIX, sizeof(NAME_FMT_PREFIX) - 1); nm[sizeof(NAME_FMT_PREFIX) - 1] = (char)('0' + i); nm[sizeof(NAME_FMT_PREFIX)] = 0; AParcel_writeString(out, nm, (int32_t)strlen(nm)); }
        return 0;
    }
    case 4: {                                               /* getCameraDeviceInterface(String) */
        char nm[96];
        if (!read_string(in, nm, sizeof(nm))) { service_error(out, CS_ILLEGAL_ARGUMENT); return 0; }
        int id = parse_name(nm);
        if (id < 0 || id >= camera_count()) { service_error(out, CS_ILLEGAL_ARGUMENT); return 0; }
        struct device *dev = &g_devices[id];
        if (!dev->binder) {
            dev->id = id;
            dev->binder = AIBinder_new(g_device_class, dev);
            if (dev->binder) AIBinder_markVintfStability(dev->binder);
        }
        if (!dev->binder) { service_error(out, CS_INTERNAL_ERROR); return 0; }
        ok(out); AParcel_writeStrongBinder(out, dev->binder);       /* the provider keeps its own reference for good */
        return 0;
    }
    case 5: ok(out); return 0;                              /* notifyDeviceStateChange */
    case 6: ok(out); AParcel_writeInt32(out, 0); return 0;  /* getConcurrentCameraIds: none */
    case 7: ok(out); write_bool(out, 0); return 0;          /* isConcurrentStreamCombinationSupported */
    }
    return UNKNOWN_TRANSACTION;
}

/* ---------------------------------------------------------------------------------------------------------------- process */
#ifndef AEMU_HOST_TEST
extern long write(int fd, const void *buf, unsigned long n);
static void say(const char *s) { write(2, s, strlen(s)); }
static void say_int(int32_t v) { char b[16]; int i = 16; uint32_t u = v < 0 ? (uint32_t)0 - (uint32_t)v : (uint32_t)v; do { b[--i] = (char)('0' + u % 10); u /= 10; } while (u); if (v < 0) b[--i] = '-'; write(2, b + i, (unsigned long)(16 - i)); }
int main(int argc, char **argv, char **envp) {
    (void)argc; (void)argv; (void)envp;
    say("camera-aidl: build 1 (interface version "); say_int(CAM_AIDL_VERSION); say(")\n");
    ABinderProcess_setThreadPoolMaxThreadCount(4);
    g_provider_class = AIBinder_Class_define("android.hardware.camera.provider.ICameraProvider", noop_create, noop_destroy, aemu_provider_transact);
    g_device_class = AIBinder_Class_define("android.hardware.camera.device.ICameraDevice", noop_create, noop_destroy, aemu_device_transact);
    g_session_class = AIBinder_Class_define("android.hardware.camera.device.ICameraDeviceSession", session_create, session_destroy, aemu_session_transact);
    AIBinder *b = g_provider_class ? AIBinder_new(g_provider_class, 0) : 0;
    if (!b || !g_device_class || !g_session_class) { say("camera-aidl: no binder classes\n"); return 1; }
    AIBinder_markVintfStability(b);
    int32_t e = AServiceManager_addService(b, "android.hardware.camera.provider.ICameraProvider/internal/0");
    if (e) { say("camera-aidl: registration failed, status "); say_int(e); say(" (not declared in a VINTF manifest?)\n"); return 1; }
    say("camera-aidl: ICameraProvider/internal/0 registered\n");
    ABinderProcess_joinThreadPool();
    return 0;
}
/* what the NDK's crtbegin_dynamic.o provides (bionic libc/arch-common/bionic/crtbegin.c), as in native/powerhal/power_service.c */
extern __attribute__((noreturn)) void __libc_init(void *raw_args, void (*onexit)(void), int (*slingshot)(int, char **, char **), const void *structors);
typedef void init_func_t(int, char *[], char *[]);
typedef void fini_func_t(void);
__attribute__((section(".preinit_array"), used)) init_func_t *__PREINIT_ARRAY__[2] = { (init_func_t *)-1, 0 };
__attribute__((section(".init_array.0"), used)) init_func_t *__INIT_ARRAY__[2] = { (init_func_t *)-1, 0 };
__attribute__((section(".fini_array.0"), used)) fini_func_t *__FINI_ARRAY__[2] = { (fini_func_t *)-1, 0 };
__attribute__((used)) void *__dso_handle = 0;
__attribute__((used)) static void _start_main(void *raw_args) {
    struct { init_func_t **preinit_array; init_func_t **init_array; fini_func_t **fini_array; } array;
    array.preinit_array = __PREINIT_ARRAY__; array.init_array = __INIT_ARRAY__; array.fini_array = __FINI_ARRAY__;
    __libc_init(raw_args, 0, main, &array);
}
__asm__(".text; .global _start; .type _start,%function; _start:"
        "bti j; mov x29,#0; mov x30,#0; mov x0,sp; b _start_main; .size _start, .-_start");
#endif
