# Kernel features on older phones (native engine, Android 12+)

The native engine runs the firmware's own programs on the phone's kernel. Android 12-17 is written for a newer kernel than
many phones have. The reference here is an Android common kernel **6.1**, the oldest one Android 17 still supports. A
feature of that kernel that Android needs and the phone lacks gets a stand-in; a phone that has it is never touched.

## How a missing feature is found

Not by a version number. `native/guest64/kfeat.h` makes the call and checks what the kernel does, in a forked child: a phone
whose app seccomp policy does not know a call kills the caller with SIGSYS, and that must not be the runner. The answers go to
`<root>/dev/.aemu-kfeat`, keyed by the kernel's build string (release + version + machine), so a process reads a file, and
a new kernel build is probed again. The file is in the diagnostics export (`host kernel capabilities`).

`AEMU64_KF_MISSING=<name>[,<name>]` in the runner's environment treats a capability as missing on a kernel that has it (to test
a stand-in on a new phone). It is not set in work.

## What is simulated

| Capability (kernel that added it) | Probe: the kernel must... | Android's use | Stand-in when missing |
|---|---|---|---|
| `seal_future_write` (5.1) | accept `F_SEAL_FUTURE_WRITE`, leave an existing writable mapping writable, refuse a new writable shared mapping and `write()`, still allow a read-only shared mapping | ashmem on memfd: a region made read-only and read back (system_server's `ApplicationSharedMemory` in 17, Chromium, fonts) | The region gets a name with its own serial (`aemu-ashmem.<16 hex>`); going read-only creates `<root>/dev/.aemu-ashro/<serial>`, which every process holding the descriptor sees. `GET_PROT_MASK` reads it, and a new writable shared mapping is refused with EPERM, like the ashmem driver. The seccomp filter hands writable shared file mappings to the handler **only** on such a phone. |

Before this, such a phone fell back to an `fchmod` of the memfd, which the phone's SELinux policy refuses for an app, so the mask was never kept.
The 32-bit translator already had its own version of this (`guest_ashmem.c`).

Not covered: `mprotect(PROT_WRITE)` over a mapping made before the region went read-only (a sealed memfd refuses it).

## What is reported, not simulated

`statx` (4.11), `close_range` (5.9), `pidfd_open` (5.3), `membarrier` (4.16), `userfaultfd` (4.3, `UFFD_USER_MODE_ONLY` 5.11) are probed and
written to the report. Android 12-17 probes each of them itself and has a fallback (Rust's `std`, bionic and ART, `CachedAppOptimizer`,
ART's userfaultfd GC choosing the concurrent copying collector). A stand-in would claim more than userspace can keep: a pidfd that polls,
a `membarrier` that reaches other cores (an `mprotect` does not on arm64), userfaultfd itself. The guest keeps the honest ENOSYS and the
report says which phone it was.

Already stood in for before, always (an app cannot have the real thing on any kernel): eBPF (`bpf()`, pinned maps), binder, ashmem device,
ion and DMA-BUF heaps, cgroup control files, xattrs, netlink, TUN.

## The guest's release string

Android's own gates read `uname()` (17's netd aborts below 5.4, ART and the network modules choose by it), so this is the one place
that looks at a release. A phone whose kernel is **lower** than the common kernel of the guest's Android release is shown that
kernel's release; an equal or newer one is never touched (`kf_release_floor`, `KF_FLOOR` in each `run64.c`):

| Android | api runner | shown when the phone's kernel is lower |
|---|---|---|
| 12, 12L, 13 | 31, 33 | `4.19.100-master` |
| 14, 15 | 34, 35 | `5.4.100-master` |
| 16 | 36 | `5.10.100-master` |
| 17 | 37 | `6.1.100-master` |

A kernel set in the VM settings (the spoofer) **always wins**: the runner gets it as `QEMU_UNAME` and shows exactly that, higher or lower
than the phone's. For api 37 netd's self test (`guest_kver`) goes by the same release the guest is shown. The 32-bit translator reports its own
(`QEMU_UNAME`), so the runner leaves a translator process alone. Runners below api 31 are unchanged.

The release only satisfies the guest's gates; what the phone can really do is found by the probes above, whatever the string says.

## Tests

`sh native/guest64/tests/kfeat_test.sh` (`pip install ziglang`, qemu-aarch64 or an arm64 machine): probes, cache hit / stale / damaged,
the read-only mask across `dup` and `fork`, the mmap refusal, the release floor. Not run: a phone without the seal (the forced mode
stands in for one), an Android boot.
