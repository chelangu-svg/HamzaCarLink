// 改写自 AionLink Open（https://github.com/codepdbh/aionlink-open，GPL-3.0-or-later）的 P2pConnector。
// 2026-12 改动：只保留 Wi-Fi 直连和认证，去掉探测功能，改为中文提示。
package dev.caraalink.iccoa

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * 加入车机的 Wi-Fi 直连并完成配对认证。不改动手机的 Wi-Fi 设置，也不会断开别的直连。
 * 回调都在主线程。
 */
@SuppressLint("MissingPermission")
class IccoaNetwork(
    private val context: Context, private val log: (String) -> Unit, private val onFailed: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(WifiP2pManager::class.java)
    private val wifi = context.getSystemService(WifiManager::class.java)
    private var channel: WifiP2pManager.Channel? = null
    private var target: CarNetwork? = null
    private var onJoined: (() -> Unit)? = null
    private var owner: InetAddress? = null
    private var interfaceName: String? = null
    private var submitted = false
    private var registered = false
    @Volatile private var closed = false
    @Volatile private var network: Network? = null
    private var timeout: Runnable? = null

    /** 先确认手机能用 Wi-Fi 直连，并取得要告诉车机的本机信息。 */
    fun prepare(onReady: (address: String, fiveGhz: Boolean) -> Unit) {
        if (manager == null || wifi?.isWifiEnabled != true) return fail("请先打开手机的 Wi-Fi，不必加入任何网络")
        arm(10_000, "手机的 Wi-Fi 直连没有响应，请开关一次 Wi-Fi 再试")
        try {
            val c = manager.initialize(context, Looper.getMainLooper()) { fail("Wi-Fi 直连被系统关闭") } ?: return fail("这台手机不支持 Wi-Fi 直连")
            channel = c
            manager.requestGroupInfo(c) { group ->
                if (closed) return@requestGroupInfo
                if (group != null) return@requestGroupInfo fail("手机正连着另一个 Wi-Fi 直连设备，请先断开它")
                manager.requestDeviceInfo(c) { device ->
                    if (closed) return@requestDeviceInfo
                    disarm()
                    onReady(device?.deviceAddress.orEmpty(), wifi.is5GHzBandSupported)
                }
            }
        } catch (_: SecurityException) { fail("缺少“附近的设备”权限") }
    }

    fun join(info: CarNetwork, onJoined: () -> Unit) {
        val c = channel ?: return
        // 热点方式没有可参照的实车记录，不能假装支持。
        if (info.hotspot) return fail("这台车机要求用热点方式连接，目前只支持 Wi-Fi 直连")
        target = info
        this.onJoined = onJoined
        arm(45_000, "没能加入车机的 Wi-Fi 直连。手机上如果弹出连接提示，请点接受")
        try {
            val filter = IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else context.registerReceiver(receiver, filter)
            registered = true
            val config = WifiP2pConfig.Builder().setDeviceAddress(MacAddress.fromString(info.mac))
                .setNetworkName(info.ssid).setPassphrase(info.passphrase)
                .setGroupOperatingFrequency(info.frequency).enablePersistentMode(false).build()
            submitted = true
            manager.connect(c, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() = check()
                override fun onFailure(reason: Int) = fail(if (reason == WifiP2pManager.BUSY) "手机的 Wi-Fi 直连正忙，请等几秒再试" else "手机没能发起 Wi-Fi 直连（$reason）")
            })
        } catch (_: SecurityException) { fail("缺少“附近的设备”权限") }
        catch (_: IllegalArgumentException) { fail("手机不接受车机给出的 Wi-Fi 参数") }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = check()
    }

    private fun check() {
        val c = channel ?: return
        if (closed) return
        try {
            manager.requestConnectionInfo(c) { link ->
                if (closed) return@requestConnectionInfo
                if (!link.groupFormed) {
                    if (owner != null) fail("和车机的 Wi-Fi 直连断开了")
                    return@requestConnectionInfo
                }
                manager.requestGroupInfo(c) { group ->
                    val expected = target
                    if (closed || owner != null || expected == null) return@requestGroupInfo
                    if (group == null || link.isGroupOwner || group.networkName != expected.ssid) {
                        return@requestGroupInfo fail("加入的 Wi-Fi 直连不是选中的车机")
                    }
                    val address = link.groupOwnerAddress
                    if (address == null || group.`interface`.isNullOrBlank()) return@requestGroupInfo fail("没有拿到车机的网络地址")
                    owner = address
                    interfaceName = group.`interface`
                    disarm()
                    log("p2p joined, ${expected.frequency} MHz")
                    onJoined?.invoke()
                }
            }
        } catch (_: SecurityException) { fail("“附近的设备”权限被收回") }
    }

    /** 在组好的直连网络上认证。[pin] 用完即清零。 */
    fun authenticate(link: IccoaLink, pin: ByteArray, clientId: String) {
        val host = owner?.hostAddress ?: return
        val name = interfaceName
        Thread({
            // 分配地址可能比组网晚一点。
            var source: String? = null
            val until = System.nanoTime() + 5_000_000_000
            while (source == null && !closed && System.nanoTime() < until) {
                source = runCatching {
                    IccoaLink.sourceAddress(host, NetworkInterface.getByName(name)?.interfaceAddresses.orEmpty().map { "${it.address?.hostAddress}/${it.networkPrefixLength}" })
                }.getOrNull()
                if (source == null) Thread.sleep(200)
            }
            if (source == null) {
                pin.fill(0)
                main.post { fail("手机没有拿到直连网络的地址") }
                return@Thread
            }
            @Suppress("DEPRECATION")
            network = context.getSystemService(ConnectivityManager::class.java).let { cm ->
                runCatching { cm.allNetworks.firstOrNull { cm.getLinkProperties(it)?.interfaceName == name } }.getOrNull()
            }
            val result = link.authenticate(host, source, pin, clientId, Build.MODEL.take(20).ifBlank { "Android" })
            main.post {
                if (closed) return@post
                log("auth: $result")
                if ("CONFIRM_SENT" !in result) fail(explain(result))
            }
        }, "iccoa-auth").apply { isDaemon = true; start() }
    }

    /** 让认证用的套接字走直连网络。[fd] 归 Rust 所有，这里只借用一个副本。 */
    fun bind(fd: Int): Boolean {
        val n = network ?: return false
        return runCatching { ParcelFileDescriptor.fromFd(fd).use { n.bindSocket(it.fileDescriptor) } }.isSuccess
    }

    private fun arm(ms: Long, message: String) {
        disarm()
        timeout = Runnable { fail(message) }.also { main.postDelayed(it, ms) }
    }
    private fun disarm() { timeout?.let(main::removeCallbacks); timeout = null }

    private fun fail(reason: String) {
        if (closed) return
        log("network failed: $reason")
        close()
        onFailed(reason)
    }

    fun close() {
        if (closed) return
        closed = true
        disarm()
        if (registered) runCatching { context.unregisterReceiver(receiver) }
        val c = channel ?: return
        channel = null
        runCatching {
            if (submitted && owner == null) manager?.cancelConnect(c, null)
            if (owner != null) manager?.removeGroup(c, null)
        }
        // 留一点时间让上面的请求送出去。
        main.postDelayed({ runCatching { c.close() } }, 500)
    }

    companion object {
        internal fun explain(result: String) = when {
            "BAD_PROOF" in result -> "配对码不对，请看车机上当前显示的六位数字"
            "result=4" in result -> "车机不接受这种投屏方式"
            Regex("result=(\\d|OTHER)").containsMatchIn(result) && "result=0" !in result -> "车机拒绝了配对，请核对车机上当前显示的六位数字"
            "TIMEOUT" in result || "CLOSED" in result -> "车机没有回应配对请求，请让车机重新显示配对码后再试"
            else -> "和车机配对失败，请导出日志"
        }
    }
}
