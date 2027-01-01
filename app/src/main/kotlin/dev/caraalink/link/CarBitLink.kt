package dev.caraalink.link

/** 车机要的画面。编码尺寸会按协议取整，可能比车机屏幕小几个像素。 */
data class CaptureConfig(val width: Int, val height: Int, val encodeWidth: Int, val encodeHeight: Int, val wantFps: Int, val bitRate: Int)

/** Rust 按名字和参数调用这些方法，都在 Rust 的线程上，改名时两边要一起改。 */
interface CarCallbacks {
    fun log(line: String)
    /** 车机的介绍，JSON 文本。 */
    fun clientInfo(json: String)
    /** 车机的蓝牙，JSON 文本；车机请手机连过去。 */
    fun carBluetooth(json: String)
    /** 车机的查询（定位、网络）；返回 null 表示只回空的确认。 */
    fun answer(command: Int): ByteArray?
    /** 无线连接到达的本机地址是否属于车机的 Wi-Fi 直连。 */
    fun allowed(local: String): Boolean
    fun configure(width: Int, height: Int, encodeWidth: Int, encodeHeight: Int, fps: Int, bitRate: Int)
    /** 车机要开始收画面，或者要一个关键帧；编码器还没准备好时返回 false。 */
    fun startVideo(): Boolean
    /** 画面静止太久，重画一次让编码器出一帧。 */
    fun redraw()
    fun streaming()
    /** 动作、下标，之后每个触点三个数：编号、x、y（画面坐标）。 */
    fun touch(event: FloatArray)
    fun key(key: Int)
    fun closed(reason: String)
}

/** 手机的情况，协议里要报告给车机。 */
class CarPhone(val brand: String, val manufacturer: String, val model: String, val sdk: Int, val short: Int, val long: Int)

class LinkStats(v: LongArray) { val requests = v[0]; val sent = v[1]; val encoded = v[2]; val queued = v[3]; val dropped = v[4] }

/** 与车机的 CarBitLink 或 QDLink 连接。协议、线程和收发都在 Rust 里，这里只转交。[release] 之后的调用都不起作用。 */
class CarBitLink private constructor(private val id: Long) {
    fun stop(reason: String) = CarBitLinkNative.stop(id, reason)
    fun release() = CarBitLinkNative.release(id)

    fun config(data: ByteArray) { CarBitLinkNative.video(id, data, 2) }
    /** 返回 false 表示车机在等新的关键帧，这一帧没有发送。 */
    fun frame(data: ByteArray, key: Boolean) = CarBitLinkNative.video(id, data, if (key) 1 else 0)
    /** 编码器重建。[pull] 表示车机一帧一帧来取，否则由我们推。 */
    fun reset(pull: Boolean) = CarBitLinkNative.reset(id, if (pull) 0 else 1)
    /** 换了码流，车机必须从关键帧重新开始。 */
    fun restartFromKey() = CarBitLinkNative.reset(id, 2)
    /** 同时更新是否记详细日志。 */
    fun stats(verbose: Boolean) = LinkStats(CarBitLinkNative.stats(id, verbose))

    companion object {
        const val QD_MANUFACTURER = "Neusoft"
        private const val CARBIT = 0
        private const val QD = 1
        private const val WIRELESS = 2

        /** [fd] 是 USB 配件，交出后由 Rust 关闭。 */
        fun usb(events: CarCallbacks, fd: Int, qd: Boolean, phone: CarPhone, multiTouch: Boolean, calibration: TouchCalibration, verbose: Boolean) =
            open(events, if (qd) QD else CARBIT, fd, phone, multiTouch, calibration, verbose)
        fun wireless(events: CarCallbacks, phone: CarPhone, multiTouch: Boolean, calibration: TouchCalibration, verbose: Boolean) =
            open(events, WIRELESS, -1, phone, multiTouch, calibration, verbose)

        private fun open(events: CarCallbacks, cable: Int, fd: Int, p: CarPhone, multiTouch: Boolean, c: TouchCalibration, verbose: Boolean) =
            CarBitLink(CarBitLinkNative.open(events, cable, fd, arrayOf(p.brand, p.manufacturer, p.model),
                intArrayOf(p.sdk, p.short, p.long, if (multiTouch) 1 else 0, if (verbose) 1 else 0), floatArrayOf(c.scaleX, c.offsetX, c.scaleY, c.offsetY)))

        /** 车机到现在打开过多少条无线连接。 */
        val accepted get() = CarBitLinkNative.accepted()
        val listening get() = CarBitLinkNative.listening()
        /** 请车机连回来，阻塞；车机答应了返回真。 */
        fun hello(host: String, local: String?, packageName: String) = CarBitLinkNative.hello(host, local, packageName)

        /** 车机只会从 Wi-Fi 直连过来，手机其他网络上的一律拒绝。 */
        internal fun acceptsInterface(name: String?): Boolean = name?.startsWith("p2p") == true
    }
}

internal object CarBitLinkNative {
    init { System.loadLibrary("hamza_core") }

    @JvmStatic external fun open(events: CarCallbacks, cable: Int, fd: Int, texts: Array<String>, numbers: IntArray, calibration: FloatArray): Long
    @JvmStatic external fun stop(id: Long, reason: String)
    @JvmStatic external fun release(id: Long)
    @JvmStatic external fun video(id: Long, data: ByteArray, kind: Int): Boolean
    @JvmStatic external fun reset(id: Long, mode: Int)
    @JvmStatic external fun stats(id: Long, verbose: Boolean): LongArray
    @JvmStatic external fun listening(): Boolean
    @JvmStatic external fun accepted(): Int
    @JvmStatic external fun hello(host: String, local: String?, packageName: String): Boolean
}
