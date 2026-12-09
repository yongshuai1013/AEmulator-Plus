// Host test of kfeat.h (aarch64, run under qemu-aarch64 or on a phone). The helpers the runner provides are restated here.
typedef unsigned long u64; typedef long i64; typedef unsigned int u32; typedef unsigned short u16; typedef unsigned char u8;
long sc(long nr, long a, long b, long c, long d, long e, long f);
#define S0(n) sc(n, 0, 0, 0, 0, 0, 0)
#define S1(n, a) sc(n, (long)(a), 0, 0, 0, 0, 0)
#define S2(n, a, b) sc(n, (long)(a), (long)(b), 0, 0, 0, 0)
#define S3(n, a, b, c) sc(n, (long)(a), (long)(b), (long)(c), 0, 0, 0)
#define S4(n, a, b, c, d) sc(n, (long)(a), (long)(b), (long)(c), (long)(d), 0, 0)
#define S5(n, a, b, c, d, e) sc(n, (long)(a), (long)(b), (long)(c), (long)(d), (long)(e), 0)
#define S6(n, a, b, c, d, e, f) sc(n, (long)(a), (long)(b), (long)(c), (long)(d), (long)(e), (long)(f))
enum { NR_mkdirat = 34, NR_unlinkat = 35, NR_ftruncate = 46, NR_faccessat = 48, NR_openat = 56, NR_close = 57, NR_read = 63, NR_write = 64,
       NR_readlinkat = 78, NR_exit_group = 94, NR_fcntl = 25, NR_mmap = 222, NR_memfd_create = 279 };
static u64 slen(const char *s) { u64 n = 0; while (s[n]) n++; return n; }
static int seq(const char *a, const char *b) { while (*a && *a == *b) a++, b++; return *a == *b; }
static int pre(const char *s, const char *p) { while (*p) if (*s++ != *p++) return 0; return 1; }
void *memcpy(void *d, const void *s, u64 n) { u8 *a = d; const u8 *b = s; while (n--) *a++ = *b++; return d; }
void *memset(void *d, int c, u64 n) { u8 *a = d; while (n--) *a++ = (u8)c; return d; }
static char *utoa(u64 v, char *end) { *--end = 0; do *--end = (char)('0' + v % 10); while (v /= 10); return end; }
static void say(const char *s) { S3(NR_write, 2, s, slen(s)); }
static void hex(u64 v) { char b[19] = "0x"; for (int i = 0; i < 16; i++) b[2 + i] = "0123456789abcdef"[(v >> (60 - 4 * i)) & 15]; b[18] = 0; say(b); }
static char g_root[512]; static u64 g_rootlen;
#define KF_FLOOR "5.10.100-master"
#include "kfeat.h"

static int fails;
#define CHECK(c) do { if (!(c)) { say("FAIL line "); char d[24]; say(utoa(__LINE__, d + sizeof d)); say(": " #c "\n"); fails++; } } while (0)
static int exists(const char *rel) { char p[640]; kf_path(p, rel); return S4(NR_faccessat, -100, p, 0, 0) == 0; }
static long fork_(void) { return S6(220, 17, 0, 0, 0, 0, 0); }

struct kcx { int n; int fds[8]; };
static long cb(int fd, void *p) { struct kcx *q = p; q->fds[q->n++] = fd; return S1(NR_close, fd); }

void aemu_main(u64 *sp) {
    (void)sp;
    static char tmpl[] = "/tmp/kfeat-test-XXXXXX";
    // a root with dev/ (mkdtemp is not here: take the pid)
    char d[24]; char *pid = utoa((u64)S0(172), d + sizeof d);
    memcpy(g_root, "/tmp/kfeat-t", 12); memcpy(g_root + 12, pid, slen(pid) + 1); g_rootlen = slen(g_root);
    (void)tmpl;
    S3(NR_mkdirat, -100, g_root, 0700);
    char p[640]; kf_path(p, "/dev"); S3(NR_mkdirat, -100, p, 0700);

    // 1. first start probes and keeps the answers; this sandbox kernel has the seal
    kf_init(0);
    CHECK(g_kf_probed == 1 && g_kf_probes_run == KF_COUNT);
    CHECK(g_kf[KF_SEAL_FUTURE] == 1);
    CHECK(exists("/dev/.aemu-kfeat"));
    CHECK(!kf_trap_mmap_w());
    // native kernel: the region keeps its plain name and nothing of ours is in the way
    long n = kf_ashmem_create(0);
    CHECK(n >= 0);
    char ser[17]; CHECK(!kf_ashmem_serial((int)n, ser));
    CHECK(kf_mmap_check(3, 1, n) == 0);
    S1(NR_close, n);

    // 2. the next process reads the file instead of probing
    int runs = g_kf_probes_run; g_kf_probed = 0; g_kf_ready = 0;
    kf_init(0);
    CHECK(g_kf_probed == 0 && g_kf_probes_run == runs && g_kf[KF_SEAL_FUTURE] == 1);

    // 3. another kernel build (other key) or a damaged file: asked again, never trusted
    kf_path(p, "/dev/.aemu-kfeat");
    long fd = S4(NR_openat, -100, p, 02000001 | 01000, 0600); S3(NR_write, fd, "aemu-kfeat 1\nkey 0000000000000001\nstatx 0\n", 41); S1(NR_close, fd);
    g_kf_probed = 0; kf_init(0);
    CHECK(g_kf_probed == 1 && g_kf[KF_SEAL_FUTURE] == 1);
    fd = S4(NR_openat, -100, p, 02000001 | 01000, 0600); S3(NR_write, fd, "garbage", 7); S1(NR_close, fd);
    g_kf_probed = 0; kf_init(0);
    CHECK(g_kf_probed == 1);

    // 4. a phone without the seal (forced): the mask is ours
    g_kf_ready = 0; kf_init("seal_future_write");
    CHECK(kf_missing(KF_SEAL_FUTURE) && kf_trap_mmap_w() && !kf_missing(KF_STATX));
    long a = kf_ashmem_create(02000000), b = kf_ashmem_create(0);
    CHECK(a >= 0 && b >= 0);
    CHECK(kf_ashmem_serial((int)a, ser));
    char ser2[17]; CHECK(kf_ashmem_serial((int)b, ser2));
    int same = 1; for (int i = 0; i < 16; i++) if (ser[i] != ser2[i]) same = 0;
    CHECK(!same);                                           // every region has a serial of its own
    S2(NR_ftruncate, a, 4096);
    CHECK(!kf_ashmem_ro((int)a));
    CHECK(kf_mmap_check(3, 1, a) == 0);                     // writable while it is
    CHECK(kf_ashmem_set_ro((int)a) == 0);
    CHECK(kf_ashmem_ro((int)a) && !kf_ashmem_ro((int)b));
    CHECK(kf_mmap_check(3, 1, a) == -1);                    // new writable shared mapping: EPERM
    CHECK(kf_mmap_check(2, 1, a) == -1);
    CHECK(kf_mmap_check(1, 1, a) == 0);                     // read-only shared: fine
    CHECK(kf_mmap_check(3, 2, a) == 0);                     // private: fine
    CHECK(kf_mmap_check(3, 1 | 0x20, -1) == 0);             // anonymous
    CHECK(kf_mmap_check(3, 1, b) == 0);                     // the other region stays writable
    long dup = S1(23, a);                                   // a dup (as over binder) is the same region
    CHECK(dup >= 0 && kf_ashmem_ro((int)dup));
    long ch = fork_();                                      // another process holding it
    if (ch == 0) S1(NR_exit_group, kf_ashmem_ro((int)a) && !kf_ashmem_ro((int)b) ? 0 : 3);
    int st = -1; S4(260, ch, &st, 0, 0);
    CHECK(st == 0);
    // an fd that is not ours
    long z = S2(NR_memfd_create, "other", 0);
    CHECK(!kf_ashmem_ro((int)z) && kf_mmap_check(3, 1, z) == 0 && !kf_ashmem_serial((int)z, ser));

    // 4b. a phone without MADV_WIPEONFORK (forced): advice 18 and 19 are ours, nothing else is
    g_kf_ready = 0; kf_init("wipe_on_fork");
    CHECK(kf_missing(KF_WIPEONFORK) && !kf_missing(KF_SEAL_FUTURE));
    CHECK(kf_madvise_standin(18) && kf_madvise_standin(19));
    CHECK(!kf_madvise_standin(4) && !kf_madvise_standin(8) && !kf_madvise_standin(24) && !kf_madvise_standin(0));
    // ...and one that has it is never touched
    g_kf_ready = 0; kf_init(0);
    CHECK(!kf_missing(KF_WIPEONFORK) == (g_kf[KF_WIPEONFORK] == 1));
    if (g_kf[KF_WIPEONFORK]) CHECK(!kf_madvise_standin(18) && !kf_madvise_standin(19));
    // the probe tells the truth about this kernel: when it says "native", a forked child really sees the page zeroed
    if (g_kf[KF_WIPEONFORK]) {
        long pg = S6(NR_mmap, 0, 4096, 3, 0x22, -1, 0);
        CHECK(pg > 0 && S3(233, pg, 4096, 18) == 0);
        *(volatile u8 *)pg = 9;
        long c = fork_();
        if (c == 0) S1(NR_exit_group, *(volatile u8 *)pg == 0 ? 0 : 5);
        int s2 = -1; S4(260, c, &s2, 0, 0);
        CHECK(s2 == 0 && *(volatile u8 *)pg == 9);
    }
    // an old cache (the list had no wipe_on_fork) is not trusted: asked again
    {
        char cp[640]; kf_path(cp, "/dev/.aemu-kfeat");
        char old6[200]; memcpy(old6, "aemu-kfeat 1\nkey ", 17); kf_hex16(g_kf_key, old6 + 17); old6[33] = 0;
        static const char rest[] = "\nseal_future_write 1\nstatx 0\nclose_range 0\npidfd_open 0\nmembarrier 0\nuserfaultfd 0\n";
        memcpy(old6 + 33, rest, sizeof rest);
        long fd = S4(NR_openat, -100, cp, 02000001 | 01000, 0600); S3(NR_write, fd, old6, 33 + sizeof rest - 1); S1(NR_close, fd);
        g_kf_probed = 0; g_kf_ready = 0; kf_init(0);
        CHECK(g_kf_probed == 1);
    }

    // 4c. MADV_WIPEONFORK stood in (forced): a forked child sees the page zeroed, the parent keeps it; KEEPONFORK takes it out again
    g_kf_ready = 0; kf_init("wipe_on_fork,clone3,close_range");
    CHECK(kf_missing(KF_WIPEONFORK) && kf_missing(KF_CLONE3) && kf_missing(KF_CLOSE_RANGE));
    CHECK(kf_fork_standin(17) && !kf_fork_standin(17 | 0x100 /*CLONE_VM*/) && kf_clone3_standin() && kf_close_range_standin());
    {
        long pg = S6(NR_mmap, 0, 3 * 4096, 3, 0x22, -1, 0);
        CHECK(pg > 0 && (pg & 4095) == 0);
        CHECK(kf_madvise_wipe((u64)pg + 1, 4096, 18) == -22);           // not page aligned
        CHECK(kf_madvise_wipe((u64)pg, 0, 18) == 0 && g_kf_wipe_n == 0);
        CHECK(kf_madvise_wipe((u64)pg, 2 * 4096, 18) == 0 && g_kf_wipe_n == 1);
        *(volatile u8 *)pg = 9; *(volatile u8 *)(pg + 4096) = 8; *(volatile u8 *)(pg + 8192) = 7;
        long c = kf_fork(17, 0, 0, 0, 0);
        if (c == 0) S1(NR_exit_group, (*(volatile u8 *)pg == 0 && *(volatile u8 *)(pg + 4096) == 0 && *(volatile u8 *)(pg + 8192) == 7) ? 0 : 5);
        int s2 = -1; S4(260, c, &s2, 0, 0);
        CHECK(s2 == 0 && *(volatile u8 *)pg == 9 && *(volatile u8 *)(pg + 4096) == 8);
        CHECK(kf_madvise_wipe((u64)pg + 4096, 4096, 19) == 0 && g_kf_wipe_n == 1);     // the second page is kept again
        c = kf_fork(17, 0, 0, 0, 0);
        if (c == 0) S1(NR_exit_group, (*(volatile u8 *)pg == 0 && *(volatile u8 *)(pg + 4096) == 8) ? 0 : 5);
        s2 = -1; S4(260, c, &s2, 0, 0);
        CHECK(s2 == 0);
        CHECK(kf_madvise_wipe((u64)pg, 4096, 19) == 0 && g_kf_wipe_n == 0);
        // a hole in the middle leaves two pieces
        CHECK(kf_madvise_wipe((u64)pg, 3 * 4096, 18) == 0 && kf_madvise_wipe((u64)pg + 4096, 4096, 19) == 0 && g_kf_wipe_n == 2);
        // an unmapped range is left alone (no fault in the child)
        S2(215 /*munmap*/, pg + 8192, 4096);
        c = kf_fork(17, 0, 0, 0, 0);
        if (c == 0) S1(NR_exit_group, *(volatile u8 *)pg == 0 ? 0 : 5);
        s2 = -1; S4(260, c, &s2, 0, 0);
        CHECK(s2 == 0);
        CHECK(kf_fork(17, 0x1000, 0, 0, 0) == -22);                      // a new stack is not for the handler
        g_kf_wipe_n = 0;
    }
    // 4d. clone3 stood in: a plain fork works, what cannot is ENOSYS as before
    {
        struct kf_clone_args ca = { 0, 0, 0, 0, 17 /*SIGCHLD*/, 0, 0, 0 };
        long c = kf_clone3(&ca, sizeof ca);
        if (c == 0) S1(NR_exit_group, 0);
        int s2 = -1; S4(260, c, &s2, 0, 0);
        CHECK(c > 0 && s2 == 0);
        CHECK(kf_clone3(0, 64) == -14 && kf_clone3(&ca, 56) == -22);
        struct kf_clone_args b = ca; b.stack = 0x1000; b.stack_size = 0x1000;
        CHECK(kf_clone3(&b, sizeof b) == -38);
        b = ca; b.flags = 0x100;  CHECK(kf_clone3(&b, sizeof b) == -38);     // CLONE_VM
        b = ca; b.flags = 0x1000; CHECK(kf_clone3(&b, sizeof b) == -38);     // CLONE_PIDFD
        b = ca; b.flags = 1ULL << 32; CHECK(kf_clone3(&b, sizeof b) == -38); // CLONE_CLEAR_SIGHAND
        b = ca; b.flags = 17;     CHECK(kf_clone3(&b, sizeof b) == -22);     // exit signal in the flags
        b = ca; b.exit_signal = 0x1ff; CHECK(kf_clone3(&b, sizeof b) == -22);
        u8 big[80]; memset(big, 0, sizeof big); memcpy(big, &ca, sizeof ca); big[70] = 1;
        CHECK(kf_clone3(big, sizeof big) == -38);                            // set_tid_size
    }
    // 4e. close_range stood in
    {
        long a1 = S3(NR_fcntl, 1, 0 /*F_DUPFD*/, 200), a2 = S3(NR_fcntl, 1, 0, 201), a3 = S3(NR_fcntl, 1, 0, 202);
        CHECK(a1 == 200 && a2 == 201 && a3 == 202);
        struct kcx cx; cx.n = 0;
        CHECK(kf_close_range(200, 201, 4 /*CLOEXEC*/, cb, &cx) == 0 && cx.n == 0);
        CHECK((S2(NR_fcntl, 200, 1) & 1) == 1 && (S2(NR_fcntl, 201, 1) & 1) == 1 && (S2(NR_fcntl, 202, 1) & 1) == 0);
        CHECK(kf_close_range(200, 201, 0, cb, &cx) == 0 && cx.n == 2);
        CHECK(S2(NR_fcntl, 200, 1) == -9 && S2(NR_fcntl, 201, 1) == -9 && S2(NR_fcntl, 202, 1) >= 0);   // EBADF; the third is untouched
        CHECK(kf_close_range(5, 3, 0, cb, &cx) == -22 && kf_close_range(0, 9, 1, cb, &cx) == -22);
        CHECK(kf_close_range(3, 0xffffffffu, 4, cb, &cx) == 0 && (S2(NR_fcntl, 202, 1) & 1) == 1);     // posix_spawn's call
        S1(NR_close, 202);
    }
    g_kf_ready = 0; kf_init(0);

    // 5. new probe run drops the old marks
    CHECK(exists("/dev/.aemu-ashro"));
    kf_ashro_purge();
    CHECK(!kf_ashmem_ro((int)a));

    // 6. the guest's release: below the floor (5.10.100) it is replaced, equal or newer is never touched, the spoofer always wins
    char r1[65] = "4.19.157-perf+", r2[65] = "5.10.100", r3[65] = "5.10.149-android12", r4[65] = "6.1.25", r5[65] = "weird", r6[65] = "3.18", r7[65] = "5.10.99-x";
    CHECK(kf_release_floor(r1) && seq(r1, "5.10.100-master"));
    CHECK(!kf_release_floor(r2) && seq(r2, "5.10.100"));
    CHECK(!kf_release_floor(r3) && seq(r3, "5.10.149-android12"));
    CHECK(!kf_release_floor(r4) && !kf_release_floor(r5) && seq(r5, "weird"));
    CHECK(kf_release_floor(r6) && seq(r6, "5.10.100-master"));
    CHECK(kf_release_floor(r7) && seq(r7, "5.10.100-master"));
    kf_set_custom("4.4.1-mine");                            // custom: wins over a lower and over a higher host release
    char c1[65] = "3.10.0", c2[65] = "6.6.30-android15";
    CHECK(kf_release_floor(c1) && seq(c1, "4.4.1-mine") && kf_release_floor(c2) && seq(c2, "4.4.1-mine"));
    kf_set_custom(0);                                       // and empty means "not set"
    char c3[65] = "6.6.30";
    CHECK(!kf_release_floor(c3) && seq(c3, "6.6.30"));

    say(fails ? "kfeat_test: FAILED\n" : "kfeat_test: ok\n");
    S1(NR_exit_group, fails ? 1 : 0);
}
