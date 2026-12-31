package dev.caraalink.ui

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.caraalink.settings.AppSettings.Output
import dev.caraalink.aa.AndroidAutoServer
import dev.caraalink.source.SourceId
import dev.caraalink.ui.theme.Numbers

@Composable
fun HelpScreen(source: SourceId, output: Output, onBack: () -> Unit) = Page("连接帮助", "${source.title} → ${output.title}", onBack, 24) {
    val context = LocalContext.current
    helpFor(source, output).forEachIndexed { index, section ->
        Section(section.title) {
            if (section.steps) section.items.forEachIndexed { i, it -> Step(if (section.items.size > 1) "${i + 1}" else null, it) }
            else section.items.forEachIndexed { i, it ->
                if (i > 0) RowDivider()
                Question(it)
            }
            if (index == 0 && source == SourceId.ANDROID_AUTO) BigButton("打开 Android Auto 设置", Modifier.padding(horizontal = 24.dp, vertical = 10.dp)) {
                if (!AndroidAutoServer.openSettings(context)) Toast.makeText(context, "没有找到 Android Auto", Toast.LENGTH_SHORT).show()
            }
        }
    }
}

/** 像说明书那样，大号数字在左边。 */
@Composable
private fun Step(number: String?, item: HelpItem) = Row(Modifier.padding(start = 24.dp, end = 24.dp, top = 10.dp, bottom = 8.dp)) {
    if (number != null) Text(number, Modifier.width(38.dp), fontSize = 46.sp, lineHeight = 46.sp, fontFamily = Numbers, color = MaterialTheme.colorScheme.primary)
    Column(Modifier.weight(1f).padding(top = 3.dp)) {
        Text(item.title, fontSize = 18.sp, color = MaterialTheme.colorScheme.onSurface)
        Text(item.text, Modifier.padding(top = 3.dp), fontSize = 15.sp, lineHeight = 23.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 点开才看答案。 */
@Composable
private fun Question(item: HelpItem) {
    var open by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clickable { open = !open }.padding(horizontal = 24.dp, vertical = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(item.title, Modifier.weight(1f), fontSize = 17.sp, color = MaterialTheme.colorScheme.onSurface)
            Text(if (open) "−" else "+", Modifier.padding(start = 12.dp), fontSize = 26.sp, lineHeight = 26.sp, fontFamily = Numbers, color = MaterialTheme.colorScheme.primary)
        }
        AnimatedVisibility(open) { Text(item.text, Modifier.padding(top = 6.dp), fontSize = 15.sp, lineHeight = 23.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}
