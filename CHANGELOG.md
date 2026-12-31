# 更新记录

## [1.5.1](https://github.com/chelangu-svg/HamzaCarLink/releases/tag/v1.5.1)

- 修正第一次连接时画面闪一下就退出、过几秒才重新出来：点“开始连接”后系统又补送一次“车机已插入”，应用把刚连上的会话停掉重来了
- 亿连：修正手机一放音乐，车机就退出投屏。以前没有像官方应用那样持续告诉车机“正在前台”，现在补上了（待实车确认）
- 声音：没连蓝牙时，音乐会被手机车联又收回去，听不到；现在明确指定从蓝牙、耳机或手机扬声器出声，中途连上或断开蓝牙会跟着切换
- 日志会记下应用上次退出的原因，方便查闪退

## [1.5](https://github.com/chelangu-svg/HamzaCarLink/releases/tag/v1.5)

- 新增输出“无线 CarLink”（实验）：连接支持 ICCOA CarLink 的车机，画面、声音和触摸都走无线，输入车机上的六位配对码即可，不需要 Root
- 新增输出“自动”，新安装默认使用：插着线时按车机自动选亿连、QDLink 或 Android Auto，没插线时在附近找亿连和 CarLink 车机。CarPlay 仍要手动选
- 设置页跟着车联来源走：只列出当前来源用得上的选项和通用选项
- 来源列表固定显示荣耀车联和 vivo Jovi InCar，手机上没有时会说明原因
- “附近的车机”把亿连和 CarLink 车机放在同一个列表里
- 有线 CarPlay（实验，需要 Root）：增加 OPPO Find N3 的内核组件（内核 5.15.197，ColorOS 17.0.0.100），和小米 MIX Flip 2 的各自独立，互不影响
- 有线 CarPlay（实验）：没有专用组件的手机，改用系统自带的 USB 功能，不加载内核组件，可以试更多机型
- 有线 CarPlay：自动识别手机的 USB 接口，认不出就不动；手机变成给车机供电时马上退回；断开后 USB 没恢复会请系统重建
- CarPlay：点“开始连接”时按用户操作向车机要屏幕，车机停在自己的页面时也能切过来；自动连接不抢屏幕
- 有线 CarPlay：拿到屏幕后再送画面，来回切换车机界面时重新建立画面；测试画面按车机屏幕大小画，不再拉伸

## [1.4.6](https://github.com/chelangu-svg/HamzaCarLink/releases/tag/v1.4.6)

- 来源列表固定显示 OPPO Car+（OPPO、一加、真我手机自带），手机上没有时会说明原因
- 有线 CarPlay 可以用 OPPO Car+ 作为来源

## 1.4.5 · 测试版

- 有线 CarPlay：USB、车机认证和投屏三个环节报同一个手机身份，之前各报各的，车机可能认不出是同一台手机
- 有线 CarPlay：日志记录车机声明的显示能力

## 1.4.4 · 测试版

- 有线 CarPlay：通过车机认证后，主动查找车机的投屏网络和端口，不再依赖 Shizuku
- 有线 CarPlay：连接期间在通知栏保持运行，避免应用被系统冻结后车机断开
- 选了有线 CarPlay 时，插线不会再自动启动 Android Auto
- Android Auto：修正车机重复通知“显示画面”时的处理；画面卡住时会重新开始送画面，不再一直占满数据线
- Android Auto：连接失败的提示改成能照着做的中文

## 1.4.3 · 测试版

- 有线 CarPlay：切换后如果手机系统把 USB 角色抢回去，会重新切换；连不上时首页说明断在哪一步，日志里带上 USB 的详细记录

## 1.4.2 · 测试版

- 有线 CarPlay 的 Root 组件放进应用，不用再刷模块、不用重启；目前适配小米 MIX Flip 2（内核 6.6.118）
- 断开后把 USB 恢复成原来的用途

## [1.4.1](https://github.com/chelangu-svg/HamzaCarLink/releases/tag/v1.4.1)

- CarPlay 不再跳到另一个界面：连接、断开和状态都在首页，和其他车机一样操作
- 缺权限、没开蓝牙时，首页会列出还差什么，点一下就能去打开
- 车型放进二级页面，设置里只留用得上的几项；去掉 CarPlay 的日志页，默认不记日志
- 所有车联来源合并成一份列表，当前输出用不了的会变灰并说明原因
- 名称统一为 HamzaCarLink
- “关于”页更简洁

## [1.4](https://github.com/chelangu-svg/HamzaCarLink/releases/tag/v1.4)

- 新增 Android Auto 车机输出（实验，有线）：插上支持 Android Auto 的车机会自动识别；声音经数据线送到车机。很多原厂车机只认谷歌证书，可能拒绝连接；有证书的可以在“设置”里导入
- 新增无线 CarPlay、有线 CarPlay 输出（实验），来自开源项目 HyperCar。需要 Android 12；无线不需要 Root；有线还需要 Root 和为这台手机内核编译的组件，组件要另外编译，安装包里不带
- 新增车联来源（实验）：vivo Jovi InCar、荣耀车联、三星 Carlink、独立安装的百度 CarLife+。手机上装了才会显示，需要在它们的页面里点一次“开始连接”
- 自动识别对方的 CarLife 版本，支持旧的不加密版本
- 修复开启“视频直通（实验）”时，刚出画面的一小段时间点击没有反应

## [1.3.1](https://github.com/chelangu-svg/HamzaCarLink/releases/tag/v1.3.1)

- “关于”页更简洁：去掉项目列表，只留检查更新和许可

## [1.3](https://github.com/chelangu-svg/HamzaCarLink/releases/tag/v1.3)

- 首页、设置、关于之间可以左右滑动切换，页面和底部菜单的玻璃滴一起跟手移动
- 按住底部菜单左右拖时，页面也会跟着动
- 打开和退出子页面有推入、退回动画
- 首页顶部加上应用图标

## [1.2](https://github.com/chelangu-svg/HamzaCarLink/releases/tag/v1.2)

- 全新液态玻璃界面：通透卡片、边缘高光、柔光背景，深色模式一起换新
- 底部菜单改成悬浮玻璃：能透出并折射后面的内容，选中项会弹着滑过去，也可以按住左右拖
- 应用内更新：在“关于”页下载新版本，核对校验值和签名后打开系统安装界面
- 连接 CarWith 时，会请手机打开导航等声音通道；已暂停的音乐不会被自动播放
- 日志增加手机各声音通道的状态，方便排查没有声音的问题

从 1.1 升级需要手动下载安装一次，设置会保留。

## [1.1](https://github.com/chelangu-svg/HamzaCarLink/releases/tag/v1.1) · 2026-12-29

首个公开版本。

- 车联来源：小米 CarWith、谷歌地图（需要 Root）、测试画面
- 输出：亿连 CarBitLink（有线 / 无线）、本机显示
- 车机触摸反控、触控校准、断线重连
- “关于”页检查更新
