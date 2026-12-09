#!/bin/sh
# Host test of camera_aidl_service.c: builds AOSP's libcamera_metadata (needs a checkout of LineageOS/android_system_media,
# lineage-24.0, dirs camera + private/camera: SM=/path) and runs tests/host_test.c under ASan/UBSan.
set -e
cd "$(dirname "$0")"
SM=${SM:-/home/claude/sm}
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
gcc -shared -fPIC -O1 -w -include stddef.h -Istubinc -I$SM/camera/include -I$SM/camera/src -I$SM/private/camera/include \
    -o "$T/libcamera_metadata.so" $SM/camera/src/camera_metadata.c stubinc/errlog.c
gcc -g -O1 -fsanitize=address,undefined -fno-omit-frame-pointer -Wall -Wno-unused-function -Wno-unused-variable \
    -DCAMERA_SOCKET='"/tmp/aemu_camera_test.sock"' -o "$T/host_test" host_test.c -ldl -lpthread
ASAN_OPTIONS=detect_leaks=0:handle_abort=1 LD_LIBRARY_PATH="$T" "$T/host_test"
ASAN_OPTIONS=detect_leaks=0:handle_abort=1 AEMU_TEST_LEGACY=1 LD_LIBRARY_PATH="$T" "$T/host_test"
