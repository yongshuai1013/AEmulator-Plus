// vmount.h — mounts, tmpfs and device nodes for aemu64 (AEmulator Plus addition, 2026-11-21).
//
// Included by every native/guest64/<api>/run64.c (see tools/patch_guest64_vmount.py). Until now mount(2) and mknod(2) of a
// device node were "accepted and ignored" / refused: a script that bind-mounted a certificate directory, mounted a tmpfs
// or made a whiteout (`mknod x c 0 0`) was told it had worked (or failed) and nothing changed. This file gives the guest
// the real thing as far as an app process can: there is no kernel to ask, so the mount table lives here and path
// translation (xl) consults it.
//
// Switched on per VM by <root>/dev/.aemu-vmount (the host writes it when Root/Magisk is on, see MagiskCore.prepareTmp).
// Without that file nothing in here is active and the engine behaves exactly as before.
//
// MOUNTS
//   One table for the whole VM (there are no mount namespaces: setns/unshare stay no-ops), in <root>/dev/.aemu-mounts,
//   mapped MAP_SHARED by every guest process, read lock-free (seqlock) on every path the guest names, written under a
//   spin lock by mount/umount. The host deletes the file before every boot, so mounts never outlive a boot.
//   - bind (MS_BIND, MS_REC): directory over directory or file over file; the target then reads the source.
//   - tmpfs / ramfs: a fresh empty directory (<root>/dev/.aemu-tmpfs/<n>) shown at the target, hiding what was there.
//   - MS_MOVE, umount2, remount (no-op: the tree is writable), propagation changes (no-op: one table).
//   - /proc/mounts and /proc/self/mountinfo list them (toybox's umount only unmounts what it finds there).
//   - stat() of something on a tmpfs reports that tmpfs's own st_dev, so `mountpoint` works.
//   Only targets where a module or a root user would mount are honoured (vm_allowed). Everything the firmware's own
//   programs mount at boot (/dev, /proc, /sys, /data/data, /storage, /mnt, /linkerconfig, /apex/<name> ...) is still
//   accepted and ignored, because the image is built on that and the boot depends on it.
//   Not done: per-process mount namespaces; relative paths and *at() lookups relative to a directory descriptor do not
//   see mounts (only absolute paths do); overlayfs and block-device file systems (ENODEV).
//
// DEVICE NODES
//   An app cannot mknod(2) a character device, and there is no device for a file system to hold. mknod of S_IFCHR/S_IFBLK
//   makes a symbolic link whose target is "\1aemu-dev:<c|b>:<major>:<minor>:<octal mode>"; the guest is shown a device:
//   lstat/stat/statx report S_IFCHR + rdev, getdents64 reports DT_CHR, readlink says EINVAL, access() succeeds, open()
//   gives /dev/null etc. for the usual numbers and ENXIO for the rest. A 0:0 character device is an overlay whiteout,
//   which is how Magisk modules delete stock files (MagiskCore.Overlay understands the same marker on the host side).
//
// Needs from run64.c (all defined above the include point): types, S*() and NR_*, slen/seq/pre/mem*, norm, xl_x, unxl,
// struct kstat, fake_owner, fake_memfile, utoa, g_root/g_rootlen, PB(), P(), trap2_base.

#ifndef AEMU_VMOUNT_H
#define AEMU_VMOUNT_H

#define VM_PATH 400

// OWNER ACCESS (2026-11-21). Magisk makes some of its own directories with mode 000 (".magisk/worker/system" of the magic mount,
// then "mkdir .../system/bin" inside it) and leaves /data/adb/magisk.db at 000. A real root walks through such a mode; here the
// guest's "root" is the plain host user that runs the app, to whom mode 000 is a locked door ("mkdir ... Permission denied").
// So, for the emulated root (g_uid == 0) of a VM with the feature on (g_vm), the owner bits are never taken away: a directory
// made or chmod-ed gets at least rwx for its owner, anything else at least rw. Nothing else is changed: group/other bits stay
// as asked, other guest users get what they asked for, and without <root>/dev/.aemu-vmount this returns the mode untouched.
// mkdirat: mode a[2]. fchmodat (and 16+'s fchmodat2): mode a[2], the target is looked up to tell a directory from a file.
static long vm_mode_fix(long nr, long dirfd, const char *host, long mode) {
    if (!g_vm || g_uid != 0 || !host) return mode;
    if (nr == NR_mkdirat) return mode | 0700;
    if (nr == NR_fchmodat) {
        struct kstat st;
        if (S4(NR_newfstatat, dirfd, host, &st, 0) < 0) return mode;      // nothing there: the call fails by itself
        if ((st.st_mode & 0170000) == 0120000) return mode;                // a link: its own mode means nothing
        return mode | (((st.st_mode & 0170000) == 0040000) ? 0700 : 0600);
    }
    return mode;
}
#define VM_MAXREC 8192
#define VM_FILE 16777216
#define VM_MAGIC 0x564d5431u
#define VM_BIND 1
#define VM_TMPFS 2

#define VMF_EPERM 1
#define VMF_ENOENT 2
#define VMF_ENXIO 6
#define VMF_EFAULT 14
#define VMF_EBUSY 16
#define VMF_EEXIST 17
#define VMF_ENODEV 19
#define VMF_ENOTDIR 20
#define VMF_EINVAL 22
#define VMF_ENAMETOOLONG 36
#define VMF_ELOOP 40
#define VMF_ENOSPC 28

#define VMF_MS_REMOUNT 32UL
#define VMF_MS_BIND 4096UL
#define VMF_MS_MOVE 8192UL
#define VMF_MS_REC 16384UL
#define VMF_MS_UNBINDABLE (1UL << 17)
#define VMF_MS_PRIVATE (1UL << 18)
#define VMF_MS_SLAVE (1UL << 19)
#define VMF_MS_SHARED (1UL << 20)

struct vm_rec {
    u32 used, ord, id, dev;
    u8 kind, alias; u16 keylen; u32 view;   // 0: shared, visible to every lookup — 1: staged (the staging window below)
    char key[VM_PATH];      // where it is mounted: a path in the image, symlinks resolved, mounts below it already crossed
    char src[VM_PATH];      // what is shown there: likewise
    char disp[VM_PATH];     // the target as the caller spelled it (what /proc/mounts shows)
};
struct vm_tab { u32 magic, lock, seq, live, nextord, nextid, staging, stage_owner, pad[8]; struct vm_rec r[VM_MAXREC]; };
_Static_assert(sizeof(struct vm_tab) <= VM_FILE, "mount table does not fit its file");

static struct vm_tab *g_vmt;

struct vm_wr { int crossed; int fin; u32 kind; u32 dev; };

static long trap2_base(long nr, long *a, void *uc, char **pbp);

// ------------------------------------------------------------------------------------------------ the table

static int vm_memeq(const char *a, const char *b, u64 n) { while (n--) if (*a++ != *b++) return 0; return 1; }

static void vm_wlock(void) {
    for (u64 i = 0;; i++) {
        u32 z = 0;
        if (__atomic_compare_exchange_n(&g_vmt->lock, &z, 1, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) break;
        if (i > 200000) break;                               // the owner died holding it: take over
        S0(NR_sched_yield);
    }
    u32 s = __atomic_load_n(&g_vmt->seq, __ATOMIC_RELAXED);
    if (!(s & 1)) __atomic_store_n(&g_vmt->seq, s + 1, __ATOMIC_RELEASE);      // odd: readers wait or retry
    if (g_vmt->magic != VM_MAGIC) { g_vmt->magic = VM_MAGIC; g_vmt->nextord = 1; g_vmt->nextid = 1; }
}
static void vm_wunlock(void) {
    __atomic_store_n(&g_vmt->seq, __atomic_load_n(&g_vmt->seq, __ATOMIC_RELAXED) + 1, __ATOMIC_RELEASE);   // even again
    __atomic_store_n(&g_vmt->lock, 0, __ATOMIC_RELEASE);
}

static u32 vm_newid(void) { vm_wlock(); u32 id = g_vmt->nextid++; vm_wunlock(); return id; }

static u64 vm_makedev(u32 maj, u32 min) {
    return ((u64)(maj & 0xfffu) << 8) | (u64)(min & 0xffu) | ((u64)(min & ~0xffu) << 12) | ((u64)(maj & ~0xfffu) << 32);
}

// (the write lock is held) the first free slot filled with a record of the given view; 0 or -VMF_ENOSPC
static int vm_slot_locked(u32 kind, const char *key, const char *src, const char *disp, u32 id, int alias, u32 dev, u32 view) {
    for (int i = 0; i < VM_MAXREC; i++) if (!g_vmt->r[i].used) {
        struct vm_rec *r = &g_vmt->r[i];
        r->ord = g_vmt->nextord++; r->id = id; r->dev = dev; r->kind = (u8)kind; r->alias = (u8)alias; r->view = view;
        r->keylen = (u16)slen(key);
        memcpy(r->key, key, slen(key) + 1); memcpy(r->src, src, slen(src) + 1); memcpy(r->disp, disp, slen(disp) + 1);
        __atomic_store_n(&r->used, 1, __ATOMIC_RELEASE);
        __atomic_add_fetch(&g_vmt->live, 1, __ATOMIC_RELAXED);
        return 0;
    }
    return -VMF_ENOSPC;
}

static int vm_add(u32 kind, const char *key, const char *src, const char *disp, u32 id, int alias, u32 dev) {
    if (slen(key) >= VM_PATH || slen(src) >= VM_PATH || slen(disp) >= VM_PATH) return -VMF_ENAMETOOLONG;
    vm_wlock();
    int rc = vm_slot_locked(kind, key, src, disp, id, alias, dev, g_vmt->staging ? 1 : 0);
    vm_wunlock();
    return rc;
}

static void vm_remove_id(u32 id) {
    vm_wlock();
    for (int i = 0; i < VM_MAXREC; i++)
        if (g_vmt->r[i].used && g_vmt->r[i].id == id) { g_vmt->r[i].used = 0; __atomic_sub_fetch(&g_vmt->live, 1, __ATOMIC_RELAXED); }
    vm_wunlock();
}

// Walks an absolute, normalised path component by component the way a lookup crosses mount points: whenever the path so
// far is the target of a mount it continues on what is mounted there (and, if that is itself a mount target, on that).
// out gets the result; w says whether a mount was crossed, which record sat at the very last component and what kind the
// last one crossed was. The path never climbs: it is already normalised.
static int vm_walk1(const char *path, char *out, u64 cap, struct vm_wr *w) {
    u64 o = 0;
    u32 staging = g_vmt->staging;   // while the window is open, staged records are candidates too (below)
    out[0] = 0; w->crossed = 0; w->fin = -1; w->kind = 0; w->dev = 0;
    const char *p = path;
    while (*p) {
        while (*p == '/') p++;
        if (!*p) break;
        const char *e = p; while (*e && *e != '/') e++;
        u64 cl = (u64)(e - p);
        if (o + cl + 2 > cap) return -VMF_ENAMETOOLONG;
        out[o++] = '/'; memcpy(out + o, p, cl); o += cl; out[o] = 0;
        p = e;
        u32 last = 0; w->fin = -1;
        for (int guard = 0; guard < 24; guard++) {
            int best = -1; u32 bord = 0xffffffffu;
            for (int i = 0; i < VM_MAXREC; i++) {
                struct vm_rec *r = &g_vmt->r[i];
                if (!r->used || (r->view && !staging) || r->ord <= last || r->keylen != o || r->ord >= bord) continue;
                if (vm_memeq(r->key, out, o)) { best = i; bord = r->ord; }
            }
            if (best < 0) break;
            struct vm_rec *r = &g_vmt->r[best];
            u64 sl = slen(r->src);
            if (sl >= VM_PATH || sl + 1 > cap) return -VMF_ENAMETOOLONG;
            memcpy(out, r->src, sl + 1); o = sl;
            last = bord; w->fin = best; w->crossed = 1; w->kind = r->kind; w->dev = r->dev;
        }
    }
    if (!o) { out[0] = '/'; out[1] = 0; }
    return 0;
}

static int vm_walk(const char *path, char *out, u64 cap, struct vm_wr *w) {
    if (!g_vmt || !__atomic_load_n(&g_vmt->live, __ATOMIC_RELAXED)) {
        u64 l = slen(path);
        if (l + 1 > cap) return -VMF_ENAMETOOLONG;
        memcpy(out, path, l + 1); w->crossed = 0; w->fin = -1; w->kind = 0; w->dev = 0;
        return 0;
    }
    for (int tries = 0; tries < 100; tries++) {
        u32 s1 = __atomic_load_n(&g_vmt->seq, __ATOMIC_ACQUIRE);
        if (s1 & 1) { S0(NR_sched_yield); continue; }
        int rc = vm_walk1(path, out, cap, w);
        if (__atomic_load_n(&g_vmt->seq, __ATOMIC_ACQUIRE) == s1) return rc;
    }
    return vm_walk1(path, out, cap, w);                     // a writer that never finished: best effort
}

// xl() calls this for every absolute path the guest names (see the hook in xl_x).
static void vm_rewrite(char *n, u64 cap) {
    if (!g_vmt || !__atomic_load_n(&g_vmt->live, __ATOMIC_RELAXED)) return;
    if (g_rootlen && pre(n, g_root) && (n[g_rootlen] == '/' || !n[g_rootlen])) return;     // already a host path (our own argv)
    u64 l = slen(n);
    if (l > 1000) return;
    char out[1104]; struct vm_wr w;
    if (vm_walk(n, out, sizeof out, &w) < 0 || !w.crossed) return;
    u64 ol = slen(out);
    if (ol + 1 > cap) return;
    memcpy(n, out, ol + 1);
}

// ------------------------------------------------------------------------------------------------ paths

// The path as an absolute, normalised guest path (a relative one is taken from the working directory).
static int vm_abs(const char *p, char *out, u64 cap) {
    if (!p) return -VMF_EFAULT;
    if (p[0] == '/') return norm(p, out, cap);
    char cw[1104];
    long n = S2(NR_getcwd, cw, sizeof cw);
    if (n <= 0) return -VMF_ENOENT;
    unxl(cw);
    u64 l = slen(cw), pl = slen(p);
    if (l + pl + 2 > sizeof cw) return -VMF_ENAMETOOLONG;
    if (l == 1) l = 0;
    cw[l] = '/'; memcpy(cw + l + 1, p, pl + 1);
    return norm(cw, out, cap);
}

static int vm_outside(const char *c) {                      // not part of the image: the phone's own /dev, /proc, /sys
    return (pre(c, "/dev") && (c[4] == '/' || !c[4])) || (pre(c, "/proc") && (c[5] == '/' || !c[5])) || (pre(c, "/sys") && (c[4] == '/' || !c[4]));
}

// Every symbolic link of an absolute guest path resolved, an absolute link taken from the root of the image (the kernel
// of the phone would take it from its own). Used when a mount is made, so a path is kept under one spelling.
static int vm_canon(const char *in, char *out, u64 cap) {
    char work[1104], cur[1104], lk[600], host[1700], nw[1104];
    u64 il = slen(in);
    if (il >= sizeof work) return -VMF_ENAMETOOLONG;
    memcpy(work, in, il + 1);
    for (int hops = 0; hops <= 40;) {
        u64 co = 0; cur[0] = 0;
        const char *p = work; int restart = 0;
        while (*p && !restart) {
            while (*p == '/') p++;
            if (!*p) break;
            const char *e = p; while (*e && *e != '/') e++;
            u64 cl = (u64)(e - p), save = co;
            if (co + cl + 2 > sizeof cur) return -VMF_ENAMETOOLONG;
            cur[co++] = '/'; memcpy(cur + co, p, cl); co += cl; cur[co] = 0;
            long n = -1;
            if (!vm_outside(cur) && g_rootlen + co + 1 <= sizeof host) {
                memcpy(host, g_root, g_rootlen); memcpy(host + g_rootlen, cur, co + 1);
                n = S4(NR_readlinkat, AT_FDCWD, host, lk, sizeof lk - 1);
            }
            if (n > 0) {
                lk[n] = 0;
                if (++hops > 40) return -VMF_ELOOP;
                u64 no = 0, rest = slen(e);
                if (lk[0] != '/') { memcpy(nw, cur, save); no = save; nw[no++] = '/'; }
                if (no + (u64)n + rest + 2 > sizeof nw) return -VMF_ENAMETOOLONG;
                memcpy(nw + no, lk, (u64)n); no += (u64)n; memcpy(nw + no, e, rest + 1);
                int err = norm(nw, work, sizeof work);
                if (err) return err;
                restart = 1;
            }
            p = e;
        }
        if (!restart) {
            if (!co) { cur[0] = '/'; cur[1] = 0; co = 1; }
            if (co + 1 > cap) return -VMF_ENAMETOOLONG;
            memcpy(out, cur, co + 1);
            return 0;
        }
    }
    return -VMF_ELOOP;
}

// Where a mount may be made. Everything else is accepted and ignored, as it always was (see the header).
static int vm_under(const char *c, const char *pfx) { u64 l = slen(pfx); return pre(c, pfx) && (c[l] == '/' || !c[l]); }
static int vm_allowed(const char *c) {
#ifdef VM_PARTROOTS
    // Partition seat (only the generations that define VM_PARTROOTS): the partition roots
    // themselves are mount points — the host seeds them at vm_init (vm_part_seed below).
    if (seq(c, "/system") || seq(c, "/data") || seq(c, "/cache") || seq(c, "/vendor")) return 1;
#endif
    static const char *const ok[] = { "/system", "/system_ext", "/product", "/vendor", "/odm", "/oem", "/vendor_dlkm", "/odm_dlkm",
                                      "/system_dlkm", "/debug_ramdisk", "/sbin", "/data/adb", "/data/local", "/data/misc", 0 };
    for (int i = 0; ok[i]; i++) if (vm_under(c, ok[i]) && !seq(c, ok[i])) return 1;      // never the root of one of them
    if (vm_under(c, "/apex")) {                              // /apex/<name>/<something>, not /apex/<name>: apexd's own bind mounts stay as they were
        const char *q = c + 5; int depth = 0;
        while (*q) { if (*q == '/') { depth++; q++; while (*q && *q != '/') q++; } else q++; }
        return depth >= 2;
    }
    return 0;
}

static long vm_stat_id(const char *id, u32 *mode, char *pb) {
    int err = 0;
    const char *h = xl_x(id, pb, &err, 0);
    if (!h) return err ? err : -VMF_ENOENT;
    struct kstat st;
    long r = S4(NR_newfstatat, AT_FDCWD, h, &st, 0);
    if (r < 0) return r;
    *mode = st.st_mode;
    return 0;
}

// ------------------------------------------------------------------------------------------------ mount, umount

static long vm_alias(const char *lex, const char *tc, const char *tid, u32 kind, const char *src, u32 id, u32 dev) {
    // the target spelled another way than its resolved form is the same place: both name it (only when nothing was
    // crossed on the way, otherwise the spelled path crosses the same mounts to get there)
    if (!seq(lex, tc) && seq(tid, tc)) return vm_add(kind, lex, src, lex, id, 1, dev);
    return 0;
}

static long vm_do_bind(const char *src, const char *t, const char *tc, int rec, char **pbp) {
    char s[1104], scn[1104], sid[1104], tid[1104];
    struct vm_wr w, w2;
    long e;
    if (!src) return -VMF_EFAULT;
    if ((e = vm_abs(src, s, sizeof s)) < 0) return e;
    if ((e = vm_canon(s, scn, sizeof scn)) < 0) return e;
    if ((e = vm_walk(scn, sid, sizeof sid, &w)) < 0) return e;
    if ((e = vm_walk(tc, tid, sizeof tid, &w2)) < 0) return e;
    u32 sm = 0, tm = 0;
    if ((e = vm_stat_id(sid, &sm, PB(0))) < 0) return e;
    if ((e = vm_stat_id(tid, &tm, PB(1))) < 0) return e;
    if (((sm & 0170000) == 0040000) != ((tm & 0170000) == 0040000)) return -VMF_ENOTDIR;
    u32 id = vm_newid();
    if ((e = vm_add(VM_BIND, tid, sid, t, id, 0, 0)) < 0) return e;
    if ((e = vm_alias(t, tc, tid, VM_BIND, sid, id, 0)) < 0) { vm_remove_id(id); return e; }
    if (rec && g_vmt) {                                      // --rbind: what is mounted below the source shows below the target
        u64 sl = slen(sid);
        struct vm_rec cp[64]; int nc = 0;
        for (int i = 0; i < VM_MAXREC && nc < 64; i++) {
            struct vm_rec *r = &g_vmt->r[i];
            if (r->used && !r->alias && r->id != id && pre(r->key, sid) && r->key[sl] == '/') cp[nc++] = *r;
        }
        for (int i = 0; i < nc; i++) {
            char k[VM_PATH];
            u64 tl = slen(tid), rl = slen(cp[i].key + sl);
            if (tl + rl + 1 > sizeof k) continue;
            memcpy(k, tid, tl); memcpy(k + tl, cp[i].key + sl, rl + 1);
            vm_add(cp[i].kind, k, cp[i].src, k, vm_newid(), 0, cp[i].dev);
        }
    }
    return 0;
}

static long vm_do_tmpfs(const char *t, const char *tc, const char *data, char **pbp) {
    char tid[1104], h[600], bs[64], num[24];
    struct vm_wr w;
    long e;
    u32 tm = 0;
    if ((e = vm_walk(tc, tid, sizeof tid, &w)) < 0) return e;
    if ((e = vm_stat_id(tid, &tm, PB(1))) < 0) return e;
    if ((tm & 0170000) != 0040000) return -VMF_ENOTDIR;
    u32 mode = 01777;
    if (data) {                                              // "mode=755,size=..."
        for (const char *q = data; *q; q++)
            if ((q == data || q[-1] == ',') && pre(q, "mode=")) { u32 v = 0; for (q += 5; *q >= '0' && *q <= '7'; q++) v = v * 8 + (u32)(*q - '0'); mode = v & 07777; break; }
    }
    u32 id = vm_newid();
    if (g_rootlen + 40 > sizeof h) return -VMF_ENAMETOOLONG;
    memcpy(h, g_root, g_rootlen); memcpy(h + g_rootlen, "/dev/.aemu-tmpfs", 17);
    S3(NR_mkdirat, AT_FDCWD, h, 0700);                       // (exists after the first one)
    char *d = utoa((u64)id, num + sizeof num);
    memcpy(bs, "/dev/.aemu-tmpfs/", 17); memcpy(bs + 17, d, slen(d) + 1);
    memcpy(h + g_rootlen, bs, slen(bs) + 1);
    if ((e = S3(NR_mkdirat, AT_FDCWD, h, 0700)) < 0 && e != -VMF_EEXIST) return e;
    // the host's own permission check applies to the guest's accesses (every file of the image is the app's): the owner
    // keeps full access whatever mode the mount asked for; what the guest sees is faked from the mode by stat
    S4(NR_fchmodat, AT_FDCWD, h, (mode & 0777) | 0700, 0);
    u32 dev = (u32)(100 + id);
    if ((e = vm_add(VM_TMPFS, tid, bs, t, id, 0, dev)) < 0) return e;
    if ((e = vm_alias(t, tc, tid, VM_TMPFS, bs, id, dev)) < 0) { vm_remove_id(id); return e; }
    return 0;
}

static long vm_do_move(const char *src, const char *t, const char *tc, char **pbp) {
    char s[1104], scn[1104], sid[1104], tid[1104];
    struct vm_wr w, w2;
    long e;
    u32 tm = 0;
    if (!src) return -VMF_EFAULT;
    if ((e = vm_abs(src, s, sizeof s)) < 0) return e;
    if ((e = vm_canon(s, scn, sizeof scn)) < 0) return e;
    if ((e = vm_walk(scn, sid, sizeof sid, &w)) < 0) return e;
    if (w.fin < 0) return -VMF_EINVAL;                       // not a mount point
    if ((e = vm_walk(tc, tid, sizeof tid, &w2)) < 0) return e;
    if ((e = vm_stat_id(tid, &tm, PB(1))) < 0) return e;
    struct vm_rec old = g_vmt->r[w.fin];
    vm_remove_id(old.id);
    u32 id = vm_newid();
    if ((e = vm_add(old.kind, tid, old.src, t, id, 0, old.dev)) < 0) return e;
    return vm_alias(t, tc, tid, old.kind, old.src, id, old.dev);
}

// Magisk's own daemon "magic mounts" the modules' files with these calls; MagiskCore.Overlay already puts them in place (on the
// host, reverted at the next boot), so for the daemon itself mount stays accepted-and-ignored: doing both would cost every path
// lookup a table of hundreds of entries for nothing. Scripts and tools it runs (sh, mount) are not affected.
static int vm_is_magisk(void) {
    const char *b = g_exe; for (const char *q = g_exe; *q; q++) if (*q == '/') b = q + 1;
    return pre(b, "magisk");
}

#ifdef VM_PARTROOTS
static int vm_part_root(const char *c) {
    return seq(c, "/system") || seq(c, "/data") || seq(c, "/cache") || seq(c, "/vendor");
}

// Seat a partition root: an identity record (its tree is its body), carrying the mounted
// state for /proc/mounts and umount. Scan and insert under one write lock (vm_add would
// not dedup, and every guest process runs the seeding at vm_init).
static long vm_part_seat(const char *tc) {
    long r = 0;
    vm_wlock();
    for (int i = 0; i < VM_MAXREC; i++)
        if (g_vmt->r[i].used && !g_vmt->r[i].alias && seq(g_vmt->r[i].key, tc)) { vm_wunlock(); return 0; }
    int slot = -1;
    for (int i = 0; i < VM_MAXREC; i++) if (!g_vmt->r[i].used) { slot = i; break; }
    if (slot < 0) r = -VMF_ENOSPC;
    else {
        struct vm_rec *rec = &g_vmt->r[slot];
        rec->ord = g_vmt->nextord++; rec->id = g_vmt->nextid++; rec->dev = 0; rec->kind = VM_BIND; rec->alias = 0; rec->view = 0;
        rec->keylen = (u16)slen(tc);
        memcpy(rec->key, tc, slen(tc) + 1); memcpy(rec->src, tc, slen(tc) + 1); memcpy(rec->disp, tc, slen(tc) + 1);
        __atomic_store_n(&rec->used, 1, __ATOMIC_RELEASE);
        __atomic_add_fetch(&g_vmt->live, 1, __ATOMIC_RELAXED);
    }
    vm_wunlock();
    return r;
}
#endif

static long vm_sys_mount(long *a, char **pbp) {
    const char *src = (const char *)a[0], *tgt = (const char *)a[1], *fst = (const char *)a[2], *data = (const char *)a[4];
    u64 fl = (u64)a[3];
#ifdef VM_PARTROOTS
    // Partition seat: no host overlay does Magisk's mounts instead of it here, so its own count too.
    if (!tgt || !g_vmt) return 0;
#else
    if (!tgt || !g_vmt || vm_is_magisk()) return 0;
#endif
    // remounts and propagation changes: nothing to change (one table, a writable tree)
    if (fl & (VMF_MS_REMOUNT | VMF_MS_SHARED | VMF_MS_PRIVATE | VMF_MS_SLAVE | VMF_MS_UNBINDABLE)) return 0;
    char t[1104], tc[1104];
    if (vm_abs(tgt, t, sizeof t) < 0 || vm_canon(t, tc, sizeof tc) < 0) return 0;
    if (!vm_allowed(tc)) return 0;                           // (see vm_allowed: what the firmware mounts itself)
#ifdef VM_PARTROOTS
    if (vm_part_root(tc)) {                                  // a partition root: bind or file-system mount seats it, tmpfs is real
        if (fl & VMF_MS_MOVE) return -VMF_EINVAL;
        if (fst && (seq(fst, "tmpfs") || seq(fst, "ramfs"))) return vm_do_tmpfs(t, tc, data, pbp);
        return vm_part_seat(tc);
    }
#endif
    if (fl & VMF_MS_MOVE) return vm_do_move(src, t, tc, pbp);
    if (fl & VMF_MS_BIND) return vm_do_bind(src, t, tc, (fl & VMF_MS_REC) != 0, pbp);
    if (fst && (seq(fst, "tmpfs") || seq(fst, "ramfs"))) return vm_do_tmpfs(t, tc, data, pbp);
    return -VMF_ENODEV;                                      // overlay, ext4, loop images ...: not here
}

static long vm_sys_umount(long *a) {
    const char *tgt = (const char *)a[0];
#ifdef VM_PARTROOTS
    if (!tgt || !g_vmt) return 0;
#else
    if (!tgt || !g_vmt || vm_is_magisk()) return 0;
#endif
    char t[1104], tc[1104], tid[1104];
    struct vm_wr w;
    if (vm_abs(tgt, t, sizeof t) < 0 || vm_canon(t, tc, sizeof tc) < 0) return 0;
    if (!vm_allowed(tc)) return 0;
    if (g_vmt->staging) {
        // inside the window the caller's own staged record on this target goes first (the newest one):
        // what it unmounts is the mount it just made, not an older shared record of the same name
        u32 bid = 0, bord = 0;
        vm_wlock();
        for (int i = 0; i < VM_MAXREC; i++) {
            struct vm_rec *r = &g_vmt->r[i];
            if (r->used && r->view == 1 && !r->alias && seq(r->key, tc) && (!bid || r->ord > bord)) { bid = r->id; bord = r->ord; }
        }
        vm_wunlock();
        if (bid) { vm_remove_id(bid); return 0; }
    }
    if (vm_walk(tc, tid, sizeof tid, &w) < 0) return 0;
    if (w.fin < 0) return -VMF_EINVAL;                       // not a mount point
    vm_remove_id(g_vmt->r[w.fin].id);
    return 0;
}

// ------------------------------------------------------------------------------------------------ the staging window
//
// Added for AEmulator Plus (2026-12-06). The daemon's magic mount was designed to stay out of this table
// (vm_is_magisk), but the partition seat compiled that exemption away, and once the table is big enough
// for them, its records land here whole — the worker mirror (a record per stock file, keyed by worker
// path) and, on top of it, the whole-directory move binds of /system/bin, /system/lib and /system/lib64
// onto the worker tree. Those three are the poison: every later lookup of those directories detours into
// the worker, whose symlink entries (app_process, linker64, libc.so) resolve on the host file system to
// the mode-000 dummy files or to paths that do not exist, and every exec after the stage dies on them.
// So the mounts of the "magisk --post-fs-data" stage are staged instead: while the window is open every
// new record is marked view 1 and lookups see it (the daemon must see its own half-built tree), and when
// the stage command exits, vm_stage_publish judges the staged records one by one — the final module
// mounts stay, the mirror and the move binds are dropped — in one lock hold, so a lookup sees the table
// before the publish or after it, never half of it. The window is a transaction, not an identity: it is
// opened by the stage command's own supervisor (see aemu_main in run64.c), and the daemon that does the
// work is that command's fork, so every mount of the stage is covered whoever makes it. Records the
// supervisor seeds itself (the partition seat) are shared whatever the window says.

// a path in the daemon's worker tree ("<magisktmp>/.magisk/worker[/...]"): the part past the worker root
// ("" for the root itself), or 0 when the path is not in the worker tree
static const char *vm_worker_tail(const char *p) {
    for (const char *q = p; *q; q++)
        if (*q == '/' && pre(q, "/.magisk/worker") && (q[15] == '/' || !q[15])) return q[15] ? q + 16 : q + 15;
    return 0;
}
static int vm_worker_keyed(const char *p) { return vm_worker_tail(p) != 0; }

static void vm_stage_begin(void) {
    if (!g_vmt) return;
    // a marker left over from an earlier stage must not publish this one early (see vm_init)
    if (g_rootlen <= 440) {
        char p[512];
        memcpy(p, g_root, g_rootlen); memcpy(p + g_rootlen, "/dev/.aemu-stage-done", 22);
        S3(NR_unlinkat, AT_FDCWD, p, 0);
    }
    vm_wlock();
    if (!g_vmt->staging) { g_vmt->staging = 1; g_vmt->stage_owner = (u32)S0(NR_getpid); }
    vm_wunlock();
}

// (the write lock is held) one staged record fewer; dropping never touches a file, only future lookups
static void vm_drop_locked(struct vm_rec *r) {
    r->used = 0;
    __atomic_sub_fetch(&g_vmt->live, 1, __ATOMIC_RELAXED);
}

// a source inside the daemon's own tmp root ("/debug_ramdisk" on this firmware: the parent of the
// ".magisk" the worker tail hangs off), but not inside the worker tree itself
static int vm_tmp_sourced(const char *src, const char *tmp, u64 tmplen) {
    if (!tmplen || vm_worker_keyed(src)) return 0;
    return seq(src, tmp) || (pre(src, tmp) && src[tmplen] == '/');
}

// Resolve a host path through the image's own symlinks, into out: the file an open of it would
// actually land on. The image holds links of its own (the host seeds /system/bin/magisk as a link
// to ../../debug_ramdisk/magisk), and the host kernel follows them without a word, so the spelled
// path is not always the file it names. Each pass splices the longest symlink prefix it finds —
// an absolute target replaces the prefix, a relative one hangs off the link's own directory —
// normalises and starts over; a path with no link in it is its own answer. -1 on overflow or a
// link loop: the caller then treats the paths as different, which the dev/ino check still covers.
static int vm_host_canon(const char *host, char *out, u64 cap) {
    char cur[1700], nxt[1700], tgt[1104];
    u64 l = slen(host);
    if (l + 1 > sizeof cur) return -1;
    memcpy(cur, host, l + 1);
    for (int hop = 0; hop < 24; hop++) {
        u64 cl = slen(cur);
        int spliced = 0;
        for (u64 cut = cl; cut > 1 && !spliced; cut--) {
            if (cut < cl && cur[cut] != '/') continue;          // prefixes end at a component edge
            char save = cur[cut]; cur[cut] = 0;
            long r = S4(NR_readlinkat, AT_FDCWD, cur, tgt, sizeof tgt - 1);
            cur[cut] = save;
            if (r <= 0 || r >= (long)(sizeof tgt - 1)) continue;   // not a link (or not there): a shorter cut may be
            tgt[r] = 0;
            const char *rest = cur + cut;                          // "" or "/..."
            u64 rl2 = slen(rest);
            if (tgt[0] == '/') {
                if ((u64)r + rl2 + 1 > sizeof nxt) return -1;
                memcpy(nxt, tgt, (u64)r); memcpy(nxt + r, rest, rl2 + 1);
            } else {
                u64 par = 1;                                       // the link's directory, trailing '/' kept
                for (u64 i = 0; i < cut; i++) if (cur[i] == '/') par = i + 1;
                if (par + (u64)r + rl2 + 1 > sizeof nxt) return -1;
                memcpy(nxt, cur, par); memcpy(nxt + par, tgt, (u64)r); memcpy(nxt + par + r, rest, rl2 + 1);
            }
            if (norm(nxt, cur, sizeof cur) < 0) return -1;
            spliced = 1;
        }
        if (!spliced) {
            u64 cl2 = slen(cur);
            if (cl2 + 1 > cap) return -1;
            memcpy(out, cur, cl2 + 1);
            return 0;
        }
    }
    return -1;                                                     // links all the way down
}

// (the write lock is held) put the daemon-tmp file src at the real path nk in the image, byte for
// byte, and answer 0. The record that asked for it is then dropped, so the image file itself answers
// lookups of nk: with the daemon's content, but under nk's own name. A record left pointing into the
// tmp would present the tmp path for the opened file instead, and a presented /debug_ramdisk path is
// outside every linker namespace — the zygote refused the daemon's own libzygisk.so for exactly that,
// which is why this class is copied rather than materialised.
static int vm_stage_copy(const char *src, const char *nk) {
    char rs[1104], rn[1104]; struct vm_wr w;
    if (vm_walk1(src, rs, sizeof rs, &w) < 0) return -1;
    u32 staging = g_vmt->staging;
    g_vmt->staging = 0;                                   // the target as it will be once this publish lands
    int rc = vm_walk1(nk, rn, sizeof rn, &w);
    g_vmt->staging = staging;
    if (rc < 0) return -1;
    char hs[1700], hn[1700];
    u64 rl = g_rootlen, a = slen(rs), b = slen(rn);
    if (rl + a + 1 > sizeof hs || rl + b + 1 > sizeof hn) return -1;
    memcpy(hs, g_root, rl); memcpy(hs + rl, rs, a + 1);
    memcpy(hn, g_root, rl); memcpy(hn + rl, rn, b + 1);
    long fs = S4(NR_openat, AT_FDCWD, hs, 0 /*O_RDONLY*/, 0);
    if (fs < 0) return -1;
    struct kstat st;
    if (S2(NR_fstat, fs, &st) < 0 || (st.st_mode & 0170000) != 0100000) { S1(NR_close, fs); return -1; }
    // The target may BE the source: the image's own link at nk can point straight at the tmp file
    // (/system/bin/magisk -> ../../debug_ramdisk/magisk), the host kernel follows it, and opening nk
    // for writing then truncates the daemon's own binary before a byte is read — post-fs-data still
    // ran, and every later stage died on "cannot load .../debug_ramdisk/magisk". So the target is
    // identified before anything is opened for writing: first by resolving both host paths through
    // the image's links, then, in case the paths still differ (a hard link, a host bind mount), by
    // the device/inode behind a read-only open. The same file needs no copy at all: the link
    // already answers lookups of nk with the daemon's content under nk's own name — the shape this
    // class had before the staging window existed.
    {
        char cs[1700], cn[1700];
        int same = 0;
        if (vm_host_canon(hs, cs, sizeof cs) == 0 && vm_host_canon(hn, cn, sizeof cn) == 0 && seq(cs, cn)) same = 1;
        if (!same) {
            long ft = S4(NR_openat, AT_FDCWD, hn, 0 /*O_RDONLY*/, 0);
            if (ft >= 0) {
                struct kstat tt;
                if (S2(NR_fstat, ft, &tt) == 0 && tt.st_dev == st.st_dev && tt.st_ino == st.st_ino) same = 1;
                S1(NR_close, ft);
            }
        }
        if (same) { S1(NR_close, fs); return 0; }
    }
    long fd = S4(NR_openat, AT_FDCWD, hn, 01101 /*O_WRONLY|O_CREAT|O_TRUNC*/, 0600);
    if (fd < 0) { S1(NR_close, fs); return -1; }
    char buf[8192]; int bad = 0; u64 tot = 0;
    for (;;) {
        long n = S3(NR_read, fs, buf, sizeof buf);
        if (n < 0) { bad = 1; break; }
        if (!n) break;
        long o = 0;
        while (o < n) { long m = S3(NR_write, fd, buf + o, (u64)(n - o)); if (m <= 0) { bad = 1; break; } o += m; }
        if (bad) break;
        tot += (u64)n;
    }
    S1(NR_close, fs); S1(NR_close, fd);
    if (!bad && tot != (u64)st.st_size) {
        // a copy that is not the source's size is not the source: say so in the log, do not pass it off
        char d1[24], d2[24];
        say("aemu64: stage copy of "); say(nk); say(" came out short: ");
        say(utoa(tot, d1 + sizeof d1)); say(" of "); say(utoa((u64)st.st_size, d2 + sizeof d2)); say(" bytes\n");
        bad = 1;
    }
    if (!bad) { u32 mode = (u32)(st.st_mode & 0777); S4(NR_fchmodat, AT_FDCWD, hn, mode ? mode : 0755, 0); }
    if (bad) { S3(NR_unlinkat, AT_FDCWD, hn, 0); return -1; }
    return 0;
}

static void vm_stage_publish(void) {
    if (!g_vmt) return;
    vm_wlock();
    if (!g_vmt->staging) { vm_wunlock(); return; }
    // the move binds first: (real directory, worker subtree) pairs, read off the staged records
    struct { char d[VM_PATH], w[VM_PATH]; } pairs[16];
    int np = 0;
    for (int i = 0; i < VM_MAXREC; i++) {
        struct vm_rec *r = &g_vmt->r[i];
        if (!r->used || r->view != 1 || r->alias) continue;
        if (vm_worker_keyed(r->key) || !vm_worker_keyed(r->src)) continue;
        int dup = 0;
        for (int j = 0; j < np; j++) if (seq(pairs[j].w, r->src)) { dup = 1; break; }
        if (dup || np >= 16) continue;
        memcpy(pairs[np].d, r->key, slen(r->key) + 1);
        memcpy(pairs[np].w, r->src, slen(r->src) + 1);
        np++;
    }
    // the daemon's tmp root, read off the worker paths themselves (the parent of ".magisk/worker")
    char tmp[VM_PATH]; u64 tmplen = 0;
    for (int i = 0; i < VM_MAXREC && !tmplen; i++) {
        struct vm_rec *r = &g_vmt->r[i];
        if (!r->used || r->view != 1) continue;
        const char *cand = vm_worker_keyed(r->key) ? r->key : (vm_worker_keyed(r->src) ? r->src : 0);
        if (!cand) continue;
        for (const char *q = cand; *q; q++)
            if (*q == '/' && pre(q, "/.magisk/worker") && (q[15] == '/' || !q[15])) {
                if (q > cand) { tmplen = (u64)(q - cand); memcpy(tmp, cand, tmplen); tmp[tmplen] = 0; }
                break;
            }
    }
    // materialise: a staged record below a moved worker subtree whose source is not the stock file it
    // shadows is a real change (a module file, an injected binary); as a shared record on the real path
    // it says exactly that, without the move that made the whole directory detour into the worker
    for (int j = 0; j < np; j++) {
        u64 wl = slen(pairs[j].w), dl = slen(pairs[j].d);
        for (int i = 0; i < VM_MAXREC; i++) {
            struct vm_rec *r = &g_vmt->r[i];
            if (!r->used || r->view != 1 || r->alias) continue;
            if (!pre(r->key, pairs[j].w) || r->key[wl] != '/') continue;
            const char *rel = r->key + wl;                       // "/rest/of/the/path"
            if (dl + slen(rel) >= VM_PATH) continue;
            char nk[VM_PATH];
            memcpy(nk, pairs[j].d, dl); memcpy(nk + dl, rel, slen(rel) + 1);
            if (seq(r->src, nk)) continue;                       // a pure mirror of the stock file: the tree answers it itself
            if (vm_tmp_sourced(r->src, tmp, tmplen)) { vm_stage_copy(r->src, nk); continue; }   // a daemon-tmp file (libzygisk, the daemon's own bins): copied onto the target, no record
            vm_slot_locked(r->kind, nk, r->src, nk, g_vmt->nextid++, 0, r->dev, 0);
        }
    }
    // the rest of the staged records, one by one
    for (int i = 0; i < VM_MAXREC; i++) {
        struct vm_rec *r = &g_vmt->r[i];
        if (!r->used || r->view != 1) continue;
        if (vm_worker_keyed(r->key)) { vm_drop_locked(r); continue; }   // the mirror: materialisation input only, never published
        if (vm_worker_keyed(r->src)) { vm_drop_locked(r); continue; }   // a move bind (or one like it): the poison itself
        if (seq(r->src, r->key)) { vm_drop_locked(r); continue; }       // an identity copy: the tree answers it itself
        if (vm_tmp_sourced(r->src, tmp, tmplen)) { vm_stage_copy(r->src, r->key); vm_drop_locked(r); continue; }   // bound straight out of the daemon's tmp: copied onto the target, never a record into the tmp
        r->view = 0;                                                    // already in its final shape: shared as it stands
    }
    g_vmt->staging = 0;
    g_vmt->stage_owner = 0;
    vm_wunlock();
}

// ------------------------------------------------------------------------------------------------ device nodes

#define VM_DEV "\1aemu-dev:"
#define VM_DEVLEN 10

static int vm_dev_parse(const char *s, u32 *t, u32 *maj, u32 *min, u32 *mode) {
    if (!pre(s, VM_DEV)) return 0;
    s += VM_DEVLEN;
    if (*s != 'c' && *s != 'b') return 0;
    *t = (u32)*s++;
    if (*s++ != ':') return 0;
    u32 v = 0; while (*s >= '0' && *s <= '9') v = v * 10 + (u32)(*s++ - '0'); *maj = v;
    if (*s++ != ':') return 0;
    v = 0; while (*s >= '0' && *s <= '9') v = v * 10 + (u32)(*s++ - '0'); *min = v;
    if (*s++ != ':') return 0;
    v = 0; while (*s >= '0' && *s <= '7') v = v * 8 + (u32)(*s++ - '0'); *mode = v;
    return 1;
}

static int vm_probe(long dirfd, const char *host, u32 *t, u32 *maj, u32 *min, u32 *mode) {
    char b[64];
    long n = S4(NR_readlinkat, dirfd, host, b, sizeof b - 1);
    if (n < VM_DEVLEN + 6) return 0;
    b[n] = 0;
    return vm_dev_parse(b, t, maj, min, mode);
}

static void vm_dev_target(char *out, u32 t, u32 maj, u32 min, u32 mode) {
    char n[24], *d, oc[8];
    memcpy(out, VM_DEV, VM_DEVLEN); u64 o = VM_DEVLEN;
    out[o++] = (char)t; out[o++] = ':';
    d = utoa(maj, n + sizeof n); memcpy(out + o, d, slen(d)); o += slen(d); out[o++] = ':';
    d = utoa(min, n + sizeof n); memcpy(out + o, d, slen(d)); o += slen(d); out[o++] = ':';
    { int k = 0; u32 m = mode & 07777; do oc[k++] = (char)('0' + (m & 7)); while (m >>= 3); while (k) out[o++] = oc[--k]; }
    out[o] = 0;
}

static void vm_fix_kstat(struct kstat *st, u32 t, u32 maj, u32 min, u32 mode) {
    st->st_mode = (t == 'b' ? 0060000u : 0020000u) | (mode & 07777);
    st->st_rdev = vm_makedev(maj, min);
    st->st_size = 0; st->st_blocks = 0; st->st_nlink = 1;
}

// mknodat: a device node becomes a marker link; files, pipes and sockets are the phone's kernel's to make.
static long vm_sys_mknod(long *a, void *uc, char **pbp) {
    u32 mode = (u32)a[2], fmt = mode & 0170000;
    if (fmt != 0020000 && fmt != 0060000) return trap2_base(NR_mknodat, a, uc, pbp);
    char *b1 = PB(0);
    int err = 0;
    const char *h = xl(P(1), b1, &err);
    if (!h) return P(1) ? err : -VMF_EFAULT;
    u64 d = (u64)a[3];
    u32 maj = (u32)(((d >> 8) & 0xfffu) | ((d >> 32) & ~0xfffULL)), min = (u32)((d & 0xffu) | ((d >> 12) & ~0xffULL));
    u32 um = (u32)S1(166 /* umask */, 0); S1(166, um);
    char tg[80];
    vm_dev_target(tg, fmt == 0060000 ? 'b' : 'c', maj, min, mode & ~um & 07777);
    return S3(NR_symlinkat, tg, a[0], h);
}

// stat of a marker: 1 when the path is one (st filled; lstat'ed first unless already is)
static int vm_stat_marker(long dirfd, const char *h, struct kstat *st, int have) {
    u32 t, maj, min, mode;
    if (!vm_probe(dirfd, h, &t, &maj, &min, &mode)) return 0;
    if (!have && S4(NR_newfstatat, dirfd, h, st, 0x100) < 0) return 0;
    fake_owner(st);
    vm_fix_kstat(st, t, maj, min, mode);
    return 1;
}

static const char *vm_devpath(u32 maj, u32 min) {
    if (maj == 1) switch (min) { case 3: return "/dev/null"; case 5: return "/dev/zero"; case 7: return "/dev/full"; case 8: return "/dev/random"; case 9: return "/dev/urandom"; }
    if (maj == 5 && min == 0) return "/dev/tty";
    if (maj == 5 && min == 2) return "/dev/ptmx";
    return 0;
}

static long vm_sys_getdents(long *a) {
    long n = S3(61 /* getdents64 */, a[0], a[1], a[2]);
    if (n <= 0) return n;
    char *b = (char *)a[1];
    for (long o = 0; o + 19 <= n;) {
        u16 rl = *(u16 *)(b + o + 16);
        u8 *ty = (u8 *)(b + o + 18);
        if (!rl) break;
        if (*ty == 10 /* DT_LNK */) {
            char lk[64]; u32 t, maj, min, mode;
            long k = S4(NR_readlinkat, a[0], b + o + 19, lk, sizeof lk - 1);
            if (k >= VM_DEVLEN + 6) { lk[k] = 0; if (vm_dev_parse(lk, &t, &maj, &min, &mode)) *ty = t == 'b' ? 6 : 2; }
        }
        o += rl;
    }
    return n;
}

// ------------------------------------------------------------------------------------------------ /proc/mounts

static int vm_is_mounts_path(const char *p, int *info) {
    if (!pre(p, "/proc/")) return 0;
    const char *q = p + 6;
    if (seq(q, "mounts")) { *info = 0; return 1; }
    if (pre(q, "self/")) q += 5;
    else if (pre(q, "thread-self/")) q += 12;
    else if (*q >= '1' && *q <= '9') { while (*q >= '0' && *q <= '9') q++; if (*q != '/') return 0; q++; }
    else return 0;
    if (seq(q, "mounts")) { *info = 0; return 1; }
    if (seq(q, "mountinfo")) { *info = 1; return 1; }
    return 0;
}

static u64 vm_put(char *b, u64 o, u64 cap, const char *s) { u64 l = slen(s); if (o + l >= cap) return o; memcpy(b + o, s, l); return o + l; }
static u64 vm_putn(char *b, u64 o, u64 cap, u64 v) { char t[24]; return vm_put(b, o, cap, utoa(v, t + sizeof t)); }

static long vm_mounts_open(int info) {
    const u64 cap = 65536;
    long m = S6(NR_mmap, 0, cap, 3, 0x22 /* MAP_PRIVATE|MAP_ANONYMOUS */, -1, 0);
    if ((u64)m > (u64)-4096) return -1;
    char *b = (char *)m, *base = b + 32768;
    u64 o = 0, bl = 0;
    // the image's own table if it has one, else the plain minimum
    if (g_rootlen + 16 < 560) {
        char p[560];
        memcpy(p, g_root, g_rootlen); memcpy(p + g_rootlen, "/proc/mounts", 13);
        long fd = S4(NR_openat, AT_FDCWD, p, 02000000, 0);
        if (fd >= 0) { long n = S3(NR_read, fd, base, 16000); S1(NR_close, fd); if (n > 0) bl = (u64)n; }
    }
    if (!bl) bl = vm_put(base, 0, 16000,
        "rootfs / rootfs ro,relatime 0 0\ntmpfs /dev tmpfs rw,nosuid,relatime,mode=755 0 0\nproc /proc proc rw,relatime 0 0\n"
        "sysfs /sys sysfs rw,relatime 0 0\n/dev/block/dm-0 /system ext4 ro,seclabel,relatime 0 0\n/dev/block/dm-1 /data ext4 rw,seclabel,nosuid,nodev,noatime 0 0\n");
    base[bl] = 0;
    if (!info) {
        o = vm_put(b, o, 32000, base);
    } else {                                                 // "dev point type opts 0 0"  ->  "id parent maj:min / point opts - type dev opts"
        u64 id = 20;
        for (char *l = base; *l;) {
            char *e = l; while (*e && *e != '\n') e++;
            char c = *e; *e = 0;
            char *f[5] = { 0, 0, 0, 0, 0 }; int nf = 0;
            for (char *q = l; *q && nf < 4;) { f[nf++] = q; while (*q && *q != ' ') q++; if (*q) *q++ = 0; }
            if (nf == 4) {
                o = vm_putn(b, o, 32000, id++); o = vm_put(b, o, 32000, " 1 0:"); o = vm_putn(b, o, 32000, id); o = vm_put(b, o, 32000, " / ");
                o = vm_put(b, o, 32000, f[1]); o = vm_put(b, o, 32000, " "); o = vm_put(b, o, 32000, f[3]); o = vm_put(b, o, 32000, " - ");
                o = vm_put(b, o, 32000, f[2]); o = vm_put(b, o, 32000, " "); o = vm_put(b, o, 32000, f[0]); o = vm_put(b, o, 32000, " rw\n");
            }
            *e = c; l = c ? e + 1 : e;
        }
    }
    if (g_vmt) {
        for (int i = 0; i < VM_MAXREC; i++) {
            struct vm_rec *r = &g_vmt->r[i];
            if (!r->used || r->alias || (r->view && !g_vmt->staging)) continue;
            char key[VM_PATH], src[VM_PATH], disp[VM_PATH];
            memcpy(key, r->key, VM_PATH); memcpy(src, r->src, VM_PATH); memcpy(disp, r->disp, VM_PATH);
            key[VM_PATH - 1] = src[VM_PATH - 1] = disp[VM_PATH - 1] = 0;
            int tmp = r->kind == VM_TMPFS;
            if (!info) {
                o = vm_put(b, o, 64000, tmp ? "tmpfs " : "/dev/block/dm-0 "); o = vm_put(b, o, 64000, disp);
                o = vm_put(b, o, 64000, tmp ? " tmpfs rw,seclabel,relatime,mode=755 0 0\n" : " ext4 rw,seclabel,relatime 0 0\n");
            } else {
                o = vm_putn(b, o, 64000, 1000 + r->id); o = vm_put(b, o, 64000, " 1 0:"); o = vm_putn(b, o, 64000, tmp ? r->dev : 1);
                o = vm_put(b, o, 64000, tmp ? " / " : " "); if (!tmp) { o = vm_put(b, o, 64000, src); o = vm_put(b, o, 64000, " "); }
                o = vm_put(b, o, 64000, disp);
                o = vm_put(b, o, 64000, tmp ? " rw,seclabel,relatime - tmpfs tmpfs rw,seclabel,mode=755\n" : " rw,relatime - ext4 /dev/block/dm-0 rw\n");
            }
        }
    }
    long fd = fake_memfile(info ? "aemu-mountinfo" : "aemu-mounts", b, o);
    S2(NR_munmap, m, cap);
    return fd;
}

// ------------------------------------------------------------------------------------------------ the front

// A path as the host sees it, for the call's first or second path argument; 0 with the error code in *err
static const char *vm_host(long *a, int i, int slot, char **pbp, int *err) {
    char *b = (*pbp ? *pbp : (*pbp = pb_get())) + slot * PATH_MAX;
    if (!a[i]) return 0;
    return xl((const char *)a[i], b, err);
}

static long vm_trap2(long nr, long *a, void *uc, char **pbp) {
    switch (nr) {
    case NR_mount: return vm_sys_mount(a, pbp);
    case NR_umount2: return vm_sys_umount(a);
    case NR_mknodat: return vm_sys_mknod(a, uc, pbp);
    case 61 /* getdents64 */: return vm_sys_getdents(a);
    case NR_symlinkat:
        // the target of a link is stored as the guest wrote it (re-rooted), not as it reads through a mount at this moment
        if (g_vmt && __atomic_load_n(&g_vmt->live, __ATOMIC_RELAXED) && P(0) && P(0)[0] == '/') {
            int err = 0;
            char *b = (*pbp ? *pbp : (*pbp = pb_get())) + 2 * PATH_MAX;
            const char *h = xl_x(P(0), b, &err, 0);
            if (h && pre(h, g_root)) a[0] = (long)h;           // (a host path is left alone by xl: nothing is translated twice)
        }
        return trap2_base(nr, a, uc, pbp);
    case NR_openat: {
        int info = 0;
        if (P(1) && g_vmt && __atomic_load_n(&g_vmt->live, __ATOMIC_RELAXED) && vm_is_mounts_path(P(1), &info)) {
            long r = vm_mounts_open(info);
            if (r >= 0) return r;
        }
        long r = trap2_base(nr, a, uc, pbp);
        if (r == -VMF_ENOENT && P(1) && P(1)[0]) {           // a device node here? (it is a link to nowhere for the kernel)
            int err = 0; u32 t, maj, min, mode;
            const char *h = vm_host(a, 1, 0, pbp, &err);
            if (h && vm_probe(a[0], h, &t, &maj, &min, &mode)) {
                const char *dp = vm_devpath(maj, min);
                if (!dp || t != 'c') return -VMF_ENXIO;
                return S4(NR_openat, AT_FDCWD, dp, a[2], a[3]);
            }
        }
        return r;
    }
    case NR_newfstatat: {
        long r = trap2_base(nr, a, uc, pbp);
        if (!P(1) || !P(1)[0] || (a[3] & 0x1000)) return r;
        struct kstat *st = (struct kstat *)a[2];
        int err = 0, nofollow = (a[3] & 0x100) != 0;
        if (r == 0 && nofollow && (st->st_mode & 0170000) == 0120000) {
            const char *h = vm_host(a, 1, 0, pbp, &err);
            if (h && vm_stat_marker(a[0], h, st, 1)) return 0;
        } else if (r == -VMF_ENOENT && !nofollow) {
            const char *h = vm_host(a, 1, 0, pbp, &err);
            if (h && vm_stat_marker(a[0], h, st, 0)) return 0;
        } else if (r == 0 && g_vmt && __atomic_load_n(&g_vmt->live, __ATOMIC_RELAXED) && P(1)[0] == '/') {
            // what is on a tmpfs is on its device (mountpoint(1) compares the device of a directory and of its parent)
            char t[1104], o[1104]; struct vm_wr w;
            if (slen(P(1)) < 1000 && norm(P(1), t, sizeof t) == 0 && vm_walk(t, o, sizeof o, &w) == 0 && w.crossed && w.kind == VM_TMPFS)
                st->st_dev = vm_makedev(0, w.dev);
        }
        return r;
    }
    case NR_statx: {
        long r = trap2_base(nr, a, uc, pbp);
        if (!P(1) || !P(1)[0] || !a[4] || (a[2] & 0x1000)) return r;
        u8 *sx = (u8 *)a[4];
        int err = 0, nofollow = (a[2] & 0x100) != 0, fix = 0;
        const char *h = 0;
        if (r == 0 && nofollow && (*(u16 *)(sx + 28) & 0170000) == 0120000) { h = vm_host(a, 1, 0, pbp, &err); fix = h != 0; }
        else if (r == -VMF_ENOENT && !nofollow) {
            h = vm_host(a, 1, 0, pbp, &err);
            if (h) { r = S5(NR_statx, a[0], h, a[2] | 0x100, a[3], a[4]); fix = r == 0; }
        }
        if (fix) {
            u32 t, maj, min, mode;
            if (vm_probe(a[0], h, &t, &maj, &min, &mode)) {
                *(u16 *)(sx + 28) = (u16)((t == 'b' ? 0060000u : 0020000u) | (mode & 07777));
                *(u64 *)(sx + 40) = 0; *(u64 *)(sx + 48) = 0; *(u32 *)(sx + 16) = 1;
                *(u32 *)(sx + 128) = maj; *(u32 *)(sx + 132) = min;
                *(u32 *)(sx + 20) = 0; *(u32 *)(sx + 24) = 0;
                return 0;
            }
            if (r == 0 && !nofollow) return -VMF_ENOENT;
        }
        return r;
    }
    case NR_readlinkat: {
        long r = trap2_base(nr, a, uc, pbp);
        if (r >= VM_DEVLEN + 6 && a[2] && pre((const char *)a[2], VM_DEV)) return -VMF_EINVAL;    // a device is not a link
        return r;
    }
    case NR_faccessat: {
        long r = trap2_base(nr, a, uc, pbp);
        if (r == -VMF_ENOENT && P(1) && P(1)[0]) {
            int err = 0; u32 t, maj, min, mode;
            const char *h = vm_host(a, 1, 0, pbp, &err);
            if (h && vm_probe(a[0], h, &t, &maj, &min, &mode)) return 0;
        }
        return r;
    }
    case NR_fchmodat: case 452 /* fchmodat2 */: {
        long r = trap2_base(nr, a, uc, pbp);
        if (r == -VMF_ENOENT && P(1) && P(1)[0]) {
            int err = 0; u32 t, maj, min, mode;
            const char *h = vm_host(a, 1, 0, pbp, &err);
            if (h && vm_probe(a[0], h, &t, &maj, &min, &mode)) {
                char tg[80];
                vm_dev_target(tg, t, maj, min, (u32)a[2] & 07777);
                if (S3(NR_unlinkat, a[0], h, 0) < 0) return -VMF_EPERM;
                return S3(NR_symlinkat, tg, a[0], h);
            }
        }
        return r;
    }
    }
    return trap2_base(nr, a, uc, pbp);
}

static long trap2(long nr, long *a, void *uc, char **pbp) {
    if (nr == NR_exit_group) {
        // the staging window ends with its command: publish before the process goes (NR_reboot runs the
        // same call from its own case in trap2_base). A stage command killed by a signal never comes
        // here; the marker in vm_init is the backup for that case.
        if (g_vmt && __atomic_load_n(&g_vmt->staging, __ATOMIC_RELAXED) &&
            __atomic_load_n(&g_vmt->stage_owner, __ATOMIC_RELAXED) == (u32)S0(NR_getpid))
            vm_stage_publish();
        S1(NR_exit_group, a[0]);
        return 0;
    }
    if (!g_vm) return trap2_base(nr, a, uc, pbp);
    return vm_trap2(nr, a, uc, pbp);
}

// ---- /proc/<pid>/exe of another guest process (AEmulator Plus, 2026-11-21) ----------------------------------------------
// run64.c answers stat/open/readlink of "/proc/self/exe" with the GUEST program (g_exe), but the same call on "/proc/<pid>/exe"
// reached the phone's kernel and said "the shim itself". Magisk's daemon refuses every non-root client whose
// stat("/proc/<pid>/exe") is not the same file as its own stat("/proc/self/exe") (daemon.rs is_client, feature check-client):
// with the daemon's exe the guest's magisk and the client's exe the shim they never matched, and every su request of an app
// ended in "Accessed denied" before any policy was looked at. Each process leaves its guest program in
// <root>/dev/.aemu-exe/<pid> (only with the feature on, see vm_exe_put); /proc/<pid>/exe is then answered from there.
static int vm_exe_path(char *p, long pid) {
    if (g_rootlen > 400) return 0;
    char d[24]; char *n = utoa((u64)pid, d + sizeof d);
    memcpy(p, g_root, g_rootlen); memcpy(p + g_rootlen, "/dev/.aemu-exe/", 15); memcpy(p + g_rootlen + 15, n, slen(n) + 1);
    return 1;
}

// the guest program of this process, published for /proc/<pid>/exe; call once g_exe is known
static void vm_exe_put(void) {
    char p[512];
    if (!g_vm || !g_exe[0] || !vm_exe_path(p, 0)) return;
    p[g_rootlen + 14] = 0; S3(NR_mkdirat, AT_FDCWD, p, 0700);
    vm_exe_path(p, S0(NR_getpid));
    long fd = S4(NR_openat, AT_FDCWD, p, 01101 /*O_WRONLY|O_CREAT|O_TRUNC*/ | 02000000, 0600);
    if (fd < 0) return;
    S3(NR_write, fd, g_exe, slen(g_exe)); S1(NR_close, fd);
}

// [path] is "/proc/<pid>/exe" (a number, not "self") and that process published its program: the guest path in [out] (PATH_MAX), 1.
static int vm_proc_exe(const char *path, char *out) {
    if (!g_vm || !pre(path, "/proc/") || path[6] < '0' || path[6] > '9') return 0;
    const char *q = path + 6;
    while (*q >= '0' && *q <= '9') q++;
    if (!seq(q, "/exe")) return 0;
    char p[512];
    if (!vm_exe_path(p, (long)atou(path + 6))) return 0;
    long fd = S4(NR_openat, AT_FDCWD, p, 02000000, 0);
    if (fd < 0) return 0;
    long n = S3(NR_read, fd, out, PATH_MAX - 1); S1(NR_close, fd);
    if (n <= 0) return 0;
    out[n] = 0;
    return 1;
}

// ---- SO_PEERSEC (Zygisk, AEmulator Plus) --------------------------------------------------------------------------------
// Magisk's daemon answers a ZYGISK request only from a peer whose SO_PEERSEC context is "u:r:zygote:s0" (daemon.rs is_zygote;
// a non-root peer that is not zygote must also be a su client). The phone's kernel answers with the host app's own context (or
// ENOPROTOOPT), so the zygote's request was ACCESS_DENIED and no process was ever injected. The peer's guest uid is what
// <root>/dev/.aemu-ids/<pid> says (none: root, as for SO_PEERCRED): root (zygote and its children until they setuid) is the
// zygote, 1000 system_server, 2000 shell, the rest an app. Root may do anything the daemon offers anyway.
static long vm_peersec(long fd, char *buf, u32 *len) {
    u32 uc[3] = { 0, 0, 0 }; u32 ul = 12; u64 uid = 0;
    if (S5(NR_getsockopt, fd, 1, 17 /* SO_PEERCRED */, uc, &ul) == 0 && g_rootlen <= 400) {
        char p[512], t[48];
        char d[24]; char *n = utoa((u64)uc[0], d + sizeof d);
        memcpy(p, g_root, g_rootlen); memcpy(p + g_rootlen, "/dev/.aemu-ids/", 15); memcpy(p + g_rootlen + 15, n, slen(n) + 1);
        long f = S4(NR_openat, AT_FDCWD, p, 02000000, 0);
        if (f >= 0) { long r = S3(NR_read, f, t, sizeof t - 1); S1(NR_close, f); if (r > 0) { t[r] = 0; uid = atou(t); } }
    }
    const char *c = uid == 0 ? "u:r:zygote:s0" : uid == 1000 ? "u:r:system_server:s0" : uid == 2000 ? "u:r:shell:s0" : "u:r:untrusted_app:s0";
    if (!buf || !len) return -14;
    u32 n = (u32)slen(c) + 1;
    if (*len < n) { *len = n; return -34; }        // ERANGE, as the kernel
    memcpy(buf, c, n); *len = n;
    return 0;
}

#ifdef VM_PARTROOTS
// Partition seat: the host lists the partitions in <root>/dev/.aemu-partitions (one guest
// path per line); each starts out mounted, as its identity record, so /proc/mounts lists
// it, umount can take it down and a later mount seats it again.
static void vm_part_seed(void) {
    char p[512];
    if (g_rootlen > 440) return;
    memcpy(p, g_root, g_rootlen); memcpy(p + g_rootlen, "/dev/.aemu-partitions", 22);
    long fd = S4(NR_openat, AT_FDCWD, p, 02000000, 0);
    if (fd < 0) return;
    char buf[1024];
    long n = S3(NR_read, fd, buf, sizeof buf - 1);
    S1(NR_close, fd);
    if (n <= 0) return;
    buf[n] = 0;
    char *l = buf;
    while (*l) {
        char *e = l; while (*e && *e != '\n') e++;
        char c = *e; *e = 0;
        if (l[0] == '/' && vm_part_root(l)) vm_part_seat(l);
        if (!c) break;
        l = e + 1;
    }
}
#endif

static void vm_init(void) {
    char p[512];
    if (g_rootlen > 440) return;
    memcpy(p, g_root, g_rootlen); memcpy(p + g_rootlen, "/dev/.aemu-vmount", 18);
    if (S4(NR_faccessat, AT_FDCWD, p, 0, 0) != 0) return;
    g_vm = 1;
    memcpy(p + g_rootlen, "/dev/.aemu-mounts", 18);
    long fd = S4(NR_openat, AT_FDCWD, p, 02 | 0100 | 02000000 /* O_RDWR|O_CREAT|O_CLOEXEC */, 0600);
    if (fd < 0) return;
    struct kstat st;
    if (S2(NR_fstat, fd, &st) == 0 && (u64)st.st_size < VM_FILE) S2(NR_ftruncate, fd, VM_FILE);
    long m = S6(NR_mmap, 0, VM_FILE, 3 /* PROT_READ|PROT_WRITE */, 1 /* MAP_SHARED */, fd, 0);
    S1(NR_close, fd);
    if ((u64)m < (u64)-4096) g_vmt = (struct vm_tab *)m;
    if (g_vmt && __atomic_load_n(&g_vmt->staging, __ATOMIC_RELAXED)) {
        // the backup publish trigger: the host plants <root>/dev/.aemu-stage-done once the stage is over
        // (see GuestVm.magiskPostFsData); if the stage command died without its exit hook running, the
        // first process to initialise with the marker present publishes in its place
        memcpy(p, g_root, g_rootlen); memcpy(p + g_rootlen, "/dev/.aemu-stage-done", 22);
        if (S4(NR_faccessat, AT_FDCWD, p, 0, 0) == 0) { vm_stage_publish(); S3(NR_unlinkat, AT_FDCWD, p, 0); }
    }
#ifdef VM_PARTROOTS
    if (g_vmt) vm_part_seed();
#endif
}

#endif
