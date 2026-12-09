#!/bin/sh
# chk.sh lib.so : undefined symbols not defined in any shipped lib / sibling
f=$1
llvm-readelf --dyn-syms -W $f | awk '$7=="UND" && $8!="" {print $8}' | sed 's/@.*//' | sort -u > /tmp/und.$$
for l in real/*.so ./*.so; do llvm-readelf --dyn-syms -W $l | awk '$7!="UND" && $8!="" {print $8}' | sed 's/@.*//'; done | sort -u > /tmp/def.$$
comm -23 /tmp/und.$$ /tmp/def.$$
