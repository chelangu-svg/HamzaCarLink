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
import org.aionlink.iccoa.ClientInfo
import org.aionlink.iccoa.ExperimentalAuthCrypto
import org.aionlink.projection.CarKeys
import org.aionlink.projection.EncodeTarget
import org.aionlink.projection.TsRtpStreamer
import org.aionlink.projection.UibcEvent
import org.aionlink.projection.UibcServer
import org.aionlink.projection.WfdFormats
import org.aionlink.projection.WfdPlay
import org.aionlink.projection.WfdSource
import org.aionlink.wifi.SessionControlServer
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket

/** 监听端口；测试里换成随机端口。 */
class IccoaPorts(
    val control: Int = SessionControlServer.PORT, val media: Int = SessionControlServer.MEDIA_PORT, val sensor: Int = SessionControlServer.SENSOR_PORT,
    val rtsp: Int = WfdSource.RTSP_PORT, val touch: Int = UibcServer.PORT,
)

/**
 * 无线输出到支持 ICCOA CarLink 的车机：蓝牙配对 → Wi-Fi 直连 → 认证 → 车机连回手机取画面。
 * 流程参照 AionLink Open（GPL-3.0-or-later）的 ProjectionSession，画面、声音和触摸接到本应用自己的来源上。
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

    private var network: IccoaNetwork? = null
    private var bootstrap: IccoaBootstrap? = null
    @Volatile private var channels = emptyList<AutoCloseable>()
    @Volatile private var rtsp: WfdSource? = null
    @Volatile private var local: Inet4Address? = null
    private var touchKey: ByteArray? = null
    private var played = false

    private val streamLock = Any()
    private var streamer: TsRtpStreamer? = null
    private var datagrams: DatagramSocket? = null
    private var mixer: PcmMixer? = null
    private var aac: AacPump? = null
    private var codecConfig = ByteArray(0)
    private var waitingForKey = true

    private var target: EncodeTarget? = null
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
        val net = IccoaNetwork(context, logger::log, ::onAuthenticated) { fail(it) }
        network = net
        net.prepare { p2p, fiveGhz ->
            val info = try {
                ClientInfo(clientId(context), Build.MODEL.take(20).ifBlank { "Android" }, code, p2p, fiveGhz, consentToAnonymized = true)
            } catch (_: IllegalArgumentException) { return@prepare fail("手机没有提供 Wi-Fi 直连信息，请重启 Wi-Fi 后再试") }
            val pin = code.toByteArray(Charsets.US_ASCII)
            code = ""
            bootstrap = IccoaBootstrap(context, logger::log, onServer = { server ->
                net.join(server) { net.authenticate(pin, clientId(context)) }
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
        // 先关掉连接，编码线程如果正卡在发送上会立刻退出来。
        rtsp?.close()
        channels.forEach { runCatching { it.close() } }
        stopStream()
        network?.close()
        touchKey?.fill(0)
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

    /** 在认证线程上、确认消息发出之前调用。[key] 归这里保管。 */
    internal fun onAuthenticated(address: Inet4Address, key: ByteArray) {
        if (released) return key.fill(0)
        local = address
        touchKey = key.copyOf()
        val opened = mutableListOf<AutoCloseable>()
        try {
            for ((name, port) in listOf("media" to ports.media, "sensor" to ports.sensor)) {
                opened += SessionControlServer(address, key.copyOf(), port, active = false, onCustomKey = ::onKeyMessage) { }.also {
                    try { it.start() } catch (e: IOException) { logger.log("$name channel unavailable: ${e.message}") }
                }
            }
            var connected = false
            opened += SessionControlServer(address, key, ports.control, onFrame = { f ->
                when (f.method) {
                    SessionControlServer.METHOD_HEARTBEAT, 0 -> Unit
                    SessionControlServer.METHOD_DISCONNECT -> if (f.category == 1) fail("车机主动断开了连接")
                    SessionControlServer.METHOD_CAR_TO_FOREGROUND -> refresh()
                    else -> logger.log("car message ${SessionControlServer.methodName(f.method)}")
                }
            }, onSent = { logger.log("sent $it") }, onCustomKey = ::onKeyMessage) { s ->
                if (s.stage == "CONNECTED" && !connected) {
                    connected = true
                    logger.log("control connected")
                    ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.ATTACHED) }
                }
                if (s.carConfig != carConfig) { carConfig = s.carConfig; logger.log("car config: $carConfig") }
                when {
                    s.stage == "NO_CONNECTION_30S" -> fail("配对成功，但车机没有连回手机，请再试一次")
                    s.stage in SessionControlServer.LOST_STAGES -> { logger.log("control ${s.stage}"); fail("和车机的连接断开了，请重新连接") }
                }
            }.also { it.start() }
            opened += UibcServer(address, ports.touch, onEvent = ::onUibc, onStatus = { logger.log("touch channel $it") },
                decrypt = { data -> touchKey?.let { k -> runCatching { ExperimentalAuthCrypto.sessionOpen(k, data) }.getOrNull() } }).also { it.start() }
            channels = opened
            listenRtsp()
        } catch (e: IOException) {
            opened.forEach { runCatching { it.close() } }
            logger.log("listen failed: $e")
            fail("手机的连接端口被占用，请关闭其他车联或投屏应用后再试")
        }
        if (released) { rtsp?.close(); opened.forEach { runCatching { it.close() } } }
    }

    private var carConfig = ""

    /** 车机切到别的界面时可能只断开画面、保留控制通道，所以每次断开后都重新等它回来。 */
    @Throws(IOException::class)
    private fun listenRtsp() {
        val address = local ?: return
        lateinit var s: WfdSource
        s = WfdSource(address, ports.rtsp, onStatus = { logger.log("rtsp ${it.stage} ${it.detail}".trim())
            if (it.stage == "M3_OK") logger.log("car display: ${it.carDisplayMode} | ${it.sinkVideoFormats} | ${it.sinkAudioCodecs} | touch=${it.sinkUibc}")
            if (it.stage == "M3_UNSUPPORTED") fail("这台车机的画面格式暂不支持，请导出日志")
        }, onPlay = ::play, onIdrRequest = ::refresh, onStop = { reason -> onRtspStopped(s, reason) }, onLog = {})
        s.start()
        rtsp = s
    }

    private fun onRtspStopped(s: WfdSource, reason: String) {
        main.post {
            if (released || rtsp !== s) return@post
            stopStream()
            if (!played) return@post fail("车机没有开始接收画面（$reason），请再试一次")
            logger.log("video stopped by car ($reason), waiting for it to come back")
            ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.ATTACHED) }
            s.close()
            try { listenRtsp() } catch (e: IOException) { logger.log("listen again failed: $e"); fail("和车机的画面连接断开了，请重新连接") }
        }
    }

    // --- 画面 ---

    /** 在 RTSP 线程上调用。 */
    private fun play(p: WfdPlay) {
        if (released) return
        played = true
        val from = local ?: return
        val t = chooseTarget(p)
        val send = p.rtpTcp?.let(::tcpSender) ?: udpSender(from, p)
        val withAudio = p.audioCodec == WfdFormats.AAC_48K_STEREO && audioRoute != AudioOutput.NATIVE_ONLY
        synchronized(streamLock) {
            streamer = TsRtpStreamer(send, audio = withAudio)
            waitingForKey = true
        }
        logger.log("play ${t.width}x${t.height}@${t.fps} ${t.bitrate}bps (${t.source}) over ${if (p.rtpTcp != null) "TCP" else "UDP"}, audio=$withAudio, touch=${p.uibc}")
        if (withAudio) startAudio()
        ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.STREAMING, wireless = WirelessPhase.IDLE, videoSize = t.width to t.height) }
        main.post { startVideo(t) }
    }

    private fun chooseTarget(p: WfdPlay): EncodeTarget {
        val fps = minOf(AppSettings.frameRateOverride(context) ?: 30, p.mode.fps)
        val native = WfdFormats.encodeTarget(p.mode, p.carDisplay, true)
        val custom = if (AppSettings.resolutionMode(context) == AppSettings.ResolutionMode.CUSTOM) AppSettings.customResolution(context) else null
        val wanted = custom?.let { (w, h) -> native.copy(width = w / 16 * 16, height = h / 16 * 16, source = "custom") } ?: native
        val chosen = if (encodable(wanted.width, wanted.height)) wanted else WfdFormats.encodeTarget(p.mode, null, false)
        val rate = AppSettings.bitrateOverrideKbps(context)?.times(1000) ?: WfdFormats.relayBitrate(chosen.width, chosen.height, fps).coerceAtLeast(4_000_000)
        return chosen.copy(fps = fps, bitrate = rate)
    }

    private fun encodable(w: Int, h: Int) = w > 0 && h > 0 && MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { c ->
        c.isEncoder && c.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } &&
            supports(c.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC), w, h)
    }

    private fun supports(c: MediaCodecInfo.CodecCapabilities, w: Int, h: Int) = c.videoCapabilities?.isSizeSupported(w, h) == true

    private fun startVideo(t: EncodeTarget) {
        if (released) return
        if (encoder != null && target == t) return refresh()
        encoder?.release()
        encoder = null
        synchronized(streamLock) { codecConfig = ByteArray(0); waitingForKey = true }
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
        val s: TsRtpStreamer
        val unit: ByteArray
        synchronized(streamLock) {
            if (isConfig) { codecConfig = data; return }
            s = streamer ?: return
            // 车机从关键帧开始解码，参数集要放在每个关键帧前面。
            if (waitingForKey && !isKey) { encoder?.requestKeyFrame(); return }
            waitingForKey = false
            unit = if (isKey) codecConfig + data else data
        }
        s.onAccessUnit(unit, System.nanoTime() / 1000, isKey)
        PerfStats.recordMirrorFrame(data.size)
    }

    private fun tcpSender(socket: Socket): (ByteArray) -> Unit {
        val out = socket.getOutputStream()
        var failed = false
        return { bytes ->
            if (!failed) try { out.write(TsRtpStreamer.tcpFrame(bytes)) } catch (e: IOException) {
                failed = true
                logger.log("video write failed: ${e.message}")
                // 关掉这一路 RTSP，走和车机主动停止画面一样的恢复流程。
                val s = rtsp
                if (s != null && !released) onRtspStopped(s, "write failed")
            }
        }
    }

    private fun udpSender(from: Inet4Address, p: WfdPlay): (ByteArray) -> Unit {
        val socket = DatagramSocket(null).apply { reuseAddress = true }
        try { socket.bind(InetSocketAddress(from, WfdSource.RTP_SERVER_PORT)) } catch (_: IOException) { socket.bind(InetSocketAddress(from, 0)) }
        synchronized(streamLock) { datagrams?.close(); datagrams = socket }
        val to = InetSocketAddress(p.sink, p.rtpPort)
        return { bytes -> try { socket.send(DatagramPacket(bytes, bytes.size, to)) } catch (_: IOException) { } }
    }

    private fun stopStream() {
        val pump: AacPump?
        synchronized(streamLock) {
            streamer = null
            datagrams?.close(); datagrams = null
            mixer = null
            pump = aac; aac = null
        }
        pump?.close()
    }

    // --- 声音 ---

    private fun startAudio() {
        val m = PcmMixer(muted = ::quiet)
        val pump = AacPump(m::read, { frame, pts -> synchronized(streamLock) { streamer }?.onAudioFrame(frame, pts) }, { logger.log("car audio stopped: $it") })
        try {
            pump.start()
            synchronized(streamLock) { mixer = m; aac = pump }
        } catch (e: Exception) {
            logger.log("car audio unavailable: $e")
            pump.close()
        }
    }

    override fun offerAudio(event: AudioEvent): Boolean {
        if (audioRoute == AudioOutput.NATIVE_ONLY) return true
        val m = synchronized(streamLock) { mixer } ?: return false
        m.offer(event)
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

    private fun onUibc(e: UibcEvent) {
        when (e) {
            is UibcEvent.Key -> main.post { onKey(e.action, e.keyCode) }
            is UibcEvent.Touch -> main.post { onTouch(e) }
        }
    }

    private fun onTouch(e: UibcEvent.Touch) {
        val t = target ?: return
        val touch = pointerEvent(e, pointers, t.width, t.height, calibration::apply) ?: return
        pointers = if (touch.action == 1 || touch.action == 3) emptyList()
            else touch.points.map { it.id }.filterIndexed { i, _ -> !(touch.action == 6 && i == touch.index) }
        if (touch.action == 0) logger.log("touch down car=(${e.pointers[0].x},${e.pointers[0].y}) frame=${e.width}x${e.height} canvas=(${touch.points[0].x.toInt()},${touch.points[0].y.toInt()})")
        display.touch(touch)
    }

    private fun onKeyMessage(body: ByteArray) {
        val parsed = CarKeys.parseCustomKeyEvent(body) ?: return
        main.post { onKey(parsed.first, parsed.second) }
    }

    private fun onKey(action: Int, code: Int) {
        val mapped = CarKeys.toAndroid(code)
        if (mapped != null && CarKeys.isMedia(mapped)) {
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

        /** 随机生成的六位编号，车机用它认出同一台手机；和手机硬件信息无关。 */
        fun clientId(context: Context): String {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return p.getString("id", null) ?: java.util.UUID.randomUUID().toString().replace("-", "").take(6).also { p.edit().putString("id", it).apply() }
        }

        /** 车机的动作码就是 Android 的动作码，有的带触点下标，有的不带；不带时和上一次按住的触点比对。 */
        internal fun pointerEvent(e: UibcEvent.Touch, held: List<Int>, width: Int, height: Int, calibrate: (Float, Float) -> Pair<Float, Float>): PointerEvent? {
            if (e.pointers.isEmpty() || width < 2 || height < 2) return null
            val action = e.action and 0xff
            if (action !in listOf(0, 1, 2, 3, 5, 6)) return null
            val ids = e.pointers.map { it.id }
            val index = when {
                action != 5 && action != 6 -> 0
                e.action shr 8 in 1 until ids.size -> e.action shr 8
                action == 5 -> ids.indexOfFirst { it !in held }.takeIf { it >= 0 } ?: ids.lastIndex
                else -> 0.takeIf { ids.size == 1 } ?: ids.lastIndex
            }
            val points = e.pointers.map { p ->
                val (x, y) = calibrate(p.x / (width - 1f), p.y / (height - 1f))
                PointerPos(p.id, x * (width - 1), y * (height - 1))
            }
            return PointerEvent(action, index, points)
        }
    }
}
