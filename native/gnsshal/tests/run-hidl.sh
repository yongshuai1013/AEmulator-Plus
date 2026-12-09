#!/bin/sh
# Host test of the HIDL GNSS service with a fake hwbinder kernel (gcc only; needs ../../radiohal/radio_binder.h).
set -e
cd "$(dirname "$0")"
gcc -O1 -g -w -fno-builtin-printf -fsanitize=undefined -fno-sanitize=alignment -fno-sanitize-recover=undefined -o /tmp/aemu_gnss_hidl_test hidl_test.c -lm
timeout 240 /tmp/aemu_gnss_hidl_test
