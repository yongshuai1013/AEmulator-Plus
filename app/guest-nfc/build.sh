#!/bin/sh
# Rebuilds src/main/assets/engines/kk/aemu-nfc.jar: the guest "nfc" service for Android 4.4 - 13.
# INfcAdapter / INfcTag differ between releases (methods were added, never reordered). The service implements the union of them
# without @Override, and at run time it extends the *guest's own* INfcAdapter.Stub / INfcTag.Stub, so one jar fits every release.
# To prove that, the sources are compiled against each release family's interface; a family whose interface this code does not
# fully implement fails the build. (The dex of every family is identical: the interface classes are not packaged.)
#   19  Android 4.4 - 4.4W        24  Android 7.0 - 7.1        29  Android 10 - 11        33  Android 13
#   21  Android 5.0 - 6.0         26  Android 8.0 - 9          31  Android 12 - 12L
# Needs: JDK 8+ (javac), the `aidl` tool (apt: aidl), dalvik-exchange (apt) or a Build Tools d8, and an android.jar for each family:
#   ANDROID_JARS=/dir  ./build.sh [family ...]       (/dir/android-<family>.jar; the API-19 jar can stand in for none: each family
#                                                     is compiled against its own public API)
# The AIDL files are AOSP frameworks/base core/java/android/nfc at the tags listed in aidl/SOURCES.txt (Apache-2.0).
# Hidden parcelables (TransceiveResult, TechListParcel, BeamShareData) are compile-time stubs in stubs/ and are not packaged.
set -e
here=$(cd "$(dirname "$0")" && pwd)
: "${ANDROID_JARS:?set ANDROID_JARS to a directory holding android-<family>.jar files}"
DX=${DX:-$(command -v dalvik-exchange || command -v dx || true)}
families=${*:-19 21 24 26 29 31 33}
rm -f "$here/../src/main/assets/engines/kk/aemu-nfc.jar"
for fam in $families; do
    jar="$ANDROID_JARS/android-$fam.jar"
    [ -f "$jar" ] || { echo "missing $jar" >&2; exit 1; }
    work=$(mktemp -d)
    mkdir -p "$work/gen" "$work/classes" "$work/dex"
    for f in "$here"/aidl/$fam/android/nfc/I*.aidl; do
        aidl -I"$here/aidl/$fam" -I"$here/aidl/common" -o"$work/gen" "$f"
    done
    for f in "$here"/aidl/common/android/nfc/I*.aidl; do
        # placeholders only for interfaces this release does not ship an AIDL of; they are compile-time only
        n=$(basename "$f")
        [ -f "$here/aidl/$fam/android/nfc/$n" ] || aidl -I"$here/aidl/$fam" -I"$here/aidl/common" -o"$work/gen" "$f"
    done
    javac -encoding UTF-8 --release 8 -nowarn -Xlint:-options -cp "$jar" -sourcepath "$work/gen" -d "$work/classes" \
        $(find "$here/java" "$here/stubs" -name '*.java')
    # only our own classes go into the jar; android.* comes from the guest framework
    find "$work/classes" -path '*/android' -prune -exec rm -rf {} + 2>/dev/null || true
    if [ -n "${D8_JAR:-}" ]; then
        (cd "$work/classes" && java -cp "$D8_JAR" com.android.tools.r8.D8 --min-api 19 --lib "$jar" --output "$work/dex" $(find . -name "*.class"))
    else
        "$DX" --dex --min-sdk-version=19 --output="$work/dex/classes.dex" "$work/classes"
    fi
    out="$here/../src/main/assets/engines/kk/aemu-nfc.jar"
    (cd "$work/dex" && touch -t 202601010000 classes.dex && rm -f "$out.new" && zip -q -X "$out.new" classes.dex)
    if [ -f "$out" ] && ! cmp -s "$out.new" "$out"; then echo "family $fam produced a different dex than the first one" >&2; exit 1; fi
    mv "$out.new" "$out"
    rm -rf "$work"
    echo "family $fam compiles"
done
echo "wrote $out"
