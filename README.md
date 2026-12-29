# HamzaCarLink

把小米手机自带的 **CarWith** 车联界面，送到只支持**亿连（CarBitLink / EasyConnection）**的原厂车机上，并让车机触摸反向控制它。

不改车机，不加盒子，车机不需要支持 Android Auto 或 CarPlay。CarWith 来源不需要 Root，也没有 Root 模块；谷歌地图来源需要 Root。

也可以选**谷歌地图**作为来源：手机上已安装的原版谷歌地图在一块独立的虚拟屏幕上运行，再送到车机。这一项需要 Root。

> 与小米、谷歌、亿连、百度没有任何关系，也未获其认可。连接和设置请在停车时操作。
> **真机和实车兼容性尚未系统验证**，见下面的状态表。

安装包在 [Releases](https://github.com/chelangu-svg/HamzaCarLink/releases/latest) 页面下载。

- [安装与使用](docs/使用教程.md)：安装、实车测试步骤、日志、故障排查、权限与恢复
- [技术方案](docs/技术方案.md)：可行性依据、架构、扩展方法、已知问题
- [署名与来源](NOTICE.md)

## 功能状态

“模拟器端到端”指 Android 11 模拟器加替身 CarWith：真实 TCP、RSA/AES 握手、真实 H.264 编解码，测试程序站在车机位置把收到的码流解码检查。它不能替代真机。

| 功能 | 代码 | 编译 | 自动化测试 | 真机 / 实车 |
|---|:-:|:-:|---|---|
| CarWith 本机接入：握手、加密、取画面 | ✅ | ✅ | ✅ 单元 + 模拟器端到端 | **待验证** |
| 触摸回传到 CarWith | ✅ | ✅ | ✅ 单元 + 模拟器端到端（单指） | **待验证** |
| 画面缩放、限分辨率、不变形 | ✅ | ✅ | ✅ 单元 + 模拟器端到端 | 待验证 |
| 本机显示（手机上预览） | ✅ | ✅ | ✅ 模拟器手动走通 | **待验证** |
| 测试画面、两点触控校准 | ✅ | ✅ | ✅ 模拟器端到端 | 待验证 |
| 谷歌地图独立运行（需要 Root） | ✅ | ✅ | ✅ 模拟器端到端，用替身地图；su 启动未测 | **待验证** |
| CarBitLink 有线（USB 传输与协议） | ✅ 沿用 AA-Bridge | ✅ | 部分：协议层有单元测试，USB 本身无法在模拟器测 | **待验证** |
| 断线重连、自动连接 | ✅ | ✅ | 部分：判断逻辑有单元测试 | 待验证 |
| 视频直通（实验，默认关） | ✅ | ✅ | ✅ 模拟器端到端 | 待验证 |
| 多点触控（实验，默认关） | ✅ | ✅ | 单元测试 | 待验证 |
| 声音经手机蓝牙播放、避免重复 | ✅ | ✅ | 仅协议部分 | **待验证** |
| 来电静音与恢复 | ✅ | ✅ | 无 | 待验证 |
| 息屏后继续运行 | ✅ | ✅ | 无 | 待验证 |
| 检查更新（关于页，手动点击） | ✅ | ✅ | 单元测试 | 待验证 |
| 无线连接 | ✅ 沿用 AA-Bridge | ✅ | 部分单元测试 | 待验证 |
| OPPO Car+ / Android Auto 来源 | ✅ | ✅ | 部分单元测试 | 待验证，检测到对应应用才显示 |
| QDLink 车机 | ✅ 沿用 AA-Bridge，USB 握手时自动识别 | ✅ | 部分单元测试 | 待验证 |

没有做，界面上也不会出现：vivo Jovi InCar、荣耀车联、无线 CarPlay 输出、浏览器投屏。

## 编译

需要 JDK 17 以上和 Android SDK（platform 34、build-tools 34.0.0）。用 Android Studio 直接打开本目录，或：

```bash
./gradlew :app:testDebugUnitTest :carlife:test :app:assembleRelease
```

产物在 `app/build/outputs/apk/release/app-release.apk`。

没有配置正式签名时使用仓库里公开的调试签名，可以安装，但任何人都能签出“同一个应用”的更新包；自己长期使用建议换成自己的签名：在根目录新建 `keystore.properties`（已被 git 忽略），写入 `storeFile`（相对 `app/`）、`storePassword`、`keyAlias`、`keyPassword`。换签名后要先卸载旧版。

推到 GitHub 后，`.github/workflows/android-ci.yml` 会自动测试、编译并上传 APK 和校验值。要用正式签名，在仓库 Secrets 里添加 `KEYSTORE_BASE64` 和 `KEYSTORE_PROPERTIES`（其中 `storeFile=release.keystore`）。

### 模拟器端到端测试

`:fakecarwith` 是测试用的替身，包名与小米 CarWith 相同，**不要装到真手机上**。

```bash
./gradlew :fakecarwith:installDebug :app:connectedDebugAndroidTest
```
