#!/bin/sh
# sh kfeat_test.sh   (pip install ziglang; qemu-aarch64 or an arm64 machine): kfeat.h probes, cache, ashmem mask, release floor
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
ZIG=${ZIG:-python3 -m ziglang}
RUN=${RUN:-qemu-aarch64}
T=$(mktemp -d)
$ZIG cc --target=aarch64-linux-musl -O1 -static -nostdlib -ffreestanding -fno-builtin -fno-stack-protector -fno-pic -no-pie -w \
  -I"$HERE/.." -o "$T/t" "$HERE/../37/start.S" "$HERE/kfeat_test.c"
$RUN "$T/t"; rc=$?
rm -rf "$T" /tmp/kfeat-t[0-9]*
exit $rc
