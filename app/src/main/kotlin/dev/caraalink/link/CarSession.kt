package dev.caraalink.link

import android.content.Context
import android.hardware.usb.UsbAccessory
import android.os.Build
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
import java.net.InetAddress
import java.net.NetworkInterface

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
) : OutputSession, CarCallbacks, SourceHost {

    private val logger = DiagnosticLogger(context, "car-session")
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var link: CarBitLink? = null
    private var config: CaptureConfig? = null
    private var lastBitRate = -1
    @Volatile private var encoder: CarVideoEncoder? = null
    private val features = CarFeatures(context)
    /** 测试画面没有声音，不用管蓝牙。 */
    private val sound = if (sourceId == SourceId.TEST_PATTERN) null else CarSound(context, logger::log)
    private val display = CarDisplay(context)
    private var source: ProjectionSource? = null

    @Volatile override var released = false
        private set
    @Volatile override var canvas = SourceCanvas(1280, 720, 30)
        private set
    override val showingContent get() = display.showingContent

    private val passthroughAllowed = AppSettings.passthrough(context)
    @Volatile private var passthrough = false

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
        begin(conn.detachFd(), qd = accessory.manufacturer == CarBitLink.QD_MANUFACTURER)
        return true
    }

    /** 车机会从自己的线程回来，拿着锁直到 [link] 可用，免得漏掉它的第一条请求。 */
    @Synchronized
    internal fun begin(fd: Int, qd: Boolean) {
        features.start()
        sound?.start()
        link = CarBitLink.usb(this, fd, qd, phone(), AppSettings.multiTouch(context), AppSettings.touchCalibration(context), AppSettings.verboseLogging(context))
        main.postDelayed(statsTick, STATS_MS)
    }

    /** The same channels over the car's Wi-Fi Direct TCP connections; the car shows up on its first CLIENT_INFO. */
    @Synchronized
    fun startWireless() {
        features.start()
        sound?.start()
        link = CarBitLink.wireless(this, phone(), AppSettings.multiTouch(context), AppSettings.touchCalibration(context), AppSettings.verboseLogging(context))
        main.postDelayed(statsTick, STATS_MS)
    }

    private fun phone(): CarPhone {
        val dm = context.resources.displayMetrics
        return CarPhone(Build.BRAND, Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT, minOf(dm.widthPixels, dm.heightPixels), maxOf(dm.widthPixels, dm.heightPixels))
    }

    override fun closed(reason: String) {
        Log.i(TAG, "transport closed: $reason")
        release()
        ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.ERROR, lastError = reason) }
        onEnded(reason)
    }

    override fun stop() {
        link?.stop("stopped by user") ?: release()
    }

    @Synchronized
    private fun release() {
        if (released) return
        released = true
        main.removeCallbacks(statsTick)
        source?.stop(handover)
        source = null
        main.post { features.stop() }
        sound?.stop()
        link?.release()
        encoder?.release()
        encoder = null
        display.release()
        ConnectionStateHolder.update { it.copy(sourceStatus = null, videoSize = null) }
    }

    override fun clientInfo(json: String) {
        val info = runCatching { JSONObject(json) }.getOrNull() ?: return
        logger.log("Head unit: ${info.optString("HUName")} screenType=${info.optInt("screenType")} " +
            "mirror=${info.optBoolean("supportScreenMirroring")} touch=${info.optBoolean("supportScreenTouch")}")
        sound?.introduced(info)
        ConnectionStateHolder.update {
            val attached = if (it.phase == ConnectionPhase.DISCONNECTED || it.phase == ConnectionPhase.ERROR) ConnectionPhase.ATTACHED else it.phase
            it.copy(carName = info.optString("carBrand").ifBlank { null }, phase = attached, lastError = null)
        }
    }

    override fun carBluetooth(json: String) { sound?.bluetooth(json) }

    private var last = LinkStats(LongArray(5))
    private val statsTick = object : Runnable {
        override fun run() {
            val s = link?.stats(AppSettings.verboseLogging(context)) ?: return
            PerfStats.mirrorFramesDropped += s.dropped - last.dropped
            logger.log("stats 5s: requests=${s.requests - last.requests} sent=${s.sent - last.sent} encoded=${s.encoded - last.encoded} " +
                "queued=${s.queued} passthrough=$passthrough | ${PerfStats.summary()}")
            last = s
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
            link?.restartFromKey()
        }
        PerfStats.recordMirrorFrame(data.size)
        if (link?.frame(data, isKey) == false) source?.requestKeyFrame()
        return true
    }

    private fun leavePassthrough() {
        if (!passthrough) return
        passthrough = false
        link?.restartFromKey()
        encoder?.requestKeyFrame()
    }

    // --- 车机，全部在 Rust 的线程上 ---

    override fun answer(command: Int) = features.replyBody(command)

    override fun allowed(local: String): Boolean {
        val name = runCatching { NetworkInterface.getByInetAddress(InetAddress.getByName(local))?.name }.getOrNull()
        return CarBitLink.acceptsInterface(name).also { if (!it) logger.log("refused a connection on $name") }
    }

    @Synchronized
    override fun configure(width: Int, height: Int, encodeWidth: Int, encodeHeight: Int, fps: Int, bitRate: Int) =
        rebuild(CaptureConfig(width, height, encodeWidth, encodeHeight, fps, bitRate))

    private fun rebuild(config: CaptureConfig) {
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
        link?.reset(pull = config.wantFps == 0)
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

    override fun startVideo(): Boolean {
        if (encoder == null) return false
        if (passthrough) source?.requestKeyFrame() else encoder?.requestKeyFrame()
        return true
    }

    override fun redraw() { display.redraw() }

    override fun touch(event: FloatArray) {
        if (encoder == null) return
        val points = (2 until event.size step 3).map { PointerPos(event[it].toInt(), event[it + 1], event[it + 2]) }
        display.touch(PointerEvent(event[0].toInt(), event[1].toInt(), points))
    }

    override fun key(key: Int) {
        val k = when (key) {
            KEY_HOME -> CarKey.HOME
            KEY_BACK -> CarKey.BACK
            else -> null
        }
        val handled = k != null && source?.onKey(k) == true
        logger.log("car key $key handled=$handled")
    }

    override fun streaming() = ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.STREAMING) }

    private fun onEncodedFrame(data: ByteArray, isConfig: Boolean, isKey: Boolean) {
        // 直通时编码器只剩状态页的残影，参数集也不能混进来源的码流。
        if (passthrough) return
        if (!isConfig) PerfStats.recordMirrorFrame(data.size)
        if (isConfig) link?.config(data) else if (link?.frame(data, isKey) == false) encoder?.requestKeyFrame()
    }

    companion object {
        private const val TAG = "CarSession"
        private const val STATS_MS = 5_000L
        private const val KEY_HOME = 1042
        private const val KEY_BACK = 1044
        private const val DEFAULT_BITRATE = 6_000_000
    }
}
