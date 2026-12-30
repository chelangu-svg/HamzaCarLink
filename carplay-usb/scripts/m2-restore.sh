#!/system/bin/sh
# Emergency on-device restore script for wired CarPlay.
# Run via wireless ADB: su -c 'sh /data/local/tmp/m2-restore.sh'
# SAFETY: NEVER write role=none or rebind g1 while carplay_gadget is still loaded!
set -u

echo "[restore] unloading carplay_gadget (if loaded)..."
i=0
while lsmod | grep -q '^carplay_gadget ' && [ "$i" -lt 6 ]; do
  rmmod carplay_gadget 2>/dev/null || true
  if lsmod | grep -q '^carplay_gadget '; then
    i=$((i + 1))
    echo "[restore] carplay_gadget still busy (retry $i/6)..."
    sleep 0.4
  fi
done

if lsmod | grep -q '^carplay_gadget '; then
  echo "[restore] ABORT: carplay_gadget is STILL loaded — refusing to write role=none (prevents dwc3 panic)!"
  exit 1
fi
sleep 0.5

# HamzaCarLink 增加：没有内核组件时用的是 ConfigFS，解绑即可。文件夹留着，有的内核重启前不能重复创建。
G=/config/usb_gadget
if [ -n "$(cat $G/hamzacarlink/UDC 2>/dev/null)" ]; then
  echo "" > $G/hamzacarlink/UDC 2>/dev/null || echo none > $G/hamzacarlink/UDC 2>/dev/null || true
fi
for f in /dev/usb-ffs/hcl_*; do [ -d "$f" ] && umount -l "$f" 2>/dev/null; done

UDC= ROLE_NODE=
eval "$(cat /data/local/tmp/m4_nodes 2>/dev/null || /data/local/tmp/carplay-usbd nodes 2>/dev/null)"
echo "[restore] resetting USB role to none ($ROLE_NODE)..."
[ -n "$ROLE_NODE" ] && [ -w "$ROLE_NODE" ] && { echo none > "$ROLE_NODE" 2>/dev/null || true; }
sleep 1.5

echo "[restore] rebinding ConfigFS g1 to $UDC..."
if [ -n "$UDC" ] && [ -w $G/g1/UDC ]; then
  echo "$UDC" > $G/g1/UDC 2>/dev/null || true
fi

PREV_USB=$(cat /data/local/tmp/m4_saved_usb 2>/dev/null)
[ -n "$PREV_USB" ] || PREV_USB=$(getprop persist.sys.usb.config)
case "$PREV_USB" in none|"") PREV_USB=mtp ;; esac
rm -f /data/local/tmp/m4_saved_usb
echo "[restore] setting sys.usb.config=$PREV_USB..."
setprop sys.usb.config "$PREV_USB" || true
# 新机型由系统的 USB 服务管理，不认上面的属性：还没有恢复就让它自己重建。
sleep 1
if [ -z "$(cat $G/*/UDC 2>/dev/null | grep -v '^none$')" ]; then
  echo "[restore] asking the USB service to rebuild its gadget..."
  svc usb resetUsbGadget >/dev/null 2>&1 || true
fi

echo "[restore] current state:"
echo "  sys.usb.config = $(getprop sys.usb.config)"
echo "  g1/UDC         = $(cat /config/usb_gadget/g1/UDC 2>/dev/null)"
echo "  role           = $(cat "$ROLE_NODE" 2>/dev/null)"
echo "  data_role      = $(cat /sys/class/typec/port0/data_role 2>/dev/null)"
echo "  power_role     = $(cat /sys/class/typec/port0/power_role 2>/dev/null)"
