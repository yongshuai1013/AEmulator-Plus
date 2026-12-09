#!/bin/sh
# runone.sh <out dir> <tag>: compile the version's aidl-generated code (from gen.py) with the fake runtime and AnyBinder, run the round-trip test
here=$(cd "$(dirname "$0")" && pwd); out=$1; tag=$2; d=$out/$tag; rm -rf "$d/classes"; mkdir -p "$d/classes"
javac -nowarn -source 8 -target 8 -d "$d/classes" \
  $(find "$here/fake" -name '*.java') \
  $(find "$d/gen" -name '*.java') $(find "$d/fakesrc" -name '*.java' 2>/dev/null) \
  "$here/../java/app/aemu/stub/AnyBinder.java" "$here/AnyUtil.java" "$here/BtLog.java" "$here/MarshalTest.java" 2>&1 | grep -v '^Note\|warning' | head -15
java -cp "$d/classes" app.aemu.stub.MarshalTest
