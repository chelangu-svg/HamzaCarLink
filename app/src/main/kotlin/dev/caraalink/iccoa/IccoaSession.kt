package dev.caraalink.iccoa

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import dev.caraalink.carlife.AudioEvent
import dev.caraalink.carlife.AudioLane
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.connection.WirelessPhase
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
import dev.caraalink.video.CarDisplay
import dev.caraalink.video.CarStatus
import dev.caraalink.video.CarVideoEncoder
import dev.caraalink.video.VideoLayer
/**
 * 无线输出到支持 ICCOA CarLink 的车机：蓝牙配对 → Wi-Fi 直连 → 认证 → 车机连回手机取画面。
 * 流程参照 AionLink Open（GPL-3.0-or-later）的 ProjectionSession，画面、声音和触摸接到本应用自己的来源上。协议和网络在 Rust 里（[IccoaLink]），
 * 这里管手机系统的部分：蓝牙、Wi-Fi 直连、编码器和界面状态。
 */
class IccoaSession(
    override val context: Context,
    private val address: String,
    private var code: String,
    private val sourceId: SourceId,
    private val ports: IccoaPorts = IccoaPorts(),
    private val onEnded: (String) -> Unit,
) : OutputSession, SourceHost {
    private val logger = DiagnosticLogger(context, "carlink")
    private val main = Handler(Looper.getMainLooper())
    private val display = CarDisplay(context)
    private val calibration = AppSettings.touchCalibration(context)
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val audioRoute = AppSettings.audioOutput(context)

    private val link = IccoaLink(Callbacks(), ports, audio = audioRoute != AudioOutput.NATIVE_ONLY)
    @Volatile private var network: IccoaNetwork? = null
    private var bootstrap: IccoaBootstrap? = null

    private val audioLock = Any()
    private var aac: AacPump? = null

    private var target: Target? = null
    @Volatile private var codecConfig: ByteArray? = null
    @Volatile private var encoder: CarVideoEncoder? = null
    private var source: ProjectionSource? = null
    private var pointers = emptyList<Int>()

    @Volatile override var released = false
        private set
    @Volatile override var canvas = SourceCanvas(1280, 720, 30)
        private set
    override val showingContent get() = display.showingContent

    override fun start(): Boolean {
        logger.log("start, source=${sourceId.key}")
        ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.DISCONNECTED, lastError = null, accessoryManufacturer = null, accessoryModel = null, carName = it.target?.name) }
        val net = IccoaNetwork(context, logger::log) { fail(it) }
        network = net
        net.prepare { p2p, fiveGhz ->
            val info = IccoaLink.clientInfo(clientId(context), Build.MODEL.take(20).ifBlank { "Android" }, code, p2p, fiveGhz)
                ?: return@prepare fail("手机没有提供 Wi-Fi 直连信息，请重启 Wi-Fi 后再试")
            val pin = code.toByteArray(Charsets.US_ASCII)
            code = ""
            bootstrap = IccoaBootstrap(context, logger::log, onServer = { server ->
                net.join(server) { net.authenticate(link, pin, clientId(context)) }
            }, onFailed = { pin.fill(0); fail(it) }).also { it.start(address, info) }
        }
        return true
    }

    override fun stop() = end(null)

    private fun fail(reason: String) = main.post { end(reason) }.let { }

    /** [error] 为 null 表示用户主动断开。 */
    private fun end(error: String?) {
        synchronized(this) {
            if (released) return
            released = true
        }
        logger.log("ended: ${error ?: "stopped"}")
        code = ""
        bootstrap?.cancel()
        // 先断开连接，编码线程如果正卡在发送上会立刻退出来。
        link.close()
        stopAudio()
        network?.close()
        main.post {
            source?.stop(false)
            source = null
            encoder?.release()
            encoder = null
        }
        display.release()
        ConnectionStateHolder.update {
            it.copy(phase = if (error == null) ConnectionPhase.DISCONNECTED else ConnectionPhase.ERROR, wireless = WirelessPhase.IDLE,
                lastError = error, sourceStatus = null, videoSize = null)
        }
        onEnded(error ?: "stopped")
    }

    // --- 认证之后：手机监听，车机连过来 ---

    /** 打开监听端口；要在告诉车机“认证通过”之前完成，因为它一收到就会连回来。 */
    internal fun onAuthenticated(address: String, key: ByteArray): Boolean {
        val error = link.listen(address, key)
        key.fill(0)
        if (released) return false
        if (error != null) {
            logger.log("listen failed: $error")
            fail("手机的连接端口被占用，请关闭其他车联或投屏应用后再试")
        }
        return error == null
    }

    private inner class Callbacks : IccoaCallbacks {
        override fun bind(fd: Int) = network?.bind(fd) == true
        override fun authenticated(local: String, key: ByteArray) = onAuthenticated(local, key)
        override fun log(line: String) = logger.log(line)
        override fun connected() {
            logger.log("control connected")
            ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.ATTACHED) }
        }
        override fun refresh() = this@IccoaSession.refresh()
        override fun key(action: Int, code: Int, android: Int) { main.post { onKey(action, code, android) } }
        override fun touch(data: IntArray) { main.post { onTouch(data) } }
        override fun play(width: Int, height: Int, fps: Int, screenWidth: Int, screenHeight: Int, audio: Boolean, touch: Boolean, tcp: Boolean) =
            play(IccoaPlay(width, height, fps, screenWidth, screenHeight, audio, touch, tcp))
        override fun videoStopped(reason: String) {
            logger.log("video stopped by car ($reason), waiting for it to come back")
            stopAudio()
            if (!released) ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.ATTACHED) }
        }
        override fun failed(why: Int, detail: String) {
            val reason = IccoaFailure.entries[why]
            logger.log("$reason $detail")
            fail(when (reason) {
                IccoaFailure.CAR_DISCONNECTED -> "车机主动断开了连接"
                IccoaFailure.NEVER_CONNECTED -> "配对成功，但车机没有连回手机，请再试一次"
                IccoaFailure.LOST -> "和车机的连接断开了，请重新连接"
                IccoaFailure.UNSUPPORTED -> "这台车机的画面格式暂不支持，请导出日志"
                IccoaFailure.NOT_PLAYING -> "车机没有开始接收画面（$detail），请再试一次"
                IccoaFailure.VIDEO_LOST -> "和车机的画面连接断开了，请重新连接"
            })
        }
    }

    // --- 画面 ---

    private data class Target(val width: Int, val height: Int, val fps: Int, val bitrate: Int)

    private fun play(p: IccoaPlay) {
        if (released) return
        val t = chooseTarget(p)
        logger.log("play ${t.width}x${t.height}@${t.fps} ${t.bitrate}bps, agreed=$p")
        if (p.audio) startAudio()
        ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.STREAMING, wireless = WirelessPhase.IDLE, videoSize = t.width to t.height) }
        main.post { startVideo(t) }
    }

    /** 优先用车机屏幕自己的尺寸，编码器做不到时退回声明的格式。 */
    private fun chooseTarget(p: IccoaPlay): Target {
        val fps = minOf(AppSettings.frameRateOverride(context) ?: 30, p.fps)
        val custom = if (AppSettings.resolutionMode(context) == AppSettings.ResolutionMode.CUSTOM) AppSettings.customResolution(context) else null
        val (w, h) = listOfNotNull(custom, p.screenWidth to p.screenHeight).map { (w, h) -> w / 16 * 16 to h / 16 * 16 }
            .firstOrNull { (w, h) -> w > 0 && h > 0 }?.takeIf { (w, h) -> encodable(w, h) } ?: (p.width to p.height)
        // 每像素每帧约 0.07 位：车联界面大多是静止的。
        val rate = AppSettings.bitrateOverrideKbps(context)?.times(1000) ?: (w.toLong() * h * fps / 14).coerceIn(4_000_000, 6_000_000).toInt()
        return Target(w, h, fps, rate)
    }

    private fun encodable(w: Int, h: Int) = w > 0 && h > 0 && MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { c ->
        c.isEncoder && c.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } &&
            supports(c.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC), w, h)
    }

    private fun supports(c: MediaCodecInfo.CodecCapabilities, w: Int, h: Int) = c.videoCapabilities?.isSizeSupported(w, h) == true

    private fun startVideo(t: Target) {
        if (released) return
        if (encoder != null && target == t) {
            // 车机重新取画面，编码器没变，参数集要再给一次。
            codecConfig?.let(link::videoConfig)
            return refresh()
        }
        encoder?.release()
        encoder = null
        codecConfig = null
        link.resetVideo()
        val enc = CarVideoEncoder(t.width, t.height, t.fps, t.bitrate, ::onEncoded, logger::log, AppSettings.hardwareEncoder(context))
        try {
            enc.start()
        } catch (e: Exception) {
            enc.release()
            logger.log("encoder start failed: $e")
            return end("视频编码器启动失败，请导出日志")
        }
        target = t
        encoder = enc
        canvas = SourceCanvas(t.width, t.height, t.fps)
        display.attach(enc.inputSurface, t.width, t.height)
        val current = source
        if (current == null) source = SourceCatalog.create(sourceId, this).also { it.start() } else current.onCanvasChanged()
    }

    private fun refresh() { encoder?.requestKeyFrame(); display.redraw() }

    private fun onEncoded(data: ByteArray, isConfig: Boolean, isKey: Boolean) {
        if (isConfig) { codecConfig = data; return link.videoConfig(data) }
        if (link.video(data, isKey)) PerfStats.recordMirrorFrame(data.size) else encoder?.requestKeyFrame()
    }

    // --- 声音 ---

    private fun startAudio() {
        stopAudio()
        val pump = AacPump(link) { logger.log("car audio stopped: $it") }
        try {
            pump.start()
            synchronized(audioLock) { aac = pump }
        } catch (e: Exception) {
            logger.log("car audio unavailable: $e")
            pump.close()
        }
    }

    private fun stopAudio() = synchronized(audioLock) { aac.also { aac = null } }?.close() ?: Unit

    override fun offerAudio(event: AudioEvent): Boolean {
        if (audioRoute == AudioOutput.NATIVE_ONLY) return true
        if (synchronized(audioLock) { aac } == null) return false
        val lane = event.lane.ordinal
        when (event) {
            is AudioEvent.Init -> link.offerAudio(lane, 0, event.rate, event.channels)
            is AudioEvent.Data -> if (!quiet(event.lane)) link.offerAudio(lane, 1, pcm = event.pcm)
            is AudioEvent.Stop -> link.offerAudio(lane, 2)
            is AudioEvent.Pause -> link.offerAudio(lane, 3)
            is AudioEvent.Resume -> link.offerAudio(lane, 4)
        }
        return true
    }

    private var quietAt = 0L
    private var inCall = false
    private var nativeMusic = false

    /** 通话时不出声；自动模式下，音乐应用已经经蓝牙直接放到车上时不再重复送一遍。 */
    @Synchronized
    private fun quiet(lane: AudioLane): Boolean {
        val now = System.nanoTime() / 1_000_000
        if (quietAt == 0L || now - quietAt >= 500) {
            quietAt = now
            inCall = audioManager.mode != AudioManager.MODE_NORMAL
            nativeMusic = audioRoute == AudioOutput.AUTO && audioManager.activePlaybackConfigurations.any {
                it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA && it.audioDeviceInfo?.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            }
        }
        return inCall || lane == AudioLane.MEDIA && nativeMusic
    }

    // --- 触摸和按键 ---

    private fun onTouch(data: IntArray) {
        val t = target ?: return
        val touch = pointerEvent(data, pointers, t.width, t.height, calibration::apply) ?: return
        pointers = if (touch.action == 1 || touch.action == 3) emptyList()
            else touch.points.map { it.id }.filterIndexed { i, _ -> !(touch.action == 6 && i == touch.index) }
        if (touch.action == 0) logger.log("touch down car=(${data[4]},${data[5]}) frame=${data[1]}x${data[2]} canvas=(${touch.points[0].x.toInt()},${touch.points[0].y.toInt()})")
        display.touch(touch)
    }

    private fun onKey(action: Int, code: Int, mapped: Int) {
        if (mapped in MEDIA_KEYS) {
            val now = android.os.SystemClock.uptimeMillis()
            audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, action, mapped, 0))
            if (action == 0) logger.log("car key $code -> media $mapped")
            return
        }
        if (action != 0) return
        val key = when (mapped) { KeyEvent.KEYCODE_HOME -> CarKey.HOME; KeyEvent.KEYCODE_BACK -> CarKey.BACK; else -> null }
        logger.log("car key $code handled=${key != null && source?.onKey(key) == true}")
    }

    // --- SourceHost ---

    override fun log(message: String) = logger.log(message)
    override fun showStatus(status: CarStatus) { if (!released) display.showStatus(status) }
    override fun showVideo(layer: VideoLayer) { if (!released) display.showVideo(layer) }
    override fun showView(create: (Context) -> View) { if (!released) display.showView(create) }
    override fun reportSource(text: String) { if (!released) ConnectionStateHolder.update { it.copy(sourceStatus = text) } }

    companion object {
        private const val PREFS = "iccoa"
        private val MEDIA_KEYS = setOf(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE)

        /** 随机生成的六位编号，车机用它认出同一台手机；和手机硬件信息无关。 */
        fun clientId(context: Context): String {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return p.getString("id", null) ?: java.util.UUID.randomUUID().toString().replace("-", "").take(6).also { p.edit().putString("id", it).apply() }
        }

        /** 车机的动作码就是 Android 的动作码，有的带触点下标，有的不带；不带时和上一次按住的触点比对。 */
        internal fun pointerEvent(data: IntArray, held: List<Int>, width: Int, height: Int, calibrate: (Float, Float) -> Pair<Float, Float>): PointerEvent? {
            if (data.size < 6 || width < 2 || height < 2) return null
            val action = data[0] and 0xff
            if (action !in listOf(0, 1, 2, 3, 5, 6)) return null
            val ids = (3 until data.size step 3).map { data[it] }
            val index = when {
                action != 5 && action != 6 -> 0
                data[0] shr 8 in 1 until ids.size -> data[0] shr 8
                action == 5 -> ids.indexOfFirst { it !in held }.takeIf { it >= 0 } ?: ids.lastIndex
                else -> 0.takeIf { ids.size == 1 } ?: ids.lastIndex
            }
            val points = ids.mapIndexed { i, id ->
                val (x, y) = calibrate(data[4 + 3 * i] / (width - 1f), data[5 + 3 * i] / (height - 1f))
                PointerPos(id, x * (width - 1), y * (height - 1))
            }
            return PointerEvent(action, index, points)
        }
    }
}
