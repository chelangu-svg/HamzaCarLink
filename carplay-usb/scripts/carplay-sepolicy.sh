#!/system/bin/sh
# 允许 HamzaCarLink 使用 Root 守护程序交给它的 USB 和网络连接。重启后失效，不改动系统文件。
DOM=$(tr -d '\0' < /proc/self/attr/current 2>/dev/null | cut -d: -f3)
[ -n "$DOM" ] || DOM=ksu
apply() {
  if [ -x /data/adb/ksu/bin/ksud ]; then /data/adb/ksu/bin/ksud sepolicy patch "$1"
  elif [ -x /data/adb/ksud ]; then /data/adb/ksud sepolicy patch "$1"
  elif command -v ksud >/dev/null 2>&1; then ksud sepolicy patch "$1"
  elif command -v magiskpolicy >/dev/null 2>&1; then magiskpolicy --live "$1"
  elif [ -x /data/adb/ap/bin/magiskpolicy ]; then /data/adb/ap/bin/magiskpolicy --live "$1"
  fi >/dev/null 2>&1 || true
}
for app in untrusted_app untrusted_app_34; do
  apply "allow $app $DOM tcp_socket { read write getattr getopt setopt shutdown ioctl }"
  apply "allow $app $DOM udp_socket { read write getattr getopt setopt shutdown ioctl }"
  apply "allow $app $DOM unix_stream_socket { connectto read write getattr getopt setopt shutdown ioctl }"
done
exit 0
