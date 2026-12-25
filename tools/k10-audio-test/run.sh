#!/bin/sh
# The three sources without their #include lines (host.h stands in for the drivers), then the test.
set -e
cd "$(dirname "$0")"; G=$(mktemp -d); trap 'rm -rf "$G"' EXIT
for f in k10_aprs_rx k10_audio k10_aprs; do sed '/^#include/d' ../../App/app/$f.c > "$G/$f.c"; done
cc -std=gnu11 -O1 -g -w -fsanitize=address,undefined -DENABLE_K10 -I. -I"$G" -I../../App test.c -lm -o "$G/test"
"$G/test"
