package dev.caraalink.ui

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
fun AboutScreen() = Page("关于") {
    RoadSign("HamzaCarLink", BuildConfig.VERSION_NAME, Modifier.padding(horizontal = 24.dp).padding(top = 22.dp))
    if (UpdateCheck.repo.isNotBlank()) Section { UpdateRow() }
    Section("说明") {
        Body("本应用与各手机厂商、车企和车联服务商没有关联，相关名称只用来说明兼容对象。")
        Body("画面和触摸只在手机与车机之间传输，应用不含统计和上报。")
        Body("行车时请勿操作手机。")
    }
    Section("许可") { Body("GPL-3.0。自由软件，不提供任何担保。") }
}

@Composable
private fun UpdateRow() {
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
                .onFailure { note = "无法打开安装界面，请重试" }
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

    fun update(r: UpdateCheck.Release) = if (r.apk != null) Updater.download(context, r) else note = "安装包尚未就绪，请稍后再试"
    // 始终是同一行，换状态时文字才能淡入淡出。
    val row = when (state) {
        Updater.State.Idle -> Row("检查更新", "检查") { Updater.check() }
        Updater.State.Checking -> Row("检查更新", "检查中…")
        Updater.State.UpToDate -> Row("检查更新", "已是最新版本") { Updater.check() }
        Updater.State.NothingPublished -> Row("检查更新", "暂无新版本") { Updater.check() }
        is Updater.State.Available -> Row("新版本 ${state.release.version}", "更新", note) { update(state.release) }
        is Updater.State.Downloading -> Row("正在下载 ${state.release.version}", "${state.percent}%", "下载完成后自动打开安装界面")
        is Updater.State.Ready -> Row("${state.release.version} 已下载", "安装", note ?: "安装后设置会保留") { install(state) }
        is Updater.State.Failed -> Row("检查更新", "重试", state.message) { state.release?.let(::update) ?: Updater.check() }
    }
    ValueRow(row.title, row.value, row.note, row.onClick)
    Appear((state as? Updater.State.Downloading)?.percent) { percent ->
        LinearProgressIndicator(progress = { percent / 100f }, Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 12.dp))
    }
}

private class Row(val title: String, val value: String, val note: String? = null, val onClick: (() -> Unit)? = null)
