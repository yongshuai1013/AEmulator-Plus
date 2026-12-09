/*
 * libvulkan_aemu.so - the guest's Vulkan driver of the bridge: a Vulkan 1.0 implementation with no GPU of its own. Every call
 * is put into a stream (g_guest.h, generated) that host.c plays on the phone's real Vulkan.
 *
 * On Android (7.0 and later) the loader, libvulkan.so, finds this as the hardware module "vulkan" (hal at the end), asks it for
 * CreateInstance / GetInstanceProcAddr and writes its own dispatch table into the first word of every dispatchable object.
 *
 * What the guest is shown: Vulkan 1.0 (every one of its device commands: Android's loader fails vkCreateDevice without them), no layers, no sparse resources, one device extension (VK_ANDROID_native_buffer, for swapchains)
 * and four instance extensions that only stand for Vulkan 1.1's physical-device queries (vkGetPhysicalDeviceProperties2 ... - Android's
 * loader calls them on every 1.0 driver and crashes when they are missing; answered in this file, never sent). What is not sent: pNext
 * chains (they are reported once and dropped), VkAllocationCallbacks.
 *
 * Calls with no answer (every vkCmd*, a vkDestroy*, vkUpdateDescriptorSets) are queued and go out with the next call that has
 * an answer, so recording a command buffer costs no round trip.
 *
 * Mapped memory is a copy (see host.c): vkMapMemory hands out a shadow of the allocation. What the program writes into it goes to
 * the host when it flushes (non-coherent memory), when it queues work or unmaps (coherent memory: only the 4 KB blocks that
 * differ from what the host already has are sent); what the GPU wrote comes back when the program invalidates or after it waits
 * (a fence, a queue, the device) - again only the blocks that changed on the host. Not done yet: sharing the pages for real.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <sys/syscall.h>
#include <time.h>
#include <sys/uio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <poll.h>
#include <sys/mman.h>
#include <unistd.h>
#include <vulkan/vulkan.h>
#include "wire.h"
#include "g_ops.h"
#include "../grallocwrap/note.h"      /* (the shape of the engine's gralloc handle) */

/* Added for AEmulator Plus (2026-12-03): 32-bit guests (armeabi-v7a, x86), built by build-guest-zig.sh against zig's musl headers but run on Android's
 * bionic. On a 32-bit target musl's off_t and time_t are 64-bit, bionic's plain mmap / ftruncate take a 32-bit off_t and its clock_gettime a struct timespec
 * of two 32-bit words: called as the headers declare them, the arguments would land in the wrong registers / stack slots. So the three calls go by their
 * bionic prototypes: mmap64 and ftruncate64 (both in a 32-bit libc since Android 5.0) and clock_gettime with bionic's timespec. 64-bit builds are untouched. */
#if UINTPTR_MAX == 0xffffffffu
struct aemu_bionic_timespec { int32_t tv_sec, tv_nsec; };
extern int aemu_clock_gettime(int, struct aemu_bionic_timespec *) __asm__("clock_gettime");
extern void *aemu_mmap64(void *, size_t, int, int, int, int64_t) __asm__("mmap64");
extern int aemu_ftruncate64(int, int64_t) __asm__("ftruncate64");
#define mmap(a, l, p, f, fd, o) aemu_mmap64((a), (l), (p), (f), (fd), (int64_t)(o))
#define ftruncate(fd, l) aemu_ftruncate64((fd), (int64_t)(l))
#define AEMU_BIONIC32 1
#endif
#ifdef __ANDROID__
#include <dlfcn.h>
#ifdef AEMU_BIONIC32
/* (musl's dlfcn.h sends dlsym to __dlsym_time64 on a 32-bit target, which bionic does not have: the plain name, bionic's prototype) */
extern void *aemu_dlsym(void *, const char *) __asm__("dlsym");
#define dlsym aemu_dlsym
#endif
#endif

#ifdef __ANDROID__
#include <android/log.h>
#define LOGV(...) __android_log_print(ANDROID_LOG_INFO, "aemu-vk", __VA_ARGS__)
#else
#define LOGV(...) do { fprintf(stderr, "aemu-vk: "); fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#endif
#define EXPORT __attribute__((visibility("default")))

/* ---- dispatchable objects: the loader owns the first word ---- */
#define HWVULKAN_DISPATCH_MAGIC 0x01CDC0DEu
struct memprops;
struct aemu_obj {
    union { uintptr_t magic; const void *vtbl; } dispatch;
    uint64_t id, parent;
    int kind;
    struct aemu_obj *next;                       /* hash chain */
    struct aemu_obj *pd;                         /* a device: its physical device */
    uint32_t qfam;                               /* a device: the family of its first queue (the driver's own submits go there) */
    VkPhysicalDeviceMemoryProperties *mp;        /* a physical device: what it said about its memory */
    uint32_t caps; int caps_known;               /* a physical device: VKB_PDCAP_* of the phone's driver (asked once) */
};
#define OBJ_BUCKETS 256
static struct aemu_obj *g_objs[OBJ_BUCKETS];

static inline uint64_t vkb_obj_id(const void *o) { return o ? ((const struct aemu_obj *)o)->id : 0; }
static struct aemu_obj *obj_find(uint64_t id) {
    for (struct aemu_obj *o = g_objs[id % OBJ_BUCKETS]; o; o = o->next) if (o->id == id) return o;
    return 0;
}
/* the object for an id the host answered with (the same one when the host answers with it again: a queue) */
static void *vkb_obj_get(int kind, uint64_t id, uint64_t parent) {
    if (!id) return 0;
    struct aemu_obj *o = obj_find(id);
    if (o && o->kind == kind) return o;
    o = (struct aemu_obj *)calloc(1, sizeof(*o));
    if (!o) return 0;
    o->dispatch.magic = HWVULKAN_DISPATCH_MAGIC;
    o->id = id; o->kind = kind; o->parent = parent;
    o->next = g_objs[id % OBJ_BUCKETS]; g_objs[id % OBJ_BUCKETS] = o;
    return o;
}
static void obj_free(struct aemu_obj *o) {
    if (!o) return;
    for (struct aemu_obj **pp = &g_objs[o->id % OBJ_BUCKETS]; *pp; pp = &(*pp)->next) if (*pp == o) { *pp = o->next; break; }
    free(o->mp);
    free(o);
}
/* the objects that belonged to one that is gone */
static void obj_free_children(uint64_t id) {
    for (int again = 1; again;) {
        again = 0;
        for (unsigned b = 0; b < OBJ_BUCKETS && !again; b++)
            for (struct aemu_obj *o = g_objs[b]; o; o = o->next)
                if (o->parent == id) { uint64_t cid = o->id; obj_free(o); obj_free_children(cid); again = 1; break; }
    }
}

#define VKB_ENC_D(v) vkb_obj_id((const void *)(v))
#define VKB_ENC_N(v) ((uint64_t)(v))
#define VKB_DEC_D(r, K, T, id) ((void)(id), (T)0)         /* (the guest never reads a handle out of a structure) */
#define VKB_DEC_N(r, K, T, id) ((void)(id), (T)0)
#define VKB_OUT_D(T, K, id, parent) ((T)vkb_obj_get((K), (id), (parent)))
#define VKB_OUT_N(T, id) ((T)(uintptr_t)(id))

static void vkb_pnext_dropped(const char *what) {
    static const char *seen[16]; static int n;
    for (int i = 0; i < n; i++) if (!strcmp(seen[i], what)) return;
    if (n < 16) seen[n++] = what;
    LOGV("pNext of %s is not carried to the host", what);
}

/* ---- the connection: one per process, one lock ---- */
static struct {
    pthread_mutex_t mu;
    int fd, pid, broken;
    uint32_t caps;           /* what the host offers (VKB_CAP_*) */
    Wr out;                  /* queued messages */
    size_t msg;              /* where the message being written starts in out */
    uint8_t *in; size_t in_cap;
    Rd rd;
    int rfd;                 /* a descriptor that came with the last answer (SCM_RIGHTS), -1: none */
} G = { .mu = PTHREAD_MUTEX_INITIALIZER, .fd = -1, .rfd = -1 };
static pthread_once_t g_once = PTHREAD_ONCE_INIT;
static void init_lock(void) {
    pthread_mutexattr_t a;
    pthread_mutexattr_init(&a);
    pthread_mutexattr_settype(&a, PTHREAD_MUTEX_RECURSIVE);
    pthread_mutex_init(&G.mu, &a);
}

/* ---- counters: where the time goes (one line in logcat, tag aemu-vk, every ~3 s while programs submit work). Cheap, lock free, no effect on behaviour. ---- */
#ifndef PF_INTERVAL_NS
#define PF_INTERVAL_NS 3000000000ull                           /* (desktop tests shorten it) */
#endif
enum { PF_SCAN, PF_PULL, PF_UP, PF_DOWN, PF_PRESENT, PF_FETCH, PF_N };
/* (i386 aligns a uint64_t to 4 bytes inside a struct; a 64-bit atomic wants 8, or it may split a cache line: the counters ask for it. No change on the 64-bit targets.) */
typedef uint64_t aemu_u64a __attribute__((aligned(8)));
static struct {
    aemu_u64a n[PF_N], ns[PF_N], bytes[PF_N];
    aemu_u64a submits, scanned, last;
    aemu_u64a shared_n, shared_bytes, shadow_n, shadow_bytes;
} PF;
/* the gralloc's count of writes (meta_note.pad[0]) sits at an offset that is a multiple of 8 of a page-aligned buffer, whatever the guest's ABI */
static inline uint64_t note_ctr_inc(struct meta_note *n) { aemu_u64a *c = (aemu_u64a *)&n->pad[0]; return __atomic_fetch_add(c, 1, __ATOMIC_SEQ_CST); }
static inline uint64_t note_ctr_get(const struct meta_note *n) { const aemu_u64a *c = (const aemu_u64a *)&n->pad[0]; return __atomic_load_n(c, __ATOMIC_SEQ_CST); }
#ifdef AEMU_BIONIC32
static uint64_t pf_now(void) { struct aemu_bionic_timespec t; aemu_clock_gettime(CLOCK_MONOTONIC, &t); return (uint64_t)(uint32_t)t.tv_sec * 1000000000ull + (uint64_t)(uint32_t)t.tv_nsec; }
#else
static uint64_t pf_now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return (uint64_t)t.tv_sec * 1000000000ull + (uint64_t)t.tv_nsec; }
#endif
static void pf_add(int k, uint64_t t0, uint64_t bytes) {
    __atomic_fetch_add(&PF.n[k], 1, __ATOMIC_RELAXED);
    __atomic_fetch_add(&PF.ns[k], pf_now() - t0, __ATOMIC_RELAXED);
    __atomic_fetch_add(&PF.bytes[k], bytes, __ATOMIC_RELAXED);
}
#define PF_X(f) __atomic_exchange_n(&(f), 0, __ATOMIC_RELAXED)
static void pf_tick(void) {
    __atomic_fetch_add(&PF.submits, 1, __ATOMIC_RELAXED);
    uint64_t t = pf_now(), last = __atomic_load_n(&PF.last, __ATOMIC_RELAXED);
    if (!last) { __atomic_compare_exchange_n(&PF.last, &last, t, 0, __ATOMIC_RELAXED, __ATOMIC_RELAXED); return; }
    if (t - last < PF_INTERVAL_NS || !__atomic_compare_exchange_n(&PF.last, &last, t, 0, __ATOMIC_RELAXED, __ATOMIC_RELAXED)) return;
    uint64_t sub = PF_X(PF.submits), scanned = PF_X(PF.scanned), n[PF_N], ns[PF_N], by[PF_N];
    for (int i = 0; i < PF_N; i++) { n[i] = PF_X(PF.n[i]); ns[i] = PF_X(PF.ns[i]); by[i] = PF_X(PF.bytes[i]); }
    double sec = (double)(t - last) / 1e9;
    LOGV("perf %.1fs: submits %llu | shadow scan %llu ms (%llu MB compared, %llu MB sent) | pull %llu x %llu ms | buffer fill %llu x %llu ms (%llu MB) | buffer copy-back %llu x %llu ms (%llu MB) | present %llu x %llu ms (%llu MB) | GL frames fetched %llu x %llu ms (%llu MB) | host-visible memory: %llu shared (%llu MB), %llu copied (%llu MB)",
         sec, (unsigned long long)sub, (unsigned long long)(ns[PF_SCAN] / 1000000), (unsigned long long)(scanned >> 20), (unsigned long long)(by[PF_SCAN] >> 20),
         (unsigned long long)n[PF_PULL], (unsigned long long)(ns[PF_PULL] / 1000000),
         (unsigned long long)n[PF_UP], (unsigned long long)(ns[PF_UP] / 1000000), (unsigned long long)(by[PF_UP] >> 20),
         (unsigned long long)n[PF_DOWN], (unsigned long long)(ns[PF_DOWN] / 1000000), (unsigned long long)(by[PF_DOWN] >> 20),
         (unsigned long long)n[PF_PRESENT], (unsigned long long)(ns[PF_PRESENT] / 1000000), (unsigned long long)(by[PF_PRESENT] >> 20),
         (unsigned long long)n[PF_FETCH], (unsigned long long)(ns[PF_FETCH] / 1000000), (unsigned long long)(by[PF_FETCH] >> 20),
         (unsigned long long)__atomic_load_n(&PF.shared_n, __ATOMIC_RELAXED), (unsigned long long)(__atomic_load_n(&PF.shared_bytes, __ATOMIC_RELAXED) >> 20),
         (unsigned long long)__atomic_load_n(&PF.shadow_n, __ATOMIC_RELAXED), (unsigned long long)(__atomic_load_n(&PF.shadow_bytes, __ATOMIC_RELAXED) >> 20));
}

static int read_full(int fd, void *b, size_t n) {
    uint8_t *p = (uint8_t *)b;
    while (n) {
        ssize_t k = read(fd, p, n);
        if (k < 0) { if (errno == EINTR) continue; return -1; }
        if (k == 0) return -1;
        p += k; n -= (size_t)k;
    }
    return 0;
}
/* the first 4 bytes of an answer (its length); a descriptor sent along with them (the host's AHardwareBuffer, see alloc_shared) is kept in *rfd */
static int read_len_fd(int fd, uint32_t *n, int *rfd) {
    uint8_t *p = (uint8_t *)n; size_t left = 4;
    while (left) {
        struct iovec iov = { p, left };
        union { struct cmsghdr h; char buf[CMSG_SPACE(sizeof(int))]; } u;
        struct msghdr m; memset(&m, 0, sizeof m);
        m.msg_iov = &iov; m.msg_iovlen = 1; m.msg_control = u.buf; m.msg_controllen = sizeof u.buf;
        ssize_t k = recvmsg(fd, &m, MSG_CMSG_CLOEXEC);
        if (k < 0) { if (errno == EINTR) continue; return -1; }
        if (k == 0) return -1;
        for (struct cmsghdr *cm = CMSG_FIRSTHDR(&m); cm; cm = CMSG_NXTHDR(&m, cm))
            if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS && cm->cmsg_len >= CMSG_LEN(sizeof(int))) {
                int f; memcpy(&f, CMSG_DATA(cm), sizeof f);
                if (*rfd >= 0) close(*rfd);
                *rfd = f;
            }
        p += k; left -= (size_t)k;
    }
    return 0;
}
static int write_full(int fd, const void *b, size_t n) {
    const uint8_t *p = (const uint8_t *)b;
    while (n) {
        ssize_t k = send(fd, p, n, MSG_NOSIGNAL);
        if (k < 0) { if (errno == EINTR) continue; return -1; }
        p += k; n -= (size_t)k;
    }
    return 0;
}
static void conn_drop(void) {
    if (G.rfd >= 0) { close(G.rfd); G.rfd = -1; }
    if (G.fd >= 0) close(G.fd);
    G.fd = -1; G.broken = 1; G.out.len = 0;
}
static int conn_flush(void) {
    if (G.out.len && G.fd >= 0 && write_full(G.fd, G.out.p, G.out.len) < 0) { LOGV("the host is gone"); conn_drop(); return -1; }
    G.out.len = 0;
    return G.fd >= 0 ? 0 : -1;
}
/* locked: the connection, made on first use (and again in a forked child, which must not share its parent's) */
static int conn_ensure(void) {
    if (G.fd >= 0 && G.pid == getpid()) return 0;
    if (G.fd >= 0) { close(G.fd); G.fd = -1; }
    if (G.pid && G.pid != getpid()) { G.out.len = 0; G.broken = 0; }
    if (G.broken) return -1;
    G.pid = getpid();
    const char *path = AEMU_VK_SOCKET;
#ifdef AEMU_VK_ENV_SOCKET
    if (getenv("AEMU_VK_SOCKET")) path = getenv("AEMU_VK_SOCKET");
#endif
    struct sockaddr_un a = { .sun_family = AF_UNIX };
    strncpy(a.sun_path, path, sizeof(a.sun_path) - 1);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    if (connect(fd, (struct sockaddr *)&a, sizeof(a)) < 0) { close(fd); G.broken = 1; LOGV("no host at %s", path); return -1; }
    int big = 1 << 20;
    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &big, sizeof(big));
    setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &big, sizeof(big));
    uint32_t hello[4] = { VKB_OP_HELLO, 8, AEMU_VK_PROTOCOL, VKB_COMMAND_HASH }, ln = 0, body[2] = { 0, 0 }, caps = 0;
    if (write_full(fd, hello, sizeof hello) < 0 || read_full(fd, &ln, 4) < 0 || (ln != 4 && ln != 8) || read_full(fd, body, ln) < 0 || body[0] != AEMU_VK_PROTOCOL) {
        LOGV("the host does not speak protocol %u / %08x", AEMU_VK_PROTOCOL, VKB_COMMAND_HASH);
        close(fd); G.broken = 1; return -1;
    }
    if (ln == 8) caps = body[1];
#ifdef AEMU_VK_ENV_SOCKET
    if (getenv("AEMU_VK_NOSHARE")) caps = 0;                   /* (desktop tests of the copy scheme) */
#endif
    G.fd = fd;
    G.caps = caps;
    return 0;
}

/* a message begins: the lock is held until vkb_queued (no answer) or vkb_done (after vkb_call) */
static Wr *vkb_begin(uint32_t op, int sync) {
    (void)sync;
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    if (conn_ensure() < 0) { pthread_mutex_unlock(&G.mu); return 0; }
    G.msg = G.out.len;
    wr_u32(&G.out, op);
    wr_u32(&G.out, 0);
    return &G.out;
}
static int seal(void) {
    if (G.out.err) { LOGV("out of memory"); conn_drop(); return -1; }
    uint32_t n = (uint32_t)(G.out.len - G.msg - 8);
    memcpy(G.out.p + G.msg + 4, &n, 4);
    return 0;
}
static void vkb_queued(void) {
    if (seal() == 0 && G.out.len >= (1u << 20)) conn_flush();
    pthread_mutex_unlock(&G.mu);
}
/* reads the answer of the message just sent */
static Rd *vkb_answer(void) {
    uint32_t n;
    if (G.rfd >= 0) { close(G.rfd); G.rfd = -1; }            /* (one nobody took) */
    if (read_len_fd(G.fd, &n, &G.rfd) < 0 || n > VKB_MAX_MSG) { if (G.fd >= 0) LOGV("no answer"); conn_drop(); pthread_mutex_unlock(&G.mu); return 0; }
    if (n > G.in_cap) { free(G.in); G.in = (uint8_t *)malloc(G.in_cap = n ? n : 4); if (!G.in) { G.in_cap = 0; conn_drop(); pthread_mutex_unlock(&G.mu); return 0; } }
    if (n && read_full(G.fd, G.in, n) < 0) { conn_drop(); pthread_mutex_unlock(&G.mu); return 0; }
    rd_init(&G.rd, G.in, n);
    return &G.rd;
}
/* sends everything queued and reads the answer of the last message */
static Rd *vkb_call(void) {
    if (seal() < 0 || conn_flush() < 0) { if (G.fd >= 0) LOGV("no answer"); conn_drop(); pthread_mutex_unlock(&G.mu); return 0; }
    return vkb_answer();
}
/* the same, with a file descriptor sent along with the last message (SCM_RIGHTS: it arrives with that message's first bytes, so what is queued
 * before it goes out on its own first) */
static Rd *vkb_call_fd(int sendfd) {
    if (seal() < 0) { conn_drop(); pthread_mutex_unlock(&G.mu); return 0; }
    size_t head = G.msg, len = G.out.len - G.msg;
    if (head && G.fd >= 0 && write_full(G.fd, G.out.p, head) < 0) { LOGV("the host is gone"); conn_drop(); pthread_mutex_unlock(&G.mu); return 0; }
    union { struct cmsghdr h; char buf[CMSG_SPACE(sizeof(int))]; } u;
    struct iovec iov = { G.out.p + head, len };
    struct msghdr m; memset(&m, 0, sizeof m);
    memset(&u, 0, sizeof u);
    m.msg_iov = &iov; m.msg_iovlen = 1; m.msg_control = u.buf; m.msg_controllen = sizeof u.buf;
    struct cmsghdr *cm = CMSG_FIRSTHDR(&m);
    cm->cmsg_level = SOL_SOCKET; cm->cmsg_type = SCM_RIGHTS; cm->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(cm), &sendfd, sizeof(int));
    ssize_t k;
    do k = sendmsg(G.fd, &m, MSG_NOSIGNAL); while (k < 0 && errno == EINTR);
    if (k < 0 || ((size_t)k < len && write_full(G.fd, G.out.p + head + k, len - (size_t)k) < 0)) { LOGV("the host is gone"); conn_drop(); pthread_mutex_unlock(&G.mu); return 0; }
    G.out.len = 0;
    return vkb_answer();
}
static void vkb_done(Rd *r) { rd_free(r); pthread_mutex_unlock(&G.mu); }
static void vkb_broken(void) { LOGV("an answer did not decode"); conn_drop(); }

/* ---- mapped memory ---- */
#define BLK 4096u
typedef struct memrec {
    struct memrec *next;
    uint64_t id, dev, size;
    uint32_t flags;                     /* of the memory type */
    uint8_t *shadow, *sent;             /* what the program sees; what the host has */
    uint8_t *base; size_t base_len;     /* shared memory: the pages the program, the host and the GPU all use (no shadow then) */
    int mapped; uint64_t map_off, map_size;
} memrec;
static memrec *g_mem;
static void mem_release(memrec *m) { if (m->base) munmap(m->base, m->base_len); free(m->shadow); free(m->sent); free(m); }
static memrec *mem_find(uint64_t id) { for (memrec *m = g_mem; m; m = m->next) if (m->id == id) return m; return 0; }

/* sends the 4 KB blocks of [off, off + size) that differ from what the host has */
static void mem_push(memrec *m, uint64_t off, uint64_t size) {
    if (!m->shadow || off >= m->size) return;
    if (size > m->size - off) size = m->size - off;
    uint64_t end = off + size;
    __atomic_fetch_add(&PF.scanned, size, __ATOMIC_RELAXED);
    for (uint64_t b = off / BLK * BLK; b < end;) {
        uint64_t lo = b < off ? off : b, hi = b + BLK < end ? b + BLK : end;
        if (!memcmp(m->shadow + lo, m->sent + lo, (size_t)(hi - lo))) { b += BLK; continue; }
        uint64_t run = lo, stop = hi;                              /* extend over the blocks that follow and differ */
        for (b += BLK; b < end && stop - run < (8u << 20); b += BLK) {
            uint64_t h2 = b + BLK < end ? b + BLK : end;
            if (!memcmp(m->shadow + b, m->sent + b, (size_t)(h2 - b))) break;
            stop = h2;
        }
        Wr *w = vkb_begin(VKB_OP_MEM_WRITE, 0);
        if (!w) return;
        wr_u64(w, m->id); wr_u64(w, run); wr_u64(w, stop - run);
        wr_bytes(w, m->shadow + run, (size_t)(stop - run));
        memcpy(m->sent + run, m->shadow + run, (size_t)(stop - run));
        __atomic_fetch_add(&PF.bytes[PF_SCAN], stop - run, __ATOMIC_RELAXED);
        vkb_queued();
    }
}
/* what the GPU changed in [off, off + size) comes into the shadow (what the program wrote meanwhile stays) */
static void mem_pull(memrec *m, uint64_t off, uint64_t size) {
    if (!m->shadow || off >= m->size) return;
    if (size > m->size - off) size = m->size - off;
    uint64_t t0 = pf_now();
    Wr *w = vkb_begin(VKB_OP_MEM_READ, 1);
    if (!w) return;
    wr_u64(w, m->id); wr_u64(w, off); wr_u64(w, size);
    Rd *r = vkb_call();
    if (!r) return;
    pf_add(PF_PULL, t0, size);
    if (rd_u32(r) == 1 && rd_left(r) >= size) {
        const uint8_t *src = r->p;
        for (uint64_t b = off; b < off + size; b += BLK) {
            uint64_t n = b + BLK < off + size ? BLK : off + size - b;
            if (memcmp(src + (b - off), m->sent + b, (size_t)n)) {
                memcpy(m->sent + b, src + (b - off), (size_t)n);
                memcpy(m->shadow + b, src + (b - off), (size_t)n);
            }
        }
    }
    vkb_done(r);
}
#define HOST_VISIBLE VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT
#define HOST_COHERENT VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
#define HOST_CACHED VK_MEMORY_PROPERTY_HOST_CACHED_BIT
static int mem_watched(const memrec *m) { return m->mapped && (m->flags & HOST_COHERENT); }
/* before the GPU may read: everything the program wrote into coherent memory */
static void mem_push_all(void) {
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    for (memrec *m = g_mem; m; m = m->next) if (mem_watched(m)) mem_push(m, m->map_off, m->map_size);
    pthread_mutex_unlock(&G.mu);
}
/* after the GPU is done: what it wrote into coherent memory (read-back memory, and anything small) */
static void mem_pull_all(void) {
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    for (memrec *m = g_mem; m; m = m->next)
        if (mem_watched(m) && ((m->flags & HOST_CACHED) || m->map_size <= (1u << 20))) mem_pull(m, m->map_off, m->map_size);
    pthread_mutex_unlock(&G.mu);
}

/* ---- the hooks around generated calls ---- */
static void ahb_submitted(uint32_t n, const VkSubmitInfo *s);
static void ahb_sync(void);
static void ahb_refresh(void);
static void vkb_pre_vkQueueSubmit(VkQueue q, uint32_t n, const VkSubmitInfo *s, VkFence f) { (void)q; (void)n; (void)s; (void)f; uint64_t t0 = pf_now(); mem_push_all(); __atomic_fetch_add(&PF.ns[PF_SCAN], pf_now() - t0, __ATOMIC_RELAXED); ahb_refresh(); pf_tick(); }
/* (after the host has the submit: a fence wait in another thread must not copy a buffer back before the work that draws into it is on the phone's queue) */
static void vkb_post_vkQueueSubmit(VkQueue q, uint32_t n, const VkSubmitInfo *s, VkFence f, VkResult r) { (void)q; (void)f; if (r == VK_SUCCESS) ahb_submitted(n, s); }
static void vkb_pre_vkFreeMemory(VkDevice d, VkDeviceMemory mem, const VkAllocationCallbacks *a) {
    (void)d; (void)a;
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    for (memrec **pp = &g_mem; *pp; pp = &(*pp)->next)
        if ((*pp)->id == (uint64_t)mem) { memrec *m = *pp; *pp = m->next; mem_release(m); break; }
    pthread_mutex_unlock(&G.mu);
}
static void vkb_post_vkQueueWaitIdle(VkQueue q, VkResult r) { (void)q; if (r == VK_SUCCESS) { mem_pull_all(); ahb_sync(); } }
static void vkb_post_vkDeviceWaitIdle(VkDevice d, VkResult r) { (void)d; if (r == VK_SUCCESS) { mem_pull_all(); ahb_sync(); } }
static void vkb_post_vkWaitForFences(VkDevice d, uint32_t n, const VkFence *f, VkBool32 all, uint64_t t, VkResult r) {
    (void)d; (void)n; (void)f; (void)all; (void)t;
    if (r == VK_SUCCESS) { mem_pull_all(); ahb_sync(); }
}
static void vkb_post_vkGetFenceStatus(VkDevice d, VkFence f, VkResult r) { (void)d; (void)f; if (r == VK_SUCCESS) { mem_pull_all(); ahb_sync(); } }
/* an image of planes that are bound one by one (VK_IMAGE_CREATE_DISJOINT_BIT, VkBindImagePlaneMemoryInfo) is not carried: the format says it cannot be had */
static void vkb_post_vkGetPhysicalDeviceFormatProperties(VkPhysicalDevice pd, VkFormat format, VkFormatProperties *p) {
    (void)pd; (void)format;
    if (!p) return;
    p->linearTilingFeatures &= ~(VkFormatFeatureFlags)VK_FORMAT_FEATURE_DISJOINT_BIT;
    p->optimalTilingFeatures &= ~(VkFormatFeatureFlags)VK_FORMAT_FEATURE_DISJOINT_BIT;
    p->bufferFeatures &= ~(VkFormatFeatureFlags)VK_FORMAT_FEATURE_DISJOINT_BIT;
}
static void vkb_post_vkGetPhysicalDeviceMemoryProperties(VkPhysicalDevice pd, VkPhysicalDeviceMemoryProperties *p) {
    struct aemu_obj *o = (struct aemu_obj *)pd;
    if (!o || !p) return;
    if (!o->mp) o->mp = (VkPhysicalDeviceMemoryProperties *)malloc(sizeof(*o->mp));
    if (o->mp) *o->mp = *p;
}
static void vkb_post_vkAllocateMemory(VkDevice device, const VkMemoryAllocateInfo *ai, const VkAllocationCallbacks *a, VkDeviceMemory *pMem, VkResult res) {
    (void)a;
    if (res != VK_SUCCESS || !pMem) return;
    struct aemu_obj *d = (struct aemu_obj *)device;
    uint32_t flags = 0;
    if (d && d->pd && d->pd->mp && ai->memoryTypeIndex < d->pd->mp->memoryTypeCount) flags = d->pd->mp->memoryTypes[ai->memoryTypeIndex].propertyFlags;
    memrec *m = (memrec *)calloc(1, sizeof(*m));
    if (!m) return;
    m->id = (uint64_t)*pMem; m->dev = vkb_obj_id(device); m->size = ai->allocationSize; m->flags = flags;
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    m->next = g_mem; g_mem = m;
    pthread_mutex_unlock(&G.mu);
}
static void vkb_post_vkFreeCommandBuffers(VkDevice d, VkCommandPool p, uint32_t n, const VkCommandBuffer *cb) {
    (void)d; (void)p;
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    for (uint32_t i = 0; i < n; i++) obj_free((struct aemu_obj *)cb[i]);
    pthread_mutex_unlock(&G.mu);
}
static void vkb_post_vkDestroyCommandPool(VkDevice d, VkCommandPool p, const VkAllocationCallbacks *a) {
    (void)d; (void)a;
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    obj_free_children((uint64_t)p);
    pthread_mutex_unlock(&G.mu);
}
/* ---- sync_fd semaphores and AHardwareBuffer images: types and constants (the code is below, "sync_fd semaphores") ---- */
#define H_SYNC_FD 0x10u
#define H_AHB 0x400u
#define QF_EXTERNAL (~1U)
#define QF_FOREIGN (~2U)
#define AHB_USAGE_GPU_SAMPLED 0x100u
#define AHB_USAGE_GPU_COLOR 0x200u
typedef struct { VkStructureType sType; void *pNext; uint64_t usage; } ahb_usage_t;                       /* VkAndroidHardwareBufferUsageANDROID */
typedef struct { VkStructureType sType; void *pNext; VkDeviceSize allocationSize; uint32_t memoryTypeBits; } ahb_props_t;   /* ...PropertiesANDROID */
typedef struct {                                                                                           /* ...FormatPropertiesANDROID */
    VkStructureType sType; void *pNext; VkFormat format; uint64_t externalFormat; VkFormatFeatureFlags formatFeatures; VkComponentMapping comps;
    VkSamplerYcbcrModelConversion model; VkSamplerYcbcrRange range; VkChromaLocation xo, yo;
} ahb_fmt_props_t;
typedef struct { VkStructureType sType; const void *pNext; void *buffer; } ahb_import_t;                  /* VkImportAndroidHardwareBufferInfoANDROID */
typedef struct { uint32_t width, height, layers, format; uint64_t usage; uint32_t stride, rfu0; uint64_t rfu1; } ahb_desc_t;   /* AHardwareBuffer_Desc */
static const void *(*g_ahb_handle)(const void *);
static void (*g_ahb_describe)(const void *, ahb_desc_t *);
static VkFormat ahb_vkformat(uint32_t f) {
    switch (f) {
    case 1: case 2: return VK_FORMAT_R8G8B8A8_UNORM;              /* R8G8B8A8, R8G8B8X8 */
    case 4: return VK_FORMAT_R5G6B5_UNORM_PACK16;
    case 0x16: return VK_FORMAT_R16G16B16A16_SFLOAT;
    case 0x2b: return VK_FORMAT_A2B10G10R10_UNORM_PACK32;
    case 0x38: return VK_FORMAT_R8_UNORM;
    default: return VK_FORMAT_UNDEFINED;
    }
}
static uint32_t ahb_bpp(VkFormat f) {
    switch (f) {
    case VK_FORMAT_R8G8B8A8_UNORM: case VK_FORMAT_A2B10G10R10_UNORM_PACK32: return 4;
    case VK_FORMAT_R16G16B16A16_SFLOAT: return 8;
    case VK_FORMAT_R5G6B5_UNORM_PACK16: return 2;
    case VK_FORMAT_R8_UNORM: return 1;
    default: return 0;
    }
}

static void wsi_forget_device(uint64_t dev);
static void ahb_forget_device(uint64_t dev);
static void ahb_forget_image(uint64_t image);
static int ahb_load(void);
static int ahb_is_image_request(const VkImageCreateInfo *ci);
static VkResult ahb_create_image(VkDevice device, const VkImageCreateInfo *ci, const VkAllocationCallbacks *a, VkImage *out);
static void vkb_post_vkDestroyDevice(VkDevice d, const VkAllocationCallbacks *a) {
    (void)a;
    uint64_t id = vkb_obj_id(d);
    wsi_forget_device(id);
    ahb_forget_device(id);
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    for (memrec **pp = &g_mem; *pp;) {
        memrec *m = *pp;
        if (m->dev == id) { *pp = m->next; mem_release(m); } else pp = &m->next;
    }
    obj_free_children(id);
    obj_free((struct aemu_obj *)d);
    pthread_mutex_unlock(&G.mu);
}
static void vkb_post_vkDestroyInstance(VkInstance i, const VkAllocationCallbacks *a) {
    (void)a;
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    obj_free_children(vkb_obj_id(i));
    obj_free((struct aemu_obj *)i);
    pthread_mutex_unlock(&G.mu);
}

#include "g_codec.h"
#include "g_guest.h"

/* ---- calls the guest answers or filters itself ---- */
/* Which Vulkan version this driver shows: 1.1 on Android 9 (API 28) and newer, 1.0 on Android 7 / 8. Android 9's loader is the first with Vulkan 1.1, and
 * hwui of Android 10+ aborts ("Physical device Vulkan version < 1.1") on a driver below it. The API level is the guest's own ro.build.version.sdk, read once.
 * When it cannot be read the driver stays at 1.0 (what every guest can take). The phone's own driver may be lower than that: then its version is shown. */
#ifdef __ANDROID__
extern int __system_property_get(const char *name, char *value);
#else
/* desktop test builds (tests/run-desktop.sh): the level comes from the environment, VKB_TEST_SDK, 34 when it is not set */
static int __system_property_get(const char *name, char *value) { (void)name; const char *e = getenv("VKB_TEST_SDK"); strcpy(value, e ? e : "34"); return (int)strlen(value); }
#endif
static uint32_t g_level;
static uint32_t vk_level(void) {
    if (!g_level) {
        char v[96]; memset(v, 0, sizeof v);
        int n = __system_property_get("ro.build.version.sdk", v), api = 0;
        for (int i = 0; n > 0 && v[i] >= '0' && v[i] <= '9' && i < 9; i++) api = api * 10 + (v[i] - '0');
        g_level = api >= 28 ? VK_API_VERSION_1_1 : VK_API_VERSION_1_0;
    }
    return g_level;
}
static void keep_in_the_box(VkPhysicalDeviceProperties *p) {
    uint32_t top = vk_level(), have = p->apiVersion & ~0xFFFu;            /* (the patch number is dropped: 1.1.0 / 1.0.0) */
    p->apiVersion = have < top ? have : top;
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetPhysicalDeviceProperties(VkPhysicalDevice pd, VkPhysicalDeviceProperties *p) {
    gen_vkGetPhysicalDeviceProperties(pd, p);
    if (p) keep_in_the_box(p);
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetPhysicalDeviceFeatures(VkPhysicalDevice pd, VkPhysicalDeviceFeatures *f) {
    gen_vkGetPhysicalDeviceFeatures(pd, f);
    if (!f) return;
    f->sparseBinding = f->sparseResidencyBuffer = f->sparseResidencyImage2D = f->sparseResidencyImage3D = VK_FALSE;
    f->sparseResidency2Samples = f->sparseResidency4Samples = f->sparseResidency8Samples = f->sparseResidency16Samples = VK_FALSE;
    f->sparseResidencyAliased = VK_FALSE;
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetPhysicalDeviceQueueFamilyProperties(VkPhysicalDevice pd, uint32_t *n, VkQueueFamilyProperties *p) {
    gen_vkGetPhysicalDeviceQueueFamilyProperties(pd, n, p);
    if (p && n) for (uint32_t i = 0; i < *n; i++) p[i].queueFlags &= ~(VkQueueFlags)VK_QUEUE_SPARSE_BINDING_BIT;
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkCreateInstance(const VkInstanceCreateInfo *ci, const VkAllocationCallbacks *a, VkInstance *out) {
    if (!ci || !out) return VK_ERROR_INITIALIZATION_FAILED;
    VkInstanceCreateInfo c = *ci;
    c.pNext = 0; c.enabledLayerCount = 0; c.ppEnabledLayerNames = 0; c.enabledExtensionCount = 0; c.ppEnabledExtensionNames = 0;
    VkApplicationInfo app;
    if (c.pApplicationInfo) { app = *c.pApplicationInfo; app.pNext = 0; c.pApplicationInfo = &app; }
    return gen_vkCreateInstance(&c, a, out);
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkCreateDevice(VkPhysicalDevice pd, const VkDeviceCreateInfo *ci, const VkAllocationCallbacks *a, VkDevice *out) {
    if (!ci || !out) return VK_ERROR_INITIALIZATION_FAILED;
    VkDeviceCreateInfo c = *ci;
    /* Added for AEmulator Plus (2026-12-03): a program that enables features the Vulkan 1.1 way (a VkPhysicalDeviceFeatures2 chained in pNext, pEnabledFeatures NULL: Impeller,
     * Flutter's renderer, does) had them all dropped with the chain, so the phone's device ran with none of them on. The Features2 block is sent as the plain feature set. */
    VkPhysicalDeviceFeatures f1;
    if (!c.pEnabledFeatures) {
        for (const VkBaseInStructure *p = (const VkBaseInStructure *)ci->pNext; p; p = p->pNext)
            if (p->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2) {
                f1 = ((const VkPhysicalDeviceFeatures2 *)p)->features; c.pEnabledFeatures = &f1;
                static int said; if (said++ < 3) { uint32_t n = 0; const VkBool32 *b = (const VkBool32 *)&f1; for (size_t i = 0; i < sizeof f1 / sizeof(VkBool32); i++) n += b[i] != 0; LOGV("vkCreateDevice: %u features enabled through a Features2 chain (samplerAnisotropy %d, independentBlend %d)", n, (int)f1.samplerAnisotropy, (int)f1.independentBlend); }
                break;
            }
    }
    c.pNext = 0; c.enabledLayerCount = 0; c.ppEnabledLayerNames = 0; c.enabledExtensionCount = 0; c.ppEnabledExtensionNames = 0;
    VkResult r = gen_vkCreateDevice(pd, &c, a, out);
    if (r == VK_SUCCESS && *out) {
        ((struct aemu_obj *)*out)->pd = (struct aemu_obj *)pd;
        if (ci->queueCreateInfoCount && ci->pQueueCreateInfos) ((struct aemu_obj *)*out)->qfam = ci->pQueueCreateInfos[0].queueFamilyIndex;
    }
    return r;
}
/* The instance extensions a Vulkan 1.1 program needs of a 1.0 driver (they became core in 1.1): see "Vulkan 1.1's physical-device queries" below. They are
 * promises about functions of this file only: aemu_vkCreateInstance still drops every extension before the host sees the call. */
static const struct { const char *name; uint32_t spec; } k_instance_exts[] = {
    { "VK_KHR_get_physical_device_properties2", 2 },
    { "VK_KHR_external_memory_capabilities", 1 },
    { "VK_KHR_external_semaphore_capabilities", 1 },
    { "VK_KHR_external_fence_capabilities", 1 },
};
#define N_INSTANCE_EXTS ((uint32_t)(sizeof k_instance_exts / sizeof k_instance_exts[0]))
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkEnumerateInstanceExtensionProperties(const char *layer, uint32_t *n, VkExtensionProperties *p) {
    if (layer) return VK_ERROR_LAYER_NOT_PRESENT;
    if (!n) return VK_SUCCESS;
    if (!p) { *n = N_INSTANCE_EXTS; return VK_SUCCESS; }
    uint32_t m = *n < N_INSTANCE_EXTS ? *n : N_INSTANCE_EXTS;
    for (uint32_t i = 0; i < m; i++) {
        memset(&p[i], 0, sizeof p[i]);
        for (uint32_t k = 0; k + 1 < VK_MAX_EXTENSION_NAME_SIZE && k_instance_exts[i].name[k]; k++) p[i].extensionName[k] = k_instance_exts[i].name[k];
        p[i].specVersion = k_instance_exts[i].spec;
    }
    *n = m;
    return m < N_INSTANCE_EXTS ? VK_INCOMPLETE : VK_SUCCESS;
}
static uint32_t pd_caps(VkPhysicalDevice pd);
/* The device extensions: VK_ANDROID_native_buffer (what Android's loader builds its swapchains on; VK_KHR_swapchain is the loader's own) and what hwui's Vulkan
 * (Skia) needs of a driver: sync_fd semaphores (VK_KHR_external_semaphore_fd: hwui aborts "Missing required external semaphore extension" without it) and
 * AHardwareBuffer images (every hwui window buffer is one), with the Vulkan 1.1 extensions Skia looks for by name. They are promises about functions of this
 * file: aemu_vkCreateDevice still drops every extension before the host sees the call. need: 0 always, 1 Vulkan 1.1 shown, 2 and AHardwareBuffer usable
 * in this guest (libnativewindow), 3 and the phone has ycbcr conversion. */
static const struct { const char *name; uint32_t spec; int need; } k_dev_exts[] = {
    { "VK_ANDROID_native_buffer", 5, 0 },
    { "VK_KHR_external_semaphore", 1, 1 }, { "VK_KHR_external_semaphore_fd", 1, 1 },
    { "VK_KHR_external_memory", 1, 2 }, { "VK_ANDROID_external_memory_android_hardware_buffer", 5, 2 }, { "VK_EXT_queue_family_foreign", 1, 2 },
    { "VK_KHR_dedicated_allocation", 3, 1 }, { "VK_KHR_get_memory_requirements2", 1, 1 }, { "VK_KHR_bind_memory2", 1, 1 },
    { "VK_KHR_maintenance1", 2, 1 }, { "VK_KHR_maintenance2", 1, 1 }, { "VK_KHR_maintenance3", 1, 1 }, { "VK_KHR_image_format_list", 1, 1 },
    { "VK_KHR_sampler_ycbcr_conversion", 14, 3 },
};
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkEnumerateDeviceExtensionProperties(VkPhysicalDevice pd, const char *layer, uint32_t *n, VkExtensionProperties *p) {
    if (layer) return VK_ERROR_LAYER_NOT_PRESENT;
    if (!n) return VK_SUCCESS;
    int l11 = vk_level() >= VK_MAKE_VERSION(1, 1, 0), ahb = l11 && ahb_load();
    int ycbcr = -1;
    uint32_t cnt = 0, cap = p ? *n : 0;
    for (size_t i = 0; i < sizeof k_dev_exts / sizeof k_dev_exts[0]; i++) {
        int need = k_dev_exts[i].need;
        if ((need >= 1 && !l11) || (need == 2 && !ahb)) continue;
        if (need == 3) { if (ycbcr < 0) ycbcr = (pd_caps(pd) & VKB_PDCAP_YCBCR) ? 1 : 0; if (!ycbcr) continue; }
        if (p && cnt < cap) {
            memset(&p[cnt], 0, sizeof p[cnt]);
            for (uint32_t k = 0; k + 1 < VK_MAX_EXTENSION_NAME_SIZE && k_dev_exts[i].name[k]; k++) p[cnt].extensionName[k] = k_dev_exts[i].name[k];
            p[cnt].specVersion = k_dev_exts[i].spec;
        }
        cnt++;
    }
    if (!p) { *n = cnt; return VK_SUCCESS; }
    *n = cnt < cap ? cnt : cap;
    return cnt > cap ? VK_INCOMPLETE : VK_SUCCESS;
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkEnumerateInstanceLayerProperties(uint32_t *n, VkLayerProperties *p) { (void)p; if (n) *n = 0; return VK_SUCCESS; }
/* Android's loader asks the driver for this one at instance creation and fails the whole instance when it is missing ("missing instance proc"). No sparse
 * resources are offered (sparseBinding and the residency features are reported off), so there is nothing to list for any format. */
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetPhysicalDeviceSparseImageFormatProperties(VkPhysicalDevice pd, VkFormat format, VkImageType type, VkSampleCountFlagBits samples,
        VkImageUsageFlags usage, VkImageTiling tiling, uint32_t *n, VkSparseImageFormatProperties *p) {
    (void)pd; (void)format; (void)type; (void)samples; (void)usage; (void)tiling; (void)p;
    if (n) *n = 0;
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkEnumerateDeviceLayerProperties(VkPhysicalDevice pd, uint32_t *n, VkLayerProperties *p) { (void)pd; (void)p; if (n) *n = 0; return VK_SUCCESS; }
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkEnumerateInstanceVersion(uint32_t *v) { if (v) *v = vk_level(); return VK_SUCCESS; }

/* ---- Vulkan 1.1's physical-device queries (core names and _KHR names) ----
 * Android's loader (libvulkan.so) tells every program that the instance is 1.1 or newer, whatever this driver is (the app's probe on Android 17 printed
 * "loader=1.4.0 ... instanceApi=1.1.0" over a device of API 1.0.0), so programs go on to call vkGetPhysicalDeviceProperties2, Features2, ... The loader forwards
 * them to the driver's function of that name - or of the _KHR name of VK_KHR_get_physical_device_properties2 - and a driver that has neither is called through
 * a null pointer. Seen on Android 17 (guest/dev/aemu_crash.log, logcat): the GPU process of Chrome and a Vulkan sample app died with pc 0, called from
 * libvulkan.so GetPhysicalDeviceProperties2+56 and GetPhysicalDeviceFeatures2+56; Chrome then gave up with "Timed out waiting for GPU channel".
 * So the driver answers all of them, and offers the four instance extensions that stand for them (k_instance_exts). Each is built on the 1.0 call above or
 * below it: the 1.0 part is filled in. The structures a program chains behind it (pNext) are left as the program made them - the driver shows Vulkan 1.0 and
 * none of the phone driver's extensions, so there is nothing of theirs to fill in. Nothing here is sent to the host except the 1.0 call itself. */
/* the structures of Vulkan 1.1 a program chains behind Properties2 / Features2: the driver has no multiview, protected memory, ycbcr, 16-bit storage,
 * variable pointers, subgroup operations or device groups, so they read "not there" instead of whatever the program left in them */
/* what the phone's driver can do beyond what Vulkan 1.0 structures say (VKB_OP_PD_CAPS), asked once per physical device */
static uint32_t pd_caps(VkPhysicalDevice pd) {
    struct aemu_obj *o = (struct aemu_obj *)pd;
    if (!o) return 0;
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    if (!o->caps_known) {
        Wr *w = vkb_begin(VKB_OP_PD_CAPS, 1);
        if (w) {
            wr_u64(w, o->id);
            Rd *r = vkb_call();
            if (r) {
                uint32_t c = rd_u32(r); int bad = r->err;
                vkb_done(r);
                if (!bad) { o->caps = c; o->caps_known = 1; }
            }
        }
    }
    uint32_t c = o->caps;
    pthread_mutex_unlock(&G.mu);
    return c;
}
#define CLEAR_BODY(T) memset((char *)s + sizeof(VkBaseOutStructure), 0, sizeof(T) - sizeof(VkBaseOutStructure))
static void clear_chain_properties(void *pNext) {
    for (VkBaseOutStructure *s = (VkBaseOutStructure *)pNext; s; s = s->pNext) switch ((int)s->sType) {
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES: CLEAR_BODY(VkPhysicalDeviceSubgroupProperties); break;
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_POINT_CLIPPING_PROPERTIES: CLEAR_BODY(VkPhysicalDevicePointClippingProperties); break;
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MULTIVIEW_PROPERTIES: CLEAR_BODY(VkPhysicalDeviceMultiviewProperties); break;
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ID_PROPERTIES: CLEAR_BODY(VkPhysicalDeviceIDProperties); break;
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROTECTED_MEMORY_PROPERTIES: CLEAR_BODY(VkPhysicalDeviceProtectedMemoryProperties); break;
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MAINTENANCE_3_PROPERTIES: {
            VkPhysicalDeviceMaintenance3Properties *m = (VkPhysicalDeviceMaintenance3Properties *)s;
            m->maxPerSetDescriptors = 1024; m->maxMemoryAllocationSize = 1ull << 30; break;
        }
        default: break;
    }
}
static void clear_chain_features(VkPhysicalDevice pd, void *pNext) {
    for (VkBaseOutStructure *s = (VkBaseOutStructure *)pNext; s; s = s->pNext) switch ((int)s->sType) {
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_16BIT_STORAGE_FEATURES: CLEAR_BODY(VkPhysicalDevice16BitStorageFeatures); break;
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MULTIVIEW_FEATURES: CLEAR_BODY(VkPhysicalDeviceMultiviewFeatures); break;
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VARIABLE_POINTERS_FEATURES: CLEAR_BODY(VkPhysicalDeviceVariablePointersFeatures); break;
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROTECTED_MEMORY_FEATURES: CLEAR_BODY(VkPhysicalDeviceProtectedMemoryFeatures); break;
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SAMPLER_YCBCR_CONVERSION_FEATURES:
            CLEAR_BODY(VkPhysicalDeviceSamplerYcbcrConversionFeatures);
            ((VkPhysicalDeviceSamplerYcbcrConversionFeatures *)s)->samplerYcbcrConversion = (pd_caps(pd) & VKB_PDCAP_YCBCR) ? VK_TRUE : VK_FALSE;
            break;
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_DRAW_PARAMETERS_FEATURES: CLEAR_BODY(VkPhysicalDeviceShaderDrawParametersFeatures); break;
        default: break;
    }
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetPhysicalDeviceProperties2(VkPhysicalDevice pd, VkPhysicalDeviceProperties2 *p) {
    if (!p) return;
    aemu_vkGetPhysicalDeviceProperties(pd, &p->properties);
    clear_chain_properties(p->pNext);
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetPhysicalDeviceFeatures2(VkPhysicalDevice pd, VkPhysicalDeviceFeatures2 *f) {
    if (!f) return;
    aemu_vkGetPhysicalDeviceFeatures(pd, &f->features);
    clear_chain_features(pd, f->pNext);
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetPhysicalDeviceFormatProperties2(VkPhysicalDevice pd, VkFormat format, VkFormatProperties2 *p) {
    if (p) gen_vkGetPhysicalDeviceFormatProperties(pd, format, &p->formatProperties);
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkGetPhysicalDeviceImageFormatProperties2(VkPhysicalDevice pd, const VkPhysicalDeviceImageFormatInfo2 *info, VkImageFormatProperties2 *p) {
    if (!info || !p) return VK_ERROR_INITIALIZATION_FAILED;
    if (info->flags & VK_IMAGE_CREATE_DISJOINT_BIT) return VK_ERROR_FORMAT_NOT_SUPPORTED;
    /* the one external memory type offered is an AHardwareBuffer (see below), for formats a gralloc buffer can have; any other handle type is a format that cannot be had that way */
    int ahb = 0;
    for (const VkBaseInStructure *s = (const VkBaseInStructure *)info->pNext; s; s = s->pNext)
        if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO && ((const VkPhysicalDeviceExternalImageFormatInfo *)s)->handleType) {
            if (((const VkPhysicalDeviceExternalImageFormatInfo *)s)->handleType != 0x400 /* AHB */ || !ahb_load() || !ahb_bpp(info->format) || info->type != VK_IMAGE_TYPE_2D)
                return VK_ERROR_FORMAT_NOT_SUPPORTED;
            ahb = 1;
        }
    VkResult r = gen_vkGetPhysicalDeviceImageFormatProperties(pd, info->format, info->type, info->tiling, info->usage, info->flags, &p->imageFormatProperties);
    if (r == VK_SUCCESS)
        for (VkBaseOutStructure *s = (VkBaseOutStructure *)p->pNext; s; s = s->pNext) {
            if (s->sType == VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES) {
                VkExternalMemoryProperties *m = &((VkExternalImageFormatProperties *)s)->externalMemoryProperties;
                memset(m, 0, sizeof *m);
                if (ahb) { m->externalMemoryFeatures = VK_EXTERNAL_MEMORY_FEATURE_DEDICATED_ONLY_BIT | VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT; m->compatibleHandleTypes = 0x400; }
            } else if ((int)s->sType == 1000129000 /* VkAndroidHardwareBufferUsageANDROID */) {
                /* the gralloc usage the buffer needs: GPU sampling and colour output, and the CPU access the bridge copies through */
                ((ahb_usage_t *)s)->usage = AHB_USAGE_GPU_SAMPLED | AHB_USAGE_GPU_COLOR | 0x33;
            }
        }
    return r;
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetPhysicalDeviceQueueFamilyProperties2(VkPhysicalDevice pd, uint32_t *n, VkQueueFamilyProperties2 *p) {
    if (!n) return;
    uint32_t real = 0;
    aemu_vkGetPhysicalDeviceQueueFamilyProperties(pd, &real, 0);
    if (!p) { *n = real; return; }
    if (*n > real) *n = real;
    if (!*n) return;
    VkQueueFamilyProperties *tmp = (VkQueueFamilyProperties *)calloc(*n, sizeof *tmp);
    if (!tmp) { *n = 0; return; }
    uint32_t got = *n;
    aemu_vkGetPhysicalDeviceQueueFamilyProperties(pd, &got, tmp);       /* (filtered like the 1.0 call: no sparse binding) */
    if (got > *n) got = *n;
    for (uint32_t i = 0; i < got; i++) p[i].queueFamilyProperties = tmp[i];
    *n = got;
    free(tmp);
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetPhysicalDeviceMemoryProperties2(VkPhysicalDevice pd, VkPhysicalDeviceMemoryProperties2 *p) {
    if (p) gen_vkGetPhysicalDeviceMemoryProperties(pd, &p->memoryProperties);
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetPhysicalDeviceSparseImageFormatProperties2(VkPhysicalDevice pd, const VkPhysicalDeviceSparseImageFormatInfo2 *info, uint32_t *n, VkSparseImageFormatProperties2 *p) {
    (void)pd; (void)info; (void)p;                                      /* no sparse resources are offered */
    if (n) *n = 0;
}
/* no handle type of any external memory / semaphore / fence is supported: no features, and the type asked about is its own only compatible one */
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetPhysicalDeviceExternalBufferProperties(VkPhysicalDevice pd, const VkPhysicalDeviceExternalBufferInfo *info, VkExternalBufferProperties *p) {
    (void)pd;
    if (!p) return;
    p->externalMemoryProperties.externalMemoryFeatures = 0;
    p->externalMemoryProperties.exportFromImportedHandleTypes = 0;
    p->externalMemoryProperties.compatibleHandleTypes = info ? (VkExternalMemoryHandleTypeFlags)info->handleType : 0;
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetPhysicalDeviceExternalSemaphoreProperties(VkPhysicalDevice pd, const VkPhysicalDeviceExternalSemaphoreInfo *info, VkExternalSemaphoreProperties *p) {
    (void)pd;
    if (!p) return;
    if (info && info->handleType == 0x10 /* SYNC_FD: see the sync fds below */) {
        p->exportFromImportedHandleTypes = 0x10; p->compatibleHandleTypes = 0x10;
        p->externalSemaphoreFeatures = VK_EXTERNAL_SEMAPHORE_FEATURE_EXPORTABLE_BIT | VK_EXTERNAL_SEMAPHORE_FEATURE_IMPORTABLE_BIT;
        return;
    }
    p->exportFromImportedHandleTypes = 0;
    p->compatibleHandleTypes = info ? (VkExternalSemaphoreHandleTypeFlags)info->handleType : 0;
    p->externalSemaphoreFeatures = 0;
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetPhysicalDeviceExternalFenceProperties(VkPhysicalDevice pd, const VkPhysicalDeviceExternalFenceInfo *info, VkExternalFenceProperties *p) {
    (void)pd;
    if (!p) return;
    p->exportFromImportedHandleTypes = 0;
    p->compatibleHandleTypes = info ? (VkExternalFenceHandleTypeFlags)info->handleType : 0;
    p->externalFenceFeatures = 0;
}
/* every physical device is a group of its own (what a driver without VK_KHR_device_group_creation shows) */
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkEnumeratePhysicalDeviceGroups(VkInstance inst, uint32_t *n, VkPhysicalDeviceGroupProperties *p) {
    if (!n) return VK_ERROR_INITIALIZATION_FAILED;
    VkPhysicalDevice pds[16]; uint32_t cnt = 16;
    VkResult r = gen_vkEnumeratePhysicalDevices(inst, &cnt, pds);
    if (r < 0) return r;
    if (cnt > 16) cnt = 16;
    if (!p) { *n = cnt; return VK_SUCCESS; }
    uint32_t m = *n < cnt ? *n : cnt;
    for (uint32_t i = 0; i < m; i++) {
        p[i].physicalDeviceCount = 1;
        memset(p[i].physicalDevices, 0, sizeof p[i].physicalDevices);
        p[i].physicalDevices[0] = pds[i];
        p[i].subsetAllocation = VK_FALSE;
    }
    *n = m;
    return m < cnt ? VK_INCOMPLETE : VK_SUCCESS;
}

/* ---- Vulkan 1.1's device commands ----
 * The driver says 1.1 (vk_level), so the loader and programs call these. Each is built on the 1.0 command under it; what 1.1 adds beyond that is not
 * offered (device groups of more than one device, protected memory, ycbcr conversion, dispatch with a base group) and is refused or ignored as the spec allows. */
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkBindImageMemory(VkDevice d, VkImage image, VkDeviceMemory mem, VkDeviceSize off);
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkBindBufferMemory2(VkDevice d, uint32_t n, const VkBindBufferMemoryInfo *info) {
    VkResult r = VK_SUCCESS;
    for (uint32_t i = 0; info && i < n; i++) { VkResult x = gen_vkBindBufferMemory(d, info[i].buffer, info[i].memory, info[i].memoryOffset); if (x != VK_SUCCESS) r = x; }
    return r;
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkBindImageMemory2(VkDevice d, uint32_t n, const VkBindImageMemoryInfo *info) {
    VkResult r = VK_SUCCESS;
    for (uint32_t i = 0; info && i < n; i++) { VkResult x = aemu_vkBindImageMemory(d, info[i].image, info[i].memory, info[i].memoryOffset); if (x != VK_SUCCESS) r = x; }
    return r;
}
static void clear_dedicated(void *pNext) {
    for (VkBaseOutStructure *s = (VkBaseOutStructure *)pNext; s; s = s->pNext)
        if (s->sType == VK_STRUCTURE_TYPE_MEMORY_DEDICATED_REQUIREMENTS) { ((VkMemoryDedicatedRequirements *)s)->prefersDedicatedAllocation = VK_FALSE; ((VkMemoryDedicatedRequirements *)s)->requiresDedicatedAllocation = VK_FALSE; }
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetImageMemoryRequirements2(VkDevice d, const VkImageMemoryRequirementsInfo2 *info, VkMemoryRequirements2 *p) {
    if (!info || !p) return;
    gen_vkGetImageMemoryRequirements(d, info->image, &p->memoryRequirements);
    clear_dedicated(p->pNext);
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetBufferMemoryRequirements2(VkDevice d, const VkBufferMemoryRequirementsInfo2 *info, VkMemoryRequirements2 *p) {
    if (!info || !p) return;
    gen_vkGetBufferMemoryRequirements(d, info->buffer, &p->memoryRequirements);
    clear_dedicated(p->pNext);
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetImageSparseMemoryRequirements2(VkDevice d, const VkImageSparseMemoryRequirementsInfo2 *info, uint32_t *n, VkSparseImageMemoryRequirements2 *p) {
    (void)d; (void)info; (void)p;
    if (n) *n = 0;
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkTrimCommandPool(VkDevice d, VkCommandPool pool, VkCommandPoolTrimFlags flags) { (void)d; (void)pool; (void)flags; }
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetDeviceQueue2(VkDevice d, const VkDeviceQueueInfo2 *info, VkQueue *q) {
    if (!q) return;
    if (!info || info->flags) { *q = VK_NULL_HANDLE; return; }              /* (no protected queues) */
    gen_vkGetDeviceQueue(d, info->queueFamilyIndex, info->queueIndex, q);
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetDeviceGroupPeerMemoryFeatures(VkDevice d, uint32_t heap, uint32_t local, uint32_t remote, VkPeerMemoryFeatureFlags *f) {
    (void)d; (void)heap; (void)local; (void)remote;
    if (f) *f = VK_PEER_MEMORY_FEATURE_COPY_SRC_BIT | VK_PEER_MEMORY_FEATURE_COPY_DST_BIT | VK_PEER_MEMORY_FEATURE_GENERIC_SRC_BIT | VK_PEER_MEMORY_FEATURE_GENERIC_DST_BIT;
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkCmdSetDeviceMask(VkCommandBuffer cb, uint32_t mask) { (void)cb; (void)mask; }     /* (one device: mask 1 is the only valid one) */
static VKAPI_ATTR void VKAPI_CALL aemu_vkCmdDispatchBase(VkCommandBuffer cb, uint32_t bx, uint32_t by, uint32_t bz, uint32_t x, uint32_t y, uint32_t z) {
    if (bx | by | bz) return;                                               /* (a base group cannot be shown to the shader) */
    gen_vkCmdDispatch(cb, x, y, z);
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetDescriptorSetLayoutSupport(VkDevice d, const VkDescriptorSetLayoutCreateInfo *ci, VkDescriptorSetLayoutSupport *p) {
    (void)d; (void)ci;
    if (p) p->supported = VK_TRUE;
}
/* descriptor update templates live in the guest only: a template is a copy of its entries, and an update turns it into vkUpdateDescriptorSets */
typedef struct { uint32_t n; VkDescriptorUpdateTemplateEntry e[1]; } aemu_template;
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkCreateDescriptorUpdateTemplate(VkDevice d, const VkDescriptorUpdateTemplateCreateInfo *ci, const VkAllocationCallbacks *a, VkDescriptorUpdateTemplate *out) {
    (void)d; (void)a;
    if (!ci || !out || ci->templateType != VK_DESCRIPTOR_UPDATE_TEMPLATE_TYPE_DESCRIPTOR_SET) return VK_ERROR_FEATURE_NOT_PRESENT;   /* (no push descriptors) */
    aemu_template *t = (aemu_template *)calloc(1, sizeof(aemu_template) + (ci->descriptorUpdateEntryCount ? ci->descriptorUpdateEntryCount - 1 : 0) * sizeof(VkDescriptorUpdateTemplateEntry));
    if (!t) return VK_ERROR_OUT_OF_HOST_MEMORY;
    t->n = ci->descriptorUpdateEntryCount;
    for (uint32_t i = 0; i < t->n; i++) t->e[i] = ci->pDescriptorUpdateEntries[i];
    *out = (VkDescriptorUpdateTemplate)(uintptr_t)t;
    return VK_SUCCESS;
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkDestroyDescriptorUpdateTemplate(VkDevice d, VkDescriptorUpdateTemplate t, const VkAllocationCallbacks *a) { (void)d; (void)a; free((void *)(uintptr_t)t); }
static VKAPI_ATTR void VKAPI_CALL aemu_vkUpdateDescriptorSetWithTemplate(VkDevice d, VkDescriptorSet set, VkDescriptorUpdateTemplate tpl, const void *data) {
    aemu_template *t = (aemu_template *)(uintptr_t)tpl;
    if (!t || !data || !t->n) return;
    VkWriteDescriptorSet *w = (VkWriteDescriptorSet *)calloc(t->n, sizeof *w);
    void **gathered = (void **)calloc(t->n, sizeof(void *));         /* (arrays built here, freed after the update) */
    if (!w || !gathered) { free(w); free(gathered); return; }
    for (uint32_t i = 0; i < t->n; i++) {
        const VkDescriptorUpdateTemplateEntry *e = &t->e[i];
        int image = e->descriptorType == VK_DESCRIPTOR_TYPE_SAMPLER || e->descriptorType == VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER ||
                    e->descriptorType == VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE || e->descriptorType == VK_DESCRIPTOR_TYPE_STORAGE_IMAGE ||
                    e->descriptorType == VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT;
        int texel = e->descriptorType == VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER || e->descriptorType == VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER;
        size_t sz = image ? sizeof(VkDescriptorImageInfo) : texel ? sizeof(VkBufferView) : sizeof(VkDescriptorBufferInfo);
        w[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        w[i].dstSet = set; w[i].dstBinding = e->dstBinding; w[i].dstArrayElement = e->dstArrayElement;
        w[i].descriptorCount = e->descriptorCount; w[i].descriptorType = e->descriptorType;
        const char *src = (const char *)data + e->offset;
        if (e->descriptorCount > 1 && e->stride != sz) {            /* the elements are e->stride apart: gather them into one array */
            char *g = (char *)malloc((size_t)e->descriptorCount * sz);
            if (!g) { w[i].descriptorCount = 0; continue; }
            for (uint32_t k = 0; k < e->descriptorCount; k++) memcpy(g + k * sz, src + (size_t)k * e->stride, sz);
            gathered[i] = g; src = g;
        }
        if (image) w[i].pImageInfo = (const VkDescriptorImageInfo *)src;
        else if (texel) w[i].pTexelBufferView = (const VkBufferView *)src;
        else w[i].pBufferInfo = (const VkDescriptorBufferInfo *)src;
    }
    gen_vkUpdateDescriptorSets(d, t->n, w, 0, 0);
    for (uint32_t i = 0; i < t->n; i++) free(gathered[i]);
    free(gathered); free(w);
}

/* ---- the three Vulkan 1.0 device commands the guest answers by itself ----
 * Android's loader (libvulkan.so) asks the driver for EVERY Vulkan 1.0 device command when a device is made and fails vkCreateDevice with
 * VK_ERROR_INITIALIZATION_FAILED if one is missing ("missing dev proc: vkGetDeviceMemoryCommitment" ... in logcat, 22 of them on Android 17: no program
 * could make a device, so every Vulkan app drew nothing). The events, queries and the rest are in the generated table; these three are answered here. */
/* no pipeline cache data: a program that stores the blob gets an empty one, and starts from an empty cache next time (the phone's driver caches by itself) */
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkGetPipelineCacheData(VkDevice d, VkPipelineCache cache, size_t *size, void *data) {
    (void)d; (void)cache; (void)data;
    if (!size) return VK_ERROR_INITIALIZATION_FAILED;
    *size = 0;
    return VK_SUCCESS;
}
/* no sparse resources are offered (sparseBinding and the residency features read off, no queue family has the sparse bit) */
static VKAPI_ATTR void VKAPI_CALL aemu_vkGetImageSparseMemoryRequirements(VkDevice d, VkImage image, uint32_t *n, VkSparseImageMemoryRequirements *p) {
    (void)d; (void)image; (void)p;
    if (n) *n = 0;
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkQueueBindSparse(VkQueue q, uint32_t n, const VkBindSparseInfo *info, VkFence fence) {
    (void)q; (void)n; (void)info; (void)fence;
    return VK_ERROR_FEATURE_NOT_PRESENT;
}

/* ---- memory shared with the host (VKB_OP_ALLOC_SHARED) ----
 * A host-visible allocation is a memfd mapped here and, through the fd sent to the host, there: the pages are the GPU's memory too (host.c).
 * The program writes and reads them directly; there is no shadow, no diffing, no copy. A non-coherent type still needs the host's
 * vkFlush / vkInvalidateMappedMemoryRanges (VKB_OP_MEM_SYNC). When the host cannot (or this guest has no memfd) the allocation is made the
 * old way, with a shadow. */
static uint32_t conn_caps(void) {
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    uint32_t c = conn_ensure() == 0 ? G.caps : 0;
    pthread_mutex_unlock(&G.mu);
    return c;
}
#if !defined(SYS_memfd_create) && defined(__aarch64__)
#define SYS_memfd_create 279
#elif !defined(SYS_memfd_create) && defined(__x86_64__)
#define SYS_memfd_create 319
#endif
static int make_memfd(size_t len) {
#ifdef SYS_memfd_create
    int fd = (int)syscall(SYS_memfd_create, "aemu-vk", 1u /* MFD_CLOEXEC */);
    if (fd < 0) return -1;
    if (ftruncate(fd, (off_t)len) < 0) { close(fd); return -1; }
    return fd;
#else
    (void)len; return -1;
#endif
}
/* 1: handled (*r is the result), 0: allocate the usual way */
static const char *g_why_copied;                                  /* why the last allocation was not shared (for the log) */
static uint32_t g_why_code; static uint64_t g_why_detail;         /* the host's own reason (host.c SH_*), when it gave one */
static const char *host_reason(uint32_t c) {
    switch (c) {
    case 1: return "AEMU_VK_NOSHARE is set on the host";
    case 2: return "VK_EXT_external_memory_host is not enabled on the phone's device (detail bit 1 clear: the driver does not list it)";
    case 3: return "the host has no vkGetPhysicalDeviceProperties2";
    case 4: return "the driver's minImportedHostPointerAlignment is unusable (detail = it)";
    case 5: return "the descriptor is smaller than the import size (detail = its size)";
    case 6: return "the host could not reserve address space (detail = errno)";
    case 7: return "the host could not map the guest's memfd (detail = errno)";
    case 8: return "vkGetMemoryHostPointerPropertiesEXT failed (detail = VkResult)";
    case 9: return "no host-visible type the driver imports pages as (detail = type << 32 | memoryTypeBits)";
    case 10: return "vkAllocateMemory with the host pointer failed (detail = type << 32 | VkResult)";
    case 11: return "vkMapMemory of the imported memory failed (detail = VkResult)";
    case 12: return "the host ran out of bookkeeping memory";
    case 13: return "the host did not find the physical device";
    case 14: return "the phone's driver does not offer VK_EXT_external_memory_host; dma-buf probe, detail low byte: 1 export allocation ok, 2 dma-buf fd ok, 4 mappable here, 8 same bytes as vkMapMemory; next byte: 1 loader 1.1, 2 host-pointer ext, 8 external_memory_fd listed, 16 dma_buf listed, 32 AHB listed, 64 export exts enabled; high 32 bits: first failure VkResult/errno";
    case 15: return "the host has no AHardwareBuffer API (libnativewindow) for the BLOB fallback";
    case 16: return "the device was made without VK_ANDROID_external_memory_android_hardware_buffer (detail = the host's device state bits)";
    case 17: return "AHardwareBuffer_allocate of the BLOB failed (detail = its result)";
    case 18: return "no usable dma-buf descriptor in the AHardwareBuffer's handle (detail = number of fds / errno)";
    case 19: return "the host could not map the AHardwareBuffer's dma-buf (detail = errno)";
    case 20: return "vkGetAndroidHardwareBufferPropertiesANDROID failed (detail = VkResult)";
    case 21: return "no host-visible type the driver imports the AHardwareBuffer as (detail = type << 32 | memoryTypeBits)";
    case 22: return "vkAllocateMemory importing the AHardwareBuffer failed (detail = type << 32 | VkResult)";
    case 23: return "the dma-buf mapping and vkMapMemory of the imported buffer disagree (wrong descriptor): refused";
    case 24: return "allocation too big for a BLOB AHardwareBuffer (detail = size)";
    default: return "no reason given";
    }
}
static int alloc_shared(VkDevice device, const VkMemoryAllocateInfo *ai, uint32_t flags, VkDeviceMemory *out, VkResult *r) {
    size_t len = ((size_t)ai->allocationSize + 4095) & ~(size_t)4095;
    int fd = make_memfd(len);
    if (fd < 0) { g_why_copied = "this guest cannot make a memfd (memfd_create refused, or ftruncate failed)"; return 0; }
    uint8_t *base = (uint8_t *)mmap(0, len, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (base == MAP_FAILED) { close(fd); g_why_copied = "mmap of the memfd failed"; return 0; }
    Wr *w = vkb_begin(VKB_OP_ALLOC_SHARED, 1);
    if (!w) { munmap(base, len); close(fd); return 0; }
    wr_u64(w, vkb_obj_id(device)); wr_u32(w, ai->memoryTypeIndex); wr_u64(w, ai->allocationSize);
    int can_fd = (G.caps & VKB_CAP_SHARED_FD) != 0;           /* (G.mu is held since vkb_begin) */
    wr_u32(w, can_fd ? 1u : 0u);
    Rd *rd = vkb_call_fd(fd);
    close(fd);
    if (!rd) { munmap(base, len); return 0; }
    uint32_t shared = rd_u32(rd), res = rd_u32(rd); uint64_t id = rd_u64(rd);
    int bad = rd->err;
    int hfd = G.rfd; G.rfd = -1;                                   /* the host's descriptor, when it made the memory (shared == 2) */
    vkb_done(rd);
    if (bad || (shared == 2 && (hfd < 0 || !id)) || shared > 2 || (shared == 2 && !can_fd)) { if (hfd >= 0) close(hfd); vkb_broken(); munmap(base, len); return 0; }
    if (shared != 2 && hfd >= 0) { close(hfd); hfd = -1; }
    if (shared == 2) {
        /* the host could not import our pages and made the memory itself (an AHardwareBuffer): map ITS pages instead of the memfd's */
        uint8_t *hb = (uint8_t *)mmap(0, len, PROT_READ | PROT_WRITE, MAP_SHARED, hfd, 0);
        close(hfd);
        munmap(base, len);
        base = hb == MAP_FAILED ? 0 : hb;                          /* (no mapping: the host's memory is used through the copy scheme, MEM_WRITE / MEM_READ, below) */
        static int said_h; if (said_h++ < 4) LOGV(base ? "host-visible memory type %u (%llu KB) is SHARED through the host's AHardwareBuffer" : "host-visible memory type %u (%llu KB): cannot map the host's AHardwareBuffer here, copied instead", ai->memoryTypeIndex, (unsigned long long)(ai->allocationSize >> 10));
    }
    if (!shared || !id) {
        munmap(base, len); g_why_copied = "the phone's driver would not import the pages (host said not shared)";
        g_why_code = res; g_why_detail = id;                      /* (an older host answers 0 / 0) */
        return 0;
    }
    memrec *m = (memrec *)calloc(1, sizeof(*m));
    if (!m) { if (base) munmap(base, len); *r = VK_ERROR_OUT_OF_HOST_MEMORY; (void)res; return 1; }   /* (the host holds a memory nobody can free: the device's end gets it back) */
    m->id = id; m->dev = vkb_obj_id(device); m->size = ai->allocationSize; m->flags = flags; m->base = base; m->base_len = base ? len : 0;
    pthread_mutex_lock(&G.mu);
    m->next = g_mem; g_mem = m;
    pthread_mutex_unlock(&G.mu);
    *out = (VkDeviceMemory)(uintptr_t)id;
    *r = VK_SUCCESS;
    return 1;
}
static VkResult alloc_memory_plain(VkDevice device, const VkMemoryAllocateInfo *ai, const VkAllocationCallbacks *a, VkDeviceMemory *out) {
    struct aemu_obj *d = (struct aemu_obj *)device;
    if (ai && out && d && d->pd && d->pd->mp && ai->allocationSize && ai->allocationSize <= (1ull << 31) && ai->memoryTypeIndex < d->pd->mp->memoryTypeCount) {
        uint32_t flags = d->pd->mp->memoryTypes[ai->memoryTypeIndex].propertyFlags;
        VkResult r;
        if (flags & HOST_VISIBLE) {
            g_why_copied = "the host does not offer shared memory"; g_why_code = 0; g_why_detail = 0;
            if ((conn_caps() & VKB_CAP_SHARED) && alloc_shared(device, ai, flags, out, &r)) {
                __atomic_fetch_add(&PF.shared_n, 1, __ATOMIC_RELAXED); __atomic_fetch_add(&PF.shared_bytes, (uint64_t)ai->allocationSize, __ATOMIC_RELAXED);
                return r;
            }
            __atomic_fetch_add(&PF.shadow_n, 1, __ATOMIC_RELAXED); __atomic_fetch_add(&PF.shadow_bytes, (uint64_t)ai->allocationSize, __ATOMIC_RELAXED);
            static int said; if (said++ < 8) { LOGV("host-visible memory type %u (flags 0x%x, %llu KB) is COPIED, not shared: %s (every submit compares it with what the host has)", ai->memoryTypeIndex, flags, (unsigned long long)(ai->allocationSize >> 10), g_why_copied ? g_why_copied : "unknown");
                if (g_why_code) LOGV("  the host's reason %u: %s; detail 0x%llx", g_why_code, host_reason(g_why_code), (unsigned long long)g_why_detail); }
        }
    }
    return gen_vkAllocateMemory(device, ai, a, out);
}
/* a flush / invalidate of shared memory that the GPU does not snoop: the host does the real one over the same pages */
static void mem_sync_host(const memrec *m, uint64_t off, uint64_t size, int invalidate) {
    if (m->flags & HOST_COHERENT) return;
    if (off >= m->size) return;
    if (size > m->size - off) size = m->size - off;
    Wr *w = vkb_begin(VKB_OP_MEM_SYNC, invalidate);
    if (!w) return;
    wr_u64(w, m->id); wr_u64(w, off); wr_u64(w, size); wr_u32(w, (uint32_t)invalidate);
    if (!invalidate) { vkb_queued(); return; }                    /* (a flush goes out with the next call, before the submit that needs it) */
    Rd *r = vkb_call();
    if (r) vkb_done(r);
}

/* memory: the program gets the shadow */
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkMapMemory(VkDevice d, VkDeviceMemory mem, VkDeviceSize off, VkDeviceSize size, VkMemoryMapFlags f, void **pp) {
    (void)d; (void)f;
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    memrec *m = mem_find((uint64_t)mem);
    VkResult r = VK_ERROR_MEMORY_MAP_FAILED;
    if (m && pp && (m->flags & HOST_VISIBLE) && !m->mapped && off < m->size) {
        if (size == VK_WHOLE_SIZE || size > m->size - off) size = m->size - off;
        if (m->base) { m->mapped = 1; m->map_off = off; m->map_size = size; *pp = m->base + off; r = VK_SUCCESS; }
        /* (a 32-bit guest cannot hold an allocation of 4 GB or more: refuse the map, rather than let (size_t)m->size wrap to a small buffer; folded away on 64-bit) */
        else if (!m->shadow && m->size <= (uint64_t)(size_t)-1) { m->shadow = (uint8_t *)calloc(1, (size_t)m->size); m->sent = (uint8_t *)calloc(1, (size_t)m->size); }
        if (!m->base && m->shadow && m->sent) {
            m->mapped = 1; m->map_off = off; m->map_size = size;
            if ((m->flags & HOST_CACHED) || size <= (4u << 20)) mem_pull(m, off, size);     /* what the GPU left there */
            *pp = m->shadow + off;
            r = VK_SUCCESS;
        }
    }
    pthread_mutex_unlock(&G.mu);
    return r;
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkUnmapMemory(VkDevice d, VkDeviceMemory mem) {
    (void)d;
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    memrec *m = mem_find((uint64_t)mem);
    if (m && m->mapped) {
        if (m->flags & HOST_COHERENT) mem_push(m, m->map_off, m->map_size);
        m->mapped = 0;
    }
    pthread_mutex_unlock(&G.mu);
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkFlushMappedMemoryRanges(VkDevice d, uint32_t n, const VkMappedMemoryRange *rg) {
    (void)d;
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    for (uint32_t i = 0; i < n; i++) {
        memrec *m = mem_find((uint64_t)rg[i].memory);
        if (m && m->base) mem_sync_host(m, rg[i].offset, rg[i].size == VK_WHOLE_SIZE ? m->size - rg[i].offset : rg[i].size, 0);
        else if (m) mem_push(m, rg[i].offset, rg[i].size == VK_WHOLE_SIZE ? m->size - rg[i].offset : rg[i].size);
    }
    pthread_mutex_unlock(&G.mu);
    return VK_SUCCESS;
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkInvalidateMappedMemoryRanges(VkDevice d, uint32_t n, const VkMappedMemoryRange *rg) {
    (void)d;
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    for (uint32_t i = 0; i < n; i++) {
        memrec *m = mem_find((uint64_t)rg[i].memory);
        if (m && m->base) mem_sync_host(m, rg[i].offset, rg[i].size == VK_WHOLE_SIZE ? m->size - rg[i].offset : rg[i].size, 1);
        else if (m) mem_pull(m, rg[i].offset, rg[i].size == VK_WHOLE_SIZE ? m->size - rg[i].offset : rg[i].size);
    }
    pthread_mutex_unlock(&G.mu);
    return VK_SUCCESS;
}

/* ---- VK_ANDROID_native_buffer: what Android's own Vulkan loader needs of a driver to show frames ----
 * The loader owns the window: it dequeues a gralloc buffer per swapchain image and creates the VkImage with that buffer's handle in
 * the pNext (VkNativeBufferANDROID); it never binds memory to such an image - the driver does. To show a frame it calls
 * vkQueueSignalReleaseImageANDROID. Here: the image is made on the host with memory of its own (and TRANSFER_SRC added), a frame is
 * the host's copy of the image sent back (VKB_OP_PRESENT) and written into the gralloc buffer, from where SurfaceFlinger takes it. */
#define STYPE_NATIVE_BUFFER ((VkStructureType)1000010000)
typedef struct { VkStructureType sType; const void *pNext; const void *handle; int stride; int format; int usage; } vk_native_buffer;   /* (the part every version has) */
typedef struct wsirec {
    struct wsirec *next;
    uint64_t image, dev;
    const void *handle;                 /* the loader's gralloc handle: it lives as long as the swapchain does */
    int stride;                         /* in pixels */
    uint32_t w, h, bpp;
    VkDeviceMemory mem;
} wsirec;
static wsirec *g_wsi;
static uint32_t wsi_bpp(VkFormat f) {
    switch (f) {
    case VK_FORMAT_R8G8B8A8_UNORM: case VK_FORMAT_R8G8B8A8_SRGB: case VK_FORMAT_B8G8R8A8_UNORM: case VK_FORMAT_B8G8R8A8_SRGB: return 4;
    default: return 0;
    }
}
static int wsi_get(uint64_t image, wsirec *out) {
    int ok = 0;
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    for (wsirec *r = g_wsi; r; r = r->next) if (r->image == image) { *out = *r; ok = 1; break; }
    pthread_mutex_unlock(&G.mu);
    return ok;
}
static void wsi_forget_device(uint64_t dev) {
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    for (wsirec **pp = &g_wsi; *pp;) { wsirec *r = *pp; if (r->dev == dev) { *pp = r->next; free(r); } else pp = &r->next; }
    pthread_mutex_unlock(&G.mu);
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkCreateImage(VkDevice device, const VkImageCreateInfo *ci, const VkAllocationCallbacks *a, VkImage *out) {
    if (ci && (ci->flags & VK_IMAGE_CREATE_DISJOINT_BIT)) return VK_ERROR_FEATURE_NOT_PRESENT;   /* (see the format features) */
    if (!ci || !out) return VK_ERROR_INITIALIZATION_FAILED;
    const vk_native_buffer *nb = 0;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)ci->pNext; p; p = p->pNext) if (p->sType == STYPE_NATIVE_BUFFER) { nb = (const vk_native_buffer *)p; break; }
    if (!nb) return ahb_is_image_request(ci) ? ahb_create_image(device, ci, a, out) : gen_vkCreateImage(device, ci, a, out);
    VkImageCreateInfo c = *ci;
    c.pNext = 0; c.usage |= VK_IMAGE_USAGE_TRANSFER_SRC_BIT;               /* (the host reads the image back to show it) */
    VkResult r = gen_vkCreateImage(device, &c, a, out);
    if (r != VK_SUCCESS) return r;
    struct aemu_obj *d = (struct aemu_obj *)device;
    VkMemoryRequirements rq; memset(&rq, 0, sizeof rq);
    gen_vkGetImageMemoryRequirements(device, *out, &rq);
    VkPhysicalDeviceMemoryProperties mp; memset(&mp, 0, sizeof mp);
    if (d && d->pd) gen_vkGetPhysicalDeviceMemoryProperties((VkPhysicalDevice)d->pd, &mp);
    int type = -1;
    for (uint32_t i = 0; i < mp.memoryTypeCount; i++) {
        if (!(rq.memoryTypeBits & (1u << i))) continue;
        if (type < 0) type = (int)i;
        if (mp.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) { type = (int)i; break; }
    }
    VkDeviceMemory mem = 0;
    VkMemoryAllocateInfo ai; memset(&ai, 0, sizeof ai);
    ai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO; ai.allocationSize = rq.size; ai.memoryTypeIndex = type < 0 ? 0 : (uint32_t)type;
    r = type < 0 ? VK_ERROR_OUT_OF_DEVICE_MEMORY : gen_vkAllocateMemory(device, &ai, 0, &mem);
    if (r == VK_SUCCESS) { r = gen_vkBindImageMemory(device, *out, mem, 0); if (r != VK_SUCCESS) gen_vkFreeMemory(device, mem, 0); }
    if (r != VK_SUCCESS) { gen_vkDestroyImage(device, *out, a); *out = 0; return r; }
    wsirec *rec = (wsirec *)calloc(1, sizeof(*rec));
    if (!rec) { gen_vkDestroyImage(device, *out, a); gen_vkFreeMemory(device, mem, 0); *out = 0; return VK_ERROR_OUT_OF_HOST_MEMORY; }
    rec->image = (uint64_t)*out; rec->dev = vkb_obj_id(device); rec->handle = nb->handle; rec->stride = nb->stride;
    rec->w = ci->extent.width; rec->h = ci->extent.height; rec->bpp = wsi_bpp(ci->format); rec->mem = mem;
    if (!rec->bpp) LOGV("a swapchain image of format %d: the bridge shows 8-bit RGBA / BGRA only", (int)ci->format);
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    rec->next = g_wsi; g_wsi = rec;
    pthread_mutex_unlock(&G.mu);
    return VK_SUCCESS;
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkDestroyImage(VkDevice device, VkImage image, const VkAllocationCallbacks *a) {
    VkDeviceMemory mem = 0; int own = 0;
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    for (wsirec **pp = &g_wsi; *pp; pp = &(*pp)->next) if ((*pp)->image == (uint64_t)image) { wsirec *r = *pp; *pp = r->next; mem = r->mem; own = 1; free(r); break; }
    pthread_mutex_unlock(&G.mu);
    ahb_forget_image((uint64_t)image);
    gen_vkDestroyImage(device, image, a);
    if (own) gen_vkFreeMemory(device, mem, 0);                              /* (the memory the driver gave a swapchain image) */
}

/* The frame into the gralloc buffer. The engine's gralloc (and Android's default one: fd, magic 0x3141592, size, offset, base) has the
 * buffer mapped in this process already: base. Any other: the gralloc module's lock (before 8.0, the same as the GL bridge does). */
#ifdef __ANDROID__
struct gr_module {
    uint32_t tag; uint16_t mver, hver; const char *id, *name, *author; void *methods, *dso;
#ifdef __LP64__
    uint64_t reserved[32 - 7];
#else
    uint32_t reserved[32 - 7];
#endif
    int (*registerBuffer)(const struct gr_module *, const void *);
    int (*unregisterBuffer)(const struct gr_module *, const void *);
    int (*lock)(const struct gr_module *, const void *, int usage, int l, int t, int w, int h, void **vaddr);
    int (*unlock)(const struct gr_module *, const void *);
};
static const struct gr_module *gr_module(void) {
    static const struct gr_module *m; static int looked;
    if (!looked) {
        looked = 1;
        void *hw = dlopen("libhardware.so", RTLD_NOW);
        int (*get)(const char *, const void **) = hw ? (int (*)(const char *, const void **))dlsym(hw, "hw_get_module") : 0;
        const void *g = 0;
        if (get && get("gralloc", &g) == 0 && g && ((const struct gr_module *)g)->lock) m = (const struct gr_module *)g;
    }
    return m;
}
#endif
/* The same lock for writing as ahb_wrote() below, for a swapchain frame: SurfaceFlinger's RenderEngine (the GL bridge) sends a gralloc buffer's pixels to the phone's GPU only
 * when the buffer's count of writes (meta_note.pad[0]) changed, so a frame put into the mapping behind the gralloc's back is never shown: the window stays at the buffer's first (black)
 * upload, which is what a native Vulkan program (a swapchain through the loader: the "Vulkan Android Test" sample) looked like. map: the start of a mapping of the
 * whole buffer (h->size bytes) made here, or NULL when the engine's gralloc has it mapped in this process already (h->base). */
static void wsi_wrote(const struct rgb_note_handle *h, uint8_t *map) {
    uint8_t *m = map ? map : (uint8_t *)(uintptr_t)h->base;
    if (!m || h->size < (int)(META_ROOM + 4096)) return;
    struct meta_note *n = (struct meta_note *)(m + (size_t)h->size - META_ROOM);
    if (n->magic == META_NOTE) note_ctr_inc(n);
    else { static int said; if (said++ < 3) LOGV("a swapchain buffer has no write counter (note magic 0x%x): SurfaceFlinger may not see the frame", n->magic); }
}
static void wsi_rows(uint8_t *dst, const wsirec *r, const uint8_t *px) {
    uint32_t row = r->w * r->bpp, pitch = (uint32_t)r->stride * r->bpp;
    for (uint32_t y = 0; y < r->h; y++) memcpy(dst + (size_t)y * pitch, px + (size_t)y * row, row);
}
static int wsi_store(const wsirec *r, const uint8_t *px) {
    static int said;
    if (r->stride < (int)r->w || !r->handle) return 0;
    uint64_t need = (uint64_t)r->stride * r->bpp * (r->h - 1) + (uint64_t)r->w * r->bpp;
    const struct rgb_note_handle *h = note_handle_of(r->handle);
    if (h) {
        if ((uint64_t)h->size < need + (uint64_t)h->offset) { if (said++ < 5) LOGV("a swapchain buffer of %d bytes cannot hold a %ux%u frame", h->size, r->w, r->h); return 0; }
        uint8_t *base = (uint8_t *)(uintptr_t)h->base, *map = 0;
        if (!base) {
            map = (uint8_t *)mmap(0, (size_t)h->size, PROT_READ | PROT_WRITE, MAP_SHARED, h->fd, 0);
            if (map == MAP_FAILED) { if (said++ < 5) LOGV("a swapchain buffer cannot be mapped"); return 0; }
            base = map + h->offset;
        }
        wsi_rows(base, r, px);
        wsi_wrote(h, map);                                                   /* (before the mapping goes away: the count is in it) */
        if (map) munmap(map, (size_t)h->size);
        return 1;
    }
#ifdef __ANDROID__
    const struct gr_module *g = gr_module();
    if (g) {
        void *va = 0;
        if (g->lock(g, r->handle, 0x30 /* SW_WRITE_OFTEN */, 0, 0, (int)r->w, (int)r->h, &va) == 0 && va) { wsi_rows((uint8_t *)va, r, px); g->unlock(g, r->handle); return 1; }
    }
#endif
    if (said++ < 5) LOGV("a frame is dropped: the gralloc of this guest is not one the bridge can write to");
    return 0;
}

/* 0x933: what the GL bridge asks of the window too (software read / write, texture, render target, composer) */
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkGetSwapchainGrallocUsageANDROID(VkDevice d, VkFormat f, VkImageUsageFlags u, int *usage) {
    (void)d; (void)f; (void)u;
    if (!usage) return VK_ERROR_INITIALIZATION_FAILED;
    *usage = 0x933;
    return VK_SUCCESS;
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkGetSwapchainGrallocUsage2ANDROID(VkDevice d, VkFormat f, VkImageUsageFlags u, uint32_t sw, uint64_t *consumer, uint64_t *producer) {
    (void)d; (void)f; (void)u; (void)sw;
    if (!consumer || !producer) return VK_ERROR_INITIALIZATION_FAILED;
    *consumer = 0x903; *producer = 0x230;
    return VK_SUCCESS;
}
/* the loader hands over the fence of the previous user of the buffer; the semaphore and fence it gives are to be signalled once the
 * image can be drawn: an empty submit does that (the host's queue runs in order) */
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkAcquireImageANDROID(VkDevice device, VkImage image, int fd, VkSemaphore sem, VkFence fence) {
    (void)image;
    if (fd >= 0) { struct pollfd p; p.fd = fd; p.events = POLLIN; p.revents = 0; poll(&p, 1, 1000); close(fd); }
    if (!sem && !fence) return VK_SUCCESS;
    struct aemu_obj *d = (struct aemu_obj *)device;
    VkQueue q = 0;
    if (!d) return VK_ERROR_DEVICE_LOST;
    gen_vkGetDeviceQueue(device, d->qfam, 0, &q);
    if (!q) return VK_ERROR_DEVICE_LOST;
    VkSubmitInfo si; memset(&si, 0, sizeof si);
    si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO; si.signalSemaphoreCount = sem ? 1 : 0; si.pSignalSemaphores = &sem;
    return gen_vkQueueSubmit(q, 1, &si, fence);
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkQueueSignalReleaseImageANDROID(VkQueue queue, uint32_t n, const VkSemaphore *sems, VkImage image, int *pfd) {
    if (pfd) *pfd = -1;                                                  /* (the frame is in the buffer when this returns) */
    wsirec rec;
    if (n > 64 || (n && !sems) || !wsi_get((uint64_t)image, &rec) || !rec.bpp) return VK_ERROR_INITIALIZATION_FAILED;
    uint64_t pf0 = pf_now();
    Wr *w = vkb_begin(VKB_OP_PRESENT, 1);
    if (!w) return VK_ERROR_DEVICE_LOST;
    wr_u64(w, vkb_obj_id(queue)); wr_u32(w, n);
    for (uint32_t i = 0; i < n; i++) wr_u64(w, (uint64_t)sems[i]);
    wr_u64(w, (uint64_t)image);
    Rd *r = vkb_call();
    if (!r) return VK_ERROR_DEVICE_LOST;
    pf_add(PF_PRESENT, pf0, (uint64_t)rec.w * rec.h * rec.bpp);
    VkResult res = (VkResult)rd_u32(r);
    if (res == VK_SUCCESS) {
        uint32_t pw = rd_u32(r), ph = rd_u32(r), pb = rd_u32(r);
        if (r->err || pw != rec.w || ph != rec.h || pb != rec.bpp || rd_left(r) < (size_t)pw * ph * pb) res = VK_ERROR_DEVICE_LOST;
        else wsi_store(&rec, r->p);
    }
    vkb_done(r);
    return res;
}

/* ---- sync_fd semaphores (VK_KHR_external_semaphore_fd) and AHardwareBuffer images (VK_ANDROID_external_memory_android_hardware_buffer) ----
 * What hwui's Vulkan (Skia) is built on, and why the driver has to offer them: hwui never presents through a swapchain. Every window buffer it draws into is an
 * AHardwareBuffer that Skia imports as a VkImage (vkGetAndroidHardwareBufferPropertiesANDROID, vkAllocateMemory with VkImportAndroidHardwareBufferInfoANDROID),
 * and a frame's end is a semaphore exported as a sync fd that goes to the window as the buffer's release fence. hwui aborts at startup ("Failed to initialize
 * Vulkan: Missing required external semaphore extension") when the driver has no VK_KHR_external_semaphore_fd.
 *
 * Sync fds: everything the guest runs is in order on the phone's queue and the host answers a wait only when the GPU is done, so a semaphore is exported by making
 * the host's queue wait for it and waiting for that (an empty submit with a fence): when the call returns the work behind it is over, which is what the fd -1 it
 * hands back says ("already signalled", the spec's word for it). An imported fd is waited for here, in the guest, and the semaphore is then signalled by an empty
 * submit.
 *
 * AHardwareBuffer images: the buffer is the guest gralloc's (CPU memory, see AHardwareBuffer images in STATUS.md), the image is the phone's (device memory of its
 * own, optimal tiling). They are kept equal at the two points where the guest can see a buffer change hands: a buffer the program samples (a hardware bitmap) is
 * copied into its image when the image's memory is bound (VKB_OP_IMAGE_WRITE); a buffer the GPU draws into (usage GPU_COLOR_OUTPUT: a window's) is copied back into
 * the gralloc buffer when the frame's semaphore is exported, if the commands of that frame released it to the foreign queue (the barrier Skia ends every
 * surface with, VK_QUEUE_FAMILY_FOREIGN_EXT, which is also how the layout the image is in is known: VKB_OP_IMAGE_READ needs it). The foreign / external queue family
 * indices mean nothing to the phone's driver here (all its work is on one queue family of one device), so every barrier has them replaced by IGNORED before it goes out. */
static int ahb_load(void) {
#ifdef __ANDROID__
    static int tried;
    if (!tried) {
        tried = 1;
        void *h = dlopen("libnativewindow.so", RTLD_NOW);
        if (h) { g_ahb_handle = (const void *(*)(const void *))dlsym(h, "AHardwareBuffer_getNativeHandle"); g_ahb_describe = (void (*)(const void *, ahb_desc_t *))dlsym(h, "AHardwareBuffer_describe"); }
    }
#endif
    return g_ahb_handle && g_ahb_describe;
}
/* desktop tests stand in for libnativewindow */
EXPORT void aemu_vk_test_ahb(const void *(*gh)(const void *), void (*ds)(const void *, ahb_desc_t *)) { g_ahb_handle = gh; g_ahb_describe = ds; }
typedef struct ahbrec {
    struct ahbrec *next;
    uint64_t image, dev;
    VkFormat format; uint32_t w, h, bpp;
    int fd; uint32_t stride, offset; size_t msize; uint8_t *map;        /* the buffer: our own descriptor of the gralloc buffer (it outlives the AHardwareBuffer's reference), mapped on first use */
    uint64_t seen;                                                      /* the gralloc buffer's count of writes (meta_note.pad[0]) when its pixels were last put into the image: a texture is filled again when the count moves */
    int producer, bound, dirty, colorusage, said;   /* producer: the GPU writes it (window buffer, or an image that went to a write layout); dirty: a submit with a command buffer that wrote it went through, not copied back yet */
    VkImageLayout layout;                                               /* the layout the image is in as far as the barriers RECORDED said (UNDEFINED: none yet) */
    VkImageLayout xlayout;                                              /* the layout the phone's image is really in: as far as the SUBMITTED command buffers' barriers (and our own fills) said, in submission order (UNDEFINED: none yet).
                                                                         * `layout` runs ahead of it whenever a frame is recorded before the one before it has been submitted / run: a fill or a copy-back that used `layout` named a
                                                                         * layout the image was not in (undefined behaviour on the phone's driver: stale or half-compressed pixels - a picture flickering between the old and the new frame) */
    uint64_t last; int has_last;                                        /* hash (every row) of the pixels this image and the gralloc buffer last agreed on: what the last fill sent, or the last copy-back wrote (see ahb_download_device) */
    uint32_t reflay;                                                    /* (tests) the layout the last fill left the image in */
    uint64_t seen_frame;                                                /* a texture: the GL bridge's frame number (meta_note.pad[1]) of the frame whose pixels were last in the buffer's memory when the image was filled (see ahb_host_fetch) */
    uint64_t nofetch_until; int fresh;                                  /* a texture: no GL-frame fetch before this time (pf_now ns; backoff after a slow / failed one); fresh: a fetch just put a new frame into the memory (the next fill sends it) */
    uint64_t sig, watch_until; int has_sig;                             /* a texture: hash of the pixels the last fill sent, and until when (pf_now ns) the buffer is checked against it at every submit (ahb_refresh) */
} ahbrec;
static ahbrec *g_ahb;
static ahbrec *ahb_find(uint64_t image) { for (ahbrec *r = g_ahb; r; r = r->next) if (r->image == image) return r; return 0; }
#ifdef AEMU_VK_ENV_SOCKET
/* (tests) the layouts the driver holds for a hardware buffer image: as recorded, as submitted, and the one the last fill left it in */
EXPORT int aemu_vk_test_ahb_layouts(uint64_t image, uint32_t *recorded, uint32_t *submitted, uint32_t *refill) {
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    ahbrec *r = ahb_find(image);
    if (r) { *recorded = (uint32_t)r->layout; *submitted = (uint32_t)r->xlayout; *refill = r->reflay; }
    pthread_mutex_unlock(&G.mu);
    return r != 0;
}
#endif
static void ahb_free(ahbrec *r) {
    if (r->map) munmap(r->map, r->msize);
    if (r->fd >= 0) close(r->fd);
    free(r);
}
static void ahb_forget_image(uint64_t image) {
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    for (ahbrec **pp = &g_ahb; *pp; pp = &(*pp)->next) if ((*pp)->image == image) { ahbrec *r = *pp; *pp = r->next; ahb_free(r); break; }
    pthread_mutex_unlock(&G.mu);
}
static void ahb_forget_device(uint64_t dev) {
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    for (ahbrec **pp = &g_ahb; *pp;) { ahbrec *r = *pp; if (r->dev == dev) { *pp = r->next; ahb_free(r); } else pp = &r->next; }
    pthread_mutex_unlock(&G.mu);
}
/* the buffer's first pixel, or NULL */
static uint8_t *ahb_base(ahbrec *r) {
    if (r->fd < 0) return 0;
    if (!r->map) {
        void *m = mmap(0, r->msize, PROT_READ | PROT_WRITE, MAP_SHARED, r->fd, 0);
        if (m == MAP_FAILED) return 0;
        r->map = (uint8_t *)m;
    }
    return r->map + r->offset;
}
/* The GL bridge (SurfaceFlinger's RenderEngine) sends a gralloc buffer's pixels to the phone's GPU only when the buffer's count of writes changes (meta_note.pad[0],
 * grallocwrap/gralloc_wrap.c counts every lock for writing): pixels put there behind the gralloc's back stayed unseen - SurfaceFlinger kept drawing the buffer's first
 * (black) upload, and nothing hwui drew over Vulkan ever showed. This is the lock for writing. */
static void ahb_wrote(ahbrec *r) {
    if (!r->map || r->msize < META_ROOM + 4096) return;
    struct meta_note *n = (struct meta_note *)(r->map + r->msize - META_ROOM);
    if (n->magic == META_NOTE) note_ctr_inc(n);
    else { static int said; if (said++ < 3) LOGV("a window buffer has no write counter (note magic 0x%x): SurfaceFlinger may not see the frame", n->magic); }
}
/* the buffer's count of writes (0 when the gralloc keeps none) */
static uint64_t ahb_count(ahbrec *r) {
    if (!r->map || r->msize < META_ROOM + 4096) return 0;
    const struct meta_note *n = (const struct meta_note *)(r->map + r->msize - META_ROOM);
    return n->magic == META_NOTE ? note_ctr_get(n) : 0;
}
/* ---- frames that live on the host ----
 * A program that draws through the GL bridge (every app of a guest whose hwui is not on Vulkan) leaves its frame in the HOST's buffer of the same number (glbridge
 * OP_SWAP_BUF): the guest's memory of that gralloc buffer is only brought up to date when somebody LOCKS it (grallocwrap `w_lock` asks the host, OP_BUF_READ, and the host
 * answers once per frame). SurfaceFlinger's GL bridge never needed that (it binds the host's own buffer as the texture). SurfaceFlinger over Vulkan reads the memory
 * directly, so whatever frame was last fetched by somebody else's lock was what it composed: the frame the program had drawn since was missing, and a screen of
 * animation alternated between the new picture and an old one (only when another lock happened to fetch). The frame number is meta_note.pad[1] (the program's swap
 * counts it up before it sends the frame). A texture whose number moved is fetched here, the same way the gralloc does it, before it is filled. G.mu held. */
#ifndef AEMU_GL_SOCKET
#define AEMU_GL_SOCKET "/dev/socket/aemu_gl"
#endif
#define AEMU_GL_OP_BUF_READ 0x4014u   /* (OP_BUF_READ of glbridge/common.h: u64 id, u64 frame, u32 w, u32 h -> u32 1 and w*h*4 bytes (RGBA, top row first) when the host's frame is newer than the memory, else u32 0) */
static uint64_t ahb_frame(ahbrec *r) {
    if (!r->map || r->msize < META_ROOM + 4096) return 0;
    const struct meta_note *n = (const struct meta_note *)(r->map + r->msize - META_ROOM);
    if (n->magic != META_NOTE) return 0;
    const aemu_u64a *c = (const aemu_u64a *)&n->pad[1];       /* (8 bytes after the write count, so 8-aligned like it) */
    return __atomic_load_n(c, __ATOMIC_SEQ_CST);
}
static int g_gl_fd = -1, g_gl_pid, g_gl_broken;
static pthread_mutex_t g_gl_mu = PTHREAD_MUTEX_INITIALIZER;      /* the one connection to the GL host (several threads of a process submit); NEVER taken with G.mu waiting on it */
#define AHB_GL_WAIT_MS 300                                          /* the host itself waits up to 250 ms for a frame that is on its way, and 200 ms for the GPU: this is the most a submit is held up by one fetch */
static int ahb_gl_wait(int fd, int ms) {
    struct pollfd p; p.fd = fd; p.events = POLLIN; p.revents = 0;
    return poll(&p, 1, ms) > 0 && (p.revents & POLLIN);
}
/* Asks the GL host for the buffer `id`'s newest frame (OP_BUF_READ) and puts its w x h RGBA pixels, tight, into `tight` (w*h*4 bytes). Touches no driver state and takes no G.mu,
 * so it can run while other threads of the process go on using the driver. Returns 1 when pixels were written, 0 when there was nothing to write (the memory already has the frame,
 * or the host has nothing newer), -1 when the host could not be asked or the answer broke off. */
static int ahb_gl_fetch(uint64_t id, uint64_t frame, uint32_t w, uint32_t h, uint8_t *tight) {
    int ret;
    pthread_mutex_lock(&g_gl_mu);
    if (g_gl_fd >= 0 && g_gl_pid != getpid()) g_gl_fd = -1;      /* (a forked child: the connection is the parent's) */
    if (g_gl_fd < 0) {
        if (g_gl_broken && g_gl_pid == getpid()) { pthread_mutex_unlock(&g_gl_mu); return 0; }
        struct sockaddr_un a = { .sun_family = AF_UNIX };
        strncpy(a.sun_path, AEMU_GL_SOCKET, sizeof(a.sun_path) - 1);
        int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        g_gl_pid = getpid();
        if (fd >= 0 && connect(fd, (struct sockaddr *)&a, sizeof(a)) < 0) { close(fd); fd = -1; }
        if (fd < 0) { g_gl_broken = 1; static int said; if (said++ < 2) LOGV("no GL host at %s: frames of GL programs cannot be fetched for Vulkan textures", AEMU_GL_SOCKET); pthread_mutex_unlock(&g_gl_mu); return -1; }
        g_gl_fd = fd; g_gl_broken = 0;
    }
    struct { uint32_t op, len; uint64_t id, frame; uint32_t w, h; } __attribute__((packed)) q = { AEMU_GL_OP_BUF_READ, 24, id, frame, w, h };
    uint32_t ok = 0;
    if (write_full(g_gl_fd, &q, sizeof q) < 0 || !ahb_gl_wait(g_gl_fd, AHB_GL_WAIT_MS) || read_full(g_gl_fd, &ok, 4) < 0) { close(g_gl_fd); g_gl_fd = -1; ret = -1; }   /* (a late answer would be read as the next one's: the connection goes) */
    else if (!ok) ret = 0;
    else if (read_full(g_gl_fd, tight, (size_t)w * h * 4) < 0) { close(g_gl_fd); g_gl_fd = -1; ret = -1; }                                                         /* (a half frame: not marked seen, asked again later) */
    else ret = 1;
    pthread_mutex_unlock(&g_gl_mu);
    return ret;
}
/* tight rows into the buffer's memory */
static void ahb_put_rows(ahbrec *r, const uint8_t *tight) {
    uint8_t *base = ahb_base(r);
    if (!base) return;
    size_t row = (size_t)r->w * 4, pitch = (size_t)r->stride * 4;
    for (uint32_t y = 0; y < r->h; y++) memcpy(base + y * pitch, tight + y * row, row);
}
/* The same, for a caller that holds G.mu anyway (a texture's first fill at the bind): brings the buffer's memory up to the host's newest frame. Same results as ahb_gl_fetch. */
static int ahb_host_fetch(ahbrec *r, uint64_t frame) {
    const struct meta_note *n;
    if (!frame || r->bpp != 4 || !ahb_base(r)) return 0;
    n = (const struct meta_note *)(r->map + r->msize - META_ROOM);
    uint8_t *tight = (uint8_t *)malloc((size_t)r->w * r->h * 4);
    if (!tight) return -1;
    uint64_t t0 = pf_now();
    int got = ahb_gl_fetch(n->id, frame, r->w, r->h, tight);
    pf_add(PF_FETCH, t0, got > 0 ? (uint64_t)r->w * r->h * 4 : 0);
    if (got > 0) ahb_put_rows(r, tight);
    free(tight);
    return got;
}
static int ahb_rows(ahbrec *r, uint8_t *tight, int to_buffer) {
    uint8_t *base = ahb_base(r);
    if (!base) return 0;
    size_t row = (size_t)r->w * r->bpp, pitch = (size_t)r->stride * r->bpp;
    for (uint32_t y = 0; y < r->h; y++) {
        if (to_buffer) memcpy(base + y * pitch, tight + y * row, row);
        else memcpy(tight + y * row, base + y * pitch, row);
    }
    return 1;
}
/* A texture's pixels, boiled down to 64 bits, to tell whether a buffer still holds what its image was filled with. `p` points at the first row, `row` is the bytes of one row
 * that count (width x bytes per pixel), `pitch` the distance between rows (the stride of the live buffer; `row` for the tight copy a fill sends). Big buffers are read every
 * n-th row only (about 4 MB a check) - the same rows for both, so a live buffer and its tight copy hash alike. Four independent multiply chains (no
 * dependency between the words), 32 bytes a step; the bytes are read with memcpy (the buffer is being written by other processes while we look: a torn read only gives
 * a hash that differs, i.e. one more fill). */
#define AHB_HASH_MAX (4u << 20)
static uint64_t ahb_hash_cap(const uint8_t *p, size_t row, size_t pitch, uint32_t h, size_t cap) {
    size_t step = 1, total = row * h;
    if (total > cap) step = (total + cap - 1) / cap;
    const uint64_t K = 0x100000001b3ull;
    uint64_t a = 0xcbf29ce484222325ull, b = 0x9e3779b97f4a7c15ull, c = 0xc2b2ae3d27d4eb4full, d = 0x165667b19e3779f9ull;
    for (size_t y = 0; y < h; y += step) {
        const uint8_t *q = p + y * pitch;
        size_t i = 0;
        for (; i + 32 <= row; i += 32) {
            uint64_t v[4]; memcpy(v, q + i, 32);
            a = (a ^ v[0]) * K; b = (b ^ v[1]) * K; c = (c ^ v[2]) * K; d = (d ^ v[3]) * K;
        }
        for (; i < row; i++) a = (a ^ q[i]) * K;
        a ^= (uint64_t)y << 17; b += a >> 29;   /* (the row's number: the same rows in another order are another picture) */
    }
    return a ^ (b * 0x9e3779b97f4a7c15ull) ^ (c * 31) ^ (d * 131);
}
static uint64_t ahb_hash(const uint8_t *p, size_t row, size_t pitch, uint32_t h) { return ahb_hash_cap(p, row, pitch, h, AHB_HASH_MAX); }
/* every row (the guard against writing back what the image only holds because we filled it): a few rows a picture differs in must not be missed */
static uint64_t ahb_hash_full(const uint8_t *p, size_t row, size_t pitch, uint32_t h) { return ahb_hash_cap(p, row, pitch, h, (size_t)-1); }
#define AHB_WATCH_NS 1000000000ull   /* how long after a fill a texture's buffer is compared with the fill at every submit */
/* Trace (diagnosis of a picture flickering between an old and a new frame): the state of every hardware-buffer image at each refresh / copy-back, at most 80 lines a second
 * (tag aemu-vk, prefix "ahbtrace"). Costs a clock read per call. */
static int ahb_trace_ok(void) {
    static uint64_t win; static int n; uint64_t t = pf_now();
    if (t - win > 1000000000ull) { win = t; n = 0; }
    return n++ < 80;
}
/* Content trace (diagnosis, 2026-12-07): one line per fill / copy-back of a hardware-buffer image with a hash of the pixels, up to 400 a second ("hashtrace"). The same picture has the same
 * hash in every program: a writer's copy-back and SurfaceFlinger's fill of the same buffer match, and SurfaceFlinger's own copy-back is the frame that goes to the screen. A picture
 * that comes back after a minute shows up as a hash that was already seen. t is in ms (monotonic, mod 100000). */
static void ahb_hash_trace(const char *stage, const ahbrec *r, uint64_t hash) {
    static uint64_t win; static int n; uint64_t t = pf_now();
    if (t - win > 1000000000ull) { win = t; n = 0; }
    if (n++ >= 400) return;
    LOGV("hashtrace %s t=%llu img %llx %ux%u count %llu hash %016llx", stage, (unsigned long long)((t / 1000000ull) % 100000ull), (unsigned long long)r->image, r->w, r->h, (unsigned long long)ahb_count((ahbrec *)r), (unsigned long long)hash);
}
/* the layout the phone's image is in now (as far as the submitted work says); the recorded one only when nothing was submitted yet */
static VkImageLayout ahb_io_layout(const ahbrec *r) { return r->xlayout != VK_IMAGE_LAYOUT_UNDEFINED ? r->xlayout : r->layout; }
/* the layouts the host's IMAGE_READ / IMAGE_WRITE take (host.c io_layout_ok) */
static int ahb_io_ok(VkImageLayout l) {
    return l == VK_IMAGE_LAYOUT_GENERAL || l == VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL || l == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL ||
           l == VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL || l == VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL || (uint32_t)l == 1000001002u /* PRESENT_SRC_KHR */;
}
static VkQueue dev_queue(VkDevice device) {
    struct aemu_obj *d = (struct aemu_obj *)device;
    VkQueue q = 0;
    if (d) gen_vkGetDeviceQueue(device, d->qfam, 0, &q);
    return q;
}
/* the buffer's content into the image (G.mu held) */
static void ahb_upload_ex(ahbrec *r, int refresh) {
    struct aemu_obj *dev = obj_find(r->dev);
    if (!dev || !r->bound) return;
    VkQueue q = dev_queue((VkDevice)dev);
    size_t size = (size_t)r->w * r->h * r->bpp;
    if (!q) return;
    if (!ahb_base(r)) return;                                             /* (maps the buffer: the count lives in its last bytes) */
    {   /* a frame the program drew through the GL bridge is on the host until somebody asks for it (see ahb_host_fetch): ask before the pixels are read */
        uint64_t fr = ahb_frame(r);
        if (!refresh && fr && fr != r->seen_frame) {                  /* (a refill is preceded by ahb_refresh's own fetch, made without G.mu) */
            int got = ahb_host_fetch(r, fr);
            if (got > 0) { static int said; if (said++ < 8) LOGV("texture hardware buffer %ux%u: frame %llu fetched from the GL host", r->w, r->h, (unsigned long long)fr); }
            if (got >= 0) r->seen_frame = fr;                             /* (a fetch that failed is tried again at the next submit) */
        }
    }
    r->seen = ahb_count(r);                                               /* (read before the pixels: a write that lands while they are copied moves the count again, and the next submit fills the image again) */
    /* The layout the fill leaves the image in. At the bind it is SHADER_READ_ONLY (what the image is taken to be in from then on). A fill of a texture that somebody else wrote
     * afterwards (refresh) must leave it where the program's next barrier expects it - the layout of the submitted work (ahb_io_layout) - and not in SHADER_READ_ONLY whatever
     * the program did with it: that named a wrong old layout to the phone's driver whenever the texture was in another layout (GENERAL, a transfer layout ...). */
    VkImageLayout fin = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    if (refresh) {
        VkImageLayout want = ahb_io_layout(r);
        if (ahb_io_ok(want)) fin = want;
        else { static int said; if (said++ < 4) LOGV("texture hardware buffer %ux%u is in layout %d, which a fill cannot restore: left in SHADER_READ_ONLY", r->w, r->h, (int)want); r->xlayout = fin; }
    }
    uint64_t pf0 = pf_now();
    Wr *w = vkb_begin(VKB_OP_IMAGE_WRITE, 1);
    if (!w) return;
    wr_u64(w, vkb_obj_id(q)); wr_u64(w, r->image); wr_u32(w, 0); wr_u32(w, (uint32_t)fin);
    wr_u32(w, r->w); wr_u32(w, r->h); wr_u32(w, r->bpp);
    /* the rows go straight into the message (no tight copy first); the block is padded to 4 like wr_bytes does */
    size_t pad = (4 - (size & 3)) & 3;
    wr_reserve(w, size + pad);
    if (!w->err) {
        ahb_rows(r, w->p + w->len, 0);
        r->sig = ahb_hash(w->p + w->len, (size_t)r->w * r->bpp, (size_t)r->w * r->bpp, r->h);   /* (of the copy that is sent: it cannot move under us) */
        r->has_sig = 1; r->watch_until = pf_now() + AHB_WATCH_NS;
        r->last = ahb_hash_full(w->p + w->len, (size_t)r->w * r->bpp, (size_t)r->w * r->bpp, r->h); r->has_last = 1;
        ahb_hash_trace(refresh ? "refill" : "bind", r, r->sig);
        if (pad) memset(w->p + w->len + size, 0, pad);
        w->len += size + pad;
    }
    Rd *rd = vkb_call();
    pf_add(PF_UP, pf0, size);
    if (rd) { VkResult res = (VkResult)rd_u32(rd); if (res == VK_SUCCESS) { r->reflay = (uint32_t)fin; if (!refresh) r->layout = r->xlayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL; } else LOGV("a hardware buffer image could not be filled: %d", (int)res); vkb_done(rd); }
}
static void ahb_upload(ahbrec *r) { ahb_upload_ex(r, 0); }
/* A texture is a buffer somebody else writes: SurfaceFlinger's screenshot of a window (the launcher draws it zoomed during an app's open / close animation, as a Flutter
 * texture), a hardware bitmap another image of the same buffer has just drawn, a CPU lock. Its image used to be filled once, when its memory was bound, so whatever the buffer
 * got afterwards never reached the GPU and the animation showed the old (empty or previous) picture. The gralloc counts every write (meta_note.pad[0]; the copy-backs below
 * count too): before a submit, a texture whose count moved since its image was filled is filled again. Producers (a window's buffers, images the GPU wrote) are the GPU's
 * and are never filled from the buffer after the bind. G.mu is taken here. */
#define AHB_FETCH_MAX 6                  /* GL frames fetched per submit (the rest wait for the next one) */
#define AHB_FETCH_SLOW_NS 12000000ull    /* a fetch slower than this keeps its texture from being fetched again for as long as it took (at most half the time goes into fetching) */
#define AHB_FETCH_FAIL_NS 200000000ull   /* ... and one that failed, for this long */
typedef struct { uint64_t image, id, frame; uint32_t w, h; uint8_t *px; int got; uint64_t end, took; } ahbfetch;
static void ahb_refresh(void) {
    ahbfetch fx[AHB_FETCH_MAX]; int nf = 0;
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    /* 1. which textures have a newer frame on the GL host (the program drew through the GL bridge and swapped: the frame is on the host until somebody asks for it, see
     * ahb_gl_fetch). The question is asked WITHOUT G.mu: a round trip to the host (a readback of the frame on the phone's GPU, 2 MB at 540x960) used to be made right here
     * with the lock held, once per texture per submit - SurfaceFlinger composes every layer of every frame this way, so its submits stopped for tens of ms a frame (black
     * screen, "Pixel Launcher isn't responding") and every other thread of the process waited on the lock too. */
    uint64_t now = pf_now();
    for (ahbrec *r = g_ahb; r && nf < AHB_FETCH_MAX; r = r->next) {
        if (!r->bound || r->producer || r->fd < 0 || !r->map || r->bpp != 4) continue;
        uint64_t fr = ahb_frame(r);
        if (!fr || fr == r->seen_frame || now < r->nofetch_until) continue;
        const struct meta_note *n = (const struct meta_note *)(r->map + r->msize - META_ROOM);
        if ((int)r->w <= 0 || (int)r->h <= 0 || (size_t)r->w * r->h > ((size_t)64 << 20) / 4) continue;
        ahbfetch *f = &fx[nf];
        f->image = r->image; f->id = n->id; f->frame = fr; f->w = r->w; f->h = r->h; f->px = (uint8_t *)malloc((size_t)r->w * r->h * 4); f->got = 0; f->end = f->took = 0;
        if (f->px) nf++;
    }
    if (nf) {
        pthread_mutex_unlock(&G.mu);
        for (int i = 0; i < nf; i++) {
            uint64_t t0 = pf_now();
            fx[i].got = ahb_gl_fetch(fx[i].id, fx[i].frame, fx[i].w, fx[i].h, fx[i].px);
            fx[i].end = pf_now(); fx[i].took = fx[i].end - t0;
            pf_add(PF_FETCH, t0, fx[i].got > 0 ? (uint64_t)fx[i].w * fx[i].h * 4 : 0);
        }
        pthread_mutex_lock(&G.mu);
        for (int i = 0; i < nf; i++) {
            ahbrec *r = ahb_find(fx[i].image);                                /* (it may have been destroyed meanwhile) */
            if (r && r->bound && r->map) {
                if (fx[i].got >= 0) {
                    if (fx[i].got > 0) { ahb_put_rows(r, fx[i].px); r->fresh = 1; static int said; if (said++ < 8) LOGV("texture hardware buffer %ux%u: frame %llu fetched from the GL host (%llu us)", r->w, r->h, (unsigned long long)fx[i].frame, (unsigned long long)(fx[i].took / 1000)); }
                    r->seen_frame = fx[i].frame;
                } else r->nofetch_until = fx[i].end + AHB_FETCH_FAIL_NS;      /* (not marked seen: asked again once the backoff is over) */
                if (fx[i].took > AHB_FETCH_SLOW_NS) {
                    uint64_t until = fx[i].end + fx[i].took; if (until > r->nofetch_until) r->nofetch_until = until;
                    static int slow; if (slow++ < 12) LOGV("GL frame fetch for a %ux%u texture took %llu ms: this texture is not fetched again for as long", r->w, r->h, (unsigned long long)(fx[i].took / 1000000));
                }
            }
            free(fx[i].px);
        }
    }
    /* 2. fills */
    for (ahbrec *r = g_ahb; r; r = r->next) {
        if (!r->bound || r->producer || r->fd < 0 || !r->map) {
            if (r->fd >= 0 && !r->bound && ahb_trace_ok()) LOGV("ahbtrace refresh img %llx %ux%u: not bound", (unsigned long long)r->image, r->w, r->h);
            continue;
        }
        uint64_t c = ahb_count(r);
        int hostnew = r->fresh; r->fresh = 0;                                 /* (a frame from the GL host was put into the memory just now) */
        int fill = (c && c != r->seen) || hostnew, behind = 0;
        /* The count moves when a writer LOCKS the buffer for writing (gralloc), before it has drawn a pixel. A fill triggered by that (a submit for any other reason comes
         * in the middle of the writer's frame) took the pixels the buffer had BEFORE the frame, recorded the new count as seen, and the finished frame (unlock, queue) moves
         * nothing any more: the compositor then sampled a picture from several frames ago whenever a submit happened to land inside a writer's draw, and the screen flickered
         * between old and new frames. So, for a while after every fill, the buffer is also compared with what the fill sent (a hash of its rows) and filled again when it
         * differs. Costs about 50 us per MB read (at most ~4 MB) per texture per submit, only for textures filled in the last second. */
        if (!fill && r->has_sig && pf_now() < r->watch_until) {
            uint8_t *base = ahb_base(r);
            if (base && ahb_hash(base, (size_t)r->w * r->bpp, (size_t)r->stride * r->bpp, r->h) != r->sig) fill = behind = 1;
        }
        if (ahb_trace_ok()) LOGV("ahbtrace refresh img %llx %ux%u: count %llu seen %llu -> %s", (unsigned long long)r->image, r->w, r->h, (unsigned long long)c, (unsigned long long)r->seen, !fill ? "no refill" : behind ? "REFILL (pixels moved behind the count)" : hostnew ? "REFILL (new GL frame)" : "REFILL");
        if (!fill) continue;
        uint64_t was = r->seen;
        ahb_upload_ex(r, 1);
        static int n; if (n++ < 12) {
            if (behind) LOGV("texture hardware buffer %ux%u: pixels changed after the fill although the write count did not (the writer finished after the fill): filled again", r->w, r->h);
            else LOGV("texture hardware buffer %ux%u changed (writes %llu -> %llu): filled again", r->w, r->h, (unsigned long long)was, (unsigned long long)c);
        }
    }
    pthread_mutex_unlock(&G.mu);
}
/* what the GPU drew into the images of a device goes into their buffers (before a fence for a window buffer is handed over) */
/* Which command buffers recorded something that writes an AHardwareBuffer image (a barrier into a write layout, or any barrier on a window buffer). A submit that carries
 * the command buffer marks the image dirty. (It used to be "every barrier recorded so far, at any submit": the render thread's frame submit then took the flag of an image
 * the hardware bitmap uploader had only begun to record, the copy-back ran before the upload's own submit, and the flag was gone for it: the bitmap stayed empty.) G.mu held. */
typedef struct { VkCommandBuffer cb; uint64_t image; } cbwrite;
static cbwrite *g_cbw; static size_t g_cbw_n, g_cbw_cap;
static void cbw_add(VkCommandBuffer cb, uint64_t image) {
    for (size_t i = g_cbw_n; i > 0 && i + 8 > g_cbw_n; i--) if (g_cbw[i - 1].cb == cb && g_cbw[i - 1].image == image) return;
    if (g_cbw_n == g_cbw_cap) {
        if (g_cbw_cap >= 8192) { memmove(g_cbw, g_cbw + 4096, (g_cbw_n - 4096) * sizeof *g_cbw); g_cbw_n -= 4096; }   /* (command buffers recorded and never submitted: the oldest go) */
        else { size_t nc = g_cbw_cap ? g_cbw_cap * 2 : 256; cbwrite *p = (cbwrite *)realloc(g_cbw, nc * sizeof *p); if (!p) return; g_cbw = p; g_cbw_cap = nc; }
    }
    g_cbw[g_cbw_n].cb = cb; g_cbw[g_cbw_n].image = image; g_cbw_n++;
}
/* The layout transitions a command buffer's barriers make to a hardware buffer's image, in recording order: applied to `xlayout` (not before) when a submit carries the command buffer.
 * (A command buffer is taken to be submitted once, like cbw above; one never submitted is dropped when the list is full.) */
typedef struct { VkCommandBuffer cb; uint64_t image; VkImageLayout layout; } cbtrans;
static cbtrans *g_cbt; static size_t g_cbt_n, g_cbt_cap;
static void cbt_add(VkCommandBuffer cb, uint64_t image, VkImageLayout layout) {
    if (g_cbt_n == g_cbt_cap) {
        if (g_cbt_cap >= 8192) { memmove(g_cbt, g_cbt + 4096, (g_cbt_n - 4096) * sizeof *g_cbt); g_cbt_n -= 4096; }
        else { size_t nc = g_cbt_cap ? g_cbt_cap * 2 : 256; cbtrans *p = (cbtrans *)realloc(g_cbt, nc * sizeof *p); if (!p) return; g_cbt = p; g_cbt_cap = nc; }
    }
    g_cbt[g_cbt_n].cb = cb; g_cbt[g_cbt_n].image = image; g_cbt[g_cbt_n].layout = layout; g_cbt_n++;
}
static void cbt_apply(VkCommandBuffer cb) {   /* G.mu held: this command buffer's transitions, in order, then they are gone */
    size_t keep = 0;
    for (size_t k = 0; k < g_cbt_n; k++) {
        if (g_cbt[k].cb == cb) { ahbrec *r = ahb_find(g_cbt[k].image); if (r) r->xlayout = g_cbt[k].layout; }
        else g_cbt[keep++] = g_cbt[k];
    }
    g_cbt_n = keep;
}
static void ahb_submitted(uint32_t n, const VkSubmitInfo *s) {
    if (!s || !n) return;
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    for (uint32_t i = 0; i < n && (g_cbw_n || g_cbt_n); i++)
        for (uint32_t j = 0; j < s[i].commandBufferCount && s[i].pCommandBuffers; j++) {
            VkCommandBuffer cb = s[i].pCommandBuffers[j];
            if (g_cbt_n) cbt_apply(cb);
            for (size_t k = 0; k < g_cbw_n;) {
                if (g_cbw[k].cb != cb) { k++; continue; }
                ahbrec *r = ahb_find(g_cbw[k].image);
                if (r) { r->dirty = 1; if (ahb_trace_ok()) LOGV("ahbtrace submit marks img %llx %ux%u dirty", (unsigned long long)r->image, r->w, r->h); }
                g_cbw[k] = g_cbw[--g_cbw_n];
            }
        }
    pthread_mutex_unlock(&G.mu);
}
static void ahb_download_device(VkDevice device);
/* a fence / idle wait returned: whatever was submitted is done. A frame's buffer goes to the window with the semaphore export, but a buffer drawn with a CPU wait only
 * (hwui's hardware bitmap uploader: draw, flush, wait) has no export: its pixels must be in the gralloc buffer when the wait returns, the bitmap's other images read them there */
static void ahb_sync(void) {
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    for (ahbrec *r = g_ahb; r; r = r->next) {
        if (!r->producer || !r->dirty) continue;
        struct aemu_obj *d = obj_find(r->dev);
        if (d) ahb_download_device((VkDevice)d);
    }
    pthread_mutex_unlock(&G.mu);
}
static void ahb_download_device(VkDevice device) {
    uint64_t id = vkb_obj_id(device);
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    for (ahbrec *r = g_ahb; r; r = r->next) {
        if (r->dev != id || !r->producer || !r->dirty) continue;
        r->dirty = 0;
        VkImageLayout lay = ahb_io_layout(r);   /* (the layout the image is in on the phone, not the one the frames recorded since have moved `layout` to) */
        if (!r->bound || lay == VK_IMAGE_LAYOUT_UNDEFINED || !ahb_io_ok(lay)) { if (r->said++ < 3) LOGV("a window buffer was drawn but is %s: not copied back", r->bound ? "in an unknown layout" : "not bound"); continue; }
        if (ahb_trace_ok()) LOGV("ahbtrace copy-back img %llx %ux%u: layout %d (recorded %d) count before %llu", (unsigned long long)r->image, r->w, r->h, (int)lay, (int)r->layout, (unsigned long long)ahb_count(r));
        if (lay != r->layout) { static int diff; if (diff++ < 6) LOGV("window buffer %ux%u copied back in layout %d (the layout recorded so far is %d)", r->w, r->h, (int)lay, (int)r->layout); }
        VkQueue q = dev_queue(device);
        uint64_t pf0 = pf_now();
        Wr *w = q ? vkb_begin(VKB_OP_IMAGE_READ, 1) : 0;
        if (!w) continue;
        wr_u64(w, vkb_obj_id(q)); wr_u64(w, r->image); wr_u32(w, (uint32_t)lay);
        Rd *rd = vkb_call();
        if (!rd) continue;
        pf_add(PF_DOWN, pf0, (uint64_t)r->w * r->h * r->bpp);
        VkResult res = (VkResult)rd_u32(rd);
        if (res == VK_SUCCESS) {
            uint32_t pw = rd_u32(rd), ph = rd_u32(rd), pb = rd_u32(rd);
            if (rd->err || pw != r->w || ph != r->h || pb != r->bpp || rd_left(rd) < (size_t)pw * ph * pb) LOGV("a window buffer came back in a shape that is not its own");
            else {
                /* The image holds exactly what we last put into the buffer (or last wrote back): nothing the GPU drew since. Writing it back would put OLD pixels over whatever another program has
                 * written into the buffer meanwhile - SurfaceFlinger imports an application's window buffer to sample it (Graphite makes that image renderable, so it counts as a window
                 * buffer here), every submit of it moved the buffer's image through a barrier, and its stale copy overwrote the application's new frame: one picture in five old (hashtrace
                 * of 2026-12-07: a slot whose copy-back hash never differed from its fill hash, the picture of a frame a minute old). */
                uint64_t hh = ahb_hash_full((const uint8_t *)rd->p, (size_t)pw * pb, (size_t)pw * pb, ph);
                if (r->has_last && hh == r->last) { ahb_hash_trace("copyskip", r, hh); vkb_done(rd); continue; }
                if (!ahb_rows(r, (uint8_t *)rd->p, 1)) { LOGV("a window buffer cannot be written"); vkb_done(rd); continue; }
                r->last = hh; r->has_last = 1;
                ahb_hash_trace("copyback", r, hh); ahb_wrote(r); static int n; if (n++ < 6) { size_t nz = 0; const uint8_t *q = (const uint8_t *)rd->p; for (size_t i = 0; i < (size_t)pw * ph * pb && i < 4096 * 64; i += 61) nz += q[i] != 0; LOGV("window buffer %ux%u copied back (layout %d, %zu sampled bytes non-zero)", pw, ph, (int)lay, nz); } }
        } else LOGV("a window buffer could not be read back: %d", (int)res);
        vkb_done(rd);
    }
    pthread_mutex_unlock(&G.mu);
}
static int ahb_is_image_request(const VkImageCreateInfo *ci) {
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)ci->pNext; p; p = p->pNext)
        if (p->sType == VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO && (((const VkExternalMemoryImageCreateInfo *)p)->handleTypes & H_AHB)) return 1;
    return 0;
}
/* the image is made on the phone like any other (with transfer usage added, for the copies); the buffer comes with the memory it is imported as */
static VkResult ahb_create_image(VkDevice device, const VkImageCreateInfo *ci, const VkAllocationCallbacks *a, VkImage *out) {
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)ci->pNext; p; p = p->pNext)
        if ((int)p->sType == 1000129005 /* VkExternalFormatANDROID */ && ((const uint64_t *)((const char *)p + 16))[0]) return VK_ERROR_FORMAT_NOT_SUPPORTED;
    uint32_t bpp = ahb_bpp(ci->format);
    if (!bpp || ci->imageType != VK_IMAGE_TYPE_2D || ci->arrayLayers != 1 || ci->mipLevels != 1 || ci->samples != VK_SAMPLE_COUNT_1_BIT) return VK_ERROR_FORMAT_NOT_SUPPORTED;
    VkImageCreateInfo c = *ci;
    c.pNext = 0; c.usage |= VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    VkResult r = gen_vkCreateImage(device, &c, a, out);
    if (r != VK_SUCCESS) return r;
    ahbrec *rec = (ahbrec *)calloc(1, sizeof *rec);
    if (!rec) { gen_vkDestroyImage(device, *out, a); *out = 0; return VK_ERROR_OUT_OF_HOST_MEMORY; }
    rec->image = (uint64_t)*out; rec->dev = vkb_obj_id(device); rec->format = ci->format; rec->w = ci->extent.width; rec->h = ci->extent.height; rec->bpp = bpp; rec->fd = -1;
    rec->layout = VK_IMAGE_LAYOUT_UNDEFINED;
    rec->colorusage = (ci->usage & VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT) != 0;       /* (what Skia draws into: a window's buffer, whatever usage bits the gralloc kept) */
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    rec->next = g_ahb; g_ahb = rec;
    pthread_mutex_unlock(&G.mu);
    return VK_SUCCESS;
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkGetAndroidHardwareBufferPropertiesANDROID(VkDevice device, const void *buffer, ahb_props_t *p) {
    struct aemu_obj *d = (struct aemu_obj *)device;
    ahb_desc_t desc;
    if (!buffer || !p || !ahb_load()) return VK_ERROR_INVALID_EXTERNAL_HANDLE;
    memset(&desc, 0, sizeof desc);
    g_ahb_describe(buffer, &desc);
    VkFormat f = ahb_vkformat(desc.format);
    if (f == VK_FORMAT_UNDEFINED || !desc.width || !desc.height) return VK_ERROR_INVALID_EXTERNAL_HANDLE;
    uint32_t bits = 0;
    if (d && d->pd && d->pd->mp) for (uint32_t i = 0; i < d->pd->mp->memoryTypeCount; i++) if (d->pd->mp->memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) bits |= 1u << i;
    if (!bits && d && d->pd && d->pd->mp) bits = (d->pd->mp->memoryTypeCount >= 32) ? 0xFFFFFFFFu : ((1u << d->pd->mp->memoryTypeCount) - 1);
    p->allocationSize = ((uint64_t)(desc.stride ? desc.stride : desc.width) * ahb_bpp(f) * desc.height + 0xFFF) & ~0xFFFull;
    p->memoryTypeBits = bits;
    for (VkBaseOutStructure *s = (VkBaseOutStructure *)p->pNext; s; s = s->pNext)
        if ((int)s->sType == 1000129002 /* ...FormatPropertiesANDROID */) {
            ahb_fmt_props_t *fp = (ahb_fmt_props_t *)s;
            VkFormatProperties fpr; memset(&fpr, 0, sizeof fpr);
            if (d && d->pd) gen_vkGetPhysicalDeviceFormatProperties((VkPhysicalDevice)d->pd, f, &fpr);
            fp->format = f; fp->externalFormat = 0; fp->formatFeatures = fpr.optimalTilingFeatures;
            memset(&fp->comps, 0, sizeof fp->comps); fp->model = VK_SAMPLER_YCBCR_MODEL_CONVERSION_RGB_IDENTITY; fp->range = VK_SAMPLER_YCBCR_RANGE_ITU_FULL;
            fp->xo = fp->yo = VK_CHROMA_LOCATION_COSITED_EVEN;
        }
    return VK_SUCCESS;
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkAllocateMemory(VkDevice device, const VkMemoryAllocateInfo *ai, const VkAllocationCallbacks *a, VkDeviceMemory *out) {
    const ahb_import_t *imp = 0; VkImage image = 0;
    for (const VkBaseInStructure *p = ai ? (const VkBaseInStructure *)ai->pNext : 0; p; p = p->pNext) {
        if ((int)p->sType == 1000129003) imp = (const ahb_import_t *)p;                                      /* VkImportAndroidHardwareBufferInfoANDROID */
        else if (p->sType == VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO) image = ((const VkMemoryDedicatedAllocateInfo *)p)->image;
    }
    if (!imp) return alloc_memory_plain(device, ai, a, out);
    if (!out || !imp->buffer || !image || !ahb_load()) return VK_ERROR_INVALID_EXTERNAL_HANDLE;           /* (an import is for one image: the dedicated allocation) */
    ahb_desc_t desc; memset(&desc, 0, sizeof desc);
    g_ahb_describe(imp->buffer, &desc);
    const struct rgb_note_handle *h = note_handle_of(g_ahb_handle(imp->buffer));
    if (!h) { static int said; if (said++ < 3) LOGV("a hardware buffer of a gralloc the bridge does not know: it cannot be shared"); return VK_ERROR_INVALID_EXTERNAL_HANDLE; }
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    ahbrec *rec = ahb_find((uint64_t)image);
    VkResult r = VK_ERROR_INVALID_EXTERNAL_HANDLE;
    if (rec && rec->fd < 0 && desc.width == rec->w && desc.height == rec->h && ahb_vkformat(desc.format) == rec->format && desc.stride >= desc.width) {
        uint64_t need = (uint64_t)desc.stride * rec->bpp * (rec->h - 1) + (uint64_t)rec->w * rec->bpp + (uint32_t)h->offset;
        int fd = h->fd >= 0 && (uint64_t)h->size >= need ? dup(h->fd) : -1;
        if (fd >= 0) {
            VkMemoryRequirements rq; memset(&rq, 0, sizeof rq);
            gen_vkGetImageMemoryRequirements(device, image, &rq);
            VkMemoryAllocateInfo c = *ai;
            c.pNext = 0; if (c.allocationSize < rq.size) c.allocationSize = rq.size;
            r = alloc_memory_plain(device, &c, a, out);
            if (r == VK_SUCCESS) {
                rec->fd = fd; rec->stride = desc.stride; rec->offset = (uint32_t)h->offset; rec->msize = (size_t)h->size;
                /* NOT a producer yet. The buffer's usage (GPU_COLOR_OUTPUT) and the image's (COLOR_ATTACHMENT) only say that SOME program draws into the buffer: SurfaceFlinger's Graphite imports every
                 * layer buffer it samples as a renderable image, so an import of an application's window buffer looked like the application's own - a "producer", which is never filled again from
                 * the buffer. The compositor kept sampling the picture the buffer held at the import: each slot of a ring frozen at its own old frame, five pictures shown over and over (hashtrace
                 * of 2026-12-07: SurfaceFlinger's output `RSTUQ RSTUQ ...` while the application's slots had long settled on one picture, no fill logged). What makes an image a producer is the GPU
                 * being seen to write it: a barrier into a write layout, a render pass, a copy / blit / clear (here and in aemu_vkCmdBeginRenderPass / ahb_cmd_writes). */
                rec->producer = 0;
                { static int n; if (n++ < 12) LOGV("hardware buffer %ux%u stride %u format %u usage 0x%llx: %s", desc.width, desc.height, desc.stride, desc.format, (unsigned long long)desc.usage, ((desc.usage & AHB_USAGE_GPU_COLOR) != 0 || rec->colorusage) ? "window (copied back once the GPU is seen writing it)" : "texture (copied in)"); }
            } else close(fd);
        }
    }
    pthread_mutex_unlock(&G.mu);
    return r;
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkBindImageMemory(VkDevice device, VkImage image, VkDeviceMemory mem, VkDeviceSize off) {
    VkResult r = gen_vkBindImageMemory(device, image, mem, off);
    if (r != VK_SUCCESS) return r;
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    ahbrec *rec = ahb_find((uint64_t)image);
    if (rec && rec->fd >= 0 && !rec->bound) { rec->bound = 1; ahb_upload(rec); if (ahb_trace_ok()) LOGV("ahbtrace bind img %llx %ux%u: %s, count %llu", (unsigned long long)rec->image, rec->w, rec->h, rec->producer ? "producer" : "texture", (unsigned long long)ahb_count(rec)); }   /* (a window's buffer too: another image of the same buffer - hwui's hardware bitmap uploader - may have drawn into it) */
    pthread_mutex_unlock(&G.mu);
    return r;
}
static int qf_foreign(uint32_t q) { return q == QF_EXTERNAL || q == QF_FOREIGN; }
static VKAPI_ATTR void VKAPI_CALL aemu_vkCmdPipelineBarrier(VkCommandBuffer cb, VkPipelineStageFlags src, VkPipelineStageFlags dst, VkDependencyFlags df, uint32_t nm, const VkMemoryBarrier *pm,
        uint32_t nb, const VkBufferMemoryBarrier *pb, uint32_t ni, const VkImageMemoryBarrier *pi) {
    VkImageMemoryBarrier small[16], *fix = small;
    VkBufferMemoryBarrier bsmall[16], *bfix = bsmall;
    if (ni && pi) {
        if (ni > 16) fix = (VkImageMemoryBarrier *)malloc(ni * sizeof *fix);
        if (fix) {
            memcpy(fix, pi, ni * sizeof *fix);
            pthread_once(&g_once, init_lock);
            pthread_mutex_lock(&G.mu);
            for (uint32_t i = 0; i < ni; i++) {
                VkImageMemoryBarrier *b = &fix[i];
                ahbrec *rec = g_ahb ? ahb_find((uint64_t)b->image) : 0;
                if (rec) {
                    if (b->oldLayout == VK_IMAGE_LAYOUT_UNDEFINED && rec->bound && rec->layout != VK_IMAGE_LAYOUT_UNDEFINED) b->oldLayout = rec->layout;   /* (the content is kept: the spec's word for a transfer from the foreign queue - and Impeller's first use of an imported texture says UNDEFINED from no queue family at all, which lets the phone's driver drop what the bind has just filled in) */
                    /* An image the GPU writes goes back into its gralloc buffer. Window buffers are known by their usage; but hwui's hardware-bitmap uploader
                     * (SkImages::TextureFromAHardwareBufferWithData) makes a buffer with GPU_SAMPLED_IMAGE only (usage 0x100), writes the bitmap into it with a transfer and
                     * waits on a fence: it was taken for a texture (copied in, never out), so every bitmap made that way - Launcher3's icons - was empty. What decides
                     * is the layout the barrier moves the image to: a write layout makes it a producer. */
                    /* A barrier is a sign of a WRITE only when it makes one visible (a write access in its source mask) or moves the image from / to a layout it is written in. The sampled use of an
                     * image (an acquire from the foreign queue into SHADER_READ_ONLY, with no source access) is not: marking every barrier on a window buffer made a consumer's import copy its
                     * stale pixels back over the producer's frame. The first write seen makes the image a producer (see the import). */
                    {
                        static const VkAccessFlags WR = VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_HOST_WRITE_BIT;
                        #define WRITE_LAYOUT(l) ((l) == VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL || (l) == VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL || (l) == VK_IMAGE_LAYOUT_GENERAL)
                        if ((b->srcAccessMask & WR) || WRITE_LAYOUT(b->oldLayout) || WRITE_LAYOUT(b->newLayout)) {
                            if (!rec->producer) { rec->producer = 1; static int said; if (said++ < 12) LOGV("hardware buffer image %ux%u is written by the GPU (layout %d): copied back after the submit", rec->w, rec->h, (int)b->newLayout); }
                            cbw_add(cb, (uint64_t)b->image);   /* (copied back after the submit that carries this command buffer) */
                        }
                        #undef WRITE_LAYOUT
                    }
                    if (b->newLayout != VK_IMAGE_LAYOUT_UNDEFINED && b->newLayout != VK_IMAGE_LAYOUT_PREINITIALIZED) { rec->layout = b->newLayout; cbt_add(cb, (uint64_t)b->image, b->newLayout); }
                }
                if (qf_foreign(b->srcQueueFamilyIndex) || qf_foreign(b->dstQueueFamilyIndex)) b->srcQueueFamilyIndex = b->dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
            }
            pthread_mutex_unlock(&G.mu);
            pi = fix;
        }
    }
    if (nb && pb) {
        if (nb > 16) bfix = (VkBufferMemoryBarrier *)malloc(nb * sizeof *bfix);
        if (bfix) {
            memcpy(bfix, pb, nb * sizeof *bfix);
            for (uint32_t i = 0; i < nb; i++) if (qf_foreign(bfix[i].srcQueueFamilyIndex) || qf_foreign(bfix[i].dstQueueFamilyIndex)) bfix[i].srcQueueFamilyIndex = bfix[i].dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
            pb = bfix;
        }
    }
    gen_vkCmdPipelineBarrier(cb, src, dst, df, nm, pm, nb, pb, ni, pi);
    if (fix != small) free(fix);
    if (bfix != bsmall) free(bfix);
}

/* ---- what a command buffer does to a hardware-buffer image WITHOUT a barrier ----
 * Until now the driver learned that the GPU wrote an AHardwareBuffer image (so that it must be copied back into the gralloc buffer) and which layout the image is in
 * only from vkCmdPipelineBarrier. Ganesh puts a barrier around every use, Graphite does not: an image it already holds in COLOR_ATTACHMENT_OPTIMAL is drawn to through
 * a render pass whose initialLayout / finalLayout carry the transition, blur snapshots and uploads are copies / blits into it, and its layout is remembered across
 * frames (no barrier while it stays in a read-only layout). A frame drawn that way never marked the image dirty, so SurfaceFlinger's output (or an app's window) kept the
 * pixels of the frame before: old and new pictures alternating. Tracked here, in recording order per command buffer, the same way the barriers are:
 *   - vkCmdBeginRenderPass: every hardware-buffer image among the framebuffer's attachments is written; the render pass's initial / final layouts are applied;
 *   - vkCmdCopyImage / BlitImage / ResolveImage / CopyBufferToImage / ClearColorImage: the destination image is written.
 * A command buffer that is begun or reset again forgets what an earlier, never submitted recording of it said (Graphite resets and re-records the same handles). */
#define VW_MAX_ATT 8
typedef struct vwrec { struct vwrec *next; uint64_t view, image; } vwrec;
typedef struct fbrec { struct fbrec *next; uint64_t fb; uint32_t n; struct { uint32_t idx; uint64_t image; } a[VW_MAX_ATT]; } fbrec;
typedef struct rprec { struct rprec *next; uint64_t rp; uint32_t n; struct { VkImageLayout init, fin; } a[VW_MAX_ATT * 2]; } rprec;
static vwrec *g_vw; static fbrec *g_fb; static rprec *g_rp;
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkCreateImageView(VkDevice device, const VkImageViewCreateInfo *ci, const VkAllocationCallbacks *a, VkImageView *pView) {
    VkResult r = gen_vkCreateImageView(device, ci, a, pView);
    if (r == VK_SUCCESS && ci && pView) {
        pthread_once(&g_once, init_lock);
        pthread_mutex_lock(&G.mu);
        if (g_ahb && ahb_find((uint64_t)ci->image)) {
            vwrec *v = (vwrec *)malloc(sizeof *v);
            if (v) { v->view = (uint64_t)*pView; v->image = (uint64_t)ci->image; v->next = g_vw; g_vw = v; }
        }
        pthread_mutex_unlock(&G.mu);
    }
    return r;
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkDestroyImageView(VkDevice device, VkImageView view, const VkAllocationCallbacks *a) {
    if (g_vw) {
        pthread_once(&g_once, init_lock);
        pthread_mutex_lock(&G.mu);
        for (vwrec **pp = &g_vw; *pp; pp = &(*pp)->next) if ((*pp)->view == (uint64_t)view) { vwrec *v = *pp; *pp = v->next; free(v); break; }
        pthread_mutex_unlock(&G.mu);
    }
    gen_vkDestroyImageView(device, view, a);
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkCreateFramebuffer(VkDevice device, const VkFramebufferCreateInfo *ci, const VkAllocationCallbacks *a, VkFramebuffer *pFb) {
    VkResult r = gen_vkCreateFramebuffer(device, ci, a, pFb);
    if (r == VK_SUCCESS && ci && pFb && ci->pAttachments && ci->attachmentCount && g_vw) {
        pthread_once(&g_once, init_lock);
        pthread_mutex_lock(&G.mu);
        fbrec *f = 0;
        for (uint32_t i = 0; i < ci->attachmentCount; i++)
            for (vwrec *v = g_vw; v; v = v->next)
                if (v->view == (uint64_t)ci->pAttachments[i]) {
                    if (!f) { f = (fbrec *)calloc(1, sizeof *f); if (!f) break; f->fb = (uint64_t)*pFb; }
                    if (f->n < VW_MAX_ATT) { f->a[f->n].idx = i; f->a[f->n].image = v->image; f->n++; }
                    break;
                }
        if (f) { f->next = g_fb; g_fb = f; }
        pthread_mutex_unlock(&G.mu);
    }
    return r;
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkDestroyFramebuffer(VkDevice device, VkFramebuffer fb, const VkAllocationCallbacks *a) {
    if (g_fb) {
        pthread_once(&g_once, init_lock);
        pthread_mutex_lock(&G.mu);
        for (fbrec **pp = &g_fb; *pp; pp = &(*pp)->next) if ((*pp)->fb == (uint64_t)fb) { fbrec *f = *pp; *pp = f->next; free(f); break; }
        pthread_mutex_unlock(&G.mu);
    }
    gen_vkDestroyFramebuffer(device, fb, a);
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkCreateRenderPass(VkDevice device, const VkRenderPassCreateInfo *ci, const VkAllocationCallbacks *a, VkRenderPass *pRp) {
    VkResult r = gen_vkCreateRenderPass(device, ci, a, pRp);
    if (r == VK_SUCCESS && ci && pRp && ci->pAttachments && ci->attachmentCount) {
        rprec *p = (rprec *)calloc(1, sizeof *p);
        if (p) {
            p->rp = (uint64_t)*pRp; p->n = ci->attachmentCount < VW_MAX_ATT * 2 ? ci->attachmentCount : VW_MAX_ATT * 2;
            for (uint32_t i = 0; i < p->n; i++) { p->a[i].init = ci->pAttachments[i].initialLayout; p->a[i].fin = ci->pAttachments[i].finalLayout; }
            pthread_once(&g_once, init_lock);
            pthread_mutex_lock(&G.mu);
            p->next = g_rp; g_rp = p;
            pthread_mutex_unlock(&G.mu);
        }
    }
    return r;
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkDestroyRenderPass(VkDevice device, VkRenderPass rp, const VkAllocationCallbacks *a) {
    if (g_rp) {
        pthread_once(&g_once, init_lock);
        pthread_mutex_lock(&G.mu);
        for (rprec **pp = &g_rp; *pp; pp = &(*pp)->next) if ((*pp)->rp == (uint64_t)rp) { rprec *p = *pp; *pp = p->next; free(p); break; }
        pthread_mutex_unlock(&G.mu);
    }
    gen_vkDestroyRenderPass(device, rp, a);
}
/* G.mu held: the image is written by the GPU through this command buffer */
static void ahb_cmd_writes(VkCommandBuffer cb, uint64_t image, const char *how) {
    ahbrec *rec = ahb_find(image);
    if (!rec) return;
    if (!rec->producer) { rec->producer = 1; static int said; if (said++ < 12) LOGV("hardware buffer image %ux%u is written by the GPU (%s): copied back after the submit", rec->w, rec->h, how); }
    cbw_add(cb, image);
}
static int layout_known(VkImageLayout l) { return l != VK_IMAGE_LAYOUT_UNDEFINED && l != VK_IMAGE_LAYOUT_PREINITIALIZED; }
static VKAPI_ATTR void VKAPI_CALL aemu_vkCmdBeginRenderPass(VkCommandBuffer cb, const VkRenderPassBeginInfo *bi, VkSubpassContents contents) {
    if (bi && g_fb) {
        pthread_once(&g_once, init_lock);
        pthread_mutex_lock(&G.mu);
        for (fbrec *f = g_fb; f; f = f->next) {
            if (f->fb != (uint64_t)bi->framebuffer) continue;
            rprec *rp = 0; for (rprec *p = g_rp; p; p = p->next) if (p->rp == (uint64_t)bi->renderPass) { rp = p; break; }
            for (uint32_t k = 0; k < f->n; k++) {
                ahb_cmd_writes(cb, f->a[k].image, "render pass");
                ahbrec *rec = ahb_find(f->a[k].image);
                if (rec && rp && f->a[k].idx < rp->n) {
                    VkImageLayout in = rp->a[f->a[k].idx].init, out = rp->a[f->a[k].idx].fin;
                    if (layout_known(in)) cbt_add(cb, f->a[k].image, in);
                    if (layout_known(out)) { cbt_add(cb, f->a[k].image, out); rec->layout = out; }
                }
            }
            break;
        }
        pthread_mutex_unlock(&G.mu);
    }
    gen_vkCmdBeginRenderPass(cb, bi, contents);
}
#define DST_WRITES(cb, img, how) do { pthread_once(&g_once, init_lock); pthread_mutex_lock(&G.mu); if (g_ahb) ahb_cmd_writes((cb), (uint64_t)(img), (how)); pthread_mutex_unlock(&G.mu); } while (0)
static VKAPI_ATTR void VKAPI_CALL aemu_vkCmdCopyImage(VkCommandBuffer cb, VkImage si, VkImageLayout sl, VkImage di, VkImageLayout dl, uint32_t n, const VkImageCopy *r) {
    DST_WRITES(cb, di, "copy"); gen_vkCmdCopyImage(cb, si, sl, di, dl, n, r);
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkCmdBlitImage(VkCommandBuffer cb, VkImage si, VkImageLayout sl, VkImage di, VkImageLayout dl, uint32_t n, const VkImageBlit *r, VkFilter f) {
    DST_WRITES(cb, di, "blit"); gen_vkCmdBlitImage(cb, si, sl, di, dl, n, r, f);
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkCmdResolveImage(VkCommandBuffer cb, VkImage si, VkImageLayout sl, VkImage di, VkImageLayout dl, uint32_t n, const VkImageResolve *r) {
    DST_WRITES(cb, di, "resolve"); gen_vkCmdResolveImage(cb, si, sl, di, dl, n, r);
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkCmdCopyBufferToImage(VkCommandBuffer cb, VkBuffer sb, VkImage di, VkImageLayout dl, uint32_t n, const VkBufferImageCopy *r) {
    DST_WRITES(cb, di, "buffer copy"); gen_vkCmdCopyBufferToImage(cb, sb, di, dl, n, r);
}
static VKAPI_ATTR void VKAPI_CALL aemu_vkCmdClearColorImage(VkCommandBuffer cb, VkImage im, VkImageLayout l, const VkClearColorValue *c, uint32_t n, const VkImageSubresourceRange *r) {
    DST_WRITES(cb, im, "clear"); gen_vkCmdClearColorImage(cb, im, l, c, n, r);
}
/* a command buffer that starts recording again (vkBeginCommandBuffer, vkResetCommandBuffer; a pool reset is followed by a begin) drops what an earlier recording of it left */
static void cb_forget(VkCommandBuffer cb) {
    if (!g_cbw_n && !g_cbt_n) return;
    pthread_once(&g_once, init_lock);
    pthread_mutex_lock(&G.mu);
    size_t keep = 0;
    for (size_t k = 0; k < g_cbw_n; k++) if (g_cbw[k].cb != cb) g_cbw[keep++] = g_cbw[k];
    g_cbw_n = keep; keep = 0;
    for (size_t k = 0; k < g_cbt_n; k++) if (g_cbt[k].cb != cb) g_cbt[keep++] = g_cbt[k];
    g_cbt_n = keep;
    pthread_mutex_unlock(&G.mu);
}
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkBeginCommandBuffer(VkCommandBuffer cb, const VkCommandBufferBeginInfo *bi) { cb_forget(cb); return gen_vkBeginCommandBuffer(cb, bi); }
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkResetCommandBuffer(VkCommandBuffer cb, VkCommandBufferResetFlags f) { cb_forget(cb); return gen_vkResetCommandBuffer(cb, f); }

/* The loader fails vkCreateDevice ("missing dev proc") when an extension the driver lists has a command the driver lacks (seen on Android 17: hwui, "Failed to create
 * logical device"). Exporting a device memory as an AHardwareBuffer is not offered (nothing makes buffers for the guest's gralloc on the phone): the command is here and says so. */
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkGetMemoryAndroidHardwareBufferANDROID(VkDevice device, const void *info, void **pbuf) {
    (void)device; (void)info;
    if (pbuf) *pbuf = 0;
    return VK_ERROR_TOO_MANY_OBJECTS;
}
/* ---- sync fds ---- */
/* the semaphore's signal is behind us on the phone's queue: wait for it there, and for the work in front of it. After this the semaphore is unsignalled (an export
 * has copy transference) and the fd is -1: signalled already. Then the buffers the GPU drew into are copied into their gralloc buffers. */
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkGetSemaphoreFdKHR(VkDevice device, const VkSemaphoreGetFdInfoKHR *info, int *pfd) {
    if (!pfd) return VK_ERROR_INITIALIZATION_FAILED;
    *pfd = -1;
    if (!info || info->handleType != H_SYNC_FD || !info->semaphore) return VK_ERROR_INVALID_EXTERNAL_HANDLE;
    VkQueue q = dev_queue(device);
    if (!q) return VK_ERROR_DEVICE_LOST;
    VkFenceCreateInfo fi; memset(&fi, 0, sizeof fi); fi.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    VkFence fence = 0;
    VkResult r = gen_vkCreateFence(device, &fi, 0, &fence);
    if (r != VK_SUCCESS) return r;
    VkSemaphore sem = info->semaphore;
    VkPipelineStageFlags stage = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
    VkSubmitInfo si; memset(&si, 0, sizeof si);
    si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO; si.waitSemaphoreCount = 1; si.pWaitSemaphores = &sem; si.pWaitDstStageMask = &stage;
    r = gen_vkQueueSubmit(q, 1, &si, fence);
    if (r == VK_SUCCESS) r = gen_vkWaitForFences(device, 1, &fence, VK_TRUE, 10ull * 1000 * 1000 * 1000);
    gen_vkDestroyFence(device, fence, 0);
    if (r == VK_TIMEOUT) r = VK_ERROR_DEVICE_LOST;
    if (r != VK_SUCCESS) return r;
    ahb_download_device(device);
    return VK_SUCCESS;
}
/* the fd is a fence of the guest's kernel (a buffer's acquire fence): waited for here, then the semaphore is signalled on the phone's queue */
static VKAPI_ATTR VkResult VKAPI_CALL aemu_vkImportSemaphoreFdKHR(VkDevice device, const VkImportSemaphoreFdInfoKHR *info) {
    if (!info || info->handleType != H_SYNC_FD || !info->semaphore) return VK_ERROR_INVALID_EXTERNAL_HANDLE;
    if (info->fd >= 0) {
        struct pollfd p; p.fd = info->fd; p.events = POLLIN; p.revents = 0;
        for (int i = 0; i < 8; i++) { int n = poll(&p, 1, 500); if (n != 0) break; }       /* (up to 4 s: a fence that long is a stuck producer) */
        close(info->fd);
    }
    VkQueue q = dev_queue(device);
    if (!q) return VK_ERROR_DEVICE_LOST;
    VkSemaphore sem = info->semaphore;
    VkSubmitInfo si; memset(&si, 0, sizeof si);
    si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO; si.signalSemaphoreCount = 1; si.pSignalSemaphores = &sem;
    return gen_vkQueueSubmit(q, 1, &si, 0);
}

/* ---- finding functions ---- */
typedef struct { const char *name; PFN_vkVoidFunction fn; } entry;
static const entry g_table[] = {
#define X(n) { #n, (PFN_vkVoidFunction)gen_##n },
    VKB_GEN_TABLE(X)
#undef X
#define Y(n) { #n, (PFN_vkVoidFunction)aemu_##n },
    Y(vkCreateInstance) Y(vkCreateDevice) Y(vkGetPhysicalDeviceProperties) Y(vkGetPhysicalDeviceFeatures)
    Y(vkGetPhysicalDeviceQueueFamilyProperties) Y(vkEnumerateInstanceExtensionProperties) Y(vkEnumerateDeviceExtensionProperties)
    Y(vkEnumerateInstanceLayerProperties) Y(vkEnumerateDeviceLayerProperties) Y(vkEnumerateInstanceVersion) Y(vkGetPhysicalDeviceSparseImageFormatProperties)
    Y(vkAllocateMemory) Y(vkMapMemory) Y(vkUnmapMemory) Y(vkFlushMappedMemoryRanges) Y(vkInvalidateMappedMemoryRanges)
    Y(vkCreateImage) Y(vkDestroyImage) Y(vkGetSwapchainGrallocUsageANDROID) Y(vkGetSwapchainGrallocUsage2ANDROID) Y(vkAcquireImageANDROID)
    Y(vkQueueSignalReleaseImageANDROID) Y(vkCmdPipelineBarrier) Y(vkBindImageMemory)
    Y(vkCreateImageView) Y(vkDestroyImageView) Y(vkCreateFramebuffer) Y(vkDestroyFramebuffer) Y(vkCreateRenderPass) Y(vkDestroyRenderPass) Y(vkCmdBeginRenderPass)
    Y(vkCmdCopyImage) Y(vkCmdBlitImage) Y(vkCmdResolveImage) Y(vkCmdCopyBufferToImage) Y(vkCmdClearColorImage) Y(vkBeginCommandBuffer) Y(vkResetCommandBuffer)
    Y(vkGetSemaphoreFdKHR) Y(vkImportSemaphoreFdKHR) Y(vkGetAndroidHardwareBufferPropertiesANDROID) Y(vkGetMemoryAndroidHardwareBufferANDROID)
    Y(vkGetPipelineCacheData) Y(vkGetImageSparseMemoryRequirements) Y(vkQueueBindSparse)
    /* Vulkan 1.1's device commands (core names; the _KHR names below are the same functions) */
    Y(vkBindBufferMemory2) Y(vkBindImageMemory2) Y(vkGetImageMemoryRequirements2) Y(vkGetBufferMemoryRequirements2) Y(vkGetImageSparseMemoryRequirements2)
    Y(vkTrimCommandPool) Y(vkGetDeviceQueue2) Y(vkGetDeviceGroupPeerMemoryFeatures) Y(vkCmdSetDeviceMask) Y(vkCmdDispatchBase)
    Y(vkGetDescriptorSetLayoutSupport)
    Y(vkCreateDescriptorUpdateTemplate) Y(vkDestroyDescriptorUpdateTemplate) Y(vkUpdateDescriptorSetWithTemplate)
    /* Vulkan 1.1's physical-device queries: core names, then the _KHR names the loader asks for when it only has VK_KHR_get_physical_device_properties2 */
    Y(vkGetPhysicalDeviceProperties2) Y(vkGetPhysicalDeviceFeatures2) Y(vkGetPhysicalDeviceFormatProperties2)
    Y(vkGetPhysicalDeviceImageFormatProperties2) Y(vkGetPhysicalDeviceQueueFamilyProperties2) Y(vkGetPhysicalDeviceMemoryProperties2)
    Y(vkGetPhysicalDeviceSparseImageFormatProperties2) Y(vkGetPhysicalDeviceExternalBufferProperties)
    Y(vkGetPhysicalDeviceExternalSemaphoreProperties) Y(vkGetPhysicalDeviceExternalFenceProperties) Y(vkEnumeratePhysicalDeviceGroups)
#undef Y
#define Z(khr, core) { #khr, (PFN_vkVoidFunction)aemu_##core },
    Z(vkGetPhysicalDeviceProperties2KHR, vkGetPhysicalDeviceProperties2) Z(vkGetPhysicalDeviceFeatures2KHR, vkGetPhysicalDeviceFeatures2)
    Z(vkGetPhysicalDeviceFormatProperties2KHR, vkGetPhysicalDeviceFormatProperties2)
    Z(vkGetPhysicalDeviceImageFormatProperties2KHR, vkGetPhysicalDeviceImageFormatProperties2)
    Z(vkGetPhysicalDeviceQueueFamilyProperties2KHR, vkGetPhysicalDeviceQueueFamilyProperties2)
    Z(vkGetPhysicalDeviceMemoryProperties2KHR, vkGetPhysicalDeviceMemoryProperties2)
    Z(vkGetPhysicalDeviceSparseImageFormatProperties2KHR, vkGetPhysicalDeviceSparseImageFormatProperties2)
    Z(vkGetPhysicalDeviceExternalBufferPropertiesKHR, vkGetPhysicalDeviceExternalBufferProperties)
    Z(vkGetPhysicalDeviceExternalSemaphorePropertiesKHR, vkGetPhysicalDeviceExternalSemaphoreProperties)
    Z(vkGetPhysicalDeviceExternalFencePropertiesKHR, vkGetPhysicalDeviceExternalFenceProperties)
    Z(vkEnumeratePhysicalDeviceGroupsKHR, vkEnumeratePhysicalDeviceGroups)
    Z(vkBindBufferMemory2KHR, vkBindBufferMemory2) Z(vkBindImageMemory2KHR, vkBindImageMemory2) Z(vkGetImageMemoryRequirements2KHR, vkGetImageMemoryRequirements2)
    Z(vkGetBufferMemoryRequirements2KHR, vkGetBufferMemoryRequirements2) Z(vkGetImageSparseMemoryRequirements2KHR, vkGetImageSparseMemoryRequirements2)
#define W(khr, core) { #khr, (PFN_vkVoidFunction)gen_##core },   /* (the _KHR name of a generated command) */
    W(vkCreateSamplerYcbcrConversionKHR, vkCreateSamplerYcbcrConversion) W(vkDestroySamplerYcbcrConversionKHR, vkDestroySamplerYcbcrConversion)
#undef W
    Z(vkTrimCommandPoolKHR, vkTrimCommandPool) Z(vkGetDescriptorSetLayoutSupportKHR, vkGetDescriptorSetLayoutSupport)
#undef Z
};
/* (the table lists the generated ones first: the custom ones replace them, so the custom entries win in a lookup) */
static PFN_vkVoidFunction find_proc(const char *name) {
    PFN_vkVoidFunction f = 0;
    for (size_t i = sizeof g_table / sizeof g_table[0]; i-- > 0;) if (!strcmp(g_table[i].name, name)) { f = g_table[i].fn; break; }
    return f;
}
static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL aemu_vkGetDeviceProcAddr(VkDevice d, const char *name) {
    (void)d;
    return name && !strcmp(name, "vkGetDeviceProcAddr") ? (PFN_vkVoidFunction)aemu_vkGetDeviceProcAddr : name ? find_proc(name) : 0;
}
EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL aemu_vkGetInstanceProcAddr(VkInstance i, const char *name) {
    (void)i;
    if (!name) return 0;
    if (!strcmp(name, "vkGetInstanceProcAddr")) return (PFN_vkVoidFunction)aemu_vkGetInstanceProcAddr;
    if (!strcmp(name, "vkGetDeviceProcAddr")) return (PFN_vkVoidFunction)aemu_vkGetDeviceProcAddr;
    return find_proc(name);
}

/* ---- Android's hardware module "vulkan" (hardware/vulkan.h): what libvulkan.so looks for ---- */
typedef struct hw_module_t hw_module_t;
typedef struct hw_device_t hw_device_t;
struct hw_module_methods_t { int (*open)(const struct hw_module_t *module, const char *id, struct hw_device_t **device); };
struct hw_module_t {
    uint32_t tag;
    uint16_t module_api_version, hal_api_version;
    const char *id, *name, *author;
    struct hw_module_methods_t *methods;
    void *dso;
#ifdef __LP64__
    uint64_t reserved[32 - 7];
#else
    uint32_t reserved[32 - 7];
#endif
};
struct hw_device_t {
    uint32_t tag, version;
    struct hw_module_t *module;
#ifdef __LP64__
    uint64_t reserved[12];
#else
    uint32_t reserved[12];
#endif
    int (*close)(struct hw_device_t *device);
};
typedef struct {
    struct hw_device_t common;
    PFN_vkEnumerateInstanceExtensionProperties EnumerateInstanceExtensionProperties;
    PFN_vkCreateInstance CreateInstance;
    PFN_vkGetInstanceProcAddr GetInstanceProcAddr;
} hwvulkan_device_t;

static int hal_close(struct hw_device_t *d) { (void)d; return 0; }
extern struct hw_module_t HMI;
static hwvulkan_device_t aemu_device = {
    .common = { .tag = ('H' << 24) | ('W' << 16) | ('D' << 8) | 'T', .version = 0x00010001u /* HWVULKAN_DEVICE_API_VERSION_0_1 */,
                .module = &HMI, .close = hal_close },
    .EnumerateInstanceExtensionProperties = aemu_vkEnumerateInstanceExtensionProperties,
    .CreateInstance = aemu_vkCreateInstance,
    .GetInstanceProcAddr = aemu_vkGetInstanceProcAddr,
};
static int hal_open(const struct hw_module_t *m, const char *id, struct hw_device_t **dev) {
    (void)m;
    if (!id || strcmp(id, "vk0")) return -ENOENT;           /* HWVULKAN_DEVICE_0 */
    *dev = &aemu_device.common;
    return 0;
}
static struct hw_module_methods_t hal_methods = { .open = hal_open };
EXPORT struct hw_module_t HMI = {      /* (HAL_MODULE_INFO_SYM) */
    .tag = ('H' << 24) | ('W' << 16) | ('M' << 8) | 'T',
    .module_api_version = 0x0001,                           /* HWVULKAN_MODULE_API_VERSION_0_1 */
    .hal_api_version = 0,
    .id = "vulkan", .name = "AEmulator Vulkan bridge", .author = "AEmulator Plus",
    .methods = &hal_methods,
};
