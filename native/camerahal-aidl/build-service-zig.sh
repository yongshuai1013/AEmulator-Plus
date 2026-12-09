#!/bin/sh
# Builds the AIDL camera provider (arm64, no NDK): sh build-service-zig.sh [output] [interface version]
# Needs zig (python3 -m pip install ziglang). Compiled against zig's musl headers (like camerahal-n64/build3-host-zig.sh, bionic
# names through transport.h's CAM_BIONIC_TARGET), linked against empty stand-ins of libc/libdl/libbinder_ndk/libnativewindow that
# only give the dynamic section its DT_NEEDED entries; the guest's own libraries are used at run time.
set -eu
ZIG=${ZIG:-zig}
command -v "$ZIG" >/dev/null 2>&1 || ZIG="python3 -m ziglang"
HERE=$(cd "$(dirname "$0")" && pwd)
NAME='vendor#bin#hw#android.hardware.camera.provider-service.aemu'
OUT=${1:-$HERE/../../app/src/main/assets/engines/camera-aidl/$NAME}
VER=${2:-1}
mkdir -p "$(dirname "$OUT")"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
CT=aarch64-linux-musl
$ZIG cc -target $CT -DCAM_BIONIC_TARGET -DCAM_AIDL_VERSION=$VER -Os -fPIE -ffreestanding -fno-builtin -fno-stack-protector -mno-outline-atomics \
    -fno-unwind-tables -fno-asynchronous-unwind-tables -std=gnu11 -Wall -Wno-unused-function -c "$HERE/camera_aidl_service.c" -o "$T/svc.o"
readelf -sW "$T/svc.o" | awk '$7=="UND" && $8!="" {print $8}' | sort -u > "$T/und"
for l in dl binder_ndk nativewindow c; do : > "$T/$l.syms"; done
while read -r s; do
  case $s in
    dlopen|dlsym|dlclose|dlerror) echo "$s" >> "$T/dl.syms";;
    AIBinder_*|AParcel_*|AStatus_*|AServiceManager_*|ABinderProcess_*) echo "$s" >> "$T/binder_ndk.syms";;
    AHardwareBuffer_*) echo "$s" >> "$T/nativewindow.syms";;
    *) echo "$s" >> "$T/c.syms";;
  esac
done < "$T/und"
for l in dl binder_ndk nativewindow c; do
  while read -r s; do echo "void $s(void) {}"; done < "$T/$l.syms" > "$T/$l.c"
  $ZIG cc -target $CT -shared -nostdlib -fPIC -fno-builtin -w -Wl,-soname,lib$l.so -o "$T/lib$l.so" "$T/$l.c"
done
$ZIG cc -target $CT -pie -nostdlib -Wl,--dynamic-linker=/system/bin/linker64 -Wl,--build-id=none -Wl,--hash-style=both -Wl,-z,now -Wl,-z,relro \
    -Wl,-z,max-page-size=16384 -Wl,--gc-sections -Wl,-e,_start -Wl,-s -Wl,--no-undefined -o "$OUT" "$T/svc.o" \
    "$T/libbinder_ndk.so" "$T/libnativewindow.so" "$T/libdl.so" "$T/libc.so"
echo "built $OUT ($(wc -c < "$OUT") bytes, interface version $VER)"
readelf -d "$OUT" | grep NEEDED
