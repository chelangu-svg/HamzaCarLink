package dev.caraalink.androidauto

import aap_protobuf.service.control.message.ServiceDiscoveryResponseOuterClass.ServiceDiscoveryResponse
import aap_protobuf.service.inputsource.message.InputReportOuterClass.InputReport
import aap_protobuf.service.inputsource.message.PointerActionOuterClass.PointerAction
import aap_protobuf.service.media.sink.message.AudioStreamTypeOuterClass.AudioStreamType
import aap_protobuf.service.media.sink.message.VideoConfigurationOuterClass.VideoConfiguration
import aap_protobuf.service.sensorsource.message.SensorBatchOuterClass.SensorBatch
import android.content.Context
import android.hardware.usb.UsbAccessory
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
import net.prototux.aare.aap.AapLog
import net.prototux.aare.aap.AapSession
import net.prototux.aare.aap.PhoneDescription
import net.prototux.aare.aap.PhoneIdentity
import net.prototux.aare.aap.ServiceChannel
import net.prototux.aare.aap.SessionOptions
import net.prototux.aare.aap.Transport
import net.prototux.aare.aap.channels.AudioChannel
import net.prototux.aare.aap.channels.InputChannel
import net.prototux.aare.aap.channels.SensorChannel
import net.prototux.aare.aap.channels.VideoChannel
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * 输出到支持 Android Auto 的车机（有线）：手机扮演 Android Auto，画面仍由 [ProjectionSource] 提供。
 * 协议由 :aap 模块（AARE）实现，这里负责编码、显示、触摸和声音。
 */
class AndroidAutoSession(
    override val context: Context,
    private val openTransport: () -> Transport?,
    private val sourceId: SourceId,
    private val identity: () -> PhoneIdentity = { PhoneCertificate.load(context) },
    private val onEnded: (String) -> Unit,
) : OutputSession, SourceHost, AapSession.Callbacks {
    private val logger = DiagnosticLogger(context, "android-auto")
    private val main = Handler(Looper.getMainLooper())
    private val display = CarDisplay(context)
    private val calibration = AppSettings.touchCalibration(context)
    private var session: AapSession? = null
    @Volatile private var video: VideoChannel? = null
    @Volatile private var audio: AaAudioOutput? = null
    @Volatile private var panel = 0 to 0
    @Volatile private var geometry: AaGeometry? = null
    @Volatile private var native: Pair<Int, Int>? = null
    @Volatile private var encoder: CarVideoEncoder? = null
    private var source: ProjectionSource? = null

    @Volatile override var released = false
        private set
    @Volatile override var canvas = SourceCanvas(1280, 720, 30)
        private set
    override val showingContent get() = display.showingContent

    override fun start(): Boolean {
        val transport = openTransport() ?: return false
        logger.log("open ${transport.name}, source=${sourceId.key}, certificate=${if (PhoneCertificate.isImported(context)) "imported" else "self-signed"}")
        ConnectionStateHolder.update {
            it.copy(phase = ConnectionPhase.ATTACHED, accessoryManufacturer = "Android", accessoryModel = "Android Auto", lastError = null)
        }
        val id = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
        session = AapSession(transport, identity(), PhoneDescription(Build.MODEL ?: "Android", "Android", instanceId = "hamzacarlink-$id".hashCode().toString()),
            this, object : AapLog {
                override fun i(msg: String) = logger.log("aap: $msg")
                override fun w(msg: String, t: Throwable?) = logger.log("aap: $msg ${t ?: ""}")
                override fun e(msg: String, t: Throwable?) = logger.log("aap: $msg ${t ?: ""}")
            }, SessionOptions(sendPings = false)).also { it.start() }
        return true
    }

    override fun stop() { session?.stop() ?: release() }

    @Synchronized
    private fun release() {
        if (released) return
        released = true
        audio?.release()
        main.post {
            source?.stop(false)
            source = null
            encoder?.release()
            encoder = null
        }
        display.release()
        ConnectionStateHolder.update { it.copy(sourceStatus = null, videoSize = null) }
    }

    // --- AapSession.Callbacks ---

    override fun onServiceDiscovery(session: AapSession, response: ServiceDiscoveryResponse): List<ServiceChannel> {
        val info = response.headunitInfo
        logger.log("head unit: ${info.make} ${info.model} / ${info.headUnitMake} ${info.headUnitModel}")
        ConnectionStateHolder.update { it.copy(carName = response.displayName.ifBlank { info.make }.ifBlank { null }) }
        val out = AaAudioOutput(context, session, logger::log).also { audio = it }
        val services = response.channelsList
        return buildList {
            services.firstOrNull { it.hasMediaSinkService() && it.mediaSinkService.videoConfigsCount > 0 }
                ?.let { s -> add(VideoChannel(s, videoListener, startOnFocus = true).also { video = it }) }
            services.filter { it.hasMediaSinkService() && it.mediaSinkService.audioConfigsCount > 0 &&
                it.mediaSinkService.audioType in listOf(AudioStreamType.AUDIO_STREAM_MEDIA, AudioStreamType.AUDIO_STREAM_GUIDANCE) }
                .forEach { s -> add(AudioChannel(s).also(out::attach)) }
            services.firstOrNull { it.hasInputSourceService() }?.let { s ->
                add(InputChannel(s, inputListener).also { c -> c.touchScreen?.let { panel = it.width to it.height } })
            }
            // 不少车机要等手机订阅行车状态后才肯交出屏幕。
            services.firstOrNull { it.hasSensorSourceService() }?.let { s ->
                add(SensorChannel(s, object : SensorChannel.Listener { override fun onSensors(batch: SensorBatch) = Unit }))
            }
        }.also { if (video == null) logger.log("this head unit offers no video channel") }
    }

    override fun onRunning(session: AapSession) {
        logger.log("running, head unit protocol ${session.headUnitVersion}")
        // 画面等车机交出屏幕后再开始送。有的车一直不表态，就再请求一次，然后直接开始。
        main.postDelayed({ if (!released && video?.focusHeard == false) video?.requestProjectedFocus() }, 2_000)
        main.postDelayed({
            if (!released && video?.assumeProjectedIfUnanswered() == true) logger.log("no focus answer, video started anyway")
        }, 4_000)
    }

    override fun onClosed(session: AapSession, reason: String, error: Throwable?) {
        logger.log("closed during ${session.closedDuring}: $reason ${error ?: ""} | ${video?.closingReport ?: "no video"}")
        val refused = session.certificateRefusal != null
        release()
        if (refused || error != null) {
            val shown = if (refused) CERTIFICATE_REFUSED else explain(reason)
            ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.ERROR, lastError = shown) }
        }
        // 证书被拒绝时重试没有意义；其它异常交给服务按断线处理。
        onEnded(if (error != null && !refused) "read failed: $reason" else reason)
    }

    // --- 画面 ---

    private val videoListener = object : VideoChannel.Listener {
        override fun chooseConfiguration(configs: List<VideoConfiguration>, preferred: List<Int>): Int {
            configs.forEachIndexed { i, c -> logger.log("video config $i: ${AaGeometry.of(c)} dpi=${c.density}") }
            native = configs.map { AaGeometry.of(it) }.maxByOrNull { it.width * it.height }?.let { it.visibleWidth to it.visibleHeight }
            return AaGeometry.choose(configs, preferred, AppSettings.frameRateOverride(context) ?: 30).also { logger.log("video config chosen: $it") }
        }

        override fun onVideoStart(index: Int, config: VideoConfiguration) { main.post { startVideo(AaGeometry.of(config)) } }

        override fun onVideoFocus(projected: Boolean) {
            logger.log("video focus ${if (projected) "projected" else "native"}")
            ConnectionStateHolder.update { it.copy(phase = if (projected) ConnectionPhase.STREAMING else ConnectionPhase.ATTACHED) }
            if (projected) refresh()
        }

        override fun onKeyFrameNeeded() = refresh()
    }

    private fun refresh() { encoder?.requestKeyFrame(); display.redraw() }

    private fun startVideo(g: AaGeometry) {
        if (released) return
        if (encoder != null && geometry == g) return refresh()
        encoder?.release()
        encoder = null
        val rate = AppSettings.bitrateOverrideKbps(context)?.times(1000) ?: if (g.width * g.height > 1280 * 720) 8_000_000 else 5_000_000
        val enc = CarVideoEncoder(g.width, g.height, g.fps, rate, ::onEncoded, logger::log, AppSettings.hardwareEncoder(context))
        try {
            enc.start()
        } catch (e: Exception) {
            logger.log("encoder start failed: $e")
            enc.release()
            reportSource("视频编码器启动失败，请导出日志")
            return
        }
        geometry = g
        encoder = enc
        canvas = SourceCanvas(g.visibleWidth, g.visibleHeight, g.fps)
        display.setInsets(g.left, g.top, g.width - g.left - g.visibleWidth, g.height - g.top - g.visibleHeight)
        display.attach(enc.inputSurface, g.width, g.height)
        ConnectionStateHolder.update { it.copy(videoSize = g.visibleWidth to g.visibleHeight) }
        val current = source
        if (current == null) source = SourceCatalog.create(sourceId, this).also { it.start() } else current.onCanvasChanged()
    }

    private fun onEncoded(data: ByteArray, isConfig: Boolean, isKey: Boolean) {
        val v = video ?: return
        if (isConfig) return v.sendCodecConfig(data, 0, data.size)
        PerfStats.recordMirrorFrame(data.size)
        val buf = ByteArray(HEADROOM + data.size)
        System.arraycopy(data, 0, buf, HEADROOM, data.size)
        v.sendFrame(buf, HEADROOM, data.size, System.nanoTime() / 1000, isKey) {}
    }

    // --- 触摸和按键 ---

    private val inputListener = object : InputChannel.Listener {
        override fun onInput(report: InputReport) {
            if (report.hasTouchEvent()) onTouch(report)
            if (report.hasKeyEvent()) report.keyEvent.keysList.filter { it.down }.forEach { onKey(it.keycode) }
        }
    }

    private fun onTouch(report: InputReport) {
        val g = geometry ?: return
        val e = report.touchEvent
        if (e.pointerDataCount == 0) return
        val action = when (e.action) {
            PointerAction.ACTION_DOWN -> 0
            PointerAction.ACTION_UP -> 1
            PointerAction.ACTION_MOVED -> 2
            PointerAction.ACTION_POINTER_DOWN -> 5
            PointerAction.ACTION_POINTER_UP -> 6
            else -> return
        }
        val points = e.pointerDataList.map { p ->
            val (rx, ry) = g.visibleFraction(p.x, p.y, panel.first, panel.second, native ?: (g.visibleWidth to g.visibleHeight))
            val (fx, fy) = calibration.apply(rx, ry)
            PointerPos(p.pointerId, g.left + fx * (g.visibleWidth - 1), g.top + fy * (g.visibleHeight - 1))
        }
        if (action == 0) logger.log("touch down car=(${e.getPointerData(0).x},${e.getPointerData(0).y}) panel=$panel canvas=(${points[0].x.toInt()},${points[0].y.toInt()})")
        display.touch(PointerEvent(action, e.actionIndex.coerceIn(0, points.size - 1), points))
    }

    private fun onKey(code: Int) {
        val key = when (code) {
            KeyEvent.KEYCODE_HOME -> CarKey.HOME
            KeyEvent.KEYCODE_BACK -> CarKey.BACK
            else -> null
        }
        logger.log("car key $code handled=${key != null && source?.onKey(key) == true}")
    }

    // --- SourceHost ---

    override fun log(message: String) = logger.log(message)
    override fun showStatus(status: CarStatus) { if (!released) display.showStatus(status) }
    override fun showVideo(layer: VideoLayer) { if (!released) display.showVideo(layer) }
    override fun showView(create: (Context) -> View) { if (!released) display.showView(create) }
    override fun offerAudio(event: AudioEvent) = audio?.offer(event) == true
    override fun reportSource(text: String) { if (!released) ConnectionStateHolder.update { it.copy(sourceStatus = text) } }

    companion object {
        private const val HEADROOM = 10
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

        fun usb(context: Context, accessory: UsbAccessory): () -> Transport? = {
            UsbAccessoryConnection.open(context, accessory)?.let(::UsbTransport)
        }
    }

    /** 每一帧协议数据由一次写入送出：部分车机要求一次 USB 传输正好是一帧。 */
    private class UsbTransport(private val usb: UsbAccessoryConnection) : Transport {
        override val name = "usb ${usb.accessory.manufacturer} ${usb.accessory.model}"
        override val input: InputStream = usb.input
        override val output: OutputStream = BufferedOutputStream(usb.output, 64 * 1024)
        override fun close() = usb.close()
    }
}
