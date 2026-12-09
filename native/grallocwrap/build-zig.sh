#!/bin/sh
# Every gralloc.default.so built from gralloc_wrap.c (engines n64-*, common-x86_64) without the NDK: zig cc (LLVM), the same idea as
# ../glbridge/build64-zig.sh: the imports resolve against stand-in libc/libdl that carry the LIBC version tag the guest's bionic
# expects (they are not shipped). All of them are built with -DAEMU_META (the engines' GL bridge and the Vulkan bridge read the
# write count in the note); Android 6.0 (n64-23) also with -DNOTE_FB_USAGE and its own REAL_DIR (/system, no vendor partition).
# AOSP's own module has to be there already, as libgralloc_aosp.so next to each engine's gralloc (see build.sh).
#   sh build-zig.sh            builds and installs all of them
#   sh build-zig.sh <tag>...   only those engine folders (e.g. 37 30/x86_64 common-x86_64)
set -eu
ZIG=${ZIG:-python3 -m ziglang}
HERE=$(cd "$(dirname "$0")" && pwd)
cd "$HERE"
E=../../app/src/main/assets/engines
STUB=$(mktemp -d); trap 'rm -rf "$STUB"' EXIT

# stand-in libc / libdl (versioned like bionic's), one set per target
cat > "$STUB/libc.c" <<'EOT'
#define S(n) void n(void) {}
S(pthread_mutex_lock) S(pthread_mutex_unlock) S(getpid) S(socket) S(connect) S(close) S(write) S(read) S(malloc) S(free) S(memcpy) S(memset) S(memcmp) S(open)
S(__aeabi_memcpy) S(__aeabi_memcpy4) S(__aeabi_memcpy8) S(__aeabi_memset) S(__aeabi_memset4) S(__aeabi_memset8) S(__aeabi_memclr) S(__aeabi_memclr4) S(__aeabi_memclr8)
EOT
echo 'LIBC { global: pthread_mutex_lock; pthread_mutex_unlock; getpid; socket; connect; close; write; read; malloc; free; memcpy; memset; memcmp; open; __aeabi_memcpy; __aeabi_memcpy4; __aeabi_memcpy8; __aeabi_memset; __aeabi_memset4; __aeabi_memset8; __aeabi_memclr; __aeabi_memclr4; __aeabi_memclr8; };' > "$STUB/libc.map"
echo 'void dlopen(void) {} void dlsym(void) {}' > "$STUB/dl.c"
echo 'LIBC { global: dlopen; dlsym; };' > "$STUB/dl.map"

# build <arch> <engine folder> <file name> [extra defines...]
build() {
  arch=$1; dir=$2; name=$3; shift 3
  RT=""
  case $arch in
    arm64) T="--target=aarch64-linux-musl"; X="-mno-outline-atomics -Wl,-z,max-page-size=16384" ;;
    arm32) T="--target=thumb-linux-musleabi -mcpu=cortex_a8 -mfloat-abi=softfp -mfpu=neon"; X="-Wl,-z,max-page-size=4096"; RT=rt32.c ;;
    x64)   T="--target=x86_64-linux-musl"; X="-Wl,-z,max-page-size=4096" ;;
  esac
  S="$STUB/$arch"
  if [ ! -d "$S" ]; then
    mkdir -p "$S"
    $ZIG cc $T -fPIC -shared -nostdlib -Os -fno-builtin -Wl,--version-script,"$STUB/libc.map" -Wl,-soname,libc.so -o "$S/libc_stub.so" "$STUB/libc.c"
    $ZIG cc $T -fPIC -shared -nostdlib -Os -fno-builtin -Wl,--version-script,"$STUB/dl.map" -Wl,-soname,libdl.so -o "$S/libdl_stub.so" "$STUB/dl.c"
  fi
  OUT="$E/$dir/$name"
  [ -d "$E/$dir" ] || { echo "skip $dir (no such engine folder)"; return 0; }
  # shellcheck disable=SC2086
  $ZIG cc $T -Os -fPIC -shared -nostdlib -ffreestanding -fno-builtin -fvisibility=hidden -fno-stack-protector -fno-unwind-tables -fno-asynchronous-unwind-tables \
    -DAEMU_META "$@" $X -Wl,-z,norelro -Wl,-z,now -Wl,--build-id=none -Wl,--hash-style=both -Wl,--no-undefined -Wl,-s -Wl,-soname,gralloc.default.so \
    -L"$S" -o "$OUT.new" gralloc_wrap.c $RT -Wl,--no-as-needed -ldl_stub -lc_stub
  # what the guest's libc must have: nothing beyond the list above, and no compiler helper it lacks
  if readelf --dyn-syms "$OUT.new" | grep -q -E '__aeabi_(uldiv|ldiv|unwind)|__stack_chk|__atomic_|__sync_|__clear_cache|__emutls|__cxa'; then echo "error: $OUT imports a helper the guest libc lacks" >&2; exit 1; fi
  mv "$OUT.new" "$OUT"
  printf '%-58s %s\n' "$dir/$name" "$(stat -c %s "$OUT") bytes"
}

sel() { [ -z "${ONLY:-}" ] && return 0; case " $ONLY " in *" $1 "*) return 0;; esac; return 1; }
ONLY="$*"

# 64-bit arm: every n64 engine with a vendor partition (8.0 - 17); 6.0 has none
for k in 26 27 28 29 30 31 33 34 35 36 37; do
  sel $k && build arm64 n64-$k 'vendor#lib64#hw#gralloc.default.so'
done
sel 23 && build arm64 n64-23 'system#lib64#hw#gralloc.default.so' -DNOTE_FB_USAGE '-DREAL_DIR="/system"'
# 32-bit arm: the programs of those releases that are 32-bit (the camera's mediaserver / cameraserver)
for k in 26 27 28 29 30 31; do
  sel $k && build arm32 n64-$k 'vendor#lib#hw#gralloc.default.so'
done
sel 23 && build arm32 n64-23 'system#lib#hw#gralloc.default.so' -DNOTE_FB_USAGE '-DREAL_DIR="/system"'
# x86-64 guests
sel common-x86_64 && build x64 common-x86_64 'vendor#lib64#hw#gralloc.default.so'
sel 30/x86_64 && build x64 n64-30/x86_64 'vendor#lib64#hw#gralloc.default.so'
exit 0
