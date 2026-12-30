<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/media/logo-dark.png">
  <img src="docs/media/logo.png" alt="HamzaCarLink" width="400">
</picture>

### 让亿连车机，用上小米 CarWith

把手机自带的 CarWith 或谷歌地图送到原厂车机，并用车机触摸操作。

[![构建](https://github.com/chelangu-svg/HamzaCarLink/actions/workflows/android-ci.yml/badge.svg)](https://github.com/chelangu-svg/HamzaCarLink/actions/workflows/android-ci.yml)

[**下载安装**](https://github.com/chelangu-svg/HamzaCarLink/releases/latest) · [使用教程](docs/使用教程.md) · [故障排查](docs/使用教程.md#7-故障排查) · [更新记录](CHANGELOG.md)

<img src="docs/media/hero.jpg" alt="手机上的 HamzaCarLink 通过数据线把画面送到车机" width="820">

<sub>手机为应用真实界面（示例数据），车机画面为示意图</sub>

</div>

> [!IMPORTANT]
> 单元测试和模拟器测试已通过，**真机和实车兼容性还没有系统验证**。请先停车测试，欢迎[反馈结果](https://github.com/chelangu-svg/HamzaCarLink/issues/new)。

## 能做什么

| | |
|---|---|
| **小米 CarWith** | 直接取得 CarWith 自己的画面，不是手机镜像，不需要 Root |
| **谷歌地图** | 手机上的原版谷歌地图在车机上独立运行，需要 Root |
| **触摸反控** | 点击、长按、滑动、拖动地图，位置不准可以校准 |
| **自动适配** | 按车机分辨率输出，画面不拉伸 |
| **连接** | USB 有线优先，也支持无线；断线自动重连 |
| **声音** | 走手机到车载的蓝牙，不改变原来的用法 |

不改车机，不加盒子，车机也不需要支持 Android Auto 或 CarPlay。每一项的测试情况见[功能状态](docs/功能状态.md)。

## 三步开始

1. **安装**：[下载 APK](https://github.com/chelangu-svg/HamzaCarLink/releases/latest)，并在手机设置里[打开 CarWith](docs/使用教程.md#2-准备-carwith)。
2. **先在手机上试**：输出协议选“本机显示”，能看到并点动 CarWith 就说明手机没问题。
3. **连车**：停车后输出协议选 CarBitLink，插上数据线，在车机上打开“亿连”或手机互联。

想用谷歌地图，请看[谷歌地图设置](docs/使用教程.md#可选谷歌地图需要-root)。

## 界面预览

<div align="center">
<img src="docs/media/phone-home.png" alt="首页" width="195"> <img src="docs/media/phone-settings.png" alt="设置" width="195"> <img src="docs/media/phone-about.png" alt="关于" width="195"> <img src="docs/media/phone-dark.png" alt="深色模式" width="195">

<sub>首页 · 设置 · 关于 · 深色模式</sub>
</div>

## 使用条件

- **手机**：Android 10 及以上。CarWith 来源需要带 CarWith 的小米手机。
- **车机**：支持**亿连**（EasyConnection / CarBitLink）手机互联。
- **Root**：只有谷歌地图需要。用途和恢复方法见[权限说明](docs/使用教程.md#5-权限用途与恢复)。

## 更多文档

| 文档 | 内容 |
|---|---|
| [使用教程](docs/使用教程.md) | 安装、实车测试步骤、日志、故障排查 |
| [功能状态](docs/功能状态.md) | 哪些测过，哪些还没测 |
| [技术方案](docs/技术方案.md) | 工作原理、架构、已知问题 |
| [编译](docs/编译.md) | 自己编译和签名 |
| [CarBitLink 协议](docs/CarbitLink-Protocol.md) | AA-Bridge 的协议文档（英文） |

## 兄弟软件

**一句话区别：HamzaLink 用自带的车机界面，HamzaCarLink 用小米手机原生的 CarWith 界面。**

| 软件 | 适合谁 |
|---|---|
| [**HamzaLink**](https://github.com/chelangu-svg/HamzaLink) | 普通安卓手机，想要开箱即用的音乐、地图和语音 |
| **HamzaCarLink**（本项目） | 小米手机，想在亿连车机上用 CarWith |

两个都用于亿连车机。不是小米手机，或者不用 CarWith，请选 [HamzaLink](https://github.com/chelangu-svg/HamzaLink/releases/latest)。

## 反馈

遇到问题，先看[故障排查](docs/使用教程.md#7-故障排查)，再[提交反馈](https://github.com/chelangu-svg/HamzaCarLink/issues/new)，写上手机型号、系统版本和车型。日志里有手机和车机信息，公开前请先检查。

---

<sub>基于 [AA-Bridge](https://github.com/alimorgaan/AA-Bridge)，并参考了 [HyperCar](https://github.com/fw867/hypercar)、[HeadLink](https://github.com/headlink-app/headlink) 和 [CarMode](https://github.com/tanzhiping01/CarMode)，详见[署名与来源](NOTICE.md)。采用 [GPL-3.0](LICENSE) 许可。与小米、谷歌、亿连、百度及各车企没有关联。行车时请勿操作手机。</sub>
