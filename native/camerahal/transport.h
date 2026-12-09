#include <errno.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <poll.h>
#include <string.h>
#include <time.h>
/* Added for AEmulator Plus, 2026-12-05. -DCAM_BIONIC_TARGET: built with zig against musl headers (no NDK) for the guest's
 * bionic: errno and the clock come from bionic's own exports, and the clock's timespec is the guest's (long, long) even on
 * 32-bit ARM, where musl's has a 64-bit seconds field. */
#ifdef CAM_BIONIC_TARGET
extern int *cam_errno_location(void) __asm__("__errno");
#undef errno
#define errno (*cam_errno_location())
extern int cam_clock_gettime(int clock, void *ts) __asm__("clock_gettime");
/* musl's 32-bit dlfcn.h renames dlsym to __dlsym_time64, which bionic does not have */
#undef dlsym
extern void *cam_dlsym(void *handle, const char *name) __asm__("dlsym");
#define dlsym cam_dlsym
#endif
#ifndef CAMERA_SOCKET
#define CAMERA_SOCKET "/dev/aemu_camera"
#endif
#define CAM_WIDTH 640
#define CAM_HEIGHT 480
#define CAM_BYTES (CAM_WIDTH * CAM_HEIGHT * 3 / 2)
#define CAM_MAX_JPEG (48 * 1024 * 1024)
#define CAM_MAX_FRAME_PX (3840 * 2160)
#define CAM_MAX_PARAMS (16 * 1024)
#define CAM_REQUEST_BYTES 60
static unsigned cam_le32(const unsigned char *p) {
    return (unsigned)p[0] | ((unsigned)p[1] << 8) | ((unsigned)p[2] << 16) | ((unsigned)p[3] << 24);
}
/* CLOCK_MONOTONIC (1) as seconds and nanoseconds */
static int cam_monotonic(int64_t *sec, long *nsec) {
#ifdef CAM_BIONIC_TARGET
    struct { long sec, nsec; } now;
    if (cam_clock_gettime(1, &now)) return -1;
    *sec = now.sec; *nsec = now.nsec;
#else
    struct timespec now;
    if (clock_gettime(CLOCK_MONOTONIC, &now)) return -1;
    *sec = now.tv_sec; *nsec = now.tv_nsec;
#endif
    return 0;
}
static int64_t cam_millis(void) {
    int64_t sec; long nsec;
    if (cam_monotonic(&sec, &nsec)) return -1;
    return sec * 1000 + nsec / 1000000;
}
static int cam_io(int fd, void *data, unsigned size, int writing, unsigned timeout_ms) {
    unsigned offset = 0;
    int64_t start = cam_millis();
    if (start < 0) return -errno;
    int64_t deadline = start + timeout_ms;
    struct pollfd p = { fd, writing ? POLLOUT : POLLIN, 0 };
    while (offset < size) {
        int64_t now = cam_millis();
        if (now < 0) return -errno;
        if (now >= deadline) return -ETIMEDOUT;
        int wait = deadline - now < 50 ? (int)(deadline - now) : 50;
        int r = poll(&p, 1, wait);
        if (r < 0 && errno == EINTR) continue;
        if (r < 0) return -errno;
        if (!r) continue;
        ssize_t n = writing ? send(fd, (char *)data + offset, size - offset, MSG_NOSIGNAL)
                            : read(fd, (char *)data + offset, size - offset);
        if (n < 0 && (errno == EAGAIN || errno == EINTR)) continue;
        if (n <= 0) return n < 0 ? -errno : -EPIPE;
        offset += n;
    }
    return offset == size ? 0 : -ETIMEDOUT;
}
/* Added for AEmulator Plus, 2026-12-03: "CAM2" request, 60 bytes = magic + 14 little-endian int32 (see CameraProtocolV2.kt). */
typedef struct {
    unsigned op, camera, quality, width, height, pic_width, pic_height, fps_lo, fps_hi, zoom, flash, focus;
    int ev;
    unsigned rotation;
} cam_request;
static int cam_connect2(const cam_request *r) {
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr)); addr.sun_family = AF_UNIX;
    memcpy(addr.sun_path, CAMERA_SOCKET, sizeof(CAMERA_SOCKET));
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) return -errno;
    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) { int e = -errno; close(fd); return e; }
    unsigned char packet[CAM_REQUEST_BYTES] = { 'C', 'A', 'M', '2' };
    unsigned v[14] = { r->op, r->camera, r->quality, r->width, r->height, r->pic_width, r->pic_height, r->fps_lo, r->fps_hi,
                       r->zoom, r->flash, r->focus, (unsigned)r->ev, r->rotation };
    for (unsigned n = 0; n < 14; n++) for (unsigned i = 0; i < 4; i++) packet[4 + n * 4 + i] = v[n] >> (8 * i);
    int e = cam_io(fd, packet, sizeof(packet), 1, 1000);
    if (e < 0) { close(fd); return e; }
    return fd;
}
static int cam_connect(unsigned op, unsigned id, unsigned quality) {
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr)); addr.sun_family = AF_UNIX;
    memcpy(addr.sun_path, CAMERA_SOCKET, sizeof(CAMERA_SOCKET));
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) return -errno;
    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) { int e = -errno; close(fd); return e; }
    unsigned char packet[16] = { 'C', 'A', 'M', '1' };
    for (unsigned i = 0; i < 4; i++) {
        packet[4 + i] = op >> (8 * i); packet[8 + i] = id >> (8 * i); packet[12 + i] = quality >> (8 * i);
    }
    int r = cam_io(fd, packet, sizeof(packet), 1, 1000);
    if (r < 0) { close(fd); return r; }
    return fd;
}
