#!/system/bin/sh
# 取自 HamzaCarApp 1.9（829f9f8），GPL-3.0。改动：保存失败时应用名单一并退回；没有加过应用时，查看状态不留下文件；兼容 Android 14 的 nsenter。
# 只用 root 把应用加进 CarWith 白名单，不需要 LSPosed / Xposed。
#   查看状态：su -c sh carwith-root.sh status
#   加入应用：su -c sh carwith-root.sh add 包名 [包名...]
#   移除应用：su -c sh carwith-root.sh del 包名 [包名...]
#   只留这些：su -c sh carwith-root.sh set 包名 [包名...]
#   画面信息：su -c sh carwith-root.sh diag
#   全部还原：su -c sh carwith-root.sh off
# 包名后面可以带类型：包名=map、=music、=video（只能停车时用）、=other，不写就是 other。
# 做法：改 CarWith 缓存在手机里的云端名单，并拦住它的名单更新地址，免得被覆盖。
# 不修改 CarWith 安装包，也不写系统分区。

PKG=com.miui.carlink
HOST=carwith.link.miui.com
KEY=4a4703f7413fb79316824c1c93f7b585          # md5("CloudControl")
CACHE=${T_CACHE:-/data/data/$PKG/cache/CloudControlCache}
DIR=${T_DIR:-/data/adb/carwith-root}
BOOT=/data/adb/service.d/carwith-root.sh
HOSTS=/system/etc/hosts
F=$CACHE/$KEY.0
MARK='"by":"carwith-root"'

OLD=
# 还没改到 CarWith 就失败时，把自己记的应用名单也退回去，免得 status 报的和实际不一样
die() {
    [ -z "$OLD" ] || mv "$DIR/apps.old" "$DIR/apps"
    echo "失败：$*"
    exit 1
}
blocked() { grep -q '# carwith-root' $HOSTS 2>/dev/null; }

block() {
    [ -n "$T_CACHE" ] && return 0
    blocked && return 0
    cat $HOSTS > "$DIR/hosts" || return 1
    printf '\n127.0.0.1 %s # carwith-root\n::1 %s # carwith-root\n' $HOST $HOST >> "$DIR/hosts"
    chmod 644 "$DIR/hosts"
    chcon u:object_r:system_file:s0 "$DIR/hosts"
    mount --bind "$DIR/hosts" $HOSTS && blocked
}

unblock() {
    [ -n "$T_CACHE" ] && return 0
    ! blocked || umount $HOSTS
}

# 让应用按车机屏的大小重新排版，不留黑边。系统会记住，重启后仍然有效。
resizable() {  # enable 或 reset，名单文件
    [ -n "$T_CACHE" ] && return 0
    while read -r p t; do
        [ -n "$p" ] && am compat $1 FORCE_RESIZE_APP "$p" </dev/null >/dev/null 2>&1
    done < "$2"
    return 0
}

stop_app() { [ -n "$T_CACHE" ] || am force-stop $PKG; }

# 用 $1 的内容原地覆盖缓存，保留原来的属主和 SELinux 标签
put() {
    cat "$1" > "$F" || return 1
    n=$(wc -c < "$F" | tr -d ' ')
    sed "s/^CLEAN $KEY .*/CLEAN $KEY $n/" "$CACHE/journal" > "$DIR/journal.tmp" &&
        cat "$DIR/journal.tmp" > "$CACHE/journal"
}

apply() {
    [ -s "$F" ] || die "没找到 CarWith 的名单缓存。先联网打开一次 CarWith 再试；还是没有，说明这个版本换了存法。"
    # 没有标记的就是 CarWith 自己下载的原版，备份它
    if ! grep -q "$MARK" "$F"; then
        cp "$F" "$DIR/original.json" || die "备份失败，没有改动"
    fi
    [ -s "$DIR/original.json" ] || die "找不到原版备份，没有改动"
    grep -q '"code" *: *"\{0,1\}200' "$DIR/original.json" || die "缓存的名单无效，没有改动"
    grep -q '"appWhiteList" *: *\[ *{' "$DIR/original.json" || die "名单格式和预期不同，没有改动"
    new=
    id=30001
    while read -r p t; do
        [ -n "$p" ] || continue
        # CarWith 的分类编号：2 是视频，行车时不让用
        case $t in map) c=0 ;; music) c=1 ;; video) c=2 ;; *) c=17 ;; esac
        if grep -q "\"packageName\" *: *\"$p\"" "$DIR/original.json"; then
            echo "$p 本来就在 CarWith 的配置里，跳过"
            continue
        fi
        new="$new{\"packageName\":\"$p\",\"appName\":\"$p\",\"applicationType\":\"other\",\"castType\":2,\"appMode\":6,\"appCategory\":$c,\"versionCode\":0,\"appId\":$id,$MARK},"
        id=$((id+1))
    done < "$DIR/apps"
    sed "s/\"appWhiteList\" *: *\[/&$new/" "$DIR/original.json" > "$DIR/new.json" && [ -s "$DIR/new.json" ] ||
        die "生成名单失败，没有改动"
    stop_app
    resizable reset "$DIR/apps.old"
    OLD=
    rm -f "$DIR/apps.old"
    resizable enable "$DIR/apps"
    put "$DIR/new.json" || die "写入失败，请执行 off 还原"
    block || die "名单已写入，但没拦住更新地址，联网后会被覆盖"
    [ -n "$T_CACHE" ] && return 0
    if [ -d /data/adb/service.d ]; then
        printf '#!/system/bin/sh\nsh %s/run.sh boot\n' "$DIR" > "$BOOT"
        chmod 755 "$BOOT"
    else
        echo "注意：没有 service.d 目录，重启手机后要再执行一次 add"
    fi
}

[ -n "$T_CACHE" ] || [ "$(id -u)" = 0 ] || die "需要 root，请用 su 执行"
# 从应用里拿到的 root 看不到别的应用的数据，也不能替系统挂载，所以换到全局挂载空间里重新执行。
if [ -z "$T_CACHE" ] && [ -z "$IN_GLOBAL" ]; then
    mkdir -p "$DIR" || die "不能创建 $DIR"
    [ "$0" -ef "$DIR/run.sh" ] || cp "$0" "$DIR/run.sh" || die "不能写入 $DIR"
    # Android 14 自带的 nsenter 会把 -t 1 读成 0，所以不行时直接给出路径
    ns="-t 1 -m"
    nsenter $ns -- true 2>/dev/null || ns=--mount=/proc/1/ns/mnt
    why=$(nsenter $ns -- true 2>&1) || die "这个 Root 不允许切换到系统的挂载空间。$why"
    export IN_GLOBAL=1
    exec nsenter $ns -- /system/bin/sh "$DIR/run.sh" "$@"
fi
cmd=${1:-status}
[ $# -gt 0 ] && shift

case $cmd in
add|del|set)
    [ $# -gt 0 ] || die "后面要写包名"
    for p; do
        echo "$p" | grep -Eq '^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+(=(map|music|video|other))?$' || die "包名不对：$p"
        if [ $cmd != del ] && [ -z "$T_CACHE" ]; then
            pm path "${p%%=*}" >/dev/null 2>&1 || die "手机里没装 ${p%%=*}"
        fi
    done
    mkdir -p "$DIR" && touch "$DIR/apps" || die "不能创建 $DIR"
    cp "$DIR/apps" "$DIR/apps.old" || die "不能写入 $DIR"
    OLD=1
    [ $cmd != set ] || : > "$DIR/apps"
    for p; do
        t=${p#*=}
        [ "$t" != "$p" ] || t=other
        p=${p%%=*}
        awk -v p="$p" '$1 != p' "$DIR/apps" > "$DIR/apps.tmp"
        [ $cmd != del ] && echo "$p $t" >> "$DIR/apps.tmp"
        mv "$DIR/apps.tmp" "$DIR/apps"
    done
    apply
    echo "完成。断开车机重连后生效。" ;;
boot)
    [ -s "$DIR/apps" ] && block ;;
off)
    stop_app
    if grep -q "$MARK" "$F" 2>/dev/null; then
        [ -s "$DIR/original.json" ] && put "$DIR/original.json" || die "还原失败，可以在系统设置里清除 CarWith 的缓存"
    fi
    [ ! -f "$DIR/apps" ] || resizable reset "$DIR/apps"
    unblock || die "名单已还原，但没能取消拦截，请重启手机后再执行一次 off"
    # 只逐个删除本脚本创建的文件
    [ -n "$T_CACHE" ] || rm -f "$BOOT"
    for n in apps apps.old original.json new.json journal.tmp hosts run.sh; do rm -f "$DIR/$n"; done
    rmdir "$DIR" 2>/dev/null
    echo "已还原。" ;;
diag)
    # 只看车机那些屏幕，不含手机屏上的内容
    echo "车机类型："
    grep -o 'name="work_mode_[a-z_]*"' /data/data/$PKG/shared_prefs/cars_work_mode.xml 2>/dev/null
    echo "屏幕："
    dumpsys display | grep -E 'mBaseDisplayInfo=|mOverrideDisplayInfo=' | grep -v 'displayId 0' | cut -c1-420
    echo "画面："
    dumpsys activity activities | awk '/^Display #/ { on = ($2 != "#0") } on' |
        grep -iE '^Display #|\* Hist|mBounds=|mAppBounds|requestedOrientation|SizeCompat|letterbox|resizeMode|AspectRatio' | cut -c1-300 | head -80 ;;
status)
    [ -n "$T_CACHE" ] || dumpsys package $PKG | grep -m1 versionName
    [ -s "$F" ] && echo "名单缓存：有" || echo "名单缓存：没有"
    grep -q "$MARK" "$F" 2>/dev/null && echo "名单：已修改" || echo "名单：原版"
    [ -n "$T_CACHE" ] || { blocked && echo "更新拦截：已开启" || echo "更新拦截：未开启"; }
    echo "已加入的应用："
    cat "$DIR/apps" 2>/dev/null
    if [ -z "$T_CACHE" ] && [ ! -s "$DIR/apps" ] && [ ! -f "$BOOT" ]; then
        rm -f "$DIR/run.sh"
        rmdir "$DIR" 2>/dev/null
    fi ;;
*)
    die "不认识的命令：$cmd" ;;
esac
exit 0
