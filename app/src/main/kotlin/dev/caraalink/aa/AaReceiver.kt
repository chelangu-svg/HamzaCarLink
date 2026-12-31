package dev.caraalink.aa

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import dev.caraalink.androidauto.SystemTls
import dev.caraalink.diagnostics.DiagnosticLogger

/** Rust 按名字和参数调用这些方法，都在 Rust 的线程上，改名时两边要一起改。 */
interface ReceiverCallbacks {
    fun log(line: String)
    /** 新的一次连接，换一个 TLS 会话。 */
    fun renew()
    /** 见 [SystemTls.step]；失败时返回 null。 */
    fun tls(step: Int, data: ByteArray): ByteArray?
    fun answered()
    /** 连上了，返回 [AaLayout.wish]。 */
    fun established(): IntArray
    fun video(micros: Long, data: ByteArray)
    /** [codec] 为真时是 AAC 参数，空的表示连接断了、停止播放。 */
    fun audio(codec: Boolean, data: ByteArray)
    fun mic(open: Boolean)
    /** 手机最近的纬度和经度，决定日夜模式。 */
    fun place(): DoubleArray?
    fun ended(gaveUp: Boolean)
}

/**
 * 接收手机上 Android Auto 的画面和声音，自己当车机。协议、线程和重连都在 Rust 里（rust/src/receiver），
 * 这里只接安卓的部分：TLS、播放、麦克风和位置。改写自 AA-Bridge 的 AaSessionProbe。
 */
class AaReceiver(
    private val context: Context,
    private val port: Int = AndroidAutoServer.PORT,
    private val versionTimeoutMs: Int = 5_000,
    private val retryMs: Int = 2_000,
) : ReceiverCallbacks {
    /** 每次连上时。 */
    @Volatile var onEstablished: (() -> Unit)? = null
    /** 始终没有连上，不再重试；自己调用 [stop] 时不会来。 */
    @Volatile var onGaveUp: (() -> Unit)? = null
    /** 服务器第一次有回应。 */
    @Volatile var onAnswered: (() -> Unit)? = null
    @Volatile private var videoSink: ((Long, ByteArray) -> Unit)? = null

    private val logger = DiagnosticLogger(context, "aa-session")
    @Volatile private var id = 0L
    @Volatile private var tls: SystemTls? = null
    private var mic: AaMicCapture? = null
    private var player: AaAudioPlayer? = null

    class Status(val videoSilentMs: Long, val silentMs: Long, val connected: Boolean, val seenVideo: Boolean)

    fun status(): Status = ReceiverNative.status(id).let { Status(it[0], it[1], it[2] != 0L, it[3] != 0L) }

    @Synchronized
    fun start() {
        if (id != 0L) return
        active = this
        id = ReceiverNative.open(this, port, versionTimeoutMs, retryMs)
    }

    /** 立即返回；向手机道别和断开在后台进行。 */
    fun stop() {
        if (active === this) active = null
        ReceiverNative.stop(id)
    }

    /** 换了解码器，先补发编码参数和最近的关键帧。 */
    fun attachVideoSink(sink: (Long, ByteArray) -> Unit) {
        videoSink = sink
        ReceiverNative.replay(id)
    }

    /** 0 按下 1 抬起 2 移动；[points] 每个触点三个数：x、y、编号。 */
    fun sendTouch(points: IntArray, index: Int, action: Int) = ReceiverNative.touch(id, points, index, action)
    fun ping() = ReceiverNative.ping(id)

    override fun log(line: String) = logger.log(line)
    override fun renew() { tls = null; tls = SystemTls(AaIdentity.load(context), client = true) }
    override fun tls(step: Int, data: ByteArray): ByteArray? =
        runCatching { tls!!.step(step, data) }.onFailure { logger.log("TLS step $step failed: $it") }.getOrNull()
    override fun answered() { onAnswered?.invoke() }
    override fun established(): IntArray {
        runCatching { onEstablished?.invoke() }
        return AaLayout.wish(context)
    }
    override fun video(micros: Long, data: ByteArray) { videoSink?.invoke(micros, data) }

    override fun audio(codec: Boolean, data: ByteArray) {
        when {
            codec && data.isEmpty() -> { player?.stop(); player = null }
            codec -> (player ?: AaAudioPlayer(context, sampleRate = 48_000, channelCount = 2).also { player = it }).setCodecConfig(data)
            else -> player?.feed(data)
        }
    }

    override fun mic(open: Boolean) {
        mic?.stop()
        mic = if (open) AaMicCapture(context) { ReceiverNative.mic(id, it) }.also { it.start() } else null
    }

    override fun place(): DoubleArray? {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
        val lm = context.getSystemService(LocationManager::class.java)
        return try {
            lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }?.let { doubleArrayOf(it.latitude, it.longitude) }
        } catch (e: SecurityException) { null }
    }

    override fun ended(gaveUp: Boolean) {
        if (gaveUp) runCatching { onGaveUp?.invoke() }
        if (active === this) active = null
        // start() 里的赋值可能还没完成，等它放开锁再取编号。
        ReceiverNative.release(synchronized(this) { id })
    }

    companion object {
        /** 正在使用的接收端。 */
        @Volatile var active: AaReceiver? = null
            private set
    }
}

internal object ReceiverNative {
    init { System.loadLibrary("hamza_core") }

    @JvmStatic external fun open(events: ReceiverCallbacks, port: Int, versionMs: Int, retryMs: Int): Long
    @JvmStatic external fun stop(id: Long)
    @JvmStatic external fun release(id: Long)
    @JvmStatic external fun replay(id: Long)
    @JvmStatic external fun ping(id: Long)
    @JvmStatic external fun mic(id: Long, pcm: ByteArray)
    @JvmStatic external fun touch(id: Long, points: IntArray, index: Int, action: Int)
    @JvmStatic external fun status(id: Long): LongArray
    @JvmStatic external fun layout(wish: IntArray): IntArray
}
