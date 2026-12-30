package dev.caraalink.carplay

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import dev.caraalink.settings.AppSettings
import dev.caraalink.settings.AppSettings.Output
import dev.caraalink.source.SourceId
import io.github.hypercar.HyperCarRuntime

/** CarPlay 输出。协议、画面和连接页面都来自 :hypercar 模块，这里只负责按需启动它。 */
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
        if (on) HyperCarRuntime.start(app, output == Output.CARPLAY_WIRED, null)
    }

    /** 换了输出方式后调用。 */
    fun onOutputChanged(context: Context, output: Output) {
        if (!output.isCarPlay) setComponents(context, false)
    }

    fun open(activity: Activity) {
        if (!available) return
        setComponents(activity, true)
        HyperCarRuntime.start(activity.application, AppSettings.output(activity) == Output.CARPLAY_WIRED,
            sourceKey(AppSettings.source(activity)))
        activity.startActivity(Intent().setClassName(activity, "io.github.hypercar.ui.MainActivity"))
    }

    /** 我们的来源对应到 CarPlay 模块的来源；它不支持的返回 null，在它自己的页面里选。 */
    internal fun sourceKey(id: SourceId): String? = when (id) {
        SourceId.CARWITH, SourceId.OPPO_CAR -> "carwith"
        SourceId.VIVO_JOVI, SourceId.HONOR_AUTO, SourceId.SAMSUNG_CARLINK -> "system_carlife"
        else -> null
    }

    private fun setComponents(context: Context, on: Boolean) = COMPONENTS.forEach {
        runCatching {
            context.packageManager.setComponentEnabledSetting(ComponentName(context.packageName, "io.github.hypercar.$it"),
                if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP)
        }
    }

    private val COMPONENTS = listOf("autowake.CarBluetoothReceiver", "autowake.CarCompanionService", "iap2.Iap2InCallService",
        "carui.MusicNotificationListener", "wired.WiredUsbReceiver")
}
