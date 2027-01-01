package dev.caraalink.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.caraalink.settings.AppSettings.Output
import dev.caraalink.source.SourceId
import dev.caraalink.ui.theme.Headline
import dev.caraalink.ui.theme.Night
import dev.caraalink.ui.theme.Numbers
import io.github.hypercar.carplay.CarPlayControl

/** 首页需要的全部数据，界面本身不读系统状态，便于截图测试。 */
data class HomeModel(
    val ui: HomeUi,
    val sources: List<Choice<SourceId>>,
    val source: SourceId,
    val output: Output,
    /** 手机系统和安装包都满足时才显示 CarPlay 选项。 */
    val carPlay: Boolean,
    val wireless: Boolean,
    val carName: String?,
    /** 连上以后才有的读数。 */
    val resolution: String?,
    val fps: String?,
    val notice: String? = null,
    /** 已连接时实际使用的协议。 */
    val protocol: String? = null,
    /** 声音只能从手机出来时，该连的车载蓝牙名。 */
    val bluetooth: String? = null,
    /** 只有输出是 CarPlay 时才有。 */
    val carPlayInfo: CarPlayInfo? = null,
)

/** 首页上 CarPlay 特有的内容。 */
class CarPlayInfo(
    val needs: List<CarPlayControl.Need> = emptyList(),
    /** 车型名；有线不用选，为 null。 */
    val model: String? = null,
    val busy: Boolean = false,
    val canMakeDiscoverable: Boolean = false,
    val resetCar: String? = null,
    /** 手机车联要用户自己点开时显示入口。 */
    val openPhoneApp: Boolean = false,
)

class HomeActions(
    val onStart: () -> Unit = {},
    val onStop: () -> Unit = {},
    val onSource: (SourceId) -> Unit = {},
    val onOutput: (Output) -> Unit = {},
    val onWireless: (Boolean) -> Unit = {},
    val onPickCar: () -> Unit = {},
    val onHelp: () -> Unit = {},
    val onNeed: (CarPlayControl.Need) -> Unit = {},
    val onModel: () -> Unit = {},
    val onMakeDiscoverable: () -> Unit = {},
    val onResetPairing: () -> Unit = {},
    val onOpenPhoneApp: () -> Unit = {},
    val onBluetooth: () -> Unit = {},
)

@Composable
fun HomeScreen(m: HomeModel, a: HomeActions) {
    var road by remember { mutableIntStateOf(Int.MAX_VALUE) }
    Scrolling(110, nightUntil = { road }) { HomeContent(m, a) { road = it } }
}

@Composable
private fun HomeContent(m: HomeModel, a: HomeActions, onRoadHeight: (Int) -> Unit) {
    val sourceTitle = m.sources.firstOrNull { it.value == m.source }?.label ?: m.source.title
    var picking by remember { mutableStateOf<Pick?>(null) }
    Box(Modifier.onSizeChanged { onRoadHeight(it.height) }) { Road(m, a, sourceTitle) { picking = it } }
    Column(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
        Appear((m.resolution to m.fps).takeIf { m.ui.active && (m.resolution != null || m.fps != null) }) { (resolution, fps) -> Readings(resolution, fps) }
        Appear(m.bluetooth.takeIf { m.ui.active }) { Section("声音") { ValueRow(it, "去连接", "声音正从手机播放。连接蓝牙后，从车上播放", onClick = a.onBluetooth) } }
        Reveal(!m.ui.active) { Preparations(m, a) }
        Section {
            ValueRow("连接帮助", "查看", onClick = a.onHelp)
        }
    }
    when (picking) {
        Pick.SOURCE -> ChoiceSheet("车联来源", m.sources, m.source, { picking = null }, a.onSource)
        Pick.OUTPUT -> ChoiceSheet("输出协议", outputs(m.carPlay), m.output, { picking = null }, a.onOutput)
        null -> {}
    }
}

/** 还没连车时告诉用户下一步做什么。 */
fun idleHint(output: Output, wireless: Boolean) = when {
    output == Output.LOCAL -> "在手机上预览，不需要连接车机"
    output == Output.AUTO -> "插线后自动识别；没有数据线时查找附近的车机"
    output == Output.ICCOA || output == Output.CARBITLINK && wireless -> "请让车机停在手机互联页面，再点“开始连接”"
    else -> "用数据线连接车机，再点“开始连接”"
}

private enum class Pick { SOURCE, OUTPUT }

/** 顶上那块夜路：手机在左，车机在右，点名字就能换。 */
@Composable
private fun Road(m: HomeModel, a: HomeActions, sourceTitle: String, onPick: (Pick) -> Unit) = CompositionLocalProvider(LocalContentColor provides Color.White) {
    val dark = isSystemInDarkTheme()
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp)).background(if (dark) Night.DeepSky else Night.Sky).statusBarsPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(bottom = 24.dp)) {
            Text("HamzaCarLink", Modifier.padding(start = 24.dp, top = 18.dp, bottom = 14.dp), fontSize = 25.sp, fontFamily = Numbers, color = Color.White)
            RoadArt(m.ui.step, m.ui.active, m.ui.problem, dark, Modifier.fillMaxWidth().height(168.dp))
            Row(Modifier.padding(horizontal = 12.dp).padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                End("手机", m.source.short, !m.ui.active, TextAlign.Start, Modifier.weight(1f)) { onPick(Pick.SOURCE) }
                End("车机", m.protocol ?: m.output.title.removeSuffix(" 车机"), !m.ui.active, TextAlign.End, Modifier.weight(1f)) { onPick(Pick.OUTPUT) }
            }
            FadeText(m.ui.title, Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 20.dp), TextStyle(fontSize = 46.sp, lineHeight = 50.sp, fontFamily = Headline), if (m.ui.problem) Night.Warn else Color.White)
            FadeText(m.ui.detail, Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 4.dp), TextStyle(fontSize = 15.sp, lineHeight = 22.sp), Color.White.copy(alpha = 0.78f))
            Appear(m.notice) { FadeText(it, Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 10.dp), TextStyle(fontSize = 15.sp, lineHeight = 22.sp), Night.Warn) }
            Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 20.dp)) {
                Reveal(m.carPlayInfo?.canMakeDiscoverable == true) { BigButton("让车机找到手机", Modifier.padding(bottom = 10.dp), accent = true, onClick = a.onMakeDiscoverable) }
                Reveal(m.carPlayInfo?.openPhoneApp == true) { BigButton("打开$sourceTitle", Modifier.padding(bottom = 10.dp), accent = true, onClick = a.onOpenPhoneApp) }
                Appear(m.carPlayInfo?.resetCar) { ResetPairingButton("重新和 $it 配对", a.onResetPairing) }
                Crossfade(m.ui.active to (m.output == Output.LOCAL), animationSpec = tween(RESIZE_MS), label = "main") { (active, local) ->
                    if (active) BigButton("断开连接", enabled = m.carPlayInfo?.busy != true, quiet = true, onClick = a.onStop)
                    else BigButton(if (local) "打开本机显示" else "开始连接", accent = true, onClick = a.onStart)
                }
            }
        }
    }
}

/** 路的一头：小字是它的身份，大字是当前选的，能换时带一个小三角。 */
@Composable
private fun End(who: String, name: String, canChange: Boolean, align: TextAlign, modifier: Modifier, onClick: () -> Unit) = Column(
    modifier.clip(RoundedCornerShape(10.dp)).then(if (canChange) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier).heightIn(min = 52.dp).padding(horizontal = 12.dp, vertical = 6.dp),
) {
    Text(who, Modifier.fillMaxWidth(), fontSize = 13.sp, textAlign = align, color = Color.White.copy(alpha = 0.6f))
    FadeText(if (canChange) "$name ▾" else name, Modifier.fillMaxWidth(), TextStyle(fontSize = 19.sp, lineHeight = 27.sp, textAlign = align), Color.White, resize = false, maxLines = 1)
}

/** 连上以后像仪表一样的两个读数。 */
@Composable
private fun Readings(resolution: String?, fps: String?) {
    Row(Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp), verticalAlignment = Alignment.Bottom) {
        if (resolution != null) Reading("分辨率", resolution)
        Spacer(Modifier.weight(1f))
        if (fps != null) Reading("帧率", fps)
    }
}

@Composable
private fun Reading(name: String, value: String) = Column {
    Text(value, fontSize = 46.sp, lineHeight = 48.sp, fontFamily = Numbers, color = MaterialTheme.colorScheme.onBackground)
    Text(name, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** 没连上时，这种连法还要准备的东西。 */
@Composable
private fun Preparations(m: HomeModel, a: HomeActions) {
    Appear(m.carPlayInfo?.needs?.takeIf { it.isNotEmpty() }) { needs ->
        Section("连接前需要") {
            Column(Modifier.smoothHeight()) {
                needs.forEachIndexed { i, need ->
                    if (i > 0) RowDivider()
                    ValueRow(need.title, if (need == CarPlayControl.Need.PERMISSIONS || need == CarPlayControl.Need.OVERLAY) "去允许" else "去打开", need.note) { a.onNeed(need) }
                }
            }
        }
    }
    Appear(m.carPlayInfo?.model) { Section { ValueRow("车型", it, onClick = a.onModel) } }
    Reveal(m.output == Output.AUTO || m.output == Output.ICCOA) {
        Section { ValueRow("附近的车机", "查找", if (m.output == Output.AUTO) "没有数据线时使用" else null, onClick = a.onPickCar) }
    }
    Reveal(m.output == Output.CARBITLINK) {
        Section {
            PickRow("连接方式", null, listOf(Choice(false, "有线", "推荐，首次连接请先用有线"), Choice(true, "无线", "实验功能，建议先用有线确认车机兼容")), m.wireless, onPick = a.onWireless)
            Reveal(m.wireless) { ValueRow("无线车机", m.carName ?: "未选择", onClick = a.onPickCar) }
        }
    }
}

private fun outputs(carPlay: Boolean) = listOfNotNull(
    Choice(Output.AUTO, Output.AUTO.title, "自动识别车机类型。CarPlay 需要手动选择"),
    Choice(Output.CARBITLINK, Output.CARBITLINK.title, "适用于亿连、EasyConnection 和 QDLink 车机"),
    Choice(Output.ICCOA, Output.ICCOA.title, "实验功能，需要输入车机上的配对码"),
    Choice(Output.ANDROID_AUTO, Output.ANDROID_AUTO.title, "实验功能，仅有线，部分原厂车机不接受"),
    Choice(Output.CARPLAY_WIRELESS, Output.CARPLAY_WIRELESS.title, "实验功能，车机需支持无线 CarPlay").takeIf { carPlay },
    Choice(Output.CARPLAY_WIRED, Output.CARPLAY_WIRED.title, "实验功能，需要 Root").takeIf { carPlay },
    Choice(Output.LOCAL, Output.LOCAL.title, "在手机上预览，不需要车机"),
)
