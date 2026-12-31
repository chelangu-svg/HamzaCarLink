package dev.caraalink.link

import android.content.Context
import android.hardware.usb.UsbAccessory
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.diagnostics.PerfStats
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
import org.json.JSONObject

/**
 * 与车机的一次连接：传输层、PXC 控制、镜像控制/数据通道、H.264 编码。
 * 画面从哪里来由 [ProjectionSource] 决定，这里不关心。
 */
class CarSession(
    override val context: Context,
    private val accessory: UsbAccessory?,
    private val sourceId: SourceId,
    /** 无线会话结束后往往马上重建，让来源有机会留住自己的连接。 */
    private val handover: Boolean = false,
    private val onEnded: (String) -> Unit,
) : OutputSession, MirrorHost, SourceHost {

    private val logger = DiagnosticLogger(context, "car-session")
    private val main = Handler(Looper.getMainLooper())
    private var transport: CarTransport? = null
    private var config: CaptureConfig? = null
    private var lastBitRate = -1
    @Volatile private var encoder: CarVideoEncoder? = null
    private val features = CarFeatures(context)
    private val display = CarDisplay(context)
    private var source: ProjectionSource? = null

    @Volatile override var released = false
        private set
    @Volatile override var canvas = SourceCanvas(1280, 720, 30)
        private set
    override val showingContent get() = display.showingContent

    private val passthroughAllowed = AppSettings.passthrough(context)
    @Volatile private var passthrough = false

    private val pump = FramePump(
        requestKeyFrame = { if (passthrough) source?.requestKeyFrame() else encoder?.requestKeyFrame() },
        redraw = { display.redraw() },
        schedule = { ms, task -> main.postDelayed(task, ms) },
        log = logger::log,
        onDropped = { PerfStats.mirrorFramesDropped += it },
    )

    private val calibration = AppSettings.touchCalibration(context)
    private val pointers = PointerTracker(AppSettings.multiTouch(context))
    private var slotsSeen = 0

    override fun start(): Boolean {
        val accessory = accessory ?: return false
        val conn = UsbAccessoryConnection.open(context, accessory) ?: run {
            logger.log("openAccessory() returned null")
            return false
        }
        logger.log("Opened accessory ${accessory.manufacturer}/${accessory.model}, source=${sourceId.key}")
        ConnectionStateHolder.update {
            it.copy(phase = ConnectionPhase.ATTACHED, accessoryManufacturer = accessory.manufacturer,
                accessoryModel = accessory.model, lastError = null)
        }
        features.start()
        transport = if (accessory.manufacturer == QdTransport.MANUFACTURER) {
            QdTransport(conn, logger, this, ::onTransportClosed).also { it.start() }
        } else {
            AdbTransport(conn, logger, channels(), ::onTransportClosed).also { it.start() }
        }
        main.postDelayed(statsTick, STATS_MS)
        return true
    }

    /** The same channels over the car's Wi-Fi Direct TCP connections; the car shows up on its first CLIENT_INFO. */
    fun startWireless() {
        features.start()
        transport = SocketTransport(logger, channels(), ::onTransportClosed).also { it.start() }
        main.postDelayed(statsTick, STATS_MS)
    }

    private fun channels(): (String) -> AdbTransport.StreamHandler? {
        val pxc = PxcChannel(logger, { info -> onClientInfo(info) }, features::replyBody, {
            context.resources.displayMetrics.let { minOf(it.widthPixels, it.heightPixels) to maxOf(it.widthPixels, it.heightPixels) }
        })
        val ctrl = MirrorControlChannel(logger, this, context)
        val data = MirrorDataChannel(logger, this)
        return { service ->
            when (service) {
                "tcp:10922" -> pxc
                "tcp:10921" -> ctrl
                "tcp:10920" -> data
                else -> null
            }
        }
    }

    private fun onTransportClosed(reason: String) {
        Log.i(TAG, "transport closed: $reason")
        release()
        ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.ERROR, lastError = reason) }
        onEnded(reason)
    }

    override fun stop() {
        transport?.stop("stopped by user") ?: release()
    }

    @Synchronized
    private fun release() {
        if (released) return
        released = true
        main.removeCallbacks(statsTick)
        source?.stop(handover)
        source = null
        main.post { features.stop() }
        pump.close()
        encoder?.release()
        encoder = null
        display.release()
        ConnectionStateHolder.update { it.copy(sourceStatus = null, videoSize = null) }
    }

    private fun onClientInfo(info: JSONObject) {
        logger.log("Head unit: ${info.optString("HUName")} screenType=${info.optInt("screenType")} " +
            "mirror=${info.optBoolean("supportScreenMirroring")} touch=${info.optBoolean("supportScreenTouch")}")
        ConnectionStateHolder.update {
            val attached = if (it.phase == ConnectionPhase.DISCONNECTED || it.phase == ConnectionPhase.ERROR) ConnectionPhase.ATTACHED else it.phase
            it.copy(carName = info.optString("carBrand").ifBlank { null }, phase = attached, lastError = null)
        }
    }

    private var statsAt = Triple(0L, 0L, 0L)
    private val statsTick = object : Runnable {
        override fun run() {
            val (req, sent, enc) = statsAt
            logger.log("stats 5s: requests=${pump.requests - req} sent=${pump.sent - sent} encoded=${pump.encoded - enc} " +
                "queued=${pump.queued} passthrough=$passthrough | ${PerfStats.summary()}")
            statsAt = Triple(pump.requests, pump.sent, pump.encoded)
            main.postDelayed(this, STATS_MS)
        }
    }

    // --- SourceHost ---

    override fun log(message: String) = logger.log(message)

    override fun showStatus(status: CarStatus) { leavePassthrough(); if (!released) display.showStatus(status) }
    override fun showVideo(layer: VideoLayer) { if (!released) display.showVideo(layer) }
    override fun showView(create: (Context) -> View) { leavePassthrough(); if (!released) display.showView(create) }
    override fun reportSource(text: String) {
        if (!released) ConnectionStateHolder.update { it.copy(sourceStatus = text) }
    }

    /** 尺寸与协商结果一致时，来源的 H.264 原样送车机，省掉一次解码和一次编码。 */
    override fun offerEncoded(data: ByteArray, isKey: Boolean, width: Int, height: Int): Boolean {
        if (!passthroughAllowed || released || !display.showingContent) return false
        val c = canvas
        if (encoder == null || width != c.width || height != c.height) return false
        if (!passthrough) {
            if (!isKey) return false
            passthrough = true
            pump.restartFromKey()
        }
        PerfStats.recordMirrorFrame(data.size)
        pump.onFrame(data, isConfig = false, isKey = isKey)
        return true
    }

    private fun leavePassthrough() {
        if (!passthrough) return
        passthrough = false
        pump.restartFromKey()
        encoder?.requestKeyFrame()
    }

    // --- MirrorHost ---

    @Synchronized
    override fun onCaptureConfig(config: CaptureConfig) {
        if (released) return
        val previous = this.config
        this.config = config
        CarScreenInfo.update(config.width, config.height)
        val fps = AppSettings.frameRateOverride(context) ?: if (config.wantFps > 0) config.wantFps else 30
        val bitRate = AppSettings.bitrateOverrideKbps(context)?.times(1000)
            ?: if (config.bitRate > 0) config.bitRate else DEFAULT_BITRATE
        // 车机会周期性重发同样的 CONFIG_CAPTURE（AA-Bridge 实测），没有变化就不重建，否则画面会闪断。
        if (encoder != null && previous == config && bitRate == lastBitRate) {
            logger.log("CONFIG_CAPTURE repeated with no change -- not rebuilding encoder")
            return
        }
        lastBitRate = bitRate
        encoder?.release()
        encoder = null
        val enc = CarVideoEncoder(config.encodeWidth, config.encodeHeight, fps, bitRate, ::onEncodedFrame, logger::log,
            preferHardware = AppSettings.hardwareEncoder(context))
        try {
            enc.start()
        } catch (e: Exception) {
            logger.log("encoder start failed: $e")
            enc.release()
            reportSource("视频编码器启动失败，请导出日志")
            return
        }
        passthrough = false
        pump.reset(pull = config.wantFps == 0)
        encoder = enc
        canvas = SourceCanvas(config.encodeWidth, config.encodeHeight, fps)
        display.attach(enc.inputSurface, config.encodeWidth, config.encodeHeight)
        ConnectionStateHolder.update { it.copy(videoSize = config.encodeWidth to config.encodeHeight) }
        val current = source
        if (current == null) {
            source = SourceCatalog.create(sourceId, this).also { it.start() }
        } else {
            current.onCanvasChanged()
        }
    }

    override fun onStartVideo(): Boolean {
        if (encoder == null) return false
        if (passthrough) source?.requestKeyFrame() else encoder?.requestKeyFrame()
        return true
    }

    override fun onTouch(action: Int, x: Int, y: Int, slot: Int) {
        val c = config ?: return
        val enc = encoder ?: return
        if (slot > slotsSeen) { slotsSeen = slot; logger.log("car reports touch slot $slot -- the panel is multi-touch") }
        // 车机坐标是它自己的屏幕尺寸，编码画面可能小几个像素。
        val (fx, fy) = calibration.apply(x.toFloat() / c.width, y.toFloat() / c.height)
        if (action == 0) logger.log("touch down car=($x,$y) canvas=(${(fx * enc.width).toInt()},${(fy * enc.height).toInt()})")
        val e = synchronized(pointers) { pointers.onTouch(action, fx * (enc.width - 1), fy * (enc.height - 1), slot) } ?: return
        display.touch(e)
    }

    override fun onKey(key: Int) {
        val k = when (key) {
            MirrorControlChannel.KEY_HOME -> CarKey.HOME
            MirrorControlChannel.KEY_BACK -> CarKey.BACK
            else -> null
        }
        val handled = k != null && source?.onKey(k) == true
        logger.log("car key $key handled=$handled")
    }

    override fun onDataStreamOpen(stream: MirrorStream) {
        logger.log("data stream open; encoded so far=${pump.encoded}, requesting keyframe")
        ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.STREAMING) }
        pump.open(stream)
    }

    override fun onDataStreamClosed(stream: MirrorStream) {
        pump.close(stream)
        logger.log("data stream closed; requests=${pump.requests} sent=${pump.sent} encoded=${pump.encoded}")
    }

    override fun onFrameRequested(stream: MirrorStream) = pump.onRequest(stream)

    private fun onEncodedFrame(data: ByteArray, isConfig: Boolean, isKey: Boolean) {
        // 直通时编码器只剩状态页的残影，参数集也不能混进来源的码流。
        if (passthrough) return
        if (!isConfig) PerfStats.recordMirrorFrame(data.size)
        pump.onFrame(data, isConfig, isKey)
    }

    companion object {
        private const val TAG = "CarSession"
        private const val STATS_MS = 5_000L
        private const val DEFAULT_BITRATE = 6_000_000
    }
}
