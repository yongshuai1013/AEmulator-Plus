#!/bin/sh
# Host test of the AIDL GNSS service (gcc only).
set -e
cd "$(dirname "$0")"
gcc -O1 -g -Wall -Wextra -Wno-unused-function -Wno-unused-parameter -Wno-unused-variable -fsanitize=address,undefined -fno-sanitize-recover=undefined -o /tmp/aemu_gnss_aidl_test aidl_test.c -lpthread -lm
ASAN_OPTIONS=detect_leaks=0 timeout 180 /tmp/aemu_gnss_aidl_test
