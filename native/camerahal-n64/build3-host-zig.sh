#!/bin/sh
# Added for AEmulator Plus, 2026-12-05. Host-passthrough camera HAL 3 (camera_hal3_host.c) for the native arm64 engine,
# built like build3-zig.sh (zig cc, stand-in libc/libdl carrying the LIBC version tag). Output (default
# app/src/main/assets/engines/common): camera.aemu_host3.so (with MIUI vendor tags, kernels 30-36) and
# camera.aemu_host3_notags.so (kernel 37: CameraX of Android 17 fails on vendor keys it cannot look up, see build3.sh).
#
# Device versions (camera_hal3_host.c, CAM_HAL3_VERSION; same behaviour, only the declared version differs):
#   camera.aemu_host3_32.so          3.2, no vendor tags    Android 8.0
#   camera.aemu_host3_notags.so      3.3, no vendor tags    Android 8.1 (and kernel 37)
#   camera.aemu_host3.so             3.3, MIUI vendor tags  Android 11 - 16 until a 3.4 device library exists
#   camera.aemu_host3_34.so          3.4, MIUI vendor tags  Android 11 - 16 (needs camera.device@3.4-impl.so in the guest)
#   camera.aemu_host3_34_notags.so   3.4, no vendor tags    Android 9, 10 and 17 (same requirement)
# The first three keep their previous bytes: build only what changed with  sh build3-host-zig.sh OUT 32 34
set -eu
ZIG=${ZIG:-python3 -m ziglang}
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=${1:-"$HERE/../../app/src/main/assets/engines/common"}
mkdir -p "$OUT"; WORK=$(mktemp -d); trap 'rm -rf "$WORK"' EXIT
T=aarch64-linux-musl
one() {  # name, extra flags
    name=$1; shift
    $ZIG cc -target $T -DCAM_BIONIC_TARGET "$@" -Os -fPIC -ffreestanding -fno-builtin -fvisibility=hidden -fno-stack-protector \
        -fno-unwind-tables -fno-asynchronous-unwind-tables -std=gnu11 -c "$HERE/camera_hal3_host.c" -o "$WORK/$name.o"
    readelf -sW "$WORK/$name.o" | awk '$7=="UND" && $8!="" {print $8}' | sort -u > "$WORK/und"
    : > "$WORK/dl.syms"; : > "$WORK/c.syms"
    while read -r s; do case $s in dlopen|dlsym|dlclose|dlerror) echo "$s" >> "$WORK/dl.syms";; *) echo "$s" >> "$WORK/c.syms";; esac; done < "$WORK/und"
    for lib in dl c; do
        while read -r s; do echo "void $s(void) {}"; done < "$WORK/$lib.syms" > "$WORK/$lib.c"
        { echo "LIBC { global:"; while read -r s; do echo "$s;"; done < "$WORK/$lib.syms"; echo "};"; } > "$WORK/$lib.map"
        $ZIG cc -target $T -shared -nostdlib -fPIC -fno-builtin -w -Wl,--version-script,"$WORK/$lib.map" -Wl,-soname,lib$lib.so -o "$WORK/lib${lib}_stub.so" "$WORK/$lib.c"
    done
    $ZIG cc -target $T -shared -nostdlib -Wl,-z,norelro -Wl,-z,max-page-size=16384 -Wl,--build-id=none -Wl,--no-undefined -Wl,-s \
        -Wl,-soname,camera.aemu_host.so -L"$WORK" -o "$OUT/$name" "$WORK/$name.o" -ldl_stub -lc_stub
    ls -l "$OUT/$name"
}
# optional arguments after the output directory pick what to build: 33 (default set: the two 3.3 files), 32, 34
shift $(( $# > 0 ? 1 : 0 ))
WHAT=${*:-33}
for w in $WHAT; do
    case $w in
        33) one camera.aemu_host3.so -DCAM_VENDOR_TAGS='"camera_tags_29.h"' -I"$HERE"
            one camera.aemu_host3_notags.so -I"$HERE" ;;
        32) one camera.aemu_host3_32.so -DCAM_HAL3_VERSION=0x302 -I"$HERE" ;;
        34) one camera.aemu_host3_34.so -DCAM_HAL3_VERSION=0x304 -DCAM_VENDOR_TAGS='"camera_tags_29.h"' -I"$HERE"
            one camera.aemu_host3_34_notags.so -DCAM_HAL3_VERSION=0x304 -I"$HERE" ;;
        *) echo "unknown set $w (33, 32, 34)" >&2; exit 2 ;;
    esac
done
