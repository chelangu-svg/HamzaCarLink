package dev.caraalink.root

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Looper
import android.os.Process
import kotlin.system.exitProcess

/**
 * 在单独的 app_process 进程里以 uid 2000（shell）运行：请系统连接一台已经配对的蓝牙设备，做完就退出。
 * 普通应用没有这个权限，shell 有。只认名称完全相同的已配对设备，不配对、不改设置。
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi", "BlockedPrivateApi", "MissingPermission", "NewApi")
object BluetoothConnector {
    private const val SHELL = "com.android.shell"
    const val NOT_PAIRED = "NOT_PAIRED"

    /** 阻塞，不要在主线程调用。返回这次尝试的结果，写进日志。 */
    fun connect(context: Context, name: String): String {
        if (Build.VERSION.SDK_INT < 31) return "需要 Android 12"
        // 名称来自车机，按十六进制传，不让它有机会成为命令的一部分。
        val hex = name.toByteArray().joinToString("") { "%02x".format(it) }
        return RootShell.run("app_process -Djava.class.path=${context.applicationInfo.sourceDir} /system/bin ${BluetoothConnector::class.java.name} $hex", uid = 2000).output
            .lineSequence().lastOrNull { it.startsWith(RESULT) }?.removePrefix(RESULT) ?: "Root 进程没有返回结果"
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val result = runCatching {
            val name = String(args[0].chunked(2).map { it.toInt(16).toByte() }.toByteArray())
            val adapter = adapter()
            if (!adapter.isEnabled) return@runCatching "蓝牙未打开"
            val device = adapter.bondedDevices.firstOrNull { it.name == name } ?: return@runCatching NOT_PAIRED
            "connect=" + device.javaClass.getMethod("connect").invoke(device)
        }.getOrElse { "失败：${it.cause ?: it}" }
        println(RESULT + result)
        System.out.flush()
        exitProcess(0)
    }

    private const val RESULT = "RESULT "

    private fun adapter(): BluetoothAdapter {
        @Suppress("DEPRECATION")
        Looper.prepareMainLooper()
        val at = Class.forName("android.app.ActivityThread")
        val system = at.getMethod("getSystemContext").invoke(at.getMethod("systemMain").invoke(null)) as Context
        // 命令行进程不会自动初始化蓝牙模块，不补这一步就拿不到适配器。
        val init = Class.forName("android.bluetooth.BluetoothFrameworkInitializer")
        if (init.getMethod("getBluetoothServiceManager").invoke(null) == null) {
            val manager = Class.forName("android.os.BluetoothServiceManager")
            init.getMethod("setBluetoothServiceManager", manager).invoke(null, manager.getConstructor().newInstance())
        }
        val who = AttributionSource.Builder(Process.myUid()).setPackageName(SHELL).build()
        val create = BluetoothAdapter::class.java.declaredMethods.first {
            it.name == "createAdapter" && it.parameterTypes.size == 1 && it.parameterTypes[0] in setOf(Context::class.java, AttributionSource::class.java)
        }.apply { isAccessible = true }
        val argument: Any = if (create.parameterTypes[0] == AttributionSource::class.java) who else object : ContextWrapper(system) {
            override fun getPackageName() = SHELL
            override fun getOpPackageName() = SHELL
            override fun getAttributionSource() = who
        }
        return create.invoke(null, argument) as? BluetoothAdapter ?: error("没有蓝牙适配器")
    }
}
