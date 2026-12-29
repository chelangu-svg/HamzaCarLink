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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.service.UsbLinkForegroundService
import dev.caraalink.settings.AppSettings
import dev.caraalink.wireless.NearbyDevice
import dev.caraalink.wireless.WirelessLink
import dev.caraalink.wireless.listOrder
import kotlinx.coroutines.delay
import java.net.InetAddress

internal val NEARBY_PERMISSION =
    if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION

/** 选一次车机：实时扫描 Wi-Fi 直连设备，上次连过的排在最前。 */
@Composable
fun NearbyCarsScreen(onBack: () -> Unit, onConnecting: () -> Unit) {
    val context = LocalContext.current
    val activity = context as? android.app.Activity
    val remembered = remember { AppSettings.wirelessCar(context) }
    var granted by remember { mutableStateOf(context.checkSelfPermission(NEARBY_PERMISSION) == PackageManager.PERMISSION_GRANTED) }
    var asks by remember { mutableStateOf(0) }
    var wifiOn by remember { mutableStateOf(true) }
    var peers by remember { mutableStateOf(emptyList<NearbyDevice>()) }
    var connecting by remember { mutableStateOf<String?>(null) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        asks++
    }

    // Settings and the Wi-Fi panel can change both while this screen is away, so re-read them on resume.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                granted = context.checkSelfPermission(NEARBY_PERMISSION) == PackageManager.PERMISSION_GRANTED
                wifiOn = context.getSystemService(WifiManager::class.java)?.isWifiEnabled != false
                delay(2_000)
            }
        }
    }
    LaunchedEffect(Unit) { if (!granted) ask.launch(NEARBY_PERMISSION) }

    if (granted && wifiOn) {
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

    Page("附近的车机", "请让车机停留在手机互联页面", onBack, 24) {
        when {
            !granted -> Notice("需要“附近的设备”权限", "用来通过 Wi-Fi 直连查找车机。", "授权") {
                // 用户选过“不再询问”后系统不再弹窗，只能去应用设置里开。
                if (asks > 0 && activity?.shouldShowRequestPermissionRationale(NEARBY_PERMISSION) == false) {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } else {
                    ask.launch(NEARBY_PERMISSION)
                }
            }
            !wifiOn -> Notice("请打开 Wi-Fi", "只需打开开关，不必加入任何网络。", "打开 Wi-Fi 设置") {
                context.startActivity(Intent(Settings.Panel.ACTION_WIFI))
            }
            else -> {
                Row(Modifier.padding(start = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text("正在查找…", Modifier.padding(start = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (peers.isNotEmpty()) Section {
                    peers.forEach { device ->
                        val note = when {
                            connecting == device.address -> "正在连接…"
                            remembered?.address.equals(device.address, ignoreCase = true) -> "上次连接的车机"
                            device.isCar -> "可能是车机"
                            else -> "其它设备"
                        }
                        ValueRow(device.name, "连接", note) {
                            if (connecting == null) {
                                connecting = device.address
                                startWireless(context, device.address, device.name)
                                onConnecting()
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Notice(title: String, body: String, button: String, onClick: () -> Unit) = Section {
    Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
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
