package dev.caraalink.phone

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import dev.caraalink.source.CarLifeApp
import dev.caraalink.source.SourceId

/** 某个系统里“让应用留在后台”的那一项设置：名字、怎么点，以及能直接打开的页面。 */
class BackgroundSetting(val title: String, val path: String, val pages: List<ComponentName> = emptyList())

/**
 * 界面文字按手机品牌说：系统叫什么名字、后台设置在哪里、自带哪个车联应用。
 * 认不出的品牌只说各家安卓都有的设置，不套用别家的叫法。
 */
enum class PhoneBrand(
    private val makers: Set<String>,
    /** 这个品牌的手机自带的车联来源。 */
    val source: SourceId?,
    val background: BackgroundSetting?,
    /** 除了悬浮窗，还要单独允许“后台弹出界面”的系统，写明在哪里。 */
    val popupPath: String? = null,
) {
    XIAOMI(setOf("xiaomi", "redmi", "poco"), SourceId.CARWITH,
        BackgroundSetting("自启动", "在列表里打开 HamzaCarLink", listOf(
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))),
        "应用信息 → 权限管理 → 其他权限"),
    OPPO(setOf("oppo", "oneplus", "realme"), SourceId.OPPO_CAR,
        BackgroundSetting("自启动", "应用详情 → 耗电管理，允许自启动和完全后台行为", listOf(
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")))),
    VIVO(setOf("vivo", "iqoo"), SourceId.VIVO_JOVI,
        BackgroundSetting("自启动", "应用详情 → 权限，允许自启动；再到系统设置 → 电池里允许后台高耗电"),
        "应用详情 → 权限 → 单项权限设置"),
    HONOR(setOf("honor", "hihonor"), SourceId.HONOR_AUTO,
        BackgroundSetting("应用启动管理", "系统设置 → 应用 → 应用启动管理，把 HamzaCarLink 改成手动管理并全部允许")),
    HUAWEI(setOf("huawei"), null,
        BackgroundSetting("应用启动管理", "系统设置 → 应用 → 应用启动管理，把 HamzaCarLink 改成手动管理并全部允许", listOf(
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")))),
    SAMSUNG(setOf("samsung"), SourceId.SAMSUNG_CARLINK,
        BackgroundSetting("后台使用限制", "系统设置 → 电池 → 后台使用限制，把 HamzaCarLink 加入从不休眠的应用")),
    OTHER(emptySet(), null, null),
    ;

    /** 系统名称。 */
    fun systemName(maker: String = Build.MANUFACTURER, brand: String = Build.BRAND): String = when (this) {
        XIAOMI -> if (property("ro.mi.os.version.name").isNotBlank()) "HyperOS" else "MIUI"
        OPPO -> if (brand.equals("realme", true) || maker.equals("realme", true)) "realme UI" else "ColorOS"
        VIVO -> "OriginOS"
        HONOR -> "MagicOS"
        HUAWEI -> "鸿蒙系统"
        SAMSUNG -> "One UI"
        OTHER -> "手机系统"
    }

    companion object {
        fun of(maker: String, brand: String): PhoneBrand =
            entries.firstOrNull { brand.lowercase() in it.makers } ?: entries.firstOrNull { maker.lowercase() in it.makers } ?: OTHER

        fun current(): PhoneBrand = of(Build.MANUFACTURER, Build.BRAND)

        /** 没选过来源时用手机自带的那个；这台手机没有自带车联的，先用测试画面，它总是可用。 */
        fun defaultSource(context: Context, phone: PhoneBrand = current()): SourceId =
            phone.source?.takeIf { s -> phone != SAMSUNG || CarLifeApp.entries.any { it.source == s && installed(context, it.pkg) } } ?: SourceId.TEST_PATTERN

        private fun installed(context: Context, pkg: String) = runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess

        @SuppressLint("PrivateApi")
        private fun property(key: String): String = runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, key) as String
        }.getOrDefault("")
    }
}

/** 这台手机上真能打开的那一页；没有就返回 null，改为打开应用详情。 */
fun BackgroundSetting.page(context: Context): Intent? = pages.firstOrNull {
    runCatching { context.packageManager.getActivityInfo(it, 0) }.getOrNull()?.let { a -> a.exported && a.permission == null } == true
}?.let { Intent().setComponent(it) }
