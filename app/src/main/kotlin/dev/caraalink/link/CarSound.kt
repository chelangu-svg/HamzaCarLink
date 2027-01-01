package dev.caraalink.link

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.root.BluetoothConnector
import dev.caraalink.settings.AppSettings
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 亿连协议留有传声音的位置，但要车机先打开：0x10020（ENABLE_DOWNLOAD_PHONE_AUDIO）里实车每次都把
 * music、tts、vr、talkie 全部设为 false，并要求 autoChangeToBT，也就是声音走蓝牙。声音数据的格式没有公开资料。
 * 车机还在 0x10400 里把自己的蓝牙名告诉手机，请手机连过去。这里负责连上；连不上就在首页提示。
 */
class CarSound(private val context: Context, private val log: (String) -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "car-sound").apply { isDaemon = true } }
    private var car: String? = null
    private var name: String? = null
    private var last: List<String>? = null
    private val attempts = Attempts()
    private var stopped = false

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = refresh()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = refresh()
    }

    fun start() = manager.registerAudioDeviceCallback(devices, main)

    /** 车机的介绍，里面有它的编号，有时也有蓝牙名。上次记下的名称先用着，车机往往过几分钟才报。 */
    @Synchronized
    fun introduced(info: JSONObject) {
        car = info.optString("HUID").ifBlank { null }
        name = info.optString("btName").ifBlank { null } ?: car?.let { AppSettings.carBluetooth(context, it) }
        refresh()
    }

    /** 车机报来的蓝牙名，还没准备好时是空的。 */
    @Synchronized
    fun bluetooth(json: String) {
        val reported = bluetoothName(json) ?: return
        name = reported
        car?.let { AppSettings.setCarBluetooth(context, it, reported) }
        refresh()
    }

    @Synchronized
    fun stop() {
        if (stopped) return
        stopped = true
        manager.unregisterAudioDeviceCallback(devices)
        worker.shutdownNow()
        ConnectionStateHolder.update { it.copy(soundOnPhone = null) }
    }

    @Synchronized
    private fun refresh() {
        if (stopped) return
        val found = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.type in BLUETOOTH }
        val names = found.map { "${it.type}:${it.productName}" }
        if (names != last) { last = names; log("bluetooth audio: ${names.ifEmpty { "not connected" }}") }
        val connected = found.isNotEmpty()
        attempts.connected = attempts.connected || connected
        ConnectionStateHolder.update { it.copy(soundOnPhone = if (connected) null else name ?: "车载蓝牙") }
        val target = name ?: return
        if (connected || !AppSettings.rootEnabled(context) || !attempts.next()) return
        worker.execute {
            log("connecting bluetooth: ${BluetoothConnector.connect(context, target)}")
            // 系统要几秒才连上；没连上就再试，次数用完为止。
            if (!worker.isShutdown) runCatching { worker.schedule(::refresh, RETRY_SECONDS, TimeUnit.SECONDS) }
        }
    }

    /** 一次连接里最多试三次，同时只试一次；连上过就不再试，用户中途自己断开蓝牙时不和他抢。 */
    internal class Attempts(private val clock: () -> Long = { System.nanoTime() / 1_000_000_000 }) {
        var connected = false
        private var left = 3
        private var at: Long? = null
        fun next(): Boolean {
            val now = clock()
            if (connected || left == 0 || at?.let { now - it < RETRY_SECONDS } == true) return false
            left--
            at = now
            return true
        }
    }

    companion object {
        internal const val RETRY_SECONDS = 15L
        private val BLUETOOTH = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER)
        internal fun bluetoothName(json: String): String? = runCatching { JSONObject(json).optString("name") }.getOrNull()?.ifBlank { null }
    }
}
