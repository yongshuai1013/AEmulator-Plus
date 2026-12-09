#!/bin/sh
# Host test of the legacy GPS HAL (gcc only).
set -e
cd "$(dirname "$0")"
gcc -O1 -g -Wall -Wextra -Wno-unused-function -Wno-unused-parameter -fsanitize=address,undefined -fno-sanitize-recover=undefined -o /tmp/aemu_gps_hal_test hal_test.c -lpthread -lm
ASAN_OPTIONS=detect_leaks=0 timeout 120 /tmp/aemu_gps_hal_test
