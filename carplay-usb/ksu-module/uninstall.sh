#!/system/bin/sh
# 卸载时恢复 USB，并清掉放在 /data/local/tmp 的文件。
T=/data/local/tmp
if grep -q '^carplay_gadget ' /proc/modules; then sh $T/m2-restore.sh; fi
for f in m4-start.sh m4-stop.sh m4-diag.sh m2-restore.sh carplay-sepolicy.sh carplay-usbd carplay_gadget.ko \
  m4_daemon.log m4_audio.log m4_app.log m4_daemon.log.prev m4_audio.log.prev m4_app.log.prev m4_saved_rot m4_saved_usb; do rm -f "$T/$f"; done
