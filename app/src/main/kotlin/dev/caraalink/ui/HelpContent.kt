package dev.caraalink.ui

import dev.caraalink.carplay.CarPlayOutput
import dev.caraalink.phone.PhoneBrand
import dev.caraalink.settings.AppSettings.Output
import dev.caraalink.source.CarLifeApp
import dev.caraalink.source.SourceId

class HelpItem(val title: String, val text: String)

class HelpSection(val title: String, val items: List<HelpItem>)

/** 连接帮助：只讲当前选的车联来源和输出协议，别的来源一概不提。 */
fun helpFor(source: SourceId, output: Output, phone: PhoneBrand = PhoneBrand.current(), system: String = phone.systemName()): List<HelpSection> {
    val app = CarLifeApp.entries.firstOrNull { it.source == source }
    return listOf(
        HelpSection(if (source == SourceId.TEST_PATTERN) "测试画面" else "先在手机上设好 ${source.title}", numbered(sourceSteps(source, app, phone, system))),
        HelpSection(if (output == Output.LOCAL) "在手机上预览" else "再连车机：${output.title}", numbered(outputSteps(source, output))),
        HelpSection("遇到问题", problems(source, app, output, phone)),
    )
}

private fun numbered(steps: List<HelpItem>) = steps.mapIndexed { i, s -> HelpItem("${i + 1}. ${s.title}", s.text) }

private fun sourceSteps(source: SourceId, app: CarLifeApp?, phone: PhoneBrand, system: String): List<HelpItem> = when (source) {
    SourceId.CARWITH -> listOf(
        HelpItem("打开 CarWith", "手机设置 → 更多连接 → CarWith，打开开关。菜单名称可能随系统版本略有不同。"),
        HelpItem("安装 CarLife 连接插件", "在 CarWith 页面里安装“CarLife 连接”插件，按提示完成一次授权。"),
        background(phone, system),
    )
    SourceId.OPPO_CAR -> listOf(
        HelpItem("启用 Car+", "在手机的系统设置里搜索“车联”或“Car+”，把它打开，按提示完成授权。"),
        background(phone, system),
    )
    SourceId.ANDROID_AUTO -> listOf(
        HelpItem("打开开发者模式", "进入 Android Auto 设置，拉到最下面，连续点“版本”10 次，弹出提示时点确定。只需要做一次。"),
        HelpItem("启动车机服务器", "还在 Android Auto 设置里，点右上角 ⋮，选“启动车机服务器”（英文是 Start head unit server）。"),
        HelpItem("手机重启后", "车机服务器会停掉，要再启动一次。忘了也没关系，连车时会有通知提醒。"),
    )
    SourceId.GOOGLE_MAPS -> listOf(
        HelpItem("先在手机上打开一次", "打开谷歌地图，登录账号并允许定位。"),
        HelpItem("允许 Root", "设置 → Root 权限管理，打开“使用 Root”，Root 管理器弹窗时点允许。"),
        HelpItem("调整大小", "车机上的字太大或太小，改设置里的“谷歌地图界面大小”。"),
    )
    SourceId.TEST_PATTERN -> listOf(
        HelpItem("手机上不用设置", "它只用来检查车机能不能连上，画面和触摸准不准。都正常以后，回首页换成平时要用的来源。"),
    )
    else -> listOf(
        HelpItem("连接时点一下“开始连接”", "点本应用的“开始连接”后，会打开${app?.label.orEmpty()}。" + app?.guide.orEmpty()),
        HelpItem("每次都要点", "${app?.label.orEmpty()}要求手动确认，所以每次连接都要重复上一步。"),
    )
}

private fun background(phone: PhoneBrand, system: String) = HelpItem("允许后台打开", "在本应用的设置 → 后台运行里允许悬浮窗，以后插车就不用再点通知。" +
    phone.popupPath?.let { "$system 还要允许“后台弹出界面”，在$it。" }.orEmpty())

private fun outputSteps(source: SourceId, output: Output): List<HelpItem> {
    if (output.isCarPlay) CarPlayOutput.unsupported(source, output == Output.CARPLAY_WIRED)?.let {
        return listOf(HelpItem("这个组合用不了", "$it。请回首页换一个来源，或换一种输出协议。"))
    }
    val steps = when (output) {
        Output.AUTO -> listOf(
            HelpItem("有线", "车机停在手机互联页面，用能传数据的线连接。应用会自己认出亿连、QDLink 或 Android Auto。"),
            HelpItem("无线", "不插线，点首页的“附近的车机”，选你的车。"),
            HelpItem("车机只有 CarPlay", "自动认不出来，请在输出协议里手动选 CarPlay。"),
        )
        Output.CARBITLINK -> listOf(
            HelpItem("打开车机的亿连页面", "手机连好车载蓝牙，车机停在亿连或手机互联页面。"),
            HelpItem("连接", "有线用能传数据的线插上；无线点首页的“无线车机”选你的车。"),
            HelpItem("选择应用", "手机弹出选择应用时选“HamzaCarLink”，并勾选始终。"),
        )
        Output.ICCOA -> listOf(
            HelpItem("打开蓝牙和 Wi-Fi", "不用加入任何网络。车机停在 CarLink 连接页面。"),
            HelpItem("选车并配对", "在“附近的车机”里点它，输入车机上显示的六位数字。每次连接都要重新输入。"),
        )
        Output.ANDROID_AUTO -> listOf(
            HelpItem("插线", "手机连好车载蓝牙，用能传数据的线连接。"),
            HelpItem("打开车机上的 Android Auto", "车机没有自动切过去时，在车机屏幕上点 Android Auto 图标。"),
        )
        Output.CARPLAY_WIRELESS -> listOf(
            HelpItem("补齐首页的提示", "首页列出“连接前还差”时，逐项点开打开。车型不确定就选“通用车型”。"),
            HelpItem("开始连接", "点“开始连接”，再到车机上打开 CarPlay，选择这台手机。"),
        )
        Output.CARPLAY_WIRED -> listOf(
            HelpItem("允许 Root", "有线 CarPlay 需要 Root，Root 管理器弹窗时点允许。"),
            HelpItem("插线并开始连接", "点“开始连接”，等 30 秒。车机没有自动切过去时，在车机屏幕上点 CarPlay 图标。"),
            HelpItem("拔线前先断开", "一定先点“断开连接”再拔线，否则手机可能重启。"),
        )
        Output.LOCAL -> listOf(HelpItem("点“打开本机显示”", "不用连车。能看到画面并点得动，说明手机这边没有问题。"))
    }
    return if (source == SourceId.TEST_PATTERN || output == Output.LOCAL) steps
    else steps + HelpItem("第一次连不上", "把来源换成“测试画面”再连一次。能看到测试画面，说明车机没问题，要检查的是手机上的${source.title}。")
}

private fun problems(source: SourceId, app: CarLifeApp?, output: Output, phone: PhoneBrand): List<HelpItem> = buildList {
    val usb = output == Output.AUTO || output == Output.CARBITLINK
    if (usb) add(HelpItem("插上车机没有反应", "换一根能传数据的线。手机上装有亿连应用的，先停用它，免得抢占连接。"))
    if (app != null) {
        add(HelpItem("一直显示正在启动 ${app.label}", if (app.guided) "看手机上是不是停在${app.label}页面，等你点“开始连接”。"
            else "看手机通知栏有没有“点按启动 ${app.label}”，有就点一下。"))
    }
    if (source == SourceId.ANDROID_AUTO) {
        add(HelpItem("提示 Android Auto 没有响应", "进入 Android Auto 设置，点右上角 ⋮，先停止车机服务器，再重新启动。"))
        add(HelpItem("右上角 ⋮ 里没有启动车机服务器", "开发者模式没有打开，回到第 1 步，多点几次“版本”。"))
    }
    if (source == SourceId.GOOGLE_MAPS) add(HelpItem("手机上的谷歌地图不见了", "谷歌地图同一时间只能在一处显示，连车后会移到车机上，断开就恢复。"))
    if (output == Output.ANDROID_AUTO) add(HelpItem("提示车机不接受证书", "这台车只认谷歌的证书，用不了这种方式，请换一种输出协议。"))
    if (output.isCarPlay) add(HelpItem("连上了但没有画面", "在车机屏幕上找 CarPlay 图标或手机卡片，点一下。"))
    if (app != null && usb) {
        add(HelpItem("没有声音", "手机要连着车载蓝牙，车机音源选蓝牙。还是没有，把“音频输出方式”改成“由HamzaCarLink播放”。"))
        add(HelpItem("声音出现两遍", "把“音频输出方式”改成“由音乐应用直接播放”。"))
    }
    if (source == SourceId.ANDROID_AUTO && usb) add(HelpItem("没有声音", "手机要连着车载蓝牙，车机音源选蓝牙。"))
    if (!output.isCarPlay && output != Output.LOCAL) add(HelpItem("触摸位置有偏差",
        if (source == SourceId.TEST_PATTERN) "点画面中间的“触控校准”，依次点准两个十字。" else "来源换成“测试画面”连接车机，点“触控校准”，依次点准两个十字。"))
    if (output != Output.LOCAL) add(HelpItem("息屏后中断", "设置 → 后台运行，豁免电池优化" + (phone.background?.let { "，再按提示设好“${it.title}”。" } ?: "。")))
    if (isEmpty()) add(HelpItem("看不到画面", if (source == SourceId.GOOGLE_MAPS) "确认 Root 已经允许。" else "返回后重新打开一次，还不行就导出日志。"))
}
