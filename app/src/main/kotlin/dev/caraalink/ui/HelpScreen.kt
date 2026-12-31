package dev.caraalink.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.caraalink.aa.AndroidAutoServer
import dev.caraalink.settings.AppSettings.Output
import dev.caraalink.source.SourceId

@Composable
fun HelpScreen(source: SourceId, output: Output, onBack: () -> Unit) = Page("连接帮助", "${source.title} → ${output.title}", onBack, 24) {
    val context = LocalContext.current
    helpFor(source, output).forEachIndexed { index, section ->
        Section(section.title) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) {
                section.items.forEach {
                    Text(it.title, Modifier.padding(top = 8.dp), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                    Text(it.text, Modifier.padding(top = 3.dp, bottom = 8.dp), fontSize = 14.sp, lineHeight = 21.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (index == 0 && source == SourceId.ANDROID_AUTO) TextButton(onClick = {
                if (!AndroidAutoServer.openSettings(context)) Toast.makeText(context, "没有找到 Android Auto", Toast.LENGTH_SHORT).show()
            }, Modifier.padding(start = 6.dp, bottom = 6.dp)) { Text("打开 Android Auto 设置") }
        }
    }
}
