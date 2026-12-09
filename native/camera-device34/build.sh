#!/bin/bash
# AEmulator Plus, 2026-12-05. Builds assets/engines/camera34/* from the AOSP android-9.0.0_r1 sources (see NOTICE.md).
# Needs: git, clang 18, lld, llvm (llvm-readelf), g++, bison, flex, libssl-dev, android-libbase + android-liblog (Ubuntu), network.
# Use A=/some/dir to choose the work directory. Output: $A/link/*.so, copied to the asset directory at the end.
# This script is the sequence that was run by hand (in $A) to produce the shipped files; it was not re-run from scratch as one script.
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
A=${A:-$PWD/aosp-work}; mkdir -p "$A"; cd "$A"
M=https://github.com/aosp-mirror-neo; TAG=android-9.0.0_r1
clone() { [ -d "$1" ] || { mkdir -p "$(dirname "$1")"; git clone -q --depth 1 --branch $TAG $M/$2.git "$1"; }; }
clone hardware/interfaces platform_hardware_interfaces; clone hardware/libhardware platform_hardware_libhardware
clone system/tools/hidl platform_system_tools_hidl; clone system/libhidl platform_system_libhidl
clone system/libfmq platform_system_libfmq; clone system/libhwbinder platform_system_libhwbinder
clone system/media platform_system_media; clone external/libcxx platform_external_libcxx
clone external/libcxxabi platform_external_libcxxabi
[ -d bionic ] || { git clone -q --depth 1 --filter=blob:none --sparse --branch $TAG $M/platform_bionic.git bionic
  (cd bionic && git sparse-checkout set libc/include libc/kernel libc/private); }
# libutils / libcutils / liblog / libbase headers: system/core is empty in the mirror, Ubuntu's 8.1 packages are the nearest release
if [ ! -d u81 ]; then mkdir -p u81 debs; B=https://archive.ubuntu.com/ubuntu/pool/universe/a/android-platform-system-core
  for p in android-libutils-dev android-libcutils-dev android-liblog-dev android-libbase-dev; do curl -sfO --output-dir debs "$B/${p}_8.1.0+r23-5ubuntu2_amd64.deb"; done
  curl -sfO --output-dir debs "$B/android-platform-system-core-headers_8.1.0+r23-5ubuntu2_all.deb"
  for f in debs/*.deb; do dpkg-deb -x "$f" u81; done; fi
# hidl-gen 9.0 (Ubuntu's is Android 10 and generates code the 9.0 libhidl does not have); bison 3.8 needs the %pure-parser line gone
# and the lexer's YYSTYPE / YYLTYPE spelled yy::parser::semantic_type / location_type
if [ ! -x hidlbuild/hidl-gen9 ]; then mkdir -p hidlbuild; (cd hidlbuild; H=$A/system/tools/hidl
  sed '/^%pure-parser$/d' $H/hidl-gen_y.yy > y.yy; bison -Wno-all -d -o hidl-gen_y.cpp y.yy; cp hidl-gen_y.hpp hidl-gen_y.h
  flex -o hidl-gen_l.cpp $H/hidl-gen_l.ll; sed -i 's/\bYYSTYPE\b/yy::parser::semantic_type/g; s/\bYYLTYPE\b/yy::parser::location_type/g' hidl-gen_l.cpp
  F="-std=gnu++17 -O1 -w -include cstdint -include cstring -I$H -I$H/utils/include/hidl-util -I$H/utils/include -I$H/include_hash -I$H/include_hash/hidl-hash -I. -I$A/u81/usr/include/android -I$A/u81/usr/include"
  for n in Annotation ArrayType CompoundType ConstantExpression DeathRecipientType DocComment EnumType HandleType HidlTypeAssertion Interface Location MemoryType Method NamedType PointerType FmqType RefType ScalarType Scope StringType Type TypeDef VectorType Coordinator generateCpp generateCppAdapter generateCppImpl generateJava generateVts AST main Hash; do g++ $F -c $H/$n.cpp -o $n.o; done
  for n in FQName Formatter FqInstance StringHelper; do g++ $F -c $H/utils/$n.cpp -o $n.o; done
  for n in hidl-gen_y hidl-gen_l; do g++ $F -c $n.cpp -o $n.o; done
  g++ -o hidl-gen9 *.o -L/usr/lib/x86_64-linux-gnu/android -l:libbase.so.0 -l:liblog.so.0 -lcrypto -lssl -Wl,-rpath,/usr/lib/x86_64-linux-gnu/android); fi
rm -rf gen; mkdir -p gen/inc gen/src out link/stubs link/real overlay/hidl patched
R="-r android.hardware:hardware/interfaces -r android.hidl:system/libhidl/transport"
for p in android.hardware.camera.common@1.0 android.hardware.camera.device@1.0 android.hardware.camera.device@3.2 android.hardware.camera.device@3.3 android.hardware.camera.device@3.4 android.hardware.camera.provider@2.4 android.hardware.graphics.common@1.0 android.hardware.graphics.common@1.1 android.hardware.graphics.mapper@2.0 android.hardware.graphics.allocator@2.0 android.hidl.base@1.0 android.hidl.memory@1.0 android.hidl.memory.token@1.0 android.hidl.allocator@1.0 android.hidl.manager@1.0; do hidlbuild/hidl-gen9 -p . -o gen/inc -Lc++-headers $R $p; done
hidlbuild/hidl-gen9 -p . -o gen/src -Lc++-sources $R android.hardware.camera.device@3.4
# local changes (see the .diff files here)
patch -o overlay/hidl/ConcurrentMap.h system/libhidl/transport/include/hidl/ConcurrentMap.h "$HERE/ConcurrentMap.h.diff" >/dev/null
patch -o patched/CameraProvider.cpp hardware/interfaces/camera/provider/2.4/default/CameraProvider.cpp "$HERE/CameraProvider.cpp.diff" >/dev/null
I=hardware/interfaces/camera; RES=$(clang -print-resource-dir)
cc() { src=$1; o=$2; shift 2; clang++ --target=aarch64-linux-android28 -std=gnu++14 -Os -fPIC -fno-stack-protector -fno-unwind-tables -fno-asynchronous-unwind-tables -fexceptions -fno-rtti -w \
  -nostdinc -nostdinc++ -D__ANDROID__ -D__ANDROID_API__=28 -DANDROID_STRICT -D_LIBCPP_ENABLE_CXX17_REMOVED_UNEXPECTED_FUNCTIONS \
  -isystem $A/external/libcxx/include -isystem $A/external/libcxxabi/include -isystem $RES/include -isystem $A/bionic/libc/include \
  -isystem $A/bionic/libc/kernel/uapi -isystem $A/bionic/libc/kernel/uapi/asm-arm64 -isystem $A/bionic/libc/kernel/android/uapi \
  -I$A/overlay -I$A/gen/inc -I$A/system/libhidl/base/include -I$A/system/libhidl/transport/include -I$A/system/libfmq/include -I$A/system/libhwbinder/include \
  -I$A/system/media/camera/include -I$A/system/media/private/camera/include -I$A/hardware/libhardware/include \
  -I$A/u81/usr/include/android -I$A/u81/usr/include/android/system -I$A/u81/usr/include \
  -I$A/$I/device/3.4/default/include/device_v3_4_impl -I$A/$I/device/3.4/default -I$A/$I/common/1.0/default/include \
  -I$A/$I/device/3.3/default -I$A/$I/device/3.2/default -I$A/$I/provider/2.4/default -I$A/$I/device/1.0/default "$@" -c $src -o $o; }
for f in $I/device/3.2/default/{CameraDevice,CameraDeviceSession,convert}.cpp $I/device/3.3/default/{CameraDevice,CameraDeviceSession,convert}.cpp \
         $I/device/3.4/default/{CameraDevice,CameraDeviceSession,convert}.cpp $I/common/1.0/default/{CameraModule,CameraMetadata,VendorTagDescriptor,HandleImporter}.cpp; do
  cc $f out/$(echo $f | sed 's|/|_|g').o; done
cc patched/CameraProvider.cpp out/provider.o
for f in gen/src/android/hardware/camera/device/3.4/*.cpp; do cc $f out/gen_$(basename $f .cpp).o; done
# link: the libraries of the engine trees (n64-34-own's VNDK set) stand in for the guest's, stubs for the firmware's libc & co.
cd link; E=$HERE/../../app/src/main/assets/engines; V=$E/n64-34-own
for f in $V/vendor#lib64#aemu-vndk#*.so; do b=$(basename "$f"); cp "$f" "real/${b#vendor#lib64#aemu-vndk#}"; done
cp "$E/n64-34/vendor#lib64#camera.device@1.0-impl.so" real/
echo 'void __stub(void){}' > s.c
for l in libc.so libm.so libdl.so liblog.so libsync.so; do clang --target=aarch64-linux-android28 -nostdlib -shared -fuse-ld=lld -Wl,-soname,$l -o stubs/$l s.c; done
L="clang --target=aarch64-linux-android28 -nostdlib -shared -fuse-ld=lld -Wl,-z,norelro -Wl,-z,max-page-size=16384 -Wl,--build-id=none -Wl,--no-as-needed -Wl,-s"
O=../out; H="$O/hardware_interfaces_camera_common_*.o"
C="-Lreal -Lstubs -L. -l:libhidlbase.so -l:libhidltransport.so -l:libutils.so -l:libcutils.so -l:liblog.so -l:libhardware.so -l:libcamera_metadata.so -l:libfmq.so -l:android.hardware.graphics.mapper@2.0.so -l:android.hardware.camera.provider@2.4.so -l:android.hardware.camera.common@1.0.so -l:libc++.so -l:libc.so -l:libm.so -l:libdl.so"
$L -Wl,-soname,android.hardware.camera.device@3.4.so -o android.hardware.camera.device@3.4.so $O/gen_*.o -Lreal -Lstubs -l:libhidlbase.so -l:libhidltransport.so -l:libhwbinder.so -l:libutils.so -l:libcutils.so -l:liblog.so -l:android.hardware.camera.common@1.0.so -l:android.hardware.camera.device@3.2.so -l:android.hardware.camera.device@3.3.so -l:android.hardware.graphics.common@1.0.so -l:libc++.so -l:libc.so -l:libm.so -l:libdl.so
$L -Wl,-soname,camera.device@3.2-impl.so -o camera.device@3.2-impl.so $O/hardware_interfaces_camera_device_3.2_*.o $H -l:android.hardware.camera.device@3.2.so $C
$L -Wl,-soname,camera.device@3.3-impl.so -o camera.device@3.3-impl.so $O/hardware_interfaces_camera_device_3.3_*.o $H ./camera.device@3.2-impl.so -l:android.hardware.camera.device@3.2.so -l:android.hardware.camera.device@3.3.so $C
$L -Wl,-soname,camera.device@3.4-impl.so -o camera.device@3.4-impl.so $O/hardware_interfaces_camera_device_3.4_*.o $H ./camera.device@3.2-impl.so ./camera.device@3.3-impl.so -l:android.hardware.camera.device@3.2.so -l:android.hardware.camera.device@3.3.so ./android.hardware.camera.device@3.4.so $C
$L -Wl,-soname,android.hardware.camera.provider@2.4-impl.so -o android.hardware.camera.provider@2.4-impl.so $O/provider.o $H ./camera.device@3.2-impl.so ./camera.device@3.3-impl.so ./camera.device@3.4-impl.so ./android.hardware.camera.device@3.4.so -l:camera.device@1.0-impl.so -l:android.hardware.camera.device@1.0.so -l:android.hardware.camera.device@3.2.so -l:android.hardware.camera.device@3.3.so -l:android.hidl.allocator@1.0.so -l:android.hidl.memory@1.0.so $C
cp "$HERE/check-symbols.sh" chk.sh; chmod +x chk.sh
for f in camera.device@3.2-impl.so camera.device@3.3-impl.so camera.device@3.4-impl.so android.hardware.camera.provider@2.4-impl.so android.hardware.camera.device@3.4.so; do
  echo "== $f: undefined symbols nobody defines (libc/liblog/libsync ones are the firmware's)"; ./chk.sh $f | grep -v -E '^(mem|str|pthread_|__|property_|sync_|close$|dup$|dprintf|snprintf)' || true; done
D=$E/camera34
cp camera.device@3.2-impl.so "$D/vendor#lib64#camera.device@3.2-impl.so"; cp camera.device@3.3-impl.so "$D/vendor#lib64#camera.device@3.3-impl.so"
cp camera.device@3.4-impl.so "$D/vendor#lib64#camera.device@3.4-impl.so"; cp android.hardware.camera.device@3.4.so "$D/vendor#lib64#android.hardware.camera.device@3.4.so"
cp android.hardware.camera.provider@2.4-impl.so "$D/vendor#lib64#hw#android.hardware.camera.provider@2.4-impl.so"
