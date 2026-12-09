#!/bin/bash
# The Vulkan bridge on a desktop, end to end: shaders -> SPIR-V (glslang), host.c as a program (hostmain), the guest driver as a
# shared library, tests/e2e.c as the application. The machine's Vulkan does the drawing (Mesa's lavapipe in CI: sudo apt-get
# install glslang-tools mesa-vulkan-drivers libvulkan-dev).
#   bash run-desktop.sh [--asan] [--m32]
#                                      --asan: host and driver built with AddressSanitizer + UBSan (the host is the part that
#                                      reads what an untrusted guest sends)
#                                      --m32 (added 2026-12-03): the guest driver and the application are built as 32-bit programs (gcc -m32:
#                                      apt-get install gcc-multilib), the host stays 64-bit: a 32-bit guest (armeabi-v7a / x86) talking to
#                                      the 64-bit host. Not together with --asan.
# Environment: CC (gcc), GLSLANG (glslangValidator), VK_ICD_FILENAMES (set to lavapipe when it is installed and nothing else is)
set -eu
cd "$(dirname "$0")/.."
CC=${CC:-gcc}
GLSLANG=${GLSLANG:-glslangValidator}
SAN=; M32=
for a in "$@"; do case "$a" in
    --asan) SAN="-fsanitize=address,undefined -fno-sanitize-recover=undefined -fno-omit-frame-pointer";;
    --m32) M32=-m32;;
esac; done
[ -z "$SAN" ] || [ -z "$M32" ] || { echo "--asan and --m32 do not go together (no 32-bit sanitizer runtime)"; exit 1; }
OUT=$(mktemp -d); trap 'kill $HOST_PID 2>/dev/null || true; rm -rf "$OUT"' EXIT
SOCK="$OUT/aemu_vk"
HOST_PID=

if [ -z "${VK_ICD_FILENAMES:-}" ] && [ -f /usr/share/vulkan/icd.d/lvp_icd.json ]; then export VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/lvp_icd.json; fi
export LVP_POISON_MEMORY=${LVP_POISON_MEMORY:-}

echo "== shaders"
$GLSLANG -V --quiet -S comp -o "$OUT/compute.spv" tests/compute.comp
$GLSLANG -V --quiet -S comp -o "$OUT/ycbcr.spv" tests/ycbcr.comp
$GLSLANG -V --quiet -S vert -o "$OUT/tri.vert.spv" tests/tri.vert
$GLSLANG -V --quiet -S frag -o "$OUT/tri.frag.spv" tests/tri.frag

echo "== build"
CFLAGS="-std=gnu11 -O1 -g -Wall -Wextra -Wno-unused-function -Wno-unused-parameter -Wno-missing-field-initializers $SAN"
$CC $CFLAGS -DAEMU_VK_SOCKET="\"$SOCK\"" -o "$OUT/hostmain" tests/hostmain.c -ldl -lpthread
$CC $M32 $CFLAGS -shared -fPIC -fvisibility=hidden -DAEMU_VK_ENV_SOCKET -DAEMU_VK_SOCKET="\"$SOCK\"" -DAEMU_GL_SOCKET="\"$OUT/aemu_gl\"" -o "$OUT/libvulkan_aemu.so" guest.c -lpthread
$CC $M32 -std=gnu11 -O1 -g -Wall -Wextra -Wno-missing-field-initializers $SAN -o "$OUT/e2e" tests/e2e.c -ldl -lpthread
$CC -std=gnu11 -O1 -g -Wall -Wextra -Wno-unused-function -Wno-unused-parameter -Wno-missing-field-initializers $SAN -DAEMU_VK_SOCKET="\"$SOCK\"" -o "$OUT/robust" tests/robust.c

start_host() {
    rm -f "$SOCK"                                  # (the last host's socket file would pass the wait below before this one listens)
    "$OUT/hostmain" "$SOCK" 2>"$OUT/host.log" &
    HOST_PID=$!
    for i in $(seq 100); do [ -S "$SOCK" ] && return 0; kill -0 $HOST_PID 2>/dev/null || { cat "$OUT/host.log"; echo "the host died"; exit 1; }; sleep 0.05; done
    echo "the host does not listen"; exit 1
}
host_alive() { kill -0 $HOST_PID 2>/dev/null || { echo "THE HOST DIED"; cat "$OUT/host.log"; exit 1; }; }
export AEMU_VK_SOCKET="$SOCK"
run_e2e() { "$OUT/e2e" "$OUT/libvulkan_aemu.so" "$OUT" "$@" 2>&1 | grep -v "^aemu-vk: pNext" ; test "${PIPESTATUS[0]}" = 0; }

start_host
echo "== e2e"
run_e2e
echo "== e2e again, same host (a second connection after the first one is gone)"
run_e2e
host_alive
echo "== e2e: a client that vanishes without cleaning up, then a normal one"
run_e2e --abandon
sleep 0.3
host_alive
run_e2e
echo "== e2e: 4 threads, 4 devices"
run_e2e --threads 4
host_alive
echo "== identity: a host that shows another GPU (the SoC's), seen through Properties and Properties2"
kill $HOST_PID; wait $HOST_PID 2>/dev/null || true; HOST_PID=
SOCK_SAVE=$SOCK; SOCK="$OUT/aemu_vk_id"; export AEMU_VK_SOCKET="$SOCK"
export AEMU_VK_FAKE_ID="5143:43050a01:80000001:1:Adreno (TM) 740"; start_host
run_e2e --identity "5143:43050a01:80000001:1:Adreno (TM) 740"
host_alive
kill $HOST_PID; wait $HOST_PID 2>/dev/null || true; HOST_PID=
LONG=$(printf 'X%.0s' $(seq 300))
export AEMU_VK_FAKE_ID="144d:0:1:3:$LONG"; start_host
run_e2e --identity "144d:0:1:3:$LONG"
host_alive
kill $HOST_PID; wait $HOST_PID 2>/dev/null || true; HOST_PID=
unset AEMU_VK_FAKE_ID; SOCK=$SOCK_SAVE; export AEMU_VK_SOCKET="$SOCK"; start_host
echo "== robustness: garbage on the wire"
"$OUT/robust" "$SOCK"
host_alive
run_e2e
host_alive
kill $HOST_PID; wait $HOST_PID 2>/dev/null || true; HOST_PID=
echo "== shared memory: the host imports the guest's pages (VK_EXT_external_memory_host)"
AEMU_VK_TRACE_SHARE=1 start_host
run_e2e
run_e2e --threads 4
host_alive
N=$(grep -c "^.*shared memory [0-9]* bytes" "$OUT/host.log" || true)
kill $HOST_PID; wait $HOST_PID 2>/dev/null || true; HOST_PID=
if [ "$N" -gt 0 ]; then echo "shared allocations: $N"; else
    if [ -n "${REQUIRE_SHARED:-}" ]; then echo "FAIL: no allocation was shared"; exit 1; fi
    echo "SKIP: this Vulkan cannot import host pointers, every allocation took the copy scheme"; fi
echo "== shared memory, fallback: the host makes the memory and hands the guest its descriptor (AEMU_VK_AHB=1; desktop stand-in AEMU_VK_AHB_FAKE=1 for the AHardwareBuffer)"
AEMU_VK_AHB=1 AEMU_VK_AHB_FAKE=1 AEMU_VK_TRACE_SHARE=1 start_host
run_e2e
run_e2e --threads 4
host_alive
N=$(grep -c "ahb shared memory" "$OUT/host.log" || true)
kill $HOST_PID; wait $HOST_PID 2>/dev/null || true; HOST_PID=
if [ "$N" -gt 0 ]; then echo "allocations made by the host: $N"; else
    if [ -n "${REQUIRE_SHARED:-}" ]; then echo "FAIL: the host made no allocation"; exit 1; fi
    echo "SKIP: this Vulkan cannot import host pointers, the stand-in could not run"; fi
echo "== the fallback is not used when the guest does not ask for it / AEMU_VK_NOAHB: copy scheme or plain import as before"
AEMU_VK_AHB=1 AEMU_VK_AHB_FAKE=1 AEMU_VK_NOAHB=1 AEMU_VK_TRACE_SHARE=1 start_host
run_e2e
host_alive
N=$(grep -c "ahb shared memory" "$OUT/host.log" || true)
kill $HOST_PID; wait $HOST_PID 2>/dev/null || true; HOST_PID=
[ "$N" = 0 ] || { echo "FAIL: $N allocations came from the fallback with AEMU_VK_NOAHB"; exit 1; }
echo "== the copy scheme still works (AEMU_VK_NOSHARE: the host offers no shared memory)"
AEMU_VK_NOSHARE=1 AEMU_VK_NOYCBCR=1 AEMU_VK_TRACE_SHARE=1 start_host
AEMU_VK_NOSHARE=1 AEMU_VK_NOYCBCR=1 run_e2e
host_alive
N=$(grep -c "shared memory [0-9]* bytes" "$OUT/host.log" || true)
kill $HOST_PID; wait $HOST_PID 2>/dev/null || true; HOST_PID=
[ "$N" = 0 ] || { echo "FAIL: $N allocations were shared with NOSHARE"; exit 1; }
echo "ALL PASS"
