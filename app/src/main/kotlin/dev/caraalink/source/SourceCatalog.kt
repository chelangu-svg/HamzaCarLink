package dev.caraalink.source

import android.content.Context
import dev.caraalink.phone.PhoneBrand
import dev.caraalink.settings.AppSettings

/** 来源的注册表。界面只列出这台手机上真正可用的来源。 */
object SourceCatalog {
    class Entry(val id: SourceId, val ready: Boolean, val note: String)

    fun list(context: Context): List<Entry> = buildList {
        val own = PhoneBrand.current().source
        // 这台手机自带的排在最前面。
        for (app in CarLifeApp.entries.sortedByDescending { it.source == own }) {
            val state = CarLifeLauncher.check(context, app)
            // 手机品牌自带的四家，没有也列出来并说明原因，免得以为不支持；其它的没装就不出现。
            if (state == CarLifeLauncher.Availability.MISSING && app.brand == null) continue
            add(Entry(app.source, state == CarLifeLauncher.Availability.READY, state.note(app)))
        }
        val maps = AppSource.installed(context, AppSource.GOOGLE_MAPS)
        val root = AppSettings.rootEnabled(context)
        add(Entry(SourceId.GOOGLE_MAPS, maps && root, when {
            !maps -> "这台手机没有安装谷歌地图"
            !root -> "需要 Root，请到设置 → Root 权限管理里打开"
            else -> "手机上的谷歌地图在车机上独立运行"
        }))
        if (installed(context, ANDROID_AUTO)) {
            add(Entry(SourceId.ANDROID_AUTO, true, "要先在 Android Auto 设置里启动车机服务器，步骤见连接帮助"))
        }
        add(Entry(SourceId.TEST_PATTERN, true, "检查车机连接、画面比例和触控，不依赖任何车联应用"))
    }

    fun create(id: SourceId, host: SourceHost): ProjectionSource = when (id) {
        SourceId.CARWITH, SourceId.OPPO_CAR, SourceId.VIVO_JOVI, SourceId.HONOR_AUTO, SourceId.SAMSUNG_CARLINK, SourceId.BAIDU_CARLIFE ->
            CarLifeSource(host, CarLifeApp.entries.first { it.source == id })
        SourceId.GOOGLE_MAPS -> AppSource(host, AppSource.GOOGLE_MAPS, "谷歌地图")
        SourceId.ANDROID_AUTO -> AndroidAutoSource(host)
        SourceId.TEST_PATTERN -> TestPatternSource(host)
    }

    private fun installed(context: Context, pkg: String) =
        runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess

    private const val ANDROID_AUTO = "com.google.android.projection.gearhead"
}
