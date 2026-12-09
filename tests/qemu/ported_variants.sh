#!/bin/sh
# Every behaviour that used to be a binary patch of libqemu_kk* / libqemu_gb* / libqemu_arm_1.0 / libqemu_arm_pre1.0 is a switch of the
# one translator now, and off unless set. This checks both halves: off = the stock behaviour, on = what the patched build did. The expected
# values are what the old builds printed for the same programs (run once under qemu-aarch64-static, see app/.../TranslatorModes.kt).
#   GUEST_PATH_TOPDIRS     patch 0109   a file that does not exist yet under /cust is created in the tree
#   GUEST_FB_PAGES=2       guest_fb.c   yres_virtual = 2*yres, smem_len four pages, ypanstep 0, FBIOPAN_DISPLAY accepted as it is
#   GUEST_FETCH_READ_EXEC  patch 0111   code in a readable page runs (rw- and r--), a --- page still does not
#   GUEST_MMAP_BASE        patch 0110   guest stack and mmap start at 0x20000000, not 0x40000000
#   GUEST_BINDER_WAIT_EINTR guest_binder.c a guest signal interrupts the binder work wait (BR_NOOP), one SB_WAIT stays armed
#   playlogos1             guest_fb.c   32 bpp BGRA to that program only
# Usage: tests/qemu/ported_variants.sh /path/to/qemu-arm      (needs arm-linux-gnueabi-gcc and python3)
set -e
Q=${1:?path to qemu-arm}; H=$(cd "$(dirname "$0")" && pwd); D=$(mktemp -d); trap 'kill $DP 2>/dev/null; rm -rf "$D"' EXIT
arm-linux-gnueabi-gcc -static -O1 -marm -o "$D/probe" "$H/probe.c"; cp "$D/probe" "$D/playlogos1"
arm-linux-gnueabi-gcc -static -O1 -marm -o "$D/binder_probe" "$H/binder_probe.c"
run() { # mode env...  -> output of the probe in a fresh tree
  m=$1; shift; rm -rf "$D/t"; mkdir -p "$D/t/cust" "$D/t/data" "$D/t/dev/graphics" "$D/t/zz"; : > "$D/t/dev/graphics/fb0"
  env "$@" "$Q" -L "$D/t" "$D/probe" "$m" 2>&1
}
ok() { echo "$OUT" | grep -q -- "$1" || { echo "FAIL: [$2] expected: $1"; echo "$OUT" | head -40; exit 1; }; }
no() { echo "$OUT" | grep -q -- "$1" && { echo "FAIL: [$2] unexpected: $1"; exit 1; }; return 0; }

OUT=$(run path A=1);                ok 'open /cust/newfile          -> errno=2' "stock paths"; [ ! -e "$D/t/cust/newfile" ] && [ ! -e "$D/t/cust/renamed" ]
OUT=$(run path GUEST_PATH_TOPDIRS=1); ok 'open /cust/newfile          -> fd>=0' "roots on"; [ -f "$D/t/cust/renamed" ]   # created, then renamed by the probe, inside the tree
ok 'open /cust/sub/newfile      -> errno=2' "roots: a missing parent stays missing"; ok 'open /preload/newfile       -> errno=2' "roots: no such dir in the tree"
ok 'open /zz/newfile            -> fd>=0' "roots: any top-level dir"; ok 'mkdir /cust/madedir -> 0' "roots: mkdir"; ok 'rename /cust/newfile -> /cust/renamed -> 0' "roots: rename"
OUT=$(run fb A=1);                  ok 'virt=480x800' "stock fb"; ok 'GETV after: virt=800' "stock fb ignores a request for two pages"
OUT=$(run fb GUEST_FB_PAGES=2);     ok 'virt=480x1600' "2 pages"; ok 'smem_len=3072000' "2 pages smem"; ok 'ypan=0' "2 pages ypan"
ok 'PUTV(yres_virtual=2\*yres) rc=0 errno=0 -> virt=1600' "2 pages put"; ok 'PAN yoffset=1600 rc=0' "2 pages pan"; ok 'PAN yoffset=2400 rc=0' "2 pages pan any"
OUT=$(run rie A=1);                 ok 'fresh rw- page -> SIGSEGV' "stock fetch"; ok 'fresh r-- page -> SIGSEGV' "stock fetch r--"; ok 'fresh r-x page -> 42' "stock r-x"
OUT=$(run rie GUEST_FETCH_READ_EXEC=1); ok 'fresh rw- page -> 42' "fetch rw-"; ok 'fresh r-- page -> 42' "fetch r--"; ok 'fresh --- page -> SIGSEGV' "fetch ---"
OUT=$(run mm A=1);                  ok 'stack_hi=0x4' "stock base"
OUT=$(run mm GUEST_MMAP_BASE=0x20000000); ok 'stack_hi=0x2 mmap_hi=0x2' "play base"
rm -rf "$D/t"; mkdir -p "$D/t/dev/graphics"; : > "$D/t/dev/graphics/fb0"
OUT=$(cd "$D" && "$Q" -L "$D/t" ./playlogos1 fb 2>&1); ok 'bpp=32' "playlogos1 is told 32 bpp"; ok 'line=1920' "playlogos1 line length"
OUT=$(cd "$D" && "$Q" -L "$D/t" ./probe fb 2>&1);      ok 'bpp=16' "everybody else keeps 16"
# binder: a fake daemon that never has work; with the switch the signal gets through, without it the call blocks
mkdir -p "$D/b/dev"; : > "$D/b/dev/binder"
python3 "$H/fakebinderd.py" "$D/bd.sock" "$D/bd.log" & DP=$!; sleep 1
OUT=$(GUEST_BINDER=$D/bd.sock GUEST_BINDER_WAIT_EINTR=1 timeout 10 "$Q" -L "$D/b" "$D/binder_probe" 2>&1)
ok 'call0: rc=0 errno=0 read_consumed=4 first_cmd=0x720c handler_ran=1' "binder eintr"; ok 'call1: rc=0 errno=0 read_consumed=4 first_cmd=0x720c handler_ran=1' "binder eintr again"
[ "$(grep -c 'type=11' "$D/bd.log")" = 1 ] || { echo "FAIL: [binder] more than one SB_WAIT reached the daemon"; exit 1; }
OUT=$(GUEST_BINDER=$D/bd.sock timeout 6 "$Q" -L "$D/b" "$D/binder_probe" 2>&1 || true); no 'call0:' "binder without the switch must block"
echo ok
