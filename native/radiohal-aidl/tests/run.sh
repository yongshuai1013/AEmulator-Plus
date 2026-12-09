#!/bin/sh
# Host test of the AIDL radio HAL: needs gcc, python3 and the AIDL tree from ../fetch-aidl.sh (default ../aidl-src).
set -e
cd "$(dirname "$0")"
AIDL=${1:-../aidl-src}
[ -d "$AIDL" ] || sh ../fetch-aidl.sh "$AIDL"
gcc -O1 -g -Wall -Wno-unused-function -Wno-unused-variable -fsanitize=address,undefined -fno-sanitize-recover=undefined -o /tmp/aemu_radio_host_test host_test.c
ASAN_OPTIONS=detect_leaks=0 /tmp/aemu_radio_host_test /tmp/aemu_radio_trace.txt up.conf down.conf
python3 verify.py "$AIDL" /tmp/aemu_radio_trace.txt
# dual SIM: the first instance's file says slots=2 (second card in sim2= / ef_iccid2=)
ASAN_OPTIONS=detect_leaks=0 /tmp/aemu_radio_host_test /tmp/aemu_radio_trace2.txt up2.conf down.conf > /dev/null
SLOTS=2 python3 verify.py "$AIDL" /tmp/aemu_radio_trace2.txt
