#!/system/bin/sh
SRC="$1"; T=/data/local/tmp
set -e
for f in "$SRC"/scripts/*.sh; do cp -f "$f" "$T/" && chmod 0755 "$T/${f##*/}"; done
cp -f "$SRC/bin/carplay-usbd" "$T/carplay-usbd" && chmod 0755 "$T/carplay-usbd"
cp -f "$SRC/modules/carplay_gadget.ko" "$T/carplay_gadget.ko" && chmod 0644 "$T/carplay_gadget.ko"
