package dev.caraalink.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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
import dev.caraalink.root.RootShell
import dev.caraalink.root.RootTweak
import dev.caraalink.R
import dev.caraalink.carplay.CarPlayOutput
import io.github.hypercar.carplay.CarPlayControl
import dev.caraalink.settings.AppSettings
import dev.caraalink.phone.PhoneBrand
import dev.caraalink.phone.page
import dev.caraalink.source.CarLifeApp
import dev.caraalink.source.SourceId
import dev.caraalink.settings.AppSettings.AudioOutput
import dev.caraalink.video.ScaleMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class SettingsPage { CALIBRATION, ROOT, CAR_MODEL }

@Composable
fun SettingsScreen(revision: Int, onOpen: (SettingsPage) -> Unit) {
    val c = LocalContext.current
    // 首页换了来源或输出后 revision 会变，这里跟着重新读取。
    val source = remember(revision) { AppSettings.source(c) }
    val output = remember(revision) { AppSettings.output(c) }
    Page("设置", if (output.isCarPlay) "画面类设置在下次连接时生效" else "当前来源：${source.title} · 下次连接时生效") {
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
            ChoiceRow("分辨率", "车机输出始终按车机要求；这里限制的是向 ${app.label} 请求的画面", listOf(
                Choice(0, "跟随车机", "最清晰"), Choice(1080, "最高 1080P"), Choice(720, "最高 720P", "手机发热或卡顿时选用"), Choice(480, "最高 480P"),
            ), AppSettings.sourceShortEdge(c), icon = RowIcon(R.drawable.ic_live_tv, Tile.Blue)) { AppSettings.setSourceShortEdge(c, it) }
            RowDivider(true)
        }
        ChoiceRow("帧率", null, listOf(Choice(0, "跟随车机", "车机没有要求时用 30"), Choice(30, "30 帧"), Choice(60, "60 帧", "需要车机跟得上")),
            AppSettings.frameRateOverride(c) ?: 0, icon = RowIcon(R.drawable.ic_timer, Tile.Indigo)) { AppSettings.setFrameRateOverride(c, it) }
        RowDivider(true)
        ChoiceRow("视频码率", null, listOf(Choice(0, "跟随车机", "车机没有要求时用 6 Mbps"), Choice(4000, "4 Mbps"), Choice(6000, "6 Mbps"), Choice(8000, "8 Mbps"), Choice(12000, "12 Mbps")),
            AppSettings.bitrateOverrideKbps(c) ?: 0, icon = RowIcon(R.drawable.ic_data_usage, Tile.Teal)) { AppSettings.setBitrateOverrideKbps(c, it) }
        if (app != null || source == SourceId.ANDROID_AUTO) {
            // Android Auto 自己排版，不支持拉伸。
            val modes = listOfNotNull(
                Choice(ScaleMode.FIT, "完整显示", "比例不同时留黑边"), Choice(ScaleMode.FILL, "铺满裁切", "边缘可能被裁掉"),
                Choice(ScaleMode.STRETCH, "拉伸铺满", "画面会变形").takeIf { app != null })
            RowDivider(true)
            ChoiceRow("画面比例", null, modes, AppSettings.scaleMode(c).let { v -> if (modes.any { it.value == v }) v else ScaleMode.FIT },
                icon = RowIcon(R.drawable.ic_open_in_full, Tile.Orange)) { AppSettings.setScaleMode(c, it) }
        }
        if (source == SourceId.GOOGLE_MAPS) {
            RowDivider(true)
            ChoiceRow("谷歌地图界面大小", null, listOf(Choice(80, "小", "看到的地图范围更大"), Choice(100, "标准"), Choice(125, "大"), Choice(150, "特大")),
                AppSettings.appScale(c), icon = RowIcon(R.drawable.ic_map, Tile.Green)) { AppSettings.setAppScale(c, it) }
        }
        RowDivider(true)
        SwitchRow("硬件编码", "关闭后改用软件编码，仅用于排查花屏", AppSettings.hardwareEncoder(c), icon = RowIcon(R.drawable.ic_extension, Tile.Grey)) { AppSettings.setHardwareEncoder(c, it) }
        if (app != null && carbit) {
            RowDivider(true)
            SwitchRow("视频直通（实验）", "尺寸一致时把 ${app.label} 的视频原样送给车机，延迟和发热更低；车机黑屏或花屏请关闭", AppSettings.passthrough(c), icon = RowIcon(R.drawable.ic_science, Tile.Purple)) { AppSettings.setPassthrough(c, it) }
        }
    }
    Section("触控") {
        ValueRow("触控坐标校准", if (AppSettings.touchCalibration(c).isIdentity) "未校准" else "已校准", icon = RowIcon(R.drawable.ic_location_on, Tile.Red)) { onOpen(SettingsPage.CALIBRATION) }
        if (carbit) {
            RowDivider(true)
            SwitchRow("多点触控（实验）", "需要车机屏幕上报多个触点；单指操作异常请关闭", AppSettings.multiTouch(c), icon = RowIcon(R.drawable.ic_grid_view, Tile.Indigo)) { AppSettings.setMultiTouch(c, it) }
        }
    }
    // 谷歌地图和 Android Auto 的声音由它们自己播放，这一项管不到。
    if (app != null) Section("声音") {
        ChoiceRow("音频输出方式", "声音从手机经车载蓝牙播放，电话由系统蓝牙处理", listOf(
            Choice(AudioOutput.AUTO, "自动", "音乐应用已经直接出声时，不再重复播放"),
            Choice(AudioOutput.APP, "由HamzaCarLink播放", "播放 ${app.label} 送来的全部声音"),
            Choice(AudioOutput.NATIVE_ONLY, "由音乐应用直接播放", "HamzaCarLink不出声"),
        ), AppSettings.audioOutput(c), icon = RowIcon(R.drawable.ic_volume, Tile.Red)) { AppSettings.setAudioOutput(c, it) }
    }
    Section("连接") {
        SwitchRow("自动连接", "插上车机，或打开应用时，自动开始", AppSettings.autoConnect(c), icon = RowIcon(R.drawable.ic_power, Tile.Green)) { AppSettings.setAutoConnect(c, it) }
        RowDivider(true)
        SwitchRow("断线重连", null, AppSettings.autoReconnectUsb(c), icon = RowIcon(R.drawable.ic_restart_alt, Tile.Blue)) { AppSettings.setAutoReconnect(c, it) }
    }
    }
    BackgroundSection(c, app?.label)
    if (!output.isCarPlay) Section("高级") {
        if (output == AppSettings.Output.ANDROID_AUTO || output == AppSettings.Output.AUTO) {
            AndroidAutoCertificateRow(c)
            RowDivider(true)
        }
        ValueRow("Root 权限管理", if (AppSettings.rootEnabled(c)) "已启用" else "未启用", when {
            source == SourceId.GOOGLE_MAPS -> "谷歌地图来源需要"
            app != null -> "可以不开；开了以后，在后台也能打开 ${app.label}"
            else -> "当前来源不需要"
        }, icon = RowIcon(R.drawable.ic_lock, Tile.Navy)) { onOpen(SettingsPage.ROOT) }
    }
    Section("调试日志") {
        SwitchRow("详细协议日志", "排查问题时打开", AppSettings.verboseLogging(c), icon = RowIcon(R.drawable.ic_bug, Tile.Orange)) {
            AppSettings.setVerboseLogging(c, it)
            if (output.isCarPlay && CarPlayOutput.available) CarPlayControl.setLogging(it)
        }
        RowDivider(true)
        if (!output.isCarPlay) {
            SwitchRow("画面上显示帧率", null, AppSettings.debugOverlay(c), icon = RowIcon(R.drawable.ic_visibility, Tile.Teal)) { AppSettings.setDebugOverlay(c, it) }
            RowDivider(true)
        }
        ValueRow("导出日志", "分享", "包含手机型号和车机信息，分享前请确认对象", icon = RowIcon(R.drawable.ic_log, Tile.Blue)) {
            runCatching { c.startActivity(Intent.createChooser(DiagnosticLogger(c, "share").shareAllLogsIntent(), "导出日志").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
        RowDivider(true)
        ValueRow("清空日志", "清空", icon = RowIcon(R.drawable.ic_close, Tile.Grey)) { DiagnosticLogger.clearAll(c); Toast.makeText(c, "日志已清空", Toast.LENGTH_SHORT).show() }
    }
}

@SuppressLint("BatteryLife")
@Composable
private fun BackgroundSection(c: Context, app: String?) {
    // 用户从系统设置回来时重新读取。
    var tick by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { tick++ } }
    val exempt = remember(tick) { c.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(c.packageName) == true }
    val overlay = remember(tick) { Settings.canDrawOverlays(c) }
    val phone = remember { PhoneBrand.current() }
    val system = remember { phone.systemName() }
    fun open(i: Intent) { runCatching { c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.onFailure { Toast.makeText(c, "系统没有提供这个页面", Toast.LENGTH_SHORT).show() } }
    val self = Uri.parse("package:${c.packageName}")
    Section("后台运行") {
        ValueRow("电池优化", if (exempt) "已豁免" else "去设置", "豁免后，手机息屏时画面不中断", icon = RowIcon(R.drawable.ic_battery, Tile.Green)) { open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, self)) }
        if (app != null) {
            RowDivider(true)
            ValueRow("悬浮窗权限", if (overlay) "已允许" else "去设置", "允许在后台直接打开 $app", icon = RowIcon(R.drawable.ic_open_in_new, Tile.Indigo)) { open(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, self)) }
        }
        val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self)
        phone.background?.let { b ->
            RowDivider(true)
            ValueRow(b.title, "去设置", "$system 要单独允许：${b.path}", icon = RowIcon(R.drawable.ic_schedule, Tile.Orange)) { open(b.page(c) ?: details) }
        }
        RowDivider(true)
        ValueRow("应用权限", "去设置", phone.popupPath?.takeIf { app != null }?.let { "$system 还要允许“后台弹出界面”：$it" } ?: "通知、附近的设备等权限", icon = RowIcon(R.drawable.ic_lock, Tile.Grey)) { open(details) }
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
        Toast.makeText(c, if (error == null) "证书已导入" else "导入失败：${error.message}", Toast.LENGTH_LONG).show()
    }
    ValueRow("Android Auto 证书", if (imported) "已导入 · 移除" else "自动生成",
        if (imported) "点一下移除，改回自动生成的证书" else "点一下导入你自己的证书和私钥（PEM 文件，可以同时选两个）",
        icon = RowIcon(R.drawable.ic_extension, Tile.Blue)) {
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
fun CalibrationScreen(onBack: () -> Unit) = Page("触控坐标校准", "推荐在车机上自动校准，这里用来微调", onBack, 24) {
    val c = LocalContext.current
    var cal by remember { mutableStateOf(AppSettings.touchCalibration(c)) }
    val save = { v: TouchCalibration -> cal = v; AppSettings.setTouchCalibration(c, v) }
    Section("自动校准") {
        Text("首页把车联来源改成“测试画面”并连接车机，点画面中间的“触控校准”，依次点准两个十字，结果会自动保存。",
            Modifier.padding(horizontal = 18.dp, vertical = 10.dp), fontSize = 14.sp, lineHeight = 21.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Section("手动微调") {
        Tune("水平偏移", cal.offsetX, -0.2f..0.2f, "%+.1f%%", 100f) { save(cal.copy(offsetX = it)) }
        Tune("垂直偏移", cal.offsetY, -0.2f..0.2f, "%+.1f%%", 100f) { save(cal.copy(offsetY = it)) }
        Tune("水平缩放", cal.scaleX, 0.8f..1.2f, "%.3f", 1f) { save(cal.copy(scaleX = it)) }
        Tune("垂直缩放", cal.scaleY, 0.8f..1.2f, "%.3f", 1f) { save(cal.copy(scaleY = it)) }
        TextButton(onClick = { save(TouchCalibration.IDENTITY) }, Modifier.padding(horizontal = 8.dp)) { Text("恢复默认") }
    }
}

@Composable
private fun Tune(title: String, value: Float, range: ClosedFloatingPointRange<Float>, format: String, factor: Float, onChange: (Float) -> Unit) {
    Column(Modifier.padding(horizontal = 18.dp, vertical = 6.dp)) {
        Text("$title  ${format.format(value * factor)}", fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface)
        Slider(value.coerceIn(range), onChange, valueRange = range)
    }
}

@Composable
fun RootScreen(onBack: () -> Unit) = Page("Root 权限管理", "每条命令都会原样列出，执行完即退出，不常驻", onBack, 24) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val source = remember { AppSettings.source(c) }
    val app = remember { CarLifeApp.entries.firstOrNull { it.source == source }?.label }
    var enabled by remember { mutableStateOf(AppSettings.rootEnabled(c)) }
    var output by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun run(label: String, command: String) {
        if (busy) return
        busy = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { RootShell.run(command) }
            output = "$label：${if (r.ok) "完成" else "失败（${r.code}）"}\n${r.output.ifBlank { "没有输出" }}"
            busy = false
        }
    }
    Section {
        SwitchRow("使用 Root", "用来${when {
            source == SourceId.GOOGLE_MAPS -> "在车机上运行谷歌地图，以及"
            app != null -> "在后台打开 $app，以及"
            else -> ""
        }}执行下面的命令。关闭后不再调用 su", enabled) { on ->
            if (!on) { enabled = false; AppSettings.setRootEnabled(c, false) } else scope.launch {
                enabled = true
                val ok = withContext(Dispatchers.IO) { RootShell.available() }
                AppSettings.setRootEnabled(c, ok)
                enabled = ok
                output = if (ok) "已获得 Root 授权" else "没有获得 Root 授权，请在 Root 管理器里允许 HamzaCarLink"
            }
        }
    }
    if (enabled) RootTweak.all(c.packageName, app, PhoneBrand.current() == PhoneBrand.XIAOMI).forEach { t ->
        Section(t.title) {
            Text(t.why, Modifier.padding(horizontal = 18.dp, vertical = 8.dp), fontSize = 14.sp, lineHeight = 20.sp, color = MaterialTheme.colorScheme.onSurface)
            ValueRow("执行", if (busy) "执行中" else "执行", t.apply) { run(t.title, t.apply) }
            RowDivider()
            ValueRow("恢复", if (busy) "执行中" else "恢复", t.revert) { run("恢复" + t.title, t.revert) }
        }
    }
    output?.let {
        Section("结果") { Text(it, Modifier.padding(horizontal = 18.dp, vertical = 10.dp), fontSize = 13.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface) }
    }
}
