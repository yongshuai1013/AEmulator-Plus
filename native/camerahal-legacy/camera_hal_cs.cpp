/*
 * libcamera.so for Android 1.0 - 1.6 (API 1-4, Cupcake / Donut CameraHardwareInterface with per-call callbacks): the phone's cameras for the
 * guest, host passthrough. Added for AEmulator Plus, 2026-12-08. Same host side as camera_hal_gb.cpp (CAM2 through host_client.c).
 *
 * The interface of 1.x changed three times, and the headers it is built against come from the history of CyanogenMod's fork of
 * frameworks/base (fetch-headers.py cm1.0 | cm1.1 | cm1.5):
 *   CS_VARIANT 0  Android 1.0       (Initial Contribution): getPreviewHeap, startPreview(cb), stopPreview, autoFocus, takePicture, ...
 *   CS_VARIANT 1  January 2009 drop (1.1?)  + previewEnabled
 *   CS_VARIANT 2  Android 1.5, 1.6  + getRawHeap, useOverlay / setOverlay, startRecording(cb with timestamp), stopRecording, recordingEnabled
 * Which one a firmware has is read from its libcameraservice.so (TreeFixer): the service names previewEnabled from variant 1 on and
 * startRecording from variant 2 on. Only entry point: the C function openCameraHardware() (one camera). The callbacks come on helper
 * threads (focus, still) so the service's lock is never held when they run.
 */
#include <utils/IMemory.h>
#include <utils/MemoryBase.h>
#include <utils/MemoryHeapBase.h>
#include <ui/CameraParameters.h>
#include <utils/RefBase.h>
#include <utils/String8.h>
#include <utils/String16.h>
#include <utils/Vector.h>
#if CS_VARIANT >= 2
#include <utils/Timers.h>
#endif
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <time.h>
#include "host_client.h"

#ifndef CS_VARIANT
#define CS_VARIANT 2
#endif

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

typedef void (*preview_callback)(const sp<IMemory> &mem, void *user);
typedef void (*shutter_callback)(void *user);
typedef void (*raw_callback)(const sp<IMemory> &mem, void *user);
typedef void (*jpeg_callback)(const sp<IMemory> &mem, void *user);
typedef void (*autofocus_callback)(bool focused, void *user);
#if CS_VARIANT >= 2
typedef void (*recording_callback)(nsecs_t timestamp, const sp<IMemory> &mem, void *user);
class Overlay;
#endif

class CameraHardwareInterface : public virtual RefBase {
public:
    virtual ~CameraHardwareInterface() { }
    virtual sp<IMemoryHeap> getPreviewHeap() const = 0;
#if CS_VARIANT >= 2
    virtual sp<IMemoryHeap> getRawHeap() const = 0;
#endif
    virtual status_t startPreview(preview_callback cb, void *user) = 0;
#if CS_VARIANT >= 2
    virtual bool useOverlay() { return false; }
    virtual status_t setOverlay(const sp<Overlay> &) { return BAD_VALUE; }
#endif
    virtual void stopPreview() = 0;
#if CS_VARIANT >= 1
    virtual bool previewEnabled() = 0;
#endif
#if CS_VARIANT >= 2
    virtual status_t startRecording(recording_callback cb, void *user) = 0;
    virtual void stopRecording() = 0;
    virtual bool recordingEnabled() = 0;
    virtual void releaseRecordingFrame(const sp<IMemory> &mem) = 0;
#endif
    virtual status_t autoFocus(autofocus_callback, void *user) = 0;
    virtual status_t takePicture(shutter_callback, raw_callback, jpeg_callback, void *user) = 0;
    virtual status_t cancelPicture(bool cancel_shutter, bool cancel_raw, bool cancel_jpeg) = 0;
    virtual status_t setParameters(const CameraParameters &params) = 0;
    virtual CameraParameters getParameters() const = 0;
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

/* the size of [list] ("640x480,320x240") nearest to w x h by area, written back to w and h; false when the list is empty */
static bool nearest_size(const char *list, int *w, int *h) {
    if (!list || !*list) return false;
    long best = -1; int bw = *w, bh = *h; long want = (long)*w * *h;
    for (const char *p = list; *p; ) {
        int cw = 0, ch = 0;
        if (sscanf(p, "%dx%d", &cw, &ch) == 2 && cw > 0 && ch > 0) {
            long d = (long)cw * ch - want; if (d < 0) d = -d;
            if (best < 0 || d < best) { best = d; bw = cw; bh = ch; }
        }
        const char *e = strchr(p, ','); if (!e) break;
        p = e + 1;
    }
    if (best < 0) return false;
    *w = bw; *h = bh;
    return true;
}

class AemuCamera : public CameraHardwareInterface {
public:
    AemuCamera() : mFd(-1), mPreviewing(false), mRecording(false), mPreviewCb(0), mPreviewUser(0), mRecCb(0), mRecUser(0),
        mThreadOn(false), mStop(false), mAfOn(false), mCapOn(false), mCancelPic(false) {
        mParams.unflatten(String8(g_params[0]));
        mParams.set("preview-format", "yuv420sp");
        memset(&mState, 0, sizeof(mState));
        mState.id = 0; mState.quality = 90; mState.zoom = 100;
        mParams.getPreviewSize(&mState.pw, &mState.ph);
        mParams.getPictureSize(&mState.picw, &mState.pich);
        int lo = 15000, hi = 30000; sscanf(mParams.get("preview-fps-range") ? mParams.get("preview-fps-range") : "", "%d,%d", &lo, &hi);
        mState.fps_lo = lo; mState.fps_hi = hi;
        pthread_mutex_init(&mMutex, 0);
        makeHeap();
    }
    virtual ~AemuCamera() { release(); pthread_mutex_destroy(&mMutex); }

    virtual sp<IMemoryHeap> getPreviewHeap() const { return mHeap; }
#if CS_VARIANT >= 2
    virtual sp<IMemoryHeap> getRawHeap() const { return 0; }
#endif
    virtual status_t startPreview(preview_callback cb, void *user) {
        pthread_mutex_lock(&mMutex); mPreviewCb = cb; mPreviewUser = user; pthread_mutex_unlock(&mMutex);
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
#if CS_VARIANT >= 1
    virtual bool previewEnabled() { return mPreviewing; }
#endif
#if CS_VARIANT >= 2
    virtual status_t startRecording(recording_callback cb, void *user) {
        pthread_mutex_lock(&mMutex); mRecCb = cb; mRecUser = user; pthread_mutex_unlock(&mMutex);
        mRecording = true; return NO_ERROR;
    }
    virtual void stopRecording() { mRecording = false; }
    virtual bool recordingEnabled() { return mRecording; }
    virtual void releaseRecordingFrame(const sp<IMemory> &) { }
#endif
    virtual status_t autoFocus(autofocus_callback cb, void *user) {
        joinWorker(&mAfThread, &mAfOn);
        mAfCb = cb; mAfUser = user;
        if (pthread_create(&mAfThread, 0, &AemuCamera::focusMain, this)) { if (cb) cb(true, user); return NO_ERROR; }
        mAfOn = true;
        return NO_ERROR;
    }
    virtual status_t takePicture(shutter_callback sh, raw_callback, jpeg_callback jp, void *user) {
        if (!mPreviewing) return INVALID_OPERATION;
        joinWorker(&mCapThread, &mCapOn);
        mShCb = sh; mJpCb = jp; mCapUser = user; mCancelPic = false;
        mCapState = mState;
        if (pthread_create(&mCapThread, 0, &AemuCamera::stillMain, this)) return NO_MEMORY;
        mCapOn = true;
        return NO_ERROR;
    }
    virtual status_t cancelPicture(bool, bool, bool) { mCancelPic = true; return NO_ERROR; }
    virtual status_t setParameters(const CameraParameters &p) {
        CameraParameters q = p;
        struct hc_state s = mState; int w = 0, h = 0;
        /* 1.x apps hardcode sizes (they have no list to choose from): the nearest the host offers is used, and the guest is told so */
        q.getPreviewSize(&w, &h);
        if (w > 0 && h > 0) {
            char t[32]; snprintf(t, sizeof t, "%dx%d", w, h);
            if (!in_list(mParams.get("preview-size-values"), t) && nearest_size(mParams.get("preview-size-values"), &w, &h)) q.setPreviewSize(w, h);
            s.pw = w; s.ph = h;
        }
        w = h = 0; q.getPictureSize(&w, &h);
        if (w > 0 && h > 0) {
            char t[32]; snprintf(t, sizeof t, "%dx%d", w, h);
            if (!in_list(mParams.get("picture-size-values"), t) && nearest_size(mParams.get("picture-size-values"), &w, &h)) q.setPictureSize(w, h);
            s.picw = w; s.pich = h;
        }
        int fps = q.getPreviewFrameRate();
        if (fps > 0) { s.fps_lo = fps * 1000; s.fps_hi = fps * 1000; }
        int qual = q.getInt("jpeg-quality"); s.quality = qual >= 1 && qual <= 100 ? qual : 90;
        int r = q.getInt("rotation"); s.rotation = r >= 0 && r <= 270 && r % 90 == 0 ? r : 0;
        bool restart = mPreviewing && (s.pw != mState.pw || s.ph != mState.ph || s.fps_hi != mState.fps_hi || s.fps_lo != mState.fps_lo);
        mState = s;
        mParams = q;
        if (restart) {
            preview_callback cb; void *u; pthread_mutex_lock(&mMutex); cb = mPreviewCb; u = mPreviewUser; pthread_mutex_unlock(&mMutex);
            stopPreview(); makeHeap(); startPreview(cb, u);
        }
        return NO_ERROR;
    }
    virtual CameraParameters getParameters() const { return mParams; }
    virtual void release() { stopPreview(); joinWorker(&mAfThread, &mAfOn); joinWorker(&mCapThread, &mCapOn); }
    virtual status_t dump(int, const Vector<String16> &) const { return NO_ERROR; }

private:
    static void *run(void *a) { ((AemuCamera *)a)->loop(); return 0; }
    static void *focusMain(void *a) {
        AemuCamera *c = (AemuCamera *)a;
        struct hc_state s = c->mState;
        const char *v = c->mParams.get("focus-mode-values");
        int ok = (v && in_list(v, "auto") && c->mPreviewing) ? hc_focus(&s) : 1;
        if (c->mAfCb) c->mAfCb(ok != 0, c->mAfUser);
        return 0;
    }
    static void *stillMain(void *a) {
        AemuCamera *c = (AemuCamera *)a;
        unsigned char *jpeg = 0; unsigned len = 0;
        if (hc_still(&c->mCapState, &jpeg, &len) || c->mCancelPic) { free(jpeg); return 0; }
        sp<MemoryHeapBase> heap = new MemoryHeapBase(len, 0, "aemu_still");
        if (heap->getBase() == MAP_FAILED || !heap->getBase()) { free(jpeg); return 0; }
        memcpy(heap->getBase(), jpeg, len); free(jpeg);
        sp<MemoryBase> mem = new MemoryBase(heap, 0, len);
        if (c->mShCb) c->mShCb(c->mCapUser);
        if (c->mJpCb && !c->mCancelPic) c->mJpCb(mem, c->mCapUser);
        return 0;
    }
    static void joinWorker(pthread_t *t, volatile bool *on) { if (*on) { pthread_join(*t, 0); *on = false; } }
    void makeHeap() {
        mFrame = mState.pw * mState.ph * 3 / 2;
        if (mHeap == 0 || mHeap->getSize() < (size_t)mFrame * SLOTS) mHeap = new MemoryHeapBase((size_t)mFrame * SLOTS, 0, "aemu_preview");
        for (int i = 0; i < SLOTS; i++) mSlots[i] = new MemoryBase(mHeap, (long)i * mFrame, mFrame);
    }
    void loop() {
        int slot = 0; const int w = mState.pw, h = mState.ph;
        while (!mStop) {
            unsigned char *dst = (unsigned char *)mHeap->getBase() + (size_t)slot * mFrame;
            if (hc_frame(mFd, dst, w, h)) break;
            pthread_mutex_lock(&mMutex); preview_callback cb = mPreviewCb; void *u = mPreviewUser;
#if CS_VARIANT >= 2
            recording_callback rc = mRecCb; void *ru = mRecUser;
#endif
            pthread_mutex_unlock(&mMutex);
            sp<IMemory> mem = mSlots[slot];
            if (cb) cb(mem, u);
#if CS_VARIANT >= 2
            if (rc && mRecording) {
                struct { long s, n; } now; cam_clock_gettime_(1, &now);
                rc((nsecs_t)now.s * 1000000000LL + now.n, mem, ru);
            }
#endif
            slot = (slot + 1) % SLOTS;
        }
    }
    int mFd, mFrame;
    volatile bool mPreviewing, mRecording;
    preview_callback mPreviewCb; void *mPreviewUser;
#if CS_VARIANT >= 2
    recording_callback mRecCb; void *mRecUser;
#else
    void *mRecCb; void *mRecUser;
#endif
    pthread_t mThread, mAfThread, mCapThread; volatile bool mThreadOn, mStop, mAfOn, mCapOn, mCancelPic;
    autofocus_callback mAfCb; void *mAfUser;
    shutter_callback mShCb; jpeg_callback mJpCb; void *mCapUser; struct hc_state mCapState;
    pthread_mutex_t mMutex;
    CameraParameters mParams; struct hc_state mState;
    sp<MemoryHeapBase> mHeap; sp<MemoryBase> mSlots[SLOTS];
};

} // namespace android

using namespace android;

extern "C" EXPORT sp<CameraHardwareInterface> openCameraHardware() {
    if (count_cameras() < 1) return 0;
    return new AemuCamera();
}
