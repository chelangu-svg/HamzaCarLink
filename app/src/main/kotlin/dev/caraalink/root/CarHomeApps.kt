package dev.caraalink.root

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import java.io.File
import java.util.Locale

/** 应用在 CarWith 里的类型。CarWith 只让视频类在停车时使用。 */
enum class CarAppType(val label: String, val note: String? = null) {
    MAP("地图"), MUSIC("音乐"), VIDEO("视频", "仅停车时可用"), OTHER("其他");

    val key get() = name.lowercase(Locale.ROOT)

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: OTHER

        /** 声明自己是视频或游戏的应用，不能改成行车时也能用的类型。 */
        fun parkedOnly(category: Int) = category == ApplicationInfo.CATEGORY_VIDEO || category == ApplicationInfo.CATEGORY_GAME

        /** 按应用自己的声明判断，判断不了就是“其他”。 */
        fun guess(pm: PackageManager, app: CarHomeApps.App): CarAppType = when {
            parkedOnly(app.category) -> VIDEO
            app.category == ApplicationInfo.CATEGORY_MAPS -> MAP
            app.category == ApplicationInfo.CATEGORY_AUDIO -> MUSIC
            pm.queryIntentActivities(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0")).setPackage(app.pkg), 0).isNotEmpty() -> MAP
            pm.queryIntentServices(Intent("android.media.browse.MediaBrowserService").setPackage(app.pkg), 0).isNotEmpty() -> MUSIC
            else -> OTHER
        }
    }
}

/**
 * 用 Root 把应用加进 CarWith 自己的名单，实际工作由 assets 里的脚本完成。
 * HamzaCarApp 用的是同一个脚本和同一个目录，所以每次都向脚本查实际名单，这里不另存一份。
 * 都会等 su 执行完，不要在主线程调用。
 */
object CarHomeApps {
    class App(val pkg: String, val label: String, val category: Int)

    /**
     * [apps] 是已加入的应用，[gone] 是其中已经卸载的。[cached] 为 false 时 CarWith 还没下载过名单；
     * [active] 为 false 时 CarWith 用的是原来的名单。
     */
    class Status(val apps: Map<String, CarAppType>, val gone: Set<String>, val cached: Boolean, val active: Boolean)

    class Failure(reason: String) : Exception(reason)

    private const val SCRIPT = "carwith-root.sh"
    private val PACKAGE = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")

    /** 测试时换成不需要 Root 的执行方式。 */
    internal var run: (String) -> RootShell.Result = { RootShell.run(it, 120) }

    fun installed(c: Context): List<App> {
        val pm = c.packageManager
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.applicationInfo }.distinctBy { it.packageName }
            .filter { it.packageName != c.packageName && it.packageName != "com.miui.carlink" && PACKAGE.matches(it.packageName) }
            .map { App(it.packageName, it.loadLabel(pm).toString(), it.category) }
    }

    fun status(c: Context): Result<Status> = script(c, "status").map { said ->
        val apps = said.substringAfter("已加入的应用：", "").lines().map { it.trim().split(' ') }
            .filter { PACKAGE.matches(it[0]) }.associate { it[0] to CarAppType.of(it.getOrNull(1)) }
        val known = installed(c).map { it.pkg }.toSet()
        // 没有桌面图标的应用对我们不可见，所以让 su 去问。
        val gone = apps.keys.filter { it !in known && !run("pm path $it").ok }.toSet()
        Status(apps, gone, "名单缓存：有" in said, "名单：已修改" in said)
    }

    /** 名单里只留 [apps]，空的就全部还原。[before] 是打开页面时读到的，已经变了就不覆盖。成功时返回需要告诉用户的话。 */
    fun save(c: Context, before: Map<String, CarAppType>, apps: Map<String, CarAppType>): Result<String> {
        val now = status(c).getOrElse { return Result.failure(it) }
        if (now.apps != before) return Result.failure(Failure("名单已被其他应用修改，请返回后重新打开此页"))
        return script(c, if (apps.isEmpty()) "off" else "set " + apps.entries.joinToString(" ") { "${it.key}=${it.value.key}" }).map { said ->
            said.lines().filter { it.endsWith("，跳过") || it.startsWith("注意：") }.joinToString("\n")
        }
    }

    /** 车机屏幕和画面的尺寸，用来排查应用没有铺满。 */
    fun diag(c: Context): Result<String> = script(c, "status").mapCatching { it + "\n" + script(c, "diag").getOrThrow() }

    @Synchronized
    private fun script(c: Context, args: String): Result<String> {
        val file = File(c.filesDir, SCRIPT)
        runCatching { c.assets.open(SCRIPT).use { i -> file.outputStream().use { i.copyTo(it) } } }
            .onFailure { return Result.failure(Failure("无法写入脚本：${it.message}")) }
        val r = run("sh '${file.path}' $args")
        return when {
            r.ok -> Result.success(r.output)
            "失败：" in r.output -> Result.failure(Failure(r.output.substringAfterLast("失败：")))
            else -> Result.failure(Failure("未获得 Root 授权，请在 Root 管理器中允许 HamzaCarLink" + if (r.output.isBlank()) "" else "\n\n${r.output}"))
        }
    }
}
