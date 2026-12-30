# 署名与来源

HamzaCarLink 以 **GPL-3.0** 发布，全文见 [LICENSE](LICENSE)。再分发时须保留本文件并提供完整源码。

| 项目 | 作者 | 许可证 | 在本项目中的使用 |
|---|---|---|---|
| [AA-Bridge](https://github.com/alimorgaan/AA-Bridge) | Ali Morgan | GPL-3.0 | 工程基础。CarBitLink / QDLink 协议、USB 与无线传输、编码器、Android Auto 会话沿用其代码；会话、显示、界面做了重写。`docs/CarbitLink-Protocol.md` 为其原文。 |
| [CarAALink](https://github.com/JObersi10/CarAALink) | JObersi10 | 随 AA-Bridge | AA-Bridge 的上游 |
| [HyperCar](https://github.com/fw867/hypercar) | fw867 | GPL-3.0 | `carlife` 模块的 CarLife 4.1 协议细节与状态机，用 Kotlin 重新实现 |
| [AARE](https://github.com/prototux/AARE) | prototux 及贡献者 | GPL-3.0-or-later | `aap/`：Android Auto 手机端协议，取自提交 9a82bb0，去掉无线部分并为 Kotlin 1.9 做了小改；其中 protobuf 定义来自 aasdk。尚未接入构建 |
| [HeadLink](https://github.com/headlink-app/headlink) | HeadLink 贡献者 | Apache-2.0 | 在虚拟屏幕上运行手机应用的做法（`apps/AppDisplayServer.kt`），改为由 Root 启动 |
| [HamzaLink](https://github.com/chelangu-svg/HamzaLink) | chelangu-svg，基于 HeadLink | Apache-2.0 | 液态玻璃的画法和镜片着色器（`ui/Glass.kt`），用 Compose 重写 |
| [QPlay](https://github.com/deku772/QPlay) | deku772 | AGPL-3.0 | 仅参考其公开的实测经验（声音通道状态的含义、安装包签名读取），没有使用其代码 |
| [Material Symbols](https://github.com/google/material-design-icons) | Google | Apache-2.0 | 界面图标 |
| [CarMode](https://github.com/tanzhiping01/CarMode) | tanzhiping01 | 源码未公开 | 仅参考界面布局和交互，没有使用其代码或素材 |

修改始于 2026 年 12 月。小米、CarWith、亿连、CarbitLink、CarLife、Android Auto 等名称属于各自的权利人，这里只用来说明兼容对象。
