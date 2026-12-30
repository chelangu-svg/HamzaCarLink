package io.github.hypercar

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import io.github.hypercar.yadea.YadeaProjectionService
import io.github.hypercar.carui.CarUiSettings
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.settings.SettingsStore

/**
 * HamzaCarLink 改动：原来是 HyperCar 的 Application，这里改成按需初始化——
 * 只有用户把输出选成 CarPlay 时才启动，不影响其它输出方式。
 */
object HyperCarRuntime {
    /** 用户选的是有线（需要 Root 和内核组件）还是无线 CarPlay。 */
    @Volatile var wired = false
        private set
    private var app: Application? = null

    /** [source] 为 HyperCar 的画面来源（"carwith"、"system_carlife"），null 表示沿用它自己的设置。 */
    @Synchronized
    fun start(application: Application, wired: Boolean, source: String?) {
        this.wired = wired
        if (app == null) {
            app = application
            SettingsStore.init(application)
            if (!SettingsStore.carSourceSelected) SettingsStore.carSource = source ?: "carwith"
            onCreate(application)
            application.registerComponentCallbacks(object : android.content.ComponentCallbacks {
                override fun onConfigurationChanged(newConfig: Configuration) {
                    updateDeviceLanguage(application)
                    refreshNotificationChannels(application)
                }
                @Deprecated("Deprecated in Java") override fun onLowMemory() = Unit
            })
        } else if (source != null && !HyperCarRepo.hasCurrentSession) SettingsStore.carSource = source
        // 只有有线 CarPlay 才需要 Root，不在无线模式下弹授权。
        if (wired) io.github.hypercar.wired.WiredRootShell.ensureStarted(application)
    }

    val started get() = app != null

    private var channelLocales: LocaleList? = null

    private fun onCreate(app: Application) {
        io.github.hypercar.shizuku.ShizukuTools.init(app)
        updateDeviceLanguage(app)
        io.github.hypercar.iap2.Iap2PowerSource.init(app)
        io.github.hypercar.iap2.Iap2CommunicationsSource.init(app)
        io.github.hypercar.iap2.Iap2DeviceUuid.init(app)
        io.github.hypercar.iap2.WifiIap2Bridge.init(app)
        io.github.hypercar.iap2.Iap2MediaLibrary.init(app)
        SettingsStore.init(app)
        // 兼容已安装的临时排查版：恢复被禁用的组件，将旧停用状态迁移至自动连接开关。
        SettingsStore.migrateLegacyListeningMode(app)
        CarUiSettings.init(app)
        refreshNotificationChannels(app)
        // 会话总管：注入 ACL 唤醒 handler + Rust 回调监听（秒连链路的第一环）
        HyperCarRepo.init(app)
        HyperCarRepo.log("DEVICE-NAME: display=${io.github.hypercar.bluetooth.LocalDeviceName.snapshot()}（会话开始时读取，不修改系统蓝牙名）")
        if (SettingsStore.autoConnect) HyperCarRepo.startAutomaticListening(app)
        io.github.hypercar.carui.MusicNotificationListener.sync(app)
        // 触发 RustCoreBridge 类加载（loadLibrary + nativeInitLogger）。
        // 注意：这里绝不能再 setListener(null)——Repo 刚注册的监听会被清掉。
        RustCoreBridge.nativeIsRunning()
    }


    private fun updateDeviceLanguage(app: Application) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            io.github.hypercar.iap2.Iap2Messages.systemLanguage =
                app.getSystemService(android.app.LocaleManager::class.java).systemLocales[0]
        }
    }

    private fun refreshNotificationChannels(app: Application) {
        val locales = app.resources.configuration.locales
        if (locales == channelLocales) return
        val manager = app.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_LINK, app.getString(R.string.notification_channel_link),
            NotificationManager.IMPORTANCE_LOW).apply {
            description = app.getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
        // A channel outlives the service that created it and remains visible in Android settings.
        manager.getNotificationChannel(YadeaProjectionService.CHANNEL)?.let { existing ->
            existing.name = app.getString(R.string.notification_yadea)
            manager.createNotificationChannel(existing)
        }
        channelLocales = locales
    }

    const val CHANNEL_LINK = "hypercar_link"
}
