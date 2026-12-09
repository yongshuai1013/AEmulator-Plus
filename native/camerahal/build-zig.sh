#!/bin/sh
# Added for AEmulator Plus, 2026-12-05. The host-camera HAL1 (camera_hal.c, "CAM2") for the native arm64 engine and for
# 32-bit modules, built with zig cc (LLVM) instead of the NDK, the same way ../camerahal-n64/build3-zig.sh builds HAL 3:
# the libc/libdl imports are resolved against stand-in libraries that carry the LIBC version tag the guest's bionic expects;
# the stand-ins are not shipped (the result needs libc.so + libdl.so, nothing else).
#
#   sh build-zig.sh [output directory]      (default: app/src/main/assets/engines/common)
#
# Outputs:  camera.aemu_host64.so     arm64, camera module API 1.0     (Android 5.0 - 7.0, 64-bit camera service)
#           camera.aemu_host64_24.so  arm64, camera module API 2.4     (Android 8.0 - 10, HIDL provider, HAL1 device)
#           camera.aemu_host_24.so    arm32, camera module API 2.4     (Android 7.1, 32-bit camera service, openLegacy)
# (camera.aemu_host.so, arm32 module 1.0, is the NDK build used by the universal engine and is not rebuilt here.)
set -eu
ZIG=${ZIG:-python3 -m ziglang}
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=${1:-"$HERE/../../app/src/main/assets/engines/common"}
mkdir -p "$OUT"
WORK=$(mktemp -d); trap 'rm -rf "$WORK"' EXIT

# build <output name> <zig target> <extra cc flags...>
build() {
    name=$1; target=$2; shift 2
    # shellcheck disable=SC2086
    $ZIG cc -target "$target" -DCAM_BIONIC_TARGET -DLONG_BIT=32 "$@" -Os -fPIC -ffreestanding -fno-builtin -fvisibility=hidden \
        -fno-stack-protector -fno-unwind-tables -fno-asynchronous-unwind-tables -std=gnu11 -I"$HERE" \
        -include stdlib.h -include stdio.h -include pthread.h -include dlfcn.h \
        -c "$HERE/camera_hal.c" -o "$WORK/$name.o"
    # the imports, split between libdl and libc
    readelf -sW "$WORK/$name.o" | awk '$7=="UND" && $8!="" {print $8}' | sort -u > "$WORK/$name.und"
    : > "$WORK/dl.syms"; : > "$WORK/c.syms"
    while read -r sym; do
        case $sym in
            dlopen|dlsym|dlclose|dlerror) echo "$sym" >> "$WORK/dl.syms" ;;
            __aeabi_*|__udiv*|__div*|__mod*) echo "error: $name needs the compiler runtime symbol $sym" >&2; exit 1 ;;
            *) echo "$sym" >> "$WORK/c.syms" ;;
        esac
    done < "$WORK/$name.und"
    for lib in dl c; do
        { while read -r s; do echo "void $s(void) {}"; done < "$WORK/$lib.syms"; echo; } > "$WORK/$lib.c"
        { echo "LIBC { global:"; while read -r s; do echo "$s;"; done < "$WORK/$lib.syms"; echo "};"; } > "$WORK/$lib.map"
        $ZIG cc -target "$target" -shared -nostdlib -fPIC -fno-builtin -w -Wl,--version-script,"$WORK/$lib.map" \
            -Wl,-soname,lib$lib.so -o "$WORK/lib${lib}_stub.so" "$WORK/$lib.c"
    done
    $ZIG cc -target "$target" -shared -nostdlib -Wl,--hash-style=sysv -Wl,-z,norelro -Wl,-z,max-page-size=16384 -Wl,--build-id=none \
        -Wl,--no-undefined -Wl,-s -Wl,-soname,camera.aemu_host.so -L"$WORK" \
        -o "$OUT/$name" "$WORK/$name.o" -ldl_stub -lc_stub
    if readelf -d "$OUT/$name" | grep -qE 'libc_stub|libdl_stub'; then echo "error: NEEDED stand-in library in $name" >&2; exit 1; fi
    ls -l "$OUT/$name"
}

build camera.aemu_host64.so    aarch64-linux-musl
build camera.aemu_host64_24.so aarch64-linux-musl -DCAM_MODULE_24
build camera.aemu_host_24.so   thumb-linux-musleabi -mcpu=cortex_a8 -DCAM_MODULE_24
