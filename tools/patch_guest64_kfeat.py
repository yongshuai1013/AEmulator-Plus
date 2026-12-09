#!/usr/bin/env python3
"""Native (n64) engines, Android 12+ (api 31, 33-37): the kernel capability layer, native/guest64/kfeat.h.

Wires it into run64.c: the capabilities are probed once per kernel build (fork + try, never by version), and on a phone
without F_SEAL_FUTURE_WRITE the read-only mask of an ashmem region is kept by the runner (marker file per region, new
writable shared mappings refused, the filter traps those mappings only then). Where the kernel has the seal the code runs
exactly as before. Api 37 also takes its uname() release floor from kfeat.h. Run from the checkout root; idempotent.
"""
import glob, re, sys

APIS = ["31", "33", "34", "35", "36", "37"]
# the release of the Android common kernel of each Android release: what a phone with an older kernel is shown
FLOORS = {"31": "4.19.100-master", "33": "4.19.100-master", "34": "5.4.100-master", "35": "5.4.100-master",
          "36": "5.10.100-master", "37": "6.1.100-master"}


def sub(s, pat, rep, path, what, count=1, flags=0):
    s2, n = re.subn(pat, rep, s, count=count, flags=flags)
    if n != count:
        sys.exit(f"{path}: anchor not found: {what} ({n} of {count})")
    return s2


def release_step(s, api, path):
    """The guest-visible release: a floor per Android release, the settings spoofer (QEMU_UNAME) always wins."""
    if "KF_FLOOR" in s:
        return s
    s = sub(s, r'(// Added for AEmulator Plus \(2026-12-07\): what the phone kernel can really do[^\n]*\n)(#include "\.\./kfeat\.h"\n)',
            r'\1#define KF_FLOOR "%s"       // the release a phone with an older kernel is shown (kfeat.h)\n\2' % FLOORS[api], path, "kfeat include")
    s = sub(s, r'(    kf_init\(env_get\(envp, "AEMU64_KF_MISSING"\)\);[^\n]*\n)',
            r'    kf_set_custom(env_get(envp, "QEMU_UNAME"));        // the release of the settings spoofer always wins\n\1', path, "kf_init call")
    if api != "37":
        s = sub(s, r"(    f\[n\+\+\] = JEQ\(NR_memfd_create, L_TRAP, 0\);\n)",
                r"\1    f[n++] = JEQ(160 /* uname */, L_TRAP, 0);                   // (2026-12-07, the release the guest sees: kfeat.h)\n", path, "filter")
        s = sub(s, r"(    case NR_rt_sigaction: \{\n)",
                "    // Added for AEmulator Plus (2026-12-07): the release the guest sees (kfeat.h): the settings spoofer's, else the floor of this\n"
                "    // Android release when the phone's kernel is older, else the phone's own\n"
                "    case 160 /* uname */: {\n"
                "        long r = sc(nr, a[0], 0, 0, 0, 0, 0);\n"
                "        if (r == 0 && a[0] && !g_is32) kf_release_floor((char *)a[0] + 130);\n"
                "        return r;\n"
                "    }\n"
                r"\1", path, "uname case")
    else:
        # netd's self test must go by the release the guest is shown, not the phone's
        s = sub(s, r"(if \(!g_kver && S1\(NR_uname_, un\) == 0\) \{ )(g_kver = kver_parse\(un \+ 130\);)",
                r"\1if (!g_is32) kf_release_floor(un + 130); \2", path, "guest_kver")
    return s


changed = 0
for api in APIS:
    path = f"native/guest64/{api}/run64.c"
    s = open(path).read()
    o = s
    if '#include "../kfeat.h"' in s:
        s = release_step(s, api, path)
        if s != o:
            open(path, "w").write(s); changed += 1
            print("patched", path)
        continue
    s = sub(s, r"(#define F_SEAL_FUTURE_WRITE 0x0010\n)",
            r'\1// Added for AEmulator Plus (2026-12-07): what the phone kernel can really do, found by trying (kfeat.h)\n#include "../kfeat.h"\n',
            path, "F_SEAL_FUTURE_WRITE define")
    # the region: a memfd with a name of its own where the read-only mask is ours to keep
    if int(api) >= 35:
        s = sub(s, r'long fd = S2\(NR_memfd_create, "aemu-ashmem", \(\(flags & 02000000\) \? 1 : 0\) \| 2 /\*MFD_ALLOW_SEALING\*/\);',
                "long fd = kf_ashmem_create(flags);", path, "ashmem_open memfd_create")
    else:
        s = sub(s, r'return S2\(NR_memfd_create, "aemu-ashmem", \(\(a\[2\] & 02000000\) \? 1 : 0\) \| 2 /\*MFD_ALLOW_SEALING\*/\);',
                "return kf_ashmem_create(a[2]);", path, "openat /dev/ashmem memfd_create")
    s = sub(s, r"(long r = S3\(NR_fcntl, fd, F_ADD_SEALS, F_SEAL_FUTURE_WRITE\);)",
            r"if (kf_missing(KF_SEAL_FUTURE)) return kf_ashmem_set_ro(fd);      // no seal on this kernel: the mask is kept here (kfeat.h)\n              \1",
            path, "SET_PROT_MASK seal")
    s = sub(s, r"(case 6: \{ )(long s = S2\(NR_fcntl, fd, F_GET_SEALS\);)",
            r"\1if (kf_missing(KF_SEAL_FUTURE)) return kf_ashmem_ro(fd) ? 5 : 7;\n              \2", path, "GET_PROT_MASK")
    s = sub(s, r"(    case NR_mmap:\n)",
            r"\1        { long kr = kf_mmap_check((u64)a[2], (u64)a[3], a[4]); if (kr) return kr; }   // a region that went read-only (kfeat.h)\n",
            path, "case NR_mmap")
    # the filter: writable shared file mappings reach the handler only when kfeat.h needs to see them
    s = sub(s, r"(#define JEQ\(k, t, f\)[^\n]*\n)", r"\1#define JSET(k, t, f) (struct bpf){ 0x45, t, f, k }\n", path, "JEQ define")
    s = sub(s, r"(enum \{ L_TRAP = 240[^\n]*?), L_N \};", r"\1, L_MMAPW, L_N };", path, "label enum")
    s = sub(s, r"(    AT\(L_MMAP\);[^\n]*\n)    f\[n\+\+\] = LD\(32\); f\[n\+\+\] = JEQ\(1, 0, L_ALLOW\);\n"
               r"    f\[n\+\+\] = LD\(48\); f\[n\+\+\] = JEQ\(0xffffffffu, L_ALLOW, L_TRAP\);\n",
            r"\1    f[n++] = LD(32);\n"
            r"    if (kf_trap_mmap_w()) f[n++] = JSET(2 /*PROT_WRITE*/, L_MMAPW, 0);\n"
            r"    f[n++] = JEQ(1, 0, L_ALLOW);\n"
            r"    f[n++] = LD(48); f[n++] = JEQ(0xffffffffu, L_ALLOW, L_TRAP);\n"
            r"    if (kf_trap_mmap_w()) {                                     // writable shared mapping of a file: maybe a region that went read-only\n"
            r"        AT(L_MMAPW);\n"
            r"        f[n++] = LD(40); f[n++] = JSET(1 /*MAP_SHARED*/, 0, L_ALLOW);\n"
            r"        f[n++] = LD(48); f[n++] = JEQ(0xffffffffu, L_ALLOW, L_TRAP);\n"
            r"    }\n", path, "L_MMAP filter block")
    s = sub(s, r"(    // signal handler first, then the filter \(once per process tree: it survives exec\)\n)",
            r'    kf_init(env_get(envp, "AEMU64_KF_MISSING"));       // the capabilities of the kernel, before the filter that depends on them\n\1',
            path, "signal handler anchor")
    if api == "37":
        s = sub(s, r"            char \*rel = \(char \*\)a\[0\] \+ 130;\n            u32 kv = kver_parse\(rel\);\n"
                   r"            if \(kv && kv < 0x05040000u\) memcpy\(rel, \"5\.4\.0-aemu\", 11\);\n",
                "            kf_release_floor((char *)a[0] + 130);      // (kfeat.h: only a release below 5.4 is raised)\n",
                path, "uname floor")
    open(path, "w").write(s)
    changed += 1
    print("patched", path)
print(f"{changed} file(s) changed")
