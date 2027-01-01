"""装上压缩过的正式包，像用户一样点界面：选“本机显示”，连上替身 CarWith，看画面和触摸，再逐页打开。"""
import re, struct, subprocess, sys, time
APP = "io.github.hamzacarlink.app"
OUT = "emulator-results"

def adb(*a, raw=False):
    r = subprocess.run(["adb", *a], capture_output=True, timeout=90)
    return r.stdout if raw else r.stdout.decode(errors="replace")

def nodes():
    adb("shell", "uiautomator dump /sdcard/ui.xml")
    xml = adb("shell", "cat /sdcard/ui.xml")
    found = []
    for tag in re.findall(r"<node [^>]*>", xml):
        text = re.search(r' text="([^"]*)"', tag)[1] or re.search(r'content-desc="([^"]*)"', tag)[1]
        x0, y0, x1, y1 = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', tag).groups())
        if text and x1 > x0 and y1 > y0: found.append((text, (x0 + x1) // 2, (y0 + y1) // 2))
    return found

def tap(match, last=False, tries=8):
    for _ in range(tries):
        seen = nodes()
        hits = [n for n in seen if match(n[0])]
        if hits:
            _, x, y = hits[-1 if last else 0]
            adb("shell", f"input tap {x} {y}")
            time.sleep(2)
            return
        time.sleep(1)
    raise SystemExit(f"没有找到要点的内容，界面上有：{[n[0] for n in seen]}")

def shot(name): open(f"{OUT}/release-{name}.png", "wb").write(adb("exec-out", "screencap", "-p", raw=True))

def colours():
    """替身 CarWith 的画面有红、绿、蓝三大块，返回各占屏幕的百分之几。"""
    raw = adb("exec-out", "screencap", raw=True)
    px = raw[16:]
    n = [0, 0, 0]
    step = 4 * 37
    for i in range(0, len(px) - 3, step):
        rgb = px[i:i + 3]
        for k in range(3):
            if rgb[k] > 170 and all(rgb[j] < 90 for j in range(3) if j != k): n[k] += 1
    return [round(100 * c * step / len(px), 1) for c in n]

def wait_log(what, seconds):
    end = time.time() + seconds
    while time.time() < end:
        if what in adb("logcat", "-d"): return
        time.sleep(1)
    raise SystemExit(f"{seconds} 秒内没有等到：{what}")

def alive():
    log = adb("logcat", "-d")
    for bad in ("FATAL EXCEPTION", "UnsatisfiedLinkError", "NoSuchMethodError", "Fatal signal"):
        if any(bad in l and "uiautomator" not in l for l in log.splitlines()): raise SystemExit(f"日志里有 {bad}")
    if not adb("shell", f"pidof {APP}").strip(): raise SystemExit("应用已经退出")

def verify():
    """让系统把每个类都检查一遍。没通过的类平时看不出来，用到那个功能时才会报 VerifyError。"""
    adb("logcat", "-c")
    print("类检查", adb("shell", f"cmd package compile -m verify -f {APP}").strip())
    log = adb("logcat", "-d")
    if "dex2oat" not in log: raise SystemExit("日志里没有 dex2oat，类检查没有真的运行")
    bad = sorted({l.split("dex2oat", 1)[1][:300] for l in log.splitlines() if "Verification error in" in l or "failed to verify" in l})
    if bad: raise SystemExit("系统拒绝加载这些类：\n" + "\n".join(bad))

def bluetooth():
    """以 shell 身份跑一次蓝牙连接进程，找一台不存在的设备：能走到“没有配对”，说明系统接口都对得上。"""
    adb("shell", "cmd bluetooth_manager enable"); time.sleep(5)
    apk = adb("shell", f"pm path {APP}").split(":", 1)[1].splitlines()[0].strip()
    out = adb("shell", f"app_process -Djava.class.path={apk} /system/bin dev.caraalink.root.BluetoothConnector {'没有这台'.encode().hex()}").strip()
    print("蓝牙连接进程", out)
    if "RESULT NOT_PAIRED" not in out: raise SystemExit("蓝牙连接进程没有正常工作")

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
        out = sh(f"sh /data/local/tmp/carwith-root.sh {args}; echo exit=$?"); print("$", args, "\n" + out); return out
    def check(ok, what):
        if not ok: raise SystemExit("添加投屏应用：" + what)
    hosts = sh("cat /system/etc/hosts")
    out = script("status"); check("名单：原版" in out and sh("ls -d /data/adb/carwith-root 2>/dev/null") == "", "只看状态不该留下文件")
    check("exit=1" in script("set no.such.app=map"), "没装的应用应该报错")
    out = script(f"set com.google.android.apps.maps=map {APP}=other"); check("exit=0" in out, "保存失败")
    now = sh(f"cat {cache}/{key}.0")
    check(f'"{APP}"' in now and re.search(r'apps\.maps"[^}]*"appCategory":0', now) and "minimap" in now, "名单不对：" + now)
    check(sh(f"stat -c %u {cache}/{key}.0") == owner, "属主变了")
    check("carwith.link.miui.com" in sh("cat /system/etc/hosts"), "没有拦住更新地址")
    check(sh("ls /data/adb/service.d/carwith-root.sh").startswith("/data"), "没有开机脚本")
    if int(sh("getprop ro.build.version.sdk")) >= 31:
        compat = [l for l in sh("dumpsys platform_compat").splitlines() if "name=FORCE_RESIZE_APP" in l]
        check(compat and "apps.maps" in compat[0] and APP in compat[0], f"两个应用都应该允许改变大小：{compat}")
    sh("umount /system/etc/hosts; sh /data/adb/service.d/carwith-root.sh")
    check("carwith.link.miui.com" in sh("cat /system/etc/hosts"), "开机脚本没有恢复拦截")
    check("exit=0" in script("diag"), "诊断失败")
    out = script("status"); check("com.google.android.apps.maps map" in out and f"{APP} other" in out, "状态不对")
    check("exit=0" in script("off"), "还原失败")
    check(sh(f"cat {cache}/{key}.0") == original and sh("cat /system/etc/hosts") == hosts, "没有还原干净")
    check(sh("ls -d /data/adb/carwith-root /data/adb/service.d/carwith-root.sh 2>/dev/null") == "", "还原后留下了文件")

def steps():
    verify()
    adb("shell", f"am force-stop com.miui.carlink"); adb("logcat", "-c")
    adb("shell", "settings put secure immersive_mode_confirmations confirmed")
    adb("shell", f"monkey -p {APP} -c android.intent.category.LAUNCHER 1"); time.sleep(8)
    shot("home"); alive()
    # 模拟器不是小米手机，默认来源不是 CarWith，要先选。
    tap(lambda t: t.endswith("▾")); tap(lambda t: t.startswith("小米 CarWith"))
    tap(lambda t: t.endswith("▾"), last=True); shot("outputs")
    tap(lambda t: t.startswith("本机显示"))
    tap(lambda t: t == "打开本机显示")
    wait_log("FakeCarWith: encoding", 40); time.sleep(3)
    # 替身 CarWith 的窗口盖在预览上面，先退掉。
    adb("shell", "input keyevent BACK"); time.sleep(6)
    seen = colours(); print("画面里红、绿、蓝各占 %", seen)
    if min(seen) < 2: raise SystemExit("预览里没有 CarWith 的画面")
    shot("carwith")
    # 预览是横屏，wm size 给的是竖屏尺寸，所以用截图开头的实际宽高。
    w, h = struct.unpack("<II", adb("exec-out", "screencap", raw=True)[:8]); print("屏幕", w, h)
    adb("shell", f"input tap {w // 2} {h // 2}")
    wait_log("FakeCarWith: touch", 15); alive()
    adb("shell", "input keyevent BACK"); time.sleep(1); adb("shell", "input keyevent BACK"); time.sleep(3)
    for page in ("设置", "关于"):
        tap(lambda t: t == page, last=True); shot("settings" if page == "设置" else "about"); alive()

if sys.argv[1:] == ["apps"]:
    car_home_apps(); print("通过  添加投屏应用的脚本"); sys.exit()
if sys.argv[1:] == ["bluetooth"]:
    bluetooth(); print("通过  蓝牙连接进程"); sys.exit()

try:
    steps()
    print("通过  压缩后的正式包")
except SystemExit as e:
    print("失败  压缩后的正式包：", e)
    print("界面：", [n[0] for n in nodes()])
    print(adb("shell", f"cat /sdcard/Android/data/{APP}/files/logs/*.log | tail -n 40"))
    print("\n".join(l for l in adb("logcat", "-d").splitlines() if re.search("E AndroidRuntime|FATAL|DEBUG  |UnsatisfiedLink|NoSuchMethod|FakeCarWith", l))[-6000:])
    shot("failed"); open(f"{OUT}/release.logcat.txt", "w").write(adb("logcat", "-d"))
    sys.exit(1)
