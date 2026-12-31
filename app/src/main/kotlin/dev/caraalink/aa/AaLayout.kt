package dev.caraalink.aa

import android.content.Context
import dev.caraalink.link.CarScreenInfo
import dev.caraalink.settings.AppSettings

/** 向手机上的 Android Auto 要多大的画面。怎么选在 Rust 里（receiver/layout.rs），这里只收集条件。 */
class AaLayout private constructor(v: IntArray) {
    val width = v[0]
    val height = v[1]
    val fps = v[2]
    val density = v[3]
    /** Android Auto 自己留出的边，画面正好是车机的形状。 */
    val marginWidth = v[4]
    val marginHeight = v[5]

    companion object {
        fun of(context: Context) = AaLayout(ReceiverNative.layout(wish(context)))

        /** 自定义宽高、方向、车机宽高、是否用 720p、帧率、密度（0 自动）、是否按车机留边、音乐是否留在手机上。 */
        internal fun wish(c: Context): IntArray {
            val custom = if (AppSettings.resolutionMode(c) == AppSettings.ResolutionMode.CUSTOM) AppSettings.customResolution(c) else null
            // 铺满模式要从完整的画面里裁，再留边就裁了两次。
            val crop = AppSettings.aaAutoCrop(c) && AppSettings.aaFillMode(c) == AppSettings.AaFillMode.FIT
            return intArrayOf(
                custom?.first ?: 0, custom?.second ?: 0,
                when (AppSettings.carOrientation(c)) {
                    AppSettings.CarOrientation.AUTO -> 0
                    AppSettings.CarOrientation.LANDSCAPE -> 1
                    AppSettings.CarOrientation.PORTRAIT -> 2
                },
                CarScreenInfo.width, CarScreenInfo.height,
                if (AppSettings.videoDownscale720p(c)) 1 else 0,
                AppSettings.frameRate(c),
                if (AppSettings.videoDpiAuto(c)) 0 else AppSettings.manualVideoDpi(c),
                if (crop) 1 else 0,
                if (AppSettings.aaAudioRoute(c) == AppSettings.AaAudioRoute.PHONE_DIRECT) 1 else 0,
            )
        }
    }
}
