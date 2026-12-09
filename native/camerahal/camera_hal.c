/* AEmulator-owned HAL1 camera. Standard device ABI, host NV21/JPEG transport;
 * no vendor binaries, private sensor drivers or raw capture.
 * Modified for AEmulator Super Plus, 2026-10-11: video recording (I420 frames to the recorder).
 * Modified for AEmulator Plus, 2026-12-03: host passthrough ("CAM2"): the parameters (sizes, frame rates, zoom, flash, focus)
 * are the host camera's own, fetched from the bridge; preview, video and stills come at the sizes the guest picks. */
#include "abi.h"
#include "transport.h"
#include <stdlib.h>
#include <stdio.h>
#include <pthread.h>
#include <dlfcn.h>
#define EXPORT __attribute__((visibility("default")))
/* ARMv7 cores without a divide instruction call __aeabi_uidiv, which bionic's libc.so does not export (it lives in the
 * toolchain's runtime library, not linked here): a small shift-and-subtract one, private to this library. */
#if defined(__arm__) && !defined(__ARM_FEATURE_IDIV)
__attribute__((visibility("hidden"))) unsigned __aeabi_uidiv(unsigned n, unsigned d) {
    if (!d) return 0;
    unsigned q = 0, r = 0;
    for (int i = 31; i >= 0; i--) { r = (r << 1) | ((n >> i) & 1); if (r >= d) { r -= d; q |= 1u << i; } }
    return q;
}
#endif

#define MSG_ERROR 1
#define MSG_SHUTTER 2
#define MSG_FOCUS 4
#define MSG_PREVIEW 0x10
#define MSG_VIDEO_FRAME 0x20
#define MSG_JPEG 0x100
#define MSG_RAW_NOTIFY 0x200
/* frames lent to the recorder at once; it hands each back with release_recording_frame */
#define VIDEO_SLOTS 6

typedef struct {
    cam_device device;
    pthread_mutex_t mutex;
    pthread_mutex_t control;
    pthread_t thread;
    pthread_t execution;
    int in_worker;
    int id, fd, started, running, messages, capture, quality, rotation;
    /* the guest's current choices (validated against the host's lists) */
    int pw, ph, picw, pich, vw, vh, fps_lo, fps_hi, zoom_pct, flash, focus, ev;
    char *params;               /* the parameter string, kept current by set_parameters */
    pthread_t focus_thread; int focus_started;
    cam_notify notify; cam_data data; cam_timestamp timestamp; cam_allocate allocate; void *user;
    cam_window *window;
    /* recording: one shared memory of VIDEO_SLOTS frames, a slot is busy until the recorder releases it */
    int recording;
    unsigned video_bytes;       /* bytes of one slot (video size as I420) */
    cam_memory *video;
    int video_busy[VIDEO_SLOTS];
} camera_state;
EXPORT cam_module HMI;
static pthread_mutex_t metadata_mutex = PTHREAD_MUTEX_INITIALIZER;
static int camera_count = -1, camera_info[2][2];
static char *camera_params[2];
static const cam_gralloc *gralloc;
static pthread_mutex_t gralloc_mutex = PTHREAD_MUTEX_INITIALIZER;
/* the host camera's parameter string for [id] ("PRM2" + length + text); 0 when the bridge does not answer */
static char *fetch_params(unsigned id) {
    cam_request r = { .op = 3, .camera = id, .quality = 90, .width = CAM_WIDTH, .height = CAM_HEIGHT, .pic_width = CAM_WIDTH,
        .pic_height = CAM_HEIGHT, .fps_lo = 15000, .fps_hi = 30000, .zoom = 100 };
    int fd = cam_connect2(&r);
    if (fd < 0) return 0;
    unsigned char h[8]; char *text = 0;
    if (!cam_io(fd, h, 8, 0, 1500) && !memcmp(h, "PRM2", 4)) {
        unsigned n = cam_le32(h + 4);
        if (n >= 8 && n <= CAM_MAX_PARAMS && (text = malloc(n + 1))) {
            if (cam_io(fd, text, n, 0, 1500)) { free(text); text = 0; } else text[n] = 0;
        }
    }
    close(fd); return text;
}
static int count_cameras(void) {
    pthread_mutex_lock(&metadata_mutex);
    if (camera_count < 0) {
        int fd = cam_connect(0, 0, 0);
        if (fd >= 0) {
            unsigned char packet[24];
            if (!cam_io(fd, packet, 8, 0, 1000) && !memcmp(packet, "INF1", 4)) {
                unsigned n = cam_le32(packet + 4);
                if (n <= 2 && !cam_io(fd, packet + 8, n * 8, 0, 1000)) {
                    int valid = 1;
                    for (unsigned i = 0; i < n; i++) {
                        camera_info[i][0] = cam_le32(packet + 8 + i * 8);
                        camera_info[i][1] = cam_le32(packet + 12 + i * 8);
                        if (camera_info[i][0] < 0 || camera_info[i][0] > 1 || camera_info[i][1] < 0 ||
                            camera_info[i][1] > 270 || camera_info[i][1] % 90) valid = 0;
                    }
                    /* every camera needs its parameter set: a bridge that does not know "CAM2" is not the one this HAL ships with */
                    for (unsigned i = 0; valid && i < n; i++) if (!(camera_params[i] = fetch_params(i))) valid = 0;
                    if (valid) camera_count = n;
                    else for (unsigned i = 0; i < 2; i++) { free(camera_params[i]); camera_params[i] = 0; }
                }
            }
            close(fd);
        }
    }
    int n = camera_count < 0 ? 0 : camera_count;
    pthread_mutex_unlock(&metadata_mutex);
    return n;
}
static int get_info(int id, void *out) {
    if (!out || id < 0 || id >= count_cameras()) return -EINVAL;
#ifdef CAM_MODULE_24
    /* module API 2.4 (Android 7.1 openLegacy, the 8.x - 10 camera provider): the caller's structure has the new fields */
    cam_info_24 *q = out;
    q->facing = camera_info[id][0]; q->orientation = camera_info[id][1];
    q->device_version = 0x100;                      /* CAMERA_DEVICE_API_VERSION_1_0 */
    q->static_characteristics = 0;
    /* half of the total each: the camera service opens the other camera for a moment to read its parameters while an
     * application holds the first one; at the full cost (the default for an older module) that evicts the application */
    q->resource_cost = 50;
    q->conflicting_devices = 0; q->conflicting_devices_length = 0;
    return 0;
#else
    // HAL module version 1.0 only owns the original two fields (ICS allocates 8 bytes).
    int *p = out; p[0] = camera_info[id][0]; p[1] = camera_info[id][1];
    return 0;
#endif
}
static camera_state *state(cam_device *d) { return (camera_state *)d->priv; }
static int running(camera_state *s) { return __atomic_load_n(&s->running, __ATOMIC_ACQUIRE); }
static int worker_is_self(camera_state *s) {
    pthread_mutex_lock(&s->mutex);
    int result = s->in_worker && pthread_equal(s->execution, pthread_self());
    pthread_mutex_unlock(&s->mutex);
    return result;
}
static int load_gralloc(void) {
    pthread_mutex_lock(&gralloc_mutex);
    if (!gralloc) {
        void *lib = dlopen("libhardware.so", RTLD_NOW | RTLD_LOCAL);
        if (lib) {
            int (*get_module)(const char *, const cam_module_common **) = dlsym(lib, "hw_get_module");
            const cam_module_common *module = 0;
            if (get_module && !get_module("gralloc", &module) && module) gralloc = (const cam_gralloc *)module;
            if (!gralloc) dlclose(lib); // keep successful loader reference for the lifetime of the HAL
        }
    }
    int ok = gralloc && gralloc->lock && gralloc->unlock;
    pthread_mutex_unlock(&gralloc_mutex);
    return ok;
}
static int set_window(cam_device *d, cam_window *w) {
    if (w && (!w->geometry || !w->dequeue || !w->enqueue || !w->cancel || !load_gralloc())) return -ENOSYS;
    camera_state *s = state(d);
    pthread_mutex_lock(&s->mutex);
    int r = 0;
    if (w) {
        int minimum = 0;
        if (w->min_buffers) r = w->min_buffers(w, &minimum);
        if (!r && (minimum < 0 || minimum > 8)) r = -EINVAL;
        if (!r && w->usage) r = w->usage(w, 0x30); // CPU write often
        if (!r && w->buffer_count) r = w->buffer_count(w, minimum + 2);
        if (!r) r = w->geometry(w, s->pw, s->ph, 1 /* RGBA8888 */);
    }
    if (!r) s->window = w;
    pthread_mutex_unlock(&s->mutex);
    return r;
}
static unsigned char clamp_color(int value) { return value < 0 ? 0 : value > 255 ? 255 : value; }
/* [pw]x[ph] is the size of [nv21] (the stream's, which can differ from s->pw if the guest set a new size meanwhile) */
static int render(camera_state *s, const unsigned char *nv21, unsigned pw, unsigned ph) {
    int r = 0;
    pthread_mutex_lock(&s->mutex);
    cam_window *w = s->window;
    if (w) {
        const void **buffer = 0; int stride = 0; void *pixels = 0;
        r = w->dequeue(w, &buffer, &stride);
        if (!r) {
            if (!buffer || !*buffer || stride < (int)pw || stride > 16384) r = -EINVAL;
            if (!r && w->lock_buffer) r = w->lock_buffer(w, buffer);
            if (!r) r = gralloc->lock(gralloc, *buffer, 0x30, 0, 0, pw, ph, &pixels);
            if (!r && pixels) {
                for (unsigned y = 0; y < ph; y++) {
                    unsigned char *row = (unsigned char *)pixels + (size_t)y * stride * 4;
                    const unsigned char *luma = nv21 + (size_t)y * pw, *chroma = nv21 + (size_t)pw * ph + (size_t)(y / 2) * pw;
                    for (unsigned x = 0; x < pw; x++) {
                        int yy = luma[x] - 16;
                        if (yy < 0) yy = 0;
                        int v = chroma[x & ~1u] - 128, u = chroma[(x & ~1u) + 1] - 128;
                        unsigned char *p = row + x * 4;
                        p[0] = clamp_color((298 * yy + 409 * v + 128) >> 8);
                        p[1] = clamp_color((298 * yy - 100 * u - 208 * v + 128) >> 8);
                        p[2] = clamp_color((298 * yy + 516 * u + 128) >> 8); p[3] = 255;
                    }
                }
                r = gralloc->unlock(gralloc, *buffer);
            } else if (!r) { gralloc->unlock(gralloc, *buffer); r = -EFAULT; }
            if (!r) { r = w->enqueue(w, buffer); if (r) w->cancel(w, buffer); }
            else if (buffer) w->cancel(w, buffer);
        }
    }
    pthread_mutex_unlock(&s->mutex);
    return r;
}
static void callbacks(cam_device *d, cam_notify n, cam_data data, cam_timestamp ts, cam_allocate a, void *user) {
    camera_state *s = state(d); pthread_mutex_lock(&s->mutex);
    s->notify = n; s->data = data; s->timestamp = ts; s->allocate = a; s->user = user;
    pthread_mutex_unlock(&s->mutex);
}
static void enable(cam_device *d, int messages) {
    camera_state *s = state(d); pthread_mutex_lock(&s->mutex); s->messages |= messages; pthread_mutex_unlock(&s->mutex);
}
static void disable(cam_device *d, int messages) {
    camera_state *s = state(d); pthread_mutex_lock(&s->mutex); s->messages &= ~messages; pthread_mutex_unlock(&s->mutex);
}
static int enabled(cam_device *d, int messages) {
    camera_state *s = state(d); pthread_mutex_lock(&s->mutex);
    int r = (s->messages & messages) == messages; pthread_mutex_unlock(&s->mutex); return r;
}
static void notify(camera_state *s, int message, int ext1) {
    pthread_mutex_lock(&s->mutex);
    cam_notify cb = s->notify; void *user = s->user; int on = s->messages & message;
    pthread_mutex_unlock(&s->mutex);
    if (cb && on) cb(message, ext1, 0, user);
}
static void deliver(camera_state *s, int message, const unsigned char *data, unsigned size) {
    pthread_mutex_lock(&s->mutex);
    cam_allocate allocate = s->allocate; cam_data cb = s->data; void *user = s->user; int on = s->messages & message;
    pthread_mutex_unlock(&s->mutex);
    if (!allocate || !cb || !on) return;
    cam_memory *memory = allocate(-1, size, 1, user);
    if (memory) {
        if (memory->data && memory->size >= size) { memcpy(memory->data, data, size); cb(message, memory, 0, 0, user); }
        if (memory->release) memory->release(memory);
    }
}
/* NV21 (Y, then interleaved V/U) -> I420 (Y, U plane, V plane), scaled (nearest) when the recorder's size is not the
 * preview's: the recorder is told "yuv420p", which every software encoder takes as OMX_COLOR_FormatYUV420Planar. */
static void nv21_to_i420(const unsigned char *in, unsigned iw, unsigned ih, unsigned char *out, unsigned ow, unsigned oh) {
    const unsigned luma = ow * oh, quarter = luma / 4;
    unsigned char *u = out + luma, *v = out + luma + quarter;
    const unsigned char *vu = in + (size_t)iw * ih;
    if (iw == ow && ih == oh) {
        memcpy(out, in, luma);
        for (unsigned i = 0; i < quarter; i++) { v[i] = vu[2 * i]; u[i] = vu[2 * i + 1]; }
        return;
    }
    for (unsigned y = 0; y < oh; y++) {
        const unsigned char *src = in + (size_t)(y * ih / oh) * iw;
        for (unsigned x = 0; x < ow; x++) out[(size_t)y * ow + x] = src[x * iw / ow];
    }
    for (unsigned y = 0; y < oh / 2; y++) {
        const unsigned char *src = vu + (size_t)(y * (ih / 2) / (oh / 2)) * iw;
        for (unsigned x = 0; x < ow / 2; x++) {
            unsigned sx = (x * (iw / 2) / (ow / 2)) * 2;
            v[(size_t)y * (ow / 2) + x] = src[sx]; u[(size_t)y * (ow / 2) + x] = src[sx + 1];
        }
    }
}
static int64_t now_ns(void) {
    int64_t sec = 0; long nsec = 0;
    cam_monotonic(&sec, &nsec);   /* systemTime(SYSTEM_TIME_MONOTONIC), what CameraSource expects */
    return sec * 1000000000LL + nsec;
}
/* while recording: lend the frame to the recorder in a free slot (dropped when all slots are still out) */
static void deliver_video(camera_state *s, const unsigned char *nv21, unsigned pw, unsigned ph) {
    pthread_mutex_lock(&s->mutex);
    cam_timestamp cb = s->timestamp; void *user = s->user; cam_memory *video = s->video;
    unsigned vbytes = s->video_bytes, vw = s->vw, vh = s->vh;
    int on = s->recording && (s->messages & MSG_VIDEO_FRAME) && cb && video && video->data && vbytes, slot = -1;
    if (on) for (int i = 0; i < VIDEO_SLOTS; i++) if (!s->video_busy[i]) { slot = i; s->video_busy[i] = 1; break; }
    pthread_mutex_unlock(&s->mutex);
    if (slot < 0) return;
    nv21_to_i420(nv21, pw, ph, (unsigned char *)video->data + (size_t)slot * vbytes, vw, vh);
    cb(now_ns(), MSG_VIDEO_FRAME, video, (unsigned)slot, user);
}
/* a full-size still: the host takes a real Camera2 JPEG ("JPG2", EXIF orientation already in it) */
static int snapshot(camera_state *s) {
    pthread_mutex_lock(&s->mutex);
    cam_request q = { .op = 2, .camera = s->id, .quality = s->quality, .width = s->pw, .height = s->ph, .pic_width = s->picw,
        .pic_height = s->pich, .fps_lo = s->fps_lo, .fps_hi = s->fps_hi, .zoom = s->zoom_pct, .flash = s->flash,
        .focus = s->focus, .ev = s->ev, .rotation = s->rotation };
    pthread_mutex_unlock(&s->mutex);
    int fd = cam_connect2(&q);
    if (fd < 0) return fd;
    unsigned char header[24]; unsigned char *jpeg = 0; int r = cam_io(fd, header, 16, 0, 15000);
    if (!r && !memcmp(header, "ERR1", 4)) r = (int)cam_le32(header + 4);
    if (!r && memcmp(header, "JPG2", 4)) r = -EPROTO;
    if (!r) r = cam_io(fd, header + 16, 8, 0, 15000);   /* the rest of the 24-byte header: height, timestamp */
    unsigned size = !r ? cam_le32(header + 4) : 0;
    if (!r && (size < 2 || size > CAM_MAX_JPEG)) r = -EPROTO;
    if (!r) { jpeg = malloc(size); if (!jpeg) r = -ENOMEM; }
    if (!r) r = cam_io(fd, jpeg, size, 0, 30000);
    close(fd);
    if (!r && running(s)) {
        pthread_mutex_lock(&s->mutex); int capture = s->capture; s->capture = 0; pthread_mutex_unlock(&s->mutex);
        if (capture) { notify(s, MSG_SHUTTER, 0); notify(s, MSG_RAW_NOTIFY, 0); deliver(s, MSG_JPEG, jpeg, size); }
    }
    free(jpeg); return r;
}
static void *preview_thread(void *arg) {
    camera_state *s = arg;
    pthread_mutex_lock(&s->mutex); s->execution = pthread_self(); s->in_worker = 1;
    const unsigned pw = s->pw, ph = s->ph; pthread_mutex_unlock(&s->mutex);
    const unsigned bytes = pw * ph * 3 / 2;
    unsigned char *frame = malloc(bytes); int r = frame ? 0 : -ENOMEM;
    while (!r && running(s)) {
        unsigned char header[24];
        r = cam_io(s->fd, header, 16, 0, 5000);
        if (!r && !memcmp(header, "ERR1", 4)) r = (int)cam_le32(header + 4);
        if (!r && memcmp(header, "FRM2", 4)) r = -EPROTO;
        if (!r) r = cam_io(s->fd, header + 16, 8, 0, 2000);
        if (!r && (cam_le32(header + 4) != bytes || cam_le32(header + 8) != pw || cam_le32(header + 12) != ph)) r = -EPROTO;
        if (!r) r = cam_io(s->fd, frame, bytes, 0, 2000);
        if (r || !running(s)) break;
        r = render(s, frame, pw, ph);
        if (r) break;
        deliver(s, MSG_PREVIEW, frame, bytes);
        deliver_video(s, frame, pw, ph);
        pthread_mutex_lock(&s->mutex); int capture = s->capture; pthread_mutex_unlock(&s->mutex);
        /* the still goes over its own connection while the preview keeps running (the host does both at once) */
        if (capture) { int e = snapshot(s); if (e) { r = e; break; } }
    }
    if (r && running(s)) notify(s, MSG_ERROR, 1 /* CAMERA_ERROR_UNKNOWN */);
    __atomic_store_n(&s->running, 0, __ATOMIC_RELEASE);
    pthread_mutex_lock(&s->mutex);
    if (s->fd >= 0) { close(s->fd); s->fd = -1; }
    s->in_worker = 0;
    pthread_mutex_unlock(&s->mutex);
    free(frame); return 0;
}
static void stop_internal(cam_device *d) {
    camera_state *s = state(d);
    __atomic_store_n(&s->running, 0, __ATOMIC_RELEASE);
    pthread_mutex_lock(&s->mutex);
    if (s->fd >= 0) shutdown(s->fd, SHUT_RDWR);
    int started = s->started; pthread_t thread = s->thread;
    pthread_mutex_unlock(&s->mutex);
    if (started && !pthread_equal(thread, pthread_self())) {
        pthread_join(thread, 0);
        pthread_mutex_lock(&s->mutex); s->started = 0; s->capture = 0; pthread_mutex_unlock(&s->mutex);
    }
}
static void stop_preview(cam_device *d) {
    camera_state *s = state(d);
    // A callback may stop its own preview: don't wait behind a caller joining this thread.
    if (worker_is_self(s)) { stop_internal(d); return; }
    pthread_mutex_lock(&s->control); stop_internal(d); pthread_mutex_unlock(&s->control);
}
static cam_request current_request(camera_state *s, unsigned op) {
    cam_request q = { .op = op, .camera = s->id, .quality = s->quality, .width = s->pw, .height = s->ph, .pic_width = s->picw,
        .pic_height = s->pich, .fps_lo = s->fps_lo, .fps_hi = s->fps_hi, .zoom = s->zoom_pct, .flash = s->flash,
        .focus = s->focus, .ev = s->ev, .rotation = s->rotation };
    return q;
}
static int start_preview(cam_device *d) {
    camera_state *s = state(d);
    if (worker_is_self(s)) return -EBUSY;
    pthread_mutex_lock(&s->control);
    if (running(s)) { pthread_mutex_unlock(&s->control); return 0; }
    stop_internal(d);
    pthread_mutex_lock(&s->mutex);
    cam_window *w = s->window; int pw = s->pw, ph = s->ph;
    cam_request q = current_request(s, 1);
    pthread_mutex_unlock(&s->mutex);
    /* the window is sized to the preview the guest chose (it may have changed since set_preview_window) */
    if (w && w->geometry) { int g = w->geometry(w, pw, ph, 1 /* RGBA8888 */); if (g) { pthread_mutex_unlock(&s->control); return g; } }
    int fd = cam_connect2(&q);
    if (fd < 0) { pthread_mutex_unlock(&s->control); return fd; }
    pthread_mutex_lock(&s->mutex);
    s->fd = fd; s->capture = 0; __atomic_store_n(&s->running, 1, __ATOMIC_RELEASE);
    int r = pthread_create(&s->thread, 0, preview_thread, s);
    if (r) { __atomic_store_n(&s->running, 0, __ATOMIC_RELEASE); close(fd); s->fd = -1; }
    else s->started = 1;
    pthread_mutex_unlock(&s->mutex);
    pthread_mutex_unlock(&s->control);
    return -r;
}
/* zoom, frame rate, flash, focus mode and exposure of a running preview go to the host as they change */
static void send_controls(camera_state *s) {
    pthread_mutex_lock(&s->mutex); cam_request q = current_request(s, 4); pthread_mutex_unlock(&s->mutex);
    int fd = cam_connect2(&q);
    if (fd < 0) return;
    unsigned char ack[16]; cam_io(fd, ack, 16, 0, 1000); close(fd);
}
static int preview_enabled(cam_device *d) { return running(state(d)); }
/* metadata buffers are not offered: the recorder falls back to frames in shared memory */
static int metadata(cam_device *d, int on) { (void)d; return on ? -ENOSYS : 0; }
static int record(cam_device *d) {
    camera_state *s = state(d);
    pthread_mutex_lock(&s->mutex);
    int r = 0;
    if (!s->allocate || !s->timestamp) r = -ENOSYS;
    else {
        unsigned bytes = (unsigned)s->vw * s->vh * 3 / 2;
        /* the video size may have changed since the last recording: new slots then */
        if (s->video && s->video_bytes != bytes) { if (s->video->release) s->video->release(s->video); s->video = 0; }
        if (!s->video) {
            s->video = s->allocate(-1, bytes, VIDEO_SLOTS, s->user);
            if (!s->video || !s->video->data || s->video->size < (size_t)bytes * VIDEO_SLOTS) {
                if (s->video && s->video->release) s->video->release(s->video);
                s->video = 0; r = -ENOMEM;
            } else s->video_bytes = bytes;
        }
    }
    if (!r) { for (int i = 0; i < VIDEO_SLOTS; i++) s->video_busy[i] = 0; s->recording = 1; }
    pthread_mutex_unlock(&s->mutex);
    return r;
}
static void stop_record(cam_device *d) {
    camera_state *s = state(d); pthread_mutex_lock(&s->mutex); s->recording = 0; pthread_mutex_unlock(&s->mutex);
}
static int recording(cam_device *d) {
    camera_state *s = state(d); pthread_mutex_lock(&s->mutex); int r = s->recording; pthread_mutex_unlock(&s->mutex); return r;
}
/* the recorder gives back a frame by its data pointer (the start of the slot) */
static void release_frame(cam_device *d, const void *frame) {
    camera_state *s = state(d);
    pthread_mutex_lock(&s->mutex);
    if (s->video && s->video->data && frame && s->video_bytes) {
        const unsigned char *base = s->video->data, *p = frame;
        if (p >= base && p < base + (size_t)s->video_bytes * VIDEO_SLOTS) s->video_busy[(p - base) / s->video_bytes] = 0;
    }
    pthread_mutex_unlock(&s->mutex);
}
static int value(const char *params, const char *key, char *out, unsigned capacity);
/* real autofocus when the host lens focuses (focus-mode-values lists "auto"): asked of the host on a helper thread, the
 * result is reported as the focus callback; a fixed-focus host lens is reported focused at once */
static void *focus_worker(void *arg) {
    camera_state *s = arg;
    pthread_mutex_lock(&s->mutex); cam_request q = current_request(s, 5); pthread_mutex_unlock(&s->mutex);
    int ok = 1, fd = cam_connect2(&q);
    if (fd >= 0) {
        unsigned char ack[16];
        if (!cam_io(fd, ack, 16, 0, 6000) && !memcmp(ack, "ACK2", 4)) ok = (int)cam_le32(ack + 4) > 0;
        close(fd);
    }
    notify(s, MSG_FOCUS, ok);
    return 0;
}
static int focus(cam_device *d) {
    camera_state *s = state(d);
    char values[256];
    int has_af = s->params && value(s->params, "focus-mode-values", values, sizeof(values)) == 1 && strstr(values, "auto");
    if (!has_af || !running(s)) { notify(s, MSG_FOCUS, 1); return 0; }
    pthread_mutex_lock(&s->control);
    if (s->focus_started) { pthread_join(s->focus_thread, 0); s->focus_started = 0; }
    if (!pthread_create(&s->focus_thread, 0, focus_worker, s)) s->focus_started = 1; else notify(s, MSG_FOCUS, 1);
    pthread_mutex_unlock(&s->control);
    return 0;
}
static int cancel_focus(cam_device *d) { (void)d; return 0; }
static int take_picture(cam_device *d) {
    camera_state *s = state(d); if (!running(s)) return -ENODEV;
    pthread_mutex_lock(&s->mutex); s->capture = 1; pthread_mutex_unlock(&s->mutex); return 0;
}
static int cancel_picture(cam_device *d) {
    camera_state *s = state(d); pthread_mutex_lock(&s->mutex); s->capture = 0; pthread_mutex_unlock(&s->mutex); return 0;
}
static int value(const char *params, const char *key, char *out, unsigned capacity) {
    size_t k = strlen(key);
    for (const char *p = params; p && *p; ) {
        const char *end = strchr(p, ';'); if (!end) end = p + strlen(p);
        if ((size_t)(end - p) > k && !memcmp(p, key, k) && p[k] == '=') {
            unsigned n = end - p - k - 1;
            if (n >= capacity) return -1;
            memcpy(out, p + k + 1, n); out[n] = 0; return 1;
        }
        p = *end ? end + 1 : end;
    }
    return 0;
}
/* is [item] one of the comma-separated entries of [list]? ("(a,b)" entries are matched whole) */
static int in_list(const char *list, const char *item) {
    size_t n = strlen(item);
    if (!n) return 0;
    for (const char *p = list; p && *p; ) {
        int depth = 0; const char *q = p;
        while (*q && (*q != ',' || depth)) { if (*q == '(') depth++; if (*q == ')') depth--; q++; }
        if ((size_t)(q - p) == n && !memcmp(p, item, n)) return 1;
        p = *q ? q + 1 : q;
    }
    return 0;
}
/* the host's list for [key]-values, or "" */
static int values_of(const camera_state *s, const char *key, char *out, unsigned capacity) {
    char name[64]; snprintf(name, sizeof(name), "%s-values", key);
    out[0] = 0;
    return s->params && value(s->params, name, out, capacity) == 1;
}
/* replace the value of [key] in the kept parameter string (the key exists: the host's set always lists it) */
static void store(camera_state *s, const char *key, const char *val) {
    if (!s->params) return;
    size_t k = strlen(key);
    for (char *p = s->params; *p; ) {
        char *end = strchr(p, ';'); if (!end) end = p + strlen(p);
        if ((size_t)(end - p) > k && !memcmp(p, key, k) && p[k] == '=') {
            size_t head = (p - s->params) + k + 1, rest = strlen(end);
            char *n = malloc(head + strlen(val) + rest + 1);
            if (!n) return;
            memcpy(n, s->params, head); strcpy(n + head, val); strcpy(n + head + strlen(val), end);
            free(s->params); s->params = n; return;
        }
        p = *end ? end + 1 : end;
    }
}
static int parse_size(const char *v, int *w, int *h) {
    char *end; long a = strtol(v, &end, 10);
    if (*end != 'x' || a < 2 || a > 16384) return 0;
    long b = strtol(end + 1, &end, 10);
    if (*end || b < 2 || b > 16384) return 0;
    *w = a; *h = b; return 1;
}
static int parse_int(const char *v, long min, long max, long *out) {
    char *end; long n = strtol(v, &end, 10);
    if (!*v || *end || n < min || n > max) return 0;
    *out = n; return 1;
}
static int set_parameters(cam_device *d, const char *params) {
    if (!params || strlen(params) > 16384) return -EINVAL;
    camera_state *s = state(d);
    char v[256], list[2048];
    int pw, ph, picw, pich, vw, vh;
    pthread_mutex_lock(&s->mutex);
    pw = s->pw; ph = s->ph; picw = s->picw; pich = s->pich; vw = s->vw; vh = s->vh;
    int fps_lo = s->fps_lo, fps_hi = s->fps_hi, zoom = s->zoom_pct, flash = s->flash, focus_mode = s->focus, ev = s->ev;
    int rotation = s->rotation, quality = s->quality;
    pthread_mutex_unlock(&s->mutex);
    long n; int found;
    /* sizes: only what the host lists */
    found = value(params, "preview-size", v, sizeof(v));
    if (found < 0) return -EINVAL;
    if (found) { values_of(s, "preview-size", list, sizeof(list)); if (!in_list(list, v) || !parse_size(v, &pw, &ph)) return -EINVAL; }
    found = value(params, "picture-size", v, sizeof(v));
    if (found < 0) return -EINVAL;
    if (found) { values_of(s, "picture-size", list, sizeof(list)); if (!in_list(list, v) || !parse_size(v, &picw, &pich)) return -EINVAL; }
    found = value(params, "video-size", v, sizeof(v));
    if (found < 0) return -EINVAL;
    if (found) { values_of(s, "video-size", list, sizeof(list)); if (!in_list(list, v) || !parse_size(v, &vw, &vh)) return -EINVAL; }
    found = value(params, "preview-format", v, sizeof(v));
    if (found < 0 || (found && strcmp(v, "yuv420sp"))) return -EINVAL;
    found = value(params, "picture-format", v, sizeof(v));
    if (found < 0 || (found && strcmp(v, "jpeg"))) return -EINVAL;
    /* frame rate: the range the guest asks for, else a steady rate of the one it asks for */
    int have_range = 0;
    found = value(params, "preview-fps-range", v, sizeof(v));
    if (found < 0) return -EINVAL;
    if (found) {
        char shown[sizeof(v) + 4]; snprintf(shown, sizeof(shown), "(%s)", v);
        values_of(s, "preview-fps-range", list, sizeof(list));
        long lo, hi; char *comma = strchr(v, ',');
        if (!comma) return -EINVAL;
        *comma = 0;
        if (!in_list(list, shown) || !parse_int(v, 1000, 960000, &lo) || !parse_int(comma + 1, 1000, 960000, &hi) || hi < lo) return -EINVAL;
        fps_lo = lo; fps_hi = hi; have_range = 1;
    }
    found = value(params, "preview-frame-rate", v, sizeof(v));
    if (found < 0) return -EINVAL;
    if (found && !have_range) {
        /* only when the range key did not come with it; a rate with no matching range keeps the current one */
        long fps;
        values_of(s, "preview-frame-rate", list, sizeof(list));
        if (parse_int(v, 1, 960, &fps) && in_list(list, v)) {
            values_of(s, "preview-fps-range", list, sizeof(list));
            char steady[40]; snprintf(steady, sizeof(steady), "(%ld,%ld)", fps * 1000, fps * 1000);
            if (in_list(list, steady)) { fps_lo = fps * 1000; fps_hi = fps * 1000; }
        }
    }
    found = value(params, "focus-mode", v, sizeof(v));
    if (found < 0) return -EINVAL;
    if (found) {
        values_of(s, "focus-mode", list, sizeof(list));
        if (!in_list(list, v)) return -EINVAL;
        focus_mode = !strcmp(v, "auto") ? 1 : !strcmp(v, "continuous-picture") ? 2 : !strcmp(v, "continuous-video") ? 3 : 0;
    }
    found = value(params, "flash-mode", v, sizeof(v));
    if (found < 0) return -EINVAL;
    if (found) {
        values_of(s, "flash-mode", list, sizeof(list));
        if (!in_list(list, v)) return -EINVAL;
        flash = !strcmp(v, "auto") ? 1 : !strcmp(v, "on") ? 2 : !strcmp(v, "torch") ? 3 : 0;
    }
    found = value(params, "zoom", v, sizeof(v));
    if (found < 0) return -EINVAL;
    char zoom_list[1024]; zoom_list[0] = 0;
    if (s->params && value(s->params, "zoom-ratios", zoom_list, sizeof(zoom_list)) != 1) zoom_list[0] = 0;
    if (found) {
        /* the index into zoom-ratios (percent, 100 = 1x) */
        long max_zoom = 0, index;
        char mz[16]; if (s->params && value(s->params, "max-zoom", mz, sizeof(mz)) == 1) parse_int(mz, 0, 1000, &max_zoom);
        if (!parse_int(v, 0, max_zoom, &index)) return -EINVAL;
        const char *p = zoom_list;
        for (long i = 0; i < index && p; i++) { p = strchr(p, ','); if (p) p++; }
        long pct = p ? strtol(p, 0, 10) : 100;
        zoom = pct >= 100 ? (int)pct : 100;
    }
    found = value(params, "exposure-compensation", v, sizeof(v));
    if (found < 0) return -EINVAL;
    if (found) {
        long lo = 0, hi = 0; char b[16];
        if (s->params && value(s->params, "min-exposure-compensation", b, sizeof(b)) == 1) parse_int(b, -64, 64, &lo);
        if (s->params && value(s->params, "max-exposure-compensation", b, sizeof(b)) == 1) parse_int(b, -64, 64, &hi);
        if (!parse_int(v, lo, hi, &n)) return -EINVAL;
        ev = n;
    }
    found = value(params, "rotation", v, sizeof(v));
    if (found < 0) return -EINVAL;
    if (found) { if (!parse_int(v, 0, 270, &n) || n % 90) return -EINVAL; rotation = n; }
    found = value(params, "jpeg-quality", v, sizeof(v));
    if (found < 0) return -EINVAL;
    if (found) { if (!parse_int(v, 1, 100, &n)) return -EINVAL; quality = n; }

    pthread_mutex_lock(&s->mutex);
    int restart = running(s) && (pw != s->pw || ph != s->ph || fps_lo != s->fps_lo || fps_hi != s->fps_hi);
    int controls = running(s) && (zoom != s->zoom_pct || flash != s->flash || focus_mode != s->focus || ev != s->ev);
    s->pw = pw; s->ph = ph; s->picw = picw; s->pich = pich; s->vw = vw; s->vh = vh;
    s->fps_lo = fps_lo; s->fps_hi = fps_hi; s->zoom_pct = zoom; s->flash = flash; s->focus = focus_mode; s->ev = ev;
    s->rotation = rotation; s->quality = quality;
    /* keep the string get_parameters hands out in step with what was accepted */
    char t[64];
    snprintf(t, sizeof(t), "%dx%d", pw, ph); store(s, "preview-size", t);
    snprintf(t, sizeof(t), "%dx%d", picw, pich); store(s, "picture-size", t);
    snprintf(t, sizeof(t), "%dx%d", vw, vh); store(s, "video-size", t);
    snprintf(t, sizeof(t), "%d,%d", fps_lo, fps_hi); store(s, "preview-fps-range", t);
    snprintf(t, sizeof(t), "%d", fps_hi / 1000); store(s, "preview-frame-rate", t);
    if (value(params, "focus-mode", t, sizeof(t)) == 1) store(s, "focus-mode", t);
    if (value(params, "flash-mode", t, sizeof(t)) == 1) store(s, "flash-mode", t);
    if (value(params, "zoom", t, sizeof(t)) == 1) store(s, "zoom", t);
    snprintf(t, sizeof(t), "%d", ev); store(s, "exposure-compensation", t);
    snprintf(t, sizeof(t), "%d", rotation); store(s, "rotation", t);
    snprintf(t, sizeof(t), "%d", quality); store(s, "jpeg-quality", t);
    pthread_mutex_unlock(&s->mutex);
    if (restart && !worker_is_self(s)) { stop_preview(d); start_preview(d); }   /* a new preview size or rate needs a new stream */
    else if (controls) send_controls(s);
    return 0;
}
static char *get_parameters(cam_device *d) {
    camera_state *s = state(d);
    pthread_mutex_lock(&s->mutex);
    char *p = s->params ? strdup(s->params) : 0;
    pthread_mutex_unlock(&s->mutex);
    return p;
}
static void put_parameters(cam_device *d, char *params) { (void)d; free(params); }
static int command(cam_device *d, int cmd, int a1, int a2) {
    (void)d; (void)a2;
    return cmd == 3 && a1 >= 0 && a1 <= 270 && a1 % 90 == 0 ? 0 : -ENOSYS;
}
static void release(cam_device *d) { stop_record(d); stop_preview(d); }
static int dump(cam_device *d, int fd) { (void)d; (void)fd; return 0; }
static int close_camera(cam_device_common *d) {
    camera_state *s = state((cam_device *)d);
    if (worker_is_self(s)) return -EBUSY;
    stop_record(&s->device); stop_preview(&s->device);
    if (s->focus_started) { pthread_join(s->focus_thread, 0); s->focus_started = 0; }
    if (s->video && s->video->release) s->video->release(s->video);
    free(s->params);
    pthread_mutex_destroy(&s->control); pthread_mutex_destroy(&s->mutex); free(s); return 0;
}
static cam_ops operations = {
    set_window, callbacks, enable, disable, enabled, start_preview, stop_preview, preview_enabled,
    metadata, record, stop_record, recording, release_frame, focus, cancel_focus,
    take_picture, cancel_picture, set_parameters, get_parameters, put_parameters, command, release, dump
};
static int open_camera(const cam_module_common *module, const char *name, cam_device_common **out) {
    if (!out || !name || name[0] < '0' || name[0] > '1' || name[1]) return -EINVAL;
    int id = name[0] - '0'; if (id >= count_cameras()) return -ENODEV;
    camera_state *s = calloc(1, sizeof(*s)); if (!s) return -ENOMEM;
    int r = pthread_mutex_init(&s->mutex, 0); if (r) { free(s); return -r; }
    r = pthread_mutex_init(&s->control, 0); if (r) { pthread_mutex_destroy(&s->mutex); free(s); return -r; }
    s->device.common.tag = 0x48574454; s->device.common.version = 0x100;
    s->device.common.module = (cam_module_common *)module; s->device.common.close = close_camera;
    s->device.ops = &operations; s->device.priv = s;
    s->id = id; s->fd = -1; s->quality = 90;
    /* start from the host's defaults: its own parameter string, sizes and rates as it lists them */
    s->params = strdup(camera_params[id]);
    char v[64];
    int ok = s->params != 0;
    if (ok) { value(s->params, "preview-size", v, sizeof(v)); ok = parse_size(v, &s->pw, &s->ph); }
    if (ok) { value(s->params, "picture-size", v, sizeof(v)); ok = parse_size(v, &s->picw, &s->pich); }
    if (ok) { value(s->params, "video-size", v, sizeof(v)); ok = parse_size(v, &s->vw, &s->vh); }
    if (ok) {
        value(s->params, "preview-fps-range", v, sizeof(v));
        char *comma = strchr(v, ','); long lo = 0, hi = 0;
        ok = comma && (*comma = 0, parse_int(v, 1000, 960000, &lo) && parse_int(comma + 1, 1000, 960000, &hi));
        s->fps_lo = lo; s->fps_hi = hi;
    }
    if (!ok) { free(s->params); pthread_mutex_destroy(&s->control); pthread_mutex_destroy(&s->mutex); free(s); return -EPROTO; }
    s->zoom_pct = 100; s->flash = 0;
    value(s->params, "focus-mode", v, sizeof(v));
    s->focus = !strcmp(v, "auto") ? 1 : !strcmp(v, "continuous-picture") ? 2 : !strcmp(v, "continuous-video") ? 3 : 0;
    *out = &s->device.common; return 0;
}
static cam_methods methods = { open_camera };
#ifdef CAM_MODULE_24
static int mod_set_callbacks(const void *callbacks) { (void)callbacks; return 0; }
static int mod_set_torch(const char *id, int on) { (void)id; (void)on; return -ENOSYS; }   /* no flash unit to drive */
/* Camera.openLegacy (Sony's camera on 7.1 asks for the HAL 1 device by name): the only device there is */
static int mod_open_legacy(const cam_module_common *module, const char *id, uint32_t hal, cam_device_common **out) {
    (void)hal; return open_camera(module, id, out);
}
#endif
EXPORT cam_module HMI = {
    .common = { .tag = 0x48574d54,
#ifdef CAM_MODULE_24
        .version = 0x204,    /* CAMERA_MODULE_API_VERSION_2_4 */
#else
        .version = 0x100,
#endif
        .hal_version = 0,
        .id = "camera", .name = "AEmulator host camera", .author = "AEmulator Sunset", .methods = &methods },
    .count = count_cameras, .info = get_info,
#ifdef CAM_MODULE_24
    .set_callbacks = mod_set_callbacks, .open_legacy = mod_open_legacy, .set_torch_mode = mod_set_torch,
#endif
};
