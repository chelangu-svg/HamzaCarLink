# 署名与来源

HamzaCarLink 以 **GPL-3.0** 发布，全文见 [LICENSE](LICENSE)。再分发时须保留本文件并提供完整源码。

| 项目 | 作者 | 许可证 | 在本项目中的使用 |
|---|---|---|---|
| [AA-Bridge](https://github.com/alimorgaan/AA-Bridge) | Ali Morgan | GPL-3.0 | 工程基础。编码器、音画播放沿用其代码；CarBitLink / QDLink 协议和 USB、无线传输、接收 Android Auto 的会话按其代码用 Rust 重写（`rust/src/carbit/`、`rust/src/receiver/`）；会话、显示、界面做了重写。`docs/CarbitLink-Protocol.md` 为其原文。 |
| [CarAALink](https://github.com/JObersi10/CarAALink) | JObersi10 | 随 AA-Bridge | AA-Bridge 的上游 |
| [HyperCar](https://github.com/fw867/hypercar) | fw867 | GPL-3.0 | CarLife 4.1 协议细节与状态机，用 Rust 重新实现（`rust/src/carlife/`） |
| [AARE](https://github.com/prototux/AARE) | prototux 及贡献者 | GPL-3.0-or-later | Android Auto 手机端协议，按提交 9a82bb0 用 Rust 重写（`rust/src/aap/`），TLS 和自签名证书改写为 `app` 里的 `SystemTls.kt`、`SelfSignedCertificate.kt`；`aap/` 保留原代码，只在测试里当对照和模拟车机，其中 protobuf 定义来自 aasdk |
| [hypercar-wired](https://github.com/wenhelinlu/hypercar-wired) | wenhelinlu，基于 fw867 的 HyperCar | GPL-3.0 | `hypercar/`：CarPlay 输出（无线和有线），整套取自提交 2e60435。2026-12-30 起的改动：改为按需启动的模块，去掉更新检查、关于页、公开反馈入口、电动车和浏览器投屏服务，以及通讯录、通话记录、拨号权限；界面名称改为 HamzaCarLink |
| [carplay-usb-bridge](https://github.com/wenhelinlu/carplay-usb-bridge) | wenhelinlu | 内核模块 GPL-2.0，用户态程序 GPL-3.0 | `carplay-usb/`：有线 CarPlay 的 Root 组件源码，取自提交 b11fc05。改动：包名，以及安装和加载前核对内核版本 |
| [AionLink Open](https://github.com/codepdbh/aionlink-open) | codepdbh | GPL-3.0-or-later | ICCOA CarLink 手机端协议，参照提交 0c999df（v0.42）用 Rust 重写（`rust/src/iccoa/`），`iccoa/src/sharedTest` 保留原来的加密和帧格式代码作测试对照；`app` 的 `iccoa/` 里蓝牙配对、Wi-Fi 直连、会话流程和声音编码改写自它 |
| [OPPO 内核源码](https://github.com/oppo-source) | OPPO 及 Linux 内核贡献者 | GPL-2.0 | 编译 Find N3 的内核组件时使用其头文件和接口校验值，源码不包含在本仓库 |
| [mcarplay](https://github.com/wangxso/mcarplay)（v0.1.9-test.5） | Copyright (c) 2026 lizhihua | MIT | 有线 CarPlay 不用内核组件的方式、USB 接口查找与退回、按用户操作请求屏幕，参照它的做法用 Rust 和脚本重写；许可全文见 [licenses/mcarplay-MIT.txt](licenses/mcarplay-MIT.txt) |
| [CarPToCarL](https://github.com/jjuugk/CarPToCarL) / [CarDeck](https://github.com/shaonialife/cardeck) | 各自作者 | MIT | 仅参考其公开的 CarPlay 实测记录，没有使用其代码 |
| [Bouncy Castle](https://www.bouncycastle.org/) / [Shizuku API](https://github.com/RikkaApps/Shizuku-API) | 各自作者 | MIT | CarPlay 模块的依赖 |
| [HeadLink](https://github.com/headlink-app/headlink) | HeadLink 贡献者 | Apache-2.0 | 在虚拟屏幕上运行手机应用的做法（`apps/AppDisplayServer.kt`），改为由 Root 启动；亿连“应用在前台”状态的格式来自它的协议文档 |
| [HamzaLink](https://github.com/chelangu-svg/HamzaLink) | chelangu-svg，基于 HeadLink | Apache-2.0 | 液态玻璃的画法和镜片着色器（`ui/Glass.kt`），用 Compose 重写 |
| [QPlay](https://github.com/deku772/QPlay) | deku772 | AGPL-3.0 | 仅参考其公开的实测经验（声音通道状态的含义、安装包签名读取），没有使用其代码 |
| [Material Symbols](https://github.com/google/material-design-icons) | Google | Apache-2.0 | 界面图标 |
| [CarMode](https://github.com/tanzhiping01/CarMode) | tanzhiping01 | 源码未公开 | 仅参考界面布局和交互，没有使用其代码或素材 |
| [HamzaCarApp](https://github.com/chelangu-svg/HamzaCarApp) | chelangu-svg | GPL-3.0 | `app/src/main/assets/carwith-root.sh` 取自提交 829f9f8，改动写在文件开头；应用类型的判断方法也来自它 |

修改始于 2026 年 12 月。小米、CarWith、亿连、CarbitLink、CarLife、Android Auto 等名称属于各自的权利人，这里只用来说明兼容对象。

## 字体

- 站酷庆科黄油体（ZCOOL QingKe HuangYou），Copyright 2018 The ZCOOL QingKe HuangYou Project Authors，SIL Open Font License 1.1。只保留了常用字。许可全文见 `app/src/main/assets/licenses/ZCOOLQingKeHuangYou-OFL.txt`。
- Barlow Condensed，Copyright 2017 The Barlow Project Authors，SIL Open Font License 1.1。许可全文见 `app/src/main/assets/licenses/BarlowCondensed-OFL.txt`。
