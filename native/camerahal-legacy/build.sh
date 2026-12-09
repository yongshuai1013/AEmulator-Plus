#!/bin/sh
# Added for AEmulator Plus, 2026-12-05. libcamera.aemu.so: the host camera for stock Android 2.3 (API 9-10), see camera_hal_gb.cpp.
#   python3 fetch-headers.py && sh build.sh [output file] [gb|froyo|eclair|honeycomb|classic10|classic11|classic15]     (needs python3 -m ziglang; no NDK)
#   froyo: Android 2.2 (python3 fetch-headers.py android-2.2.3_r2 aosp22); eclair: Android 2.0 / 2.1 (android-2.1_r2 aosp21); honeycomb: Android 3.x (android-3.2.4_r1 aosp32)
#   classic10 / classic11 / classic15: Android 1.0 / the January 2009 drop / 1.5 and 1.6 (python3 fetch-headers.py cm1.0 aosp10 | cm1.1 aosp11 | cm1.5 aosp15)
set -eu
ZIG=${ZIG:-python3 -m ziglang}
HERE=$(cd "$(dirname "$0")" && pwd)
VARIANT=${2:-gb}
SRC=camera_hal_gb.cpp; EXTRA=; BINDER=binder
case "$VARIANT" in
    gb) INC=aosp23; DEF=""; CLIENT=camera_client; DEFAULT_OUT=libcamera.aemu.so ;;
    froyo) INC=aosp22; DEF="-DCAM_FROYO"; CLIENT=camera_client; DEFAULT_OUT=libcamera.aemu22.so ;;
    eclair) INC=aosp21; DEF="-DCAM_FROYO -DCAM_EARLY_UI"; CLIENT=ui; DEFAULT_OUT=libcamera.aemu21.so ;;
    honeycomb) INC=aosp32; DEF=""; CLIENT=camera_client; DEFAULT_OUT=libcamera.aemu32.so; SRC=camera_hal_hc.cpp; EXTRA=dl ;;
    # Android 1.x (camera_hal_cs.cpp, headers from CyanogenMod's history): no libbinder yet, IMemory is in libutils
    classic10) INC=aosp10; DEF="-DCS_VARIANT=0"; CLIENT=ui; BINDER=; DEFAULT_OUT=libcamera.aemu10.so; SRC=camera_hal_cs.cpp ;;
    classic11) INC=aosp11; DEF="-DCS_VARIANT=1"; CLIENT=ui; BINDER=; DEFAULT_OUT=libcamera.aemu11.so; SRC=camera_hal_cs.cpp ;;
    classic15) INC=aosp15; DEF="-DCS_VARIANT=2"; CLIENT=ui; BINDER=; DEFAULT_OUT=libcamera.aemu15.so; SRC=camera_hal_cs.cpp ;;
    *) echo "variant gb, froyo, eclair, honeycomb, classic10, classic11 or classic15"; exit 1 ;;
esac
OUT=${1:-"$HERE/../../app/src/main/assets/engines/common/$DEFAULT_OUT"}
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
T="-target thumb-linux-musleabi -mcpu=cortex_a8"
F="-fPIC -Os -fvisibility=hidden -fno-stack-protector -fno-unwind-tables -fno-asynchronous-unwind-tables -fno-builtin -DCAM_BIONIC_TARGET -DANDROID -DHAVE_PTHREADS"
# shellcheck disable=SC2086
$ZIG c++ $T $F -std=gnu++98 -fno-exceptions -fno-rtti -nostdinc++ -Wno-extraneous-template-head -Wno-error -I"$HERE/shim" -I"$HERE/$INC" $DEF \
    -c "$HERE/$SRC" -o "$W/hal.o"
# shellcheck disable=SC2086
$ZIG cc $T $F -std=gnu11 -include stdlib.h -c "$HERE/host_client.c" -o "$W/client.o"
# empty libraries only to name what the guest's linker has to load (libutils.so ... come from the firmware)
for l in utils $BINDER $CLIENT cutils c $EXTRA; do echo "" > "$W/e.c"; $ZIG cc $T -shared -nostdlib -w -Wl,-soname,lib$l.so -o "$W/lib$l.so" "$W/e.c"; done
# shellcheck disable=SC2086
$ZIG cc $T -shared -nostdlib -Wl,--hash-style=sysv -Wl,-z,norelro -Wl,--build-id=none -Wl,-s \
    -Wl,--no-as-needed -Wl,-soname,libcamera.so -L"$W" -o "$OUT" "$W/hal.o" "$W/client.o" -lutils ${BINDER:+-l$BINDER} -l$CLIENT -lcutils ${EXTRA:+-l$EXTRA} -lc
ls -l "$OUT"
