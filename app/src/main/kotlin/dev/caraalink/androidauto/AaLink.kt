package dev.caraalink.androidauto

import dev.caraalink.link.TouchCalibration

/** Rust 按名字和参数调用这些方法，都在 Rust 的线程上，改名时两边要一起改。 */
interface AaCallbacks {
    fun log(line: String)
    /** TLS 的一步，见 [SystemTls.step]；失败时返回 null。 */
    fun tls(step: Int, data: ByteArray): ByteArray?
    fun car(name: String)
    /** 编码的整帧尺寸，以及其中车机实际显示的区域。 */
    fun startVideo(width: Int, height: Int, left: Int, top: Int, visibleWidth: Int, visibleHeight: Int, fps: Int)
    fun focus(projected: Boolean)
    fun keyFrame()
    /** 动作、下标，之后每个触点三个数：编号、x、y（整帧里的坐标）。 */
    fun touch(event: FloatArray)
    fun key(code: Int)
    /** 现在是否不该出声。 */
    fun muted(music: Boolean): Boolean
    /** [failed]：不是双方约好的结束；[refused]：车机不接受手机的证书。 */
    fun closed(reason: String, during: String, failed: Boolean, refused: Boolean, report: String)
}

/** 与车机的 Android Auto 连接。协议、线程和收发都在 Rust 里，这里只转交。[release] 之后的调用都不起作用。 */
class AaLink(events: AaCallbacks, fd: Int, model: String, instance: String, fps: Int, c: TouchCalibration, stallMs: Int = 2_000) {
    private val id = AaNative.open(events, fd, arrayOf(model, instance), fps, stallMs, floatArrayOf(c.scaleX, c.offsetX, c.scaleY, c.offsetY))

    fun stop() = AaNative.stop(id)
    fun release() = AaNative.release(id)
    fun config(data: ByteArray) = AaNative.video(id, data, 2)
    fun frame(data: ByteArray, key: Boolean) = AaNative.video(id, data, if (key) 1 else 0)
    /** 返回 false 表示车机没有合适的声音通道。 */
    fun audio(lane: Int, kind: Int, rate: Int = 0, channels: Int = 0, pcm: ByteArray = EMPTY) = AaNative.audio(id, lane, kind, rate, channels, pcm)

    private companion object { val EMPTY = ByteArray(0) }
}

internal object AaNative {
    init { System.loadLibrary("hamza_core") }

    @JvmStatic external fun open(events: AaCallbacks, fd: Int, texts: Array<String>, fps: Int, stallMs: Int, calibration: FloatArray): Long
    @JvmStatic external fun stop(id: Long)
    @JvmStatic external fun release(id: Long)
    @JvmStatic external fun video(id: Long, data: ByteArray, kind: Int)
    @JvmStatic external fun audio(id: Long, lane: Int, kind: Int, rate: Int, channels: Int, pcm: ByteArray): Boolean
    /** 只在本机测试用的调试库里有：连上本机的模拟车机，返回描述符。 */
    @JvmStatic external fun dial(port: Int): Int
}
