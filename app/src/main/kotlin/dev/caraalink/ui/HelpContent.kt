package dev.caraalink.ui

import dev.caraalink.carplay.CarPlayOutput
import dev.caraalink.phone.PhoneBrand
import dev.caraalink.settings.AppSettings.Output
import dev.caraalink.source.CarLifeApp
import dev.caraalink.source.SourceId

class HelpItem(val title: String, val text: String)

/** [steps] 为 true 时要按顺序做，否则是一条条问题。 */
class HelpSection(val title: String, val items: List<HelpItem>, val steps: Boolean = true)

/** 连接帮助：只讲当前选的车联来源和输出协议，别的来源一概不提。 */
fun helpFor(source: SourceId, output: Output, phone: PhoneBrand = PhoneBrand.current(), system: String = phone.systemName()): List<HelpSection> {
    val app = CarLifeApp.entries.firstOrNull { it.source == source }
    return listOf(
        HelpSection("手机设置", sourceSteps(source, app, phone, system)),
        HelpSection(if (output == Output.LOCAL) "手机预览" else "连接车机", outputSteps(source, output)),
        HelpSection("常见问题", problems(source, app, output, phone), steps = false),
    )
}

private fun sourceSteps(source: SourceId, app: CarLifeApp?, phone: PhoneBrand, system: String): List<HelpItem> = when (source) {
    SourceId.CARWITH -> listOf(
        HelpItem("打开 CarWith", "手机设置 → 更多连接 → CarWith。菜单名称可能随系统版本不同。"),
        HelpItem("安装“CarLife 连接”插件", "在 CarWith 页面中安装，并按提示完成授权。只需一次。"),
        background(phone, system),
    )
    SourceId.OPPO_CAR -> listOf(
        HelpItem("打开 Car+", "在手机设置中搜索“车联”或“Car+”，打开后按提示授权。"),
        background(phone, system),
    )
    SourceId.ANDROID_AUTO -> listOf(
        HelpItem("打开开发者模式", "进入 Android Auto 设置，在页面底部连续点“版本”10 次，并在弹窗中确认。只需一次。"),
        HelpItem("启动车机服务器", "在同一页面点右上角 ⋮，选“启动车机服务器”（Start head unit server）。"),
        HelpItem("手机重启后需再次启动", "重启后车机服务器会停止。连接车机时，应用会发送通知提醒。"),
    )
    SourceId.GOOGLE_MAPS -> listOf(
        HelpItem("在手机上打开谷歌地图", "登录账号，并允许定位。"),
        HelpItem("允许 Root", "在本应用的设置中点“Root”，打开开关并允许授权。"),
        HelpItem("调整界面大小", "在设置的“谷歌地图界面大小”中调整。"),
    )
    SourceId.TEST_PATTERN -> listOf(
        HelpItem("手机无需设置", "测试画面用于检查车机连接和触控。确认正常后，请在首页改回常用的来源。"),
    )
    else -> listOf(
        HelpItem("在手机上确认连接", "开始连接后，会打开${app?.label?.afterText().orEmpty()}。" + app?.guide.orEmpty()),
        HelpItem("每次连接都需确认", "${app?.label.orEmpty()}要求手动确认，应用无法代为操作。"),
    )
}

private fun background(phone: PhoneBrand, system: String) = HelpItem("允许后台打开", "在本应用设置的“后台运行”中允许悬浮窗，连接车机时即可自动打开。" +
    phone.popupPath?.let { "$system 还需允许“后台弹出界面”：$it。" }.orEmpty())

private fun outputSteps(source: SourceId, output: Output): List<HelpItem> {
    if (output.isCarPlay) CarPlayOutput.unsupported(source, output == Output.CARPLAY_WIRED)?.let {
        return listOf(HelpItem("当前组合不支持", "$it。请在首页更换来源或输出协议。"))
    }
    val steps = when (output) {
        Output.AUTO -> listOf(
            HelpItem("有线连接", "让车机停在手机互联页面，用数据线连接。可自动识别亿连、QDLink 和 Android Auto。"),
            HelpItem("无线连接", "点首页的“附近的车机”，选择你的车。"),
            HelpItem("CarPlay 车机", "无法自动识别，请在首页手动选择 CarPlay。"),
        )
        Output.CARBITLINK -> listOf(
            HelpItem("打开车机的亿连页面", "手机先连接车载蓝牙，再让车机停在亿连或手机互联页面。"),
            HelpItem("连接", "有线请使用支持数据传输的线；无线请在首页的“无线车机”中选择。"),
            HelpItem("选择应用", "手机弹出选择时，选 HamzaCarLink 并勾选“始终”。"),
        )
        Output.ICCOA -> listOf(
            HelpItem("打开蓝牙和 Wi-Fi", "不必加入网络。让车机停在 CarLink 连接页面。"),
            HelpItem("选择车机并输入配对码", "在“附近的车机”中选择，输入车机上的六位数字。每次连接都会更新。"),
        )
        Output.ANDROID_AUTO -> listOf(
            HelpItem("用数据线连接", "手机先连接车载蓝牙，再插上支持数据传输的线。"),
            HelpItem("打开 Android Auto", "车机没有自动切换时，在车机屏幕上点 Android Auto 图标。"),
        )
        Output.CARPLAY_WIRELESS -> listOf(
            HelpItem("完成首页列出的准备项", "不确定车型时，选“通用车型”。"),
            HelpItem("开始连接", "再到车机上打开 CarPlay，选择这台手机。"),
        )
        Output.CARPLAY_WIRED -> listOf(
            HelpItem("允许 Root", "在 Root 管理器的弹窗中点允许。"),
            HelpItem("插线并开始连接", "等待约 30 秒。车机没有自动切换时，点屏幕上的 CarPlay 图标。"),
            HelpItem("拔线前先断开", "请先点“断开连接”再拔线，否则手机可能重启。"),
        )
        Output.LOCAL -> listOf(HelpItem("点“打开本机显示”", "无需连接车机。画面和触摸都正常，说明手机端没有问题。"))
    }
    return if (source == SourceId.TEST_PATTERN || output == Output.LOCAL) steps
    else steps + HelpItem("首次连接失败时", "将来源改为“测试画面”再连。画面正常说明车机没有问题，请检查手机上的${source.title.afterText()}。")
}

private fun problems(source: SourceId, app: CarLifeApp?, output: Output, phone: PhoneBrand): List<HelpItem> = buildList {
    val usb = output == Output.AUTO || output == Output.CARBITLINK
    if (usb) add(HelpItem("插线后没有反应", "请更换支持数据传输的线。手机上装有亿连应用时，请先停用，以免占用连接。"))
    if (app != null) {
        add(HelpItem("一直显示正在启动${app.label.afterText()}", if (app.guided) "请在手机的${app.label.afterText()}页面点“开始连接”。"
            else "请在手机通知中点“打开${app.label.afterText()}”。"))
    }
    if (source == SourceId.ANDROID_AUTO) {
        add(HelpItem("Android Auto 没有响应", "进入 Android Auto 设置，点右上角 ⋮，停止后重新启动车机服务器。"))
        add(HelpItem("⋮ 里没有“启动车机服务器”", "开发者模式未打开，请重新执行第 1 步。"))
    }
    if (source == SourceId.GOOGLE_MAPS) add(HelpItem("手机上的谷歌地图不见了", "谷歌地图同一时间只能在一处显示，断开后恢复。"))
    if (output == Output.ANDROID_AUTO) add(HelpItem("车机不接受证书", "这台车机只接受谷歌的证书，请更换输出协议。"))
    if (output.isCarPlay) add(HelpItem("已连接但没有画面", "在车机屏幕上点 CarPlay 图标或手机卡片。"))
    if (app != null && usb) {
        add(HelpItem("没有声音，或声音从手机播放", "亿连车机通过蓝牙播放声音，插着数据线也需连接车载蓝牙，并将车机音源选为蓝牙。仍无声音时，将“音频输出”改为 HamzaCarLink。"))
        add(HelpItem("声音重复", "将设置中的“音频输出”改为“音乐应用”。"))
    }
    if (source == SourceId.ANDROID_AUTO && usb) add(HelpItem("没有声音，或声音从手机播放", "亿连车机通过蓝牙播放声音，插着数据线也需连接车载蓝牙，并将车机音源选为蓝牙。"))
    if (!output.isCarPlay && output != Output.LOCAL) add(HelpItem("触摸位置有偏差",
        if (source == SourceId.TEST_PATTERN) "点画面中间的“触控校准”，依次点准两个十字。" else "将来源改为“测试画面”并连接，点“触控校准”，依次点准两个十字。"))
    if (output != Output.LOCAL) add(HelpItem("息屏后中断", "在设置的“后台运行”中豁免电池优化" + (phone.background?.let { "，并设置“${it.title}”。" } ?: "。")))
    if (isEmpty()) add(HelpItem("看不到画面", if (source == SourceId.GOOGLE_MAPS) "请确认 Root 已授权。" else "请返回后重新打开；仍无画面时，请导出日志。"))
}
