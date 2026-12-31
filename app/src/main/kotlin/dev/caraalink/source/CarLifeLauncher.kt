package dev.caraalink.source

import dev.caraalink.ui.afterText
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.app.NotificationCompat
import dev.caraalink.R
import dev.caraalink.connection.AppVisibility
import dev.caraalink.phone.PhoneBrand
import dev.caraalink.root.RootShell
import dev.caraalink.settings.AppSettings

/** 打开车联应用的一条路：指名组件，或者用动作、链接交给指定应用处理。 */
class Route(val activity: String? = null, val action: String? = null, val uri: String? = null, val pkg: String? = null)

/**
 * 能在 127.0.0.1 上提供 CarLife 服务的手机车联应用，入口按顺序尝试，来自 HyperCar（GPL-3.0）。
 *
 * 小米、OPPO 的入口打开后服务自己就起来，说 CarLife 4.1。其它几家要用户在它们的无线 CarLife 页面里
 * 点一下“开始连接”（[guide]），说哪个版本也不确定，由 CarLifeClient 自动识别。
 */
enum class CarLifeApp(val source: SourceId, val label: String, val pkg: String, val routes: List<Route>, val guide: String? = null, val brand: String? = null,
    /** 打开后一直没响应时，让用户检查什么。 */
    val check: String = "请确认它在手机上能正常使用。") {
    XIAOMI(SourceId.CARWITH, "CarWith", "com.miui.carlink", listOf(Route("com.miui.carlink.castfwk.usb.CarlifeAdbActivity")), brand = "小米、红米", check = "请确认 CarWith 已打开，“CarLife 连接”插件已安装并授权。"),
    OPPO(SourceId.OPPO_CAR, "Car+", "com.oplus.ocar", listOf(Route("com.oplus.ocar.CarlifeActivity")), brand = "OPPO、一加、真我", check = "请确认 Car+ 已打开并完成授权。"),
    VIVO(SourceId.VIVO_JOVI, "Jovi InCar", "com.vivo.carlauncher", listOf(
        Route(action = "vivo.carlauncher.intent.action.CARLIFE_WLAN"),
        Route("com.vivo.connectguide.activity.connect.CarLifeWlanConnectActivity", "vivo.carlauncher.intent.action.CARLIFE_WLAN"),
        Route(action = Intent.ACTION_VIEW, uri = JOVI_LINK),
        Route(action = Intent.ACTION_VIEW, uri = JOVI_LINK, pkg = "com.vivo.car.networking"),
        Route(action = "vivo.carlauncher.intent.action.WIRELESS_CONNECT_GUIDE"),
    ), "选择“百度 CarLife+”的无线连接，点“开始连接”，然后停在那一页等画面出来。按钮是灰的就先打开 WLAN。", "vivo、iQOO"),
    HONOR(SourceId.HONOR_AUTO, "荣耀车联", "com.hihonor.auto", listOf(
        Route("com.hihonor.auto.settings.ManagerActivity", "com.hihonor.auto.action.CAR_LIFE_MANAGER_VIEW"),
        Route(action = "com.hihonor.auto.action.CAR_LIFE_MANAGER_VIEW"),
    ), "依次点 连接车辆 → 我的车支持 CarLife → 无线 WLAN 连接 → 开始连接，然后停在那一页等画面出来。", "荣耀"),
    SAMSUNG(SourceId.SAMSUNG_CARLINK, "三星 Carlink", "com.samsung.android.carlink", listOf(
        Route("com.samsung.android.carlink.setting.activity.carlife.CarLifeConnectCarActivity"),
    ), "选择无线 CarLife，点“开始连接”，然后停在那一页等画面出来。"),
    BAIDU(SourceId.BAIDU_CARLIFE, "百度 CarLife+", "com.baidu.carlife", listOf(Route()),
        "选择无线（WLAN）连接并开始连接，然后停在那一页等画面出来。"),
    ;

    /** 要用户在手机上点一下才会启动服务，不能反复把页面弹出来打断他。 */
    val guided get() = guide != null
}

private const val JOVI_LINK = "carlauncher://com.vivo.carlauncher.settings/joviincar?from=8&usejoviincar=true"

object CarLifeLauncher {
    enum class Availability { READY, MISSING, DISABLED, NO_ENTRY;
        fun note(app: CarLifeApp) = when (this) {
            READY -> when {
                app == CarLifeApp.BAIDU -> "实验功能，使用已安装的百度 CarLife+"
                app.guided -> "实验功能，每次需在手机上点“开始连接”"
                else -> "手机自带，连接时手机可正常使用"
            }
            MISSING -> when {
                PhoneBrand.current().source == app.source -> "没有找到 ${app.label}，请先更新或启用"
                app.brand != null -> "仅${app.brand}手机可用"
                else -> "未安装 ${app.label}"
            }
            DISABLED -> "${app.label} 已停用，请在系统设置中启用"
            NO_ENTRY -> "当前版本的 ${app.label} 不支持接入"
        }
    }

    /** 只查安装状态和组件，不去连 7240 端口：试连会占掉一次真实会话。 */
    fun check(context: Context, app: CarLifeApp): Availability {
        val pm = context.packageManager
        val info = runCatching { pm.getApplicationInfo(app.pkg, 0) }.getOrNull() ?: return Availability.MISSING
        if (!info.enabled) return Availability.DISABLED
        // 入口没有导出时，Root 仍然可以启动它。
        val usable = app.routes.any { r ->
            val activity = intent(context, app, r)?.let { target(pm, it) } ?: return@any false
            activity.exported && (activity.permission == null ||
                context.checkSelfPermission(activity.permission) == PackageManager.PERMISSION_GRANTED) || AppSettings.rootEnabled(context)
        }
        return if (usable) Availability.READY else Availability.NO_ENTRY
    }

    /** 真正查一次系统：指名组件的 Intent 用 resolveActivity 问，不存在也会原样返回。 */
    private fun target(pm: PackageManager, i: Intent): ActivityInfo? = runCatching {
        i.component?.let { pm.getActivityInfo(it, 0) } ?: pm.resolveActivity(i, 0)?.activityInfo
    }.getOrNull()

    fun version(context: Context, app: CarLifeApp): String? =
        runCatching { context.packageManager.getPackageInfo(app.pkg, 0).let { "${it.versionName} (${it.longVersionCode})" } }.getOrNull()

    private fun intent(context: Context, app: CarLifeApp, r: Route): Intent? {
        val pkg = r.pkg ?: app.pkg
        val i = if (r.activity == null && r.action == null) context.packageManager.getLaunchIntentForPackage(pkg) ?: return null
        else Intent(r.action).setPackage(pkg).apply {
            r.activity?.let { setClassName(pkg, it) }
            r.uri?.let { data = Uri.parse(it); addCategory(Intent.CATEGORY_BROWSABLE); addCategory(Intent.CATEGORY_DEFAULT) }
        }
        return i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** 这台手机上第一条能解析到界面的入口。 */
    fun intent(context: Context, app: CarLifeApp): Intent? {
        val all = app.routes.mapNotNull { intent(context, app, it) }
        return all.firstOrNull { target(context.packageManager, it) != null } ?: all.firstOrNull()
    }

    /**
     * 启动入口。系统不允许后台应用直接弹界面，所以依次尝试：Root、直接启动（在前台或有悬浮窗权限时）、
     * 通知让用户点一下。可能阻塞，不要在主线程调用。
     */
    fun open(context: Context, app: CarLifeApp, log: (String) -> Unit) {
        val foreground = AppVisibility.inForeground
        if (!foreground && AppSettings.rootEnabled(context)) {
            for (route in app.routes) {
                val i = intent(context, app, route) ?: continue
                val r = RootShell.run("am start -f 0x10000000 " + rootArguments(i))
                log("launch ${app.label} by root: exit=${r.code} ${r.output.take(200)}")
                if (r.ok && !r.output.contains("Error")) return cancelPrompt(context)
            }
        }
        if (foreground || Settings.canDrawOverlays(context)) {
            // HyperOS 可能静默拦截后台弹出，所以在后台时仍然留一条通知兜底。
            if (startFirst(context, app, log) && foreground) return cancelPrompt(context)
        }
        prompt(context, app)
    }

    private fun startFirst(context: Context, app: CarLifeApp, log: (String) -> Unit): Boolean {
        app.routes.forEachIndexed { n, route ->
            val i = intent(context, app, route) ?: return@forEachIndexed
            val r = runCatching { context.startActivity(i) }
            log("launch ${app.label} route ${n + 1}: ${r.exceptionOrNull() ?: "submitted"}")
            if (r.isSuccess) return true
        }
        return false
    }

    /** 参数全部来自上面的常量表和系统返回的组件名，仍统一加引号。 */
    internal fun rootArguments(i: Intent): String = buildList {
        i.action?.let { add("-a"); add(it) }
        i.dataString?.let { add("-d"); add(it) }
        i.categories?.forEach { add("-c"); add(it) }
        val component = i.component
        if (component != null) { add("-n"); add(component.flattenToString()) } else i.`package`?.let { add("-p"); add(it) }
    }.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }

    private fun prompt(context: Context, app: CarLifeApp) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "车联启动提醒", NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(context, 10, intent(context, app) ?: return, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle("打开${app.label.afterText()}")
            .setContentText(if (app.guided) "打开后点“开始连接”" else "车机已连接，点按以继续")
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
