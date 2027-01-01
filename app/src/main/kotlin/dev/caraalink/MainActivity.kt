package dev.caraalink

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.caraalink.carplay.CarPlayOutput
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionSnapshot
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.diagnostics.CrashMarker
import dev.caraalink.diagnostics.PerfStats
import dev.caraalink.preview.PreviewActivity
import dev.caraalink.service.UsbLinkForegroundService
import dev.caraalink.settings.AppSettings
import dev.caraalink.settings.AppSettings.Output
import dev.caraalink.source.SourceCatalog
import dev.caraalink.source.SourceId
import dev.caraalink.ui.AboutScreen
import dev.caraalink.ui.CalibrationScreen
import dev.caraalink.ui.CarModelScreen
import dev.caraalink.ui.CarPlayInfo
import dev.caraalink.ui.Choice
import dev.caraalink.ui.GlassScaffold
import dev.caraalink.ui.HelpScreen
import dev.caraalink.ui.HomeActions
import dev.caraalink.ui.HomeModel
import dev.caraalink.ui.HomeScreen
import dev.caraalink.ui.HomeUi
import dev.caraalink.ui.MenuItem
import dev.caraalink.ui.NEARBY_PERMISSION
import dev.caraalink.ui.NearbyCarsScreen
import dev.caraalink.ui.CarHomeAppsScreen
import dev.caraalink.ui.SettingsPage
import dev.caraalink.ui.SettingsScreen
import dev.caraalink.ui.Tips
import dev.caraalink.ui.carToRetry
import dev.caraalink.ui.homeUi
import dev.caraalink.ui.idleHint
import dev.caraalink.ui.isRepeatedAttach
import dev.caraalink.ui.shouldAutoConnect
import dev.caraalink.ui.startWireless
import dev.caraalink.ui.theme.BridgeTheme
import io.github.hypercar.carplay.CarPlayControl
import io.github.hypercar.carplay.DiscoverabilityHost
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class SubPage { HELP, NEARBY, CALIBRATION, CAR_APPS, CAR_MODEL }

/** 唯一的主界面，也是系统把“车机已插入”事件送达的地方。 */
class MainActivity : ComponentActivity() {
    private var notice by mutableStateOf<String?>(null)
    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}

    private val askCarPlayPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        CarPlayControl.onPermissionResult()
        // 已经被永久拒绝时系统不会再弹窗，直接带用户去权限页。
        if (result.isNotEmpty() && result.keys.any { !granted(it) && !shouldShowRequestPermissionRationale(it) }) {
            CarPlayControl.openSettings(this, CarPlayControl.Need.PERMISSIONS)
        }
    }
    private var discoverability: DiscoverabilityHost? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (CarPlayOutput.available) {
            CarPlayControl.prepare(this)
            discoverability = DiscoverabilityHost(this)
        }
        Log.i(TAG, "onCreate: action=${intent?.action}")
        CrashMarker.consumeLastCrash(this)?.let { Tips.show("上次运行异常退出：$it") }
        ContextCompat.registerReceiver(this, usbPermission, IntentFilter(ACTION_USB_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED)
        startOnAttach(intent, recreated = savedInstanceState != null)
        if (savedInstanceState == null && Build.VERSION.SDK_INT >= 33) request(Manifest.permission.POST_NOTIFICATIONS)
        setContent { BridgeTheme { App() } }
    }

    override fun onDestroy() {
        unregisterReceiver(usbPermission)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        Log.i(TAG, "onNewIntent: action=${intent.action}")
        startOnAttach(intent)
    }

    override fun onStart() {
        super.onStart()
        if (!AppSettings.autoConnect(this) || !AppSettings.preferWireless(this) || AppSettings.output(this) != Output.CARBITLINK) return
        // 没有权限时扫描必然失败，等用户自己点无线连接再申请。
        if (granted(NEARBY_PERMISSION) && shouldAutoConnect(ConnectionStateHolder.snapshot, AppSettings.wirelessCar(this) != null)) {
            startWireless(this)
        }
    }

    @Composable
    private fun App() {
        val pager = rememberPagerState { MENU.size }
        val scope = rememberCoroutineScope()
        var sub by rememberSaveable { mutableStateOf<SubPage?>(null) }
        val back = { sub = null }
        BackHandler(enabled = sub != null || pager.currentPage != 0) {
            if (sub != null) back() else scope.launch { pager.animateScrollToPage(0) }
        }
        var changes by remember { mutableIntStateOf(0) }
        GlassScaffold(MENU, pager, sub, subPage = {
            when (it) {
                SubPage.HELP -> HelpScreen(AppSettings.source(this), AppSettings.output(this), back)
                SubPage.NEARBY -> NearbyCarsScreen(back) { sub = null }
                SubPage.CALIBRATION -> CalibrationScreen(back)
                SubPage.CAR_APPS -> CarHomeAppsScreen(back)
                SubPage.CAR_MODEL -> CarModelScreen(back)
            }
        }) {
            when (it) {
                0 -> Home(shown = pager.settledPage == 0, onHelp = { sub = SubPage.HELP }, onPickCar = { sub = SubPage.NEARBY }, onModel = { sub = SubPage.CAR_MODEL }, onChanged = { changes++ })
                1 -> SettingsScreen(changes) { p ->
                    sub = when (p) {
                        SettingsPage.CAR_APPS -> SubPage.CAR_APPS
                        SettingsPage.CALIBRATION -> SubPage.CALIBRATION
                        SettingsPage.CAR_MODEL -> SubPage.CAR_MODEL
                    }
                }
                else -> AboutScreen()
            }
        }
    }

    @Composable
    private fun Home(shown: Boolean, onHelp: () -> Unit, onPickCar: () -> Unit, onModel: () -> Unit, onChanged: () -> Unit) {
        var snapshot by remember { mutableStateOf(ConnectionStateHolder.snapshot) }
        DisposableEffect(Unit) {
            val l: (ConnectionSnapshot) -> Unit = { s -> runOnUiThread { snapshot = s } }
            ConnectionStateHolder.addListener(l)
            onDispose { ConnectionStateHolder.removeListener(l) }
        }
        var fps by remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) { while (true) { fps = PerfStats.mirrorFps; delay(1000) } }
        var version by remember { mutableIntStateOf(0) }
        // 滑回首页时重新读取设置和可用来源。
        LaunchedEffect(shown) { if (shown) version++ }
        val changed = { block: () -> Unit -> block(); notice = null; version++; onChanged() }
        val output = remember(version) { AppSettings.output(this) }
        val source = remember(version) { AppSettings.source(this) }
        val carPlayOn = output.isCarPlay && CarPlayOutput.available
        val wiredCarPlay = output == Output.CARPLAY_WIRED
        var needs by remember { mutableStateOf(emptyList<CarPlayControl.Need>()) }
        var status by remember { mutableStateOf<CarPlayControl.Status?>(null) }
        LaunchedEffect(carPlayOn, output, source) {
            status = null
            needs = emptyList()
            if (!carPlayOn) return@LaunchedEffect
            CarPlayOutput.sync(this@MainActivity)
            launch { CarPlayControl.status(this@MainActivity, wiredCarPlay).collect { status = it } }
            // 有线只用数据线和 Root，不需要蓝牙和 Wi-Fi 权限。
            if (!wiredCarPlay) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { CarPlayControl.watchNeeds(this@MainActivity) { needs = it } }
        }
        // 所有输出共用这一份来源列表；当前输出用不了的变灰并说明原因。
        val sources = remember(version, snapshot.link) {
            SourceCatalog.list(this).map {
                val blocked = if (carPlayOn) CarPlayOutput.unsupported(it.id, wiredCarPlay) else null
                Choice(it.id, it.id.title, blocked ?: it.note, it.ready && blocked == null)
            }
        }
        val scope = rememberCoroutineScope()
        val cp = status.takeIf { carPlayOn }
        val streaming = snapshot.phase == ConnectionPhase.STREAMING
        val model = remember(version, snapshot, fps, notice, cp, needs, CarPlayControl.revision) {
            HomeModel(
                ui = when {
                    cp != null -> HomeUi(cp.title, cp.detail, cp.step, cp.active, cp.problem)
                    carPlayOn -> HomeUi("未连接", "正在读取状态", 0, false)
                    else -> homeUi(snapshot, idleHint(output, AppSettings.preferWireless(this)))
                },
                sources = sources,
                source = AppSettings.source(this),
                output = AppSettings.output(this), carPlay = CarPlayOutput.available,
                wireless = AppSettings.preferWireless(this),
                carName = AppSettings.wirelessCar(this)?.name,
                resolution = if (carPlayOn) cp?.resolution else snapshot.videoSize?.let { "${it.first} × ${it.second}" },
                fps = if (carPlayOn) cp?.fps?.toString() else if (streaming) "$fps" else null,
                notice = notice,
                protocol = if (carPlayOn) null else snapshot.protocol,
                bluetooth = if (carPlayOn) null else snapshot.soundOnPhone,
                carPlayInfo = if (!carPlayOn) null else CarPlayInfo(
                    needs = needs,
                    model = if (wiredCarPlay) null else CarPlayControl.modelName(this),
                    busy = cp?.busy == true,
                    canMakeDiscoverable = cp?.canMakeDiscoverable == true,
                    resetCar = cp?.resetCar,
                    openPhoneApp = cp?.waitingForPhone == true,
                ),
            )
        }
        HomeScreen(model, HomeActions(
            onStart = { start(onPickCar) },
            onStop = { if (carPlayOn) CarPlayControl.disconnect(wiredCarPlay) else startService(Intent(this, UsbLinkForegroundService::class.java).setAction(UsbLinkForegroundService.ACTION_STOP)) },
            onSource = { id ->
                changed { AppSettings.setSource(this, id) }
                if (id == SourceId.ANDROID_AUTO) request(Manifest.permission.RECORD_AUDIO)
            },
            onOutput = { changed { AppSettings.setOutput(this, it); CarPlayOutput.sync(this) } },
            onWireless = { changed { AppSettings.setPreferWireless(this, it) } },
            onPickCar = onPickCar,
            onHelp = onHelp,
            onNeed = { need ->
                val missing = if (need == CarPlayControl.Need.PERMISSIONS) CarPlayControl.missingPermissions(this) else emptyArray()
                if (missing.isEmpty()) CarPlayControl.openSettings(this, need) else askCarPlayPermissions.launch(missing)
            },
            onModel = onModel,
            onMakeDiscoverable = { CarPlayControl.makeDiscoverable(discoverability) },
            onResetPairing = { scope.launch { notice = CarPlayControl.resetFailedPairing(this@MainActivity) } },
            onBluetooth = { runCatching { startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) } },
            onOpenPhoneApp = { if (!CarPlayControl.openPhoneCarLife(this)) notice = "无法打开手机车联，请从手机设置进入" },
        ))
    }

    private fun start(pickCar: () -> Unit) {
        notice = null
        val chosen = SourceCatalog.list(this).firstOrNull { it.id == AppSettings.source(this) }
        if (chosen == null || !chosen.ready) {
            notice = chosen?.note ?: "当前来源不可用，请更换"
            return
        }
        when {
            AppSettings.output(this).isCarPlay -> notice = CarPlayOutput.connect(this, discoverability)
            AppSettings.output(this) == Output.LOCAL -> startActivity(Intent(this, PreviewActivity::class.java))
            AppSettings.output(this) == Output.CARBITLINK && AppSettings.preferWireless(this) -> {
                val car = carToRetry(ConnectionStateHolder.snapshot, AppSettings.wirelessCar(this))
                if (car == null || !granted(NEARBY_PERMISSION)) pickCar() else startWireless(this, car.address, car.name)
            }
            AppSettings.output(this) == Output.ICCOA -> pickCar()
            AppSettings.output(this) == Output.AUTO && getSystemService(UsbManager::class.java).accessoryList.isNullOrEmpty() -> pickCar()
            else -> startCable()
        }
    }

    private fun startCable() {
        val usb = getSystemService(UsbManager::class.java)
        val accessory = usb.accessoryList?.firstOrNull()
        when {
            accessory == null -> notice = "没有检测到车机。请插好数据线，并在车机上打开${when (AppSettings.output(this)) {
                Output.ANDROID_AUTO -> " Android Auto "
                Output.CARBITLINK -> "亿连或手机互联"
                else -> "手机互联"
            }}页面。"
            usb.hasPermission(accessory) -> startCableSession(accessory)
            else -> usb.requestPermission(accessory, PendingIntent.getBroadcast(this, 1,
                Intent(ACTION_USB_PERMISSION).setPackage(packageName), PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
    }

    private val usbPermission = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) startCable()
            else notice = "未获得 USB 权限，请重试并点“确定”"
        }
    }

    private fun startOnAttach(intent: Intent?, recreated: Boolean = false) {
        if (intent?.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) return
        val fromRecents = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        // 有线 CarPlay 要独占这根线，不能同时再开一路 Android Auto 或亿连。
        if (AppSettings.output(this) == Output.CARPLAY_WIRED) return
        if (isRepeatedAttach(recreated || fromRecents, ConnectionStateHolder.snapshot)) return
        @Suppress("DEPRECATION")
        val accessory = intent.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY) ?: return
        if (!AppSettings.autoConnect(this)) {
            notice = "已识别车机，请点“开始连接”"
            return
        }
        startCableSession(accessory)
    }

    private fun startCableSession(accessory: UsbAccessory) {
        startForegroundService(Intent(this, UsbLinkForegroundService::class.java)
            .setAction(UsbLinkForegroundService.ACTION_START_SESSION)
            .putExtra(UsbManager.EXTRA_ACCESSORY, accessory))
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    private fun request(permission: String) { if (!granted(permission)) askPermissions.launch(arrayOf(permission)) }

    private companion object {
        const val TAG = "MainActivity"
        val MENU = listOf(MenuItem("首页", R.drawable.ic_home), MenuItem("设置", R.drawable.ic_settings), MenuItem("关于", R.drawable.ic_info))
        const val ACTION_USB_PERMISSION = "dev.caraalink.USB_PERMISSION"
    }
}
