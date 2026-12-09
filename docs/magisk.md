# VM root methods

Choose one method under **VM settings → Root method**, save, then fully restart the VM. Stop all VMs before
importing or removing a package. Existing VMs with Magisk enabled keep that selection. Changing the selection
keeps the imported packages available for later boots.

| Method | Availability and behavior |
| --- | --- |
| None | The VM starts without a root provider from AEmulator-Plus. |
| Magisk or compatible fork | Import a full APK on an ARM64 guest with the native engine. The APK must include compatible Magisk binaries and boot scripts. The Android version must also meet the APK's own minimum. Importing another APK replaces the package in this slot. |
| SuperSU | Import a SuperSU installer ZIP with the manager APK and binaries matching the guest architecture. Available on ARM Android 4.3–4.4 with the universal engine and Android 5.0–7.1 with the updated native runner. |
| ChainsDD Superuser | Import a ChainsDD installer ZIP on Android 1.5–4.2 with the updated ARM or x86 universal translator. Use the ZIP release that matches the guest's Android version and architecture. |

On the universal engine, SuperSU and ChainsDD share the patched ARM translator. The VM selects it only
when the selected provider starts. Both the universal and native runners enable SuperSU socket handling
only while SuperSU is active. With **None** selected, the VM boots without either provider.

For SuperSU, Chainfire hosts the 2.82 SR5 installer ZIP. For ChainsDD on an ARM guest, the GitHub copy of
`Superuser-3.1.3-arm-signed.zip` matches the checksum listed by Android File Host and contains the manager APK and
`su`. An x86 guest requires an x86 ChainsDD package. Select the ZIP directly in **Choose installer ZIP**.
[Chainfire's SuperSU download](https://download.chainfire.eu/1220) · [ChainsDD ARM ZIP on GitHub](https://raw.githubusercontent.com/uygnoey/IM-A870_tool2.0/master/Superuser-3.1.3-arm-signed.zip)

The ChainsDD importer also accepts the installer in a wrapper folder or a repository ZIP with one signed
ChainsDD installer inside. The 3.1.3 installer uses a manager that requires Android 2.1 (API 7) or later
because it uses ActionBarSherlock. For earlier guests, use a ChainsDD installer with an older manager.

SuperSU uses the payload under the architecture directory and `common/Superuser.apk` from the installer archive.
The VM starts the daemon during boot and installs the manager when Android is up. Switching methods restores the
guest files replaced by SuperSU. [SuperSU upstream release notes](https://chainfire.eu/articles/984/SuperSU_v2.82-SR3_released)

SuperSU on the native engine requires a runner built with the current socket shim. The runner gives the daemon
a per-VM socket name and translates `SCM_CREDENTIALS`, `SO_PEERCRED` and the corresponding guest process status.
Rebuild the runner from the repository root with `sh native/guest64/build-zig.sh <tag>` before compiling the app.
For Android 5.1 and 5.1.1, use tag `22`.

For the latest SuperSU fixes on ARM Android 4.3–4.4, rebuild the QEMU translator and copy the output into the app
before packaging it:

```sh
INSTALL=1 bash qemu-x86/qemu/build-zig.sh      # builds with Zig and copies libqemu_aemuplus_{arm,x86}.so into app/src/main/jniLibs/arm64-v8a
```

ChainsDD uses `system/app/Superuser.apk` and `system/xbin/su` or `system/bin/su` from its installer ZIP. The
translator gives the selected binary an emulated effective UID of 0 and preserves the caller's real UID for
ChainsDD's approval flow. The included `libqemu_aemuplus_arm.so` was built from the pinned QEMU 8.2.4 sources with
the repository's ARM patches, the ChainsDD identity patch and the SuperSU socket patch. It is a static AArch64
executable with 16 KiB segment alignment. Both providers on universal x86 guests still require a patched
`libqemu_aemuplus_x86.so` from `qemu-x86/qemu`.
[ChainsDD manager](https://github.com/ChainsDD/Superuser) · [ChainsDD binary](https://github.com/ChainsDD/su-binary)

After a full boot with ChainsDD selected, **Root method** reports whether the manager was installed. If the guest
package manager rejects `pm install -f -r` with `unknown option: -f`, AEmulator-Plus retries with `pm install -r`.
The app appears as **Superuser** inside the guest. In the VM shell, run `su -c id` and approve the request if
prompted. A result containing `uid=0` confirms guest root.

ChainsDD Superuser, SuperSU and imported Magisk forks still need end-to-end device verification.

In the built-in terminal, run `su` to request a root shell from the selected provider. Over network ADB, run
`adb shell` and then `su`. A firmware can also ship its own root tools.

KernelSU and APatch require a guest kernel. AEmulator-Plus runs the firmware in userspace.
[KernelSU architecture](https://kernelsu.org/guide/what-is-kernelsu.html) · [APatch architecture](https://apatch.dev/what-is-apatch.html)

## How Magisk works

The native engine has no kernel and no real init, so Magisk's boot stages are played by the host
(`MagiskCore.kt`, `GuestVm.kt`):

| Magisk expects                          | Here                                                                                  |
|-----------------------------------------|---------------------------------------------------------------------------------------|
| magiskinit patches the ramdisk          | not needed; `install` unpacks the APK's binaries/scripts into `/data/adb/magisk`      |
| tmpfs at `/debug_ramdisk` (or `/sbin`)  | a plain directory rebuilt before every boot (`prepareTmp`): `magisk`, `su`/`resetprop`/`magiskpolicy` applets, `.magisk/{busybox,device,modules,...}` |
| `su` in PATH (bind mount)               | symlinks `/system/{bin,xbin}/{su,magisk,resetprop,magiskpolicy}` → `/debug_ramdisk/…`; a ROM's own `su` is kept as `su.aemu-orig` |
| init triggers                           | `magisk --post-fs-data` before the first service, `--service` after the last, `--boot-complete` on `sys.boot_completed` |
| SO_PEERCRED / ids / SELinux files       | already faked by the shim (`run64.c`: per-process ids, `/proc/*/attr/*`, `/sys/fs/selinux/enforce`) |
| `setns` into the requester's namespace  | accepted and ignored, like `unshare` (`tools/patch_guest64_setns.py`; trapped for real since `patch_guest64_vmount.py`, the first patch's table entry had overflowed a byte) |
| `mount` / `umount` by modules and scripts | **real** (`native/guest64/vmount.h`): bind (file or directory, `--rbind`), tmpfs, `--move`, `umount`, listed in `/proc/mounts` and `mountinfo` - see below |
| `mknod x c 0 0` (whiteouts)             | **real**: a device node is a marker link the guest sees as a device; `Overlay` deletes the stock file for a 0:0 one |
| magic mount of modules                  | `MagiskCore.Overlay`: module `system/` files are copied into the tree after post-fs-data and **reverted exactly** at the next boot (journal in `/data/adb/aemu-overlay`), so disabling/removing a module works |
| the Magisk app                          | `pm install -r` of the picked APK once the system is up: an import queues it (`data/adb/aemu-magisk.install`), the next boot installs it even with Root off and deletes the flag as soon as the install has been called (one shot, whatever `pm` answered; re-import to queue it again) |

## Mounts and device nodes (vmount.h)

On when Root is on (`MagiskCore.prepareTmp` writes `<root>/dev/.aemu-vmount`; without that file the shim is exactly as before).
The shim has no kernel to ask, so it keeps a mount table (`<root>/dev/.aemu-mounts`, shared by every guest process, deleted
before each boot) that path translation consults on every absolute path.

* `mount -o bind SRC DST`, `--rbind`, `mount -t tmpfs tmpfs DST` (mode= honoured), `--move`, `umount`/`-l`; remounts and
  propagation flags succeed without doing anything. Stacking works (the certificate recipe: tmpfs over
  `/system/etc/security/cacerts`, copy, bind that over `/apex/com.android.conscrypt/cacerts`). Missing target = ENOENT, file
  on directory = ENOTDIR, `-t overlay`/ext4/loop = ENODEV, as on Linux.
* Only where a root user mounts: `/system /system_ext /product /vendor /odm /oem /*_dlkm /apex/<name>/... /debug_ramdisk /sbin
  /data/adb /data/local /data/misc` (not those directories themselves). Everything else the firmware mounts while booting
  (`/dev /proc /sys /data/data /storage /mnt /linkerconfig /apex/<name>`) is still accepted and ignored: the image is built
  on that. Magisk's own daemon is also left alone - `Overlay` already does its magic mount.
* `mknod c|b` makes a link with target `\1aemu-dev:c:MAJ:MIN:MODE`; stat/statx/getdents/readlink/access/open show a device.
  A 0:0 character device deletes the stock file or directory of that name when `Overlay` applies the module (and is undone
  at the next boot like every overlay change).

Limits: one table for the VM, no per-process namespaces (setns/unshare stay no-ops, so a mount is visible to every app,
including a DenyList one); relative paths and `*at()` calls relative to a directory descriptor do not see mounts; a mount
of a path reached only through a symlink other than the one it was made by is not seen under the third spelling.
**Not run on a device** - the table logic is covered by `native/guest64/tests/vmount_test.sh` (x86 host, real files).

Switching away from Magisk or removing its package restores the overlay, links and stand-in tmpfs.
Modules and `magisk.db` stay.

## Superuser grants after reboot

Magisk checks installed app UIDs before removing stale policies at boot. It reads app directory owners with
`fstatat` relative to an open directory. The native runner now reports the stored guest UID and GID for those
lookups when Magisk is active, so the scan can recognize installed apps. This change requires rebuilding
the native runner for the VM's Android version. Grants already removed from `magisk.db` must be set again.
[Magisk's policy cleanup](https://github.com/topjohnwu/Magisk/blob/v31.1/native/src/core/su/db.rs)

## Owner access (mode 000)

Magisk makes some directories with mode 000 (the magic-mount worker, `.magisk/worker/system`) and leaves `magisk.db` at 000. A
real root walks through; the guest's "root" is the plain host user, so it got `mkdir ... Permission denied`. With Root on, the
emulated root (uid 0) never loses its owner bits: `vm_mode_fix()` in `native/guest64/vmount.h` adds rwx for the owner to
`mkdirat` and to `fchmodat`/`fchmodat2` of a directory, rw for anything else (group/other bits stay as asked; other uids and a
VM with Root off are untouched). Wired into every `run64.c` by `tools/patch_guest64_ownerbits.py`; covered by
`native/guest64/tests/vmount_test.sh`. Not covered: `fchmod(fd)` (not trapped), a file *created* with mode 000 by `open`; the
host side (`MagiskCore.unlockTmp`, `fixDbMode`) still cleans those up. **Needs the rebuild below; not run on a device.**

## su answered "Accessed denied" (fixed 2026-11-21)

Magisk's daemon serves a non-root client (the Magisk app, any app asking for su) only if `stat("/proc/<client pid>/exe")` is
the same file as its own `stat("/proc/self/exe")` (`daemon.rs`, `is_client`, feature `check-client`). The shim redirected only
`/proc/self/exe` to the guest program, so for any other process the answer was the shim itself: every app's `su` failed
before a policy was looked at (the allow policy that `magiskManagerSetup` writes could never help). Now each process leaves its
guest program in `<root>/dev/.aemu-exe/<pid>` (`vm_exe_put`, only with Root on) and `/proc/<pid>/exe` is answered from there for
stat, open and readlink (`vm_proc_exe`, `tools/patch_guest64_procexe.py`). **Needs the rebuild; not run on a device.**
A process that only forks (no exec) publishes nothing and keeps the old answer.

## "Your device needs reflash Magisk" in the app (fixed 2026-11-21)

With `su` working, the app ran `env_check` (`app_functions.sh`), which wants a block device at `/debug_ramdisk/.magisk/device/preinit`
(exit code 2 = the app's "full fix" message; reinstalling cannot help, there is no boot image). `MagiskCore.prepareTmp` now leaves a
block-device marker there (`b:259:1:600`, see vmount.h), so `[ -b ... ]` is true. Needs no shim rebuild beyond the one above.

## Module installs (LSPosed) failed with "can't create /proc/self/fd/1" (fixed 2026-11-23)

Installing `LSPosed-v1.9.2-7024-zygisk-release.zip` from the Magisk app ended in "! Installation failed", the log full of
`update-binary: line 29: can't create /proc/self/fd/1: Permission denied` and `grep: /proc/cmdline: Permission denied`.
Magisk's `util_functions.sh` sets `BOOTMODE` by looking for a process named zygote in `ps`; the guest's `ps` is the phone's and
does not list the guest's zygote, so `BOOTMODE` was false and `ui_print` took the recovery path (`>> /proc/self/fd/$OUTFD`), which
the phone refuses for the Magisk app's pipe. LSPosed's own `customize.sh` also aborts when `BOOTMODE` is false ("Install from
recovery is NOT supported"). Now `MagiskCore.patchBootMode` makes the stock line `BOOTMODE=false` into `BOOTMODE=true` in
`/data/adb/magisk/util_functions.sh` (at import, and again before every boot because the app's "additional setup" copies the
stock script back; a `BOOTMODE` given by the caller still wins), and `prepareTmp` writes a plain `<root>/proc/cmdline`. The
`chcon: can't change context` lines are harmless. **Needs the app rebuild only (no shim rebuild); not run on a device.** Modules
already half-installed stay in `/data/adb/modules/zygisk_lsposed` (no `update` flag): remove that directory or just install again.

## LSPosed installed but never came up: its daemon started before servicemanager (fixed 2026-11-23)

After the install fix the module was complete on disk (`/data/adb/modules/zygisk_lsposed`, both Zygisk libraries, manager.apk) but
LSPosed did not work: `lspd` logged `error in addService` / `DeadObjectException` on `IServiceManager`, then `service package is
not started, wait 1s` forever, and system_server logged `Fail to get binder for system server` / `System server injection fails`.
The VM ran `magisk --post-fs-data` before the first service, so servicemanager did not exist yet when LSPosed's `post-fs-data.sh`
started `lspd`; its binder handle 0 never recovered (the `service.sh` copy then exits at once, one daemon is enough). Real init starts
servicemanager in `on init`, before post-fs-data, so the stage now runs right after servicemanager has been started (plus 0.7 s to
take the context-manager role); a plan without a servicemanager keeps the old place. Properties and module files are still in place
before zygote and everything else. `GuestVm.kt` only (no shim rebuild); **not run on a device.** Left alone: `Check mount failed for
/apex/com.android.art/bin/dex2oat32` (no 32-bit dex2oat in this guest, LSPosed just disables its dex2oat wrapper) and `Unsupported
native bridge API in libzygisk.so` (normal for Zygisk).

## Zygisk (added 2026-11-21, not run on a device)

Switch **Zygisk** on in the Magisk app (Settings), then do a full boot of the VM. Zygisk is a native bridge, so the host does what
the daemon's magic mount and init would:

| Magisk does                                            | Here                                                                                       |
|--------------------------------------------------------|--------------------------------------------------------------------------------------------|
| `post-fs-data` sets `ro.dalvik.vm.native.bridge` to `libzygisk.so` | unchanged: the daemon does it (resetprop writes the property area)                |
| magic mount puts the magisk binary at `/system/lib64/libzygisk.so` | `GuestVm.magiskPostFsData` reads the property, `MagiskCore.Overlay.apply(root, zygiskLib, log)` copies the binary (journaled, reverted at the next boot) |
| `/debug_ramdisk/magisk32`                              | `prepareTmp` copies it when the APK has it                                                 |
| daemon checks the zygote by `SO_PEERSEC == u:r:zygote:s0` | `vm_peersec()` in `vmount.h`, wired by `tools/patch_guest64_peersec.py` (**needs the rebuild**) |
| init: `onrestart exec magisk --zygote-restart`         | `restartZygote()` runs it before the new zygote starts (3 crashes: the daemon takes Zygisk out) |

Limits: 64-bit zygote only (the 32-bit one runs under qemu-arm and starts without Zygisk); the SO_PEERCRED stand-in only exists in the
21 and 31+ engines, so on 22-30 even the daemon's `is_root` check fails (not touched here). If `aemu.log` says `zygisk off` the
daemon did not set the property: look at `/cache/magisk.log`. The DenyList is still not emulated (no mount namespaces).

## Not done / not verified

* **Nothing here was run on a device.** `MagiskCore` is tested on a desktop JVM (`tests/MagiskCoreTest.kt`, against the real
  v31.1 APK); the shim patch compiles for all 16 engines. The boot stages are untested.
* If `/cache/magisk.log` or the app log (`magisk:` lines) shows the daemon not answering, that is where to start.
  Likely suspects: the live SELinux policy patch (`/sys/fs/selinux/load` does not exist), Magisk's `env_check` wanting a
  preinit block device (the app may offer "additional setup": ignore it), pty allocation for interactive `su`.
* DenyList/hide, modules that must be in place before early native
  services start, 32-bit-only firmware, x86 guests, and the qemu (KK/GB) engines.
* KernelSU cannot work this way (it is a kernel feature).

## Rebuilding

```
pip install ziglang
cd native/guest64 && for v in 21 22 23 24 25 26 27 28 29 30 31 33 34 35 36 37; do sh build-zig.sh $v; done
```
