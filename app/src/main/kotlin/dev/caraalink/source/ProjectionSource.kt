package dev.caraalink.source

import android.content.Context
import android.view.View
import dev.caraalink.carlife.AudioEvent
import dev.caraalink.video.CarStatus
import dev.caraalink.video.VideoLayer

/** 画面来源。新增一种来源：在这里加一项，在 [SourceCatalog] 里注册可用性和构造方法即可。 */
/** [short] 是首页上用的短名字，选择菜单里用完整的 [title]。 */
enum class SourceId(val key: String, val title: String, val short: String = title) {
    CARWITH("carwith", "小米 CarWith", "小米"),
    OPPO_CAR("oppo_car", "OPPO Car+", "OPPO"),
    VIVO_JOVI("vivo_jovi", "vivo Jovi InCar", "vivo"),
    HONOR_AUTO("honor_auto", "荣耀车联", "荣耀"),
    SAMSUNG_CARLINK("samsung_carlink", "三星 Carlink", "三星"),
    BAIDU_CARLIFE("baidu_carlife", "百度 CarLife+", "百度"),
    GOOGLE_MAPS("google_maps", "谷歌地图"),
    ANDROID_AUTO("android_auto", "Android Auto", "Auto"),
    TEST_PATTERN("test_pattern", "测试画面"),
    ;

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: CARWITH
    }
}

/** 输出端给来源的画布：车机协商出来的编码尺寸和帧率。 */
data class SourceCanvas(val width: Int, val height: Int, val fps: Int)

enum class CarKey { HOME, BACK }

/**
 * 来源只通过这个接口和输出端打交道，不知道对面是 CarBitLink 车机还是手机上的预览窗口。
 * 所有方法都可以在任意线程调用。
 */
interface SourceHost {
    val context: Context
    val canvas: SourceCanvas
    val released: Boolean
    /** 当前显示的是来源画面（而不是状态页）。 */
    val showingContent: Boolean

    fun log(message: String)
    fun showStatus(status: CarStatus)
    fun showVideo(layer: VideoLayer)
    fun showView(create: (Context) -> View)

    /** 来源自带 H.264 时尝试原样转发，返回 false 表示输出端不接受，来源应改走解码显示。 */
    fun offerEncoded(data: ByteArray, isKey: Boolean, width: Int, height: Int): Boolean = false

    /** 输出端能自己播放来源的声音时返回 true，否则由手机播放。 */
    fun offerAudio(event: AudioEvent): Boolean = false

    /** 显示在手机首页上的一行来源状态。 */
    fun reportSource(text: String)
}

/** 一种车联画面来源，生命周期从 [start] 到 [stop]，只用一次。 */
interface ProjectionSource {
    /** 画布已就绪，可以开始出画面。 */
    fun start()

    /** [handover] 为 true 表示输出连接只是在重建，马上会有新的会话接手。 */
    fun stop(handover: Boolean)

    /** 车机中途改了分辨率。 */
    fun onCanvasChanged() {}

    fun onKey(key: CarKey): Boolean = false

    /** 直通模式下输出端需要新的关键帧。 */
    fun requestKeyFrame() {}
}
