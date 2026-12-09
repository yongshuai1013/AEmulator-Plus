#!/usr/bin/env python3
"""Fetches the AOSP 2.3.7 headers camera_hal_gb.cpp builds against into ./aosp23 (not shipped: Apache-2.0 sources, fetched on demand)."""
import re, os, sys, urllib.request
# usage: fetch-headers.py [tag [dir]]   android-2.3.7_r1 -> aosp23 (default), android-2.2.3_r2 -> aosp22, android-2.1_r2 -> aosp21
BR = sys.argv[1] if len(sys.argv) > 1 else "android-2.3.7_r1"
# Android 1.x: the AOSP mirror has no tag before 1.6, so the headers come from the history of CyanogenMod's fork of frameworks/base (it keeps
# AOSP's full history back to the Initial Contribution = Android 1.0). cm1.0: Initial Contribution (API 1); cm1.1: the January 2009 drop that added
# previewEnabled; cm1.5: the March 2009 state = Android 1.5 and 1.6 (callbacks with timestamps, overlay, getRawHeap, recording).
CM = {"cm1.0": "54b6cfa9a9e5b861a9930af873580d6dc20f773c", "cm1.1": "b798689749c64baba81f02e10cf2157c747d6b46", "cm1.5": "9066cfe9886ac131c34d59ed0e2d287b0e3c0087"}
ROOTS = [("platform_frameworks_base", "include"), ("platform_frameworks_base", "native/include"), ("platform_system_core", "include"), ("platform_hardware_libhardware", "include")]
PRE = ("android", "utils", "binder", "camera", "ui", "cutils", "hardware", "system", "pixelflinger", "surfaceflinger", "gui", "media")
out = os.path.join(os.path.dirname(os.path.abspath(__file__)), sys.argv[2] if len(sys.argv) > 2 else "aosp23")
seen = set()
def get(repo, path):
    # (the 3.x tags of system/core and libhardware are not in the mirror: their headers (cutils, hardware) are the 2.3.7 ones)
    if BR in CM and repo == "platform_frameworks_base":
        try: return urllib.request.urlopen(f"https://raw.githubusercontent.com/CyanogenMod/android_frameworks_base/{CM[BR]}/{path}", timeout=30).read().decode("utf8", "replace")
        except Exception: return None
    for tag in ("android-2.3.7_r1" if BR in CM else BR, "android-2.3.7_r1"):
        try: return urllib.request.urlopen(f"https://raw.githubusercontent.com/aosp-mirror/{repo}/{tag}/{path}", timeout=30).read().decode("utf8", "replace")
        except Exception: pass
    return None
def fetch(inc):
    if inc in seen: return
    seen.add(inc)
    for repo, r in ROOTS:
        t = get(repo, f"{r}/{inc}")
        if t is None: continue
        os.makedirs(os.path.dirname(os.path.join(out, inc)), exist_ok=True)
        open(os.path.join(out, inc), "w").write(t)
        for m in re.finditer(r'#include\s+[<"]([^>"]+)[>"]', t):
            i = m.group(1)
            if "/" in i and i.split("/")[0] in PRE: fetch(i)
        return
CMOLD = BR in CM
EARLY = BR.startswith(("android-2.0", "android-2.1", "android-1.")) or CMOLD   # Eclair and older keep these in include/ui
if CMOLD:   # 1.x: utils/ has IMemory, MemoryBase, MemoryHeapBase (libutils; no libbinder yet)
    for h in ("ui/CameraParameters.h", "ui/CameraHardwareInterface.h", "utils/IMemory.h", "utils/MemoryBase.h", "utils/MemoryHeapBase.h",
              "utils/RefBase.h", "utils/String8.h", "utils/String16.h", "utils/Vector.h"): fetch(h)
else:
  for h in ((("ui/Camera.h", "ui/CameraParameters.h", "ui/CameraHardwareInterface.h") if EARLY else ("camera/Camera.h", "camera/CameraParameters.h", "camera/CameraHardwareInterface.h")) + ("binder/IMemory.h", "binder/MemoryBase.h", "binder/MemoryHeapBase.h",
          "utils/RefBase.h", "utils/String8.h", "utils/String16.h", "utils/Vector.h")):
    fetch(h)
# the guest's bionic has "long" for ssize_t, the toolchain's libc "int": the symbol MemoryBase(sp<IMemoryHeap>, ssize_t, size_t) must be _ZN..EElj
p = os.path.join(out, "utils/MemoryBase.h" if CMOLD else "binder/MemoryBase.h")
t = open(p).read().replace("ssize_t offset", "long offset")
open(p, "w").write(t)
print("fetched", len(seen), "headers into", out)
