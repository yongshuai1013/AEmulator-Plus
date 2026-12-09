#!/bin/sh
# Builds the HIDL and AIDL GNSS services for arm64 and x86_64, no NDK: sh build-services-zig.sh
# (the HIDL one includes ../radiohal/radio_binder.h). The libraries the programs need are stubs that only carry names and sonames;
# the guest's own libc, liblog and libbinder_ndk resolve them at run time.
set -e
ZIG=${ZIG:-zig}
command -v "$ZIG" >/dev/null 2>&1 || ZIG="python3 -m ziglang"
cd "$(dirname "$0")"
A=../../app/src/main/assets/engines
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
LIBC_FUNCS="memcpy memset memcmp strlen strncmp snprintf open close read send ioctl mmap usleep poll socket connect fcntl clock_gettime _exit __libc_init"
NDK_FUNCS="AIBinder_Class_define AIBinder_new AIBinder_markVintfStability AIBinder_associateClass AIBinder_prepareTransaction AIBinder_transact AIBinder_decStrong AIBinder_DeathRecipient_new AIBinder_linkToDeath AServiceManager_addService ABinderProcess_setupPolling ABinderProcess_handlePolledCommands AParcel_delete AParcel_setDataPosition AParcel_getDataPosition AParcel_writeInt32 AParcel_writeInt64 AParcel_writeFloat AParcel_writeDouble AParcel_writeString AParcel_writeStrongBinder AParcel_writeStatusHeader AParcel_readInt32 AParcel_readStrongBinder AStatus_newOk AStatus_fromExceptionCode AStatus_delete"

stub() {   # target name symbols...
  tgt=$1; n=$2; shift 2
  for f in "$@"; do echo "void $f(void) { for (;;) {} }"; done > "$T/${n}_stub.c"
  $ZIG cc -target "$tgt" -w -fno-builtin -fno-sanitize=undefined -nostdlib -shared -fPIC -Wl,-soname,lib$n.so -Wl,--build-id=none \
      -o "$T/$tgt-lib$n.so" "$T/${n}_stub.c"
}
build() {  # target outdir src binary libs...
  tgt=$1; dir=$2; src=$3; bin=$4; shift 4
  mkdir -p "$A/$dir"
  out="$A/$dir/vendor#bin#hw#$bin"
  $ZIG cc -target "$tgt" -O2 -fPIE -fno-sanitize=undefined -ffreestanding -nostdlib -fno-stack-protector -fno-unwind-tables \
    -fno-asynchronous-unwind-tables -Wall -Wextra -Wno-unused-parameter -Wno-unused-function -pie \
    -Wl,--dynamic-linker=/system/bin/linker64 -Wl,--build-id=none -Wl,--hash-style=both -Wl,-z,now -Wl,-z,relro \
    -Wl,-z,max-page-size=16384 -Wl,--gc-sections -Wl,-e,_start -Wl,-s -o "$out" "$src" "$@"
  echo "built $out ($(wc -c < "$out") bytes)"
}
for t in aarch64-linux-android:gnss-hal x86_64-linux-android:gnss-hal-x86_64; do
  tgt=${t%%:*}; dir=${t##*:}
  stub $tgt c $LIBC_FUNCS
  echo "void __android_log_print(void) {} void __system_property_get(void) {}" > "$T/log_stub.c"
  $ZIG cc -target "$tgt" -w -fno-builtin -fno-sanitize=undefined -nostdlib -shared -fPIC -Wl,-soname,liblog.so -Wl,--build-id=none -o "$T/$tgt-liblog.so" "$T/log_stub.c"
  stub $tgt binder_ndk $NDK_FUNCS
  build $tgt $dir gnss_aidl_service.c android.hardware.gnss-service.aemu "$T/$tgt-libbinder_ndk.so" "$T/$tgt-liblog.so" "$T/$tgt-libc.so"
  build $tgt $dir gnss_hidl_service.c android.hardware.gnss@2.1-service.aemu "$T/$tgt-liblog.so" "$T/$tgt-libc.so"
done
