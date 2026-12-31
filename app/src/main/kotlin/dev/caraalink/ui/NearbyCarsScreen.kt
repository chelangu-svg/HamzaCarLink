package dev.caraalink.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.iccoa.IccoaScanner
import dev.caraalink.service.UsbLinkForegroundService
import dev.caraalink.settings.AppSettings
import dev.caraalink.ui.theme.Headline
import dev.caraalink.wireless.NearbyDevice
import dev.caraalink.wireless.WirelessLink
import dev.caraalink.wireless.listOrder
import java.net.InetAddress
import kotlinx.coroutines.delay

internal val NEARBY_PERMISSION =
    if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION

/** 列表里的一台车机。[carLink] 为 true 时通过蓝牙发现、要输入配对码，否则是亿连的 Wi-Fi 直连。 */
data class NearbyCar(val device: NearbyDevice, val carLink: Boolean)

/** 选一次车机：亿连和 CarLink 车机在同一个列表里，点哪台就用哪种协议。 */
@Composable
fun NearbyCarsScreen(onBack: () -> Unit, onConnecting: () -> Unit) {
    val context = LocalContext.current
    val activity = context as? android.app.Activity
    val output = remember { AppSettings.output(context) }
    val easyConn = output != AppSettings.Output.ICCOA
    val carLink = output == AppSettings.Output.ICCOA || output == AppSettings.Output.AUTO
    val permissions = remember { (listOf(NEARBY_PERMISSION) + if (carLink) IccoaScanner.PERMISSIONS.toList() else emptyList()).distinct() }
    fun missing() = permissions.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    val remembered = remember { AppSettings.wirelessCar(context) }
    var granted by remember { mutableStateOf(missing().isEmpty()) }
    var asks by remember { mutableStateOf(0) }
    var wifiOn by remember { mutableStateOf(true) }
    var bluetoothOn by remember { mutableStateOf(!carLink || IccoaScanner.bluetoothOn(context)) }
    var peers by remember { mutableStateOf(emptyList<NearbyDevice>()) }
    var carLinks by remember { mutableStateOf(emptyList<NearbyDevice>()) }
    var connecting by remember { mutableStateOf<String?>(null) }
    var pairing by remember { mutableStateOf<String?>(null) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = missing().isEmpty()
        asks++
    }

    // Settings and the Wi-Fi panel can change both while this screen is away, so re-read them on resume.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                granted = missing().isEmpty()
                wifiOn = context.getSystemService(WifiManager::class.java)?.isWifiEnabled != false
                bluetoothOn = !carLink || IccoaScanner.bluetoothOn(context)
                delay(2_000)
            }
        }
    }
    LaunchedEffect(Unit) { if (!granted) ask.launch(missing().toTypedArray()) }

    if (granted && wifiOn && easyConn) {
        DisposableEffect(Unit) {
            val link = WirelessLink(context, DiagnosticLogger(context, "wireless"), object : WirelessLink.Listener {
                override fun onPeers(found: List<NearbyDevice>) {
                    if (connecting == null) peers = listOrder(found, remembered)
                }
                override fun onCarReachable(host: String, local: InetAddress?) {}
                override fun onGroupLost() {}
                override fun onWifiOff() { wifiOn = false }
            })
            link.scan()
            onDispose { link.close() }
        }
    }
    if (granted && carLink && bluetoothOn) {
        DisposableEffect(Unit) {
            val scanner = IccoaScanner(context, DiagnosticLogger(context, "carlink")::log) { if (connecting == null) carLinks = it }
            scanner.start()
            onDispose { scanner.stop() }
        }
    }

    Page("附近的车机", if (easyConn) "请让车机停在手机互联页面" else "请让车机停在 CarLink 连接页面", onBack, 24) {
        val stage = if (!granted) 0 else if (!wifiOn) 1 else 2
        Crossfade(stage, Modifier.smoothHeight(), label = "stage") { at -> Column { when (at) {
            0 -> Notice("需要“附近的设备”权限", "用于查找附近的车机。", "去允许") {
                // 用户选过“不再询问”后系统不再弹窗，只能去应用设置里开。
                if (asks > 0 && missing().any { activity?.shouldShowRequestPermissionRationale(it) == false }) {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } else {
                    ask.launch(missing().toTypedArray())
                }
            }
            1 -> Notice("请打开 Wi-Fi", "只需打开开关，不必加入网络。", "去打开") {
                context.startActivity(Intent(Settings.Panel.ACTION_WIFI))
            }
            else -> {
                Reveal(!bluetoothOn) { Notice("请打开蓝牙", "查找 CarLink 车机需要蓝牙。", "去打开") {
                    context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                } }
                Row(Modifier.padding(start = 24.dp, top = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text("正在查找…", Modifier.padding(start = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                NearbyCarList(carLinks.map { NearbyCar(it, true) } + peers.map { NearbyCar(it, false) }, remembered?.address, connecting, pairing,
                    onPick = { car ->
                        if (connecting != null) return@NearbyCarList
                        if (car.carLink) pairing = car.device.address.takeIf { it != pairing }
                        else {
                            connecting = car.device.address
                            startWireless(context, car.device.address, car.device.name)
                            onConnecting()
                        }
                    },
                    onCode = { car, code ->
                        if (connecting == null) {
                            connecting = car.device.address
                            startCarLink(context, car.device, code)
                            onConnecting()
                        }
                    })
            }
        } } }
    }
}

@Composable
fun NearbyCarList(cars: List<NearbyCar>, remembered: String?, connecting: String?, pairing: String?, onPick: (NearbyCar) -> Unit, onCode: (NearbyCar, String) -> Unit) {
    Reveal(cars.isNotEmpty()) { Section { Column(Modifier.smoothHeight()) {
        cars.forEachIndexed { i, car ->
            if (i > 0) RowDivider()
            val device = car.device
            val note = when {
                connecting == device.address -> "正在连接…"
                car.carLink -> "CarLink 车机"
                remembered.equals(device.address, ignoreCase = true) -> "上次连接的车机"
                device.isCar -> "可能是亿连车机"
                else -> "其他设备"
            }
            ValueRow(device.name, "连接", note) { onPick(car) }
            key(device.address) { Reveal(car.carLink && pairing == device.address && connecting == null) { PairingCode { onCode(car, it) } } }
        }
    } } }
}

@Composable
private fun PairingCode(onSubmit: (String) -> Unit) {
    var code by remember { mutableStateOf("") }
    Column(Modifier.padding(horizontal = 24.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(code, { v -> code = v.filter { it in '0'..'9' }.take(6) }, Modifier.fillMaxWidth(),
            label = { Text("车机上的六位配对码") }, singleLine = true, shape = RoundedCornerShape(10.dp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        BigButton("配对并连接", enabled = code.length == 6) { onSubmit(code) }
    }
}

@Composable
private fun Notice(title: String, body: String, button: String, onClick: () -> Unit) = Section {
    Column(Modifier.padding(horizontal = 24.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, fontSize = 24.sp, fontFamily = Headline, color = MaterialTheme.colorScheme.onSurface)
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        BigButton(button, onClick = onClick)
    }
}

/** [address] 为 null 时连接记住的那台。 */
fun startWireless(context: Context, address: String? = null, name: String? = null) {
    val i = Intent(context, UsbLinkForegroundService::class.java).setAction(UsbLinkForegroundService.ACTION_START_WIRELESS)
    if (address != null) i.putExtra(UsbLinkForegroundService.EXTRA_CAR_ADDRESS, address).putExtra(UsbLinkForegroundService.EXTRA_CAR_NAME, name)
    context.startForegroundService(i)
}

/** 配对码只用这一次，不保存也不写日志。 */
fun startCarLink(context: Context, car: NearbyDevice, code: String) {
    context.startForegroundService(Intent(context, UsbLinkForegroundService::class.java).setAction(UsbLinkForegroundService.ACTION_START_CARLINK)
        .putExtra(UsbLinkForegroundService.EXTRA_CAR_ADDRESS, car.address).putExtra(UsbLinkForegroundService.EXTRA_CAR_NAME, car.name)
        .putExtra(UsbLinkForegroundService.EXTRA_CAR_CODE, code))
}
