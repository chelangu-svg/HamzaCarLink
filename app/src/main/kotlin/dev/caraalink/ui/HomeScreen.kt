package dev.caraalink.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.caraalink.R
import dev.caraalink.settings.AppSettings.Output
import dev.caraalink.source.SourceId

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
    val resolution: String,
    val fps: String,
    val notice: String? = null,
)

class HomeActions(
    val onStart: () -> Unit = {},
    val onStop: () -> Unit = {},
    val onSource: (SourceId) -> Unit = {},
    val onOutput: (Output) -> Unit = {},
    val onWireless: (Boolean) -> Unit = {},
    val onPickCar: () -> Unit = {},
    val onHelp: () -> Unit = {},
)

@Composable
fun HomeScreen(m: HomeModel, a: HomeActions) = Page("HamzaCarLink", "把手机自带的车联画面送到原厂车机", logo = true) {
    val colors = MaterialTheme.colorScheme
    val sourceTitle = m.sources.firstOrNull { it.value == m.source }?.label ?: m.source.title
    Row(Modifier.padding(start = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).background(if (m.ui.problem) colors.error else colors.primary, CircleShape))
        Text("$sourceTitle · 输出到 ${m.output.title}", Modifier.padding(start = 9.dp), fontSize = 14.sp, color = colors.onSurfaceVariant)
    }
    Section {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Column {
                Text(m.ui.title, fontSize = 34.sp, fontWeight = FontWeight.Bold, color = if (m.ui.problem) colors.error else colors.onSurface)
                Text(m.ui.detail, Modifier.padding(top = 4.dp), fontSize = 14.sp, lineHeight = 20.sp, color = colors.onSurfaceVariant)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                repeat(HomeUi.STEPS) { i ->
                    Box(Modifier.weight(1f).height(5.dp).background(if (i < m.ui.step) colors.primary else colors.onSurface.copy(alpha = 0.1f), CircleShape))
                }
            }
            if (m.notice != null) Text(m.notice, fontSize = 13.sp, lineHeight = 19.sp, color = colors.error)
            if (m.ui.active) BigButton("断开连接", quiet = true, onClick = a.onStop)
            else BigButton(if (m.output == Output.LOCAL) "打开本机显示" else if (m.output.isCarPlay) "打开 CarPlay 连接" else "开始连接", onClick = a.onStart)
            TextButton(onClick = a.onHelp, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("连接帮助 ›") }
        }
    }
    Section {
        ValueRow("分辨率", m.resolution, icon = RowIcon(R.drawable.ic_live_tv, Tile.Blue))
        RowDivider(true)
        ValueRow("帧率", m.fps, icon = RowIcon(R.drawable.ic_timer, Tile.Indigo))
    }
    Section("连接方式") {
        if (m.ui.active) {
            ValueRow("车联来源", sourceTitle, "断开后可以更换", icon = RowIcon(R.drawable.ic_smartphone, Tile.Navy))
        } else {
            ChoiceRow("车联来源", null, m.sources, m.source, icon = RowIcon(R.drawable.ic_smartphone, Tile.Navy), onPick = a.onSource)
            RowDivider(true)
            ChoiceRow("输出协议", null, listOf(
                Choice(Output.CARBITLINK, Output.CARBITLINK.title, "亿连 EasyConnection 车机；识别到 QDLink 车机时自动改用 QDLink"),
                Choice(Output.ANDROID_AUTO, Output.ANDROID_AUTO.title, "实验功能，只支持有线；很多原厂车机只认谷歌证书，可能拒绝连接"),
                *(if (m.carPlay) arrayOf(
                    Choice(Output.CARPLAY_WIRELESS, Output.CARPLAY_WIRELESS.title, "实验功能，车机要支持无线 CarPlay"),
                    Choice(Output.CARPLAY_WIRED, Output.CARPLAY_WIRED.title, "实验功能，需要 Root 和对应手机内核的组件"),
                ) else emptyArray()),
                Choice(Output.LOCAL, Output.LOCAL.title, "在手机上预览并操作，不需要车机"),
            ), m.output, icon = RowIcon(R.drawable.ic_directions_car, Tile.Teal), onPick = a.onOutput)
            if (m.output == Output.CARBITLINK) {
                RowDivider(true)
                RowScaffold("连接", null, RowIcon(R.drawable.ic_swap, Tile.Orange)) {
                    Segments(listOf("有线 USB", "无线"), if (m.wireless) 1 else 0) { a.onWireless(it == 1) }
                }
                if (m.wireless) {
                    RowDivider(true)
                    ValueRow("无线车机", m.carName ?: "未选择", "实验功能，先用有线确认车机兼容", icon = RowIcon(R.drawable.ic_wifi, Tile.Blue), onClick = a.onPickCar)
                }
            }
        }
    }
}
