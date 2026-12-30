package io.github.hypercar.carplay

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import io.github.hypercar.bluetooth.ReconnectDiscoverability
import io.github.hypercar.core.LinkState
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.core.localizedStatus
import io.github.hypercar.headunit.HeadUnitPicker
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.headunit.displayText
import io.github.hypercar.headunit.profileLanguage
import io.github.hypercar.perm.AppPermissions
import io.github.hypercar.session.CarWithSourceProvider
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.StartupReadiness
import io.github.hypercar.session.StartupRequirements
import io.github.hypercar.settings.PairedReceiver
import io.github.hypercar.settings.SettingsRevision
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.wired.WiredRootShell
import io.github.hypercar.wired.WiredUsbController
import io.github.hypercar.wired.WiredUsbController.Stage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** 主程序界面和 CarPlay 核心之间唯一的入口：状态翻译成大白话，操作只留必要的。 */
object CarPlayControl {
    /** [step] 与首页进度条一致，0–4。 */
    data class Status(
        val title: String, val detail: String, val step: Int, val active: Boolean, val problem: Boolean = false,
        val busy: Boolean = false, val resolution: String? = null, val fps: Int? = null,
        /** 车机在等手机“可被发现”，需要用户点一下。 */
        val canMakeDiscoverable: Boolean = false,
        /** 配对信息对不上，可以清掉重来；值是车机名。 */
        val resetCar: String? = null,
        /** 已连上，但手机车联还没送来画面。 */
        val waitingForPhone: Boolean = false,
    )

    enum class Need(val title: String, val note: String) {
        PERMISSIONS("附近设备和通知权限", "用来连接车机的蓝牙和 Wi-Fi"),
        BLUETOOTH("手机蓝牙", "车机通过蓝牙找到手机"),
        WIFI("手机 Wi-Fi", "画面通过 Wi-Fi 传到车机"),
        LOCATION("系统定位服务", "这个安卓版本连接车机 Wi-Fi 时需要"),
        OVERLAY("悬浮窗权限", "上车自动连接需要，不用自动连接可以不开"),
    }

    class CarModel(val id: String, val group: String, val title: String, val detail: String, val hint: String?)
    class Car(val address: String, val name: String, val paired: Boolean)

    /** 界面读设置之前先调用，不启动任何连接。 */
    fun prepare(context: Context) = SettingsStore.init(context.applicationContext)

    // ---- 状态

    fun status(context: Context, wired: Boolean): Flow<Status> =
        if (wired) WiredUsbController.state.map(::wiredStatus)
        else combine(HyperCarRepo.snapshots, ReconnectDiscoverability.bmwInvitationOffer) { s, offer ->
            wirelessStatus(context, s, offer?.attempt == s.connectionAttemptId)
        }.flowOn(Dispatchers.Default)

    internal fun wiredStatus(s: WiredUsbController.WiredState): Status {
        val active = s.busy || s.running || s.stage !in setOf(Stage.IDLE, Stage.FAILED)
        fun of(title: String, detail: String, step: Int) = Status(title, detail, step, active, busy = s.busy)
        return when (s.stage) {
            Stage.IDLE -> of("未连接", "用数据线连接车机，再点“开始连接”", 0)
            Stage.STARTING -> of("正在准备", "正在把手机 USB 切换到 CarPlay 模式", 1)
            Stage.WAITING_CAR -> of("等待车机", "请插好数据线，并在车机上打开 CarPlay", 1)
            Stage.HANDSHAKE -> of("正在连接", "车机已识别，正在建立连接", 2)
            Stage.CONNECTED -> of("车机已连接", "正在准备画面", 3)
            Stage.STREAMING -> of("已连接", "拔线前请先点“断开连接”", 4)
            Stage.STOPPING -> of("正在断开", "完成前先不要拔线", 1)
            Stage.FAILED -> Status(if (s.mustStop) "先断开再拔线" else "连接失败", s.error ?: "请重新插线后再试", 0, active = s.mustStop, problem = true)
        }
    }

    internal fun wirelessStatus(context: Context, s: SessionSnapshot, canMakeDiscoverable: Boolean): Status {
        val base = when (val link = s.homeLink) {
            LinkState.Idle -> if (SettingsStore.autoConnect && !SettingsStore.standbyPaused && StartupRequirements.read(context).automaticReady)
                Status("等待上车", "上车后会自动连接，也可以直接点“开始连接”", 0, false)
            else Status("未连接", "点“开始连接”，再到车机上打开 CarPlay", 0, false)
            is LinkState.Negotiating -> if (link.mfiRejected) Status("车机验证没有通过", "正在等车机重试。一直不行，就换一个车型再试", 1, true, problem = true)
            else plainStep(link.step).let { (text, step) -> Status("正在连接", text ?: link.step.localizedStatus(context), step, true) }
            is LinkState.Connected -> {
                val shown = s.pipeline.writtenFrames > 0
                Status("已连接", if (shown) "正在向 ${carName(context, link)} 传输画面" else "${carName(context, link)} 已连上，正在准备画面", if (shown) 4 else 3, true)
            }
            is LinkState.Failed -> Status("连接失败", link.profileBlock?.display(context) ?: link.reason.localizedStatus(context), 0, false, problem = true)
            LinkState.Stopping -> Status("正在断开", "马上就好", 1, true, busy = true)
        }
        val recovery = s.receiverPairingRecovery?.takeIf(s::canResetPairing)
        return base.copy(
            resolution = s.video.resolution.takeIf { base.step >= 3 && it.isNotBlank() },
            fps = s.video.fps.takeIf { base.step == 4 },
            canMakeDiscoverable = canMakeDiscoverable && base.active,
            resetCar = recovery?.let { it.name ?: it.receiver },
            waitingForPhone = s.showJoviHelp || s.showCarLifeHelp,
        )
    }

    private fun carName(context: Context, link: LinkState.Connected): String {
        val selected = HeadUnitProfiles.selection().let { it.profile ?: it.lockedProfile }
        return selected?.takeIf { it.id == link.fallbackProfileId }?.displayText(context)?.label ?: link.carName.ifBlank { "车机" }
    }

    /** 协议步骤换成用户看得懂、知道该做什么的说法。 */
    internal fun plainStep(step: String): Pair<String?, Int> = when (step) {
        "检查 Shizuku", "解析本机蓝牙身份" -> "正在准备手机蓝牙" to 1
        "等待车机开启 CarPlay" -> "请在车机上打开 CarPlay，并选择这台手机" to 1
        "等待车机蓝牙 iAP2 协商" -> "正在通过蓝牙和车机配对" to 2
        "静默加入车机热点", "等待车机更新 Wi-Fi 凭据" -> "正在连接车机的 Wi-Fi" to 2
        "连接车机局域网，首次请确认系统提示" -> "正在连接车机的 Wi-Fi，手机弹出提示时请点“连接”" to 2
        "查找车机 AirPlay 服务", "连接车机 AirPlay 端口", "Rust 核心层协商 AirPlay 会话" -> "正在建立画面通道" to 3
        "车机身份校验失败" -> "车机的配对信息对不上，请先断开，再重新配对" to 1
        else -> null to 2
    }

    // ---- 连接

    fun connect(activity: Activity, wired: Boolean, test: Boolean, host: DiscoverabilityHost?, oppo: Boolean = false) {
        if (wired) {
            val audio = SettingsStore.wiredAudio
            // 有声音时启动脚本会带起 Root 助手；静音时要自己启动，触摸和打开 CarWith 都靠它。
            if (!audio) WiredRootShell.ensureStarted(activity.application)
            WiredUsbController.startFromUi(activity, mode = if (test) "test" else "carwith", audio = audio && !test,
                provider = if (oppo) CarWithSourceProvider.Oppo else CarWithSourceProvider.Xiaomi)
        } else HyperCarRepo.connect(activity.applicationContext, host?.prompt)
    }

    fun disconnect(wired: Boolean) {
        if (wired) WiredUsbController.stopFromUi() else HyperCarRepo.disconnect(HyperCarRepo.snapshots.value.connectionAttemptId)
    }

    fun makeDiscoverable(host: DiscoverabilityHost?) {
        val offer = ReconnectDiscoverability.bmwInvitationOffer.value ?: return
        if (host != null && offer.attempt == HyperCarRepo.snapshots.value.connectionAttemptId) offer.choose(host.prompt)
    }

    /** 手机厂商自己的车联页面；打不开时返回 false。 */
    fun openPhoneCarLife(context: Context) = StartupRequirements.openSystemCarLife(context)

    /** 不能开始无线连接的原因；null 表示车型没有问题。 */
    fun modelProblem(context: Context): String? = HeadUnitProfiles.selection().blockReason(context)

    // ---- 准备工作

    fun needs(context: Context): List<Need> = needs(StartupRequirements.read(context), SettingsStore.autoConnect)

    internal fun needs(r: StartupReadiness, autoConnect: Boolean) = buildList {
        if (r.missingPermissions.isNotEmpty()) add(Need.PERMISSIONS)
        if (!r.bluetoothEnabled) add(Need.BLUETOOTH)
        if (!r.wifiEnabled) add(Need.WIFI)
        if (!r.locationEnabled) add(Need.LOCATION)
        if (autoConnect && !r.overlayAllowed) add(Need.OVERLAY)
    }

    fun missingPermissions(context: Context): Array<String> = AppPermissions.missingForPermissionSetup(context, false)

    fun openSettings(context: Context, need: Need) {
        val action = when (need) {
            Need.PERMISSIONS -> return AppPermissions.openAppDetails(context)
            Need.OVERLAY -> return AppPermissions.openOverlaySettings(context)
            Need.BLUETOOTH -> Settings.ACTION_BLUETOOTH_SETTINGS
            Need.WIFI -> Settings.ACTION_WIFI_SETTINGS
            Need.LOCATION -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
        }
        runCatching { context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    fun onPermissionResult() = HyperCarRepo.onDegradedPermissionResult()

    /** 首页可见时持续调用：检查还缺什么，条件齐了就开始等车。取消协程即停止。 */
    suspend fun watchNeeds(context: Context, onChange: (List<Need>) -> Unit) {
        io.github.hypercar.shizuku.ShizukuTools.refresh(context)
        var last: StartupReadiness? = null
        while (true) {
            val now = withContext(Dispatchers.IO) { StartupRequirements.read(context) }
            if (now != last) {
                HyperCarRepo.refreshSystemState()
                if (now.automaticReady != last?.automaticReady && SettingsStore.autoConnect) HyperCarRepo.startAutomaticListening(context)
                last = now
            }
            onChange(needs(now, SettingsStore.autoConnect))
            delay(1000)
        }
    }

    // ---- 设置

    /** 在组合里读它，设置变化后界面会刷新。 */
    val revision: Int get() = SettingsRevision.value

    val autoConnect: Boolean get() = SettingsStore.autoConnect && !SettingsStore.standbyPaused

    /** 返回 null 表示成功，否则是还缺的条件。 */
    fun setAutoConnect(context: Context, on: Boolean): String? {
        if (on) needs(StartupRequirements.read(context), true).takeIf { it.isNotEmpty() }?.let { missing ->
            return "请先准备好：" + missing.joinToString("、") { it.title }
        }
        HyperCarRepo.setAutoConnect(context, on)
        return null
    }

    var fps: Int
        get() = SettingsStore.videoFps
        set(v) { SettingsStore.videoFps = v }

    var wiredAudio: Boolean
        get() = SettingsStore.wiredAudio
        set(v) { SettingsStore.wiredAudio = v }

    val modelId: String get() = SettingsStore.headUnitProfileId

    fun modelName(context: Context): String = HeadUnitProfiles.selection().let { sel ->
        if (sel.profile?.id == HeadUnitProfiles.GENERIC.id) GENERIC_TITLE
        else (sel.profile ?: sel.lockedProfile)?.displayText(context)?.label ?: "请选择"
    }

    fun models(context: Context): List<CarModel> {
        val language = context.profileLanguage()
        return HeadUnitPicker.groups(HeadUnitProfiles.catalog().profiles).flatMap { g ->
            g.profiles.map { p ->
                val t = p.displayText(language)
                val generic = p.id == HeadUnitProfiles.GENERIC.id
                CarModel(p.id, g.displayLabel(language), if (generic) GENERIC_TITLE else t.label,
                    if (generic) "不知道选什么，就选这个" else (listOf(t.model) + t.vehicleModels).filter { it.isNotBlank() }.distinct().joinToString("、"),
                    t.pairingHint)
            }
        }.sortedByDescending { it.id == HeadUnitProfiles.GENERIC.id }
    }

    suspend fun selectModel(context: Context, id: String): String? =
        HyperCarRepo.selectHeadUnitProfile(context, id, SettingsStore.targetCarMac, keepTarget = true)

    val targetCar: String? get() = SettingsStore.targetCarMac

    /** 手机蓝牙里已配对的设备，加上以前连过的车机。 */
    fun cars(context: Context): List<Car> {
        val bonded = runCatching {
            if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) emptyList()
            else context.getSystemService(BluetoothManager::class.java).adapter.bondedDevices.map { PairedReceiver(it.address, it.name.orEmpty()) }
        }.getOrDefault(emptyList())
        val known = SettingsStore.pairedCars.mapNotNull(PairedReceiver::fromRecord)
        return (bonded.filter { it.deviceName != null } + known + bonded).distinctBy { it.mac.uppercase() }
            .map { Car(it.mac, it.deviceName ?: it.mac, SettingsStore.isCarPaired(it.mac)) }.sortedByDescending { it.paired }
    }

    suspend fun resetFailedPairing(context: Context): String {
        val recovery = HyperCarRepo.snapshots.value.receiverPairingRecovery ?: return "这次连接已经结束，不用重置了"
        return HyperCarRepo.resetPairingFromFailure(recovery).localizedStatus(context)
    }

    suspend fun resetAllPairings(context: Context): String = HyperCarRepo.resetAllPairingIdentities().localizedStatus(context)

    /** 默认不记日志；跟随主程序的“详细协议日志”开关。 */
    fun setLogging(on: Boolean) {
        if (HyperCarRepo.logRecording != on || SettingsStore.debugLogEnabled != on) HyperCarRepo.setLogRecording(on)
    }

    fun logFile(context: Context) = java.io.File(context.filesDir, "hypercar-session.log")

    val busy: Boolean get() = HyperCarRepo.hasCurrentSession || WiredUsbController.state.value.let { it.running || it.busy }

    private const val GENERIC_TITLE = "通用车型"
}
