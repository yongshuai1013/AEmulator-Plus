#!/usr/bin/env python3
"""Added for AEmulator Plus (2026-12-05): SO_PEERCRED and per-process ids for the 23-28 engines (Android 6-8.1).

Magisk's daemon decides "is this client root" from SO_PEERCRED. On engines 23-28 the runner passed the phone's real uid through
(the app's uid, e.g. 10898), so `magisk --post-fs-data/--service/--boot-complete` all answered "Root is required for this
operation", the daemon never finished its stages and every su request was "rejected (<app uid>)". Engines 29+ (and 21/22 in a
simpler form) already translate it: each process leaves the ids the guest gave it in <root>/dev/.aemu-ids/<pid>, and getsockopt
(SO_PEERCRED) shows the peer's. This is the same code, taken from native/guest64/31/run64.c."""
import glob, re, sys

HELP = '''// Added for AEmulator Plus (2026-12-05): ids of others, as in kernel 31. Each process leaves the ids the guest gave it in
// <root>/dev/.aemu-ids/<pid>; getsockopt(SO_PEERCRED) shows the peer's (Magisk's daemon decides "is root" from it).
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

'''

PEER = '''        // SO_PEERCRED: every guest process is the host app's uid. The peer left the ids the guest gave it in
        // <root>/dev/.aemu-ids/<pid> (Added for AEmulator Plus, 2026-12-05: Magisk's daemon needs them, see ids_put).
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
    case NR_sendto: {'''

def patch(path):
    s = open(path).read()
    if "static void ids_put" in s:
        return "already"
    # 1. helpers, before is_spawner (after g_uid/g_root/utoa/S* exist)
    anchor = "static int is_spawner(void)"
    if anchor not in s: return "no is_spawner anchor"
    s = s.replace(anchor, HELP + anchor, 1)
    # 2. getsockopt: the "return r;\n    }\n    case NR_sendto: {" that follows the SO_MARK read
    i = s.index("case NR_getsockopt: {")
    j = s.index("        return r;\n    }\n    case NR_sendto: {", i)
    s = s[:j] + PEER + s[j + len("        return r;\n    }\n    case NR_sendto: {"):]
    # 3. setters publish the ids
    reps = [
        ("case NR_setuid: g_uid = (int)a[0]; return 0;", "case NR_setuid: g_uid = (int)a[0]; ids_put(); return 0;"),
        ("case NR_setgid: g_gid = (int)a[0]; return 0;", "case NR_setgid: g_gid = (int)a[0]; ids_put(); return 0;"),
        ("else if ((int)a[0] != -1) g_uid = (int)a[0]; return 0;", "else if ((int)a[0] != -1) g_uid = (int)a[0]; ids_put(); return 0;"),
        ("else if ((int)a[0] != -1) g_gid = (int)a[0]; return 0;", "else if ((int)a[0] != -1) g_gid = (int)a[0]; ids_put(); return 0;"),
    ]
    for old, new in reps:
        if old not in s: return "missing setter: " + old[:40]
        s = s.replace(old, new, 1)
    # 4. at start
    old = 'if (*r) g_gid = (int)atou(r + 1); }\n'
    k = s.index('env_get(envp, "AEMU64_ID")')
    e = s.index(old, k) + len(old)
    s = s[:e] + "    if (g_root[0]) ids_put();\n" + s[e:]
    open(path, "w").write(s)
    return "patched"

for p in sorted(glob.glob("native/guest64/2[3-8]/run64.c")):
    print(p, patch(p))
