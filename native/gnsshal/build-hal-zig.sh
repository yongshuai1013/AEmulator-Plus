#!/bin/sh
# Builds the legacy GPS HAL (gps.default.so) for the four guest ABIs, no NDK: sh build-hal-zig.sh
# The libraries the HAL needs are stubs that only carry names and sonames; the guest's own libc/liblog resolve them at load time.
set -e
ZIG=${ZIG:-zig}
command -v "$ZIG" >/dev/null 2>&1 || ZIG="python3 -m ziglang"
cd "$(dirname "$0")"
A=../../app/src/main/assets/engines
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
LIBC_FUNCS="memcpy memset memcmp strlen snprintf socket connect close read send poll fcntl clock_gettime __android_log_print __system_property_get"
build() {   # target output
  tgt=$1; out=$2
  for f in $LIBC_FUNCS; do echo "void $f(void) { for (;;) {} }"; done > "$T/libc_stub.c"
  $ZIG cc -target "$tgt" -w -fno-builtin -fno-sanitize=undefined -nostdlib -shared -fPIC -Wl,-soname,libc.so -Wl,--build-id=none -o "$T/libc.so" "$T/libc_stub.c"
  echo "void __android_log_print(void) {} void __system_property_get(void) {}" > "$T/liblog_stub.c"
  $ZIG cc -target "$tgt" -w -fno-builtin -fno-sanitize=undefined -nostdlib -shared -fPIC -Wl,-soname,liblog.so -Wl,--build-id=none -o "$T/liblog.so" "$T/liblog_stub.c"
  mkdir -p "$(dirname "$out")"
  # zig build-lib (not cc): only it links its compiler-rt into a -nostdlib library, and the 32-bit targets need it
  # (64-bit division, soft float). The stubs are inputs so the library records libc.so and liblog.so as dependencies.
  $ZIG build-lib -target "$tgt" -dynamic -fcompiler-rt -OReleaseSmall -fno-stack-protector -fno-unwind-tables -fstrip \
    -fsoname=gps.default.so -femit-bin="$out" -cflags -ffreestanding -fvisibility=hidden -Wall -Wextra -Wno-unused-parameter -Wno-unused-function -- \
    gps_hal.c "$T/liblog.so" "$T/libc.so"
  echo "built $out ($(wc -c < "$out") bytes)"
}
build arm-linux-androideabi "$A/common/gps.aemu_host.so"
build aarch64-linux-android "$A/common/gps.aemu_host64.so"
build x86-linux-android "$A/common-x86/gps.aemu_host.so"
build x86_64-linux-android "$A/common-x86_64/gps.aemu_host.so"
