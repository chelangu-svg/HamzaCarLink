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
import dev.caraalink.source.SourceId

/** 首页需要的全部数据，界面本身不读系统状态，便于截图测试。 */
data class HomeModel(
    val ui: HomeUi,
    val sources: List<Choice<SourceId>>,
    val source: SourceId,
    val local: Boolean,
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
    val onLocal: (Boolean) -> Unit = {},
    val onWireless: (Boolean) -> Unit = {},
    val onPickCar: () -> Unit = {},
    val onHelp: () -> Unit = {},
)

@Composable
fun HomeScreen(m: HomeModel, a: HomeActions) = Page("HamzaCarLink", "把手机自带的车联画面送到亿连车机") {
    val colors = MaterialTheme.colorScheme
    val sourceTitle = m.sources.firstOrNull { it.value == m.source }?.label ?: m.source.title
    Row(Modifier.padding(start = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).background(if (m.ui.problem) colors.error else colors.primary, CircleShape))
        Text("$sourceTitle · 输出到${if (m.local) "本机" else " CarBitLink"}", Modifier.padding(start = 9.dp), fontSize = 14.sp, color = colors.onSurfaceVariant)
    }
    Section {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Column {
                Text(m.ui.title, fontSize = 34.sp, fontWeight = FontWeight.Bold, color = if (m.ui.problem) colors.error else colors.onSurface)
                Text(m.ui.detail, Modifier.padding(top = 4.dp), fontSize = 14.sp, lineHeight = 20.sp, color = colors.onSurfaceVariant)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                repeat(HomeUi.STEPS) { i ->
                    Box(Modifier.weight(1f).height(5.dp).background(if (i < m.ui.step) colors.primary else colors.surfaceVariant, CircleShape))
                }
            }
            if (m.notice != null) Text(m.notice, fontSize = 13.sp, lineHeight = 19.sp, color = colors.error)
            if (m.ui.active) BigButton("断开连接", quiet = true, onClick = a.onStop)
            else BigButton(if (m.local) "打开本机显示" else "开始连接", onClick = a.onStart)
            TextButton(onClick = a.onHelp, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("连接帮助 ›") }
        }
    }
    Section {
        ValueRow("分辨率", m.resolution)
        RowDivider()
        ValueRow("帧率", m.fps)
    }
    Section("连接方式") {
        if (m.ui.active) {
            ValueRow("车联来源", sourceTitle, "断开后可以更换")
        } else {
            ChoiceRow("车联来源", null, m.sources, m.source, a.onSource)
            RowDivider()
            ChoiceRow("输出协议", null, listOf(
                Choice(false, "CarBitLink", "亿连 EasyConnection 车机；识别到 QDLink 车机时自动改用 QDLink"),
                Choice(true, "本机显示", "在手机上预览并操作，不需要车机"),
            ), m.local, a.onLocal)
            if (!m.local) {
                RowDivider()
                Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("连接", Modifier.weight(1f), fontSize = 16.sp, color = colors.onSurface)
                    Segments(listOf("有线 USB", "无线"), if (m.wireless) 1 else 0) { a.onWireless(it == 1) }
                }
                if (m.wireless) {
                    RowDivider()
                    ValueRow("无线车机", m.carName ?: "未选择", "实验功能，先用有线确认车机兼容", a.onPickCar)
                }
            }
        }
    }
}
