#!/bin/sh
# One shared recipe for the guest-side native libraries that used to be built with the NDK's clang: zig cc, no NDK, no bionic.
#
#   sh tools/zig-bionic.sh <arm|thumb|arm64|x86_64> <out.so> <soname> <source...> [-- extra cc/ld flags]
#
# Sources may be .c, .cpp or .S. Needs zig (pip install ziglang, or ziglang.org); python3 -m ziglang is used when "zig" is not on PATH.
#
# How: the code is freestanding (raw syscalls, its own declarations), so it is compiled against zig's bundled musl *headers* with
# -ffreestanding -fno-builtin and linked -nostdlib. The undefined symbols of the objects are collected and turned into empty stand-in
# libc.so / libdl.so / libm.so / liblog.so (soname only, no code, every symbol carrying the LIBC version tag the NDK's own stubs carry),
# so the result has the DT_NEEDED entries and the version needs the guest's bionic expects, and nothing else; the guest's real
# libraries are used at run time and the stand-ins are never shipped. The script refuses to finish if an object imports a musl-only
# symbol the guest's bionic does not have. Libraries that are not one of those four (libbinder_ndk, libEGL, ...) go in as LIBS="name:sym,sym ..."
# environment: LIBS="binder_ndk:AIBinder_new,AIBinder_new2 EGL:eglGetDisplay"  (empty stand-in per name, soname lib<name>.so).
#
# Target mapping:  thumb -> thumb-linux-musleabi (ARMv7-A Thumb-2, the 32-bit guests' default), arm -> arm-linux-musleabi (ARM mode),
#                  arm64 -> aarch64-linux-musl, x86_64 -> x86_64-linux-musl.
#
# Environment: ZIG, ZB_STRIP=0 (keep symbols), ZB_HASH=sysv|gnu|both (default: sysv for 32-bit targets, both for 64-bit),
#              ZB_PAGE=<bytes> (-z max-page-size, default 4096 for 32-bit, 16384 for arm64), ZB_KEEP_UNDEF=1 (do not fail on musl-only imports)
set -eu
ARCH=${1:?arch (arm|thumb|arm64|x86_64)}; OUT=${2:?out}; SONAME=${3:?soname}; shift 3
SRCS=""; XF=""
while [ $# -gt 0 ]; do
  if [ "$1" = "--" ]; then shift; XF="$*"; break; fi
  SRCS="$SRCS $1"; shift
done
[ -n "$SRCS" ] || { echo "no sources" >&2; exit 2; }
ZIG=${ZIG:-zig}; command -v "$ZIG" >/dev/null 2>&1 || ZIG="python3 -m ziglang"
case "$ARCH" in
  thumb)  TG="--target=thumb-linux-musleabi -mcpu=cortex_a8 -mfloat-abi=softfp"; HASH=sysv; PAGE=4096 ;;
  arm)    TG="--target=arm-linux-musleabi -mcpu=cortex_a8 -mfloat-abi=softfp";   HASH=sysv; PAGE=4096 ;;
  arm64)  TG="--target=aarch64-linux-musl";                                       HASH=both; PAGE=16384 ;;
  x86_64) TG="--target=x86_64-linux-musl";                                        HASH=both; PAGE=4096 ;;
  *) echo "unknown arch $ARCH" >&2; exit 2 ;;
esac
HASH=${ZB_HASH:-$HASH}; PAGE=${ZB_PAGE:-$PAGE}
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
CF="-Os -fPIC -fvisibility=hidden -fno-stack-protector -fno-unwind-tables -fno-asynchronous-unwind-tables -ffreestanding -fno-builtin -w"

# 1. objects
i=0; OBJS=""
for s in $SRCS; do
  i=$((i+1)); $ZIG cc $TG $CF $XF -c "$s" -o "$T/o$i.o"; OBJS="$OBJS $T/o$i.o"
done

# 2. what the objects import, sorted into the stand-in libraries
nm -u $OBJS | awk '$1=="U"||$1=="w"{print $2}' | sort -u > "$T/undef"
if [ -z "${ZB_KEEP_UNDEF:-}" ] && grep -E '^(__stack_chk_fail|__errno_location|__clock_gettime64|__memcpy_chk|__sprintf_chk|__snprintf_chk|__fprintf_chk|__vfprintf_chk|__printf_chk|__stack_chk_guard)$' "$T/undef" >&2; then
  echo "error: an object imports a musl-only symbol (above); the guest's bionic does not have it" >&2; exit 1
fi
LIBM='^(sin|cos|tan|sinf|cosf|tanf|sqrt|sqrtf|floor|floorf|ceil|ceilf|pow|powf|fabs|fabsf|fmod|fmodf|roundf|round|lroundf|lround|exp|expf|log|logf|atan2|atan2f|atan|atanf|asin|asinf|acos|acosf)$'
LIBDL='^(dlopen|dlsym|dlclose|dlerror|dladdr|dl_iterate_phdr)$'
LIBLOG='^__android_log_'
for L in c dl m log; do : > "$T/$L.syms"; done
for L in ${LIBS:-}; do : > "$T/x_${L%%:*}.syms"; done
while read -r s; do
  case "$s" in _GLOBAL_OFFSET_TABLE_|_DYNAMIC|__bss_start|_edata|_end) continue;; esac
  placed=""
  for L in ${LIBS:-}; do
    n=${L%%:*}; list=",${L#*:},"
    case "$list" in *",$s,"*) echo "$s" >> "$T/x_$n.syms"; placed=1; break;; esac
  done
  [ -n "$placed" ] && continue
  if   echo "$s" | grep -Eq "$LIBLOG"; then echo "$s" >> "$T/log.syms"
  elif echo "$s" | grep -Eq "$LIBDL";  then echo "$s" >> "$T/dl.syms"
  elif echo "$s" | grep -Eq "$LIBM";   then echo "$s" >> "$T/m.syms"
  else echo "$s" >> "$T/c.syms"; fi
done < "$T/undef"

# 3. stand-ins: empty libraries whose symbols carry the LIBC tag (the tag the NDK's stubs carry, which bionic's own libs define)
NEED=""
mk() { # name file
  n=$1; f=$2
  [ -s "$f" ] || return 0
  while read -r s; do printf 'void %s(void) {}\n' "$s"; done < "$f" > "$T/$n.c"
  { printf 'LIBC {\n  global:\n'; while read -r s; do printf '    %s;\n' "$s"; done < "$f"; printf '};\n'; } > "$T/$n.map"
  $ZIG cc $TG -nostdlib -shared -fPIC -fno-builtin -w -Wl,--version-script,"$T/$n.map" -Wl,-soname,lib$n.so -Wl,--build-id=none \
    -o "$T/lib$n.so" "$T/$n.c"
  NEED="$NEED $T/lib$n.so"
}
for L in c dl m log; do mk $L "$T/$L.syms"; done
for L in ${LIBS:-}; do
  n=${L%%:*}
  [ -s "$T/x_$n.syms" ] || continue
  while read -r s; do printf 'void %s(void) {}\n' "$s"; done < "$T/x_$n.syms" > "$T/x_$n.c"
  $ZIG cc $TG -nostdlib -shared -fPIC -fno-builtin -w -Wl,-soname,lib$n.so -Wl,--build-id=none -o "$T/lib$n.so" "$T/x_$n.c"
  NEED="$NEED $T/lib$n.so"
done

# 4. link: the DT_NEEDED entries are wanted even where every symbol of a library is weak, hence --no-as-needed
STRIP="-Wl,-s"; [ "${ZB_STRIP:-1}" = 0 ] && STRIP=""
mkdir -p "$(dirname "$OUT")"
$ZIG cc $TG -nostdlib -shared $CF $XF -Wl,-soname,"$SONAME" -Wl,--hash-style=$HASH -Wl,-z,norelro -Wl,--build-id=none \
  -Wl,--no-undefined -Wl,--no-as-needed -Wl,-z,max-page-size=$PAGE $STRIP -o "$OUT" $OBJS $NEED
ls -l "$OUT"
