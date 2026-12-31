package dev.caraalink.carplay

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import dev.caraalink.service.UsbLinkForegroundService
import dev.caraalink.settings.AppSettings
import dev.caraalink.settings.AppSettings.Output
import dev.caraalink.source.SourceId
import io.github.hypercar.HyperCarRuntime
import io.github.hypercar.carplay.CarPlayControl
import io.github.hypercar.carplay.DiscoverabilityHost

/** CarPlay 输出。协议和画面来自 :hypercar 模块，界面在我们自己的首页和设置里。 */
object CarPlayOutput {
    /** 协议核心只有 64 位 ARM 版本；安装包里没有它时不显示选项，免得点了闪退。 */
    val available: Boolean by lazy {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && Process.is64Bit() &&
            runCatching { System.loadLibrary("hypercar_core") }.isSuccess
    }

    /** 应用启动时：上次选的是 CarPlay 就恢复后台监听，否则确认它的系统组件处于关闭状态。 */
    fun restore(app: Application) {
        val output = AppSettings.output(app)
        val on = output.isCarPlay && available
        setComponents(app, on)
        if (on) HyperCarRuntime.start(app, output == Output.CARPLAY_WIRED, sourceKey(AppSettings.source(app)))
        if (on) CarPlayControl.setLogging(AppSettings.verboseLogging(app))
    }

    /** 换了输出方式或来源后调用。 */
    fun sync(activity: Activity) {
        if (AppSettings.output(activity).isCarPlay && available) start(activity)
        else {
            HyperCarRuntime.standDown()
            setComponents(activity, false)
        }
    }

    /** 开始连接。返回不能开始的原因，null 表示已经开始。 */
    fun connect(activity: Activity, host: DiscoverabilityHost?): String? {
        if (!available) return "这台手机不支持 CarPlay 输出"
        val wired = AppSettings.output(activity) == Output.CARPLAY_WIRED
        val source = AppSettings.source(activity)
        unsupported(source, wired)?.let { return it }
        start(activity)
        if (!wired) {
            CarPlayControl.modelProblem(activity)?.let { return it }
            CarPlayControl.needs(activity).filter { it != CarPlayControl.Need.OVERLAY }.takeIf { it.isNotEmpty() }
                ?.let { missing -> return "请先准备好：" + missing.joinToString("、") { it.title } }
        }
        // 同一根线上正在跑的亿连或 Android Auto 先停掉。
        if (wired) activity.stopService(Intent(activity, UsbLinkForegroundService::class.java))
        CarPlayControl.connect(activity, wired, source == SourceId.TEST_PATTERN, host, oppo = source == SourceId.OPPO_CAR)
        return null
    }

    fun unsupported(source: SourceId, wired: Boolean): String? = when {
        wired && source !in WIRED_SOURCES -> if (sourceKey(source) != null) "有线 CarPlay 暂不支持${source.title}，可以改用无线 CarPlay" else "有线 CarPlay 暂不支持${source.title}"
        !wired && sourceKey(source) == null -> "无线 CarPlay 暂不支持${source.title}"
        else -> null
    }

    private fun start(activity: Activity) {
        setComponents(activity, true)
        HyperCarRuntime.start(activity.application, AppSettings.output(activity) == Output.CARPLAY_WIRED, sourceKey(AppSettings.source(activity)))
        CarPlayControl.setLogging(AppSettings.verboseLogging(activity))
    }

    /** 我们的来源对应到 CarPlay 核心的来源；它不支持的返回 null。 */
    internal fun sourceKey(id: SourceId): String? = when (id) {
        SourceId.CARWITH, SourceId.OPPO_CAR -> "carwith"
        SourceId.VIVO_JOVI, SourceId.HONOR_AUTO, SourceId.SAMSUNG_CARLINK, SourceId.BAIDU_CARLIFE -> "system_carlife"
        else -> null
    }

    private fun setComponents(context: Context, on: Boolean) = COMPONENTS.forEach {
        runCatching {
            context.packageManager.setComponentEnabledSetting(ComponentName(context.packageName, "io.github.hypercar.$it"),
                if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP)
        }
    }

    private val WIRED_SOURCES = setOf(SourceId.CARWITH, SourceId.OPPO_CAR, SourceId.TEST_PATTERN)

    private val COMPONENTS = listOf("autowake.CarBluetoothReceiver", "autowake.CarCompanionService", "iap2.Iap2InCallService",
        "carui.MusicNotificationListener", "wired.WiredUsbReceiver")
}
