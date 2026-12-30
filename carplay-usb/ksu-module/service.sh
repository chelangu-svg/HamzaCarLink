#!/system/bin/sh
# 开机后只把工具放到位，不接管 USB。真正的操作都在应用里点“开始连接”之后才发生。
MODDIR="${0%/*}"
until [ "$(getprop sys.boot_completed)" = "1" ]; do sleep 2; done
sh "$MODDIR/deploy.sh" "$MODDIR"
