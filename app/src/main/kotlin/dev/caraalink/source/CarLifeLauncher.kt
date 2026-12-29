package dev.caraalink.source

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import dev.caraalink.R
import dev.caraalink.connection.AppVisibility
import dev.caraalink.root.RootShell
import dev.caraalink.settings.AppSettings

/**
 * 手机厂商自带的车联应用。两家的入口都会在 127.0.0.1 上启动同一套 CarLife 4.1 服务。
 * 入口组件名来自 HyperCar（GPL-3.0），小米这一条另由 CarMode 3.0 安装包中的同名字符串印证。
 */
enum class CarLifeApp(val source: SourceId, val label: String, val pkg: String, val entry: String) {
    XIAOMI(SourceId.CARWITH, "CarWith", "com.miui.carlink", "com.miui.carlink.castfwk.usb.CarlifeAdbActivity"),
    OPPO(SourceId.OPPO_CAR, "Car+", "com.oplus.ocar", "com.oplus.ocar.CarlifeActivity"),
}

object CarLifeLauncher {
    enum class Availability { READY, MISSING, DISABLED, NO_ENTRY;
        fun note(app: CarLifeApp) = when (this) {
            READY -> "使用手机自带的 ${app.label}，手机可独立使用"
            MISSING -> "这台手机没有安装 ${app.label}"
            DISABLED -> "${app.label} 已被停用，请在系统设置里启用"
            NO_ENTRY -> "当前 ${app.label} 版本没有可用的本机接入口"
        }
    }

    /** 只查安装状态和组件，不去连 7240 端口：试连会占掉一次真实会话。 */
    fun check(context: Context, app: CarLifeApp): Availability {
        val pm = context.packageManager
        val info = runCatching { pm.getApplicationInfo(app.pkg, 0) }.getOrNull() ?: return Availability.MISSING
        if (!info.enabled) return Availability.DISABLED
        val activity = runCatching { pm.getActivityInfo(ComponentName(app.pkg, app.entry), 0) }.getOrNull()
        val allowed = activity != null && activity.exported && (activity.permission == null ||
            context.checkSelfPermission(activity.permission) == PackageManager.PERMISSION_GRANTED)
        // 入口没有导出时，Root 仍然可以启动它。
        return if (allowed || activity != null && AppSettings.rootEnabled(context)) Availability.READY else Availability.NO_ENTRY
    }

    fun version(context: Context, app: CarLifeApp): String? =
        runCatching { context.packageManager.getPackageInfo(app.pkg, 0).let { "${it.versionName} (${it.longVersionCode})" } }.getOrNull()

    fun intent(app: CarLifeApp): Intent =
        Intent().setClassName(app.pkg, app.entry).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /**
     * 启动入口。系统不允许后台应用直接弹界面，所以依次尝试：Root、直接启动（在前台或有悬浮窗权限时）、
     * 通知让用户点一下。可能阻塞，不要在主线程调用。
     */
    fun open(context: Context, app: CarLifeApp, log: (String) -> Unit) {
        val foreground = AppVisibility.inForeground
        if (!foreground && AppSettings.rootEnabled(context)) {
            val r = RootShell.run("am start -n ${app.pkg}/${app.entry} -f 0x10000000")
            log("launch ${app.label} by root: exit=${r.code} ${r.output.take(200)}")
            if (r.ok && !r.output.contains("Error")) return cancelPrompt(context)
        }
        if (foreground || Settings.canDrawOverlays(context)) {
            val r = runCatching { context.startActivity(intent(app)) }
            log("launch ${app.label}: foreground=$foreground ${r.exceptionOrNull() ?: "submitted"}")
            // HyperOS 可能静默拦截后台弹出，所以在后台时仍然留一条通知兜底。
            if (r.isSuccess && foreground) return cancelPrompt(context)
        }
        prompt(context, app)
    }

    private fun prompt(context: Context, app: CarLifeApp) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "车联启动提醒", NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(context, 10, intent(app), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle("点按启动 ${app.label}")
            .setContentText("车机已连接，等待手机车联启动")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(NOTIFICATION, n) }
    }

    fun cancelPrompt(context: Context) = context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)

    private const val CHANNEL = "carlife_launch"
    private const val NOTIFICATION = 20
}
