#!/usr/bin/env bash
# 打包有线 CarPlay 的 Root 模块：build-ksu.sh <carplay_gadget.ko> <carplay-usbd> <输出.zip>
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd); ko=$(realpath "$1"); usbd=$(realpath "$2"); out=$(realpath -m "$3")
tmp=$(mktemp -d); trap 'rm -r "$tmp"' EXIT
mkdir -p "$tmp"/{bin,modules,scripts,META-INF/com/google/android}
cp "$here"/ksu-module/* "$tmp"/; cp "$here"/scripts/*.sh "$tmp"/scripts/; cp "$usbd" "$tmp"/bin/carplay-usbd; cp "$ko" "$tmp"/modules/carplay_gadget.ko
printf '#MAGISK\n' > "$tmp"/META-INF/com/google/android/updater-script
cat > "$tmp"/META-INF/com/google/android/update-binary <<'U'
#!/sbin/sh
umask 022
OUTFD=$2; ZIPFILE=$3
mount /data 2>/dev/null
[ -f /data/adb/magisk/util_functions.sh ] || { echo "请在 KernelSU 或 Magisk 里安装"; exit 1; }
. /data/adb/magisk/util_functions.sh
install_module
exit 0
U
cd "$tmp"; rm -f "$out"; python3 -c 'import shutil,sys; shutil.make_archive(sys.argv[1][:-4],"zip",".")' "$out"
