#!/system/bin/sh
SRC="$1"; T=/data/local/tmp
set -e
for f in "$SRC"/scripts/*.sh; do cp -f "$f" "$T/" && chmod 0755 "$T/${f##*/}"; done
cp -f "$SRC/bin/carplay-usbd" "$T/carplay-usbd" && chmod 0755 "$T/carplay-usbd"
rm -f "$T/carplay_gadget.ko"
# 没有对应内核的组件时不带这个文件，m4-start.sh 会改用系统自带的方式。
[ ! -f "$SRC/modules/carplay_gadget.ko" ] || { cp -f "$SRC/modules/carplay_gadget.ko" "$T/carplay_gadget.ko" && chmod 0644 "$T/carplay_gadget.ko"; }
