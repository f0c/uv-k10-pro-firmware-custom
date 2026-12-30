#!/usr/bin/env bash
# Build the SW Radio overlay app (UV-K10 Pro Si4732). Invoked by
# ../../../compile-app.sh (APP_TARGET=k10) inside the uvk1-uvk5v3 image.
set -euo pipefail

APP="$(basename "$PWD")"
APP_NAME="SW Radio"
APP_VER="2.6"
APP_API_MIN=5
APP_VMA=${APP_VMA:-0x20000280}
OUT="${APP_NAME// /}"

CC=/opt/toolchain/bin/arm-none-eabi-gcc
OBJCOPY=/opt/toolchain/bin/arm-none-eabi-objcopy
command -v arm-none-eabi-gcc >/dev/null 2>&1 && { CC=arm-none-eabi-gcc; OBJCOPY=arm-none-eabi-objcopy; }

LEAF_WIN_SIZE=0x580                 # the largest leaf plus margin; the root gets the rest
LEAF_NAMES="ui search setup chip"        # compile-app.sh report order

CFLAGS="-mcpu=cortex-m0plus ${APP_EXTRA_CFLAGS:-} -mthumb -Oz -fno-jump-tables -std=gnu11 -ffreestanding -fno-builtin -fno-common \
  -fomit-frame-pointer -ffunction-sections -fdata-sections -Wall -Wextra"
LDFLAGS="-nostdlib -nostartfiles -T app.ld -Wl,--defsym,APP_VMA=${APP_VMA} -Wl,--defsym,LEAF_WIN_SIZE=${LEAF_WIN_SIZE} \
  -Wl,--gc-sections -Wl,-Map=${APP}.map -Wl,--build-id=none -Wl,--no-warn-rwx-segments"

rm -f ./*.app ./*.elf ./*.bin

step() { printf '\r  🔨 %-13s [%d/4] %-8s' "$APP_NAME" "$1" "$2"; }
trap 'printf "\r  ❌ %-13s build failed            \n" "$APP_NAME"' ERR

step 1 assets  ; python3 ./gen_assets.py "${APP}_assets.bin" "${APP}_assets.h"
step 2 compile ; "$CC" $CFLAGS $LDFLAGS "${APP}_app.c" -lgcc -o "${APP}.elf"
step 3 objcopy ; "$OBJCOPY" -O binary -j .app "${APP}.elf" "${APP}.bin"
leaves=()
for i in 0 1 2 3; do
    "$OBJCOPY" -O binary -j ".leaf$i" "${APP}.elf" "leaf$i.bin"
    leaves+=(--leaf "leaf$i.bin")
done
step 4 pack    ; python3 ../pack_app.py "${APP}.bin" "${OUT}.app" \
                   --name "$APP_NAME" --ver "$APP_VER" --api-min "$APP_API_MIN" --vma "${APP_VMA}" \
                   --win-size "$LEAF_WIN_SIZE" --shortcut swradio --screensaver --assets "${APP}_assets.bin" "${leaves[@]}" >/dev/null
trap - ERR

. ../app_report.sh
app_report "$APP_NAME" "${OUT}.app" "${APP}.bin"
