package dev.caraalink.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import dev.caraalink.ui.theme.Numbers
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import dev.caraalink.androidauto.PhoneCertificate
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.link.TouchCalibration
import dev.caraalink.root.CarHomeApps
import dev.caraalink.root.RootShell
import dev.caraalink.root.RootTweak
import dev.caraalink.R
import dev.caraalink.carplay.CarPlayOutput
import io.github.hypercar.carplay.CarPlayControl
import dev.caraalink.settings.AppSettings
import dev.caraalink.phone.PhoneBrand
import dev.caraalink.phone.page
import dev.caraalink.source.CarLifeApp
import dev.caraalink.source.CarLifeLauncher
import dev.caraalink.source.SourceId
import dev.caraalink.settings.AppSettings.AudioOutput
import dev.caraalink.video.ScaleMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class SettingsPage { CALIBRATION, CAR_APPS, CAR_MODEL }

@Composable
fun SettingsScreen(revision: Int, onOpen: (SettingsPage) -> Unit) {
    val c = LocalContext.current
    // 首页换了来源或输出后 revision 会变，这里跟着重新读取。
    val source = remember(revision) { AppSettings.source(c) }
    val output = remember(revision) { AppSettings.output(c) }
    Page("设置", "当前来源为${source.title.afterText()}，修改后下次连接生效") {
        SettingsBody(source, output, onOpen)
    }
}

@Composable
private fun SettingsBody(source: SourceId, output: AppSettings.Output, onOpen: (SettingsPage) -> Unit) {
    val c = LocalContext.current
    /** 手机自带的车联应用；测试画面、谷歌地图和 Android Auto 时为空。 */
    val app = CarLifeApp.entries.firstOrNull { it.source == source }
    val carbit = output == AppSettings.Output.CARBITLINK || output == AppSettings.Output.AUTO
    // CarPlay 的画面尺寸、码率和触控都由车机决定，只列出它真正用得上的设置。
    if (output.isCarPlay && CarPlayOutput.available) CarPlaySections(output == AppSettings.Output.CARPLAY_WIRED) { onOpen(SettingsPage.CAR_MODEL) }
    else {
    Section("画面") {
        if (app != null) {
            ChoiceRow("分辨率", null, listOf(
                Choice(0, "跟随车机", "最清晰"), Choice(1080, "最高 1080P"), Choice(720, "最高 720P", "手机发热或卡顿时选用"), Choice(480, "最高 480P"),
            ), AppSettings.sourceShortEdge(c)) { AppSettings.setSourceShortEdge(c, it) }
            RowDivider()
        }
        PickRow("帧率", null, listOf(Choice(0, "自动", "跟随车机"), Choice(30, "30", "更省电"), Choice(60, "60", "更流畅，部分车机可能不支持")),
            AppSettings.frameRateOverride(c) ?: 0) { AppSettings.setFrameRateOverride(c, it) }
        RowDivider()
        ChoiceRow("视频码率", null, listOf(Choice(0, "自动", "推荐"), Choice(4000, "4 Mbps"), Choice(6000, "6 Mbps"), Choice(8000, "8 Mbps"), Choice(12000, "12 Mbps")),
            AppSettings.bitrateOverrideKbps(c) ?: 0) { AppSettings.setBitrateOverrideKbps(c, it) }
        if (app != null || source == SourceId.ANDROID_AUTO) {
            // Android Auto 自己排版，不支持拉伸。
            val modes = listOfNotNull(
                Choice(ScaleMode.FIT, "完整", "比例不同时留黑边"), Choice(ScaleMode.FILL, "裁切", "铺满屏幕，边缘可能被裁掉"),
                Choice(ScaleMode.STRETCH, "拉伸", "铺满屏幕，画面会变形").takeIf { app != null })
            RowDivider()
            PickRow("画面比例", null, modes, AppSettings.scaleMode(c).let { v -> if (modes.any { it.value == v }) v else ScaleMode.FIT },
                art = { mode, color -> ScaleArt(mode, color) }) { AppSettings.setScaleMode(c, it) }
        }
        if (source == SourceId.GOOGLE_MAPS) {
            RowDivider()
            PickRow("谷歌地图界面大小", null, listOf(Choice(80, "小", "看到的地图范围更大"), Choice(100, "标准", "推荐"), Choice(125, "大", "文字和按钮更大"), Choice(150, "特大", "文字和按钮最大")),
                AppSettings.appScale(c), art = { size, color -> Text("路", fontSize = (size * 0.2f).sp, lineHeight = 34.sp, color = color) }) { AppSettings.setAppScale(c, it) }
        }
        RowDivider()
        SwitchRow("硬件编码", "画面花屏时可尝试关闭", AppSettings.hardwareEncoder(c)) { AppSettings.setHardwareEncoder(c, it) }
        if (app != null && carbit) {
            RowDivider()
            SwitchRow("视频直通（实验）", "降低延迟和发热。车机黑屏或花屏时请关闭", AppSettings.passthrough(c)) { AppSettings.setPassthrough(c, it) }
        }
    }
    Section("触控") {
        ValueRow("触控校准", if (AppSettings.touchCalibration(c).isIdentity) "未校准" else "已校准") { onOpen(SettingsPage.CALIBRATION) }
        if (carbit) {
            RowDivider()
            SwitchRow("多点触控（实验）", "需要车机屏幕支持。单指操作异常时请关闭", AppSettings.multiTouch(c)) { AppSettings.setMultiTouch(c, it) }
        }
    }
    // 谷歌地图和 Android Auto 的声音由它们自己播放，这一项管不到。
    if (app != null) Section("声音") {
        ChoiceRow("音频输出", "通过车载蓝牙播放，不影响通话", listOf(
            Choice(AudioOutput.AUTO, "自动", "避免重复播放"),
            Choice(AudioOutput.APP, "HamzaCarLink", "没有声音时选用"),
            Choice(AudioOutput.NATIVE_ONLY, "音乐应用", "声音重复时选用"),
        ), AppSettings.audioOutput(c)) { AppSettings.setAudioOutput(c, it) }
    }
    Section("连接") {
        SwitchRow("自动连接", "插上数据线后自动开始", AppSettings.autoConnect(c)) { AppSettings.setAutoConnect(c, it) }
        RowDivider()
        SwitchRow("断线重连", null, AppSettings.autoReconnectUsb(c)) { AppSettings.setAutoReconnect(c, it) }
    }
    }
    var root by remember { mutableStateOf(AppSettings.rootEnabled(c)) }
    BackgroundSection(c, app?.label, root)
    if (!output.isCarPlay || source == SourceId.CARWITH) RootSection(c, source, app?.label, output == AppSettings.Output.CARPLAY_WIRED, root, { root = it }) { onOpen(SettingsPage.CAR_APPS) }
    if (output == AppSettings.Output.ANDROID_AUTO || output == AppSettings.Output.AUTO) Section("高级") { AndroidAutoCertificateRow(c) }
    Section("诊断") {
        SwitchRow("详细日志", "排查问题时打开", AppSettings.verboseLogging(c)) {
            AppSettings.setVerboseLogging(c, it)
            if (output.isCarPlay && CarPlayOutput.available) CarPlayControl.setLogging(it)
        }
        RowDivider()
        if (!output.isCarPlay) {
            SwitchRow("画面上显示帧率", null, AppSettings.debugOverlay(c)) { AppSettings.setDebugOverlay(c, it) }
            RowDivider()
        }
        ValueRow("导出日志", "分享", "包含手机型号和车机信息，请勿公开") {
            runCatching { c.startActivity(Intent.createChooser(DiagnosticLogger(c, "share").shareAllLogsIntent(), "导出日志").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
        Reveal(root && source == SourceId.CARWITH) {
            RowDivider()
            val scope = rememberCoroutineScope()
            ValueRow("投屏应用画面", "复制", "应用没有铺满车机时，保持画面不动再复制") {
                scope.launch {
                    val said = withContext(Dispatchers.IO) { CarHomeApps.diag(c) }
                    said.onSuccess {
                        DiagnosticLogger(c, "car-home-apps").log(it)
                        c.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("HamzaCarLink", it))
                        Tips.show("已复制")
                    }.onFailure { Tips.show(it.message.orEmpty()) }
                }
            }
        }
        RowDivider()
        ValueRow("清空日志", "清空") { DiagnosticLogger.clearAll(c); Tips.show("日志已清空") }
    }
}

@SuppressLint("BatteryLife")
@Composable
private fun BackgroundSection(c: Context, app: String?, root: Boolean) {
    // 用户从系统设置回来时重新读取。
    var tick by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { tick++ } }
    val exempt = remember(tick) { c.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(c.packageName) == true }
    val overlay = remember(tick) { Settings.canDrawOverlays(c) }
    val phone = remember { PhoneBrand.current() }
    val system = remember { phone.systemName() }
    fun open(i: Intent) { runCatching { c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.onFailure { Tips.show("这台手机没有这个页面") } }
    val self = Uri.parse("package:${c.packageName}")
    Section("后台运行") {
        // 启用 Root 后，这两项在 Root 里直接开关。
        Reveal(!root) {
        ValueRow("电池优化", if (exempt) "已豁免" else "去设置", "豁免后，息屏时画面不中断") { open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, self)) }
        RowDivider()
        if (app != null) {
            ValueRow("悬浮窗权限", if (overlay) "已允许" else "去设置", "允许连接车机时直接打开${app.afterText()}") { open(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, self)) }
            RowDivider()
        }
        }
        val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self)
        phone.background?.let { b ->
            ValueRow(b.title, "去设置", "$system 需要单独允许：${b.path}") { open(b.page(c) ?: details) }
            RowDivider()
        }
        ValueRow("应用权限", "去设置", phone.popupPath?.takeIf { app != null }?.let { "$system 还需允许“后台弹出界面”：$it" } ?: "通知、附近的设备等权限") { open(details) }
    }
}

/** Root 总开关，以及要用到它的功能。开关显示系统里的实际状态，命令没成功就拨回去。 */
@Composable
private fun RootSection(c: Context, source: SourceId, app: String?, wired: Boolean, root: Boolean, onRoot: (Boolean) -> Unit, onApps: () -> Unit) = Section("Root") {
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    var asking by remember { mutableStateOf(false) }
    key(tick) {
        SwitchRow("使用 Root", when {
            asking -> "等待授权"
            source == SourceId.GOOGLE_MAPS -> "谷歌地图来源需要"
            wired -> "有线 CarPlay 始终需要 Root，不受此项影响"
            else -> "可选，只在用到时调用"
        }, root || asking) { on ->
            if (!on) { AppSettings.setRootEnabled(c, false); onRoot(false) } else if (!asking) {
                asking = true
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { RootShell.available() }
                    asking = false
                    tick++
                    AppSettings.setRootEnabled(c, ok)
                    onRoot(ok)
                    if (!ok) Tips.show("未获得 Root 授权，请在 Root 管理器中允许 HamzaCarLink")
                }
            }
        }
    }
    Reveal(root) {
        RootTweak.all(c.packageName, app, PhoneBrand.current() == PhoneBrand.XIAOMI).forEach { t ->
            RowDivider()
            key(tick) {
                SwitchRow(t.title, t.why, t.isOn(c)) { on ->
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { RootShell.run(if (on) t.apply else t.revert) }
                        if (!r.ok) Tips.show("设置失败：${r.output.ifBlank { "${r.code}" }}")
                        tick++
                    }
                }
            }
        }
        if (source == SourceId.CARWITH) {
            RowDivider()
            val ready = remember { CarLifeLauncher.check(c, CarLifeApp.XIAOMI) != CarLifeLauncher.Availability.MISSING }
            ValueRow("添加投屏应用", if (ready) "选择" else "不可用", if (ready) "把手机应用放到 CarWith 的车机主页" else "没有找到小米 CarWith", onApps.takeIf { ready })
        }
    }
}

@Composable
private fun AndroidAutoCertificateRow(c: Context) {
    var imported by remember { mutableStateOf(PhoneCertificate.isImported(c)) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val error = runCatching {
            PhoneCertificate.import(c, uris.map { u ->
                c.contentResolver.openInputStream(u)!!.use { String(it.readNBytesCompat(MAX_PEM), Charsets.US_ASCII) }
            })
        }.exceptionOrNull()
        imported = PhoneCertificate.isImported(c)
        Tips.show(if (error == null) "证书已导入" else "导入失败：${error.message}")
    }
    ValueRow("Android Auto 证书", if (imported) "已导入" else "自动生成",
        if (imported) "点按移除，恢复自动生成" else "可导入自己的证书和私钥（PEM 文件）") {
        if (imported) { PhoneCertificate.removeImported(c); imported = false } else runCatching { pick.launch(arrayOf("*/*")) }
    }
}

private const val MAX_PEM = 64 * 1024

private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (out.size() < max) { val n = read(buf); if (n < 0) break; out.write(buf, 0, n) }
    return out.toByteArray()
}

@Composable
fun CalibrationScreen(onBack: () -> Unit) = Page("触控校准", "触摸位置有偏差时使用", onBack, 24) {
    val c = LocalContext.current
    var cal by remember { mutableStateOf(AppSettings.touchCalibration(c)) }
    val save = { v: TouchCalibration -> cal = v; AppSettings.setTouchCalibration(c, v) }
    Section("自动校准") {
        Body("将车联来源改为“测试画面”并连接车机，点画面中间的“触控校准”，依次点准两个十字，结果会自动保存。")
    }
    Section("手动微调") {
        Tune("水平偏移", cal.offsetX, -0.2f..0.2f, "%+.1f%%", 100f) { save(cal.copy(offsetX = it)) }
        Tune("垂直偏移", cal.offsetY, -0.2f..0.2f, "%+.1f%%", 100f) { save(cal.copy(offsetY = it)) }
        Tune("水平缩放", cal.scaleX, 0.8f..1.2f, "%.3f", 1f) { save(cal.copy(scaleX = it)) }
        Tune("垂直缩放", cal.scaleY, 0.8f..1.2f, "%.3f", 1f) { save(cal.copy(scaleY = it)) }
        BigButton("恢复默认", Modifier.padding(horizontal = 24.dp, vertical = 10.dp), quiet = true) { save(TouchCalibration.IDENTITY) }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun Tune(title: String, value: Float, range: ClosedFloatingPointRange<Float>, format: String, factor: Float, onChange: (Float) -> Unit) {
    Column(Modifier.padding(horizontal = 24.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), fontSize = 17.sp, color = MaterialTheme.colorScheme.onSurface)
            Text(format.format(value * factor), fontSize = 24.sp, fontFamily = Numbers, color = MaterialTheme.colorScheme.onSurface)
        }
        Slider(value.coerceIn(range), onChange, valueRange = range,
            thumb = { Box(Modifier.size(16.dp, 30.dp).background(MaterialTheme.colorScheme.tertiary, RoundedCornerShape(5.dp)).border(1.5.dp, MaterialTheme.colorScheme.onTertiary, RoundedCornerShape(5.dp))) },
            track = { Box(Modifier.fillMaxWidth().height(4.dp).background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(2.dp))) })
    }
}
