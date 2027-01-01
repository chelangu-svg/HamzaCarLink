"""在模拟器上用真的 Root 检查“添加投屏应用”的脚本。CarWith 和谷歌地图是替身。"""
import re, subprocess, time
OTHER = "com.android.settings"

def adb(*a):
    return subprocess.run(["adb", *a], capture_output=True, timeout=90).stdout.decode(errors="replace")

def car_home_apps():
    """用真的 Root 在模拟器上跑一遍“添加投屏应用”的脚本：名单、属主、更新拦截、开机恢复和还原。"""
    adb("root"); time.sleep(5); adb("wait-for-device")
    def sh(c): return adb("shell", c).strip()
    if sh("id -u") != "0": raise SystemExit("模拟器没有给 Root")
    key, cache = "4a4703f7413fb79316824c1c93f7b585", "/data/data/com.miui.carlink/cache/CloudControlCache"
    original = '{"code":"200","data":{"appWhiteList": [{"packageName":"com.autonavi.minimap","appCategory":0}]}}'
    owner = sh("stat -c %u /data/data/com.miui.carlink")
    sh(f"mkdir -p {cache} /data/adb/service.d; printf '%s' '{original}' > {cache}/{key}.0; printf 'CLEAN {key} 1\\n' > {cache}/journal; chown -R {owner}:{owner} {cache}")
    adb("push", "app/src/main/assets/carwith-root.sh", "/data/local/tmp/carwith-root.sh")
    def script(args):
        out = sh(f"sh /data/local/tmp/carwith-root.sh {args} 2>&1; echo exit=$?"); print("$", args, "\n" + out); return out
    def check(ok, what):
        if not ok: raise SystemExit("添加投屏应用：" + what)
    hosts = sh("cat /system/etc/hosts")
    out = script("status"); check("名单：原版" in out and sh("ls -d /data/adb/carwith-root 2>/dev/null") == "", "只看状态不该留下文件")
    check("exit=1" in script("set no.such.app=map"), "没装的应用应该报错")
    out = script(f"set com.google.android.apps.maps=map {OTHER}=other"); check("exit=0" in out, "保存失败")
    now = sh(f"cat {cache}/{key}.0")
    check(f'"{OTHER}"' in now and re.search(r'apps\.maps"[^}]*"appCategory":0', now) and "minimap" in now, "名单不对：" + now)
    check(sh(f"stat -c %u {cache}/{key}.0") == owner, "属主变了")
    check("carwith.link.miui.com" in sh("cat /system/etc/hosts"), "没有拦住更新地址")
    check(sh("ls /data/adb/service.d/carwith-root.sh").startswith("/data"), "没有开机脚本")
    if int(sh("getprop ro.build.version.sdk")) >= 31:
        compat = [l for l in sh("dumpsys platform_compat").splitlines() if "name=FORCE_RESIZE_APP" in l]
        check(compat and "apps.maps" in compat[0] and OTHER in compat[0], f"两个应用都应该允许改变大小：{compat}")
    sh("umount /system/etc/hosts; sh /data/adb/service.d/carwith-root.sh")
    check("carwith.link.miui.com" in sh("cat /system/etc/hosts"), "开机脚本没有恢复拦截")
    check("exit=0" in script("diag"), "诊断失败")
    out = script("status"); check("com.google.android.apps.maps map" in out and f"{OTHER} other" in out, "状态不对")
    check("exit=0" in script("off"), "还原失败")
    check(sh(f"cat {cache}/{key}.0") == original and sh("cat /system/etc/hosts") == hosts, "没有还原干净")
    check(sh("ls -d /data/adb/carwith-root /data/adb/service.d/carwith-root.sh 2>/dev/null") == "", "还原后留下了文件")

car_home_apps()
print("通过  添加投屏应用的脚本")
