#!/usr/bin/env bash
# 把有线 CarPlay 的 Root 组件放进应用：build-assets.sh <carplay_gadget.ko> <carplay-usbd>
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd); out="$here/../hypercar/src/main/assets/wired"
release=$(grep -a -o 'vermagic=[^ ]*' "$1" | head -n 1 | cut -d= -f2)
mkdir -p "$out"/{scripts,bin,"kernels/$release"}
cp "$here"/scripts/*.sh "$out/scripts/"; cp "$here/ksu-module/deploy.sh" "$out/"
cp "$2" "$out/bin/carplay-usbd"; cp "$1" "$out/kernels/$release/carplay_gadget.ko"
echo "$release"
