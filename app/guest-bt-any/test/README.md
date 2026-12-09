# Checking the generic client without a device

`AnyBinder` has to read and write the same parcels as the aidl-generated code of every Android version. These scripts check that on a JVM:

1. `AOSP_DIR=<dir> python3 gen.py <out> <aosp tags...>`: takes `IBluetooth`, `IBluetoothManager` and the callback interfaces of each AOSP tag
   (fetch them from aosp-mirror/platform_frameworks_base, `core/java/android/bluetooth/*.aidl`) and runs the `aidl` tool on them.
2. `runone.sh <out> <tag>`: compiles that generated Proxy/Stub with a small fake `android.os` (`fake/`) and `AnyBinder`, then
   `MarshalTest` calls every method of both interfaces through the real Proxy, checks arguments, results and the defaults.
3. `BroadcastArgsTest` checks the `IActivityManager.broadcastIntent` argument builder against each version's signature.

Run so far: Android 4.1.2, 4.2.2, 4.3, 4.4w, 5.0, 5.1.1, 6.0.1, 7.0.0 and 7.1.2 all pass. What this does NOT cover: a real
guest (real Parcel, real ServiceManager, ActivityManager, vendor frameworks that differ from AOSP).
