#!/bin/sh
# The three sources without their #include lines (host.h stands in for the drivers), then the test.
set -e
cd "$(dirname "$0")"; G=$(mktemp -d); trap 'rm -rf "$G"' EXIT
for f in k10_aprs_rx k10_audio k10_aprs; do sed '/^#include/d' ../../App/app/$f.c > "$G/$f.c"; done
# the characters of App/k10_lang.c; the glyph widths come from test.c
sed -n '/^static uint8_t lead/,/^void K10_LANG_Trim/p' ../../App/k10_lang.c | sed '$d' > "$G/lang_chars.c"
build() { cc -std=gnu11 -O1 -g -w -fsanitize=address,undefined -DENABLE_K10 $2 -I. -I"$G" -I../../App test.c -lm -o "$G/$1"; "$G/$1" > "$G/$1.out" 2>&1; }
build lang -DENABLE_K10_LANG & L=$!
R=0; build plain || R=1
wait $L || R=1
cat "$G/plain.out"; echo "---- with ENABLE_K10_LANG"; cat "$G/lang.out"; exit $R
