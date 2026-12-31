// 改写自 AionLink Open（https://github.com/codepdbh/aionlink-open，GPL-3.0-or-later）的
// BluetoothDiscovery 和 BleNegotiator。2026-12 改动：合并为两个类、去掉诊断模式、改为中文提示。
package dev.caraalink.iccoa

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import dev.caraalink.wireless.NearbyDevice
import java.util.UUID

/** 查找正在广播 CarLink 服务的车机。只看广播里的服务编号，不连接任何设备。 */
@SuppressLint("MissingPermission")
class IccoaScanner(private val context: Context, private val log: (String) -> Unit, private val onFound: (List<NearbyDevice>) -> Unit) {
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val main = Handler(Looper.getMainLooper())
    private val found = LinkedHashMap<String, NearbyDevice>()
    private var running = false

    private val callback = object : ScanCallback() {
        override fun onScanResult(type: Int, result: ScanResult) {
            val address = result.device.address
            val name = (result.scanRecord?.deviceName ?: runCatching { result.device.name }.getOrNull())?.takeIf { it.isNotBlank() }
            main.post {
                if (!running) return@post
                val old = found[address]
                if (old != null && (name == null || name == old.name)) return@post
                found[address] = NearbyDevice(name ?: "CarLink 车机", address, isCar = true)
                onFound(found.values.toList())
            }
        }
        override fun onScanFailed(code: Int) = log("BLE scan failed: $code")
    }

    fun start() {
        if (running || !hasPermissions(context) || adapter?.isEnabled != true) return
        running = true
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid.fromString(ADVERTISED_SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            adapter.bluetoothLeScanner?.startScan(listOf(filter), settings, callback)
        } catch (e: RuntimeException) { log("BLE scan refused: ${e.javaClass.simpleName}") }
    }

    fun stop() {
        if (!running) return
        running = false
        try { adapter?.bluetoothLeScanner?.stopScan(callback) } catch (_: RuntimeException) { }
    }

    companion object {
        val PERMISSIONS: Array<String> = if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        fun hasPermissions(context: Context) = PERMISSIONS.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        fun bluetoothOn(context: Context) = context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
    }
}

/**
 * 用一次蓝牙交换拿到车机 Wi-Fi 直连的参数：写入手机信息和配对码，等车机通知网络信息。
 * 所有状态都在主线程上；一个对象只用一次。
 */
@SuppressLint("MissingPermission")
class IccoaBootstrap(
    private val context: Context, private val log: (String) -> Unit,
    private val onServer: (CarNetwork) -> Unit, private val onFailed: (String) -> Unit,
) {
    private enum class Stage { CONNECTING, MTU, SERVICES, SUBSCRIBING, WRITING, WAITING, DONE }
    private val main = Handler(Looper.getMainLooper())
    private var stage = Stage.CONNECTING
    private var gatt: BluetoothGatt? = null
    private var payload: ByteArray? = null
    private var mtu = 23
    private var tx: BluetoothGattCharacteristic? = null
    /** 车机的回应可能抢在写入确认之前到达，两样都齐了才往下走。 */
    private var response: CarNetwork? = null
    private val timeout = Runnable { fail("车机没有回应配对信息（停在 $stage）。请确认车机停在 CarLink 连接页面，再试一次") }

    fun start(address: String, info: ByteArray) {
        payload = info
        main.postDelayed(timeout, 30_000)
        try {
            val device = context.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(address)
            gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) fail("手机没能打开蓝牙连接，请重试")
        } catch (_: SecurityException) { fail("缺少蓝牙权限") }
        catch (_: RuntimeException) { fail("蓝牙不可用，请确认蓝牙已打开") }
    }

    fun cancel() {
        stage = Stage.DONE
        main.removeCallbacks(timeout)
        payload?.fill(0); payload = null
        response = null
        val link = gatt; gatt = null
        try { link?.disconnect(); link?.close() } catch (_: SecurityException) { }
    }

    private fun fail(reason: String) {
        if (stage == Stage.DONE) return
        log("bootstrap failed in $stage: $reason")
        cancel()
        onFailed(reason)
    }

    private fun next(s: Stage) { stage = s; log("bootstrap: $s") }

    private fun on(g: BluetoothGatt, block: () -> Unit) {
        main.post {
            if (stage == Stage.DONE || gatt !== g) return@post
            try { block() } catch (_: SecurityException) { fail("蓝牙权限被收回") }
            catch (_: IllegalStateException) { fail("蓝牙不可用") }
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) = on(g) {
            when {
                status != BluetoothGatt.GATT_SUCCESS -> fail("蓝牙连接车机失败（$status），请靠近车机再试")
                state == BluetoothProfile.STATE_CONNECTED && stage == Stage.CONNECTING -> { next(Stage.MTU); if (!g.requestMtu(512)) discover(g) }
                state == BluetoothProfile.STATE_DISCONNECTED -> fail("车机断开了蓝牙，请核对配对码后重试")
            }
        }
        override fun onMtuChanged(g: BluetoothGatt, size: Int, status: Int) = on(g) {
            if (stage != Stage.MTU) return@on
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = size
            discover(g)
        }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = on(g) {
            if (stage != Stage.SERVICES) return@on
            val service = g.getService(UUID.fromString(GATT_SERVICE))
            val client = service?.getCharacteristic(UUID.fromString(CLIENT_INFO))
            val server = service?.getCharacteristic(UUID.fromString(SERVER_INFO))
            if (status != BluetoothGatt.GATT_SUCCESS || client == null || server == null) return@on fail("这台车机没有提供 CarLink 配对服务")
            if ((payload?.size ?: 0) > minOf(512, mtu - 3)) return@on fail("蓝牙数据包太小（$mtu），无法发送配对信息")
            tx = client
            next(Stage.SUBSCRIBING)
            if (!g.setCharacteristicNotification(server, true)) return@on fail("无法接收车机的回应")
            val descriptor = server.getDescriptor(CCCD) ?: return@on write(g)
            val ok = if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION") run { descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(descriptor) }
            }
            if (!ok) fail("无法接收车机的回应")
        }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = on(g) {
            if (stage == Stage.SUBSCRIBING && d.uuid == CCCD) {
                if (status == BluetoothGatt.GATT_SUCCESS) write(g) else fail("车机拒绝了通知订阅（$status）")
            }
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) = on(g) {
            if (stage != Stage.WRITING || c.uuid != tx?.uuid) return@on
            if (status != BluetoothGatt.GATT_SUCCESS) return@on fail("车机没有收下配对信息（$status）")
            payload?.fill(0); payload = null
            next(Stage.WAITING)
            response?.let(::accept)
        }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) = receive(g, c, value)
        @Deprecated("Android 12 及以下")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) receive(g, c, c.value ?: ByteArray(0))
        }
        private fun receive(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid != UUID.fromString(SERVER_INFO)) return
            val copy = value.copyOf()
            on(g) {
                if (stage != Stage.WRITING && stage != Stage.WAITING) return@on
                val info = try { IccoaLink.serverInfo(copy) } catch (e: IllegalArgumentException) {
                    // 只记录哪一项不对，内容里有 Wi-Fi 密码。
                    return@on fail("车机返回的网络信息无法识别（${e.message}）")
                } finally { copy.fill(0) }
                response = info
                if (stage == Stage.WAITING) accept(info)
            }
        }
    }

    private fun discover(g: BluetoothGatt) { next(Stage.SERVICES); if (!g.discoverServices()) fail("无法读取车机的蓝牙服务") }

    private fun write(g: BluetoothGatt) {
        val target = tx ?: return
        val bytes = payload ?: return
        next(Stage.WRITING)
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(target, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run { target.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; target.value = bytes; g.writeCharacteristic(target) }
        }
        if (!ok) fail("手机没能发出配对信息，请重试")
    }

    private fun accept(info: CarNetwork) {
        log("bootstrap done: hotspot=${info.hotspot}, ${info.frequency} MHz")
        cancel()
        onServer(info)
    }

    private companion object { val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb") }
}

private const val ADVERTISED_SERVICE = "0000fcfb-0000-1000-8000-00805f9b34fb"
private const val GATT_SERVICE = "2abcc850-9935-4f8a-ba84-123456789100"
private const val CLIENT_INFO = "2abcc850-9935-4f8a-ba84-123456789101"
private const val SERVER_INFO = "2abcc850-9935-4f8a-ba84-123456789102"
