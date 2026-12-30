package dev.caraalink.source

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.SystemClock
import android.view.Surface
import dev.caraalink.aa.AaVideoDecoder
import dev.caraalink.carlife.AccessUnit
import dev.caraalink.carlife.AudioEvent
import dev.caraalink.carlife.CarLifeClient
import dev.caraalink.carlife.CarLifeListener
import dev.caraalink.carlife.CarLifeState
import dev.caraalink.carlife.HeadUnitIdentity
import dev.caraalink.carlife.VideoRequest
import dev.caraalink.settings.AppSettings
import dev.caraalink.video.CarStatus
import dev.caraalink.video.VideoLayer
import java.util.concurrent.Executors

/**
 * 原生车联来源：连接手机自带车联应用的本机服务，拿到它自己渲染、自己编码的画面。
 * 不录屏、不镜像，手机屏幕可以继续做别的事。
 */
class CarLifeSource(private val host: SourceHost, private val app: CarLifeApp) : ProjectionSource, CarLifeListener {
    private val context = host.context
    private val launcher = Executors.newSingleThreadExecutor { Thread(it, "carlife-launch").apply { isDaemon = true } }
    private val audio = CarLifeAudioPlayer(context, host::log)
    @Volatile private var client: CarLifeClient? = null
    private var requested: VideoRequest? = null
    @Volatile private var stopped = false
    @Volatile private var paused = false

    private val decoderLock = Any()
    private var decoder: AaVideoDecoder? = null
    private var surface: Surface? = null
    private var size: VideoRequest? = null
    @Volatile private var needKey = true
    @Volatile private var passthroughLogged = false

    override fun start() {
        val state = CarLifeLauncher.check(context, app)
        host.log("${app.label} version=${CarLifeLauncher.version(context, app)} state=$state")
        if (state != CarLifeLauncher.Availability.READY) {
            host.reportSource(state.note(app))
            host.showStatus(CarStatus("无法启动 ${app.label}", state.note(app)))
            return
        }
        host.showStatus(if (app.guided) guide() else CarStatus("正在启动 ${app.label}…", busy = true))
        host.reportSource("正在启动 ${app.label}")
        launch()
        connect()
    }

    private fun guide() = CarStatus("请在手机上点“开始连接”", app.guide.orEmpty(), button = "重新打开 ${app.label}") { launch() }

    private fun launch() = runCatching {
        launcher.execute { if (!stopped) CarLifeLauncher.open(context, app, host::log) }
    }

    private fun connect() {
        val c = host.canvas
        val (w, h) = sourceSize(c.width, c.height, AppSettings.sourceShortEdge(context))
        val request = VideoRequest(w, h, c.fps)
        requested = request
        client = CarLifeClient(this, request, identity(), log = { host.log("carlife: $it") }, probe = app.guided).also { it.start() }
    }

    override fun onCanvasChanged() {
        val c = host.canvas
        val (w, h) = sourceSize(c.width, c.height, AppSettings.sourceShortEdge(context))
        if (stopped || client == null || requested == VideoRequest(w, h, c.fps)) return
        host.log("canvas changed to ${w}x$h@${c.fps} -- reconnecting ${app.label}")
        val old = client
        launcher.execute { old?.stop(); if (!stopped) connect() }
    }

    override fun stop(handover: Boolean) {
        stopped = true
        CarLifeLauncher.cancelPrompt(context)
        // 关闭连接要等工作线程退出，不能卡住主线程。
        Thread({ client?.stop(); audio.release() }, "carlife-stop").start()
        launcher.shutdownNow()
        synchronized(decoderLock) { decoder?.stop(); decoder = null; surface = null }
    }

    override fun onKey(key: CarKey): Boolean {
        if (key != CarKey.BACK || paused) return false
        client?.key(KEY_BACK)
        return true
    }

    override fun requestKeyFrame() { client?.requestKeyFrame() }

    // --- CarLifeListener ---

    override fun onState(state: CarLifeState, detail: String?) {
        if (stopped) return
        host.reportSource(when (state) {
            CarLifeState.IDLE -> "${app.label} 未连接"
            CarLifeState.WAITING_LISTENER -> "等待 ${app.label} 就绪" + (detail?.let { "（$it）" } ?: "")
            CarLifeState.HANDSHAKING -> "正在与 ${app.label} 握手"
            CarLifeState.WAITING_VIDEO -> "${app.label} 已连接，等待画面"
            CarLifeState.STREAMING -> "${app.label} 画面传输中"
        })
    }

    override fun onListenerMissing(waitedMs: Long) {
        if (stopped) return
        if (app.guided) {
            // 用户可能正在那一页上操作，不能自动把入口再弹一次。
            host.log("${app.label} not listening after ${waitedMs}ms -- waiting for the user")
            if (!paused) host.showStatus(guide())
            return
        }
        host.log("${app.label} not listening after ${waitedMs}ms -- opening the entry again")
        if (!paused) host.showStatus(CarStatus(
            "${app.label} 还没有响应",
            "请在手机上打开 ${app.label}，确认 CarLife 插件已安装并完成首次授权。",
            button = "重新启动 ${app.label}",
        ) { launch() })
        launch()
    }

    override fun onSource(width: Int, height: Int, fps: Int) {
        host.log("${app.label} picture ${width}x$height@$fps")
        val s = VideoRequest(width, height, fps)
        synchronized(decoderLock) { size = s; needKey = true }
        passthroughLogged = false
        if (!paused) showVideo(s)
    }

    private fun showVideo(s: VideoRequest) = host.showVideo(VideoLayer(
        width = s.width,
        height = s.height,
        scale = AppSettings.scaleMode(context),
        moveIntervalMs = 12,
        loading = "正在载入 ${app.label}…",
        onSurface = ::onSurface,
        onTouch = { action, points, index -> client?.touch(action, points, index) },
    ))

    private fun onSurface(s: Surface?) {
        synchronized(decoderLock) {
            surface = s
            decoder?.stop()
            decoder = null
            if (s != null && !stopped) startDecoder(s)
        }
        if (s != null) client?.requestKeyFrame()
    }

    /** 调用方持有 [decoderLock]。 */
    private fun startDecoder(s: Surface) {
        val v = size ?: return
        needKey = true
        val d = AaVideoDecoder(v.width, v.height) { e ->
            host.log("decoder error: $e -- restarting")
            launcher.runCatching { execute { restartDecoder() } }
        }
        runCatching { d.start(s) }.onSuccess { decoder = d }.onFailure { host.log("decoder start failed: $it") }
    }

    private fun restartDecoder() {
        synchronized(decoderLock) {
            decoder?.stop(); decoder = null
            surface?.takeIf { it.isValid && !stopped }?.let(::startDecoder)
        }
        client?.requestKeyFrame()
    }

    override fun onVideo(unit: AccessUnit) {
        if (stopped || paused) return
        val s = size ?: return
        // 画面层就绪后才能接收触摸。直通不经过这一层，也要等它，否则车机先有画面却点不动。
        synchronized(decoderLock) {
            if (surface == null) return
            if (needKey && !unit.isKey) { client?.requestKeyFrame(); return }
        }
        if (host.offerEncoded(unit.data, unit.isKey, s.width, s.height)) {
            needKey = false
            if (!passthroughLogged) { passthroughLogged = true; host.log("passthrough: forwarding ${app.label} H.264 without re-encoding") }
            return
        }
        synchronized(decoderLock) {
            val d = decoder ?: return
            if (needKey) {
                if (!unit.isKey) { client?.requestKeyFrame(); return }
                needKey = false
            }
            // 丢了一帧后面的 P 帧都会花屏，等下一个关键帧再继续。
            if (!d.feed(SystemClock.elapsedRealtimeNanos() / 1000, unit.data)) {
                needKey = true
                client?.requestKeyFrame()
            }
        }
    }

    override fun onAudio(event: AudioEvent) { if (!stopped && !host.offerAudio(event)) audio.onEvent(event) }

    override fun onGoToDesktop() {
        host.log("${app.label}: driver chose to go back to the car")
        paused = true
        client?.releaseTouch()
        host.showStatus(CarStatus("${app.label} 已收起", "音乐和导航声音不受影响。", button = "返回 ${app.label}") {
            paused = false
            needKey = true
            synchronized(decoderLock) { size }?.let(::showVideo)
        })
    }

    override fun onRoundEnded(reason: String) {
        audio.flush()
        synchronized(decoderLock) { size = null; needKey = true }
        if (stopped) return
        paused = false
        host.showStatus(CarStatus("正在重新连接 ${app.label}…", reason, busy = true))
    }

    /** 协议要求车机报蓝牙地址。已连着车载蓝牙就报真实的，否则用占位地址。 */
    private fun identity(): HeadUnitIdentity {
        val base = HeadUnitIdentity()
        val car = runCatching {
            context.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        }.getOrNull() ?: return base
        val mac = car.address.uppercase().takeIf { Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}").matches(it) && it != "00:00:00:00:00:00" && it != "02:00:00:00:00:00" }
        return base.copy(
            btAddress = mac ?: base.btAddress,
            btName = car.productName?.toString()?.takeIf { it.isNotBlank() } ?: base.btName,
        )
    }

    companion object {
        private const val KEY_BACK = 14

        /** 按车机比例算来源画布；[shortEdge] 为 0 表示与车机同尺寸，否则把短边限制到这个值。 */
        internal fun sourceSize(width: Int, height: Int, shortEdge: Int): Pair<Int, Int> {
            val short = minOf(width, height)
            if (shortEdge <= 0 || short <= shortEdge) return width to height
            fun scale(v: Int) = (v.toLong() * shortEdge / short).toInt() and 1.inv()
            return scale(width) to scale(height)
        }
    }
}
