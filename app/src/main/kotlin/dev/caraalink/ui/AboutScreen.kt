package dev.caraalink.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import dev.caraalink.BuildConfig
import dev.caraalink.update.UpdateCheck
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun AboutScreen() = Page("关于", "HamzaCarLink ${BuildConfig.VERSION_NAME}" + if (BuildConfig.GIT_SHA.isBlank() || BuildConfig.GIT_SHA == "unknown") "" else "（${BuildConfig.GIT_SHA}）") {
    val context = LocalContext.current
    fun open(url: String) { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }
    if (UpdateCheck.repo.isNotBlank()) Section("更新") { UpdateRow(::open) }
    Section("开源致谢") {
        ValueRow("AA-Bridge", "查看", "Ali Morgan · CarBitLink 协议实现，本应用的基础") { open("https://github.com/alimorgaan/AA-Bridge") }
        RowDivider()
        ValueRow("CarAALink", "查看", "JObersi10 · AA-Bridge 的上游项目") { open("https://github.com/JObersi10/CarAALink") }
        RowDivider()
        ValueRow("HyperCar", "查看", "fw867 · CarWith 本机接入的协议参考") { open("https://github.com/fw867/hypercar") }
        RowDivider()
        ValueRow("HeadLink", "查看", "HeadLink 贡献者 · 在车机上运行手机应用的方法（Apache-2.0）") { open("https://github.com/headlink-app/headlink") }
        RowDivider()
        ValueRow("CarMode", "查看", "tanzhiping01 · 界面布局和交互参考，未使用其代码") { open("https://github.com/tanzhiping01/CarMode") }
    }
    Section("许可证") {
        ValueRow("GPL-3.0", "查看", "自由软件，可以使用、修改和再分发，须保留署名并公开源码") { open("https://www.gnu.org/licenses/gpl-3.0.html") }
    }
    Text(
        "本应用与小米、亿连、百度等公司没有关联，相关名称只用来说明兼容对象。画面和触摸只在手机与车机之间传输，应用不含统计和上报；只有点“检查更新”时才会访问 GitHub。\n\n行车时请勿操作手机。",
        Modifier.padding(horizontal = 6.dp), fontSize = 13.sp, lineHeight = 20.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun UpdateRow(open: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("当前版本 ${BuildConfig.VERSION_NAME}") }
    var found by remember { mutableStateOf<UpdateCheck.Release?>(null) }
    ValueRow("检查更新", if (busy) "检查中…" else if (found != null) "去下载" else "检查", note) {
        val release = found
        if (release != null) open(release.page)
        else if (!busy) {
            busy = true
            scope.launch {
                val result = withContext(Dispatchers.IO) { runCatching { UpdateCheck.latest() } }
                val latest = result.getOrNull()
                note = when {
                    result.isFailure -> "检查失败，请确认手机能访问 GitHub 后重试"
                    latest == null -> "还没有发布任何版本"
                    UpdateCheck.isNewer(latest.version, BuildConfig.VERSION_NAME) -> "有新版本 ${latest.version}，当前 ${BuildConfig.VERSION_NAME}"
                        .also { found = latest }
                    else -> "已是最新版本 ${BuildConfig.VERSION_NAME}"
                }
                busy = false
            }
        }
    }
}
