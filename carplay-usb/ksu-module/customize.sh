#!/system/bin/sh
# HamzaCarLink 增加：安装前核对内核，内核模块不是为这台手机编译的就拒绝安装。
KO="$MODPATH/modules/carplay_gadget.ko"
[ -f "$KO" ] || abort "! 安装包里没有 carplay_gadget.ko"
WANT=$(grep -a -o 'vermagic=[^ ]*' "$KO" | head -n 1 | cut -d= -f2)
HAVE=$(uname -r)
ui_print "- 组件内核：$WANT"
ui_print "- 手机内核：$HAVE"
[ -n "$WANT" ] && [ "$WANT" = "$HAVE" ] || abort "! 内核不一致，强行加载会让手机崩溃，已停止安装"
[ -e /sys/class/udc/a600000.dwc3 ] || abort "! 没有找到 a600000.dwc3 USB 控制器，这台手机不支持"
[ -e /sys/class/usb_role/a600000.ssusb-role-switch/role ] || [ -e /sys/devices/platform/soc/a600000.ssusb/mode ] || abort "! 找不到 USB 角色切换接口，这台手机不支持"
set_perm_recursive "$MODPATH/bin" 0 0 0755 0755
set_perm_recursive "$MODPATH/scripts" 0 0 0755 0755
sh "$MODPATH/deploy.sh" "$MODPATH"
ui_print "- 装好了，不用重启。打开 HamzaCarLink 选“有线 CarPlay”即可"
