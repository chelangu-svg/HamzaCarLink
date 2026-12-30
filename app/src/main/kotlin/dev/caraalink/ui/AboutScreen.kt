package dev.caraalink.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.caraalink.BuildConfig
import dev.caraalink.R
import dev.caraalink.connection.CarLink
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.update.UpdateCheck
import dev.caraalink.update.Updater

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
        ValueRow("HamzaLink", "查看", "液态玻璃界面的画法（Apache-2.0）") { open("https://github.com/chelangu-svg/HamzaLink") }
        RowDivider()
        ValueRow("CarMode", "查看", "tanzhiping01 · 界面布局和交互参考，未使用其代码") { open("https://github.com/tanzhiping01/CarMode") }
    }
    Section("许可证") {
        ValueRow("GPL-3.0", "查看", "自由软件，可以使用、修改和再分发，须保留署名并公开源码") { open("https://www.gnu.org/licenses/gpl-3.0.html") }
    }
    Text(
        "本应用与小米、亿连、百度等公司没有关联，相关名称只用来说明兼容对象。画面和触摸只在手机与车机之间传输，应用不含统计和上报；只有点“检查更新”和“更新”时才会访问 GitHub。\n\n行车时请勿操作手机。",
        Modifier.padding(horizontal = 6.dp), fontSize = 13.sp, lineHeight = 20.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun UpdateRow(open: (String) -> Unit) {
    val context = LocalContext.current
    val state = Updater.state
    val current = BuildConfig.VERSION_NAME
    var note by remember(state) { mutableStateOf<String?>(null) }
    // 去系统设置里允许安装后，回来自动接着装。
    var waiting by remember { mutableStateOf(false) }
    fun install(ready: Updater.State.Ready) {
        waiting = false
        when {
            ConnectionStateHolder.snapshot.link != CarLink.NONE -> note = "正在连接车机，请先断开再安装"
            !Updater.canInstall(context) -> {
                note = "请允许 HamzaCarLink 安装应用，返回后自动继续"
                waiting = runCatching { context.startActivity(Updater.permissionIntent(context)) }.isSuccess
            }
            else -> runCatching { context.startActivity(Updater.installIntent(context, ready.file)) }
                .onFailure { note = "无法打开系统安装界面，请到发布页下载" }
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val ready = Updater.state as? Updater.State.Ready
            if (waiting && ready != null && Updater.canInstall(context)) install(ready)
        }
    }
    // 下载完成时直接弹出安装界面；已经停在“安装”状态再进这一页则不打扰。
    var downloading by remember { mutableStateOf(false) }
    LaunchedEffect(state) {
        if (state is Updater.State.Ready && downloading) install(state)
        downloading = state is Updater.State.Downloading
    }

    val icon = RowIcon(R.drawable.ic_system_update, Tile.Green)
    fun update(r: UpdateCheck.Release) = if (r.apk != null) Updater.download(context, r) else open(r.page)
    when (state) {
        Updater.State.Idle -> ValueRow("检查更新", "检查", "当前版本 $current", icon) { Updater.check() }
        Updater.State.Checking -> ValueRow("检查更新", "检查中…", "当前版本 $current", icon)
        Updater.State.UpToDate -> ValueRow("检查更新", "检查", "已是最新版本 $current", icon) { Updater.check() }
        Updater.State.NothingPublished -> ValueRow("检查更新", "检查", "还没有发布任何版本", icon) { Updater.check() }
        is Updater.State.Available -> ValueRow("有新版本 ${state.release.version}", if (state.release.apk != null) "更新" else "去下载", "当前版本 $current", icon) { update(state.release) }
        is Updater.State.Downloading -> {
            ValueRow("正在下载 ${state.release.version}", "${state.percent}%", "下载完会自动打开安装界面", icon)
            LinearProgressIndicator(progress = { state.percent / 100f }, Modifier.fillMaxWidth().padding(start = 62.dp, end = 18.dp, bottom = 12.dp))
        }
        is Updater.State.Ready -> ValueRow("${state.release.version} 已下载", "安装", note ?: "签名已核对，安装后设置会保留", icon) { install(state) }
        is Updater.State.Failed -> ValueRow("检查更新", "重试", state.message, icon) { state.release?.let(::update) ?: Updater.check() }
    }
    val page = when (state) {
        is Updater.State.Available -> state.release.page
        is Updater.State.Ready -> state.release.page
        is Updater.State.Failed -> state.release?.page
        else -> null
    }
    if (page != null) {
        RowDivider(true)
        ValueRow("更新内容", "查看", "也可以在发布页手动下载", RowIcon(R.drawable.ic_open_in_new, Tile.Blue)) { open(page) }
    }
}
