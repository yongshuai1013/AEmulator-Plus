#!/bin/sh
# Rebuilds src/main/assets/engines/kk/aemu-bt-any.jar: the guest Bluetooth service for Android 4.1-7.1 (API 16-25),
# written against no version's AIDL (it reads the guest framework's own interface classes at run time; see AnyBinder).
# Needs: JDK 8+ (javac), dalvik-exchange (apt) or a Build Tools `dx`, and any android.jar from API 19 or newer.
#   ANDROID_JAR=/path/to/platforms/android-19/android.jar ./build.sh
# It reuses BtHost, BtSpp and BtLog from ../guest-bt (the host link and the RFCOMM plumbing do not depend on the version).
set -e
here=$(cd "$(dirname "$0")" && pwd)
: "${ANDROID_JAR:?set ANDROID_JAR to an android.jar (API 19 or newer)}"
DX=${DX:-$(command -v dalvik-exchange || command -v dx)}
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes" "$work/dex"
shared="$here/../guest-bt/java/app/aemu/stub"
javac --release 8 -nowarn -Xlint:-options -cp "$ANDROID_JAR" -d "$work/classes" \
    $(find "$here/java" -name '*.java') "$shared/BtHost.java" "$shared/BtSpp.java" "$shared/BtLog.java"
"$DX" --dex --min-sdk-version=16 --output="$work/dex/classes.dex" "$work/classes"
out="$here/../src/main/assets/engines/kk/aemu-bt-any.jar"
(cd "$work/dex" && rm -f "$out" && zip -q -X "$out" classes.dex)
echo "wrote $out"
