/*
 * libcamera.so for Android 2.3 (API 9-10, AOSP CameraHardwareInterface): the phone's cameras for the guest, host passthrough.
 * Added for AEmulator Plus, 2026-12-05. Builds against the AOSP 2.3.7 headers (fetch-headers.py), talks CAM2 to the bridge
 * (HostCameraBridge, /dev/aemu_camera) through host_client.c: the parameters are the phone camera's own (sizes, rates, zoom,
 * flash, focus), preview frames come at the chosen size, pictures are real Camera2 JPEGs.
 *
 * 2.3's CameraService has no HAL module: it links the three C functions below. Preview is memory based (useOverlay() false):
 * frames go into the preview heap as YCbCr 4:2:0 semi-planar (NV21) and out as CAMERA_MSG_PREVIEW_FRAME.
 *
 * Added 2026-12-07: Android 2.0 - 2.2 (API 5-8). Their CameraHardwareInterface has the same virtual functions as 2.3.7 (diffed
 * against android-2.1_r2 and android-2.2.3_r2); only the way CameraService finds the HAL differs: one C function,
 * openCameraHardware(), no HAL_* and one camera. build.sh variants: gb (2.3), froyo (-DCAM_FROYO, libcamera_client),
 * eclair (-DCAM_FROYO -DCAM_EARLY_UI, headers in include/ui, CameraParameters in libui).
 * Not for HTC's 2.3 (its CameraParameters differ: engines/gb/libcamera.so), nor Samsung's/Qualcomm's with their own symbols.
 */
#include <binder/IMemory.h>
#include <binder/MemoryBase.h>
#include <binder/MemoryHeapBase.h>
#ifdef CAM_EARLY_UI
namespace android { class ISurface; }
#include <ui/Camera.h>              /* Android 2.0 / 2.1: Camera and CameraParameters live in libui */
#include <ui/CameraParameters.h>
#else
#include <camera/Camera.h>
#include <camera/CameraParameters.h>
#endif
#include <utils/RefBase.h>
#include <utils/String8.h>
#include <utils/String16.h>
#include <utils/Vector.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <time.h>
#include "host_client.h"

#define EXPORT __attribute__((visibility("default")))
extern "C" int cam_usleep_(unsigned) __asm__("usleep");
extern "C" int cam_clock_gettime_(int, void *) __asm__("clock_gettime");

/* no libstdc++ in a bionic of 2.3 */
EXPORT void *operator new(unsigned n) { return malloc(n); }
EXPORT void operator delete(void *p) { free(p); }
extern "C" EXPORT void __cxa_pure_virtual() { for (;;) {} }
extern "C" void *__dso_handle = 0;
extern "C" EXPORT int __aeabi_atexit(void *, void (*)(void *), void *) { return 0; }

namespace android {

typedef void (*notify_callback)(int32_t, int32_t, int32_t, void *);
typedef void (*data_callback)(int32_t, const sp<IMemory> &, void *);
typedef void (*data_callback_timestamp)(nsecs_t, int32_t, const sp<IMemory> &, void *);

class Overlay;
class CameraHardwareInterface : public virtual RefBase {
public:
    virtual ~CameraHardwareInterface() { }
    virtual sp<IMemoryHeap> getPreviewHeap() const = 0;
    virtual sp<IMemoryHeap> getRawHeap() const = 0;
    virtual void setCallbacks(notify_callback, data_callback, data_callback_timestamp, void *) = 0;
    virtual void enableMsgType(int32_t) = 0;
    virtual void disableMsgType(int32_t) = 0;
    virtual bool msgTypeEnabled(int32_t) = 0;
    virtual status_t startPreview() = 0;
    virtual bool useOverlay() { return false; }
    virtual status_t setOverlay(const sp<Overlay> &) { return BAD_VALUE; }
    virtual void stopPreview() = 0;
    virtual bool previewEnabled() = 0;
    virtual status_t startRecording() = 0;
    virtual void stopRecording() = 0;
    virtual bool recordingEnabled() = 0;
    virtual void releaseRecordingFrame(const sp<IMemory> &) = 0;
    virtual status_t autoFocus() = 0;
    virtual status_t cancelAutoFocus() = 0;
    virtual status_t takePicture() = 0;
    virtual status_t cancelPicture() = 0;
    virtual status_t setParameters(const CameraParameters &) = 0;
    virtual CameraParameters getParameters() const = 0;
    virtual status_t sendCommand(int32_t, int32_t, int32_t) = 0;
    virtual void release() = 0;
    virtual status_t dump(int fd, const Vector<String16> &args) const = 0;
};

#define SLOTS 4

static char *g_params[2]; static int g_info[2][2]; static int g_count = -1;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;

static int count_cameras() {
    pthread_mutex_lock(&g_lock);
    if (g_count < 0) {
        int n = hc_info(g_info);
        for (int i = 0; i < n; i++) if (!(g_params[i] = hc_params(i))) { n = 0; break; }
        g_count = n;
    }
    int n = g_count;
    pthread_mutex_unlock(&g_lock);
    return n;
}
static bool in_list(const char *list, const char *item) {
    if (!list || !item || !*item) return false;
    size_t n = strlen(item);
    for (const char *p = list; *p; ) {
        const char *e = strchr(p, ','); if (!e) e = p + strlen(p);
        if ((size_t)(e - p) == n && !memcmp(p, item, n)) return true;
        p = *e ? e + 1 : e;
    }
    return false;
}

class AemuCamera : public CameraHardwareInterface {
public:
    explicit AemuCamera(int id) : mId(id), mFd(-1), mPreviewing(false), mRecording(false), mMsgs(0), mNotify(0), mData(0), mDataTs(0), mUser(0),
        mThreadOn(false), mStop(false), mSeq(0) {
        mParams.unflatten(String8(g_params[id]));
        mParams.set("preview-format", "yuv420sp");
        memset(&mState, 0, sizeof(mState));
        mState.id = id; mState.quality = 90; mState.zoom = 100;
        mParams.getPreviewSize(&mState.pw, &mState.ph);
        mParams.getPictureSize(&mState.picw, &mState.pich);
        int lo = 15000, hi = 30000; sscanf(mParams.get("preview-fps-range") ? mParams.get("preview-fps-range") : "", "%d,%d", &lo, &hi);
        mState.fps_lo = lo; mState.fps_hi = hi;
        const char *f = mParams.get("focus-mode");
        mState.focus = f && !strcmp(f, "auto") ? 1 : f && !strcmp(f, "continuous-picture") ? 2 : f && !strcmp(f, "continuous-video") ? 3 : 0;
        pthread_mutex_init(&mMutex, 0);
        makeHeap();
    }
    virtual ~AemuCamera() { release(); pthread_mutex_destroy(&mMutex); }

    virtual sp<IMemoryHeap> getPreviewHeap() const { return mHeap; }
    virtual sp<IMemoryHeap> getRawHeap() const { return 0; }
    virtual void setCallbacks(notify_callback n, data_callback d, data_callback_timestamp t, void *u) {
        pthread_mutex_lock(&mMutex); mNotify = n; mData = d; mDataTs = t; mUser = u; pthread_mutex_unlock(&mMutex);
    }
    virtual void enableMsgType(int32_t m) { pthread_mutex_lock(&mMutex); mMsgs |= m; pthread_mutex_unlock(&mMutex); }
    virtual void disableMsgType(int32_t m) { pthread_mutex_lock(&mMutex); mMsgs &= ~m; pthread_mutex_unlock(&mMutex); }
    virtual bool msgTypeEnabled(int32_t m) { pthread_mutex_lock(&mMutex); bool r = (mMsgs & m) != 0; pthread_mutex_unlock(&mMutex); return r; }

    virtual status_t startPreview() {
        if (mPreviewing) return NO_ERROR;
        makeHeap();
        int fd = hc_stream(&mState);
        if (fd < 0) return fd;
        mFd = fd; mStop = false;
        if (pthread_create(&mThread, 0, &AemuCamera::run, this)) { hc_close(fd); mFd = -1; return NO_MEMORY; }
        mThreadOn = true; mPreviewing = true;
        return NO_ERROR;
    }
    virtual void stopPreview() {
        if (!mPreviewing && !mThreadOn) return;
        mStop = true;
        if (mFd >= 0) hc_close(mFd);
        if (mThreadOn) { pthread_join(mThread, 0); mThreadOn = false; }
        mFd = -1; mPreviewing = false; mRecording = false;
    }
    virtual bool previewEnabled() { return mPreviewing; }
    virtual status_t startRecording() { mRecording = true; return NO_ERROR; }
    virtual void stopRecording() { mRecording = false; }
    virtual bool recordingEnabled() { return mRecording; }
    virtual void releaseRecordingFrame(const sp<IMemory> &) { }
    virtual status_t autoFocus() {
        struct hc_state s = mState;
        const char *v = mParams.get("focus-mode-values");
        int ok = (v && in_list(v, "auto") && mPreviewing) ? hc_focus(&s) : 1;
        notify(CAMERA_MSG_FOCUS, ok);
        return NO_ERROR;
    }
    virtual status_t cancelAutoFocus() { return NO_ERROR; }
    virtual status_t takePicture() {
        if (!mPreviewing) return INVALID_OPERATION;
        struct hc_state s = mState;
        unsigned char *jpeg = 0; unsigned len = 0;
        if (hc_still(&s, &jpeg, &len)) { notify(CAMERA_MSG_ERROR, 1); return UNKNOWN_ERROR; }
        sp<MemoryHeapBase> heap = new MemoryHeapBase(len, 0, "aemu_still");
        if (heap->getBase() == MAP_FAILED || !heap->getBase()) { free(jpeg); return NO_MEMORY; }
        memcpy(heap->getBase(), jpeg, len); free(jpeg);
        sp<MemoryBase> mem = new MemoryBase(heap, 0, len);
        notify(CAMERA_MSG_SHUTTER, 0);
        pthread_mutex_lock(&mMutex); data_callback cb = mData; void *u = mUser; int on = mMsgs & CAMERA_MSG_COMPRESSED_IMAGE; pthread_mutex_unlock(&mMutex);
        if (cb && on) cb(CAMERA_MSG_COMPRESSED_IMAGE, mem, u);
        return NO_ERROR;
    }
    virtual status_t cancelPicture() { return NO_ERROR; }
    virtual status_t setParameters(const CameraParameters &p) {
        struct hc_state s = mState; int w, h;
        p.getPreviewSize(&w, &h);
        char t[32]; snprintf(t, sizeof t, "%dx%d", w, h);
        if (!in_list(mParams.get("preview-size-values"), t)) return BAD_VALUE;
        s.pw = w; s.ph = h;
        p.getPictureSize(&w, &h); snprintf(t, sizeof t, "%dx%d", w, h);
        if (!in_list(mParams.get("picture-size-values"), t)) return BAD_VALUE;
        s.picw = w; s.pich = h;
        int fps = p.getPreviewFrameRate();
        if (fps > 0) { snprintf(t, sizeof t, "%d", fps); if (in_list(mParams.get("preview-frame-rate-values"), t)) { s.fps_lo = fps * 1000; s.fps_hi = fps * 1000; } }
        int z = p.getInt("zoom");
        if (z >= 0) { const char *zr = mParams.get("zoom-ratios"); int pct = 100; const char *q = zr; for (int i = 0; q && i < z; i++) { q = strchr(q, ','); if (q) q++; } if (q) pct = atoi(q); s.zoom = pct < 100 ? 100 : pct; }
        const char *fm = p.get("focus-mode");
        if (fm) { if (!in_list(mParams.get("focus-mode-values"), fm)) return BAD_VALUE; s.focus = !strcmp(fm, "auto") ? 1 : !strcmp(fm, "continuous-picture") ? 2 : !strcmp(fm, "continuous-video") ? 3 : 0; }
        const char *fl = p.get("flash-mode");
        if (fl) { if (!in_list(mParams.get("flash-mode-values"), fl)) return BAD_VALUE; s.flash = !strcmp(fl, "auto") ? 1 : !strcmp(fl, "on") ? 2 : !strcmp(fl, "torch") ? 3 : 0; }
        s.ev = p.getInt("exposure-compensation");
        int r = p.getInt("rotation"); s.rotation = r >= 0 && r <= 270 && r % 90 == 0 ? r : 0;
        int q = p.getInt("jpeg-quality"); s.quality = q >= 1 && q <= 100 ? q : 90;
        bool restart = mPreviewing && (s.pw != mState.pw || s.ph != mState.ph || s.fps_hi != mState.fps_hi || s.fps_lo != mState.fps_lo);
        bool ctl = mPreviewing && (s.zoom != mState.zoom || s.flash != mState.flash || s.focus != mState.focus || s.ev != mState.ev);
        mState = s;
        mParams = p;
        if (restart) { stopPreview(); makeHeap(); startPreview(); } else if (ctl) hc_controls(&mState);
        return NO_ERROR;
    }
    virtual CameraParameters getParameters() const { return mParams; }
    virtual status_t sendCommand(int32_t, int32_t, int32_t) { return BAD_VALUE; }
    virtual void release() { stopPreview(); }
    virtual status_t dump(int, const Vector<String16> &) const { return NO_ERROR; }

private:
    static void *run(void *a) { ((AemuCamera *)a)->loop(); return 0; }
    void makeHeap() {
        mFrame = mState.pw * mState.ph * 3 / 2;
        if (mHeap == 0 || mHeap->getSize() < (size_t)mFrame * SLOTS) mHeap = new MemoryHeapBase((size_t)mFrame * SLOTS, 0, "aemu_preview");
        for (int i = 0; i < SLOTS; i++) mSlots[i] = new MemoryBase(mHeap, (size_t)i * mFrame, mFrame);
    }
    void notify(int32_t msg, int32_t ext) {
        pthread_mutex_lock(&mMutex); notify_callback cb = mNotify; void *u = mUser; int on = mMsgs & msg; pthread_mutex_unlock(&mMutex);
        if (cb && on) cb(msg, ext, 0, u);
    }
    void loop() {
        int slot = 0; const int w = mState.pw, h = mState.ph;
        while (!mStop) {
            unsigned char *dst = (unsigned char *)mHeap->getBase() + (size_t)slot * mFrame;
            if (hc_frame(mFd, dst, w, h)) { if (!mStop) notify(CAMERA_MSG_ERROR, 1); break; }
            pthread_mutex_lock(&mMutex); data_callback cb = mData; data_callback_timestamp ts = mDataTs; void *u = mUser; int m = mMsgs; pthread_mutex_unlock(&mMutex);
            sp<IMemory> mem = mSlots[slot];
            if (cb && (m & CAMERA_MSG_PREVIEW_FRAME)) cb(CAMERA_MSG_PREVIEW_FRAME, mem, u);
            if (ts && mRecording && (m & CAMERA_MSG_VIDEO_FRAME)) {
                struct { long s, n; } now; cam_clock_gettime_(1, &now);
                ts((nsecs_t)now.s * 1000000000LL + now.n, CAMERA_MSG_VIDEO_FRAME, mem, u);
            }
            slot = (slot + 1) % SLOTS;
        }
    }
    int mId, mFd, mFrame;
    volatile bool mPreviewing, mRecording;
    int mMsgs; notify_callback mNotify; data_callback mData; data_callback_timestamp mDataTs; void *mUser;
    pthread_t mThread; volatile bool mThreadOn, mStop; int mSeq;
    pthread_mutex_t mMutex;
    CameraParameters mParams; struct hc_state mState;
    sp<MemoryHeapBase> mHeap; sp<MemoryBase> mSlots[SLOTS];
};

} // namespace android

using namespace android;

#ifdef CAM_FROYO
extern "C" EXPORT sp<CameraHardwareInterface> openCameraHardware() {
    if (count_cameras() < 1) return 0;
    return new AemuCamera(0);
}
#else
extern "C" EXPORT int HAL_getNumberOfCameras() { return count_cameras(); }
extern "C" EXPORT void HAL_getCameraInfo(int id, struct CameraInfo *info) {
    if (id < 0 || id >= count_cameras() || !info) return;
    info->facing = g_info[id][0]; info->orientation = g_info[id][1];
}
extern "C" EXPORT sp<CameraHardwareInterface> HAL_openCameraHardware(int id) {
    if (id < 0 || id >= count_cameras()) return 0;
    return new AemuCamera(id);
}
#endif
