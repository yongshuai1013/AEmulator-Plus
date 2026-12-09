// aemu64 — runs the firmware's own arm64 programs natively on an arm64 phone.
//
//   aemu64 <argv0> <guest program> [args…]        AEMU64_ROOT=<image root>
//
// The guest keeps its own linker and bionic. A seccomp filter traps the calls that must see the guest's world
// (paths, ids, ashmem, exec) into the SIGSYS handler below, which redirects them under the image root. Syscalls
// made from this image (linked at IMAGE_BASE) pass the filter, so the handler talks to the kernel directly.
// No libc: the guest owns the thread pointer.

typedef unsigned long u64;
typedef long i64;
typedef unsigned int u32;
typedef unsigned short u16;
typedef unsigned char u8;

#define IMAGE_HI 0x20u            /* IMAGE_BASE >> 32, see build.sh */
#define IMAGE_SPAN 0x00400000u

long sc(long nr, long a, long b, long c, long d, long e, long f);
void enter_guest(void *entry, void *sp) __attribute__((noreturn));
#define S0(n) sc(n, 0, 0, 0, 0, 0, 0)
#define S1(n, a) sc(n, (long)(a), 0, 0, 0, 0, 0)
#define S2(n, a, b) sc(n, (long)(a), (long)(b), 0, 0, 0, 0)
#define S3(n, a, b, c) sc(n, (long)(a), (long)(b), (long)(c), 0, 0, 0)
#define S4(n, a, b, c, d) sc(n, (long)(a), (long)(b), (long)(c), (long)(d), 0, 0)
#define S5(n, a, b, c, d, e) sc(n, (long)(a), (long)(b), (long)(c), (long)(d), (long)(e), 0)
#define S6(n, a, b, c, d, e, f) sc(n, (long)(a), (long)(b), (long)(c), (long)(d), (long)(e), (long)(f))

enum {
    NR_setxattr = 5, NR_lsetxattr = 6, NR_getxattr = 8, NR_lgetxattr = 9, NR_listxattr = 11, NR_llistxattr = 12,
    NR_removexattr = 14, NR_lremovexattr = 15, NR_getcwd = 17, NR_dup = 23, NR_dup3 = 24, NR_fcntl = 25,
    NR_inotify_add_watch = 27, NR_ioctl = 29,
    NR_mknodat = 33, NR_mkdirat = 34, NR_unlinkat = 35, NR_symlinkat = 36, NR_linkat = 37, NR_renameat = 38,
    NR_umount2 = 39, NR_mount = 40, NR_statfs = 43, NR_truncate = 45, NR_ftruncate = 46, NR_faccessat = 48,
    NR_chdir = 49, NR_chroot = 51, NR_fchmod = 52, NR_fchmodat = 53, NR_fchownat = 54, NR_fchown = 55, NR_openat = 56, NR_close = 57,
    NR_lseek = 62, NR_read = 63, NR_write = 64, NR_writev = 66, NR_pread64 = 67, NR_pwrite64 = 68, NR_readlinkat = 78, NR_newfstatat = 79, NR_fstat = 80,
    NR_timerfd_create = 85, NR_utimensat = 88, NR_capget = 90, NR_capset = 91, NR_exit_group = 94, NR_unshare = 97,
    NR_sched_yield = 124, NR_rt_sigaction = 134, NR_rt_sigprocmask = 135, NR_reboot = 142,
    NR_setregid = 143, NR_setgid = 144, NR_setreuid = 145, NR_setuid = 146, NR_setresuid = 147, NR_getresuid = 148,
    NR_setresgid = 149, NR_getresgid = 150, NR_setfsuid = 151, NR_setfsgid = 152, NR_getgroups = 158, NR_setgroups = 159,
    NR_seccomp = 277,
    NR_prctl = 167, NR_getpid = 172, NR_getuid = 174, NR_geteuid = 175, NR_getgid = 176, NR_getegid = 177, NR_gettid = 178,
    NR_socket = 198, NR_socketpair = 199, NR_bind = 200, NR_listen = 201, NR_connect = 203, NR_getsockname = 204, NR_getpeername = 205, NR_sendto = 206, NR_setsockopt = 208, NR_getsockopt = 209,
    NR_shutdown = 210, NR_sendmsg = 211, NR_recvmsg = 212, NR_munmap = 215, NR_execve = 221, NR_mmap = 222, NR_mprotect = 226,
    NR_renameat2 = 276, NR_memfd_create = 279, NR_statx = 291, NR_faccessat2 = 439,
};

// A ring buffer map of the eBPF stand-in (bpf(), OBJ_GET): the data area, and the size of the file that maps it - the
// consumer page, the producer page and the data twice over, which is how it is mapped
#define RB_DATA 0x40000UL
#define RB_FILE (2 * 4096UL + 2 * RB_DATA)

#define AT_FDCWD (-100)
#define ENOENT 2
#define ENOEXEC 8
#define ENOMEM 12
#define EFAULT 14
#define EINVAL 22
#define ENAMETOOLONG 36
#define ENOSYS 38
#define PATH_MAX 4096
#define SIGSYS 31
#define SYSBIT (1UL << (SIGSYS - 1))

static u64 slen(const char *s) { u64 n = 0; while (s[n]) n++; return n; }
static int seq(const char *a, const char *b) { while (*a && *a == *b) a++, b++; return *a == *b; }
static int pre(const char *s, const char *p) { while (*p) if (*s++ != *p++) return 0; return 1; }
void *memcpy(void *d, const void *s, u64 n) { u8 *a = d; const u8 *b = s; while (n--) *a++ = *b++; return d; }
void *memset(void *d, int c, u64 n) { u8 *a = d; while (n--) *a++ = (u8)c; return d; }
void *memmove(void *d, const void *s, u64 n) {
    u8 *a = d; const u8 *b = s;
    if (a < b) while (n--) *a++ = *b++; else while (n--) a[n] = b[n];
    return d;
}
static int g_sayfd = -1;          // crash reports also go to <root>/dev/aemu_crash.log
static void say(const char *s) { S3(NR_write, 2, s, slen(s)); if (g_sayfd >= 0) S3(NR_write, g_sayfd, s, slen(s)); }
static void hex(u64 v) { char b[19] = "0x"; for (int i = 0; i < 16; i++) b[2 + i] = "0123456789abcdef"[(v >> (60 - 4 * i)) & 15]; b[18] = 0; say(b); }
struct sigctx { u64 fault; u64 regs[31]; u64 sp, pc, pstate; };
static void where(u64 addr);
static void die(const char *a, const char *b) { say("aemu64: "); say(a); say(b); say("\n"); S1(NR_exit_group, 127); for (;;); }
static u64 atou(const char *s) { u64 v = 0; while (*s >= '0' && *s <= '9') v = v * 10 + (u64)(*s++ - '0'); return v; }
static char *utoa(u64 v, char *end) { *--end = 0; do *--end = (char)('0' + v % 10); while (v /= 10); return end; }

// ---------------------------------------------------------------------------------------------------- state

static char g_root[512];        // image root on the host, no trailing slash
static u64 g_rootlen;
static char g_self[512];        // this program
static char g_props[512];       // host file behind /dev/__properties__
static char g_exe[PATH_MAX];    // guest view of the running program
static int g_selinux;           // this program is shown a (permissive) SELinux: see /sys/fs/selinux/status
static int g_uid, g_gid;        // the ids the guest believes it has (the effective ones)
// Added for AEmulator Plus (2026-11-28): the emulated TUN hub's socket (AEMU64_TUND), see tunemu.h. Empty: no emulated TUN.
#define TUN_SOCK_DECLARED
static char g_tunsock[108];
static char g_tunflag[300];      // AEMU64_TUNFLAG: while this host file exists, the guest's connections go through the tunnel (tunemu.h)
static char g_tunexempt[80];     // AEMU64_TUNEXEMPT: guest uids whose sockets are never captured
static int g_ruid, g_rgid;      // ...and its real ones
static u32 g_real_uid;
static char g_qemu[512];        // translator for the firmware's 32-bit programs (AEMU64_QEMU): qemu-arm, or qemu-i386 for an x86 firmware
static char g_qemu64[512];      // translator for the 64-bit programs of a firmware that is not arm64 (AEMU64_QEMU64): qemu-x86_64
static int g_xlate64;           // this process is that translator running a 64-bit x86 program (g_is32 is set as well: it is a translator process)
static int g_xlate_x86;          // Added for AEmulator Plus (2026-11-14): this process is a translator running an x86 / x86-64 program (qemu-i386 or qemu-x86_64)
static int g_crash;
static u64 g_logdev, g_logino;      // the service log on descriptor 2 (a file or a pipe to the app)
static int g_logpipe;
static u64 g_inino;                 // ...and the pipe on descriptor 0
static char g_sd[512]; static u64 g_sdlen;   // the shared card folder on the phone (AEMU64_SDCARD)
static int g_is32;                // this process is qemu-arm running a 32-bit program
static void (*g_fatal[32])(int, void *, void *);
static void fatal_relay(int sig, void *info, void *uc);
// qemu-arm's signal handler blocks every signal in the context it returns to (until the guest's handler is
// entered); with SIGSYS blocked the next trapped call would kill the process, so that bit is taken back out.
static void (*g_h32[65])(int, void *, void *);
static void relay32(int sig, void *info, void *uc) {
    void (*h)(int, void *, void *) = g_h32[sig];
    if ((unsigned long)h > 1) h(sig, info, uc);
    *(unsigned long *)((char *)uc + 40) &= ~(1UL << 30);    // uc_sigmask, SIGSYS
}
// The image has the engine's 32-bit SwiftShader (system/lib/egl): 32-bit programs then have GLES 2 like the 64-bit
// ones (WebView, a vendor browser on its own Chromium), and nothing is hidden from them.
static int gles2_for_32(void) {
    static int known = -1;
    if (known < 0) {
        static char p[600];
        memcpy(p, g_root, g_rootlen); memcpy(p + g_rootlen, "/system/lib/egl/libGLESv2_swiftshader.so", 41);
        known = S4(NR_faccessat, AT_FDCWD, p, 0, 0) == 0;
    }
    return known;
}
static int is_fatal(long sig) { return sig == 11 || sig == 7 || sig == 4 || sig == 6 || sig == 8; }            // AEMU64_CRASH: report fatal signals ourselves

// ---------------------------------------------------------------------------------------------------- paths

// Lexically normalises an absolute guest path into out (no "//", ".", ".."), so it cannot climb out of the root.
static int norm(const char *p, char *out, u64 cap) {
    u64 o = 0;
    while (*p) {
        while (*p == '/') p++;
        if (!*p) break;
        const char *e = p; while (*e && *e != '/') e++;
        u64 n = (u64)(e - p);
        if (n == 1 && p[0] == '.') { p = e; continue; }
        if (n == 2 && p[0] == '.' && p[1] == '.') { while (o && out[--o] != '/'); p = e; continue; }
        if (o + n + 2 > cap) return -ENAMETOOLONG;
        out[o++] = '/'; memcpy(out + o, p, n); o += n; p = e;
    }
    if (!o) out[o++] = '/';
    out[o] = 0;
    return 0;
}

static int host_dev(const char *n) {
    static const char *const pass[] = { "null", "zero", "full", "random", "urandom", "tty", "ptmx", 0 };
    for (int i = 0; pass[i]; i++) if (seq(n, pass[i])) return 1;
    return pre(n, "pts/") || seq(n, "pts");
}

// Guest path → host path. Relative paths stay as they are (the working directory is already inside the root).
// Returns the path to use, or 0 with *err set.
// 10+: libc, libm, libdl and libdl_android are links into the runtime APEX (/apex/com.android.runtime/lib64/bionic/); with
// the APEX not in place (an absolute link target resolves on the phone, not in the image) the link dangles and every program
// without a linker config died with 'library "libc.so" not found'. The real copies of those four are in
// /system/lib[64]/bootstrap/ (hwasan builds: .../bootstrap/hwasan/): when the asked file does not resolve, the bootstrap one
// stands in. A plain request never gets the hwasan build, an hwasan request never the plain one.
static void bootstrap_lib(char *buf, char *n) {
    static const char *const dirs[] = { "/system/lib64", "/system/lib", "/apex/com.android.runtime/lib64/bionic",
                                        "/apex/com.android.runtime/lib/bionic", 0 };
    static const char *const names[] = { "libc.so", "libm.so", "libdl.so", "libdl_android.so", 0 };
    u64 len = slen(n);
    if (len >= 160 || (!pre(n, "/system/lib") && !pre(n, "/apex/com.android.runtime/lib"))) return;
    u64 sl = len; while (sl && n[sl - 1] != '/') sl--;              // n[sl..] is the file name, n[..sl-1] its directory
    if (sl < 2) return;
    int ok = 0;
    for (int i = 0; names[i]; i++) if (seq(n + sl, names[i])) ok = 1;
    if (!ok) return;
    char dir[160]; memcpy(dir, n, sl - 1); dir[sl - 1] = 0;         // without the trailing slash
    int hw = 0; u64 dl = sl - 1;
    if (dl > 7 && seq(dir + dl - 7, "/hwasan")) { hw = 1; dir[dl - 7] = 0; }
    int d = -1;
    for (int i = 0; dirs[i]; i++) if (seq(dir, dirs[i])) d = i;
    if (d < 0) return;
    memcpy(buf, g_root, g_rootlen);
    if (S4(NR_faccessat, AT_FDCWD, buf, 0, 0) == 0) return;         // resolves on its own
    char orig[160]; memcpy(orig, n, len + 1);
    const char *bd = (d == 0 || d == 2) ? "/system/lib64/bootstrap" : "/system/lib/bootstrap";
    u64 bl = slen(bd);
    memcpy(n, bd, bl); u64 o = bl;
    if (hw) { memcpy(n + o, "/hwasan", 8); o += 7; }
    n[o++] = '/';
    memcpy(n + o, orig + sl, slen(orig + sl) + 1);
    if (S4(NR_faccessat, AT_FDCWD, buf, 0, 0) != 0) memcpy(n, orig, len + 1);   // no such bootstrap copy: leave the request alone
}

// Added for AEmulator Plus (2026-11-21): mounts and device nodes, see vmount.h. rw = 0 translates without the mount table.
static int g_vm;                                            // <root>/dev/.aemu-vmount exists: this VM has real mounts
static void vm_rewrite(char *n, u64 cap);
static const char *xl_x(const char *p, char *buf, int *err, int rw);
static const char *xl(const char *p, char *buf, int *err) { return xl_x(p, buf, err, 1); }
static const char *xl_x(const char *p, char *buf, int *err, int rw) {
    if (!p) return p;
    if (p[0] != '/') return p;
    char *n = buf + g_rootlen;              // normalised straight into its place after the root
    if ((*err = norm(p, n, PATH_MAX - g_rootlen))) return 0;
    if (rw && g_vm) vm_rewrite(n, PATH_MAX - g_rootlen);       // what is mounted at this path (vmount.h)
    if ((pre(n, "/proc") && (n[5] == '/' || !n[5])) || (pre(n, "/sys") && (n[4] == '/' || !n[4]))) {
        // the image's own files win (fake sysfs, /proc/mounts); the rest is the phone's. No SELinux for the guest,
        // and none of the phone's suspend controls (reading its wakeup_count blocks the guest's power manager).
        // under qemu-arm the process has the translator's own helper thread; zygote waits before every fork until
        // /proc/self/task lists one thread, so 32-bit programs see a list of one
        if (g_is32 && n[5] == '/') {
            const char *q = n + 6; u64 pid = 0;
            if (pre(q, "self")) q += 4; else { while (*q >= '0' && *q <= '9') pid = pid * 10 + (u64)(*q++ - '0'); if (pid != (u64)S0(172 /* getpid */)) q = ""; }
            if (seq(q, "/task")) memcpy(n, "/proc/.one", 11);
        }
        memcpy(buf, g_root, g_rootlen);
        // (14: zygote takes a refused mkdir of a process's cgroup directory for fatal; the directories are the image's)
        if (pre(n, "/sys/fs/selinux") || pre(n, "/sys/power") || pre(n, "/sys/fs/cgroup") || S4(NR_faccessat, AT_FDCWD, buf, 0, 0) == 0) return buf;
        return p;
    }
    // translated code is slow: the 32-bit zygote starts without its minutes of class preloading
    if (g_is32 && seq(n, "/system/etc/preloaded-classes")) memcpy(n, "/proc/.task1/none", 18);
    if (pre(n, "/dev/") && host_dev(n + 5)) return p;
    if (g_props[0] && seq(n, "/dev/__properties__")) return g_props;
    if (pre(n, g_root) && (n[g_rootlen] == '/' || !n[g_rootlen])) return p;   // already a host path (our own argv)
    if (g_sdlen) {
        // the guest's card: plain directories for it, the shared folder of the phone underneath
        // Modified for AEmulator Plus (2026-11-11): /storage/sdcard is one more mirror of the shared folder (the path an APK
        // installer / file picker of the guest hands to `pm install`; /storage/sdcard0 alone was not enough)
        static const char *const sd[] = { "/storage/emulated/0", "/storage/emulated/legacy", "/storage/self/primary", "/sdcard",
                                          "/mnt/sdcard", "/mnt/user/0/primary", "/mnt/shell/emulated/0", "/storage/sdcard0", "/storage/sdcard", 0 };
        for (int i = 0; sd[i]; i++) {
            u64 l = slen(sd[i]);
            if (!pre(n, sd[i]) || (n[l] != '/' && n[l])) continue;
            u64 rest = slen(n + l);
            if (g_sdlen + rest + 1 > 3 * PATH_MAX - PATH_MAX) break;
            memmove(buf + g_sdlen, n + l, rest + 1);
            memcpy(buf, g_sd, g_sdlen);
            return buf;
        }
    }
    bootstrap_lib(buf, n);
    memcpy(buf, g_root, g_rootlen);
    if (!n[1]) n[0] = 0;
    return buf;
}

// host path → guest path, in place
static void unxl(char *p) {
    if (g_sdlen && pre(p, g_sd) && (p[g_sdlen] == '/' || !p[g_sdlen])) {
        static const char g[] = "/storage/emulated/0";
        u64 rest = slen(p + g_sdlen);
        memmove(p + sizeof g - 1, p + g_sdlen, rest + 1);
        memcpy(p, g, sizeof g - 1);
        return;
    }
    if (!pre(p, g_root)) return;
    if (!p[g_rootlen]) { p[0] = '/'; p[1] = 0; return; }
    if (p[g_rootlen] == '/') memmove(p, p + g_rootlen, slen(p + g_rootlen) + 1);
}

// ---------------------------------------------------------------------------------------------------- stat

struct kstat {
    u64 st_dev, st_ino; u32 st_mode, st_nlink, st_uid, st_gid; u64 st_rdev, __pad1; i64 st_size;
    int st_blksize, __pad2; i64 st_blocks; i64 at, atn, mt, mtn, ct, ctn; u32 __u4, __u5;
};

// files of the image belong to the app's uid; the guest expects its own system to belong to root
static void fake_owner(struct kstat *st) {
    if (st->st_uid == g_real_uid) st->st_uid = 0;
    if (st->st_gid == g_real_uid) st->st_gid = 0;
    if ((st->st_mode & 0170000) != 0120000 && !(st->st_mode & 0077) && (st->st_mode & 0170000) != 0020000) {
        // the importer keeps everything 0700/0600: show the usual world-readable modes
        st->st_mode |= ((st->st_mode & 0500) >> 3) | ((st->st_mode & 0500) >> 6);
    }
}

// ---------------------------------------------------------------------------------------------------- ashmem

#define ASHMEM_MAGIC 0x77
#define F_ADD_SEALS 1033
#define F_GET_SEALS 1034
#define F_SEAL_WRITE 0x0008
#define F_SEAL_FUTURE_WRITE 0x0010
// Added for AEmulator Plus (2026-12-07): what the phone kernel can really do, found by trying (kfeat.h)
#define KF_FLOOR "6.1.100-master"       // the release a phone with an older kernel is shown (kfeat.h)
#include "../kfeat.h"
// (16: libcutils opens only /dev/ashmem<boot id>, so the device is known by the start of its name)
// an ashmem region is a memfd of ours; it may have come from another process, so it is recognised by its name
// A guest program may put a filter of its own over ours (the sandbox of Chromium's renderer processes), and the
// calls made here pass through it as well (readlinkat: EPERM there, and libcutils then took our region for
// something else, closed it, and the renderer asked again for ever). A region this process made is therefore known
// by its descriptor, without a call (g_ashfd). One that came from another process still needs the name; a mark on
// the region itself is not possible (fchmod of a memfd: EACCES on the phone). A refusal is said once per process.
static unsigned char g_ashfd[1024];
static int g_ashsaid;
static void ash_note(int bit, const char *what, long r) {
    if (g_ashsaid & bit) return;
    g_ashsaid |= bit;
    say("aemu64: ashmem: "); say(what); say(" refused, "); hex((u64)r); say("\n");
}
static long ashmem_open(u64 flags) {
    long fd = kf_ashmem_create(flags);
    if (fd < 0) { ash_note(1, "memfd_create", fd); return fd; }
    if (fd < (long)sizeof g_ashfd) g_ashfd[fd] = 1;
    return fd;
}
static int is_ashmem_fd(int fd) {
    char p[40], t[32], d[24];
    if (fd >= 0 && fd < (int)sizeof g_ashfd && g_ashfd[fd]) return 1;
    memcpy(p, "/proc/self/fd/", 14);
    char *n = utoa((u64)fd, d + sizeof d); memcpy(p + 14, n, slen(n) + 1);
    long r = S4(NR_readlinkat, AT_FDCWD, p, t, sizeof t - 1);
    if (r < 0) ash_note(4, "readlinkat", r);
    if (r < 18) return 0;
    t[r] = 0;
    return pre(t, "/memfd:aemu-ashmem");
}

static long ashmem_ioctl(int fd, u32 cmd, u64 arg) {
    switch (cmd & 0xff) {
    case 1: return 0;                                               // SET_NAME
    case 2: if (arg) *(char *)arg = 0; return 0;                    // GET_NAME
    case 3: return S2(NR_ftruncate, fd, arg);                       // SET_SIZE
    case 4: { struct kstat st; long r = S2(NR_fstat, fd, &st); return r < 0 ? r : st.st_size; } // GET_SIZE
    // The protection mask of a region is its write bit, kept in the memfd's inode so that it is shared by every process
    // holding the region and travels with the descriptor over binder: Chromium makes a region read-only and checks that
    // it reads back so, and system_server does the same to ApplicationSharedMemory (Android 17, in
    // ActivityManagerService's constructor). The seal is F_SEAL_FUTURE_WRITE (Linux 5.1+): mappings made before stay
    // writable, new writable mappings and write() are refused, exactly what libcutils' own memfd ashmem does.
    // This used to be an fchmod of the memfd. The phone's SELinux policy may refuse that (EACCES: setattr on the
    // app's tmpfs memfd), ashmem_set_prot_region then failed, and system_server died with "Failed to
    // ashmem_set_prot_region: Permission denied" on those boots. Narrowing the mask never fails here, as with the real
    // driver: the callers abort the process on an error. Only a host kernel without the seal falls back to fchmod
    // (owner write bit, best effort), and the mask is then merely advisory if that is refused too. The engine's own
    // fstat sees the real mode, not the S_IFCHR|0666 that the guest-facing fstat handler fakes.
    case 5: { if ((u32)arg & 2 /*PROT_WRITE*/) return 0;                    // write stays allowed: nothing to take away
              if (kf_missing(KF_SEAL_FUTURE)) return kf_ashmem_set_ro(fd);      // no seal on this kernel: the mask is kept here (kfeat.h)
              long r = S3(NR_fcntl, fd, F_ADD_SEALS, F_SEAL_FUTURE_WRITE);
              if (r == 0 || r == -9 /*EBADF*/) return r;
              ash_note(8, "F_SEAL_FUTURE_WRITE", r);
              struct kstat st;
              if (S2(NR_fstat, fd, &st) == 0) {
                  long r2 = S2(NR_fchmod, fd, (st.st_mode & 07777 & ~0200u));
                  if (r2 < 0) ash_note(16, "fchmod", r2);
              }
              return 0; }                                                    // SET_PROT_MASK
    case 6: { if (kf_missing(KF_SEAL_FUTURE)) return kf_ashmem_ro(fd) ? 5 : 7;
              long s = S2(NR_fcntl, fd, F_GET_SEALS);
              if (s == -9 /*EBADF*/) return s;
              if (s > 0 && (s & (F_SEAL_WRITE | F_SEAL_FUTURE_WRITE))) return 5;       // PROT_READ|PROT_EXEC
              struct kstat st;
              if (S2(NR_fstat, fd, &st) == 0 && !(st.st_mode & 0200)) return 5;        // the fchmod fallback above
              return 7; }                                                    // GET_PROT_MASK (PROT_READ|WRITE|EXEC)
    case 7: return 0;                                               // PIN
    case 8: return 0;                                               // UNPIN
    case 9: return 0;                                               // GET_PIN_STATUS
    case 10: return 0;                                              // PURGE
    default: return 0;
    }
}

// ---------------------------------------------------------------------------------------------------- ion
// 10: the Codec2 clients (SoundPool, MediaCodec) allocate their linear buffers from ion and crash without it.
// The device is a memfd of ours, a buffer is another one; only the 4.12+ interface is answered (one system heap),
// the legacy calls read ENOTTY, which is how libion tells the two apart.
static int is_ion_fd(int fd) {
    char p[40], t[32], d[24];
    memcpy(p, "/proc/self/fd/", 14);
    char *n = utoa((u64)fd, d + sizeof d); memcpy(p + 14, n, slen(n) + 1);
    long r = S4(NR_readlinkat, AT_FDCWD, p, t, sizeof t - 1);
    if (r < 19) return 0;
    t[r] = 0;
    return pre(t, "/memfd:aemu-iondev");
}

static long ion_ioctl(u32 cmd, u64 arg) {
    u32 size = (cmd >> 16) & 0x3fff;
    switch (cmd & 0xff) {
    case 0: {                                                       // ION_IOC_ALLOC { u64 len; u32 mask, flags, fd, unused }
        if (size != 24 || !arg) return -25 /*ENOTTY*/;
        long fd = S2(NR_memfd_create, "aemu-ionbuf", 1 /*MFD_CLOEXEC*/);
        if (fd < 0) return fd;
        long r = S2(NR_ftruncate, fd, *(u64 *)arg);
        if (r < 0) { S1(NR_close, fd); return r; }
        ((u32 *)arg)[4] = (u32)fd;
        return 0;
    }
    case 8: {                                                       // ION_IOC_HEAP_QUERY { u32 cnt, r0; u64 heaps; u32 r1, r2 }
        if (!arg) return -14 /*EFAULT*/;
        u32 *q = (u32 *)arg; char *h = (char *)*(u64 *)(arg + 8);
        if (h && q[0]) {                                            // ion_heap_data { char name[32]; u32 type, heap_id, r[3] }
            memset(h, 0, 52);
            memcpy(h, "ion_system_heap", 16);
        }
        q[0] = 1;
        return 0;
    }
    default: return -25 /*ENOTTY*/;
    }
}

// Added for AEmulator Plus (2026-11-18): Android 12+ Codec2 (C2Store: "Using DMABUF Heaps") no longer asks ion but the
// DMA-BUF heap /dev/dma_heap/system, which this kernel does not have: libdmabufheap logged "Could not open DMA-BUF heap named:
// system", every linear block failed ("cannot allocate memory at all"), and each MediaCodec (c2.android.vorbis.decoder,
// avc, hevc ... so ExoPlayer/Media3) died in start() with NO_MEMORY. The heap is a memfd of ours like the ion device and a
// buffer is the same kind of memfd as an ion buffer ("aemu-ionbuf"); only DMA_HEAP_IOCTL_ALLOC is answered.
static int memfd_is(int fd, const char *want) {
    char p[40], t[40], d[24];
    memcpy(p, "/proc/self/fd/", 14);
    char *n = utoa((u64)fd, d + sizeof d); memcpy(p + 14, n, slen(n) + 1);
    long r = S4(NR_readlinkat, AT_FDCWD, p, t, sizeof t - 1);
    if (r < 8) return 0;
    t[r] = 0;
    return pre(t, want);
}
static int is_dmaheap_fd(int fd) { return memfd_is(fd, "/memfd:aemu-dmaheap"); }
static int is_dmabuf_fd(int fd)  { return memfd_is(fd, "/memfd:aemu-ionbuf"); }

static long dmaheap_ioctl(u32 cmd, u64 arg) {
    u32 size = (cmd >> 16) & 0x3fff;
    if ((cmd & 0xff) != 0 || size != 24 || !arg) return -25 /*ENOTTY*/;
    // DMA_HEAP_IOCTL_ALLOC { u64 len; u32 fd; u32 fd_flags; u64 heap_flags }
    long fd = S2(NR_memfd_create, "aemu-ionbuf", 1 /*MFD_CLOEXEC*/);
    if (fd < 0) return fd;
    long r = S2(NR_ftruncate, fd, *(u64 *)arg);
    if (r < 0) { S1(NR_close, fd); return r; }
    ((u32 *)arg)[2] = (u32)fd;
    return 0;
}

// DMA_BUF_IOCTL_SYNC and DMA_BUF_SET_NAME on a heap buffer: a memfd is coherent, nothing to flush and no name to keep
static int dmabuf_noop_ioctl(u32 cmd) {
    u32 size = (cmd >> 16) & 0x3fff, nr = cmd & 0xff;
    return (nr == 0 && size == 8) || (nr == 1 && (size == 4 || size == 8));
}

static long fake_memfile(const char *name, const char *content, u64 len) {
    long fd = S2(NR_memfd_create, name, 1 /*MFD_CLOEXEC*/);
    if (fd < 0) return fd;
    S3(NR_write, fd, content, len);
    S3(NR_lseek, fd, 0, 0 /*SEEK_SET*/);
    return fd;
}

// Added for AEmulator Plus (2026-12-06): /proc/self/maps is the phone's own file, so its mapped files read
// "<image root>/data/app/~~x/<pkg>-y/base.apk" instead of "/data/app/~~x/<pkg>-y/base.apk". Apps that look for their own APK in it by the
// guest path (the MGC Google Camera's patcher: it splits the path and wants "data" and "app" as its first two parts, finds nothing, never
// unpacks its native libraries and then dies on UnsatisfiedLinkError: dnfPol / nAwb / RamPatcher) never matched. The file is served with the
// image root cut out of every line. Anything that goes wrong falls back to the phone's own file.
static int maps_root_at(const char *q) {
    if (q[0] != g_root[0]) return 0;
    for (u64 i = 1; i < g_rootlen; i++) if (q[i] != g_root[i]) return 0;
    return q[g_rootlen] == '/' || q[g_rootlen] == ' ' || q[g_rootlen] == '\n' || !q[g_rootlen];
}
static long maps_open(const char *want) {
    static char in[65536], out[65536];
    if (!g_rootlen) return -1;
    long src = S4(NR_openat, AT_FDCWD, want, 02000000, 0);
    if (src < 0) return -1;
    long dst = S2(NR_memfd_create, "aemu-maps", 1 /*MFD_CLOEXEC*/);
    if (dst < 0) { S1(NR_close, src); return -1; }
    u64 have = 0, o = 0; int eof = 0, ok = 1;
    while (!eof && ok) {
        long n = S3(NR_read, src, in + have, sizeof in - 1 - have);
        if (n < 0) { ok = 0; break; }
        if (n == 0) eof = 1; else have += (u64)n;
        u64 end = have;
        if (!eof) { while (end > 0 && in[end - 1] != '\n') end--; if (!end && have >= sizeof in - 1) end = have; }  // a line without a newline: as it is
        for (u64 i = 0; i < end; ) {
            if (o + 2 > sizeof out) { if (S3(NR_write, dst, out, o) != (long)o) { ok = 0; break; } o = 0; }
            if (i + g_rootlen < end + 1 && maps_root_at(in + i)) { i += g_rootlen; continue; }
            out[o++] = in[i++];
        }
        if (!ok) break;
        if (end < have) memmove(in, in + end, have - end);
        have -= end;
    }
    if (ok && o && S3(NR_write, dst, out, o) != (long)o) ok = 0;
    S1(NR_close, src);
    if (!ok) { S1(NR_close, dst); return -1; }
    S3(NR_lseek, dst, 0, 0 /*SEEK_SET*/);
    return dst;
}

// ---------------------------------------------------------------------------------------------------- memory budget
// /proc/meminfo scaled to the RAM the image is given (<root>/dev/.aemu-ram, in kB): the guest would otherwise see all
// of the phone's memory and size its background by it (ColorOS 14 on a 12 GB phone: 128 cached processes, 150 in
// all, 11 GB resident and the phone in swap).
static long meminfo_open(void) {
    static char in[8192], out[10240];
    char p[512], d[24];
    if (g_rootlen > 400) return -1;
    memcpy(p, g_root, g_rootlen); memcpy(p + g_rootlen, "/dev/.aemu-ram", 15);
    long fd = S4(NR_openat, AT_FDCWD, p, 02000000, 0);
    if (fd < 0) return -1;
    long n = S3(NR_read, fd, d, sizeof d - 1); S1(NR_close, fd);
    if (n <= 0) return -1;
    d[n] = 0;
    u64 ram = atou(d), total = 0;
    fd = S4(NR_openat, AT_FDCWD, "/proc/meminfo", 02000000, 0);
    if (fd < 0) return -1;
    n = S3(NR_read, fd, in, sizeof in - 1); S1(NR_close, fd);
    if (n <= 0 || !ram) return -1;
    in[n] = 0;
    if (pre(in, "MemTotal:")) { const char *q = in + 9; while (*q == ' ') q++; total = atou(q); }
    if (total <= ram) return -1;
    u64 o = 0;
    for (const char *l = in; *l && o < sizeof out - 96; ) {
        const char *e = l; while (*e && *e != '\n') e++;
        const char *c = l; while (c < e && *c != ':') c++;
        const char *v = c < e ? c + 1 : e; while (v < e && *v == ' ') v++;
        const char *u = v; while (u < e && *u >= '0' && *u <= '9') u++;
        if (u > v && u + 3 <= e && u[1] == 'k' && u[2] == 'B') {            // "Name:   <n> kB": the share of the budget
            memcpy(out + o, l, (u64)(v - l)); o += (u64)(v - l);
            char *t = utoa(atou(v) * ram / total, d + sizeof d);
            memcpy(out + o, t, slen(t)); o += slen(t);
            memcpy(out + o, u, (u64)(e - u)); o += (u64)(e - u);
        } else { memcpy(out + o, l, (u64)(e - l)); o += (u64)(e - l); }
        out[o++] = '\n';
        l = *e ? e + 1 : e;
    }
    return fake_memfile("aemu-meminfo", out, o);
}

// Added for AEmulator Plus (2026-11-21): sysinfo(2) scaled to the same budget as /proc/meminfo. Android's Process.getTotalMemory()
// (Settings > About phone, ActivityManager.MemoryInfo.totalMem, many apps) and sysconf(_SC_PHYS_PAGES) read this call, not the file, so a
// 2 GB guest still reported all of the phone's memory (16 GB) after only /proc/meminfo had been scaled. arm64 struct sysinfo:
// uptime@0, loads@8, totalram@32, freeram@40, sharedram@48, bufferram@56, totalswap@64, freeswap@72, procs@80, mem_unit@104.
#define NR_sysinfo_ 179
static long sysinfo_fake(void *si) {
    char p[512], d[24];
    long r = S1(NR_sysinfo_, si);
    if (r < 0 || g_rootlen > 400) return r;
    memcpy(p, g_root, g_rootlen); memcpy(p + g_rootlen, "/dev/.aemu-ram", 15);
    long fd = S4(NR_openat, AT_FDCWD, p, 02000000, 0);
    if (fd < 0) return r;
    long n = S3(NR_read, fd, d, sizeof d - 1); S1(NR_close, fd);
    if (n <= 0) return r;
    d[n] = 0;
    u64 ram = atou(d);                                          // budget in kB
    u64 *w = (u64 *)si;
    u32 unit = *(u32 *)((char *)si + 104);
    if (!unit) unit = 1;
    u64 total = w[4] * unit / 1024;                             // the phone's total in kB
    if (!ram || total <= ram) return r;
    for (int i = 4; i <= 9; i++) w[i] = (w[i] * unit / 1024) * ram / total * 1024;   // total, free, shared, buffer, swap total, swap free
    *(u32 *)((char *)si + 104) = 1;
    return r;
}

// /proc/self/stat of a 32-bit program: the thread count (field 20) without the translator's own helper thread. The
// zygote of 15 reads it before every fork and aborts ("Failed to reach single-threaded state") when it is not 1.
static long selfstat_open(void) {
    static char in[2048];
    long fd = S4(NR_openat, AT_FDCWD, "/proc/self/stat", 02000000, 0);
    if (fd < 0) return -1;
    long n = S3(NR_read, fd, in, sizeof in - 8); S1(NR_close, fd);
    if (n <= 0) return -1;
    in[n] = 0;
    char *q = in + n;                                   // (the name may hold spaces: fields count from the last ')')
    while (q > in && *q != ')') q--;
    if (*q != ')') return -1;
    int field = 2;
    for (q++; *q; q++) if (*q == ' ' && ++field == 20) { q++; break; }
    if (field != 20) return -1;
    u64 th = atou(q);
    char *e = q; while (*e >= '0' && *e <= '9') e++;
    if (th < 2 || e - q != 1) return -1;                // (one digit in, one digit out: nothing moves)
    *q = (char)('0' + (th - 1 > 9 ? 9 : th - 1));
    return fake_memfile("aemu-stat", in, (u64)n);
}

// ---------------------------------------------------------------------------------------------------- ids of others
// 11: the activity manager checks that a process is alive by the uid in /proc/<pid>/status, which here is the app's
// for every process; a mismatch for system_server itself and its content providers are taken as crashing. Each
// process leaves the ids the guest gave it in <root>/dev/.aemu-ids/<pid>, and that file is shown with them.
static int ids_path(char *p, long pid) {
    if (g_rootlen > 400) return 0;
    char d[24]; char *n = utoa((u64)pid, d + sizeof d);
    memcpy(p, g_root, g_rootlen); memcpy(p + g_rootlen, "/dev/.aemu-ids/", 15); memcpy(p + g_rootlen + 15, n, slen(n) + 1);
    return 1;
}

static void ids_put(void) {
    char p[512], t[48], d[24];
    if (!ids_path(p, 0)) return;
    p[g_rootlen + 14] = 0; S3(NR_mkdirat, AT_FDCWD, p, 0700);
    ids_path(p, S0(NR_getpid));
    long fd = S4(NR_openat, AT_FDCWD, p, 01101 /*O_WRONLY|O_CREAT|O_TRUNC*/ | 02000000, 0600);
    if (fd < 0) return;
    char *n = utoa((u64)(u32)g_uid, d + sizeof d); u64 o = slen(n); memcpy(t, n, o); t[o++] = ' ';
    n = utoa((u64)(u32)g_gid, d + sizeof d); memcpy(t + o, n, slen(n)); o += slen(n);
    S3(NR_write, fd, t, o); S1(NR_close, fd);
}

// Added for AEmulator Plus (2026-11-29): the pid of the parent of a process that started less than 3 seconds ago, when that parent is a
// zygote (cmdline starts with "zygote": zygote64, zygote_next...); 0 otherwise. stat field 4 = ppid, field 22 = start time (100 Hz).
static long young_zygote_child(long pid, int any) {
    char p[40], d[24], b[1024];
    memcpy(p, "/proc/", 6); char *n = utoa((u64)pid, d + sizeof d); u64 o = 6; memcpy(p + o, n, slen(n)); o += slen(n); memcpy(p + o, "/stat", 6);
    long fd = S4(NR_openat, AT_FDCWD, p, 02000000, 0);
    if (fd < 0) return 0;
    long r = S3(NR_read, fd, b, sizeof b - 1); S1(NR_close, fd);
    if (r <= 0) return 0;
    b[r] = 0;
    // [any]: the process exists and that is all that is asked (no uptime, parent or command line is read: see status_open)
    if (any) return pid;
    char *q = b + r; while (q > b && *q != ')') q--;
    if (*q != ')') return 0;
    int field = 2; long ppid = 0; u64 start = 0;
    for (q++; *q; q++) if (*q == ' ') {
        field++;
        if (field == 4) ppid = (long)atou(q + 1);
        if (field == 22) { start = atou(q + 1); break; }
    }
    if (field != 22 || ppid <= 1) return 0;
    fd = S4(NR_openat, AT_FDCWD, "/proc/uptime", 02000000, 0);
    if (fd < 0) return 0;
    r = S3(NR_read, fd, b, 63); S1(NR_close, fd);
    if (r <= 0) return 0;
    b[r] = 0;
    u64 up = atou(b) * 100; char *f = b; while (*f && *f != '.') f++;
    if (*f == '.' && f[1] >= '0' && f[1] <= '9' && f[2] >= '0' && f[2] <= '9') up += (u64)((f[1] - '0') * 10 + (f[2] - '0'));
    // Modified for AEmulator Plus (2026-11-29): 10 s instead of 3 s (a loaded phone takes longer from fork to setresuid()).
    if (up < start || up - start >= 1000) return 0;
    memcpy(p, "/proc/", 6); n = utoa((u64)ppid, d + sizeof d); o = 6; memcpy(p + o, n, slen(n)); o += slen(n); memcpy(p + o, "/cmdline", 9);
    fd = S4(NR_openat, AT_FDCWD, p, 02000000, 0);
    if (fd < 0) return 0;
    // Modified for AEmulator Plus (2026-11-29): the whole command line is read and searched. The Rust zygote of 17 (zygote_next) and
    // the app zygote it forks (Chrome's, WebView's) are started through this runner, so their command line begins with the host path
    // of libaemu64_37.so (more than 100 bytes) and "zygote" comes after it: looking only at the first 40 bytes found nothing, the
    // spawned child (an isolated sandbox process of Chrome / WebView) got no wait, ActivityManager read the phone's uid 10592 and
    // killed it ("Bad startResult ... actual UID 10592 (expected UID 90001)"): every page of Chrome and every WebView renderer died.
    r = S3(NR_read, fd, b, sizeof b - 1); S1(NR_close, fd);
    if (r < 6) return 0;
    b[r] = 0;
    for (long i = 0; i + 6 <= r; i++) if (pre(b + i, "zygote")) return ppid;
    return 0;
}

// the ids a process left (see ids_put); 0 when it has left none
static int ids_read(long pid, u64 id[2]) {
    char p[512], t[48];
    if (!ids_path(p, pid)) return 0;
    long fd = S4(NR_openat, AT_FDCWD, p, 02000000, 0);
    if (fd < 0) return 0;
    long n = S3(NR_read, fd, t, sizeof t - 1); S1(NR_close, fd);
    if (n <= 0) return 0;
    t[n] = 0;
    id[0] = atou(t); id[1] = 0; char *g = t; while (*g && *g != ' ') g++; if (*g) id[1] = atou(g + 1);
    return 1;
}

// Added for AEmulator Plus (2026-11-29): one line per wait of status_open (at most 150 a boot) in dev/aemu-xattr.log, which the log
// bundle carries: which child, which zygote parent, how long the wait was (10 ms steps) and whether the child's ids arrived.
static void ids_wait_log(long pid, long zy, int steps, int got) {
    static int cnt;
    if (!g_rootlen || g_rootlen > 400 || cnt >= 150) return;
    cnt++;
    char f[600], l[160], d[24]; u64 o = 0; char *s;
    memcpy(f, g_root, g_rootlen); memcpy(f + g_rootlen, "/dev/aemu-xattr.log", 20);
    long fd = S4(NR_openat, AT_FDCWD, f, 02101, 0666);
    if (fd < 0) return;
    memcpy(l, "ids-wait pid=", 13); o = 13; s = utoa((u64)pid, d + sizeof d); memcpy(l + o, s, slen(s)); o += slen(s);
    memcpy(l + o, " zygote=", 8); o += 8; s = utoa((u64)zy, d + sizeof d); memcpy(l + o, s, slen(s)); o += slen(s);
    memcpy(l + o, " steps=", 7); o += 7; s = utoa((u64)steps, d + sizeof d); memcpy(l + o, s, slen(s)); o += slen(s);
    memcpy(l + o, got ? " ids=yes\n" : " ids=NONE\n", got ? 10 : 11); o += got ? 9 : 10;
    S3(NR_write, fd, l, o); S1(NR_close, fd);
}

// in and out: PATH_MAX each
static long status_open(const char *path, char *in, char *out) {
    char p[512], t[48];
    if (!ids_path(p, (long)atou(path + 6))) return -1;
    long fd; long zp = 0;
    {
        // a child that a zygote has just forked answers its spawn request before it calls setresuid() (which is where its ids are
        // left): ActivityManager reads the uid at once and kills the start if it is not the one it asked for ("Bad startResult ...
        // actual UID 10592 / 0"). Until the child has ids of its own (not the file of nobody, not the zygote's), wait for them.
        long zy = young_zygote_child((long)atou(path + 6), 0);
        // Added for AEmulator Plus (2026-11-29): a log of 0.0.0.3.17 (Android 17) had \"Bad startResult ... actual UID 10592 (expected UID 90001)\"
        // for Chrome's sandboxed processes (spawned by zygote_next) and not one \"ids-wait\" line in the whole boot, so the test above
        // found nothing for any child (its parent, its age or /proc/uptime: not known). A live process that has left no ids yet is
        // waited for as well, for 3 s at most; its line has zygote=0.
        int anyp = 0;
        if (!zy) { u64 c0[2]; if (!ids_read((long)atou(path + 6), c0)) { zy = young_zygote_child((long)atou(path + 6), 1); anyp = zy != 0; } }
        if (zy) {
            // Modified for AEmulator Plus (2026-11-29): a file of the child's own is enough. It is only written by the child's
            // setresuid() (a forked child has none before that), so "same ids as the parent's" is a child that was given the
            // parent's ids - waiting on that for the full time and then showing the phone's uid was always wrong. 5 s, not 3 s.
            u64 ci[2]; int i, got = 0;
            for (i = 0; i < (anyp ? 300 : 500); i++) {
                if (ids_read((long)atou(path + 6), ci)) { got = 1; break; }
                struct { long s, ns; } ts = { 0, 10000000 };      // 10 ms
                S2(101 /* nanosleep */, &ts, 0);
            }
            ids_wait_log((long)atou(path + 6), anyp ? 0 : zy, i, got);
        }
        (void)zp;
    }
    fd = S4(NR_openat, AT_FDCWD, p, 02000000, 0);
    if (fd < 0) return -1;
    long n = S3(NR_read, fd, t, sizeof t - 1); S1(NR_close, fd);
    if (n <= 0) return -1;
    t[n] = 0;
    u64 id[2] = { atou(t), 0 }; char *g = t; while (*g && *g != ' ') g++; if (*g) id[1] = atou(g + 1);
    fd = S4(NR_openat, AT_FDCWD, path, 02000000, 0);
    if (fd < 0) return fd;
    n = S3(NR_read, fd, in, PATH_MAX - 1); S1(NR_close, fd);
    if (n <= 0) return -1;
    in[n] = 0;
    u64 o = 0;
    for (char *l = in; *l && o < PATH_MAX - 128; ) {
        char *e = l; while (*e && *e != 10) e++;
        int k = pre(l, "Uid:") ? 0 : pre(l, "Gid:") ? 1 : -1;
        if (k < 0) { memcpy(out + o, l, (u64)(e - l)); o += (u64)(e - l); }
        else {
            char d[24]; char *v = utoa(id[k], d + sizeof d);
            memcpy(out + o, l, 4); o += 4;
            for (int i = 0; i < 4; i++) { out[o++] = 9; memcpy(out + o, v, slen(v)); o += slen(v); }
        }
        if (*e) { out[o++] = 10; e++; }
        l = e;
    }
    return fake_memfile("aemu-status", out, o);
}

// ---------------------------------------------------------------------------------------------------- netlink emulation
struct aemu_nlmsghdr {
    u32 len;
    u16 type;
    u16 flags;
    u32 seq;
    u32 pid;
};
struct aemu_nlmsgerr {
    int error;
    struct aemu_nlmsghdr msg;
};

#define MAX_NL 32
static struct { int fd, peer; } g_nl[MAX_NL];

static void nl_register(int fd, int peer) {
    for (int i = 0; i < MAX_NL; i++) {
        if (!g_nl[i].fd) {
            g_nl[i].fd = fd;
            g_nl[i].peer = peer;
            return;
        }
    }
}

static int nl_find_peer(int fd) {
    for (int i = 0; i < MAX_NL; i++) {
        if (g_nl[i].fd == fd) return g_nl[i].peer;
    }
    return -1;
}

static int is_nl_fd(int fd) {
    for (int i = 0; i < MAX_NL; i++) {
        if (g_nl[i].fd == fd) return 1;
    }
    return 0;
}

static void nl_close(int fd) {
    for (int i = 0; i < MAX_NL; i++) {
        if (g_nl[i].fd == fd) {
            if (g_nl[i].peer >= 0) S1(NR_close, g_nl[i].peer);
            g_nl[i].fd = 0;
            g_nl[i].peer = -1;
        }
    }
}

// Every request gets the answer that lets its sender go on: a dump ends at once (nothing to list), a request that
// asked for an acknowledgement gets it, and one that only waits for data (family lookups) is told "not supported".
static void nl_handle_send(int fd, const void *buf, u64 len) {
    int peer = nl_find_peer(fd);
    if (!buf || peer < 0) return;
    const char *p = buf, *end = p + len;
    while (p + sizeof(struct aemu_nlmsghdr) <= end) {
        const struct aemu_nlmsghdr *req = (const struct aemu_nlmsghdr *)p;
        if (req->len < sizeof *req || p + req->len > end) break;
        struct { struct aemu_nlmsghdr hdr; struct aemu_nlmsgerr err; } m;
        m.hdr.seq = req->seq; m.hdr.pid = req->pid;
        if ((req->flags & 0x300) == 0x300) {        // NLM_F_DUMP
            m.hdr.len = sizeof m.hdr + 4; m.hdr.type = 3 /*NLMSG_DONE*/; m.hdr.flags = 2 /*NLM_F_MULTI*/;
            m.err.error = 0;
        } else {
            m.hdr.len = sizeof m; m.hdr.type = 2 /*NLMSG_ERROR*/; m.hdr.flags = 0;
            m.err.error = (req->flags & 4 /*NLM_F_ACK*/) ? 0 : -95 /*EOPNOTSUPP*/;
            m.err.msg = *req;
        }
        S3(NR_write, peer, &m, m.hdr.len);
        p += (req->len + 3) & ~3U;
    }
}

struct sockaddr_un { u16 family; char path[108]; };
#include "bclient.c"

// a request may come in pieces (header in one, attributes in the next): answered as one message
static long nl_handle_iov(int fd, const struct iov *v, u64 n) {
    static char whole[2048]; u64 len = 0, total = 0;
    for (u64 i = 0; i < n; i++) {
        u64 l = v[i].len; total += l;
        if (l > sizeof whole - len) l = sizeof whole - len;
        memcpy(whole + len, v[i].base, l); len += l;
    }
    nl_handle_send(fd, whole, len);
    return (long)total;
}

// ---------------------------------------------------------------------------------------------------- framebuffer

// /dev/graphics/fb0 is a plain file of two RGBX pages (the app's screen view maps it); the guest's gralloc asks
// the usual fbdev questions, answered here from <root>/dhd.fbgeom ("width height").
static u32 g_fbw, g_fbh;

static void fb_geom(void) {
    char p[600], t[64];
    memcpy(p, g_root, g_rootlen); memcpy(p + g_rootlen, "/dhd.fbgeom", 12);
    long fd = S4(NR_openat, AT_FDCWD, p, 0, 0);
    g_fbw = 720; g_fbh = 1280;
    if (fd < 0) return;
    long n = S3(NR_read, fd, t, sizeof t - 1);
    S1(NR_close, fd);
    if (n <= 0) return;
    t[n] = 0;
    const char *q = t; u32 w = (u32)atou(q);
    while (*q >= '0' && *q <= '9') q++;
    while (*q == ' ') q++;
    u32 h = (u32)atou(q);
    if (w && h) { g_fbw = w; g_fbh = h; }
}

static long fb_ioctl(u32 cmd, u64 arg) {
    if (!g_fbw) fb_geom();
    switch (cmd) {
    case 0x4600: {                              // FBIOGET_VSCREENINFO
        u32 *v = (u32 *)arg;
        memset(v, 0, 160);
        v[0] = g_fbw; v[1] = g_fbh; v[2] = g_fbw; v[3] = g_fbh; v[6] = 32;   // one page: gralloc copies each frame in on post
        v[8] = 0; v[9] = 8; v[11] = 8; v[12] = 8; v[14] = 16; v[15] = 8; v[17] = 24; v[18] = 8;   // R, G, B, A
        return 0;
    }
    case 0x4602: {                              // FBIOGET_FSCREENINFO
        u8 *f = (u8 *)arg;
        memset(f, 0, 80);
        memcpy(f, "aemu", 5);
        *(u32 *)(f + 24) = g_fbw * g_fbh * 4;       // smem_len
        *(u32 *)(f + 36) = 2;                       // FB_VISUAL_TRUECOLOR
        *(u16 *)(f + 42) = 1;                       // ypanstep
        *(u32 *)(f + 48) = g_fbw * 4;               // line_length
        return 0;
    }
    case 0x4601: case 0x4606: case 0x4611: return 0;    // PUT_VSCREENINFO, PAN_DISPLAY, BLANK
    }
    return -25; /* ENOTTY */
}

// ---------------------------------------------------------------------------------------------------- input

// /dev/input/event0: a stream of struct input_event from the app (AEMU64_INPUT socket); the evdev questions of the
// guest's EventHub are answered here: a direct multi-touch screen with the navigation and volume keys.
static char g_input[108];
// The input method "mouse and keyboard" (VM settings > Controls): an emulated touchpad and keyboard of their own take the
// place of the touch screen. The app leaves two empty nodes in /dev/input (aemu-touchpad, aemu-keyboard) and serves one
// socket for each (AEMU64_PAD, AEMU64_KBD); both stay empty when the method is off.
static char g_pad[108], g_kbd[108], g_spen[108];   // g_spen: the S-Pen digitizer (input method "S-Pen"), AEMU64_SPEN
#define IN_TOUCH 0
#define IN_PAD 1
#define IN_KBD 2
#define IN_SPEN 3
#define IN_SLOTS 16
static int g_infds[IN_SLOTS];                   // descriptors + 1
static unsigned char g_inkind[IN_SLOTS];        // what each one is: IN_TOUCH, IN_PAD, IN_KBD or IN_SPEN
static int g_innext;                            // where the next one goes when the table is full

static int input_kind(int fd) { for (int i = 0; i < IN_SLOTS; i++) if (g_infds[i] == fd + 1) return g_inkind[i] + 1; return 0; }
static int is_input_fd(int fd) { return input_kind(fd) != 0; }

static long input_open_at(const char *sock, int kind, long flags) {
    if (!sock[0]) return -ENOENT;
    long s = S3(NR_socket, 1, 1 | (flags & 02004000), 0);
    if (s < 0) return s;
    struct sockaddr_un sa; sa.family = 1;
    u64 l = slen(sock); memcpy(sa.path, sock, l + 1);
    long r = S3(NR_connect, s, &sa, 2 + l + 1);
    if (r < 0) { S1(NR_close, s); return r; }
    int slot = -1;
    for (int i = 0; i < IN_SLOTS; i++) if (!g_infds[i] || g_infds[i] == (int)s + 1) { slot = i; break; }
    if (slot < 0) { slot = g_innext; g_innext = (g_innext + 1) % IN_SLOTS; }
    g_infds[slot] = (int)s + 1; g_inkind[slot] = (unsigned char)kind;
    return s;
}

static long input_open(long flags) { return input_open_at(g_input, IN_TOUCH, flags); }

static void setbit(u8 *m, u64 len, u32 bit) { if (bit / 8 < len) m[bit / 8] |= (u8)(1 << (bit % 8)); }

static long touch_ioctl(u32 cmd, u64 arg) {
    u32 nr = cmd & 0xff, len = (cmd >> 16) & 0x3fff;
    u8 *out = (u8 *)arg;
    if (!g_fbw) fb_geom();
    if (nr == 0x01) { *(int *)arg = 0x010001; return 0; }                        // EVIOCGVERSION
    if (nr == 0x02) { u16 *id = (u16 *)arg; id[0] = 0x18; id[1] = 1; id[2] = 1; id[3] = 1; return 0; }   // EVIOCGID
    if (nr == 0x06) { static const char name[] = "dhd-touch"; u64 n = sizeof name < len ? sizeof name : len; memcpy(out, name, n); return (long)n; }
    if (nr == 0x07 || nr == 0x08) return -ENOENT;                                // phys, uniq
    if (nr == 0x09) { memset(out, 0, len); setbit(out, len, 1); return len; }    // INPUT_PROP_DIRECT
    if (nr == 0x18 || nr == 0x19 || nr == 0x1b) { memset(out, 0, len); return len; }   // key, led, switch state
    if (nr >= 0x20 && nr < 0x40) {                                               // EVIOCGBIT(type)
        memset(out, 0, len);
        switch (nr - 0x20) {
        case 0: setbit(out, len, 0); setbit(out, len, 1); setbit(out, len, 3); break;
        // (15 aborts system_server on an event the device has not declared - "received invalid EV_ABS event code:
        // ABS_MT_PRESSURE": everything the host sends is declared, pressure and BTN_TOUCH too)
        case 1: for (u32 k = 1; k < 0xf0; k++) setbit(out, len, k); setbit(out, len, 580); setbit(out, len, 330); break;
        case 3: setbit(out, len, 48); setbit(out, len, 50); setbit(out, len, 53); setbit(out, len, 54); setbit(out, len, 57); setbit(out, len, 58); break;
        }
        return len;
    }
    if (nr >= 0x40 && nr < 0x80) {                                               // EVIOCGABS(axis)
        int *a = (int *)arg; u32 ax = nr - 0x40;
        memset(a, 0, 24);
        if (ax == 53) a[2] = (int)g_fbw - 1; else if (ax == 54) a[2] = (int)g_fbh - 1;
        else if (ax == 48 || ax == 50 || ax == 58) a[2] = 255; else if (ax == 57) a[2] = 31; else return -EINVAL;
        return 0;
    }
    if (nr == 0x90 || nr == 0xa0 || nr == 0x03) return 0;                        // grab, clock id, repeat
    return -EINVAL;
}

// The evdev questions of the emulated touchpad (a pointer device, multi-touch protocol A, 0..4095 on both axes) and of the
// emulated keyboard. The same answers as the guest shim gives an ARM guest (native/guestshim/vinput.h).
#define PAD_MAX 4095
static long vinput_ioctl(int kind, u32 cmd, u64 arg) {
    u32 nr = cmd & 0xff, len = (cmd >> 16) & 0x3fff;
    u8 *out = (u8 *)arg;
    int pad = kind == IN_PAD;
    if (nr == 0x90 || nr == 0xa0 || nr == 0x03) return 0;                        // grab, clock id, repeat
    if (!arg) return -EFAULT;
    if (!(cmd & 0x80000000u)) return -25;                                        // ENOTTY: only reads are answered
    if (nr == 0x01 && len == 4) { *(int *)arg = 0x010001; return 0; }            // EVIOCGVERSION
    if (nr == 0x02 && len == 8) { u16 *id = (u16 *)arg; id[0] = 6 /* BUS_VIRTUAL */; id[1] = 0; id[2] = pad ? 2 : 3; id[3] = 1; return 0; }
    if (nr >= 0x06 && nr <= 0x08) {                                              // name, physical path, unique ID
        const char *s = pad ? (nr == 6 ? "AEmulator Touchpad" : nr == 7 ? "aemu/touchpad" : "aemu-touchpad")
                            : (nr == 6 ? "AEmulator Keyboard" : nr == 7 ? "aemu/keyboard" : "aemu-keyboard");
        u32 i = 0;
        if (!len) return 0;
        while (i + 1 < len && s[i]) { out[i] = (u8)s[i]; i++; }
        out[i++] = 0;
        return (long)i;
    }
    if (nr == 0x09 || nr == 0x18 || nr == 0x19 || nr == 0x1a || nr == 0x1b || (nr >= 0x20 && nr <= 0x3f)) {
        memset(out, 0, len);
        if (nr == 0x09 && pad) setbit(out, len, 0);                              // INPUT_PROP_POINTER
        if (nr == 0x20) { setbit(out, len, 0); setbit(out, len, 1); if (pad) setbit(out, len, 3); }   // SYN, KEY, (ABS)
        if (nr == 0x21) {
            if (pad) { setbit(out, len, 272); setbit(out, len, 273); setbit(out, len, 330); }       // BTN_LEFT, BTN_RIGHT, BTN_TOUCH
            else for (u32 k = 1; k < 249; k++) setbit(out, len, k);
        }
        if (nr == 0x23 && pad) { setbit(out, len, 48); setbit(out, len, 53); setbit(out, len, 54); setbit(out, len, 57); setbit(out, len, 58); }
        return (long)len;
    }
    if (nr >= 0x40 && nr < 0x80 && pad) {                                        // EVIOCGABS(axis)
        int *a = (int *)arg; u32 ax = nr - 0x40, words = len / 4;
        for (u32 i = 0; i < words && i < 6; i++) a[i] = 0;
        if (words < 3) return -EINVAL;
        if (ax == 53 || ax == 54) a[2] = PAD_MAX;
        else if (ax == 48 || ax == 58) a[2] = 255;
        else if (ax == 57) a[2] = 31;
        else return -EINVAL;
        return 0;
    }
    return -25; /* ENOTTY */
}

// The evdev questions of the emulated S-Pen digitizer ("sec_e-pen", input method "S-Pen"): a direct single-touch pen
// (ABS_X/Y, PRESSURE, DISTANCE, TILT, BTN_TOUCH, BTN_TOOL_PEN, BTN_STYLUS). Same answers as native/guestshim/vinput.h.
#define SPEN_XY_MAX 16383
static long spen_ioctl(u32 cmd, u64 arg) {
    u32 nr = cmd & 0xff, len = (cmd >> 16) & 0x3fff;
    u8 *out = (u8 *)arg;
    if (nr == 0x90 || nr == 0xa0 || nr == 0x03) return 0;                        // grab, clock id, repeat
    if (!arg) return -EFAULT;
    if (!(cmd & 0x80000000u)) return -25;                                        // ENOTTY: only reads are answered
    if (nr == 0x01 && len == 4) { *(int *)arg = 0x010001; return 0; }            // EVIOCGVERSION
    if (nr == 0x02 && len == 8) { u16 *id = (u16 *)arg; id[0] = 6 /* BUS_VIRTUAL */; id[1] = 0; id[2] = 4; id[3] = 1; return 0; }
    if (nr >= 0x06 && nr <= 0x08) {                                              // name, physical path, unique ID
        const char *s = nr == 6 ? "sec_e-pen" : nr == 7 ? "sec_e-pen/input1" : "aemu-spen";
        u32 i = 0;
        if (!len) return 0;
        while (i + 1 < len && s[i]) { out[i] = (u8)s[i]; i++; }
        out[i++] = 0;
        return (long)i;
    }
    if (nr == 0x09 || nr == 0x18 || nr == 0x19 || nr == 0x1a || nr == 0x1b || (nr >= 0x20 && nr <= 0x3f)) {
        memset(out, 0, len);
        if (nr == 0x09) setbit(out, len, 1);                                     // INPUT_PROP_DIRECT
        if (nr == 0x20) { setbit(out, len, 0); setbit(out, len, 1); setbit(out, len, 3); }   // SYN, KEY, ABS
        if (nr == 0x21) { setbit(out, len, 320); setbit(out, len, 330); setbit(out, len, 331); }   // BTN_TOOL_PEN, BTN_TOUCH, BTN_STYLUS
        if (nr == 0x23) { setbit(out, len, 0); setbit(out, len, 1); setbit(out, len, 24); setbit(out, len, 25); setbit(out, len, 26); setbit(out, len, 27); }
        return (long)len;
    }
    if (nr >= 0x40 && nr < 0x80) {                                               // EVIOCGABS(axis)
        int *a = (int *)arg; u32 ax = nr - 0x40, words = len / 4;
        for (u32 i = 0; i < words && i < 6; i++) a[i] = 0;
        if (words < 3) return -EINVAL;
        if (ax == 0 || ax == 1) a[2] = SPEN_XY_MAX;
        else if (ax == 24) a[2] = 4095;                                          // pressure
        else if (ax == 25) a[2] = 255;                                           // distance (hover height)
        else if (ax == 26 || ax == 27) { a[1] = -63; a[2] = 63; }                // tilt
        else return -EINVAL;
        return 0;
    }
    return -25; /* ENOTTY */
}

static long input_ioctl(int kind, u32 cmd, u64 arg) {
    return kind == IN_TOUCH ? touch_ioctl(cmd, arg) : kind == IN_SPEN ? spen_ioctl(cmd, arg) : vinput_ioctl(kind, cmd, arg);
}


// ---- ring buffer stand-in: waiting on it blocks (added 2026-11-01)
// The stand-in of OBJ_GET is a memfd, and a memfd cannot be waited on the way the real ring buffer can: epoll_ctl()
// refuses it (EPERM - "LoopbackEventHandler: Failed to add ringbuf to epoll: 1") and poll() reports a regular file as
// ready at once. Samsung's DnsEventController / NetworkBlockController loops then returned from every wait without an
// event and spun ("Still waiting for ... events" hundreds of times a second, a logger race ending in a SIGABRT).
// Nothing is ever produced here, so a wait on one has to last until its timeout: epoll gets an eventfd that is never
// written in its place, and poll() has the entry left out. (select() is not covered: nobody waits on a ring buffer so.)
static unsigned char g_rbfd[1024];                  // descriptors that are a stand-in of ours
static struct { int ep, rb, ev; } g_rbep[32];       // the eventfd that stands for rb in the epoll set ep
static volatile int g_rblock;
static void rb_lock(void) { while (__atomic_exchange_n(&g_rblock, 1, __ATOMIC_ACQUIRE)) S0(NR_sched_yield); }
static void rb_unlock(void) { __atomic_store_n(&g_rblock, 0, __ATOMIC_RELEASE); }
static int rb_is(long fd) { return fd >= 0 && fd < (long)sizeof g_rbfd && g_rbfd[fd]; }
static int rb_find(long ep, long rb) {              // (the lock is held)
    for (int i = 0; i < 32; i++) if (g_rbep[i].ev && g_rbep[i].ep == ep && g_rbep[i].rb == rb) return i;
    return -1;
}
static long rb_epoll_ctl(long ep, long op, long fd, void *ev) {
    long r; int i;
    rb_lock();
    i = rb_find(ep, fd);
    if (op == 1 /*EPOLL_CTL_ADD*/) {
        if (i >= 0) { rb_unlock(); return -17; }                // EEXIST
        for (i = 0; i < 32 && g_rbep[i].ev; i++) {}
        if (i == 32) { rb_unlock(); return -ENOMEM; }
        long e = S2(19 /*eventfd2*/, 0, 02004000 /*EFD_CLOEXEC|EFD_NONBLOCK*/);
        if (e < 0) { rb_unlock(); return e; }
        r = S4(21, ep, 1, e, ev);                               // the caller's events and data, the other descriptor
        if (r < 0) { S1(NR_close, e); rb_unlock(); return r; }
        g_rbep[i].ep = (int)ep; g_rbep[i].rb = (int)fd; g_rbep[i].ev = (int)e;
        rb_unlock(); return 0;
    }
    if (i < 0) { rb_unlock(); return -ENOENT; }
    if (op == 3 /*EPOLL_CTL_MOD*/) r = S4(21, ep, 3, g_rbep[i].ev, ev);
    else {                                                      // EPOLL_CTL_DEL
        r = S4(21, ep, 2, g_rbep[i].ev, 0);
        S1(NR_close, g_rbep[i].ev); g_rbep[i].ev = 0;
    }
    rb_unlock();
    return r;
}
// closing a stand-in, or an epoll set that holds some: their eventfds go with them
static void rb_closed(long fd) {
    rb_lock();
    for (int i = 0; i < 32; i++) if (g_rbep[i].ev && (g_rbep[i].rb == fd || g_rbep[i].ep == fd)) { S1(NR_close, g_rbep[i].ev); g_rbep[i].ev = 0; }
    if (rb_is(fd)) g_rbfd[fd] = 0;
    rb_unlock();
}
static long rb_ppoll(long *a) {
    struct pfd { int fd; short events, revents; } *u = (struct pfd *)a[0], c[64];
    u64 n = (u64)a[1], hit = 0;
    if (!u || n == 0 || n > 64) return S5(73, a[0], a[1], a[2], a[3], a[4]);
    for (u64 i = 0; i < n; i++) { c[i] = u[i]; if (rb_is(c[i].fd)) { c[i].fd = -1; hit = 1; } }
    if (!hit) return S5(73, a[0], a[1], a[2], a[3], a[4]);
    long r = S5(73, c, n, a[2], a[3], a[4]);
    if (r >= 0) for (u64 i = 0; i < n; i++) u[i].revents = c[i].revents;
    return r;
}

// ---------------------------------------------------------------------------------------------------- exec

#include "../../common/aemu_nethook.h"   // HTTP debugger: AEMU64_NETDBG / AEMU64_NETDNS

static int env_is_ours(const char *e) { return pre(e, "AEMU64_"); }

// Added for AEmulator Plus (2026-11-12): access(X_OK) on a file of the image can come back EACCES on the phone although the
// app owns it and its mode has the execute bit: the file lives in the app's data directory, and the phone's SELinux policy
// refuses an untrusted app the "execute" permission there (access() asks for it, open() and the runner's own loading of
// the program do not). zygote's execv of /system/bin/idmap2 died on it ("execv: Permission denied", OverlayConfig then loads
// no static overlay, system_server aborts). Such a refusal is answered from the mode bits instead.
// Added for AEmulator Plus (2026-11-12): say() only reaches <root>/dev/aemu_crash.log once on_crash has opened it, and a
// program run by ExecuteBinary (idmap2) has its stderr read into a pipe and thrown away. Exec failures are written to the
// log file directly.
static void exec_log(const char *what, const char *path, const char *host, long r) {
    static char lp[600]; char t[24];
    memcpy(lp, g_root, g_rootlen); memcpy(lp + g_rootlen, "/dev/aemu_crash.log", 20);
    long fd = S4(NR_openat, AT_FDCWD, lp, 02101 /*O_WRONLY|O_CREAT|O_APPEND*/, 0600);
    if (fd < 0) return;
    const char *m[] = { "aemu64: exec ", what, " ", path ? path : "(null)", " -> ", host ? host : "(null)", " : ", r < 0 ? "-" : "", utoa((u64)(r < 0 ? -r : r), t + sizeof t), "\n", 0 };
    for (int i = 0; m[i]; i++) S3(NR_write, fd, m[i], slen(m[i]));
    S1(NR_close, fd);
}

static int xok_by_mode(const char *host) {
    struct kstat st;
    if (S4(NR_newfstatat, AT_FDCWD, host, &st, 0) < 0) return 0;
    return (st.st_mode & 0170000) == 0100000 && (st.st_mode & 0111);
}

static long do_exec(const char *path, char *const argv[], char *const envp[]) {
    static char buf[PATH_MAX]; int err = 0;      /* exec replaces the process: nobody else is left to share it */
    // A firmware whose ART module comes without a boot image (Google's own module) has the runtime compile one
    // in memory at every start. The 32-bit compiler runs translated and takes minutes over it, system_server gives
    // the second zygote much less: the compilation "fails" at once and that zygote runs without an image.
    if (path && argv && slen(path) > 10 && ((g_is32 && seq(path + slen(path) - 10, "/dex2oat32")) ||
                                           (g_xlate64 && seq(path + slen(path) - 10, "/dex2oat64"))))
        for (u64 i = 1; argv[i]; i++) if (pre(argv[i], "--image-fd=")) S1(NR_exit_group, 1);
    const char *host = xl(path, buf, &err);
    if (!host) { exec_log("xl", path, 0, err); return err; }
    long r = S4(NR_faccessat, AT_FDCWD, host, 1 /*X_OK*/, 0);
    if (r == -13 /*EACCES*/) {
        int m = xok_by_mode(host);
        exec_log(m ? "access(X_OK) refused, mode ok" : "access(X_OK) refused, mode NOT ok", path, host, r);
        if (m) r = 0;                                          // (the runner loads the program itself: no execute permission is needed)
    }
    if (r < 0) {
        // Added for AEmulator Plus (2026-11-12): zygote's execv of /system/bin/idmap2 got EACCES (OverlayConfig then loads no
        // static overlay, GoogleConfigOverlay among them, and system_server dies on the missing android.ext.services)
        say("aemu64: exec "); say(path ? path : "(null)"); say(" -> "); say(host); say(": errno "); hex((u64)-r); say("\n");
        return r;
    }
    u64 na = 0, ne = 0;
    if (argv) while (argv[na]) na++;
    if (envp) while (envp[ne]) ne++;
    u64 need = (na + ne + 26) * sizeof(char *);
    char **v = (char **)S6(NR_mmap, 0, need, 3, 0x22, -1, 0);
    if ((u64)v >= (u64)-4095) return -ENOMEM;
    char **a = v, **e;
    *a++ = g_self;
    *a++ = (char *)(na ? argv[0] : path);
    *a++ = (char *)host;
    for (u64 i = 1; i < na; i++) *a++ = argv[i];
    *a++ = 0;
    e = a;
    // (2026-11-01) libaemuxattr.so is a 32-bit library, preloaded into 32-bit programs only (QEMU_SET_ENV of the
    // runner). A 32-bit program that starts a 64-bit one hands its LD_PRELOAD on: the 64-bit linker cannot load it
    // and the program dies before main(). Its entries are taken out; the rest of the list stays.
    int to64 = 0;
    if (g_is32) {
        unsigned char h[5] = {0}; long hf = S4(NR_openat, AT_FDCWD, host, 0x80000, 0);
        if (hf >= 0) { if (S3(NR_read, hf, h, 5) == 5 && h[0] == 0x7f && h[4] == 2) to64 = 1; S1(NR_close, hf); }
    }
    static char e_pre[4200];
    for (u64 i = 0; i < ne; i++) {
        if (env_is_ours(envp[i])) continue;
        if (to64 && pre(envp[i], "LD_PRELOAD=") && slen(envp[i]) < sizeof e_pre - 1) {
            u64 o = 0; const char *p = envp[i] + 11; int kept = 0;
            memcpy(e_pre, "LD_PRELOAD=", 11); o = 11;
            while (*p) {
                const char *q = p; while (*q && *q != ':') q++;
                u64 len = (u64)(q - p); int xa = 0;
                for (u64 k = 0; k + 13 <= len; k++) if (pre(p + k, "libaemuxattr.")) { xa = 1; break; }
                if (!xa && len) { if (kept) e_pre[o++] = ':'; memcpy(e_pre + o, p, len); o += len; kept = 1; }
                p = *q ? q + 1 : q;
            }
            e_pre[o] = 0;
            if (kept) *a++ = e_pre;
            continue;
        }
        *a++ = envp[i];
    }
    static char e_root[540], e_props[540], e_binder[140], e_hwbinder[140], e_vndbinder[140], e_id[64], e_f[] = "AEMU64_F=1", e_tund[140], e_tunflag[330], e_tunex[100];
    memcpy(e_root, "AEMU64_ROOT=", 12); memcpy(e_root + 12, g_root, g_rootlen + 1);
    *a++ = e_root;
    if (g_props[0]) { memcpy(e_props, "AEMU64_PROPS=", 13); memcpy(e_props + 13, g_props, slen(g_props) + 1); *a++ = e_props; }
    if (g_bsock[0]) { memcpy(e_binder, "AEMU64_BINDER=", 14); memcpy(e_binder + 14, g_bsock, slen(g_bsock) + 1); *a++ = e_binder; }
    if (g_hwbsock[0]) { memcpy(e_hwbinder, "AEMU64_HWBINDER=", 16); memcpy(e_hwbinder + 16, g_hwbsock, slen(g_hwbsock) + 1); *a++ = e_hwbinder; }
    if (g_vndbsock[0]) { memcpy(e_vndbinder, "AEMU64_VNDBINDER=", 17); memcpy(e_vndbinder + 17, g_vndbsock, slen(g_vndbsock) + 1); *a++ = e_vndbinder; }
    if (g_tunsock[0]) { memcpy(e_tund, "AEMU64_TUND=", 12); memcpy(e_tund + 12, g_tunsock, slen(g_tunsock) + 1); *a++ = e_tund; }
    if (g_tunflag[0]) { memcpy(e_tunflag, "AEMU64_TUNFLAG=", 15); memcpy(e_tunflag + 15, g_tunflag, slen(g_tunflag) + 1); *a++ = e_tunflag; }
    if (g_tunexempt[0]) { memcpy(e_tunex, "AEMU64_TUNEXEMPT=", 17); memcpy(e_tunex + 17, g_tunexempt, slen(g_tunexempt) + 1); *a++ = e_tunex; }
    char t[24], *s = utoa((u64)g_uid, t + sizeof t); u64 o = 10;
    memcpy(e_id, "AEMU64_ID=", 10); memcpy(e_id + o, s, slen(s)); o += slen(s); e_id[o++] = ',';
    s = utoa((u64)g_gid, t + sizeof t); memcpy(e_id + o, s, slen(s) + 1);
    *a++ = e_id; *a++ = e_f;
    if (g_crash) *a++ = "AEMU64_CRASH=1";
    static char e_input[130];
    if (g_input[0]) { memcpy(e_input, "AEMU64_INPUT=", 13); memcpy(e_input + 13, g_input, slen(g_input) + 1); *a++ = e_input; }
    static char e_pad[135], e_kbd[135], e_spen[135];
    if (g_pad[0]) { memcpy(e_pad, "AEMU64_PAD=", 11); memcpy(e_pad + 11, g_pad, slen(g_pad) + 1); *a++ = e_pad; }
    if (g_kbd[0]) { memcpy(e_kbd, "AEMU64_KBD=", 11); memcpy(e_kbd + 11, g_kbd, slen(g_kbd) + 1); *a++ = e_kbd; }
    if (g_spen[0]) { memcpy(e_spen, "AEMU64_SPEN=", 12); memcpy(e_spen + 12, g_spen, slen(g_spen) + 1); *a++ = e_spen; }
    static char e_bproto[32];
    if (g_bproto > 0 && g_bproto < 100) { memcpy(e_bproto, "AEMU64_BINDER_PROTOCOL=", 23); char tb[24], *ts = utoa((u64)g_bproto, tb + sizeof tb); memcpy(e_bproto + 23, ts, slen(ts) + 1); *a++ = e_bproto; }
    static char e_nd[32], e_ns[32];
    if (nh_port) { memcpy(e_nd, "AEMU64_NETDBG=", 14); char t2[24], *s2 = utoa((u64)nh_port, t2 + sizeof t2); memcpy(e_nd + 14, s2, slen(s2) + 1); *a++ = e_nd; }
    if (nh_dns) { memcpy(e_ns, "AEMU64_NETDNS=", 14); char t2[24], *s2 = utoa((u64)nh_dns, t2 + sizeof t2); memcpy(e_ns + 14, s2, slen(s2) + 1); *a++ = e_ns; }
    static char e_qemu[540];
    if (g_qemu[0]) { memcpy(e_qemu, "AEMU64_QEMU=", 12); memcpy(e_qemu + 12, g_qemu, slen(g_qemu) + 1); *a++ = e_qemu; }
    static char e_qemu64[540];
    if (g_qemu64[0]) { memcpy(e_qemu64, "AEMU64_QEMU64=", 14); memcpy(e_qemu64 + 14, g_qemu64, slen(g_qemu64) + 1); *a++ = e_qemu64; }
    static char e_sd[540];
    if (g_sdlen) { memcpy(e_sd, "AEMU64_SDCARD=", 14); memcpy(e_sd + 14, g_sd, g_sdlen + 1); *a++ = e_sd; }
    *a++ = 0;
    r = S3(NR_execve, g_self, v, e);
    exec_log("execve(runner) failed", path, g_self, r);
    S2(NR_munmap, v, need);
    return r;
}

// ---------------------------------------------------------------------------------------------------- traps

// The trap handler runs on a private stack of 128 KB (see on_sigsys), but one trap can nest in another handler's frames and
// path buffers are PATH_MAX each: they come from this pool, not from the stack.
#define NPB 48
static char g_pb[NPB][3 * PATH_MAX];
static volatile int g_pbbusy[NPB];

static char *pb_get(void) {
    for (;;) {
        for (int i = 0; i < NPB; i++) {
            int z = 0;
            if (!g_pbbusy[i] && __atomic_compare_exchange_n(&g_pbbusy[i], &z, 1, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) return g_pb[i];
        }
        S0(NR_sched_yield);
    }
}
static void pb_put(char *b) { __atomic_store_n(&g_pbbusy[(b - g_pb[0]) / (3 * PATH_MAX)], 0, __ATOMIC_RELEASE); }

// Added for AEmulator Plus (2026-11-29): the address getsockname()/getpeername() returned, as the guest wrote it
// (a service's <name>.sock in the run directory is /dev/socket/<name>; any other host path is made a guest path)
static void sockaddr_to_guest(struct sockaddr_un *sa, u32 *lenp) {
    u64 l = sa->family == 1 && sa->path[0] ? slen(sa->path) : 0;
    if (l > 5 && seq(sa->path + l - 5, ".sock")) {
        u64 b = l - 5; while (b && sa->path[b - 1] != '/') b--;
        char name[64]; u64 nl = l - 5 - b;
        if (nl < sizeof name) {
            memcpy(name, sa->path + b, nl); name[nl] = 0;
            memcpy(sa->path, "/dev/socket/", 12); memcpy(sa->path + 12, name, nl + 1);
            *lenp = (u32)(2 + 12 + nl + 1);
        }
    } else if (l) {
        unxl(sa->path);
        *lenp = (u32)(2 + slen(sa->path) + 1);
    }
}

static long unix_addr(long nr, long fd, const struct sockaddr_un *sa, u64 len, char *pb) {
    if (sa && len > 2 && sa->family == 1 && sa->path[0] == '/') {
        char *p = pb, *buf = pb + PATH_MAX; int err = 0;
        u64 n = len - 2; if (n > 108) n = 108;
        memcpy(p, sa->path, n); p[n] = 0;
        const char *h = xl(p, buf, &err);
        if (!h) return err;
        u64 hl = slen(h);
        if (hl >= 108) {
            // Added for AEmulator Plus (2026-12-05): the image lives under /data/user/0/app.aemu.plus/files/images/<id>/root, so
            // a guest socket such as /data/vendor/hal_neuralnetworks_darwinn/NnapiHalSocketHalProcess is 115 bytes on the host,
            // more than sun_path holds. The Darwinn NPU HAL then aborts ("Socket server bind failed ... File name too long"),
            // IScheduling is never published, NpuManagerService throws in system_server and zygote ends with 137.
            // The kernel resolves /proc/self/fd/<n>/<name> like the real path, so the directory is opened (O_PATH) and the
            // socket is bound / connected by its short name beside the descriptor.
            u64 sl = hl; while (sl && h[sl - 1] != '/') sl--;
            if (!sl || sl >= 512) return -ENAMETOOLONG;
            char dir[512]; memcpy(dir, h, sl - 1); dir[sl ? sl - 1 : 0] = 0;
            if (!dir[0]) { dir[0] = '/'; dir[1] = 0; }
            u64 bl = hl - sl;
            long dfd = S4(NR_openat, AT_FDCWD, dir, 010000000 /*O_PATH*/ | 040000 /*O_DIRECTORY*/ | 02000000 /*O_CLOEXEC*/, 0);
            if (dfd < 0) return dfd;
            char nb[24], *num = utoa((u64)dfd, nb + sizeof nb);
            u64 nl = slen(num);
            if (14 + nl + 1 + bl + 1 > 108) { S1(NR_close, dfd); return -ENAMETOOLONG; }
            struct sockaddr_un t; t.family = 1;
            memcpy(t.path, "/proc/self/fd/", 14); memcpy(t.path + 14, num, nl);
            t.path[14 + nl] = '/'; memcpy(t.path + 15 + nl, h + sl, bl + 1);
            long r = S3(nr, fd, &t, 2 + 15 + nl + bl + 1);
            S1(NR_close, dfd);
            { static int said; if (said++ < 8) { char eb[24]; say(nr == NR_bind ? "aemu64: long unix socket path, bind via /proc/self/fd: " : "aemu64: long unix socket path, connect via /proc/self/fd: ");
                say(h + sl); say(r < 0 ? " failed, errno " : " ok"); if (r < 0) say(utoa((u64)-r, eb + sizeof eb)); say("\n"); } }
            return r;
        }
        struct sockaddr_un t; t.family = 1; memcpy(t.path, h, hl + 1);
        return S3(nr, fd, &t, 2 + hl + 1);
    }
    return S3(nr, fd, sa, len);
}

// On the phone every file of the image is the app's. Whom the guest gave a file under /data to (installd hands each
// app its data directory and on the next boot refuses one that reads as someone else's) is kept beside the file,
// in an attribute, and read back by stat.
#define OWN_ATTR "user.aemu.own"
static void own_put(long nr, long where, long uid, long gid) {        // nr: NR_lsetxattr / NR_setxattr / fsetxattr
    u32 v[2] = { 0, 0 };
    if ((u32)uid == 0xffffffffu || (u32)gid == 0xffffffffu) S4(nr + 3, where, OWN_ATTR, v, sizeof v);   // the matching get
    if ((u32)uid != 0xffffffffu) v[0] = (u32)uid;
    if ((u32)gid != 0xffffffffu) v[1] = (u32)gid;
    S5(nr, where, OWN_ATTR, v, sizeof v, 0);
}

#define P(i) ((const char *)a[i])

// ---------------------------------------------------------------------------------------------------- storage size
// The disk size the guest is told it has (<root>/dev/.aemu-storage, in bytes; absent = the phone's own). Read once.
// Added for AEmulator Plus (2026-11-19): the free space stays the phone's real free space, see statfs below.
static u64 g_stor;
static int g_stor_read;
static u64 storage_bytes(void) {
    if (g_stor_read) return g_stor;
    g_stor_read = 1;
    char p[512], d[24];
    if (g_rootlen > 400) return 0;
    memcpy(p, g_root, g_rootlen); memcpy(p + g_rootlen, "/dev/.aemu-storage", 19);
    long fd = S4(NR_openat, AT_FDCWD, p, 02000000, 0);
    if (fd < 0) return 0;
    long n = S3(NR_read, fd, d, sizeof d - 1); S1(NR_close, fd);
    if (n > 0) { d[n] = 0; g_stor = atou(d); }
    return g_stor;
}
// the guest's data disk and its sdcard views (not /system, /proc, /sys, /dev)
static int storage_path(const char *s) {
    return s && (pre(s, "/data") || pre(s, "/storage") || pre(s, "/sdcard") || pre(s, "/mnt/"));
}
// Added for AEmulator Plus (2026-12-07): the SD card has a size of its own, apart from the data disk's.
// <root>/dev/.aemu-sdcard: line 1 = the card's size in bytes, then one guest path per line (the paths that are the card).
// <root>/dev/.aemu-sdfree (optional): free bytes inside a card image, re-read at every statfs; absent = the phone's own free space
// of the card's folder. Either way the free space is never more than the phone really has and never more than the card.
static u64 g_sdsize;
static int g_sd_read;
static char g_sdp[1024];
static u64 sd_bytes(void) {
    if (g_sd_read) return g_sdsize;
    g_sd_read = 1;
    char p[512];
    if (g_rootlen > 400) return 0;
    memcpy(p, g_root, g_rootlen); memcpy(p + g_rootlen, "/dev/.aemu-sdcard", 18);
    long fd = S4(NR_openat, AT_FDCWD, p, 02000000, 0);
    if (fd < 0) return 0;
    long n = S3(NR_read, fd, g_sdp, sizeof g_sdp - 1); S1(NR_close, fd);
    if (n <= 0) return 0;
    g_sdp[n] = 0;
    g_sdsize = atou(g_sdp);
    long i = 0;
    while (g_sdp[i] && g_sdp[i] != 10) i++;
    long from = g_sdp[i] ? i + 1 : i;
    memmove(g_sdp, g_sdp + from, (u64)(n - from) + 1);   // keep the path lines only (and the NUL)
    return g_sdsize;
}
static int sd_path(const char *s) {
    if (!s) return 0;
    for (const char *l = g_sdp; *l; ) {
        long n = 0;
        while (l[n] && l[n] != 10) n++;
        if (n > 1) {
            long k = 0;
            while (k < n && s[k] == l[k]) k++;
            if (k == n && (s[n] == 0 || s[n] == '/')) return 1;
        }
        l += n + (l[n] ? 1 : 0);
    }
    return 0;
}
static u64 sd_free(void) {
    char p[512], d[24];
    if (g_rootlen > 400) return ~0ULL;
    memcpy(p, g_root, g_rootlen); memcpy(p + g_rootlen, "/dev/.aemu-sdfree", 18);
    long fd = S4(NR_openat, AT_FDCWD, p, 02000000, 0);
    if (fd < 0) return ~0ULL;
    long n = S3(NR_read, fd, d, sizeof d - 1); S1(NR_close, fd);
    if (n <= 0) return ~0ULL;
    d[n] = 0;
    return atou(d);
}
#include "../guest_fs.h"

#define X(i) guestfs_at((i) > 0 ? a[(i) - 1] : AT_FDCWD, P(i), b##i, PB(2), &err)
#define NEEDX(i) const char *h##i = X(i); if (!h##i && P(i)) return err

// 14: the connectivity module checks, when system_server loads it, the type, mode, owner and SELinux label of the
// pinned eBPF objects and of clatd, and aborts on anything else than what init and the policy of a real phone
// give them. Those answers for such a path (1), or 0 for any other.
static int g_l4s_off[8];    // fd + 1 of the sockets with TCP_ANDROID_L4S switched off
// Added for AEmulator Plus (2026-11-14): the state is kept per descriptor NUMBER, so it has to die with the descriptor.
// netd of 17 runs a self test at start (BpfHandler::init -> getsockoptTest) that switches L4S off on one socket, closes
// it and reads a fresh one: the new socket gets the same number, read back "off" and netd aborted (SIGABRT in
// getsockoptTest, every restart; system_server then waits for netd in NetdService.get until the watchdog kills it).
static void l4s_forget(long fd) { for (int i = 0; i < 8; i++) if (g_l4s_off[i] == (int)fd + 1) g_l4s_off[i] = 0; }
static int g_sockopt_said;
static const char *g_kver_src = "?";
static int g_dr_said;

// Added for AEmulator Plus (2026-11-15): the errno of the short-buffer read in netd's self test.
// getsockoptTest (libnetd_updatable, BpfHandler::init) reads SO_ANDROID_DROP_REASON into 8 bytes (must succeed, 0), then into
// 7 bytes and aborts unless that fails with EINVAL when the kernel version it goes by is above 6.0.65535 (6.1+), EPERM when
// it is lower (but 5.10+). The version is the one of the property ro.bpf.kver_override when that is set (a ROM made for an
// older kernel than 17's does it), else the release of uname(): the answer has to follow the same one, or netd aborts in
// every start (system_server then waits for netd in NetdService.get until the watchdog kills it).
#define NR_uname_ 160
static int prop_rd(long fd, u64 off, void *b, u64 n) { return S4(NR_pread64, fd, b, n, off) == (long)n; }
// a property of the guest's live property area (bionic's hybrid trie, v2), without a libc; 1 = found, value in out (92)
static int prop_read(const char *name, char *out) {
    if (!g_props[0]) return 0;
    long fd = S4(NR_openat, AT_FDCWD, g_props, 02000000, 0);
    if (fd < 0) return 0;
    int ok = 0;
    u32 hd[4], cur = 0;
    if (!prop_rd(fd, 0, hd, sizeof hd) || hd[2] != 0x504f5250u || hd[3] != 0xfc6ed0abu) goto done;
    for (const char *p = name;;) {
        const char *e = p; while (*e && *e != '.') e++;
        u32 sl = (u32)(e - p), node;
        if (!sl || !prop_rd(fd, 128 + (u64)cur + 16, &node, 4)) goto done;
        for (int guard = 0; ; guard++) {
            u32 h[5]; char nm[64]; int c;
            if (!node || guard > 4096 || !prop_rd(fd, 128 + (u64)node, h, sizeof h)) goto done;
            if (sl != h[0]) c = sl < h[0] ? -1 : 1;
            else {
                if (h[0] >= sizeof nm || !prop_rd(fd, 128 + (u64)node + 20, nm, h[0])) goto done;
                c = 0; for (u32 i = 0; i < sl && !c; i++) c = (u8)p[i] < (u8)nm[i] ? -1 : (u8)p[i] > (u8)nm[i] ? 1 : 0;
            }
            if (!c) { cur = node; break; }
            node = c < 0 ? h[2] : h[3];
        }
        if (!*e) break;
        p = e + 1;
    }
    {
        u32 pi, ser;
        if (!prop_rd(fd, 128 + (u64)cur + 4, &pi, 4) || !pi || !prop_rd(fd, 128 + (u64)pi, &ser, 4)) goto done;
        u32 len = ser >> 24; if (len > 91) len = 91;
        if (len && !prop_rd(fd, 128 + (u64)pi + 4, out, len)) goto done;
        out[len] = 0; ok = 1;
    }
done:
    S1(NR_close, fd);
    return ok;
}
// "a.b.c" the way netd reads it (sscanf "%u.%u.%u", at least two numbers): the kernel version word, 0 if it does not parse
static u32 kver_parse(const char *s) {
    u32 v[3] = { 0, 0, 0 }; int n = 0;
    while (n < 3) {
        if (*s < '0' || *s > '9') break;
        u64 x = 0; while (*s >= '0' && *s <= '9') x = x * 10 + (u64)(*s++ - '0');
        v[n++] = (u32)x;
        if (*s != '.') break;
        s++;
    }
    return n >= 2 ? (v[0] << 24) + (v[1] << 16) + v[2] : 0;
}
static u32 g_kver; static int g_kver_done;
static u32 guest_kver(const char **src) {
    static char ov[92]; static char un[390];
    if (!g_kver_done) {
        g_kver_done = 1;
        if (prop_read("ro.bpf.kver_override", ov) && ov[0]) { g_kver = kver_parse(ov); g_kver_src = "ro.bpf.kver_override"; }
        if (!g_kver && S1(NR_uname_, un) == 0) { if (!g_is32) kf_release_floor(un + 130); g_kver = kver_parse(un + 130); g_kver_src = "uname"; }
    }
    *src = g_kver_src;
    return g_kver;
}
// what the phone's kernel answers a read into a buffer shorter than 8 bytes: EINVAL from 6.1, EPERM before
static long drop_reason_short(void) {
    const char *src = "?";
    u32 kv = guest_kver(&src);
    long r = kv > 0x0600ffffu ? -EINVAL : -1 /*EPERM*/;
    if (!g_dr_said) {
        g_dr_said = 1;
        say("aemu64: getsockopt SO_ANDROID_DROP_REASON short buffer: kernel version "); hex(kv); say(" from "); say(src);
        say(r == -EINVAL ? ", EINVAL\n" : ", EPERM\n");
    }
    return r;
}
// Changed for AEmulator Plus (2026-12-05, second try): the log of the first try says what the developer preview of 17 / "18" (DP21,
// sdk 37.2) asks in netd's self test: the option is 4 bytes wide there, not 8. getsockoptTest reads it into 4 bytes (must succeed),
// then into 3 (must fail, the errno of drop_reason_short() above; "with short len 3 succeeded" is the abort of a refusal that did not
// come). The release of 17 does the same with 8 and 7. The width is therefore the one the first read of the process asks for (4 to
// 7 bytes: 4, 8 or more: 8); a read below it is refused like the phone's kernel does, a read of that width or more gets zeros and
// the optlen of the width. A first read below 4 bytes is refused too: the first try answered it with zeros (and so the 3 bytes after
// the 4 succeeded). Every call is logged (run/netd.log, the first 24), so that a later preview that asks something else shows it.
static u32 g_dr_width;
static int g_dr_calls;
static void dr_note(u32 len, long r) {
    if (g_dr_calls >= 24) return;
    g_dr_calls++;
    say("aemu64: getsockopt SO_ANDROID_DROP_REASON #"); hex((u64)g_dr_calls); say(" optlen "); hex(len);
    say(" width "); hex((u64)g_dr_width); say(" -> "); hex((u64)r); say("\n");
}
// the read itself: 0 and zeros, or -EINVAL / -EPERM
static long drop_reason_get(void *buf, u32 *optlen) {
    u32 len = *optlen;
    long r = 0;
    if (!g_dr_width && len >= 4) g_dr_width = len >= 8 ? 8 : 4;
    if (!g_dr_width || len < g_dr_width) r = drop_reason_short();
    else { memset(buf, 0, g_dr_width); *optlen = g_dr_width; }
    dr_note(len, r);
    return r;
}
static int bpf_perm(const char *p, u32 *mode, u32 *uid, u32 *gid, char *ctx /* 96 */) {
    static const char L[] = "u:object_r:";
    u64 n = 0;
    if (!p) return 0;
    if (seq(p, "/apex/com.android.tethering/bin/for-system")) { *mode = 040750; *uid = 1029 /* 16: clat, root before */; *gid = 1000; memcpy(ctx, "u:object_r:system_file:s0", 26); return 1; }
    if (seq(p, "/apex/com.android.tethering/bin/for-system/clatd")) { *mode = 0106755; *uid = *gid = 1029; memcpy(ctx, "u:object_r:clatd_exec:s0", 25); return 1; }
    if (!pre(p, "/sys/fs/bpf")) return 0;
    p += 11;
    memcpy(ctx, L, 11); memcpy(ctx + 11, "fs_bpf", 6); n = 17;
    *mode = 041777; *uid = 0; *gid = 0;
    if (*p == '/' && p[1]) {
        const char *d = ++p;
        ctx[n++] = '_';
        while (*p && *p != '/' && n < 80) ctx[n++] = *p++;
        if (*p == '/') {
            if (pre(p + 1, "map_")) *mode = 0100660; else if (pre(p + 1, "prog_")) *mode = 0100440; else return 0;
            *gid = 1000;
        }
        (void)d;
    } else if (*p) return 0;
    memcpy(ctx + n, ":s0", 4);
    return 1;
}


static long trap2(long nr, long *a, void *uc, char **pbp);

static int g_trace;

// madvise(MADV_DONTNEED) from a guest can take the phone's kernel down. Android's 6.1/6.6 kernels (page size
// migration, madvise_vma_pad_pages) ask, for such a call on the tail of a file mapping, whether the caller is the
// dynamic linker: they take the file the calling code is mapped from and build its path in a 64-byte buffer. A
// path that does not fit is an error pointer they do not check (strrchr on -ENAMETOOLONG: "Unable to handle kernel
// paging request at ffffffffffffffdc", panic). Every guest file lives under <app data>/files/images/<id>/root, and
// this program in the app's library directory: all too long. The linker of 15 makes exactly that call for the
// padding of every 16 KB-aligned library. So the call is made from a page that is no file at all (the kernel then
// answers "not the linker" before it looks at a path): one anonymous page inside the address window the filter
// lets through.
// Fixed for AEmulator Plus (2026-11-14): the page of the trampoline used to be one page at the fixed address IMAGE_BASE + 0xff000,
// the last page of the 1 MB window. The runner's .bss (g_pb and the other static buffers, 0xc5178 bytes) had grown to end at
// IMAGE_BASE + 0xffab8, i.e. over that page: the FIXED_NOREPLACE mapping failed with EEXIST, "no page for the madvise
// trampoline", and every guest program (linkerconfig, servicemanager, all the HALs...) exited with 127. Now the page is put
// after the end of the image (_end, which the linker defines), in a slot of 64 KB (a multiple of every arm64 page size, so
// a 16 KB or 64 KB kernel takes it as well), and the window the filter lets through is 4 MB (IMAGE_SPAN) so there is room
// for the image and the slot whatever the .bss grows to. The kernel's answer is in the message when no slot can be had.
#define TRAMP_BASE 0x2000000000UL
#define TRAMP_LEN  0x10000UL
extern char _end[];
static long (*g_tramp)(long nr, long a, long b, long c);
static void tramp_init(void) {
    static const u32 code[] = { 0xaa0003e8 /* mov x8, x0 */, 0xaa0103e0 /* mov x0, x1 */, 0xaa0203e1 /* mov x1, x2 */,
                                0xaa0303e2 /* mov x2, x3 */, 0xd4000001 /* svc #0 */, 0xd65f03c0 /* ret */ };
    u64 at = 0; long err = 0;
    for (u64 s = ((u64)_end + TRAMP_LEN - 1) & ~(TRAMP_LEN - 1); s + TRAMP_LEN <= TRAMP_BASE + (u64)IMAGE_SPAN; s += TRAMP_LEN) {
        u64 r = (u64)S6(NR_mmap, s, TRAMP_LEN, 3, 0x22 | 0x100000 /*PRIVATE|ANONYMOUS|FIXED_NOREPLACE*/, -1, 0);
        if (r == s) { at = s; break; }
        if (r >= (u64)-4095) err = -(long)r;
        else S2(NR_munmap, r, TRAMP_LEN);   // a kernel that does not know FIXED_NOREPLACE took it as a hint: not this one
    }
    if (!at) { char d[24]; die("no page for the madvise trampoline, errno ", utoa((u64)err, d + sizeof d)); }
    memcpy((void *)at, code, sizeof code);
    if (S3(NR_mprotect, at, TRAMP_LEN, 5) < 0) die("madvise trampoline cannot be made executable", "");
    for (u64 q = at; q < at + sizeof code; q += 4) { __asm__ volatile("dc cvau, %0" : : "r"(q)); __asm__ volatile("ic ivau, %0" : : "r"(q)); }
    __asm__ volatile("dsb ish; isb");
    g_tramp = (long (*)(long, long, long, long))at;
}

// Added for AEmulator Plus (2026-11-11): hyos_spawner dies in rustutils inherited_fd::init_once (canonicalize + read_dir +
// read_link over /proc/self/fd) with ENOENT. Every failing path call on /proc/self (and every failing path call of hyos_spawner itself) is appended as "proc-trace nr=N <path> ret=-errno" to
// <root>/dev/aemu-xattr.log (at most 400 lines), so the exact call and descriptor are on record.
// Added for AEmulator Plus (2026-11-11): "/proc/<pid>/fd" is what an O_PATH descriptor of /proc/self/fd reads as. bionic's realpath()
// (std::fs::canonicalize, hyos_spawner's inherited_fd::init_once) opens the path that way, reads the descriptor's link and then
// checks that the answer is the same file (fstat of the descriptor against stat of the answer): with "/dev/null" for the answer
// it never is, and realpath fails with ENOENT.
static int is_proc_fddir(const char *t) {
    if (!pre(t, "/proc/") || t[6] < '0' || t[6] > '9') return 0;
    const char *q = t + 6;
    while (*q >= '0' && *q <= '9') q++;
    return seq(q, "/fd");
}
static int is_spawner(void) { u64 n = slen(g_exe); return n >= 12 && seq(g_exe + n - 12, "hyos_spawner"); }
static void dbg_proc(long nr, const char *p, long r) {
    static int cnt;
    if (!g_rootlen || cnt >= 400) return;
    cnt++;
    char f[600], l[1100]; u64 o = 0; char d[24], *s;
    memcpy(f, g_root, g_rootlen); memcpy(f + g_rootlen, "/dev/aemu-xattr.log", 20);
    long fd = S4(NR_openat, AT_FDCWD, f, 02101 /*O_WRONLY|O_CREAT|O_APPEND*/, 0666);
    if (fd < 0) return;
    memcpy(l, "proc-trace nr=", 14); o = 14; s = utoa((u64)nr, d + sizeof d); memcpy(l + o, s, slen(s)); o += slen(s);
    l[o++] = ' '; { u64 n = slen(p); if (n > 800) n = 800; memcpy(l + o, p, n); o += n; }
    memcpy(l + o, " ret=-", 6); o += 6;
    s = utoa((u64)(-r), d + sizeof d); memcpy(l + o, s, slen(s)); o += slen(s); memcpy(l + o, " exe=", 5); o += 5; { u64 n = slen(g_exe); if (n > 150) n = 150; memcpy(l + o, g_exe, n); o += n; }
    l[o++] = '\n';
    S3(NR_write, fd, l, o); S1(NR_close, fd);
}

static long trap(long nr, long *a, void *uc) {
    char *pb = 0;
    long r = trap2(nr, a, uc, &pb);
    if (pb) pb_put(pb);
    if (r < 0 && r > -4096 && a[1] && (nr == NR_openat || nr == NR_newfstatat || nr == NR_statx || nr == NR_faccessat || nr == NR_readlinkat) &&
        (pre((const char *)a[1], "/proc/self") || is_spawner()))
        dbg_proc(nr, (const char *)a[1], r);
    return r;
}

#define PB(i) ((*pbp ? *pbp : (*pbp = pb_get())) + (i) * PATH_MAX)

// ENOBUFS on a send. The phone's kernel answers sendmsg/sendto on an AF_UNIX socket with -ENOBUFS when it cannot get memory
// for the message (or for its ancillary data). The 16:30 boot log shows system_server's very first write to the zygote socket
// (getAbiList) refused that way on every attempt ("Got error connecting to zygote ... No buffer space available"): no app process
// is ever started, ActivityManager loops on CryptKeeper and the boot never ends. A real Linux never leaves that to the program,
// so: raise this socket's send buffer once (plain SO_SNDBUF, clamped by net.core.wmem_max; the FORCE variant needs
// CAP_NET_ADMIN) and try again for up to half a second. The first refusal of a process goes to <root>/dev/aemu-enobufs.log with
// the kernel's limits and memory, so the cause is on record even when the retry does not help.
#define ENOBUFS 105
#define NR_nanosleep 101
static int g_enobufs_noted;
static void fput(long fd, const char *s) { S3(NR_write, fd, s, slen(s)); }
static void fnum(long fd, u64 v) { char b[24]; fput(fd, utoa(v, b + sizeof b)); }
static void fproc(long fd, const char *label, const char *path, long max, int keep_nl) {
    char v[128]; long f = S4(NR_openat, AT_FDCWD, path, 0, 0), n = 0;
    fput(fd, label);
    if (f >= 0) { n = S3(NR_read, f, v, max < (long)sizeof v ? max : (long)sizeof v); S1(NR_close, f); }
    if (n > 0) { if (!keep_nl) while (n > 0 && v[n - 1] == '\n') n--; S3(NR_write, fd, v, n); } else fput(fd, "?");
    fput(fd, keep_nl ? "" : " ");
}
static void enobufs_note(long nr, const long *a) {
    if (g_enobufs_noted++) return;
    static char lp[560];
    memcpy(lp, g_root, g_rootlen); memcpy(lp + g_rootlen, "/dev/aemu-enobufs.log", 22);
    long fd = S4(NR_openat, AT_FDCWD, lp, 02101 /*O_WRONLY|O_CREAT|O_APPEND*/, 0600);
    if (fd < 0) return;
    fput(fd, nr == NR_sendmsg ? "sendmsg" : "sendto"); fput(fd, " pid="); fnum(fd, (u64)S0(NR_getpid));
    fput(fd, " fd="); fnum(fd, (u64)a[0]);
    if (nr == NR_sendmsg && a[1]) {
        const struct msgh *m = (const struct msgh *)a[1];
        u64 tot = 0;
        for (u64 i = 0; m->iov && i < m->iovlen && i < 16; i++) tot += m->iov[i].len;
        fput(fd, " controllen="); fnum(fd, m->controllen); fput(fd, " iovlen="); fnum(fd, m->iovlen); fput(fd, " bytes="); fnum(fd, tot);
    } else { fput(fd, " bytes="); fnum(fd, (u64)a[2]); }
    int sb = 0; u32 sl = 4;
    if (S5(NR_getsockopt, a[0], 1 /*SOL_SOCKET*/, 7 /*SO_SNDBUF*/, &sb, &sl) == 0) { fput(fd, " sndbuf="); fnum(fd, (u64)sb); }
    fput(fd, "\n  ");
    fproc(fd, "wmem_default=", "/proc/sys/net/core/wmem_default", 32, 0);
    fproc(fd, "wmem_max=", "/proc/sys/net/core/wmem_max", 32, 0);
    fproc(fd, "optmem_max=", "/proc/sys/net/core/optmem_max", 32, 0);
    fput(fd, "\n");
    fproc(fd, "", "/proc/meminfo", 100, 1);            // MemTotal / MemFree / MemAvailable
    fput(fd, "\n");
    S1(NR_close, fd);
}
// A guest sendmsg whose msg_controllen is garbage is refused by the kernel with -ENOBUFS for good (controllen > optmem_max,
// checked before anything is read), no matter how often or how patiently it is retried. The 00:03 boot log: system_server's
// getAbiList write to the secondary zygote, iovlen=1 bytes=19, controllen=0x7c00000010: the low half (16 = CMSG_SPACE(0), the
// size of the unused cmsg buffer of LocalSocketImpl's socket_write_all) is what the guest meant, the high half is the top of
// a stack pointer left in the 64-bit field. Every send of that kind failed, ConnectException from the zygote connection,
// no app process ever started and the boot stalled for ever. A message with no control buffer carries no control data, and a
// control length that does not fit 32 bits is its low half: send a corrected copy (the guest's own header is left as it was).
static void msgh_fix(struct msgh *out, const struct msgh *in) {
    *out = *in;
    if (!out->control) out->controllen = 0;
    else if (out->controllen >> 32) out->controllen &= 0xffffffffUL;
}
static long send_retry(long nr, const long *a0) {
    long r, a[6];
    struct msgh fixed;
    for (int k = 0; k < 6; k++) a[k] = a0[k];
    if (nr == NR_sendmsg && a[1]) {
        const struct msgh *m = (const struct msgh *)a[1];
        if (m->controllen && (!m->control || (m->controllen >> 32))) { msgh_fix(&fixed, m); a[1] = (long)&fixed; }
    }
    for (int i = 0;; i++) {
        r = nr == NR_sendmsg ? S3(nr, a[0], a[1], a[2]) : S6(nr, a[0], a[1], a[2], a[3], a[4], a[5]);
        if (r != -ENOBUFS || i >= 100) return r;
        if (i == 0) {
            int sz = 1 << 20;
            enobufs_note(nr, a);
            S5(NR_setsockopt, a[0], 1 /*SOL_SOCKET*/, 7 /*SO_SNDBUF*/, &sz, 4);
        }
        struct { long s, ns; } ts = { 0, 5000000 };      // 5 ms
        S2(NR_nanosleep, &ts, 0);
    }
}

// Partition seat (ported for the fork): vmount also seats the partition roots and counts
// Magisk's own mounts; the seed list is <root>/dev/.aemu-partitions, planted by the host only
// for a seat boot, so a boot without it preprocesses vmount.h exactly as before.
#define VM_PARTROOTS 1
#include "../vmount.h"
#include "../guest_owner.h"
#include "../tunemu.h"          // Added for AEmulator Plus (2026-11-28): emulated /dev/net/tun

// Added for AEmulator Plus (2026-12-07): kf_close_range() closes through the runner's own close handler (kfeat.h)
static long trap2_base(long nr, long *a, void *uc, char **pbp);
struct kf_cx { void *uc; char **pbp; };
static long kf_close_cb(int fd, void *p) { struct kf_cx *c = (struct kf_cx *)p; long aa[6] = { fd, 0, 0, 0, 0, 0 }; return trap2_base(NR_close, aa, c->uc, c->pbp); }
static long trap2_base(long nr, long *a, void *uc, char **pbp) {
    int err = 0;
    switch (nr) {
    case 233 /* madvise */: {
        if (kf_madvise_standin((u64)a[2])) return kf_madvise_wipe((u64)a[0], (u64)a[1], (u64)a[2]);   // MADV_WIPEONFORK on a kernel without it (kfeat.h)
        // ART gives back the unused part of a thread's stack, everything below its stack pointer - which is where
        // the signal frame we return through is, for a thread that has no alternate signal stack (the handler itself runs
        // on a private stack, see on_sigsys). Those last pages are left alone.
        u64 lo = (u64)a[0], hi = lo + (u64)a[1], me = (u64)uc - 128 /* the signal frame: siginfo (128 bytes) comes right before the ucontext */;
        if (me >= lo && me < hi) {
            u64 cut = (me - 2048) & ~4095UL;
            if (cut <= lo) return 0;
            return g_tramp(nr, (long)lo, (long)(cut - lo), a[2]);
        }
        return g_tramp(nr, a[0], a[1], a[2]);
    }
    // Added for AEmulator Plus (2026-12-07), kfeat.h: a fork-style clone / clone3 / close_range on a kernel that lacks what the guest's libc expects
    case 220 /* clone */: return kf_fork(a[0], a[1], a[2], a[3], a[4]);
    case 435 /* clone3 */: return kf_clone3((const void *)a[0], (u64)a[1]);
    case 436 /* close_range */: { struct kf_cx cx = { uc, pbp }; return kf_close_range((u64)a[0], (u64)a[1], (u64)a[2], kf_close_cb, &cx); }
    case NR_openat: {
        char *b1 = PB(0);
        if (P(1)) {
            // 15: the linker finds its section of ld.config.txt by realpath("/proc/self/exe") - it opens the link (O_PATH)
            // and asks what the descriptor is. The link is this program on the phone, which to the guest reads as
            // /dev/null (no section: the built-in configuration without the modules' libraries, "library not found"
            // for everything that lives in an APEX).
            // Added for AEmulator Plus (2026-11-21): the same for another process (Magisk: is_client), see vmount.h
            if (g_vm && !g_is32) { char *ex = PB(1); if (vm_proc_exe(P(1), ex)) { const char *h = xl(ex, b1, &err); if (h) return S4(nr, AT_FDCWD, h, a[2], a[3]); } }
            if (!g_is32 && g_exe[0] && seq(P(1), "/proc/self/exe")) { const char *h = xl(g_exe, b1, &err); if (h) return S4(nr, AT_FDCWD, h, a[2], a[3]); }
            // the control files of those cgroup directories: nothing is in a group (killProcessGroup has no one
            // to wait for), writes are taken, and the directories stay empty for rmdir
            if (pre(P(1), "/sys/fs/cgroup/")) {
                const char *l = P(1);
                for (const char *c = P(1); *c; c++) if (*c == '/' && c[1]) l = c + 1;
                if (!pre(l, "uid_") && !pre(l, "pid_") && l[0] != '.') return S4(NR_openat, AT_FDCWD, "/dev/null", a[2] & 02000003, 0);
            }
            if (P(1)[0] == '/' && P(1)[1] == 'd') {
                // Added for AEmulator Plus (2026-11-19): nodes only an emulator has are absent, as on a phone (never created either)
                if (seq(P(1), "/dev/qemu_pipe") || seq(P(1), "/dev/goldfish_pipe") || seq(P(1), "/dev/socket/qemud") ||
                    seq(P(1), "/dev/qemu_trace")) return -2;     // ENOENT
                if (pre(P(1), "/dev/ashmem")) {
                    return ashmem_open(a[2]);
                }
                if (seq(P(1), "/dev/ion")) return S2(NR_memfd_create, "aemu-iondev", (a[2] & 02000000) ? 1 : 0);
                if (seq(P(1), "/dev/dma_heap/system") || seq(P(1), "/dev/dma_heap/system-uncached"))
                    return S2(NR_memfd_create, "aemu-dmaheap", (a[2] & 02000000) ? 1 : 0);
                if (seq(P(1), "/dev/binder") || seq(P(1), "/dev/hwbinder") || seq(P(1), "/dev/vndbinder")) return binder_open(a[2], P(1));
                if (tun_is_node(P(1))) return tun_open(a[2]);     // Added for AEmulator Plus (2026-11-28): see tunemu.h
                if (seq(P(1), "/dev/input/aemu-touchpad")) return input_open_at(g_pad, IN_PAD, a[2]);
                if (seq(P(1), "/dev/input/aemu-keyboard")) return input_open_at(g_kbd, IN_KBD, a[2]);
                if (seq(P(1), "/dev/input/aemu-spen")) return input_open_at(g_spen, IN_SPEN, a[2]);
                if (pre(P(1), "/dev/input/event")) return input_open(a[2]);
            }
            u64 pl = slen(P(1));
            if (pre(P(1), "/proc/") && ((pl >= 13 && seq(P(1) + pl - 13, "/attr/current")) || (pl >= 10 && seq(P(1) + pl - 10, "/attr/exec")))) {
                return fake_memfile("aemu-attr", "u:r:su:s0\n", 10);
            }
            // 11: zygote keeps the trace marker open and stats every descriptor it takes into a fork; the phone lets
            // an app write there but not stat it. Nothing reads the guest's trace: /dev/null (zygote allows that one too)
            if (P(1)[1] == 's' && (seq(P(1), "/sys/kernel/tracing/trace_marker") || seq(P(1), "/sys/kernel/debug/tracing/trace_marker")))
                return S4(nr, AT_FDCWD, "/dev/null", a[2], 0);
            if (seq(P(1), "/proc/meminfo")) { long r = meminfo_open(); if (r >= 0) return r; }
            if (seq(P(1), "/proc/self/maps")) { long r = maps_open(P(1)); if (r >= 0) return r; }
            if (g_is32 && pre(P(1), "/proc/")) {         // (by any of its names: self, thread-self, the process id,
                const char *m = P(1) + 6;               // and the main thread's own entry, which is what ART 15 reads)
                u64 me = (u64)S0(NR_getpid);
                int mine = 0;
                if (pre(m, "self/")) { m += 5; mine = 1; }
                else if (pre(m, "thread-self/")) { m += 12; mine = 1; }
                else if (m[0] >= '1' && m[0] <= '9') {
                    const char *e = m; while (*e >= '0' && *e <= '9') e++;
                    if (*e == '/' && atou(m) == me) { m = e + 1; mine = 1; }
                }
                if (mine && pre(m, "task/")) {
                    const char *e = m + 5; while (*e >= '0' && *e <= '9') e++;
                    if (*e == '/' && atou(m + 5) == me) m = e + 1; else mine = 0;
                }
                if (mine && seq(m, "stat")) { long r = selfstat_open(); if (r >= 0) return r; }
            }
            if (pre(P(1), "/proc/") && P(1)[6] >= '1' && P(1)[6] <= '9' && pl >= 14 && seq(P(1) + pl - 7, "/status")) {
                long r = status_open(P(1), PB(1), PB(2));
                if (r != -1) return r;
            }
            if (seq(P(1), "/sys/fs/selinux/enforce")) {
                return fake_memfile("aemu-enforce", "0\n", 2);
            }
            // 17: the build check at boot compares the kernel's policy version with the framework matrix (>= 30) and
            // puts "There's an internal problem with your device" on the screen when it cannot read one
            if (seq(P(1), "/sys/fs/selinux/policyvers")) return fake_memfile("aemu-policyvers", "30", 2);
            // servicemanager of 11 stops unless it can open SELinux's status page; for it alone a permissive SELinux
            // is shown: the page (all zeros: not enforcing, no policy reloads) and "unknown classes are allowed",
            // which is how every check of its then ends, there being no policy to look a class up in
            if (g_selinux && seq(P(1), "/sys/fs/selinux/status")) { static char page[4096]; return fake_memfile("aemu-sestatus", page, sizeof page); }
            if (g_selinux && seq(P(1), "/sys/fs/selinux/deny_unknown")) return fake_memfile("aemu-deny", "0\n", 2);
        }
        NEEDX(1);
        return guestfs_open(a[0], h1, a[2], a[3], PB(2));
    }
    case NR_newfstatat: {
        // fstat as newer C libraries make it (qemu-arm's does): the same answers as for fstat
        if ((a[3] & 0x1000 /*AT_EMPTY_PATH*/) && P(1) && !P(1)[0]) { long f[6] = { a[0], a[2], 0, 0, 0, 0 }; return trap2(NR_fstat, f, uc, pbp); }
        char *b1 = PB(0);
        if (P(1)) {
            // Added for AEmulator Plus (2026-11-21): the same for another process (Magisk: is_client), see vmount.h
            if (g_vm && !g_is32) { char *ex = PB(1); if (vm_proc_exe(P(1), ex)) { const char *h = xl(ex, b1, &err); if (h) return S4(nr, AT_FDCWD, h, a[2], a[3]); } }
            if (!g_is32 && g_exe[0] && seq(P(1), "/proc/self/exe")) { const char *h = xl(g_exe, b1, &err); if (h) return S4(nr, AT_FDCWD, h, a[2], a[3]); }
            if (seq(P(1), "/dev/binder") || seq(P(1), "/dev/hwbinder") || seq(P(1), "/dev/vndbinder") || pre(P(1), "/dev/ashmem")) {
                struct kstat *st = (struct kstat *)a[2];
                memset(st, 0, sizeof *st);
                st->st_mode = 0020666; // S_IFCHR | 0666
                st->st_rdev = 0x102; st->st_dev = 6; // one device for the node and every region: Chromium compares st_dev
                st->st_nlink = 1;
                return 0;
            }
            u64 pl = slen(P(1));
            if (pre(P(1), "/proc/") && pl >= 13 && seq(P(1) + pl - 13, "/attr/current")) {
                struct kstat *st = (struct kstat *)a[2];
                memset(st, 0, sizeof *st);
                st->st_mode = 0100666; // S_IFREG | 0666
                st->st_size = 10;
                st->st_nlink = 1;
                return 0;
            }
            { u32 bm, bu, bg; char bc[96];
              if (bpf_perm(P(1), &bm, &bu, &bg, bc)) {
                struct kstat *st = (struct kstat *)a[2];
                memset(st, 0, sizeof *st);
                st->st_mode = bm; st->st_uid = bu; st->st_gid = bg; st->st_nlink = 1;
                return 0;
              } }
            if (seq(P(1), "/sys/fs/selinux/enforce")) {
                struct kstat *st = (struct kstat *)a[2];
                memset(st, 0, sizeof *st);
                st->st_mode = 0100666;
                st->st_size = 2;
                st->st_nlink = 1;
                return 0;
            }
        }
        NEEDX(1);
        long r = S4(nr, a[0], h1, a[2], a[3]);
        if (r == 0) {
            struct kstat *st = (struct kstat *)a[2];
            u32 own[2];

            fake_owner(st);
            if ((P(1) && pre(P(1), "/data/") &&
                 S4((a[3] & 0x100) ? NR_lgetxattr : NR_getxattr, h1, OWN_ATTR, own, sizeof own) == sizeof own) ||
                relative_directory_owner(a[0], h1, a[3], st, own)) {
                st->st_uid = own[0]; st->st_gid = own[1];
            } else if (g_uid >= 10000 && st->st_uid == 0 && a[1] && (pre(P(1), "/data/data/") || pre(P(1), "/data/user/"))) {
                st->st_uid = (u32)g_uid; st->st_gid = (u32)g_gid;
            }
        }
        return r;
    }
    case NR_fstat: {
        if (is_binder_fd((int)a[0])) {
            struct kstat *st = (struct kstat *)a[1];
            memset(st, 0, sizeof *st);
            st->st_mode = 0020666; // S_IFCHR | 0666
            st->st_rdev = 0x101;
            st->st_nlink = 1;
            return 0;
        }
        long r = S2(nr, a[0], a[1]);
        if (r == 0) {
            struct kstat *st = (struct kstat *)a[1];
            if ((st->st_mode & 0170000) == 0100000 && !st->st_nlink && is_ashmem_fd((int)a[0])) {
                st->st_mode = 0020666; // S_IFCHR | 0666: libcutils checks that a region is the ashmem device
                st->st_rdev = 0x102; st->st_dev = 6; // one device for the node and every region: Chromium compares st_dev
                st->st_nlink = 1;
            }
            // the log as a pipe (and its copies, which qemu-arm keeps): zygote (8.0+) takes no pipes into a fork;
            // to it this is /dev/null, as on a phone
            if (g_logpipe && (st->st_mode & 0170000) == 0010000 && (st->st_ino == g_logino || st->st_ino == g_inino) && st->st_dev == g_logdev) {
                st->st_mode = 0020666; st->st_rdev = 0x103;
            }
            fake_owner(st);
        }
        return r;
    }
    case NR_faccessat: {     // NOT faccessat2 (439): it is trapped only to answer ENOSYS (falls out of the switch), so glibc retries with this case; translating 439 here made a 32-bit guest's own access("/dev/urandom") loop forever (0.0.0.3.5+)
        char *b1 = PB(0);
        if (P(1)) {
            if (seq(P(1), "/dev/binder") || seq(P(1), "/dev/hwbinder") || seq(P(1), "/dev/vndbinder") || pre(P(1), "/dev/ashmem")) {
                return 0;
            }
            u64 pl = slen(P(1));
            if (pre(P(1), "/proc/") && pl >= 13 && seq(P(1) + pl - 13, "/attr/current")) return 0;
            // 14: ART refuses to load a dex file the app could write ("Writable dex file ... is not allowed"); every
            // file of the image is the host app's own, so what a phone keeps read-only for apps reads as such
            // Added for AEmulator Plus (2026-11-29): the WebView zygote and the relro creator run as 1053 / 1073 (below 10000, so the
            // test after this one lets them through for /data/) and ART of 14+ then refuses the WebView package it loads:
            // "Attempt to load writable dex file: /data/app/.../WebViewGoogle.apk", the zygote dies, no relro file is made
            // ("failed to create relro file") and no app gets a WebView. On a phone the package belongs to system (1000) with
            // mode 644, so no other id can write it; here every file is the host app's own, so access(W_OK) said yes.
            if ((a[2] & 2) && g_uid != 0 && g_uid != 1000 && g_uid < 10000 && pre(P(1), "/data/app/")) return -13;
            if ((a[2] & 2) && g_uid != 0 && (g_uid >= 10000 || !pre(P(1), "/data/")) && (pre(P(1), "/system/") || pre(P(1), "/system_ext/") || pre(P(1), "/product/")
                || pre(P(1), "/vendor/") || pre(P(1), "/odm/") || pre(P(1), "/apex/") || pre(P(1), "/mi_ext/") || pre(P(1), "/my_") /*ColorOS*/ || pre(P(1), "/vgc/") /*vivo*/ || pre(P(1), "/data/app/"))) return -13;
            if (seq(P(1), "/sys/fs/selinux/enforce")) return 0;
        }
        NEEDX(1);
        {
            long r = S4(nr, a[0], h1, a[2], a[3]);
            // Android 17 hosts: access(R_OK) on a path of the image can come back EACCES although the app owns the file
            // and open() still serves it (libselinux of 14 probes every *_service_contexts with R_OK, finds none, hands
            // servicemanager a null handle and it aborts). A read probe is answered by opening the path for reading;
            // if that is refused too, the refusal is real and stays.
            if (r == -13 /*EACCES*/ && h1 && (a[2] & 4) && !(a[2] & 3)) {
                long fd = S4(NR_openat, a[0], h1, 02000000 /*O_RDONLY|O_CLOEXEC*/, 0);
                if (fd >= 0) { S1(NR_close, fd); return 0; }
            }
            // The same for access(X_OK) (no write bit asked): a file of the image with an execute bit is executable for the guest
            if (r == -13 /*EACCES*/ && h1 && (a[2] & 1) && !(a[2] & 2) && xok_by_mode(h1)) return 0;
            return r;
        }
    }
    // Modified for AEmulator Plus (2026-11-12): bionic of 16+ makes fchmodat(dirfd, path, mode, AT_SYMLINK_NOFOLLOW) out of
    // openat(O_PATH|O_NOFOLLOW) and chmod("/proc/self/fd/<n>"). The phone's SELinux policy refuses an app that chmod through
    // that magic link (EACCES), while a chmod of the very same file by its path is allowed (the app does it itself all the
    // time). It took down zygote ("fchmodat failed for /sys/fs/cgroup/system/uid_1000/.: Permission denied", then
    // createProcessGroup(uid=1000) fails, system_server aborts, zygote gets SIGKILL) and linkerconfig ("Failed to update
    // permission of /linkerconfig/ld.config.txt"). The link is read here and the chmod made on the file it names.
    case NR_fchmodat: case 452 /* fchmodat2 */: {
        if (P(1) && pre(P(1), "/proc/self/fd/")) {
            char *t = PB(1);
            long n = S4(NR_readlinkat, AT_FDCWD, P(1), t, PATH_MAX - 1);
            if (n > 1 && t[0] == '/') {
                t[n] = 0;
                if (!guestfs_visible(t)) return -GUESTFS_EACCES;
                // (an open file that was deleted reads "<path> (deleted)": nothing to chmod then)
                long r = S4(NR_fchmodat, AT_FDCWD, t, vm_mode_fix(NR_fchmodat, AT_FDCWD, t, a[2]), 0);
                if (r != -13 /* EACCES */) return r;     // (refused by path too: the original call below tells why)
            }
        }
        char *b1 = PB(0);
        NEEDX(1);
        if (!guestfs_write_allowed(a[0], h1, 1, PB(2))) return -GUESTFS_EACCES;
        // (fchmodat2 is not in the filter before this change: bionic of 17 calls it first for AT_SYMLINK_NOFOLLOW, so
        // chmod("/linkerconfig/ld.config.txt") reached the phone's own, root-owned /linkerconfig with the guest path: EACCES.
        // The flags are not passed on: a link in the image is not followed by the path call either)
        return S4(NR_fchmodat, a[0], h1, vm_mode_fix(NR_fchmodat, a[0], h1, a[2]), 0);
    }
    case NR_mkdirat: case NR_unlinkat: case NR_utimensat: case NR_mknodat:
    case NR_statx: {
        char *b1 = PB(0);
        NEEDX(1);
        // Fix for module installs (LSPosed): `mkdir -p /data/adb/modules_update/<id>` (busybox) makes "/" first and accepts only EEXIST.
        // An existing path is EEXIST for the kernel whatever the caller may write, but the ownership check below answered EACCES for
        // "/" (it has no parent, so it fell back to the working directory, which for the Magisk app's installer is the phone's own),
        // the mkdir -p stopped there and the module directory was never made ("mkdir: can't create directory '/'").
        if (nr == NR_mkdirat) {
            long ex = S4(NR_openat, a[0], h1, GUESTFS_O_PATH | GUESTFS_O_CLOEXEC | GUESTFS_O_NOFOLLOW, 0);
            if (ex >= 0) { S1(NR_close, ex); return -17; /* EEXIST */ }
        }
        if (nr != NR_statx && !guestfs_write_allowed(a[0], h1,
                nr == NR_fchmodat || (nr == NR_utimensat && !(a[3] & 0x100)), PB(2))) {
            return -GUESTFS_EACCES;
        }
        // Added for AEmulator Plus (2026-11-21): the emulated root keeps the owner bits (vmount.h, vm_mode_fix)
        return S5(nr, a[0], h1, vm_mode_fix(nr, a[0], h1, a[2]), a[3], a[4]);
    }
    case NR_fchown: own_put(7 /*fsetxattr*/, a[0], a[1], a[2]); return 0;
    case NR_fchownat: {
        char *b1 = PB(0);
        if (P(1) && pre(P(1), "/data/")) {
            NEEDX(1);
            own_put((a[4] & 0x100) ? NR_lsetxattr : NR_setxattr, (long)h1, a[2], a[3]);
        }
        return 0;
    }
    case NR_readlinkat: {
        if (P(1)) {
            if (g_vm) {      // Added for AEmulator Plus (2026-11-21): /proc/<pid>/exe of another guest process, see vmount.h
                char *ex = PB(1);
                if (vm_proc_exe(P(1), ex)) { u64 n = slen(ex); if (n > (u64)a[3]) n = (u64)a[3]; memcpy((void *)a[2], ex, n); return (long)n; }
            }
            if (seq(P(1), "/proc/self/exe") && g_exe[0]) {
                u64 n = slen(g_exe); if (n > (u64)a[3]) n = (u64)a[3];
                memcpy((void *)a[2], g_exe, n); return (long)n;
            }
        }
        // an open binder device is that device (here it is a socket): zygote of 8.0+ names every descriptor it has
        // before a fork
        if (P(1) && pre(P(1), "/proc/self/fd/")) {
            int bfd = (int)atou(P(1) + 14);
            if (is_binder_fd(bfd)) {
                const char *sk = sock_for_fd(bfd);
                const char *dn = seq(sk, g_hwbsock) ? "/dev/hwbinder" : seq(sk, g_vndbsock) ? "/dev/vndbinder" : "/dev/binder";
                u64 n = slen(dn); if (n > (u64)a[3]) n = (u64)a[3];
                memcpy((void *)a[2], dn, n); return (long)n;
            }
        }
        char *b1 = PB(0), *t = PB(1);
        NEEDX(1);
        long r = S4(nr, a[0], h1, t, PATH_MAX - 1);
        if (r < 0) return r;
        t[r] = 0;
        if (g_logpipe && pre(P(1), "/proc/") && pre(t, "pipe:")) { memcpy(t, "/dev/null", 10); r = 9; }
        if (pre(P(1), "/proc/") && t[0] == '/') {
            // what an open descriptor is: zygote (8.0+) lists its own before every fork and aborts on a file it does
            // not know. Its output is our log on the phone, outside the image: to the guest that is /dev/null.
            const char *q = P(1) + 6; while (*q && *q != '/') q++;
            if (pre(q, "/fd/")) {
                if (pre(t, "/memfd:aemu-ashmem")) memcpy(t, "/dev/ashmem", 12);
                else if (!(pre(t, g_root) && (t[g_rootlen] == '/' || !t[g_rootlen])) && !pre(t, "/dev/") &&
                         !(g_sdlen && pre(t, g_sd)) && !is_proc_fddir(t)) memcpy(t, "/dev/null", 10);
            }
        }
        unxl(t);
        u64 n = slen(t); if (n > (u64)a[3]) n = (u64)a[3];
        memcpy((void *)a[2], t, n);
        return (long)n;
    }
    case NR_symlinkat: {             // target, newdirfd, linkpath: an absolute target is re-rooted
        char *b0 = PB(0), *b2 = PB(1);
        const char *h0 = xl(P(0), b0, &err);

        if (!h0 && P(0)) return err;
        NEEDX(2);
        if (!guestfs_write_allowed(a[1], h2, 0, PB(2))) return -GUESTFS_EACCES;
        long r = S3(nr, h0, a[1], h2);
        // a child zygote (app zygote, webview_zygote) hides the apps' data under tmpfs mounts, which are not made
        // here, and then links user 0 again: the link is still there
        if (r == -17 && seq(P(2), "/data/user/0")) return 0;
        return r;
    }
    case NR_linkat: case NR_renameat: case NR_renameat2: {
        char *b1 = PB(0), *b3 = PB(1);
        NEEDX(1); NEEDX(3);
        if (!guestfs_write_allowed(a[0], h1, nr == NR_linkat && (a[4] & 0x400), PB(2)) ||
            !guestfs_write_allowed(a[2], h3, 0, PB(2))) return -GUESTFS_EACCES;
        return S5(nr, a[0], h1, a[2], h3, a[4]);
    }
    case GUESTFS_FCHDIR:
        if (!guestfs_owned_fd(a[0], PB(0))) return -GUESTFS_EACCES;
        return S1(nr, a[0]);
    case NR_chdir: {
        char *b0 = PB(0);
        int owned;

        NEEDX(0);
        owned = guestfs_target_owned(AT_FDCWD, h0, 1, PB(2));
        if (owned <= 0) return owned ? owned : -GUESTFS_EACCES;
        return S1(nr, h0);
    }
    case NR_statfs:
        if (g_selinux && (seq(P(0), "/sys/fs/selinux") || seq(P(0), "/sys/fs/selinux/"))) {     // "selinuxfs is mounted here"
            memset((void *)a[1], 0, 120);
            *(u64 *)a[1] = 0xf97cff8cUL;
            return 0;
        }
        /* fallthrough */
    case NR_truncate:
    case NR_setxattr: case NR_lsetxattr: case NR_getxattr: case NR_lgetxattr: case NR_listxattr: case NR_llistxattr:
    case NR_removexattr: case NR_lremovexattr: {
        char *b0 = PB(0);
        // no SELinux here: a label is "set" (a child zygote labels the data directories it thinks it mounted)
        if ((nr == NR_setxattr || nr == NR_lsetxattr) && a[1] && seq((const char *)a[1], "security.selinux")) return 0;
        if ((nr == NR_getxattr || nr == NR_lgetxattr) && a[1] && seq((const char *)a[1], "security.selinux")) {
            u32 bm, bu, bg; char bc[96];
            if (bpf_perm(P(0), &bm, &bu, &bg, bc)) {
                u64 n = slen(bc) + 1;
                if (!a[3]) return (long)n;
                if ((u64)a[3] < n) return -34;      // ERANGE
                memcpy((void *)a[2], bc, n);
                return (long)n;
            }
        }
        NEEDX(0);
        if ((nr == NR_truncate || nr == NR_setxattr || nr == NR_lsetxattr ||
             nr == NR_removexattr || nr == NR_lremovexattr) &&
            !guestfs_write_allowed(AT_FDCWD, h0, nr != NR_lsetxattr && nr != NR_lremovexattr, PB(2))) {
            return -GUESTFS_EACCES;
        }
        long r = S5(nr, h0, a[1], a[2], a[3], a[4]);
        // (a label the phone does not give out: the child zygotes of 15 read the labels of the data directories
        // before they "mount" over them and die without one - "Unable to getfilecon on /data/user")
        if ((nr == NR_getxattr || nr == NR_lgetxattr) && r < 0 && r != -34 && r != -2 && a[1] && seq((const char *)a[1], "security.selinux")) {
            static const char lab[] = "u:object_r:system_data_file:s0";
            if (!a[3]) return sizeof lab;
            if ((u64)a[3] < sizeof lab) return -34;
            memcpy((void *)a[2], lab, sizeof lab);
            return sizeof lab;
        }
        if (nr == NR_statfs && r == 0) {
            // a nearly full phone reads as a nearly full guest disk (no dropbox, low-storage modes): the guest's disk
            // is what is still free plus as much again
            u64 *s = (u64 *)a[1];               /* type, bsize, blocks, bfree, bavail */
            u64 sdw = sd_bytes();
            u64 want = storage_bytes();
            if (sdw && s[1] && sd_path(P(0))) {
                // the SD card: its own size; free = the phone's free space (or the card image's), never more than the card
                u64 fr = s[4] * s[1], ov = sd_free();
                if (ov != ~0ULL && ov < fr) fr = ov;
                if (fr > sdw) fr = sdw;
                s[2] = sdw / s[1]; s[3] = s[4] = fr / s[1];
            } else
            if (want && s[1] && storage_path(P(0))) {
                // a disk of the chosen size whose free space is the phone's own free space (never more than the disk):
                // used = size - free, so the guest cannot be told it may store more than the phone holds
                u64 fr = s[4] * s[1];
                if (fr > want) fr = want;
                s[2] = want / s[1]; s[3] = s[4] = fr / s[1];
            } else
            if (s[4] && s[2] > 2 * s[4]) { s[2] = 2 * s[4]; if (s[3] > s[2]) s[3] = s[2]; }
        }
        return r;
    }
    case NR_inotify_add_watch: {
        char *b1 = PB(0);
        NEEDX(1);
        return S3(nr, a[0], h1, a[2]);
    }
    case NR_sysinfo_: return sysinfo_fake((void *)a[0]);
    case NR_getcwd: {
        char *t = PB(0);
        long r = S2(nr, t, PATH_MAX);
        if (r < 0) return r;
        if (!guestfs_visible(t)) return -GUESTFS_ENOENT;
        unxl(t);
        u64 n = slen(t) + 1;
        if (n > (u64)a[1]) return -34; /* ERANGE */
        memcpy((void *)a[0], t, n);
        return (long)n;
    }
    case NR_bind: case NR_connect:
        if (is_nl_fd((int)a[0])) return 0;
        if (nr == NR_connect) { long hr = g_tunflag[0] ? tun_connect(a[0], (const void *)a[1], (u64)a[2]) : nh_connect(a[0], (const void *)a[1], (u64)a[2]); if (hr != NH_PASS) return hr; }   // HTTP debugger / emulated VPN capture (tunemu.h)
        if (a[1] && *(u16 *)a[1] == 16) {           // a real netlink socket: binding to groups is not for an app
            long r = S3(nr, a[0], a[1], a[2]);
            return r < 0 && nr == NR_bind ? 0 : r;
        }
        return unix_addr(nr, a[0], (const struct sockaddr_un *)a[1], (u64)a[2], PB(0));
    case NR_getsockname: {
        // Added for AEmulator Plus (2026-11-03): an emulated netlink socket is an AF_UNIX socketpair end, so the real call answers
        // with an unnamed AF_UNIX address (2 bytes). libnl's nl_connect() reads the local address back after bind() and fails with
        // NLE_NOADDR unless it is a sockaddr_nl, so genl_connect() failed; libnetworkstackutilsjni.so of 17 calls it in JNI_OnLoad
        // (generic netlink family "nl_android_apf") and returns JNI_ERR for uid 1073: the network stack process died, system_server
        // threw "Lost network stack" and zygote exited with 137. Answer like a netlink socket the kernel has bound itself.
        if (is_nl_fd((int)a[0])) {
            if (!a[1] || !a[2]) return -14; /* EFAULT */
            struct { u16 family; u16 pad; u32 pid; u32 groups; } nl = { 16 /*AF_NETLINK*/, 0, (u32)S0(NR_getpid), 0 };
            u32 have = *(u32 *)a[2], n = have < sizeof nl ? have : (u32)sizeof nl;
            memcpy((void *)a[1], &nl, n);
            *(u32 *)a[2] = (u32)sizeof nl;
            return 0;
        }
        long r = S3(nr, a[0], a[1], a[2]);
        if (r == 0 && a[1] && a[2] && *(u32 *)a[2] > 2) sockaddr_to_guest((struct sockaddr_un *)a[1], (u32 *)a[2]);
        return r;
    }
    case NR_getpeername: {
        long r = S3(nr, a[0], a[1], a[2]);
        if (r == 0 && a[1] && a[2] && *(u32 *)a[2] > 2) sockaddr_to_guest((struct sockaddr_un *)a[1], (u32 *)a[2]);
        return r;
    }
    case NR_dup3: {
        // zygote's children put /dev/null back over every descriptor that "was /dev/null": the log stays where it is
        if (g_logino && a[0] != a[1]) {
            struct kstat st;
            if (S2(NR_fstat, a[1], &st) == 0 && st.st_ino == g_logino && st.st_dev == g_logdev &&
                S2(NR_fstat, a[0], &st) == 0 && (st.st_mode & 0170000) == 0020000 && st.st_rdev == 0x103) return a[1];
        }
        {
            long r = S3(nr, a[0], a[1], a[2]);
            if (r >= 0) l4s_forget(r);              // the target descriptor is a different socket now
            return r;
        }
    }
    case NR_close: {
        if (is_nl_fd((int)a[0])) nl_close((int)a[0]);
        if (is_binder_fd((int)a[0])) binder_closed((int)a[0]);
        if (a[0] < sizeof g_ashfd) g_ashfd[a[0]] = 0;
        rb_closed(a[0]);
        l4s_forget((long)a[0]);
        return S1(nr, a[0]);
    }
    case 21 /* epoll_ctl */:
        if (rb_is(a[2])) return rb_epoll_ctl(a[0], a[1], a[2], (void *)a[3]);
        return S4(nr, a[0], a[1], a[2], a[3]);
    case 73 /* ppoll */:
        return rb_ppoll(a);
    case NR_execve:
        return do_exec(P(0), (char *const *)a[1], (char *const *)a[2]);
    case 281 /* execveat(dirfd, path, argv, envp, flags) */: {
        const char *pp = P(1);
        if (pp && pp[0] == '/') return do_exec(pp, (char *const *)a[2], (char *const *)a[3]);   // absolute: the dirfd does not matter
        if ((a[4] & 0x1000 /*AT_EMPTY_PATH*/) && (!pp || !pp[0])) {                         // fexecve(): the file by its descriptor
            static char fl[40], ft[PATH_MAX]; char t[24];
            const char *d = utoa((u64)(u32)a[0], t + sizeof t);
            memcpy(fl, "/proc/self/fd/", 14); memcpy(fl + 14, d, slen(d) + 1);
            long n = S4(NR_readlinkat, AT_FDCWD, fl, ft, PATH_MAX - 1);
            if (n < 2 || ft[0] != '/') return -ENOENT;
            ft[n] = 0;
            return do_exec(ft, (char *const *)a[2], (char *const *)a[3]);                    // (a host path: xl leaves it as it is)
        }
        if (pp && (int)a[0] == -100 /*AT_FDCWD: arrives zero-extended from 32 bits*/) return do_exec(pp, (char *const *)a[2], (char *const *)a[3]);
        return -ENOSYS;                                                                        // relative to another directory: not supported
    }
    case NR_ioctl:
        { long tr; if (g_tunsock[0] && tun_ioctl((int)a[0], (u32)a[1], (u64)a[2], &tr)) return tr; }   // Added for AEmulator Plus (2026-11-28): see tunemu.h
        if (a[1] == 0x8933 && a[2] && seq(g_exe, "/system/bin/netd") && seq((const char *)a[2], "eth0")) {
            long result = S3(nr, a[0], a[1], a[2]);

            if (result < 0) *(int *)(a[2] + 16) = 2;
            return 0;
        }
        if (((a[1] >> 8) & 0xff) == ASHMEM_MAGIC) return ashmem_ioctl((int)a[0], (u32)a[1], (u64)a[2]);
        if (((a[1] >> 8) & 0xff) == 'I' && is_ion_fd((int)a[0])) return ion_ioctl((u32)a[1], (u64)a[2]);
        if (((a[1] >> 8) & 0xff) == 'E' && is_input_fd((int)a[0])) return input_ioctl(input_kind((int)a[0]) - 1, (u32)a[1], (u64)a[2]);
        if (((u32)a[1] & 0xffffff00u) == 0x4600) return fb_ioctl((u32)a[1], (u64)a[2]);
        if (((a[1] >> 8) & 0xff) == 'b' && is_binder_fd((int)a[0])) return binder_ioctl((int)a[0], (u32)a[1], (u64)a[2]);
        if (((a[1] >> 8) & 0xff) == 'H' && is_dmaheap_fd((int)a[0])) return dmaheap_ioctl((u32)a[1], (u64)a[2]);
        if (((a[1] >> 8) & 0xff) == 'b' && dmabuf_noop_ioctl((u32)a[1]) && is_dmabuf_fd((int)a[0])) return 0;
        return S3(nr, a[0], a[1], a[2]);
    case NR_memfd_create: {
        // Added for AEmulator Plus (2026-11-14): ART (10+) keeps its JIT code cache in a memfd that it maps twice, a writable view
        // to emit code and an executable one to run it. QEMU's user-mode translator notices self-modifying code only by
        // write-protecting the pages it has translated: a store through the other view never faults, so translated blocks of
        // replaced JIT code stay in use and the guest runs stale code (SIGSEGV in art_quick_check_instance_of from
        // /memfd:jit-cache, SIGILL, "Failed to find Dex offset for PC"). With memfd_create failing, ART takes its single-view
        // fallback (one anonymous mapping that it writes and executes), where the write fault is seen and the translated code is
        // dropped; when its own policy does not allow that it creates no JIT at all. Either way the guest no longer runs a
        // stale JIT cache. Native arm64 programs and ARM guests (cacheflush) keep the dual view.
        if (g_xlate_x86 && a[0] && (pre((const char *)a[0], "jit-cache") || pre((const char *)a[0], "/jit-cache"))) {
            static int said;
            if (!said++) say("aemu64: memfd_create(jit-cache) refused for a translated x86 guest (ART uses a single-view JIT cache)\n");
            return -38;                         // ENOSYS, as on a kernel without memfd_create
        }
        return S2(nr, a[0], a[1]);
    }
    case NR_mmap:
        { long kr = kf_mmap_check((u64)a[2], (u64)a[3], a[4]); if (kr) return kr; }   // a region that went read-only (kfeat.h)
        if (a[2] == 1 && is_binder_fd((int)a[4])) return binder_mmap((u64)a[0], (u64)a[1], a[3]);
        if (g_is32 && a[2] == 1 && g_props[0] && (int)a[4] >= 0 && !gles2_for_32()) {
            // 32-bit programs only have the GLES 1 renderer: in their (private) view of the property area the
            // "GLES 2 is there" flag reads 0, so their windows are drawn without hwui. Only that page is a copy.
            static struct kstat ps; struct kstat fs;
            if (!ps.st_ino) S4(NR_newfstatat, AT_FDCWD, g_props, &ps, 0);
            if (ps.st_ino && S2(NR_fstat, a[4], &fs) == 0 && fs.st_ino == ps.st_ino && fs.st_dev == ps.st_dev) {
                long r = S6(nr, a[0], a[1], 3, (a[3] & ~1L) | 2, a[4], a[5]);
                if (r < 0 && r > -4096) return S6(nr, a[0], a[1], a[2], a[3], a[4], a[5]);
                static const char *const key[] = { "ro.kernel.qemu.gles", "qemu.gles", 0 };   // libEGL's and hwui's
                char *m = (char *)r; u64 len = (u64)a[1];
                for (int k = 0; key[k]; k++)
                    for (u64 i = 96; i + 24 <= len; i += 4)
                        if (m[i] == key[k][0] && seq(m + i, key[k])) { if ((m[i - 92] == '1' || m[i - 92] == '2') && !m[i - 91]) m[i - 92] = '0'; break; }
                S3(NR_mprotect, r, a[1], 1);
                return r;
            }
        }
        return S6(nr, a[0], a[1], a[2], a[3], a[4], a[5]);
    case NR_mount: case NR_umount2: case NR_chroot: case NR_capset: case NR_setgroups: case NR_unshare: case 268 /* setns */: return 0;
    case NR_prctl: return 0;                    // only PR_CAPBSET_DROP gets here
    case NR_seccomp: if ((u32)a[0] <= 1) return 0; return S3(nr, a[0], a[1], a[2]);
    case 107: {                                 // timer_create: the *_ALARM clocks need CAP_WAKE_ALARM (the Bluetooth
        long clk = a[0] == 8 ? 0 : a[0] == 9 ? 7 : a[0];   // stack of 10 stops on a refusal); the plain ones tick the same
        return S3(nr, clk, a[1], a[2]);
    }
    case 119: {                                 // sched_setscheduler: a real-time class needs CAP_SYS_NICE; bionic of 10
        long r = S3(nr, a[0], a[1], a[2]);      // fails pthread_create on a refusal (the timer threads of the Bluetooth
        return r == -1 /*EPERM*/ ? 0 : r;       // stack), so the thread stays in its class and the call reads as done
    }
    // 16: netd raises its locked-memory limit to 1 GiB for its eBPF maps and aborts when that is refused (an app
    // cannot raise a hard limit). The maps are the engine's own, nothing is locked: the limit is taken as set.
    case 261: {
        long r = S4(261, a[0], a[1], a[2], a[3]);
        return r == -1 /* EPERM */ && a[1] == 8 /* RLIMIT_MEMLOCK */ && a[2] ? 0 : r;
    }
    case 164: { long r = S2(164, a[0], a[1]); return r == -1 /* EPERM */ && a[0] == 8 /* RLIMIT_MEMLOCK */ ? 0 : r; }
    // Added for AEmulator Plus (2026-11-29): system_server's PinnerService mlock()s the WebView APK (and the camera / home
    // pin lists) and the app's RLIMIT_MEMLOCK on the phone is a few MB at most, so the call ends in ENOMEM (EPERM for
    // mlockall). PinnerService then hands back a null PinnedFile and SystemImpl.pinWebviewIfRequired dereferences it
    // ("error preparing webview provider from system server"): WebViewUpdateService never finishes preparing the provider
    // and apps that touch WebView die with "No WebView installed". Pinning is only a residency hint (the pages are not
    // evicted); taking the call as done changes nothing for the guest.
    case 228: case 230: case 284: {
        long r = sc(nr, a[0], a[1], a[2], 0, 0, 0);
        return r == -12 /* ENOMEM */ || r == -1 /* EPERM */ ? 0 : r;
    }
    case 280: {                                 // bpf: netd of 12 has no traffic accounting but eBPF and exits when
        // its pinned maps cannot be opened; an app cannot reach the phone's eBPF at all. The maps are stood in for by
        // empty ones: every object is a descriptor, writes are taken, lookups and walks find nothing.
        u32 *at = (u32 *)a[1];
        switch ((int)a[0]) {
        case 7: {                                   // OBJ_GET: 13 checks the key and value sizes of a pinned map and
            // aborts on a mismatch. The tree fixer leaves a note per map of the firmware eBPF objects
            // (dev/.aemu-bpf/<pin name>: type, key size, value size); the descriptor of the note stands for the map
            const char *path = at ? (const char *)*(u64 *)at : 0, *base = path;
            char hp[768];
            for (const char *c = path; c && *c; c++) if (*c == '/') base = c + 1;
            if (base && g_rootlen + 16 + slen(base) < sizeof hp) {
                memcpy(hp, g_root, g_rootlen); memcpy(hp + g_rootlen, "/dev/.aemu-bpf/", 15);
                memcpy(hp + g_rootlen + 15, base, slen(base) + 1);
                // (read-write: netd of 15 tests the exclusive lock of a map on the descriptor, F_OFD_SETLK with
                // F_WRLCK, and aborts when it is refused; each OBJ_GET being its own open file, the locks then
                // conflict exactly as they do on real maps)
                long fd = S4(NR_openat, AT_FDCWD, hp, 02000002 /*O_RDWR|O_CLOEXEC*/, 0);
                if (fd < 0) fd = S4(NR_openat, AT_FDCWD, hp, 02000000 /*O_RDONLY|O_CLOEXEC*/, 0);
                // (a ring buffer, type 27, is mapped by its user: the consumer position in the first page, the producer
                // position and the data from the second one on, the data twice over. The note is 12 bytes long, and
                // the first access to a page past its end is a SIGBUS - netd of 17 died on its first read of a ring buffer.
                // An empty one stands in: a memory file of the right size, every position 0, nothing ever produced)
                u32 nt[3];
                if (fd >= 0 && S4(NR_pread64, fd, nt, sizeof nt, 0) == (long)sizeof nt && nt[0] == 27) {
                    long m = S2(NR_memfd_create, "aemu-ringbuf", 1 /*MFD_CLOEXEC*/);
                    if (m >= 0) {
                        if (S2(NR_ftruncate, m, RB_FILE) == 0) { S1(NR_close, fd); if (m < (long)sizeof g_rbfd) g_rbfd[m] = 1; return m; }
                        S1(NR_close, m);
                    }
                }
                if (fd >= 0) {
                    // Added for AEmulator Plus (2026-11-12): the last map named here before an abort is the one netd rejected
                    u32 dn[3];
                    if (S4(NR_pread64, fd, dn, sizeof dn, 0) == (long)sizeof dn) {
                        // The netd.o of 17 states no key or value size in its map definitions (notes of key 0, value 0): netd
                        // aborts in BpfMapRO<>::init on that. Its own structs' sizes (bpf_progs/netd.h) are put in here, so a
                        // note made by an older tree fixer is corrected as well. A memory file stands for the map then.
                        static const struct { const char *n; u32 k, v; } netd_maps[] = {
                            { "map_netd_cookie_tag_map", 8, 8 }, { "map_netd_uid_counterset_map", 4, 1 },
                            { "map_netd_app_uid_stats_map", 4, 32 }, { "map_netd_stats_map_A", 16, 32 },
                            { "map_netd_stats_map_B", 16, 32 }, { "map_netd_iface_stats_map", 4, 32 },
                            { "map_netd_configuration_map", 4, 4 }, { "map_netd_uid_owner_map", 4, 8 },
                            { "map_netd_data_saver_enabled_map", 4, 1 }, { "map_netd_iface_index_name_map", 4, 16 },
                            { "map_netd_packet_trace_enabled_map", 4, 1 },
                        };
                        if (dn[0] != 27 && (!dn[1] || !dn[2]))
                            for (u64 i = 0; i < sizeof netd_maps / sizeof netd_maps[0]; i++)
                                if (seq(base, netd_maps[i].n)) {
                                    long m = S2(NR_memfd_create, "aemu-note", 1 /*MFD_CLOEXEC*/);
                                    if (m >= 0) {
                                        dn[1] = netd_maps[i].k; dn[2] = netd_maps[i].v;
                                        if (S4(NR_pwrite64, m, dn, sizeof dn, 0) == (long)sizeof dn) { S1(NR_close, fd); fd = m; }
                                        else S1(NR_close, m);
                                    }
                                    break;
                                }
                        say("aemu64: bpf: open "); say(base); say(" type "); hex(dn[0]); say(" key "); hex(dn[1]); say(" value "); hex(dn[2]); say("\n");
                    }
                    return fd;
                }
            }
            // Added for AEmulator Plus (2026-11-12): a map without a note reads as key size 0 and value size 0, and netd of 17
            // aborts in BpfMapRO<>::init without a word of its own. Say which pinned map it was (run/netd.log).
            say("aemu64: bpf: no map note for "); say(path ? path : "(null)"); say("\n");
            return S4(NR_openat, AT_FDCWD, "/dev/null", 02000002 /*O_RDWR|O_CLOEXEC*/, 0);
        }
        case 15: {                                  // OBJ_GET_INFO_BY_FD: { fd, info_len, info }
            if (!at || a[2] < 16) return 0;
            u32 note[3], len = at[1], *info = (u32 *)*(u64 *)(at + 2);
            if (!info) return 0;
            for (u32 i = 0; i < len; i++) ((u8 *)info)[i] = 0;
            {   // the ring buffer stand-in (see OBJ_GET): its size is the mark, and the data size is the maximum of entries
                struct kstat rs;
                if (len >= 20 && S2(NR_fstat, at[0], &rs) == 0 && (u64)rs.st_size == RB_FILE) {
                    info[0] = 27; info[1] = 1; info[2] = 0; info[3] = 0; info[4] = (u32)RB_DATA;
                    return 0;
                }
            }
            if (S4(NR_pread64, at[0], note, sizeof note, 0) == (long)sizeof note && len >= 20) {
                info[0] = note[0]; info[1] = 1; info[2] = note[1]; info[3] = note[2]; info[4] = 1;   // type, id, key, value, max
            }
            // (16: a map with no note - timeInState.bpf describes its maps in BTF - still has an id: bpfLock() takes
            // the id 0 for impossible and aborts, in system_server's battery statistics thread)
            else if (len >= 8) info[1] = 1;
            return 0;
        }
        case 0: case 5: case 14: case 17:           // MAP_CREATE, PROG_LOAD, MAP_GET_FD_BY_ID, RAW_TRACEPOINT_OPEN
            return S4(NR_openat, AT_FDCWD, "/dev/null", 02000002 /*O_RDWR|O_CLOEXEC*/, 0);
        case 1: {                                   // MAP_LOOKUP_ELEM: { fd, key, value }. An array map has every key
            // (BpfNetMaps reads the configuration array and takes a missing entry for a null pointer): zeros
            u32 note[3];
            if (at && a[2] >= 24 && S4(NR_pread64, at[0], note, sizeof note, 0) == (long)sizeof note
                && (note[0] == 2 || note[0] == 6) && note[2] && note[2] <= 4096) {
                u8 *v = (u8 *)*(u64 *)(at + 4);
                if (v) { for (u32 i = 0; i < note[2]; i++) v[i] = 0; return 0; }
            }
            return -ENOENT;
        }
        case 3: case 4: return -ENOENT;             // MAP_DELETE_ELEM, MAP_GET_NEXT_KEY
        case 24: case 25:                           // MAP_LOOKUP_BATCH, MAP_LOOKUP_AND_DELETE_BATCH (17 walks the
            // statistics maps so, until "no more"): { in, out, keys, values, count, fd }. Nothing fetched, the end
            if (at && a[2] >= 36) at[8] = 0;
            return -ENOENT;
        case 16:                                    // PROG_QUERY: one program attached (13 aborts when the programs
            if (at && a[2] >= 28) {                 // it has just attached to the cgroup are not reported back)
                u32 *ids = (u32 *)*(u64 *)(at + 4);
                if (ids && at[6]) ids[0] = 1;
                at[6] = 1;
            }
            return 0;
        default: return 0;                          // MAP_UPDATE_ELEM, OBJ_PIN, PROG_ATTACH/DETACH...
        }
    }
    case 92:                                    // personality: the 32-bit linker of 10 asks for PER_LINUX32 and gives
        if (g_is32) return 0;                   // up on a refusal; the translator's process cannot be one, and need not
        return S1(nr, a[0]);
    case NR_timerfd_create: {                   // the *_ALARM clocks need CAP_WAKE_ALARM, vendor clocks (power-off alarm)
        long r = S2(nr, a[0], a[1]);            // do not exist here: the plain clocks tick the same
        if (r < 0) r = S2(nr, a[0] == 9 ? 7 : 0, a[1]);
        return r;
    }
    case NR_reboot: S1(NR_exit_group, 0); return 0;
    case NR_capget: {
        struct { u32 e, p, i; } *d = (void *)a[1];
        if (d) { d[0].e = d[0].p = 0xffffffff; d[0].i = 0; d[1].e = d[1].p = 0xffffffff; d[1].i = 0; }
        return 0;
    }
    case NR_getuid: return g_ruid;
    case NR_geteuid: return g_uid;
    case NR_getgid: return g_rgid;
    case NR_getegid: return g_gid;
    // (the real ids apart from the effective ones: zygote preloads its classes as "nobody" by the effective ids only,
    // and MIUI's checks its real one there - with one id for both it took itself for a stranger and reported that
    // over binder, which a zygote must not open)
    case NR_setuid: g_uid = g_ruid = (int)a[0]; ids_put(); return 0;
    case NR_setgid: g_gid = g_rgid = (int)a[0]; return 0;
    case NR_setreuid: case NR_setresuid: if ((int)a[0] != -1) g_ruid = (int)a[0]; if ((int)a[1] != -1) g_uid = (int)a[1]; ids_put(); return 0;
    case NR_setregid: case NR_setresgid: if ((int)a[0] != -1) g_rgid = (int)a[0]; if ((int)a[1] != -1) g_gid = (int)a[1]; return 0;
    case NR_setfsuid: return g_uid;
    case NR_setfsgid: return g_gid;
    case NR_getresuid: for (int i = 0; i < 3; i++) if (a[i]) *(u32 *)a[i] = (u32)(i ? g_uid : g_ruid); return 0;
    case NR_getresgid: for (int i = 0; i < 3; i++) if (a[i]) *(u32 *)a[i] = (u32)(i ? g_gid : g_rgid); return 0;
    case NR_getgroups: return 0;
    case NR_rt_sigprocmask: {
        // We are inside a signal handler: the mask that counts is the one the kernel restores on return. SIGSYS
        // stays deliverable whatever the guest asks, or the kernel would kill the process on the next trap.
        u64 *mask = (u64 *)((char *)uc + 40), old = *mask;
        if (a[1]) {
            u64 set = *(u64 *)a[1];
            if (a[0] == 0) *mask = old | set; else if (a[0] == 1) *mask = old & ~set; else if (a[0] == 2) *mask = set; else return -EINVAL;
            *mask &= ~(SYSBIT | (1UL << 8) | (1UL << 18));     // and never SIGKILL, SIGSTOP
            // Added for AEmulator Plus (2026-12-04): and never SIGILL either (a 64-bit guest). bionic blocks every signal while it
            // starts a thread or forks, and runs ordinary code - with the ARMv8.2 atomics inline - before it puts the mask back. A
            // SIGILL that is blocked is not delivered to fatal_relay: the kernel kills the process with it (exit 132, no report), so
            // the instructions this CPU lacks could not be emulated there (isaemu.h).
            if (!g_is32) *mask &= ~(1UL << 3);
            if (g_crash) *mask &= ~((1UL << 10) | (1UL << 6) | (1UL << 3) | (1UL << 5) | (1UL << 7));
        }
        if (a[2]) *(u64 *)a[2] = old;
        return 0;
    }
    case NR_socket: {
        // netlink: routing (protocol 0) is the phone's own while it lets an app have it — the kernel answers every
        // request, mostly with a refusal. The rest (uevents, nflog, netfilter, nl80211) is closed to an app: those
        // get a socket that answers by itself.
        // PF_KEY: the network statistics of 15 open and close such a socket just to make the kernel finish an RCU
        // grace period (synchronizeKernelRCU) and take a refusal for a failed read; system_server dies of it. An
        // app may not have one: any descriptor does for a socket that is only closed.
        if (a[0] == 15 /*AF_KEY*/) return S4(NR_openat, AT_FDCWD, "/dev/null", 02000002 /*O_RDWR|O_CLOEXEC*/, 0);
        // 16: netd leaves when its routing rules are refused (RouteController::Init, "Permission denied" from the
        // phone's kernel). Nothing it asks of the routing tables can be done for an app: its routing socket
        // answers by itself too.
        long r = a[0] == 16 && (a[2] != 0 || seq(g_exe, "/system/bin/netd")) ? -1 : S3(nr, a[0], a[1], a[2]);
        if (r < 0 && a[0] == 16) {
            int sv[2];
            if (S4(NR_socketpair, 1 /*AF_UNIX*/, 2 /*SOCK_DGRAM*/ | (a[1] & 02004000), 0, (long)sv) == 0) {
                nl_register(sv[0], sv[1]);
                // sock_diag from Java (ConnectivityService of 14 closing the sockets of a firewall chain) sends its
                // dump with a plain write(), which is not trapped: the ends of its dumps are waiting in the socket
                if (a[2] == 4 /*NETLINK_INET_DIAG*/) {
                    struct { struct aemu_nlmsghdr hdr; int err; } d;
                    memset(&d, 0, sizeof d);
                    d.hdr.len = sizeof d; d.hdr.type = 3 /*NLMSG_DONE*/; d.hdr.flags = 2 /*NLM_F_MULTI*/;
                    for (int i = 0; i < 4; i++) S3(NR_write, sv[1], &d, sizeof d);
                }
                // generic netlink from Java the same way (ColorOS 14's Wi-Fi start looks a family up with write() and
                // reads without a timeout): refusals are waiting, "no such family"
                if (a[2] == 16 /*NETLINK_GENERIC*/) {
                    struct { struct aemu_nlmsghdr hdr; struct aemu_nlmsgerr err; } e;
                    memset(&e, 0, sizeof e);
                    e.hdr.len = sizeof e; e.hdr.type = 2 /*NLMSG_ERROR*/; e.err.error = -2 /*ENOENT*/;
                    for (int i = 0; i < 4; i++) S3(NR_write, sv[1], &e, sizeof e);
                }
                return sv[0];
            }
        }
        if (r >= 0) l4s_forget(r);                  // a new socket has no L4S state of an earlier one with this number
        return r;
    }
    case NR_setsockopt: {
        // 17: TCP_ANDROID_L4S is kept per socket by netd's cgroup programs (on until switched off), and netd's
        // self test at start reads back what it sets on two sockets; the sockets switched off are remembered here
        if (a[1] == 6 && a[2] == 0x0AD01D01) {
            int on = a[3] && a[4] >= 1 && *(u8 *)a[3], slot = -1;
            for (int i = 0; i < 8; i++) {
                if (g_l4s_off[i] == (int)a[0] + 1) g_l4s_off[i] = 0;
                if (!g_l4s_off[i]) slot = i;
            }
            if (!on && slot >= 0) g_l4s_off[slot] = (int)a[0] + 1;
            return 0;
        }
        // (the receive timeout is kept: Java netlink code sends with a plain write(), which gets no answer here, and
        // then reads with a timeout it has just set — ColorOS 14's Wi-Fi start looks up a generic netlink family so)
        if (is_nl_fd((int)a[0])) return a[1] == 1 && (a[2] == 20 || a[2] == 21) ? S5(nr, a[0], a[1], a[2], a[3], a[4]) : 0;
        long r = S5(nr, a[0], a[1], a[2], a[3], a[4]);
        if (r < 0 && a[1] == 1 && (a[2] == 33 || a[2] == 32)) {    // SO_RCVBUFFORCE / SO_SNDBUFFORCE need CAP_NET_ADMIN
            S5(nr, a[0], 1, a[2] == 33 ? 8 : 7, a[3], a[4]);
            return 0;
        }
        if (a[1] == 1 && a[2] == 36) tun_note_mark(a[0], (const void *)a[3], (long)a[4]);   // emulated VPN: remember protect() (tunemu.h)
        if (r < 0 && a[1] == 1 && a[2] == 36) return 0;             // SO_MARK (netd tags every app socket): CAP_NET_ADMIN too
        return r;
    }
    case NR_getsockopt: {
        if (is_nl_fd((int)a[0])) return 0;
        if (g_vm && a[1] == 1 && a[2] == 31 /* SO_PEERSEC */) return vm_peersec(a[0], (char *)a[3], (u32 *)a[4]);   // Added for AEmulator Plus (2026-11-21): Zygisk, see vmount.h
        // 17: SO_ANDROID_DROP_REASON is answered by netd's cgroup getsockopt program, which is not attached here, and
        // netd aborts unless a fresh socket reads "no drops" into the option's width and is refused a shorter buffer
        // (8 bytes in the release, 4 in the preview of 18: see drop_reason_get)
        if (a[1] == 1 && a[2] == 0x0AD01D01) {
            if (!a[3] || !a[4]) { dr_note(0, -22); return -22; }
            return drop_reason_get((void *)a[3], (u32 *)a[4]);
        }
        if (a[1] == 6 && a[2] == 0x0AD01D01) {      // TCP_ANDROID_L4S, see setsockopt
            if (!a[3] || !a[4] || *(u32 *)a[4] < 1) return -22;
            u8 on = 1;
            for (int i = 0; i < 8; i++) if (g_l4s_off[i] == (int)a[0] + 1) on = 0;
            *(u8 *)a[3] = on; *(u32 *)a[4] = 1;
            return 0;
        }
        long r = S5(nr, a[0], a[1], a[2], a[3], a[4]);
        // Added for AEmulator Plus (2026-11-14): a private Android option (0x0AD0xxxx) the stand-ins above do not know is
        // refused by the phone's kernel; say which one (run/netd.log), so the next abort of netd's self test names it
        if (r == -92 /*ENOPROTOOPT*/ && a[2] >= 0x0AD00000 && a[2] < 0x0AE00000 && g_sockopt_said < 16) {
            g_sockopt_said++;
            say("aemu64: getsockopt level "); hex(a[1]); say(" opt "); hex(a[2]); say(" len "); hex(a[4] ? *(u32 *)a[4] : 0); say(" refused\n");
        }
        // SO_MARK read: fwmarkd of 8+ reads the socket's mark before setting its own (the set is forgiven above) and
        // answers every bind-to-network with -errno when this fails, so NetworkMonitor's probes never get out
        // ("Binding socket to network N failed: ENOPROTOOPT") and the Wi-Fi stays "validation failed". A guest socket
        // has no mark: answer 0.
        if (r < 0 && a[1] == 1 && a[2] == 36) {
            if (!a[3] || !a[4]) return -14;                         // EFAULT
            if (*(u32 *)a[4] < 4) return -22;                       // EINVAL
            *(u32 *)a[3] = 0;
            *(u32 *)a[4] = 4;
            return 0;
        }
        // SO_PEERCRED: every guest process is the host app's uid. The peer left the ids the guest gave it in
        // <root>/dev/.aemu-ids/<pid> (zygote of 13: "Only system UID is allowed to connect to Zygote").
        if (r == 0 && a[1] == 1 && a[2] == 17 && a[3] && a[4] && *(u32 *)a[4] >= 12) {
            u32 *uc3 = (u32 *)a[3];             // struct ucred: pid, uid, gid
            char p[512], t[48];
            uc3[1] = uc3[2] = 0;
            if (ids_path(p, (long)uc3[0])) {
                long fd = S4(NR_openat, AT_FDCWD, p, 02000000, 0);
                if (fd >= 0) {
                    long n = S3(NR_read, fd, t, sizeof t - 1); S1(NR_close, fd);
                    if (n > 0) {
                        t[n] = 0;
                        char *g = t; while (*g && *g != ' ') g++;
                        uc3[1] = (u32)atou(t); if (*g) uc3[2] = (u32)atou(g + 1);
                    }
                }
            }
        }
        return r;
    }
    case NR_sendto: {
        if (is_nl_fd((int)a[0])) {
            nl_handle_send((int)a[0], (const void *)a[1], (u64)a[2]);
            return a[2];
        }
        { long hr = g_tunflag[0] ? tun_sendto(a) : nh_sendto(a); if (hr != NH_PASS) return hr; }   // HTTP debugger: DNS / emulated VPN capture
        return send_retry(nr, a);
    }
    case NR_writev:                             // netd's socket queries (sock_diag) write their requests this way
        if (is_nl_fd((int)a[0])) return a[1] ? nl_handle_iov((int)a[0], (const struct iov *)a[1], (u64)a[2]) : 0;
        return S3(nr, a[0], a[1], a[2]);
    case NR_sendmsg: {
        if (is_nl_fd((int)a[0])) {
            struct msgh *m = (struct msgh *)a[1];
            return m && m->iov ? nl_handle_iov((int)a[0], m->iov, m->iovlen) : 0;
        }
        if (g_tunflag[0]) { long hr = tun_sendmsg(a); if (hr != NH_PASS) return hr; }   // emulated VPN capture (tunemu.h)
        return send_retry(nr, a);
    }
    // Added for AEmulator Plus (2026-12-04): Android 17's netd (libnetd_updatable_init) logs "25Q2+ platform with kernel version < 5.4.0
    // is unsupported" and aborts on a phone whose kernel is older (4.19 on the Snapdragon 6xx / Helio G phones this engine is run on).
    // Nothing of eBPF is the phone's here (the bpf case stands in for it), so the version is all it needs: the release of uname() is
    // 5.4.0 for such a guest. A kernel from 5.4 on is passed through as it is, and so is a translator process (qemu-arm).
    case NR_uname_: {
        long r = sc(nr, a[0], 0, 0, 0, 0, 0);
        if (r == 0 && a[0] && !g_is32) {
            kf_release_floor((char *)a[0] + 130);      // (kfeat.h: only a release below 5.4 is raised)
        }
        return r;
    }
    case NR_rt_sigaction: {
        struct ksa { void *h; u64 flags; void *restorer; u64 mask; } t;
        if (a[0] == SIGSYS) { if (a[2]) memset((void *)a[2], 0, sizeof t); return 0; }
        if (is_fatal(a[0])) {
            struct ksa old; void *prev = (void *)g_fatal[a[0]];
            long r;
            if (a[1]) {
                t = *(struct ksa *)a[1]; t.mask &= ~SYSBIT;
                // Added for AEmulator Plus (2026-12-04): a guest handler runs guest code, and with SIGILL in its sa_mask (bionic's debuggerd
                // handler blocks every signal) the instructions this CPU lacks cannot be emulated in it: the kernel kills the process with
                // SIGILL (exit 132) in the middle of what is an ordinary abort (134) on a phone that has them. SIGILL's own handler is
                // SA_NODEFER for the same reason (64-bit guests).
                if (!g_is32) { t.mask &= ~(1UL << 3); if (a[0] == 4) t.flags |= 0x40000000; }
                void *want = t.h;
                if ((u64)want != 1) { t.h = (void *)fatal_relay; t.flags |= 4; if (!want) t.flags &= ~0x80000000UL; }   // not SA_RESETHAND for our own
                r = S4(nr, a[0], &t, &old, a[3]);
                if (r == 0) g_fatal[a[0]] = want;
            } else r = S4(nr, a[0], 0, &old, a[3]);
            if (r == 0 && a[2]) { if (old.h == (void *)fatal_relay) old.h = prev; *(struct ksa *)a[2] = old; }
            return r;
        }
        if (!a[1]) return S4(nr, a[0], 0, a[2], a[3]);
        t = *(struct ksa *)a[1]; t.mask &= ~SYSBIT;
        if (!g_is32) t.mask &= ~(1UL << 3);                     // (SIGILL stays deliverable inside the guest's handlers, see above)
        if (g_is32 && (u64)t.h > 1 && a[0] > 0 && a[0] < 65) {     // qemu's handlers leave through relay32
            void *want = t.h, *prev = (void *)g_h32[a[0]];
            t.h = (void *)relay32; t.flags |= 4;
            struct ksa old;
            long r = S4(nr, a[0], &t, &old, a[3]);
            if (r == 0) g_h32[a[0]] = want;
            if (r == 0 && a[2]) { if (old.h == (void *)relay32) old.h = prev; *(struct ksa *)a[2] = old; }
            return r;
        }
        return S4(nr, a[0], &t, a[2], a[3]);
    }
    }
    if (g_trace == 2) return sc(nr, a[0], a[1], a[2], a[3], a[4], a[5]);
    return -ENOSYS;
}

// AEMU64_CRASH=1: fatal signals are reported here (with the mapping of pc and lr) instead of the guest's own handlers

static u64 g_libc_base = 0;

static void where(u64 addr) {
    static char buf[1 << 16];
    long fd = S4(NR_openat, AT_FDCWD, "/proc/self/maps", 0, 0);
    if (fd < 0) return;
    u64 keep = 0; long n;
    while ((n = S3(NR_read, fd, buf + keep, sizeof buf - 1 - keep)) > 0) {
        u64 len = keep + (u64)n; buf[len] = 0;
        char *l = buf;
        for (;;) {
            char *e = l; while (*e && *e != '\n') e++;
            if (!*e) break;
            *e = 0;
            u64 lo = 0, hi = 0; char *q = l;
            for (; *q && *q != '-'; q++) lo = lo * 16 + (u64)(*q <= '9' ? *q - '0' : *q - 'a' + 10);
            if (*q) for (q++; *q && *q != ' '; q++) hi = hi * 16 + (u64)(*q <= '9' ? *q - '0' : *q - 'a' + 10);
            if (addr >= lo && addr < hi) {
                if (!g_libc_base) {
                    for (const char *p = l; *p; p++) {
                        if (pre(p, "/libc.so")) { g_libc_base = lo; break; }
                    }
                }
                say("    "); say(l); say("  +"); hex(addr - lo); say("\n"); S1(NR_close, fd); return;
            }
            l = e + 1;
        }
        keep = slen(l); memmove(buf, l, keep);
    }
    S1(NR_close, fd);
}

static void on_crash(int sig, void *info, void *uc) {
    struct { u64 fault; u64 regs[31]; u64 sp, pc, pstate; } *c = (void *)((char *)uc + 176);
    char t[24];
    static volatile int busy;                   // one report at a time; the others wait their turn
    while (__atomic_exchange_n(&busy, 1, __ATOMIC_ACQUIRE)) S0(NR_sched_yield);
    {
        static char lp[600];
        memcpy(lp, g_root, g_rootlen); memcpy(lp + g_rootlen, "/dev/aemu_crash.log", 20);
        g_sayfd = (int)S4(NR_openat, AT_FDCWD, lp, 02101 /*O_WRONLY|O_CREAT|O_APPEND*/, 0600);
    }
    say("aemu64: fatal signal "); say(utoa((u64)sig, t + sizeof t)); say(" in "); say(g_exe);
    { char nm[20]; memset(nm, 0, sizeof nm); S5(NR_prctl, 16 /*PR_GET_NAME*/, nm, 0, 0, 0); say(" ["); say(nm); say("]"); }
    say("\n  pc "); hex(c->pc); say("  lr "); hex(c->regs[30]); say("  addr "); hex(*(u64 *)((char *)info + 16)); say("\n");
    where(c->pc); where(c->regs[30]);
    if (g_libc_base) {
        u64 abort_msg = 0;
        struct { void *b; u64 n; } l = { &abort_msg, sizeof abort_msg }, r = { (void *)(g_libc_base + 0xcd060), sizeof abort_msg };
        if (S6(270 /*process_vm_readv*/, S0(172), &l, 1, &r, 1, 0) == sizeof abort_msg && abort_msg > 0x10000) {
            char msg[512];
            struct { void *b; u64 n; } lm = { msg, sizeof msg - 1 }, rm = { (void *)(abort_msg + 8), sizeof msg - 1 };
            long nr = S6(270, S0(172), &lm, 1, &rm, 1, 0);
            if (nr > 0) {
                msg[nr] = 0;
                say("  abort message: "); say(msg); say("\n");
            }
        }
    }
    for (int i = 0; i < 8; i++) { say("  x"); say(utoa((u64)i, t + sizeof t)); say(" "); hex(c->regs[i]); if (i % 4 == 3) say("\n"); }
    say("  pid "); say(utoa((u64)S0(172), t + sizeof t)); say("  registers and what they point to:\n");
    for (int i = 0; i < 29; i++) {
        u64 w[4] = { 0, 0, 0, 0 };
        struct { void *b; u64 n; } l = { w, sizeof w }, r = { (void *)c->regs[i], sizeof w };
        say("  x"); say(utoa((u64)i, t + sizeof t)); say(" "); hex(c->regs[i]);
        if (c->regs[i] > 0x10000 && S6(270 /*process_vm_readv*/, S0(172), &l, 1, &r, 1, 0) == (long)sizeof w) {
            say(" ->"); for (int k = 0; k < 4; k++) { say(" "); hex(w[k]); }
        }
        say("\n");
    }
    say("  sp "); hex(c->sp); say("  stack words:\n");
    for (int i = 0; i < 32; i++) {
        u64 w = 0;
        struct { void *b; u64 n; } l = { &w, sizeof w }, r = { (void *)(c->sp + i * 8), sizeof w };
        if (S6(270, S0(172), &l, 1, &r, 1, 0) == sizeof w) {
            say("    [sp+"); say(utoa((u64)(i * 8), t + sizeof t)); say("] "); hex(w);
            if (w > 0x10000) {
                char str[80];
                struct { void *b; u64 n; } ls = { str, sizeof str - 1 }, rs = { (void *)w, sizeof str - 1 };
                long sn = S6(270, S0(172), &ls, 1, &rs, 1, 0);
                if (sn > 3) {
                    str[sn] = 0;
                    int printable = 1;
                    for (int j = 0; j < sn && str[j]; j++) {
                        if ((unsigned char)str[j] < 32 || (unsigned char)str[j] > 126) { printable = 0; break; }
                    }
                    if (printable && str[0]) { say(" \""); say(str); say("\""); }
                }
            }
            say("\n");
        }
    }
    say("  backtrace:\n");
    u64 fp = c->regs[29];
    for (int i = 0; i < 24 && fp > 0x10000 && !(fp & 7); i++) {
        u64 lr = ((u64 *)fp)[1]; u64 nfp = ((u64 *)fp)[0];
        where(lr);
        if (nfp <= fp) break;
        fp = nfp;
    }
    S1(NR_exit_group, 128 + sig);
}

// Fatal signals: the kernel always calls fatal_relay; the guest's own handler (ART's fault handler, the linker's
// debuggerd hook) runs from it with the flags and mask it asked for. Only when the guest has nothing left
// (SIG_DFL) the crash is reported here, on the program's stderr, with the mappings of pc and the callers.
#include "../isaemu.h"          // Added for AEmulator Plus (2026-12-04): ldapr / cas / swp / ldadd ... on a CPU without LRCPC / LSE

// The first instruction of each kind that this process had to emulate goes to <root>/dev/aemu-isa.log (one line per process
// and kind: the program, pc, the word), so a log from a phone that is slow or fails later still shows what the CPU lacks.
static int g_isa_noted[4];
static void isa_note(int kind, u32 w, u64 pc) {
    if (g_isa_noted[kind]++) return;
    char lp[600];                                  // (on the stack: any thread may be here)
    memcpy(lp, g_root, g_rootlen); memcpy(lp + g_rootlen, "/dev/aemu-isa.log", 18);
    long fd = S4(NR_openat, AT_FDCWD, lp, 02101 /*O_WRONLY|O_CREAT|O_APPEND*/, 0666);
    if (fd < 0) return;
    fput(fd, kind == ISA_LRCPC ? "lrcpc " : kind == ISA_LSE ? "lse " : "dotprod "); fput(fd, "pid="); fnum(fd, (u64)S0(NR_getpid));
    fput(fd, " word="); { char b[11] = "0x"; for (int i = 0; i < 8; i++) b[2 + i] = "0123456789abcdef"[(w >> (28 - 4 * i)) & 15]; b[10] = 0; fput(fd, b); }
    fput(fd, " pc="); { char b[19] = "0x"; for (int i = 0; i < 16; i++) b[2 + i] = "0123456789abcdef"[(pc >> (60 - 4 * i)) & 15]; b[18] = 0; fput(fd, b); }
    fput(fd, " "); fput(fd, g_exe); fput(fd, "\n");
    S1(NR_close, fd);
}

// SIGILL on an instruction the phone's CPU does not have but the firmware was built for (see isaemu.h): do it in software and
// go on at the next instruction. Only the 64-bit guest itself: a translator process (g_is32: qemu-arm / qemu-x86_64) runs the
// host's own code.
// An illegal instruction that is not one of those: the word, the eight around it and where it is go to stderr (the service's
// log in run/) and <root>/dev/aemu-isa.log, once per process, even when the guest's own handler (debuggerd) takes over after.
static int g_isa_unhandled;
static void isa_unhandled(u64 pc) {
    if (g_isa_unhandled++) return;
    char lp[600];
    memcpy(lp, g_root, g_rootlen); memcpy(lp + g_rootlen, "/dev/aemu-isa.log", 18);
    int keep = g_sayfd;
    g_sayfd = (int)S4(NR_openat, AT_FDCWD, lp, 02101 /*O_WRONLY|O_CREAT|O_APPEND*/, 0666);
    say("aemu64: UNHANDLED illegal instruction in "); say(g_exe); say("\n  pc "); hex(pc); say("  words");
    for (int i = -4; i < 4; i++) {
        if (((pc + 4 * i) ^ pc) >> 12) continue;                    // (only words on the page that is known to be mapped)
        char b[11] = "0x"; u32 v = *(volatile u32 *)(pc + 4 * i);
        for (int k = 0; k < 8; k++) b[2 + k] = "0123456789abcdef"[(v >> (28 - 4 * k)) & 15];
        b[10] = 0; say(" "); say(b);
    }
    say("  (the faulting word is the one at pc)\n"); where(pc);
    if (g_sayfd >= 0) S1(NR_close, g_sayfd);
    g_sayfd = keep;
}

static int isa_try(void *uc) {
    struct { u64 fault; struct isa_regs r; u64 pstate; } *c = (void *)((char *)uc + 176);
    u32 w = *(volatile u32 *)c->r.pc;
    int kind = isa_emulate(&c->r, w);
    if (!kind) { u8 *v = isa_vregs(uc); if (v) kind = isa_dotprod(v, w); }     // (the vector registers are in the signal frame)
    if (!kind) { isa_unhandled(c->r.pc); return 0; }
    c->r.pc += 4;
    isa_note(kind, w, c->r.pc - 4);
    return 1;
}

static void fatal_relay(int sig, void *info, void *uc) {
    if (sig == 4 && !g_is32 && isa_try(uc)) return;
    if (g_crash) {
        on_crash(sig, info, uc);
        return;
    }
    void (*h)(int, void *, void *) = g_fatal[sig & 31];
    if ((u64)h > 1) h(sig, info, uc); else on_crash(sig, info, uc);
    if (g_is32) *(u64 *)((char *)uc + 40) &= ~SYSBIT;
}

// Debugging a guest that takes the phone's kernel down: with <root>/dev/.aemu-trace present every trapped call is
// written to <root>/dev/.aemu-trace.log before it is carried out, each line synced to storage (O_DSYNC), so the last
// line that survives the reboot names the program and the call. With <root>/dev/.aemu-trace-all the filter traps
// (nearly) every call of the guest, not only the ones this kernel handles.
static int g_trace;
static char g_tracelog[560];
static void trace_line(const char *what, u64 nr, const long *a) {
    char b[400], t[24], *w = b, *d;
    d = utoa((u64)S0(NR_getpid), t + sizeof t); memcpy(w, d, slen(d)); w += slen(d); *w++ = ' ';
    d = utoa((u64)S0(NR_gettid), t + sizeof t); memcpy(w, d, slen(d)); w += slen(d); *w++ = ' ';
    memcpy(w, what, slen(what)); w += slen(what); *w++ = ' ';
    d = utoa(nr, t + sizeof t); memcpy(w, d, slen(d)); w += slen(d);
    for (int i = 0; a && i < 4; i++) {
        *w++ = ' ';
        for (int k = 0, on = 0; k < 16; k++) { int v = (int)(((u64)a[i] >> (60 - 4 * k)) & 15); if (v || on || k == 15) { *w++ = "0123456789abcdef"[v]; on = 1; } }
    }
    *w++ = ' ';
    // (the path of the calls that take one, as the guest gave it)
    if (a && what[0] == 's' && (nr == NR_openat || nr == NR_faccessat || nr == NR_readlinkat || nr == NR_newfstatat || nr == NR_statx || nr == NR_execve)) {
        const char *q = (const char *)a[nr == NR_execve ? 0 : 1];
        if ((u64)q > 4096) { for (int i = 0; i < 120 && q[i]; i++) *w++ = q[i]; *w++ = ' '; }
    }
    u64 el = slen(g_exe); if (el > 200) el = 200;
    memcpy(w, g_exe, el); w += el; *w++ = 10;
    long fd = S4(NR_openat, AT_FDCWD, g_tracelog, 012101 /*O_WRONLY|O_CREAT|O_APPEND|O_DSYNC*/, 0600);
    if (fd < 0) return;
    S3(NR_write, fd, b, w - b);
    S1(NR_close, fd);
}

// ---------------------------------------------------------------------------------------------------- handler stacks
//
// Added for AEmulator Plus (2026-11-29): the SIGSYS handler used to run on whatever stack the interrupted thread was on.
// That corrupts any program whose stacks are tiny and movable - Go's goroutine stacks start at 2 KB, and the kernel's
// signal frame alone (siginfo + ucontext + FP state, ~4.5 KB) is larger than that, never mind the handler's own ~12 KB
// (BlancVPN's libgojni.so died in runtime.stackpoolalloc with a smashed span list on its first trapped call).
//
// The handler is therefore installed with SA_ONSTACK: the kernel puts the frame on the thread's alternate signal stack
// (bionic gives every thread one, Go makes its own for each of its threads). That stack is only 16 KB, though, and the
// frame (~4.5 KB) plus the deepest handler path (on_sigsys 1.8 + trap2 3.9 + trap2_base 0.9 + binder_ioctl 0.6 +
// bwrite_read 3.4 + bsend 1.2 = ~11.9 KB) does not fit in it. So the handler leaves it at once: on_sigsys takes a private
// stack from the pool below, switches to it, and does the real work there (sigsys_work).
//
// While the handler is on the private stack the thread's alternate stack is pointed at that stack too (and put back
// afterwards). Without that, a signal that arrives meanwhile - Go's SIGURG preemption, a guest fault - would see "not on
// the alternate stack" and start a new frame at the TOP of the thread's own one, on top of the frame we still have to
// return through. With it, the kernel sees the thread on its alternate stack and nests the new frame below the current sp.
// (The kernel refuses to change the alternate stack from on top of it, so the swap is done from the private stack and
// undone from the original one.)
#define NR_sigaltstack 132
#define NSTK 1024                       // threads inside a trapped call at the same time (a blocked binder read holds one)
#define STK_SIZE (128UL << 10)          // mapped lazily, so only what a thread has touched is ever resident
#define STK_GUARD 4096UL
struct kstk { void *sp; int flags; int pad; u64 size; };     // stack_t
static u64 g_stk[NSTK];                 // mapping of each stack (0 = not made yet); its first page is the guard
static volatile int g_stkbusy[NSTK];
static struct kstk g_stkold[NSTK];      // the thread's own alternate stack while the slot is in use
static volatile int g_stkswapped[NSTK];

extern void on_stack(int sig, void *info, void *uc, long idx, void *top, void (*fn)(int, void *, void *, long));

static long stk_get(void) {
    for (int round = 0;; round++) {
        for (int i = 0; i < NSTK; i++) {
            int z = 0;
            if (g_stkbusy[i] || !__atomic_compare_exchange_n(&g_stkbusy[i], &z, 1, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) continue;
            if (!g_stk[i]) {
                u64 m = (u64)S6(NR_mmap, 0, STK_SIZE, 3, 0x22 | 0x4000 /*PRIVATE|ANONYMOUS|NORESERVE*/, -1, 0);
                if (m >= (u64)-4095) { __atomic_store_n(&g_stkbusy[i], 0, __ATOMIC_RELEASE); return -1; }
                S3(NR_mprotect, m, STK_GUARD, 0);
                g_stk[i] = m;
            }
            return i;
        }
        if (round > 100) return -1;     // never: all of them in use for a long time; better the old way than a hang
        S0(NR_sched_yield);
    }
}

static void __attribute__((noinline)) sigsys_work(int sig, void *info, void *uc) {
    struct sigctx *c = (struct sigctx *)((char *)uc + 176);
    (void)sig; (void)info;
    if (g_trace) trace_line("sys", c->regs[8], (const long *)c->regs);
    if (g_crash) *(u64 *)((char *)uc + 40) &= ~((1UL << 10) | (1UL << 6) | (1UL << 3) | (1UL << 5) | (1UL << 7));
    u64 nr = c->regs[8];
    c->regs[0] = (u64)trap((long)nr, (long *)c->regs, uc);
    if (g_trace) trace_line("ret", nr, (const long *)c->regs);
}

// runs on the private stack
static void __attribute__((noinline)) sigsys_priv(int sig, void *info, void *uc, long idx) {
    struct kstk mine = { (void *)(g_stk[idx] + STK_GUARD), 0, 0, STK_SIZE - STK_GUARD };
    g_stkswapped[idx] = S2(NR_sigaltstack, &mine, &g_stkold[idx]) == 0;
    sigsys_work(sig, info, uc);
}

// the kernel's entry point: on the thread's alternate stack (or, for a thread that has none, on its own stack)
static void on_sigsys(int sig, void *info, void *uc) {
    long i = stk_get();
    if (i < 0) { sigsys_work(sig, info, uc); return; }
    on_stack(sig, info, uc, i, (void *)((g_stk[i] + STK_SIZE) & ~15UL), sigsys_priv);
    if (g_stkswapped[i]) { g_stkold[i].flags &= ~1; S2(NR_sigaltstack, &g_stkold[i], 0); }
    __atomic_store_n(&g_stkbusy[i], 0, __ATOMIC_RELEASE);
}

// ---------------------------------------------------------------------------------------------------- filter

struct bpf { u16 code; u8 jt, jf; u32 k; };
#define LD(off) (struct bpf){ 0x20, 0, 0, off }
#define JEQ(k, t, f) (struct bpf){ 0x15, t, f, k }
#define JSET(k, t, f) (struct bpf){ 0x45, t, f, k }
#define JGE(k, t, f) (struct bpf){ 0x35, t, f, k }
#define RET(k) (struct bpf){ 0x06, 0, 0, k }
#define ALLOW 0x7fff0000u
#define TRAP 0x00030000u

static const u8 trapped[] = {
    NR_setxattr, NR_lsetxattr, NR_getxattr, NR_lgetxattr, NR_listxattr, NR_llistxattr, NR_removexattr, NR_lremovexattr,
    NR_getcwd, NR_inotify_add_watch, NR_ioctl, NR_mknodat, NR_mkdirat, NR_unlinkat, NR_symlinkat, NR_linkat,
    NR_renameat, NR_umount2, NR_mount, NR_statfs, NR_truncate, NR_faccessat, NR_chdir, GUESTFS_FCHDIR, NR_chroot, NR_fchmodat,
    NR_fchownat, NR_fchown, NR_openat, NR_readlinkat, NR_newfstatat, NR_fstat, NR_utimensat, NR_capget, NR_capset,
    NR_rt_sigaction, NR_reboot, NR_exit_group, NR_setregid, NR_setgid, NR_setreuid, NR_setuid, NR_setresuid, NR_getresuid,
    NR_setresgid, NR_getresgid, NR_setfsuid, NR_setfsgid, NR_getgroups, NR_setgroups, NR_getuid, NR_geteuid,
    NR_getgid, NR_getegid, NR_bind, NR_connect, NR_execve, NR_setsockopt, NR_unshare, 268 /* setns */, NR_timerfd_create,
    NR_close, NR_getsockopt, NR_sendto, NR_sendmsg, NR_getsockname, NR_getpeername, NR_socket, NR_dup3, NR_writev, 92 /* personality */, 107 /* timer_create */, 119 /* sched_setscheduler */,
};

enum { L_TRAP = 240, L_ALLOW, L_SIG, L_MMAP, L_NR, L_PRCTL, L_ALL, L_MADV, L_CLONE, L_MMAPW, L_N };

static void install_filter(void) {
    static struct bpf f[224];
    int n = 0, pos[L_N - 240];
#define AT(l) pos[(l) - 240] = n
    f[n++] = LD(4);  f[n++] = JEQ(0xC00000B7u, 0, L_ALLOW);
    f[n++] = LD(12); f[n++] = JEQ(IMAGE_HI, 0, L_NR);          // calls made from this image pass
    f[n++] = LD(8);  f[n++] = JGE(IMAGE_SPAN, L_NR, L_ALLOW);
    AT(L_NR); f[n++] = LD(0);
    for (u64 i = 0; i < sizeof trapped; i++) f[n++] = JEQ(trapped[i], L_TRAP, 0);
    f[n++] = JEQ(NR_renameat2, L_TRAP, 0);
    f[n++] = JEQ(NR_statx, L_TRAP, 0);
    f[n++] = JEQ(179 /* sysinfo */, L_TRAP, 0);
    f[n++] = JEQ(268 /* setns */, L_TRAP, 0);
    // Added for AEmulator Plus (2026-11-21): directory reads, to show a device node (a whiteout) as one (vmount.h)
    if (g_vm) f[n++] = JEQ(61 /* getdents64 */, L_TRAP, 0);
    // Added for AEmulator Plus (2026-11-14): memfd_create, to refuse ART's dual-view JIT code cache to an x86 guest (see trap2)
    f[n++] = JEQ(NR_memfd_create, L_TRAP, 0);
    // glibc 2.33+ (the static qemu-arm's) answers faccessat() with faccessat2 first and falls back to faccessat only on ENOSYS;
    // a phone kernel has it (5.8+), so without this entry every access() of a 32-bit guest went to the kernel with the
    // GUEST path, i.e. to the phone's own /system, /vendor... (EACCES for an app), never into the image.
    f[n++] = JEQ(NR_faccessat2, L_TRAP, 0);
    f[n++] = JEQ(452 /* fchmodat2 */, L_TRAP, 0);
    // Added for AEmulator Plus (2026-11-12): bionic of 17 starts programs with execveat(AT_FDCWD, path, ...), which was not
    // trapped: the phone's kernel got the GUEST path ("/system/bin/idmap2" is the phone's own /system: EACCES for an app),
    // so zygote's ExecuteBinary of idmap2 failed, OverlayConfig loaded no overlay and system_server died
    f[n++] = JEQ(281 /* execveat */, L_TRAP, 0);
    f[n++] = JEQ(280 /* bpf */, L_TRAP, 0);
    f[n++] = JEQ(21 /* epoll_ctl */, L_TRAP, 0);
    f[n++] = JEQ(73 /* ppoll */, L_TRAP, 0);
    f[n++] = JEQ(261 /* prlimit64 */, L_TRAP, 0);
    f[n++] = JEQ(164 /* setrlimit */, L_TRAP, 0);
    // Added for AEmulator Plus (2026-11-29): mlock/mlock2/mlockall, see the case 228 handler
    f[n++] = JEQ(228 /* mlock */, L_TRAP, 0);
    f[n++] = JEQ(230 /* mlockall */, L_TRAP, 0);
    f[n++] = JEQ(284 /* mlock2 */, L_TRAP, 0);
    f[n++] = JEQ(NR_uname_, L_TRAP, 0);                          // (2026-12-04, see the uname case)
    f[n++] = JEQ(NR_rt_sigprocmask, L_SIG, 0);
    f[n++] = JEQ(NR_prctl, L_PRCTL, 0);
    f[n++] = JEQ(NR_seccomp, L_TRAP, 0);
    f[n++] = JEQ(233 /* madvise */, L_MADV, 0);
    if (kf_missing(KF_WIPEONFORK)) f[n++] = JEQ(220 /* clone */, L_CLONE, 0);            // fork-style clone: the ranges of MADV_WIPEONFORK (kfeat.h)
    if (kf_missing(KF_CLONE3)) f[n++] = JEQ(435 /* clone3 */, L_TRAP, 0);
    if (kf_missing(KF_CLOSE_RANGE)) f[n++] = JEQ(436 /* close_range */, L_TRAP, 0);
    f[n++] = JEQ(NR_mmap, L_MMAP, g_trace == 2 ? L_ALL : L_ALLOW);
    // (trace-all: everything else traps too, but for the calls that cannot be made again from the handler - a new
    // thread or process starts on its own stack, a thread that leaves has already unmapped its stack)
    AT(L_ALL);
    f[n++] = JEQ(220 /* clone */, L_ALLOW, 0);
    f[n++] = JEQ(435 /* clone3 */, L_ALLOW, 0);
    f[n++] = JEQ(139 /* rt_sigreturn */, L_ALLOW, 0);
    f[n++] = JEQ(93 /* exit */, L_ALLOW, 0);
    f[n++] = JEQ(NR_exit_group, L_ALLOW, 0);
    f[n++] = JEQ(NR_munmap, L_ALLOW, L_TRAP);
    AT(L_PRCTL);                                                // PR_CAPBSET_DROP (24), PR_SET_SECCOMP (22), PR_SET_KEEPCAPS (8), PR_CAP_AMBIENT (47)
    f[n++] = LD(16); f[n++] = JEQ(24, L_TRAP, 0);
    f[n++] = JEQ(22, L_TRAP, 0);
    f[n++] = JEQ(8, L_TRAP, 0);
    f[n++] = JEQ(47, L_TRAP, L_ALLOW);
    AT(L_MADV);                                                 // MADV_DONTNEED (4), MADV_FREE (8), MADV_DONTNEED_LOCKED (24)
    f[n++] = LD(32); f[n++] = JEQ(4, L_TRAP, 0);
    f[n++] = JEQ(8, L_TRAP, 0);
    if (kf_missing(KF_WIPEONFORK)) { f[n++] = JEQ(18, L_TRAP, 0); f[n++] = JEQ(19, L_TRAP, 0); }   // MADV_WIPEONFORK / KEEPONFORK (kfeat.h)
    f[n++] = JEQ(24, L_TRAP, L_ALLOW);
    if (kf_missing(KF_WIPEONFORK)) { AT(L_CLONE); f[n++] = LD(16); f[n++] = JSET(0x100 /*CLONE_VM*/, L_ALLOW, L_TRAP); }
    AT(L_SIG);                                                  // only when a set is given and it is not SIG_UNBLOCK
    f[n++] = LD(16); f[n++] = JEQ(1, L_ALLOW, 0);
    f[n++] = LD(24); f[n++] = JEQ(0, 0, L_TRAP);
    f[n++] = LD(28); f[n++] = JEQ(0, L_ALLOW, L_TRAP);
    AT(L_MMAP);                                                 // read-only file mappings: the binder buffer is one
    f[n++] = LD(32);
    if (kf_trap_mmap_w()) f[n++] = JSET(2 /*PROT_WRITE*/, L_MMAPW, 0);
    f[n++] = JEQ(1, 0, L_ALLOW);
    f[n++] = LD(48); f[n++] = JEQ(0xffffffffu, L_ALLOW, L_TRAP);
    if (kf_trap_mmap_w()) {                                     // writable shared mapping of a file: maybe a region that went read-only
        AT(L_MMAPW);
        f[n++] = LD(40); f[n++] = JSET(1 /*MAP_SHARED*/, 0, L_ALLOW);
        f[n++] = LD(48); f[n++] = JEQ(0xffffffffu, L_ALLOW, L_TRAP);
    }
    AT(L_TRAP); f[n++] = RET(TRAP);
    AT(L_ALLOW); f[n++] = RET(ALLOW);
#undef AT
    if (n >= (int)(sizeof f / sizeof f[0]) || n > 250) die("seccomp filter too long", "");     // (jump offsets are bytes)
    for (int i = 0; i < n; i++) {
        if ((f[i].code & 7) != 5) continue;                     // jumps only
        if (f[i].jt >= 240) f[i].jt = (u8)(pos[f[i].jt - 240] - i - 1);
        if (f[i].jf >= 240) f[i].jf = (u8)(pos[f[i].jf - 240] - i - 1);
    }
    struct { u16 len; struct bpf *f; } prog = { (u16)n, f };
    S5(NR_prctl, 38 /*PR_SET_NO_NEW_PRIVS*/, 1, 0, 0, 0);
    if (S3(NR_prctl, 22 /*PR_SET_SECCOMP*/, 2, &prog) < 0) die("seccomp filter refused", "");
}

// ---------------------------------------------------------------------------------------------------- loader

struct ehdr { u8 ident[16]; u16 type, machine; u32 version; u64 entry, phoff, shoff; u32 flags; u16 ehsize, phentsize, phnum, shentsize, shnum, shstrndx; };
struct phdr { u32 type, flags; u64 offset, vaddr, paddr, filesz, memsz, align; };
struct image { u64 bias, entry, phdr; u16 phnum; char interp[256]; };

#define PG 4096UL
#define DN(x) ((x) & ~(PG - 1))
#define UP(x) DN((x) + PG - 1)

static int load_elf(const char *host, struct image *im) {
    long fd = S4(NR_openat, AT_FDCWD, host, 0x80000 /*O_CLOEXEC*/, 0);
    if (fd < 0) return (int)fd;
    struct ehdr eh; struct phdr ph[32];
    if (S4(NR_pread64, fd, &eh, sizeof eh, 0) != sizeof eh || eh.ident[0] != 0x7f || eh.ident[1] != 'E' ||
        eh.ident[4] != 2 || eh.machine != 183 || eh.phnum > 32) { S1(NR_close, fd); return -ENOEXEC; }
    if (S4(NR_pread64, fd, ph, eh.phnum * sizeof ph[0], eh.phoff) != (long)(eh.phnum * sizeof ph[0])) { S1(NR_close, fd); return -ENOEXEC; }
    u64 lo = ~0UL, hi = 0;
    im->interp[0] = 0; im->phdr = 0;
    for (int i = 0; i < eh.phnum; i++) {
        if (ph[i].type == 1) { if (ph[i].vaddr < lo) lo = ph[i].vaddr; if (ph[i].vaddr + ph[i].memsz > hi) hi = ph[i].vaddr + ph[i].memsz; }
        if (ph[i].type == 3 && ph[i].filesz < sizeof im->interp) { S4(NR_pread64, fd, im->interp, ph[i].filesz, ph[i].offset); im->interp[ph[i].filesz] = 0; }
    }
    lo = DN(lo); hi = UP(hi);
    u64 base = (u64)S6(NR_mmap, eh.type == 3 ? 0 : lo, hi - lo, 0, 0x22 | (eh.type == 3 ? 0 : 0x10), -1, 0);
    if (base >= (u64)-4095) { S1(NR_close, fd); return -ENOMEM; }
    u64 bias = base - lo;
    for (int i = 0; i < eh.phnum; i++) {
        if (ph[i].type != 1) continue;
        int prot = ((ph[i].flags & 4) ? 1 : 0) | ((ph[i].flags & 2) ? 2 : 0) | ((ph[i].flags & 1) ? 4 : 0);
        u64 s = DN(ph[i].vaddr) + bias, fe = ph[i].vaddr + ph[i].filesz + bias, me = UP(ph[i].vaddr + ph[i].memsz + bias);
        if (ph[i].filesz) {
            u64 r = (u64)S6(NR_mmap, s, UP(fe) - s, prot, 0x12 /*PRIVATE|FIXED*/, fd, DN(ph[i].offset));
            if (r >= (u64)-4095) { S1(NR_close, fd); return (int)r; }
        } else if (ph[i].memsz) {
            // nothing of it in the file (.bss as a segment of its own, the linker of 11's toolchain makes them): all
            // of it is fresh memory, from the start of its first page, which no file mapping above has covered
            S6(NR_mmap, s, me - s, prot, 0x32 /*PRIVATE|FIXED|ANONYMOUS*/, -1, 0);
            continue;
        }
        if (ph[i].memsz > ph[i].filesz) {
            if ((prot & 2) && UP(fe) > fe) memset((void *)fe, 0, UP(fe) - fe);
            if (me > UP(fe)) S6(NR_mmap, UP(fe), me - UP(fe), prot, 0x32, -1, 0);
        }
        if (ph[i].offset <= eh.phoff && eh.phoff < ph[i].offset + ph[i].filesz) im->phdr = ph[i].vaddr + (eh.phoff - ph[i].offset) + bias;
    }
    S1(NR_close, fd);
    im->bias = bias; im->entry = eh.entry + bias; im->phnum = eh.phnum;
    return 0;
}

static const char *env_get(char **envp, const char *k) {
    u64 n = slen(k);
    for (; *envp; envp++) if (pre(*envp, k) && (*envp)[n] == '=') return *envp + n + 1;
    return 0;
}

void aemu_main(u64 *sp) {
    long argc = (long)sp[0];
    char **argv = (char **)(sp + 1), **envp = argv + argc + 1;
    u64 *auxv; { char **e = envp; while (*e) e++; auxv = (u64 *)(e + 1); }
    if (argc < 3) die("usage: aemu64 <argv0> <guest program> [args…]", "");

    const char *r = env_get(envp, "AEMU64_ROOT");
    if (!r || !r[0] || slen(r) >= sizeof g_root) die("AEMU64_ROOT is not set", "");
    memcpy(g_root, r, slen(r) + 1); g_rootlen = slen(g_root);
    vm_init();                                                   // (vmount.h)
    // (vmount.h) a "magisk --post-fs-data" command opens the mount staging window: what it mounts until
    // this process exits is staged, then published. argv[2] is the program's host path - its name is
    // what counts - and the stage is one of the arguments after it.
    { const char *b = argv[2]; for (const char *q = argv[2]; *q; q++) if (*q == '/') b = q + 1;
      if (pre(b, "magisk")) for (long i = 3; i < argc; i++) if (seq(argv[i], "--post-fs-data")) { vm_stage_begin(); break; } }
    if ((r = env_get(envp, "AEMU64_PROPS")) && slen(r) < sizeof g_props) memcpy(g_props, r, slen(r) + 1);
    g_crash = env_get(envp, "AEMU64_CRASH") != 0;
    if ((r = env_get(envp, "AEMU64_INPUT")) && slen(r) < sizeof g_input) memcpy(g_input, r, slen(r) + 1);
    if ((r = env_get(envp, "AEMU64_PAD")) && slen(r) < sizeof g_pad) memcpy(g_pad, r, slen(r) + 1);
    if ((r = env_get(envp, "AEMU64_KBD")) && slen(r) < sizeof g_kbd) memcpy(g_kbd, r, slen(r) + 1);
    if ((r = env_get(envp, "AEMU64_SPEN")) && slen(r) < sizeof g_spen) memcpy(g_spen, r, slen(r) + 1);
    nh_set_env(env_get(envp, "AEMU64_NETDBG"), env_get(envp, "AEMU64_NETDNS"));
    if ((r = env_get(envp, "AEMU64_SDCARD")) && slen(r) < sizeof g_sd) { g_sdlen = slen(r); memcpy(g_sd, r, g_sdlen + 1); }
    guestfs_start_in_guest();
    if ((r = env_get(envp, "AEMU64_QEMU")) && slen(r) < sizeof g_qemu) memcpy(g_qemu, r, slen(r) + 1);
    if ((r = env_get(envp, "AEMU64_QEMU64")) && slen(r) < sizeof g_qemu64) memcpy(g_qemu64, r, slen(r) + 1);
    if ((r = env_get(envp, "AEMU64_BINDER")) && slen(r) < sizeof g_bsock) memcpy(g_bsock, r, slen(r) + 1);
    if ((r = env_get(envp, "AEMU64_BINDER_PROTOCOL"))) g_bproto = (int)atou(r);
    if ((r = env_get(envp, "AEMU64_HWBINDER")) && slen(r) < sizeof g_hwbsock) memcpy(g_hwbsock, r, slen(r) + 1);
    if ((r = env_get(envp, "AEMU64_VNDBINDER")) && slen(r) < sizeof g_vndbsock) memcpy(g_vndbsock, r, slen(r) + 1);
    if ((r = env_get(envp, "AEMU64_TUND")) && slen(r) < sizeof g_tunsock) memcpy(g_tunsock, r, slen(r) + 1);
    if ((r = env_get(envp, "AEMU64_TUNFLAG")) && slen(r) < sizeof g_tunflag) memcpy(g_tunflag, r, slen(r) + 1);
    if ((r = env_get(envp, "AEMU64_TUNEXEMPT")) && slen(r) < sizeof g_tunexempt) memcpy(g_tunexempt, r, slen(r) + 1);
    if ((r = env_get(envp, "AEMU64_ID"))) { g_uid = (int)atou(r); while (*r && *r != ',') r++; if (*r) g_gid = (int)atou(r + 1); }
    g_ruid = g_uid; g_rgid = g_gid;
    if (g_root[0]) ids_put();
    if (g_rootlen < 500) {
        memcpy(g_tracelog, g_root, g_rootlen); memcpy(g_tracelog + g_rootlen, "/dev/.aemu-trace-all", 21);
        if (S4(NR_faccessat, AT_FDCWD, g_tracelog, 0, 0) == 0) g_trace = 2;
        g_tracelog[g_rootlen + 16] = 0;
        if (!g_trace && S4(NR_faccessat, AT_FDCWD, g_tracelog, 0, 0) == 0) g_trace = 1;
        memcpy(g_tracelog + g_rootlen + 16, ".log", 5);
    }
    long n = S4(NR_readlinkat, AT_FDCWD, "/proc/self/exe", g_self, sizeof g_self - 1);
    if (n <= 0) die("cannot find myself", "");
    g_self[n] = 0;
    g_real_uid = (u32)S0(NR_getuid);
    { struct kstat st; if (S2(NR_fstat, 2, &st) == 0 && ((st.st_mode & 0170000) == 0100000 || (st.st_mode & 0170000) == 0010000)) {
        g_logdev = st.st_dev; g_logino = st.st_ino; g_logpipe = (st.st_mode & 0170000) == 0010000; }
      if (g_logpipe && S2(NR_fstat, 0, &st) == 0 && (st.st_mode & 0170000) == 0010000 && st.st_dev == g_logdev) g_inino = st.st_ino; }

    // the program: a host path under the root (from our own exec) or a guest path
    char pbuf[PATH_MAX]; int err = 0;
    const char *prog = xl(argv[2], pbuf, &err);
    if (!prog) die("bad path ", argv[2]);

    // "#!interpreter [arg]": run the interpreter on the script
    char head[256];
    long fd = S4(NR_openat, AT_FDCWD, prog, 0x80000, 0);
    if (fd < 0) die("cannot open ", argv[2]);
    long hn = S3(NR_read, fd, head, sizeof head - 1);
    S1(NR_close, fd);
    static char *nargv[4100];
    char **gargv = argv + 2; long gargc = argc - 2;
    const char *argv0 = argv[1];
    if (hn > 2 && head[0] == '#' && head[1] == '!') {
        head[hn] = 0;
        char *p = head + 2, *arg = 0; while (*p == ' ') p++;
        char *interp = p; while (*p && *p != ' ' && *p != '\n') p++;
        if (*p == ' ') { *p++ = 0; while (*p == ' ') p++; if (*p && *p != '\n') { arg = p; while (*p && *p != '\n') p++; } }
        *p = 0;
        static char ibuf[PATH_MAX], script[PATH_MAX];
        memcpy(script, argv[2], slen(argv[2]) + 1); unxl(script);
        long k = 0;
        nargv[k++] = interp; if (arg) nargv[k++] = arg; nargv[k++] = script;
        for (long i = 3; i < argc && k < 4096; i++) nargv[k++] = argv[i];
        nargv[k] = 0; gargv = nargv; gargc = k; argv0 = interp;
        static char ihold[256]; memcpy(ihold, interp, slen(interp) + 1); nargv[0] = ihold;
        if (arg) { static char ahold[256]; memcpy(ahold, arg, slen(arg) + 1); nargv[1] = ahold; }
        argv0 = ihold;
        if (!(prog = xl(ihold, ibuf, &err))) die("bad interpreter ", ihold);
        memcpy(g_exe, ihold, slen(ihold) + 1);
    } else {
        u64 l = slen(prog); if (l >= sizeof g_exe) l = sizeof g_exe - 1;
        memcpy(g_exe, prog, l); g_exe[l] = 0; unxl(g_exe);
        g_selinux = seq(g_exe, "/system/bin/servicemanager") || seq(g_exe, "/vendor/bin/vndservicemanager") || seq(g_exe, "/system/bin/vndservicemanager") ||
                    seq(g_exe, "/system/bin/keystore2");    // (it checks every call against the policy the same way)
    }

    vm_exe_put();    // Added for AEmulator Plus (2026-11-21): /proc/<pid>/exe of this process for the others (vmount.h)
    // sockets init would have made for the service: AEMU64_SOCK_<name>=<host path>,<octal mode>[,seqpacket|dgram]
    static char sockenv[12][80]; int nsock = 0;
    for (char **e = envp; *e; e++) {
        if (!pre(*e, "AEMU64_SOCK_") || nsock >= 12) continue;
        const char *name = *e + 12, *eq = name; while (*eq && *eq != '=') eq++;
        if (!*eq) continue;
        struct sockaddr_un sa; sa.family = 1;
        u64 pl = 0; const char *v = eq + 1; while (v[pl] && v[pl] != ',' && pl < 107) { sa.path[pl] = v[pl]; pl++; }
        sa.path[pl] = 0;
        u64 mode = 0; if (v[pl] == ',') for (const char *m = v + pl + 1; *m >= '0' && *m <= '7'; m++) mode = mode * 8 + (u64)(*m - '0');
        const char *ty = v + pl; if (*ty == ',') for (ty++; *ty && *ty != ','; ty++);
        // the type may carry options ("dgram+passcred": statsdw; taken for a stream socket nobody listens on, it
        // read as hung up for ever and statsd span in poll)
        int sty = pre(ty, ",seqpacket") ? 5 : pre(ty, ",dgram") ? 2 : 1 /*SOCK_STREAM*/;
        long s = S3(NR_socket, 1, sty, 0);
        if (s < 0) continue;
        for (const char *o = ty; *o; o++) if (pre(o, "+passcred")) { int one = 1; S5(NR_setsockopt, s, 1, 16 /*SO_PASSCRED*/, &one, 4); }
        S3(NR_unlinkat, AT_FDCWD, sa.path, 0);
        if (S3(NR_bind, s, &sa, 2 + pl + 1) < 0) { S1(NR_close, s); continue; }
        if (sty != 2) S3(NR_listen, s, 50, 0);    // stream/seqpacket: queue connects until the service calls listen() itself (e.g. a slow zygote_secondary); a bound-only socket gave ECONNREFUSED. Datagram sockets cannot listen.
        S4(NR_fchmodat, AT_FDCWD, sa.path, mode ? mode : 0660, 0);
        char *o = sockenv[nsock++]; u64 nl = (u64)(eq - name); if (nl > 40) nl = 40;
        memcpy(o, "ANDROID_SOCKET_", 15); memcpy(o + 15, name, nl); o[15 + nl] = '=';
        char t[24], *d = utoa((u64)s, t + sizeof t); memcpy(o + 16 + nl, d, slen(d) + 1);
    }

    // routing and firewall tools talk netlink to a kernel that will not answer an app: they "succeed" at once
    {
        const char *b = g_exe, *q;
        for (q = g_exe; *q; q++) if (*q == '/') b = q + 1;
        static const char *const mute[] = { "ip", "tc", "iptables", "ip6tables", "iptables-restore", "ip6tables-restore", "ndppd", 0 };
        // netd keeps one iptables-restore running and, after each batch of rules, sends "#PING" lines that the tool
        // echoes back: that echo is how it knows the batch went in. Nothing is listed, every batch is accepted.
        if (seq(b, "iptables-restore") || seq(b, "ip6tables-restore")) {
            char in[512]; long n; int bol = 1, ping = 0, at = 0;
            while ((n = S3(NR_read, 0, in, sizeof in)) > 0) for (long i = 0; i < n; i++) {
                if (bol) { ping = 1; at = 0; bol = 0; }
                if (ping && at < 5 && in[i] != "#PING"[at]) ping = 0;
                at++;
                if (in[i] == '\n') { if (ping && at >= 6) S3(NR_write, 1, "#PING\n", 6); bol = 1; }
            }
            S1(NR_exit_group, 0);
        }
        for (int i = 0; mute[i]; i++) if (seq(b, mute[i])) S1(NR_exit_group, 0);
    }
    struct image exe, ld;
    int is32 = 0;
    if (gargv != nargv) {
        long f2 = S4(NR_openat, AT_FDCWD, prog, 0x80000, 0);
        if (f2 >= 0) { hn = S3(NR_read, f2, head, 20); S1(NR_close, f2); }
    } else {                                    // a script: what matters is its interpreter
        long f2 = S4(NR_openat, AT_FDCWD, prog, 0x80000, 0);
        hn = f2 >= 0 ? S3(NR_read, f2, head, 20) : 0;
        if (f2 >= 0) S1(NR_close, f2);
    }
    // A 64-bit x86 program (e_machine 62) of an x86-64 firmware goes to qemu-x86_64; every other 64-bit program (arm64, 183)
    // is run natively as before. A 32-bit one goes to the 32-bit translator (qemu-arm, or qemu-i386 for an x86 firmware).
    int xl64 = hn > 19 && head[0] == 0x7f && head[4] == 2 && head[5] == 1 &&
               (((unsigned char)head[18]) | ((unsigned)(unsigned char)head[19] << 8)) == 62;
    if ((hn > 5 && head[0] == 0x7f && head[4] == 1) || xl64) {
        struct kstat st;
        if (S4(NR_newfstatat, AT_FDCWD, prog, &st, 0) == 0 && st.st_size < 1024) S1(NR_exit_group, 0);   // the engine's "true"
        const char *tq = xl64 ? g_qemu64 : g_qemu;
        if (!tq[0]) die(xl64 ? "x86-64 program and no translator (libqemu_x86_64.so): " : "32-bit program and no translator: ", prog);
        // a 32-bit program of a 64-bit firmware: qemu-arm translates the code, and its system calls come back
        // through the same filter. Guest addresses are host addresses (-B 0), so binder and ashmem work unchanged.
        static char *qargv[4100]; long k = 0;
        static char progcopy[PATH_MAX];
        memcpy(progcopy, prog, slen(prog) + 1);
        // by its guest path (the translator's own calls are translated like the guest's): it answers /proc/self/exe
        // itself, and the 8.x linker picks the library namespaces of a program by that path (/vendor/bin/ = a vendor
        // program, which is given the VNDK libraries)
        unxl(progcopy);
        qargv[k++] = (char *)tq; qargv[k++] = "-B"; qargv[k++] = "0"; qargv[k++] = "-0"; qargv[k++] = (char *)argv0; qargv[k++] = progcopy;
        for (long i = 1; i < gargc && k < 4096; i++) qargv[k++] = gargv[i];
        qargv[k] = 0; gargv = qargv; gargc = k; argv0 = tq; prog = tq; is32 = 1; g_is32 = 1; if (xl64) g_xlate64 = 1;
        { const char *q = tq; for (; *q; q++) if (q[0] == 'i' && q[1] == '3' && q[2] == '8' && q[3] == '6') break; if (xl64 || *q) g_xlate_x86 = 1; }   // qemu-x86_64, or qemu-i386 (x86 firmware's 32-bit programs)
    }
    // each world has its own libraries
    static char ldpath[64];
    memcpy(ldpath, is32 ? "LD_LIBRARY_PATH=/vendor/lib:/system/lib" : "LD_LIBRARY_PATH=/vendor/lib64:/system/lib64", is32 ? 40 : 44);
    // Android 9: no library path from outside. The linker gives every program its namespaces by where it lives, and
    // a path forced on a vendor program made it take the system's libraries instead of the VNDK snapshot of its own
    // release (8.1 HALs on 9: "cannot locate symbol").
    (void)ldpath;
    { char **w = envp; for (char **e = envp; *e; e++) if (!pre(*e, "LD_LIBRARY_PATH=")) *w++ = *e; *w = 0; }
    // ...except for the engine's own HAL services over a vendor's firmware (AEMU64_LIBPATH): they are built for the
    // VNDK of 8.1, which such a firmware does not have, and find the engine's copy of it by this path. The path is
    // for that one program: our variables do not pass an exec.
    static char ownlibs[200];
    { const char *lp = env_get(envp, "AEMU64_LIBPATH");
      if (lp && !is32 && slen(lp) < sizeof ownlibs - 20) { memcpy(ownlibs, "LD_LIBRARY_PATH=", 16); memcpy(ownlibs + 16, lp, slen(lp) + 1); } }
    if ((err = load_elf(prog, &exe))) die("cannot load ", prog);
    u64 entry = exe.entry, base = 0;
    if (exe.interp[0]) {
        char ib[PATH_MAX];
        const char *ih = xl(exe.interp, ib, &err);
        if (!ih || (err = load_elf(ih, &ld))) {
            // 10+: /system/bin/linker[64] is only a link to the runtime APEX (/apex/com.android.runtime/bin/linker[64]);
            // when that link does not resolve on the host (absolute target, APEX not in place) every program but the
            // bootstrap ones died with 127. The real bootstrap linker is in /system/bin/bootstrap/: try the APEX copy,
            // then that one.
            static const char *const l64[] = { "/apex/com.android.runtime/bin/linker64", "/system/bin/bootstrap/linker64", 0 };
            static const char *const l32[] = { "/apex/com.android.runtime/bin/linker", "/system/bin/bootstrap/linker", 0 };
            u64 il = slen(exe.interp);
            const char *const *alt = (il >= 8 && seq(exe.interp + il - 8, "linker64")) ? l64
                                   : (il >= 6 && seq(exe.interp + il - 6, "linker")) ? l32 : 0;
            int ok = 0;
            for (int a = 0; alt && alt[a] && !ok; a++) {
                if (seq(alt[a], exe.interp)) continue;
                char ab[PATH_MAX]; int e2 = 0;
                const char *ah = xl(alt[a], ab, &e2);
                if (ah && !load_elf(ah, &ld)) ok = 1;
            }
            if (!ok) die("cannot load the linker ", exe.interp);
        }
        entry = ld.entry; base = ld.bias;
    }

    kf_set_custom(env_get(envp, "QEMU_UNAME"));        // the release of the settings spoofer always wins
    kf_init(env_get(envp, "AEMU64_KF_MISSING"));       // the capabilities of the kernel, before the filter that depends on them
    // signal handler first, then the filter (once per process tree: it survives exec)
    struct { void *h; u64 flags; void *restorer; u64 mask; } sa = { (void *)on_sigsys, 4 /*SA_SIGINFO*/ | 0x40000000 /*SA_NODEFER*/ | 0x08000000 /*SA_ONSTACK*/, 0, 0 };
    if (S4(NR_rt_sigaction, SIGSYS, &sa, 0, 8) < 0) die("sigaction", "");
    u64 unblock = SYSBIT; S4(NR_rt_sigprocmask, 1, &unblock, 0, 8);
    {
        struct { void *h; u64 flags; void *restorer; u64 mask; } ca = { (void *)fatal_relay, 4 /*SA_SIGINFO*/ | 0x40000000 /*SA_NODEFER*/, 0, 0 };
        static const int fatal[] = { 11, 7, 4, 6, 8 };
        for (int i = 0; i < 5; i++) S4(NR_rt_sigaction, fatal[i], &ca, 0, 8);
    }
    if (g_trace) trace_line("start", (u64)is32, 0);
    tramp_init();
    if (!env_get(envp, "AEMU64_F")) install_filter();

    // A guest program runs as this runner, so the kernel's argument block holds the runner's own file as argv[0]. Android's
    // Process.setArgV0 rewrites that string in place, and getprogname() / Process.myProcessName() read it back: with the
    // .so path there, WebView.setDataDirectorySuffix() refused it ("contains a path separator") and input methods
    // (Baidu, Sogou) died in Application.onCreate. The program's path goes into the kernel's string (always the longer
    // one), as on a phone where argv[0] is /system/bin/app_process64 before setArgV0. 32-bit goes through qemu's own argv.
    if (!is32 && argv[0] && argv0 && slen(argv[0]) >= slen(argv0)) {
        char tmp[PATH_MAX];
        memcpy(tmp, argv0, slen(argv0) + 1);
        memcpy(argv[0], tmp, slen(argv0) + 1);
        argv0 = argv[0];
    }

    // the guest's initial stack: argc, argv, envp (without our variables), auxv
    u64 ne = 0; while (envp[ne]) ne++;
    u64 na = 0; while (auxv[na * 2]) na++;
    u64 words = 1 + (u64)gargc + 1 + ne + 13 + 1 + (na + 1) * 2;
    // built on the real stack, well below this frame (bionic and ART find the main stack by its mapping)
    u64 *w = (u64 *)(((u64)&words - (256UL << 10) - words * 8) & ~15UL), *top = w;
    *w++ = (u64)gargc;
    *w++ = (u64)argv0;
    for (long i = 1; i < gargc; i++) *w++ = (u64)gargv[i];
    *w++ = 0;
    for (u64 i = 0; i < ne; i++) if (!env_is_ours(envp[i])) *w++ = (u64)envp[i];
    for (int i = 0; i < nsock; i++) *w++ = (u64)sockenv[i];
    if (ownlibs[0]) *w++ = (u64)ownlibs;
    *w++ = 0;
    for (u64 i = 0; i < na; i++) {
        u64 t = auxv[i * 2], v = auxv[i * 2 + 1];
        switch (t) {
        case 3: v = exe.phdr; break;            // AT_PHDR
        case 4: v = sizeof(struct phdr); break; // AT_PHENT
        case 5: v = exe.phnum; break;           // AT_PHNUM
        case 7: v = base; break;                // AT_BASE
        case 9: v = exe.entry; break;           // AT_ENTRY
        case 31: v = (u64)argv0; break;         // AT_EXECFN
        }
        *w++ = t; *w++ = v;
    }
    *w++ = 0; *w++ = 0;
    enter_guest((void *)entry, top);
}
