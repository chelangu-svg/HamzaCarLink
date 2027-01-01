<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/media/logo-dark.png">
  <img src="docs/media/logo.png" alt="HamzaCarLink" width="400">
</picture>

### 把手机自带的车联，送到更多原厂车机

小米 CarWith、OPPO Car+ 等画面，输出到亿连、CarLink、Android Auto 或 CarPlay 车机，并用车机触摸操作。

[![构建](https://github.com/chelangu-svg/HamzaCarLink/actions/workflows/android-ci.yml/badge.svg)](https://github.com/chelangu-svg/HamzaCarLink/actions/workflows/android-ci.yml)

[**下载安装**](https://github.com/chelangu-svg/HamzaCarLink/releases/latest) · [使用教程](docs/使用教程.md) · [故障排查](docs/使用教程.md#7-故障排查) · [更新记录](CHANGELOG.md)

<img src="docs/media/hero.jpg" alt="手机上的 HamzaCarLink 通过数据线把画面送到车机" width="820">

<sub>手机为应用真实界面（示例数据），车机画面为示意图</sub>

</div>

> [!IMPORTANT]
> 应用还在测试阶段，**真机和实车兼容性没有系统验证**，标“实验”的功能不保证能连上你的车。请停车后再测试，欢迎[反馈结果](https://github.com/chelangu-svg/HamzaCarLink/issues/new)。

## 画面从哪来

| 来源 | 需要什么 |
|---|---|
| **小米 CarWith** | 小米手机自带，不需要 Root |
| **OPPO Car+** | OPPO、一加、真我手机自带 |
| **vivo Jovi InCar、荣耀车联、三星 Carlink** | 实验。对应品牌的手机，每次要在它的页面里点一次“开始连接” |
| **百度 CarLife+** | 实验。要单独安装百度 CarLife+ |
| **谷歌地图** | 手机上的原版谷歌地图在车机上独立运行，需要 Root |
| **Android Auto** | 手机要装有 Android Auto，并在开发者菜单里启动车机服务器 |
| **测试画面** | 只检查车机连接、画面比例和触控 |

取的是车联自己的画面，不是手机镜像。手机上没有的来源会隐藏，或变灰并写明原因。

## 能送到哪些车机

| 输出 | 连接 | 说明 |
|---|---|---|
| **自动** | 有线、无线 | 默认。插线时自动选亿连、QDLink 或 Android Auto；没插线时在附近找亿连和 CarLink 车机 |
| **亿连 CarBitLink** | 有线、无线 | 主要支持的方式；识别到 QDLink 车机时自动切换 |
| **无线 CarLink** | 无线 | 实验。连接支持 ICCOA CarLink 的车机，要输入车机上的六位配对码；不需要 Root |
| **Android Auto 车机** | 有线 | 实验。不少原厂车机只认谷歌证书，会拒绝连接 |
| **无线 CarPlay** | 无线 | 实验。需要 Android 12，不需要 Root |
| **有线 CarPlay** | 有线 | 实验。需要 Root。小米 MIX Flip 2 和 OPPO Find N3 有专用组件，其他手机用通用方式，还没有实车验证；还在调试，车机可能连上但没有画面 |
| **本机显示** | 不用车 | 在手机上预览和操作 |

“自动”认不出 CarPlay 车机，要手动选。无线 CarPlay 可以用各品牌手机自带的车联；有线 CarPlay 支持小米 CarWith、OPPO Car+ 和测试画面。

> “自动”、无线 CarLink 和 OPPO Find N3 的有线 CarPlay，需要 1.5 或更新的版本。每一版的变化见[更新记录](CHANGELOG.md)。

## 其他功能

- **添加投屏应用**：手机有 Root 时，把谷歌地图等应用放到小米 CarWith 的车机主页，不需要 LSPosed 或 Xposed（1.9 起）。
- **触摸反控**：点击、长按、滑动、拖动地图，位置不准可以校准。
- **自动适配**：按车机分辨率输出，画面不拉伸；帧率和码率可调。
- **断线重连**：插线自动连接，断开后自动恢复。
- **声音**：亿连走手机到车载的蓝牙，Android Auto 走数据线，CarLink 走无线。
- **应用内更新**：在“关于”页下载新版本，核对签名后再安装。
- **界面**：液态玻璃风格，支持深色模式和左右滑动切换。

不改车机，不加盒子，车机上不用装任何软件。每一项测到哪一步，见[功能状态](docs/功能状态.md)。

## 三步开始

1. **安装**：[下载 APK](https://github.com/chelangu-svg/HamzaCarLink/releases/latest)，小米手机先[打开 CarWith](docs/使用教程.md#2-准备-carwith)。
2. **先在手机上试**：输出协议选“本机显示”，能看到画面并点得动，就说明手机没问题。
3. **连车**：停车后选择车机支持的输出协议，先用“测试画面”试通，再换成你的车联来源。

分别怎么连：[亿连](docs/使用教程.md#第二步只测车机) · [CarLink](docs/使用教程.md#可选无线-carlink实验) · [Android Auto](docs/使用教程.md#可选android-auto-车机实验) · [CarPlay](docs/使用教程.md#可选carplay实验android-12-及以上) · [谷歌地图](docs/使用教程.md#可选谷歌地图需要-root)

> [!WARNING]
> 使用有线 CarPlay 时，**拔线前一定先点“断开连接”**，否则手机可能重启。

## 界面预览

<div align="center">
<img src="docs/media/phone-home.png" alt="首页" width="180"> <img src="docs/media/phone-connected.png" alt="连接后" width="180"> <img src="docs/media/phone-settings.png" alt="设置" width="180"> <img src="docs/media/phone-dark.png" alt="深色模式" width="180">

<sub>首页 · 连接后 · 设置 · 深色模式</sub>
</div>

## 使用条件

- **手机**：Android 10 及以上，CarPlay 输出需要 Android 12 及以上。
- **车机**：支持亿连（EasyConnection / CarBitLink）、QDLink、ICCOA CarLink、Android Auto 或 CarPlay 中的一种。
- **Root**：只有谷歌地图来源、有线 CarPlay 和添加投屏应用必须要。用途和恢复方法见[权限说明](docs/使用教程.md#5-权限用途与恢复)。

## 更多文档

| 文档 | 内容 |
|---|---|
| [使用教程](docs/使用教程.md) | 安装、实车测试步骤、日志、故障排查 |
| [功能状态](docs/功能状态.md) | 哪些测过，哪些还没测 |
| [技术方案](docs/技术方案.md) | 工作原理、架构、已知问题 |
| [编译](docs/编译.md) | 自己编译和签名 |
| [CarBitLink 协议](docs/CarbitLink-Protocol.md) | AA-Bridge 的协议文档（英文） |

## 兄弟软件

| | |
|---|---|
| [**HamzaLink**](https://github.com/chelangu-svg/HamzaLink) | 自己做的一套车机界面 |
| [**HamzaCarLink**](https://github.com/chelangu-svg/HamzaCarLink) | 把手机自带的车联投到车机上 |

## 反馈

遇到问题，先看[故障排查](docs/使用教程.md#7-故障排查)，再[提交反馈](https://github.com/chelangu-svg/HamzaCarLink/issues/new)，写上手机型号、系统版本和车型。日志里有手机和车机信息，公开前请先检查。

---

<sub>基于 [AA-Bridge](https://github.com/alimorgaan/AA-Bridge)，Android Auto 输出来自 [AARE](https://github.com/prototux/AARE)，CarLink 输出来自 [AionLink Open](https://github.com/codepdbh/aionlink-open)，CarPlay 输出来自 [hypercar-wired](https://github.com/wenhelinlu/hypercar-wired) 和 [HyperCar](https://github.com/fw867/hypercar)，并参考了 [HeadLink](https://github.com/headlink-app/headlink) 和 [CarMode](https://github.com/tanzhiping01/CarMode)，详见[署名与来源](NOTICE.md)。采用 [GPL-3.0](LICENSE) 许可。与苹果、谷歌、小米、OPPO、亿连、百度等公司及各车企没有关联。行车时请勿操作手机。</sub>
