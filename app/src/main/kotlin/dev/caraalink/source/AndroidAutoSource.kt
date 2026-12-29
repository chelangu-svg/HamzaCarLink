package dev.caraalink.source

import android.os.Handler
import android.os.Looper
import dev.caraalink.aa.AaReconnectBus
import dev.caraalink.aa.AaServiceDiscovery
import dev.caraalink.aa.AaSessionProbe
import dev.caraalink.aa.AaVideoDecoder
import dev.caraalink.aa.AndroidAutoServer
import dev.caraalink.carlife.TouchAction
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.diagnostics.PerfStats
import dev.caraalink.link.CarScreenInfo
import dev.caraalink.settings.AppSettings
import dev.caraalink.video.CarStatus
import dev.caraalink.video.ScaleMode
import dev.caraalink.video.VideoLayer

enum class CarScreen { WAITING, STARTING, NOT_RESPONDING, CLOSED }

/**
 * AA-Bridge 原有的 Android Auto 来源。会话管理、看门狗和重连逻辑原样取自它的 CarSession，
 * 只是改成通过 [SourceHost] 输出。选其它来源时这里的代码完全不会运行。
 */
class AndroidAutoSource(private val host: SourceHost) : ProjectionSource {
    private val context = host.context
    @Volatile private var ended = false
    private val gone get() = ended || host.released
    @Volatile private var screen = CarScreen.STARTING
    /** 先于画面切换更新：onSurface(null) 要靠它分辨“退出”和“只是重建”。 */
    @Volatile private var showingAa = false
    private var aaDecoder: AaVideoDecoder? = null

    override fun start() = openAndroidAuto()

    override fun stop(handover: Boolean) {
        ended = true
        aaWatchdog.removeCallbacksAndMessages(null)
        pollThread?.interrupt()
        pollThread = null
        AndroidAutoServer.cancelNeedsTap(context)
        ConnectionStateHolder.update { it.copy(aaNotResponding = false) }
        AaReconnectBus.onVideoSettingsChanged = null
        // Closing an Android Auto connection mid-handshake wedges its server ("Already connected" later).
        if (!handover) AaSessionProbe.active?.stop()
        aaDecoder?.stop()
        aaDecoder = null
    }

    override fun onKey(key: CarKey): Boolean {
        closeAa()
        return true
    }

    /** The driver left Android Auto on purpose; stay on Closed until they tap to reopen. */
    private fun closeAa() {
        aaWatchdog.removeCallbacksAndMessages(null)
        AaSessionProbe.active?.stop()
        showScreen(CarScreen.CLOSED)
    }

    private fun showScreen(s: CarScreen) {
        screen = s
        showingAa = false
        val status = when (s) {
            CarScreen.STARTING -> CarStatus("正在启动 Android Auto…", busy = true)
            CarScreen.WAITING -> CarStatus("请在手机上启动 Android Auto",
                "打开 Android Auto 设置，点右上角 ⋮，选“启动车机服务器”（Start head unit server）。")
            CarScreen.NOT_RESPONDING -> CarStatus("Android Auto 没有响应",
                "打开 Android Auto 设置，点右上角 ⋮，先停止再启动车机服务器。")
            CarScreen.CLOSED -> CarStatus("Android Auto 已关闭", button = "打开 Android Auto") { openAndroidAuto() }
        }
        host.reportSource(status.title)
        host.showStatus(status)
    }

    // `active` is null between an old probe stopping and the new one starting on the thread
    // below, so two calls could race through; this flag closes that gap.
    @Volatile private var openingAa = false

    private fun openAndroidAuto() {
        if (gone) return
        if (AaSessionProbe.active != null) {
            showAaSurface()
            return
        }
        synchronized(this) {
            if (openingAa) {
                host.log("openAndroidAuto: already opening -- ignoring concurrent call")
                return
            }
            openingAa = true
        }
        // A retry keeps the restart steps up; Starting hid them while the server stayed stuck.
        if (!showingNotResponding()) showScreen(CarScreen.STARTING)
        host.log("openAndroidAuto: checking 127.0.0.1:5277 before starting")
        Thread({
            if (!AndroidAutoServer.isRunning()) {
                host.log("openAndroidAuto: server not listening -- waiting for the driver to start it")
                openingAa = false
                main.post {
                    if (gone) return@post
                    showScreen(CarScreen.WAITING)
                    AndroidAutoServer.notifyNeedsTap(context)
                    startServerPoll(SERVER_POLL_MS)
                }
                return@Thread
            }
            // Gearhead tears down the previous session for ~2s after an exit; don't race it.
            Thread.sleep(2000)
            if (!mayAutoOpenAa(gone, screen)) {
                host.log("openAndroidAuto: unplugged or closed while starting -- not opening")
                openingAa = false
                return@Thread
            }
            host.log("openAndroidAuto: starting AA session probe")
            val probe = AaSessionProbe(context)
            probe.onEstablished = { AndroidAutoServer.cancelNeedsTap(context) }
            probe.onGaveUp = { main.post { onAaNotResponding() } }
            probe.onAnswered = {
                ConnectionStateHolder.update { it.copy(aaNotResponding = false) }
                main.post { if (!gone && AaSessionProbe.active === probe) showAaSurface() }
            }
            probe.start()
            openingAa = false
        }, "AA-server-check").start()
    }

    private fun showingNotResponding() = !host.showingContent && screen == CarScreen.NOT_RESPONDING

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var pollThread: Thread? = null

    /** Server listening but every handshake failed: tell the driver, keep retrying. */
    private fun onAaNotResponding() {
        if (!mayAutoOpenAa(gone, screen)) return
        host.log("AA handshake retries used up -- server not responding")
        // Showing it again rebuilds the screen, a flicker on every retry.
        if (!showingNotResponding()) showScreen(CarScreen.NOT_RESPONDING)
        ConnectionStateHolder.update { it.copy(aaNotResponding = true) }
        AndroidAutoServer.notifyNeedsTap(context, notResponding = true)
        startServerPoll(NOT_RESPONDING_RETRY_MS)
    }

    /** While the car waits on the server, check it off the main thread and reopen Android Auto once it's up. */
    private fun startServerPoll(intervalMs: Long) {
        if (gone || pollThread?.isAlive == true) return
        pollThread = Thread({
            try {
                while (true) {
                    Thread.sleep(intervalMs)
                    val screen = this.screen
                    val waiting = screen == CarScreen.WAITING || screen == CarScreen.NOT_RESPONDING
                    if (showingAa || !waiting) return@Thread
                    if (AndroidAutoServer.shouldAutoOpen(screen, AndroidAutoServer.isRunning())) {
                        main.post {
                            if (!gone && !showingAa &&
                                AndroidAutoServer.shouldAutoOpen(screen, true)
                            ) openAndroidAuto()
                        }
                        return@Thread
                    }
                }
            } catch (_: InterruptedException) {
            }
        }, "AA-server-poll").also { it.isDaemon = true; it.start() }
    }

    /**
     * Auto-recovery for a frozen (not disconnected) AA session: the TCP
     * socket can stay open with no data ever arriving again (head unit
     * reboot on the AA side, a wedged gearhead service, etc.) without
     * throwing anything AaSessionProbe's own reconnect logic would catch --
     * that logic only fires on an actual socket/TLS error. This pings a
     * session whose video went quiet and, if [aaStalled] says it's dead while
     * the car is actually showing the AA screen, tears down and restarts the
     * whole session instead of leaving a dead picture up indefinitely.
     */
    private val aaWatchdog = Handler(Looper.getMainLooper())
    // Confirmed from a real log: when gearhead's own head-unit-server is
    // wedged/recovering, a fixed 10s stall timeout fires faster than it can
    // actually come back -- every restarted probe's FIRST attempt alone (TLS
    // handshake against an unresponsive peer) was eating most of that 10s,
    // so the watchdog kept killing and replacing the probe (always logging
    // "attempt 1/8", never getting to attempt 2) every ~10-15s for 42
    // straight seconds before one attempt happened to land. That's a worse,
    // self-inflicted version of "have to restart head unit server" -- back
    // off the stall threshold on each consecutive watchdog-triggered restart
    // instead of hammering it at the same fixed interval forever.
    private var watchdogRestartStreak = 0
    private var inactiveSince = 0L

    private val aaWatchdogTick = object : Runnable {
        override fun run() {
            val probe = AaSessionProbe.active
            if (showingAa) {
                if (probe == null) {
                    // Session ended on its own (AA's Exit sends SHUTDOWN_REQUEST); don't leave a frozen frame up.
                    host.log("AA watchdog: session ended on its own -- showing Closed")
                    watchdogRestartStreak = 0
                    showScreen(CarScreen.CLOSED)
                } else {
                    val staleMs = System.currentTimeMillis() - probe.lastVideoFrameAt
                    if (probe.isConnectionActive) inactiveSince = 0L
                    if (probe.hasReceivedVideo && !probe.isConnectionActive) {
                        // The probe owns reconnect backoff, but if it lasts this long the server is gone:
                        // fall back to the Waiting flow instead of leaving the last frame frozen.
                        val now = System.currentTimeMillis()
                        if (inactiveSince == 0L) inactiveSince = now
                        if (lostServer(connectionActive = false, inactiveForMs = now - inactiveSince)) {
                            host.log("AA watchdog: no connection for ${now - inactiveSince}ms -- server lost")
                            inactiveSince = 0L
                            probe.stop()
                            if (mayAutoOpenAa(gone, screen)) openAndroidAuto()
                            return
                        }
                        aaWatchdog.postDelayed(this, AA_WATCHDOG_CHECK_MS)
                        return
                    }
                    if (!probe.hasReceivedVideo) {
                        val startupMs = staleMs
                        if (startupMs > AA_WATCHDOG_STARTUP_MS) {
                            // The server accepts but never answers ("goes deaf"); say so instead of a black screen.
                            host.log("AA watchdog: no video after ${startupMs}ms startup grace -- not responding")
                            PerfStats.aaReconnects++
                            probe.stop()
                            onAaNotResponding()
                            return
                        }
                        aaWatchdog.postDelayed(this, AA_WATCHDOG_CHECK_MS)
                        return
                    }
                    val stallThreshold = (AA_WATCHDOG_STALL_MS * (1 shl watchdogRestartStreak.coerceAtMost(3)))
                        .coerceAtMost(AA_WATCHDOG_STALL_MAX_MS)
                    // Read before the ping goes out: its answer counts on the next tick.
                    val silentMs = System.currentTimeMillis() - probe.lastMessageAt
                    if (staleMs >= AA_WATCHDOG_CHECK_MS) probe.ping()
                    if (aaStalled(silentMs, staleMs, stallThreshold)) {
                        host.log("AA watchdog: no video frame in ${staleMs}ms, silent for ${silentMs}ms (threshold ${stallThreshold}ms, " +
                            "streak $watchdogRestartStreak) -- restarting session")
                        PerfStats.aaReconnects++
                        watchdogRestartStreak++
                        probe.stop()
                        if (mayAutoOpenAa(gone, screen)) openAndroidAuto()
                    } else if (staleMs < AA_WATCHDOG_CHECK_MS) {
                        // A frame actually arrived since the last tick -- the
                        // session is genuinely healthy again, not just early
                        // in its grace window. Reset the backoff.
                        watchdogRestartStreak = 0
                    }
                }
            }
            aaWatchdog.postDelayed(this, AA_WATCHDOG_CHECK_MS)
        }
    }

    private fun showAaSurface() {
        aaWatchdog.removeCallbacks(aaWatchdogTick)
        aaWatchdog.postDelayed(aaWatchdogTick, AA_WATCHDOG_CHECK_MS)
        // No mid-session resolution/DPI renegotiation exists in AA (confirmed,
        // see roadmap.md) -- the only way to apply a changed video setting is
        // a full reconnect, so arm the bus the settings screen signals through.
        AaReconnectBus.onVideoSettingsChanged = {
            host.log("AA video settings changed -- reconnecting session")
            // A tick before the reopen would take the stopped session for an exit and stay on Closed.
            aaWatchdog.removeCallbacks(aaWatchdogTick)
            AaSessionProbe.active?.stop()
            // A warm restart needs a moment for gearhead to tear down the old session.
            aaWatchdog.postDelayed({ if (mayAutoOpenAa(gone, screen)) openAndroidAuto() }, 1500)
        }
        val config = AaServiceDiscovery.configFromSettings(context)
        val fillMode = AppSettings.aaFillMode(context)
        host.log(
            "AA config: resolution=${config.resolution.width}x${config.resolution.height} " +
                "fps=${config.frameRate} density=${config.density} " +
                "widthMargin=${config.widthMargin} heightMargin=${config.heightMargin} " +
                "autoCrop=${AppSettings.aaAutoCrop(context)} fillMode=$fillMode " +
                "carScreen=${CarScreenInfo.width}x${CarScreenInfo.height}",
        )
        // A restart dismisses the old presentation while staying in AA; only a real exit
        // (showStatus sets mode away from AA first) should stop the probe in onSurface(null).
        val myProbe = AaSessionProbe.active
        showingAa = true
        host.reportSource("Android Auto 画面传输中")
        host.showVideo(VideoLayer(
            width = config.resolution.width,
            height = config.resolution.height,
            marginWidth = config.widthMargin,
            marginHeight = config.heightMargin,
            scale = if (fillMode == AppSettings.AaFillMode.FILL) ScaleMode.FILL else ScaleMode.FIT,
            // AA 的触摸通道按这个节奏上报，更密没有好处。
            moveIntervalMs = 30,
            loading = "正在启动 Android Auto…",
            onSurface = { surface ->
                if (surface != null) {
                    val dec = AaVideoDecoder(config.resolution.width, config.resolution.height)
                    dec.start(surface)
                    aaDecoder = dec
                    myProbe?.attachVideoSink { ts, nal -> aaDecoder?.feed(ts, nal) }
                } else {
                    // End the session for real when leaving AA, not on a restart's teardown.
                    if (!showingAa &&
                        AaSessionProbe.active === myProbe
                    ) {
                        myProbe?.stop()
                    }
                    aaDecoder?.stop()
                    aaDecoder = null
                }
            },
            onTouch = { action, points, index ->
                val code = when (action) {
                    TouchAction.DOWN, TouchAction.POINTER_DOWN -> 0
                    TouchAction.UP, TouchAction.POINTER_UP -> 1
                    TouchAction.MOVE -> 2
                    TouchAction.CANCEL -> null
                }
                if (code != null) AaSessionProbe.active?.sendTouch(points.map { Triple(it.x, it.y, it.id) }, index, code)
            },
        ))
    }

    companion object {
        private const val AA_WATCHDOG_CHECK_MS = 5_000L
        private const val AA_WATCHDOG_STALL_MS = 10_000L
        private const val AA_WATCHDOG_STARTUP_MS = 60_000L
        private const val AA_WATCHDOG_STALL_MAX_MS = 60_000L
        private const val AA_VIDEO_STALL_MS = 90_000L
        private const val SERVER_POLL_MS = 2_000L
        private const val NOT_RESPONDING_RETRY_MS = 5_000L
        private const val LOST_SERVER_MS = 30_000L

        /** Automatic reopens (restarts, retries, polls) must not undo an unplug or a deliberate exit. */
        internal fun mayAutoOpenAa(released: Boolean, screen: CarScreen): Boolean =
            !released && screen != CarScreen.CLOSED

        /** A still screen is fine while Android Auto answers pings; its clock still redraws every minute. */
        internal fun aaStalled(silentMs: Long, videoStaleMs: Long, silentLimitMs: Long): Boolean =
            silentMs > silentLimitMs || videoStaleMs > AA_VIDEO_STALL_MS

        /** Reconnect backoff that long means Android Auto's server is gone, not just restarting. */
        internal fun lostServer(connectionActive: Boolean, inactiveForMs: Long): Boolean =
            !connectionActive && inactiveForMs >= LOST_SERVER_MS

        // AA's head unit server never answers again after a connection we close, so probe by bind, not connect.
        internal fun isListening(port: Int): Boolean = runCatching {
            java.net.ServerSocket(port, 1, java.net.InetAddress.getByName("127.0.0.1")).close()
            false
        }.getOrElse { it is java.net.BindException }
    }
}
