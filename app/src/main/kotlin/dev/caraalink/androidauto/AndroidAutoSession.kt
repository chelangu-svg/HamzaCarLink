package dev.caraalink.androidauto

import android.content.Context
import android.hardware.usb.UsbAccessory
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import dev.caraalink.carlife.AudioEvent
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.diagnostics.PerfStats
import dev.caraalink.link.OutputSession
import dev.caraalink.link.PointerEvent
import dev.caraalink.link.PointerPos
import dev.caraalink.settings.AppSettings
import dev.caraalink.settings.AppSettings.AudioOutput
import dev.caraalink.source.CarKey
import dev.caraalink.source.ProjectionSource
import dev.caraalink.source.SourceCanvas
import dev.caraalink.source.SourceCatalog
import dev.caraalink.source.SourceHost
import dev.caraalink.source.SourceId
import dev.caraalink.usb.UsbAccessoryConnection
import dev.caraalink.video.CarDisplay
import dev.caraalink.video.CarStatus
import dev.caraalink.video.CarVideoEncoder
import dev.caraalink.video.VideoLayer

/**
 * 输出到支持 Android Auto 的车机（有线）：手机扮演 Android Auto，画面仍由 [ProjectionSource] 提供。
 * 协议在 rust/src/aap 里（改写自 AARE），这里负责编码、显示和 TLS。
 */
class AndroidAutoSession(
    override val context: Context,
    /** 打开 USB 配件并交出描述符；打不开时返回 null。 */
    private val openFd: () -> Int?,
    private val sourceId: SourceId,
    private val identity: () -> PhoneIdentity = { PhoneCertificate.load(context) },
    private val onEnded: (String) -> Unit,
) : OutputSession, SourceHost, AaCallbacks {
    private val logger = DiagnosticLogger(context, "android-auto")
    private val main = Handler(Looper.getMainLooper())
    private val display = CarDisplay(context)
    private val manager = context.getSystemService(AudioManager::class.java)
    private val route = AppSettings.audioOutput(context)
    private val tls by lazy { SystemTls(identity()) }
    @Volatile private var link: AaLink? = null
    /** 正在编码的整帧尺寸和其中的可见区域。 */
    private var screen: List<Int>? = null
    @Volatile private var encoder: CarVideoEncoder? = null
    private var source: ProjectionSource? = null

    @Volatile override var released = false
        private set
    @Volatile override var canvas = SourceCanvas(1280, 720, 30)
        private set
    override val showingContent get() = display.showingContent

    override fun start(): Boolean {
        val fd = openFd() ?: return false
        logger.log("open android auto, source=${sourceId.key}, certificate=${if (PhoneCertificate.isImported(context)) "imported" else "self-signed"}")
        ConnectionStateHolder.update {
            it.copy(phase = ConnectionPhase.ATTACHED, accessoryManufacturer = "Android", accessoryModel = "Android Auto", lastError = null)
        }
        val id = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
        begin(fd, "hamzacarlink-$id".hashCode().toString())
        return true
    }

    /** 车机会从自己的线程回来，拿着锁直到 [link] 可用，免得刚连上就结束时漏掉清理。 */
    @Synchronized
    private fun begin(fd: Int, instance: String) {
        link = AaLink(this, fd, Build.MODEL ?: "Android", instance, AppSettings.frameRateOverride(context) ?: 30, AppSettings.touchCalibration(context))
    }

    override fun stop() { link?.stop() ?: release() }

    @Synchronized
    private fun release() {
        if (released) return
        released = true
        link?.release()
        main.post {
            source?.stop(false)
            source = null
            encoder?.release()
            encoder = null
        }
        display.release()
        ConnectionStateHolder.update { it.copy(sourceStatus = null, videoSize = null) }
    }

    // --- AaCallbacks ---

    override fun tls(step: Int, data: ByteArray): ByteArray? =
        runCatching { tls.step(step, data) }.onFailure { logger.log("tls: $it") }.getOrNull()

    override fun car(name: String) = ConnectionStateHolder.update { it.copy(carName = name) }

    override fun closed(reason: String, during: String, failed: Boolean, refused: Boolean, report: String) {
        logger.log("closed during $during: $reason | $report")
        release()
        if (refused || failed) {
            val shown = if (refused) CERTIFICATE_REFUSED else explain(reason)
            ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.ERROR, lastError = shown) }
        }
        // 证书被拒绝时重试没有意义；其它异常交给服务按断线处理。
        onEnded(if (failed && !refused) "read failed: $reason" else reason)
    }

    // --- 画面 ---

    override fun startVideo(width: Int, height: Int, left: Int, top: Int, visibleWidth: Int, visibleHeight: Int, fps: Int) {
        main.post { start(listOf(width, height, left, top, visibleWidth, visibleHeight, fps)) }
    }

    override fun focus(projected: Boolean) {
        logger.log("video focus ${if (projected) "projected" else "native"}")
        ConnectionStateHolder.update { it.copy(phase = if (projected) ConnectionPhase.STREAMING else ConnectionPhase.ATTACHED) }
        if (projected) refresh()
    }

    override fun keyFrame() = refresh()

    private fun refresh() { encoder?.requestKeyFrame(); display.redraw() }

    private fun start(s: List<Int>) {
        if (released) return
        if (encoder != null && screen == s) return refresh()
        val (width, height, left, top, visibleWidth) = s
        val (visibleHeight, fps) = s.takeLast(2)
        encoder?.release()
        encoder = null
        val rate = AppSettings.bitrateOverrideKbps(context)?.times(1000) ?: if (width * height > 1280 * 720) 8_000_000 else 5_000_000
        val enc = CarVideoEncoder(width, height, fps, rate, ::onEncoded, logger::log, AppSettings.hardwareEncoder(context))
        try {
            enc.start()
        } catch (e: Exception) {
            logger.log("encoder start failed: $e")
            enc.release()
            reportSource("视频编码器启动失败，请导出日志")
            return
        }
        screen = s
        encoder = enc
        canvas = SourceCanvas(visibleWidth, visibleHeight, fps)
        display.setInsets(left, top, width - left - visibleWidth, height - top - visibleHeight)
        display.attach(enc.inputSurface, width, height)
        ConnectionStateHolder.update { it.copy(videoSize = visibleWidth to visibleHeight) }
        val current = source
        if (current == null) source = SourceCatalog.create(sourceId, this).also { it.start() } else current.onCanvasChanged()
    }

    private fun onEncoded(data: ByteArray, isConfig: Boolean, isKey: Boolean) {
        val l = link ?: return
        if (isConfig) return l.config(data)
        PerfStats.recordMirrorFrame(data.size)
        l.frame(data, isKey)
    }

    // --- 触摸和按键 ---

    override fun touch(event: FloatArray) {
        display.touch(PointerEvent(event[0].toInt(), event[1].toInt(), (2 until event.size step 3).map { PointerPos(event[it].toInt(), event[it + 1], event[it + 2]) }))
    }

    override fun key(code: Int) {
        val key = when (code) {
            KeyEvent.KEYCODE_HOME -> CarKey.HOME
            KeyEvent.KEYCODE_BACK -> CarKey.BACK
            else -> null
        }
        logger.log("car key $code handled=${key != null && source?.onKey(key) == true}")
    }

    // --- 声音 ---

    override fun offerAudio(event: AudioEvent): Boolean {
        if (route == AudioOutput.NATIVE_ONLY) return true
        val (l, lane) = (link ?: return false) to event.lane.ordinal
        return when (event) {
            is AudioEvent.Init -> l.audio(lane, 0, event.rate, event.channels)
            is AudioEvent.Data -> l.audio(lane, 1, pcm = event.pcm)
            is AudioEvent.Stop -> l.audio(lane, 2)
            is AudioEvent.Pause -> l.audio(lane, 3)
            is AudioEvent.Resume -> l.audio(lane, 4)
        }
    }

    /** 通话时不出声；自动模式下，音乐应用已经经蓝牙直接放到车上时不再重复送一遍。 */
    override fun muted(music: Boolean): Boolean = manager.mode != AudioManager.MODE_NORMAL ||
        music && route == AudioOutput.AUTO && manager.activePlaybackConfigurations.any {
            it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA && it.audioDeviceInfo?.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }

    // --- SourceHost ---

    override fun log(message: String) = logger.log(message)
    override fun showStatus(status: CarStatus) { if (!released) display.showStatus(status) }
    override fun showVideo(layer: VideoLayer) { if (!released) display.showVideo(layer) }
    override fun showView(create: (Context) -> View) { if (!released) display.showView(create) }
    override fun reportSource(text: String) { if (!released) ConnectionStateHolder.update { it.copy(sourceStatus = text) } }

    companion object {
        const val CERTIFICATE_REFUSED = "车机不接受手机的 Android Auto 证书。多数原厂车机只认谷歌的证书；如果你有证书，可以在 设置 → Android Auto 证书 里导入。"

        /** 协议层的英文原因换成用户能照着做的话；原文在日志里。 */
        internal fun explain(reason: String) = when {
            "no version request" in reason || "no service discovery" in reason -> "车机没有回应。请拔下数据线，等几秒再插上"
            "silent" in reason -> "车机停止了回应。请重新插拔数据线"
            "read failed" in reason || "write failed" in reason -> "和车机的 USB 连接断了"
            else -> "连接意外结束，请重新插拔数据线"
        }

        private val MODELS = setOf("Android Auto", "Android Open Automotive Protocol")

        /** 只看型号：不同车机的厂商名不一样。 */
        fun matches(accessory: UsbAccessory) = accessory.model in MODELS

        fun usb(context: Context, accessory: UsbAccessory): () -> Int? = {
            UsbAccessoryConnection.open(context, accessory)?.detachFd()
        }
    }
}
