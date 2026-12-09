// kfeat.h - what the phone's kernel can really do, found by trying it (Added for AEmulator Plus, 2026-12-07)
//
// Included by native/guest64/{31,33,34,35,36,37}/run64.c (Android 12+), after the S0..S6 macros, say()/hex(), utoa(), g_root and
// struct kstat. Reference: an Android common kernel 6.1, the oldest one Android 17 still supports. A feature of that kernel that
// Android needs and the phone lacks gets a stand-in here; a phone that has it is never touched.
//
// Nothing here looks at a version number to decide that. Each capability is a probe: the call is made, in a forked child (a phone
// whose app seccomp policy does not know the call kills the caller with SIGSYS, and that must not be the runner), and what the
// kernel does is checked, not what it is called. The answers are kept in <root>/dev/.aemu-kfeat, keyed by the kernel's build
// string, so the next process reads a file instead of forking. The one place that still compares a release string is the one the guest
// itself reads (Android's version gates), see kf_release_floor().
//
//   stand-in   seal_future_write  F_SEAL_FUTURE_WRITE (5.1): the read-only mask of an ashmem region (see kf_ashmem_*)
//   stand-in   wipe_on_fork       MADV_WIPEONFORK (4.14): bionic's arc4random asks for it on its state page and aborts the process
//                                 when madvise() fails ("arc4random data MADV_WIPEONFORK failed"), so on an older kernel (3.18 ...)
//                                 every guest program died in libc start-up. The call is trapped and answered with success, see
//                                 kf_madvise_standin(); the page is wiped in a forked child by trapping fork-style clone (kf_fork()).
//   stand-in   close_range        close_range (5.9, CLOEXEC 5.11): posix_spawn(POSIX_SPAWN_CLOEXEC_DEFAULT) exits 127 without it, see kf_close_range()
//   stand-in   clone3             clone3 (5.3): the fork-style call is made with clone, anything else answers ENOSYS as before, see kf_clone3()
//   reported   statx, pidfd_open, membarrier, userfaultfd: Android probes these itself and has a fallback for each;
//              faking one would claim more than a userspace stand-in can keep (a pidfd that polls, a membarrier that reaches
//              other cores on arm64, userfaultfd). They are written to the report so the next failure can be placed.
//
// AEMU64_KF_MISSING=<name>[,<name>] (test hook, absent in work): treat those capabilities as missing on a kernel that has them.

#ifndef AEMU_KFEAT_H
#define AEMU_KFEAT_H

enum { KF_SEAL_FUTURE, KF_STATX, KF_CLOSE_RANGE, KF_PIDFD, KF_MEMBARRIER, KF_UFFD, KF_WIPEONFORK, KF_CLONE3, KF_COUNT };
static const char *const kf_names[KF_COUNT] = { "seal_future_write", "statx", "close_range", "pidfd_open", "membarrier", "userfaultfd", "wipe_on_fork", "clone3" };
static const u8 kf_standin[KF_COUNT] = { 1, 0, 1, 0, 0, 0, 1, 1 };

#define KF_NR_uname 160
#define KF_NR_getdents64 61
#define KF_NR_renameat 38
#define KF_NR_clone 220
#define KF_NR_wait4 260
#define KF_NR_getrandom 278
#define KF_NR_getpid 172
#define KF_NR_madvise 233
#define KF_MADV_WIPEONFORK 18
#define KF_MADV_KEEPONFORK 19
#define KF_NR_mincore 232
#define KF_NR_clone3 435
#define KF_NR_close_range 436

static u8 g_kf[KF_COUNT];              // 1: the kernel does it itself
static int g_kf_ready;                 // kf_init() has an answer
static int g_kf_probed;                // ...which it had to find out in this process (not read from the cache)
static int g_kf_probes_run;            // forks made (the test counts them)
static unsigned g_kf_force;            // AEMU64_KF_MISSING
static u64 g_kf_key;                   // the kernel build the answers are for

static int kf_missing(int f) { return g_kf_ready && !g_kf[f]; }
// the filter has to see writable shared file mappings only when a region's read-only mask is kept by us
static int kf_trap_mmap_w(void) { return kf_missing(KF_SEAL_FUTURE); }

// ---------------------------------------------------------------------------------------------------- probes
// Each returns 0 when the kernel does it. Run in a child: any signal means "no".

static long kf_map(u64 prot, u64 flags, long fd) { return S6(NR_mmap, 0, 4096, prot, flags, fd, 0); }

// F_SEAL_FUTURE_WRITE is accepted, a mapping made before it stays writable, a new writable shared mapping and write() are
// refused, and a read-only shared mapping still works. (An older seal, F_SEAL_WRITE, fails the first mapping with EBUSY and the
// last with EPERM: that is a kernel without it.)
static int kf_probe_seal(void) {
    long fd = S2(NR_memfd_create, "aemu-kfeat", 2 /*MFD_ALLOW_SEALING*/);
    if (fd < 0 || S2(NR_ftruncate, fd, 4096) < 0) return 1;
    long m = kf_map(3, 1, fd);
    if (m < 0 && m > -4096) return 1;
    if (S3(NR_fcntl, fd, 1033 /*F_ADD_SEALS*/, 0x10) != 0) return 1;
    *(volatile u8 *)m = 7;                                  // still writable: a fault here is a "no"
    long m2 = kf_map(3, 1, fd);
    if (!(m2 < 0 && m2 > -4096) || m2 != -1 /*EPERM*/) return 1;
    if (S3(NR_write, fd, "x", 1) != -1 /*EPERM*/) return 1;
    long m3 = kf_map(1, 1, fd);
    if (m3 < 0 && m3 > -4096) return 1;
    return *(volatile u8 *)m3 == 7 ? 0 : 1;
}
static int kf_probe_statx(void) { static u8 b[256]; return S5(291, -100, "/", 0, 0x7ff, b) == 0 ? 0 : 1; }
static int kf_probe_close_range(void) { return S3(436, 0x7ffffff0u, 0x7fffffffu, 0) == 0 ? 0 : 1; }
static int kf_probe_pidfd(void) {
    long fd = S2(434, S0(KF_NR_getpid), 0);
    if (fd < 0) return 1;
    S1(NR_close, fd);
    return 0;
}
static int kf_probe_membarrier(void) { return S3(283, 0 /*MEMBARRIER_CMD_QUERY*/, 0, 0) >= 0 ? 0 : 1; }
static int kf_probe_uffd(void) {
    long fd = S1(282, 02000000 | 1 /*O_CLOEXEC | UFFD_USER_MODE_ONLY*/);
    if (fd < 0) return 1;
    S1(NR_close, fd);
    return 0;
}
// MADV_WIPEONFORK is accepted and a forked child sees the page zeroed (a kernel before 4.14 answers EINVAL; a kernel that
// accepts it and does not wipe would hand bionic two processes with the same random state, which is no better than none)
static int kf_probe_wipeonfork(void) {
    long m = kf_map(3, 0x22 /*MAP_PRIVATE|MAP_ANONYMOUS*/, -1);
    if (m < 0 && m > -4096) return 1;
    *(volatile u8 *)m = 7;
    if (S3(KF_NR_madvise, m, 4096, KF_MADV_WIPEONFORK) != 0) return 1;
    long pid = S6(KF_NR_clone, 17 /*SIGCHLD*/, 0, 0, 0, 0, 0);
    if (pid < 0) return 1;
    if (pid == 0) S1(NR_exit_group, *(volatile u8 *)m == 0 ? 0 : 1);
    int st = -1; long w;
    do w = S4(KF_NR_wait4, pid, &st, 0, 0); while (w == -4 /*EINTR*/);
    if (w != pid || (st & 0x7f) != 0 || ((st >> 8) & 0xff) != 0) return 1;
    return *(volatile u8 *)m == 7 ? 0 : 1;                  // the parent keeps its own copy
}
// clone3 with a null argument: anything but ENOSYS (EFAULT, EINVAL...) means the call exists and is let through (a policy that answers ENOSYS
// for it counts as "missing": the guest would see the same answer, and the stand-in below is what it gets instead)
static int kf_probe_clone3(void) { return S2(KF_NR_clone3, 0, 0) == -38 /*ENOSYS*/ ? 1 : 0; }
static int (*const kf_probe_fn[KF_COUNT])(void) = { kf_probe_seal, kf_probe_statx, kf_probe_close_range, kf_probe_pidfd, kf_probe_membarrier, kf_probe_uffd, kf_probe_wipeonfork, kf_probe_clone3 };

// 1: does it, 0: does not (an exit code other than 0, or any signal: the phone's seccomp policy kills what it does not know)
static int kf_run_probe(int f) {
    g_kf_probes_run++;
    long pid = S6(KF_NR_clone, 17 /*SIGCHLD*/, 0, 0, 0, 0, 0);
    if (pid < 0) return 0;
    if (pid == 0) S1(NR_exit_group, kf_probe_fn[f]());
    int st = -1;
    long w;
    do w = S4(KF_NR_wait4, pid, &st, 0, 0); while (w == -4 /*EINTR*/);
    return w == pid && (st & 0x7f) == 0 && ((st >> 8) & 0xff) == 0;
}

// ---------------------------------------------------------------------------------------------------- the answers on disk
static void kf_path(char *out, const char *tail) {
    memcpy(out, g_root, g_rootlen);
    memcpy(out + g_rootlen, tail, slen(tail) + 1);
}
static u64 kf_build_key(void) {
    static char un[390];
    u64 h = 1469598103934665603ULL;
    if (S1(KF_NR_uname, un) != 0) return 0;
    for (int i = 130; i < 390; i++) { h ^= (u8)un[i]; h *= 1099511628211ULL; }     // release, version, machine
    return h ? h : 1;
}
static void kf_hex16(u64 v, char *o) { for (int i = 0; i < 16; i++) o[i] = "0123456789abcdef"[(v >> (60 - 4 * i)) & 15]; o[16] = 0; }
static u64 kf_unhex16(const char *s) {
    u64 v = 0;
    for (int i = 0; i < 16; i++) {
        char c = s[i]; int d = c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
        if (d < 0) return 0;
        v = v << 4 | (u64)d;
    }
    return v;
}

// <root>/dev/.aemu-kfeat:  "aemu-kfeat 1\nkey <16 hex>\n<name> <0|1>\n..."
static int kf_load(void) {
    char p[640], b[512];
    if (g_rootlen > 500) return 0;
    kf_path(p, "/dev/.aemu-kfeat");
    long fd = S4(NR_openat, -100, p, 02000000, 0);
    if (fd < 0) return 0;
    long n = S3(NR_read, fd, b, sizeof b - 1);
    S1(NR_close, fd);
    if (n <= 0) return 0;
    b[n] = 0;
    if (!pre(b, "aemu-kfeat 1\nkey ") || kf_unhex16(b + 17) != g_kf_key || b[33] != '\n') return 0;
    u8 got[KF_COUNT]; int seen = 0;
    for (const char *l = b + 34; *l; ) {
        for (int i = 0; i < KF_COUNT; i++) {
            u64 k = slen(kf_names[i]);
            if (pre(l, kf_names[i]) && l[k] == ' ' && (l[k + 1] == '0' || l[k + 1] == '1')) { got[i] = (u8)(l[k + 1] - '0'); seen |= 1 << i; }
        }
        while (*l && *l != '\n') l++;
        if (*l) l++;
    }
    if (seen != (1 << KF_COUNT) - 1) return 0;                  // a newer or older build of the list: ask again
    memcpy(g_kf, got, sizeof got);
    return 1;
}
static void kf_ashro_purge(void);
static void kf_store(void) {
    char p[640], t[660], b[512]; u64 o = 0;
    if (g_rootlen > 500) return;
    memcpy(b, "aemu-kfeat 1\nkey ", 17); o = 17; kf_hex16(g_kf_key, b + o); o += 16; b[o++] = '\n';
    for (int i = 0; i < KF_COUNT; i++) {
        u64 k = slen(kf_names[i]);
        memcpy(b + o, kf_names[i], k); o += k; b[o++] = ' '; b[o++] = (char)('0' + g_kf[i]); b[o++] = '\n';
    }
    kf_path(p, "/dev/.aemu-kfeat");
    memcpy(t, p, slen(p)); { char d[24]; char *s = utoa((u64)S0(KF_NR_getpid), d + sizeof d); memcpy(t + slen(p), ".", 1); memcpy(t + slen(p) + 1, s, slen(s) + 1); }
    long fd = S4(NR_openat, -100, t, 02001101 /*O_WRONLY|O_CREAT|O_TRUNC|O_CLOEXEC*/, 0600);
    if (fd < 0) return;
    long w = S3(NR_write, fd, b, o);
    S1(NR_close, fd);
    if (w == (long)o && S4(KF_NR_renameat, -100, t, -100, p) == 0) return;       // a half file is never the answer
    S3(NR_unlinkat, -100, t, 0);
}

// Reads the answers for this kernel, or finds them out (once per kernel build) and keeps them. force: AEMU64_KF_MISSING or 0.
static void kf_init(const char *force) {
    g_kf_force = 0;
    for (const char *s = force; s && *s; ) {
        for (int i = 0; i < KF_COUNT; i++) { u64 k = slen(kf_names[i]); if (pre(s, kf_names[i]) && (s[k] == ',' || !s[k])) g_kf_force |= 1u << i; }
        while (*s && *s != ',') s++;
        if (*s == ',') s++;
    }
    g_kf_key = kf_build_key();
    if (!g_kf_key || !kf_load()) {
        for (int i = 0; i < KF_COUNT; i++) g_kf[i] = (u8)kf_run_probe(i);
        g_kf_probed = 1;
        if (g_kf_key) { kf_ashro_purge(); kf_store(); }
    }
    for (int i = 0; i < KF_COUNT; i++) if (g_kf_force & (1u << i)) g_kf[i] = 0;
    g_kf_ready = 1;
    if (g_kf_probed || g_kf_force) {
        for (int i = 0; i < KF_COUNT; i++) {
            say("aemu64: kernel "); say(kf_names[i]);
            say(g_kf[i] ? ": native\n" : kf_standin[i] ? ": missing, stood in\n" : ": missing, left to the guest's own fallback\n");
        }
    }
}

// ---------------------------------------------------------------------------------------------------- ashmem: the read-only mask
// An ashmem region read-only is F_SEAL_FUTURE_WRITE on a memfd (Android's own ashmem-on-memfd does the same). Without the seal
// (before 5.1) there was only an fchmod, which the phone's SELinux refuses for an app's memfd, so the mask was never kept and
// system_server (17: ApplicationSharedMemory) and Chromium, which read it back, failed. Here the region has a name of its own,
// "aemu-ashmem.<16 hex>"; going read-only makes the file <root>/dev/.aemu-ashro/<16 hex>, which every process that holds the
// descriptor sees, and a new writable shared mapping of such a region is refused with EPERM like the ashmem driver does (the
// runner's filter hands those mappings to the handler only on a phone that needs this, see kf_trap_mmap_w()).
// What it does not do: mprotect(PROT_WRITE) of a mapping made before, which a sealed memfd refuses too.

static void kf_ashro_path(char *out, const char *ser) {
    kf_path(out, "/dev/.aemu-ashro/");
    memcpy(out + g_rootlen + 17, ser, 17);
}
static long kf_ashmem_create(u64 openflags) {
    int fl = ((openflags & 02000000) ? 1 : 0) | 2 /*MFD_ALLOW_SEALING*/;
    if (!kf_missing(KF_SEAL_FUTURE)) return S2(NR_memfd_create, "aemu-ashmem", fl);        // the kernel keeps the mask: as before
    static u64 ctr;
    u64 v = 0;
    if (S3(KF_NR_getrandom, &v, 8, 0) != 8) v = ((u64)S0(KF_NR_getpid) << 32) ^ (u64)(unsigned long)&v ^ ++ctr * 0x9e3779b97f4a7c15ULL;
    char nm[32];
    memcpy(nm, "aemu-ashmem.", 12); kf_hex16(v, nm + 12);
    return S2(NR_memfd_create, nm, fl);
}
// the serial of a region of ours (16 hex + NUL in out), 0 if the descriptor is not one
static int kf_ashmem_serial(int fd, char *out) {
    char p[40], t[80], d[24];
    memcpy(p, "/proc/self/fd/", 14);
    char *n = utoa((u64)fd, d + sizeof d); memcpy(p + 14, n, slen(n) + 1);
    long r = S4(NR_readlinkat, -100, p, t, sizeof t - 1);
    if (r < 19 + 16) return 0;
    t[r] = 0;
    if (!pre(t, "/memfd:aemu-ashmem.")) return 0;
    for (int i = 0; i < 16; i++) { char c = t[19 + i]; if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return 0; out[i] = c; }
    out[16] = 0;
    return 1;
}
// SET_PROT_MASK without PROT_WRITE. 0: done (never an error: the callers abort the process on one, as with the real driver)
static long kf_ashmem_set_ro(int fd) {
    char ser[17], p[700];
    static int said;
    if (g_rootlen > 500) return 0;
    if (!kf_ashmem_serial(fd, ser)) {
        if (!said++) say("aemu64: ashmem: read-only mask of a region without a serial, kept by nobody\n");
        return 0;
    }
    kf_path(p, "/dev/.aemu-ashro"); S3(NR_mkdirat, -100, p, 0700);
    kf_ashro_path(p, ser);
    long m = S4(NR_openat, -100, p, 02000101 /*O_WRONLY|O_CREAT|O_CLOEXEC*/, 0600);
    if (m >= 0) S1(NR_close, m);
    else if (!said++) { say("aemu64: ashmem: cannot keep the read-only mask, "); hex((u64)m); say("\n"); }
    return 0;
}
static int kf_ashmem_ro(int fd) {
    char ser[17], p[700];
    if (g_rootlen > 500 || !kf_ashmem_serial(fd, ser)) return 0;
    kf_ashro_path(p, ser);
    return S4(NR_faccessat, -100, p, 0, 0) == 0;
}
// mmap of the guest: -EPERM for a writable shared mapping of a read-only region, else 0 (go on)
static long kf_mmap_check(u64 prot, u64 flags, long fd) {
    if (!kf_missing(KF_SEAL_FUTURE) || !(prot & 2) || !(flags & 1) || (flags & 0x20) || (int)fd < 0) return 0;
    return kf_ashmem_ro((int)fd) ? -1 : 0;
}
// a new probe run means new regions are told apart from old ones by their serials; the old marks are of no use
static void kf_ashro_purge(void) {
    char p[640]; static char buf[2048];
    if (g_rootlen > 500) return;
    kf_path(p, "/dev/.aemu-ashro");
    long d = S4(NR_openat, -100, p, 02040000 /*O_DIRECTORY (arm64) | O_CLOEXEC*/, 0);
    if (d < 0) return;
    for (int guard = 0; guard < 64; guard++) {
        long n = S3(KF_NR_getdents64, d, buf, sizeof buf);
        if (n <= 0) break;
        for (long o = 0; o < n; ) {
            u16 len = *(u16 *)(buf + o + 16); const char *nm = buf + o + 19;
            if (nm[0] != '.' && slen(nm) == 16) { char q[700]; memcpy(q, p, slen(p)); q[slen(p)] = '/'; memcpy(q + slen(p) + 1, nm, 17); S3(NR_unlinkat, -100, q, 0); }
            o += len ? len : n;
        }
    }
    S1(NR_close, d);
}

// ---------------------------------------------------------------------------------------------------- madvise: MADV_WIPEONFORK
// Added for AEmulator Plus (2026-12-07). bionic's arc4random() (the guest's first use of it is in libc start-up) maps a
// state page and does madvise(page, len, MADV_WIPEONFORK); when that fails it logs
// "arc4random data MADV_WIPEONFORK failed: Invalid argument" and aborts, so on a phone whose kernel predates 4.14 (3.18, 4.4, 4.9)
// linkerconfig, servicemanager, zygote ... all died with signal 6 before they did anything. bionic's own fork detection is an
// empty function (_rs_forkdetect: "not needed thanks to MADV_WIPEONFORK"), so answering "ok" alone would leave a forked child with
// its parent's random stream. Therefore, on a phone that needs it (kf_missing(KF_WIPEONFORK)):
//   - madvise advice 18 / 19 go to the handler, which keeps the ranges (kf_madvise_wipe, a table of KF_WIPE_MAX);
//   - a fork-style clone (no CLONE_VM: fork, not a thread, not vfork/posix_spawn) goes to the handler (kf_fork), which makes the
//     call and zeroes the ranges in the child, as the kernel does. mincore() first: a range that was unmapped since is left alone.
// What it does not do: a range that was unmapped and mapped again at the same address by something else before a fork would be
// zeroed (nothing known does that: bionic never unmaps its page). The table dies with the image, as exec re-launches the runner.
#define KF_WIPE_MAX 64
static struct { u64 lo, hi; } g_kf_wipe[KF_WIPE_MAX];
static int g_kf_wipe_n;

// 1: the call is ours to answer (the filter and the handler agree on this)
static int kf_madvise_standin(u64 advice) { return kf_missing(KF_WIPEONFORK) && (advice == KF_MADV_WIPEONFORK || advice == KF_MADV_KEEPONFORK); }

static void kf_wipe_sub(u64 lo, u64 hi) {
    for (int i = 0; i < g_kf_wipe_n; i++) {
        u64 a = g_kf_wipe[i].lo, b = g_kf_wipe[i].hi;
        if (b <= lo || a >= hi) continue;
        if (a >= lo && b <= hi) { g_kf_wipe[i--] = g_kf_wipe[--g_kf_wipe_n]; continue; }
        if (a < lo && b > hi) {                                     // a hole in the middle: two pieces
            g_kf_wipe[i].hi = lo;
            if (g_kf_wipe_n < KF_WIPE_MAX) { g_kf_wipe[g_kf_wipe_n].lo = hi; g_kf_wipe[g_kf_wipe_n].hi = b; g_kf_wipe_n++; }
        } else if (a < lo) g_kf_wipe[i].hi = lo;
        else g_kf_wipe[i].lo = hi;
    }
}
// madvise(addr, len, 18 or 19). 0 or -errno, as the kernel would answer
static long kf_madvise_wipe(u64 addr, u64 len, u64 advice) {
    if (addr & 4095) return -22 /*EINVAL*/;
    if (!len) return 0;
    u64 hi = addr + ((len + 4095) & ~4095UL);
    if (hi < addr) return -12 /*ENOMEM*/;
    kf_wipe_sub(addr, hi);                                          // (a range is never in the table twice)
    if (advice == KF_MADV_KEEPONFORK) return 0;
    if (g_kf_wipe_n >= KF_WIPE_MAX) return -12 /*ENOMEM*/;
    g_kf_wipe[g_kf_wipe_n].lo = addr; g_kf_wipe[g_kf_wipe_n].hi = hi; g_kf_wipe_n++;
    return 0;
}
// in the child, right after the clone
static void kf_wipe_child(void) {
    for (int i = 0; i < g_kf_wipe_n; i++)
        for (u64 pg = g_kf_wipe[i].lo; pg < g_kf_wipe[i].hi; pg += 4096) {
            u8 vec[8];
            if (S3(KF_NR_mincore, pg, 4096, vec) == 0) memset((void *)pg, 0, 4096);
        }
}
// A fork-style clone (flags without CLONE_VM, no new stack: the child goes on in the same frames, which the handler returns through).
// 0 in the child, the pid in the parent, -errno
static long kf_fork(long flags, long stack, long ptid, long tls, long ctid) {
    if (stack) return -22 /*EINVAL*/;
    long r = S6(KF_NR_clone, flags, 0, ptid, tls, ctid, 0);
    if (r == 0 && g_kf_wipe_n) kf_wipe_child();
    return r;
}
// 1: a clone with these flags is ours (the filter lets CLONE_VM ones through: threads, vfork, posix_spawn)
static int kf_fork_standin(u64 flags) { return kf_missing(KF_WIPEONFORK) && !(flags & 0x100 /*CLONE_VM*/); }

// ---------------------------------------------------------------------------------------------------- clone3
// Added for AEmulator Plus (2026-12-07). clone3 came with 5.3 (and some app policies answer ENOSYS for it on newer kernels too). bionic's
// public clone3() calls it with no fallback. Here, on a phone where the probe says ENOSYS: the call that is a plain fork (the same
// stack, no CLONE_VM) is made with clone(), through kf_fork() so that wiped ranges are zeroed. Everything else - a new stack or a thread
// (the child could not go on in the handler's frames), CLONE_PIDFD, CLONE_INTO_CGROUP, CLONE_CLEAR_SIGHAND, set_tid - answers ENOSYS,
// which is what the guest got before and what a caller of clone3 has to be ready for.
struct kf_clone_args { u64 flags, pidfd, child_tid, parent_tid, exit_signal, stack, stack_size, tls; };    // CLONE_ARGS_SIZE_VER0 (64)
static int kf_clone3_standin(void) { return kf_missing(KF_CLONE3); }
static long kf_clone3(const void *p, u64 size) {
    if (!p) return -14 /*EFAULT*/;
    if (size < sizeof(struct kf_clone_args)) return -22 /*EINVAL*/;
    if (size > 4096) return -7 /*E2BIG*/;
    const struct kf_clone_args *c = (const struct kf_clone_args *)p;
    for (u64 i = sizeof *c; i < size; i++) if (((const u8 *)p)[i]) return -38 /*ENOSYS*/;     // set_tid, set_tid_size, cgroup
    if (c->exit_signal > 0xff || (c->flags & 0xff)) return -22 /*EINVAL*/;
    if ((c->flags >> 32) || (c->flags & (0x100 /*VM*/ | 0x1000 /*PIDFD*/)) || c->stack || c->stack_size) return -38 /*ENOSYS*/;
    return kf_fork((long)(c->flags | c->exit_signal), 0, (long)c->parent_tid, (long)c->tls, (long)c->child_tid);
}

// ---------------------------------------------------------------------------------------------------- close_range
// Added for AEmulator Plus (2026-12-07). posix_spawn(POSIX_SPAWN_CLOEXEC_DEFAULT) does close_range(3, ~0U, CLOSE_RANGE_CLOEXEC) in the
// child and _exit(127)s when it fails (bionic spawn.cpp), which is what a kernel before 5.11 (5.9 for the plain close) answers. The
// descriptors are listed from /proc/self/fd (a loop over every possible number would be 64 K calls) and each one gets close-on-exec set,
// or is closed through `one` (the runner's own close handler: it keeps tables of its own for binder, netlink, ashmem... descriptors).
// CLOSE_RANGE_UNSHARE is not done (unshare(CLONE_FILES) is something the runner never lets through): the table stays shared.
static long kf_close_range(u64 first, u64 last, u64 flags, long (*one)(int fd, void *ctx), void *ctx) {
    if ((flags & ~6UL) || first > last) return -22 /*EINVAL*/;
    long d = S4(NR_openat, -100, "/proc/self/fd", 02040000 /*O_DIRECTORY|O_CLOEXEC*/, 0);
    u64 cap = last < 4095 ? last : 4095;
    if (d < 0) {                                                    // no /proc: the low descriptors, which is where they are
        for (u64 fd = first; fd <= cap; fd++) {
            if (flags & 4) { long f = S2(NR_fcntl, fd, 1 /*F_GETFD*/); if (f >= 0) S3(NR_fcntl, fd, 2 /*F_SETFD*/, f | 1); }
            else if (S2(NR_fcntl, fd, 1) >= 0) one((int)fd, ctx);
        }
        return 0;
    }
    u64 buf[128];
    for (int guard = 0; guard < 4096; guard++) {
        long n = S3(KF_NR_getdents64, d, buf, sizeof buf);
        if (n <= 0) break;
        for (long o = 0; o < n; ) {
            const char *b = (const char *)buf;
            u16 len = *(const u16 *)(b + o + 16); const char *nm = b + o + 19;
            u64 fd = 0; int ok = nm[0] >= '0' && nm[0] <= '9';
            for (const char *q = nm; ok && *q; q++) { if (*q < '0' || *q > '9') ok = 0; else fd = fd * 10 + (u64)(*q - '0'); }
            if (ok && fd >= first && fd <= last && fd != (u64)d) {
                if (flags & 4) { long f = S2(NR_fcntl, fd, 1 /*F_GETFD*/); if (f >= 0) S3(NR_fcntl, fd, 2 /*F_SETFD*/, f | 1); }
                else one((int)fd, ctx);
            }
            o += len ? len : n;
        }
    }
    S1(NR_close, d);
    return 0;
}
static int kf_close_range_standin(void) { return kf_missing(KF_CLOSE_RANGE); }

// ---------------------------------------------------------------------------------------------------- the guest's release string
// What uname() shows the guest. Android's own gates read the release string (17's netd aborts on one below 5.4, ART and the
// network modules choose by it), so a phone whose kernel is older than the one the release was built for is shown a release of
// the Android common kernel of that release: KF_FLOOR, defined by each run64.c (12-13: 4.19.100-master, 14-15: 5.4.100-master,
// 16: 5.10.100-master, 17: 6.1.100-master). Only a release lower than that is replaced; an equal or newer one is never touched.
// The settings spoofer (AEMU64 gets it as QEMU_UNAME when any kernel setting is filled in) always wins: it is shown as it is,
// whatever the phone's kernel is. Whether a capability is there is not decided by this string, see the probes above.
#ifndef KF_FLOOR
#define KF_FLOOR "5.4.100-master"
#endif
static char g_kf_custom[65];
static void kf_set_custom(const char *s) {
    u64 n = 0;
    while (s && s[n] && n < sizeof g_kf_custom - 1) { g_kf_custom[n] = s[n]; n++; }
    g_kf_custom[n] = 0;
}
static u32 kf_kver(const char *s) {
    u32 v[3] = { 0, 0, 0 }; int n = 0;
    while (n < 3 && *s >= '0' && *s <= '9') {
        u64 x = 0; while (*s >= '0' && *s <= '9') x = x * 10 + (u64)(*s++ - '0');
        v[n++] = (u32)x;
        if (*s != '.') break;
        s++;
    }
    return n >= 2 ? (v[0] << 24) + (v[1] << 16) + v[2] : 0;
}
// rel: the release field of a utsname (65 bytes). 1: rewritten
static int kf_release_floor(char *rel) {
    if (g_kf_custom[0]) { memcpy(rel, g_kf_custom, slen(g_kf_custom) + 1); return 1; }
    u32 kv = kf_kver(rel);
    if (!kv || kv >= kf_kver(KF_FLOOR)) return 0;
    memcpy(rel, KF_FLOOR, slen(KF_FLOOR) + 1);
    return 1;
}

#endif
