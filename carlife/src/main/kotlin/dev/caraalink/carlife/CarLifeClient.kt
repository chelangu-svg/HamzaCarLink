/*
 * CarLife 本机接入（车机侧角色）的 Kotlin 接口，实现在 rust/src/carlife。
 * 协议事实来自 HyperCar（https://github.com/fw867/hypercar，GPL-3.0）。
 * SPDX-License-Identifier: GPL-3.0-only
 */
package dev.caraalink.carlife

/** 手机端车联服务在 127.0.0.1 上监听的七个端口，顺序就是拨号顺序。 */
data class CarLifePorts(
    val cmd: Int = 7240,
    val video: Int = 8240,
    val media: Int = 9240,
    val tts: Int = 9241,
    val vr: Int = 9242,
    val ctrl: Int = 9340,
    val data: Int = 9440,
) {
    val all get() = listOf(cmd, video, media, tts, vr, ctrl, data)
}

/** 我们以车机身份报给手机的信息。蓝牙地址和名称是协议必填字段。 */
data class HeadUnitIdentity(
    val manufacturer: String = "HamzaCarLink",
    val model: String = "HamzaCarLink HU",
    val btAddress: String = "00:11:22:33:44:55",
    val btName: String = "HamzaCarLink",
)

data class VideoRequest(val width: Int, val height: Int, val fps: Int)

/** 一帧完整画面（Annex-B）。[isKey] 的帧必定自带 SPS/PPS，可以直接拿去初始化解码器。 */
class AccessUnit(val data: ByteArray, val isKey: Boolean)

data class TouchPoint(val id: Int, val x: Int, val y: Int)

enum class TouchAction { DOWN, POINTER_DOWN, MOVE, POINTER_UP, UP, CANCEL }

enum class CarLifeState {
    IDLE,
    /** 手机车联的本机服务还没监听，通常是入口没启动或车联功能没开。 */
    WAITING_LISTENER,
    HANDSHAKING,
    WAITING_VIDEO,
    STREAMING,
}

enum class AudioLane { MEDIA, TTS, VR }

sealed interface AudioEvent {
    val lane: AudioLane
    data class Init(override val lane: AudioLane, val rate: Int, val channels: Int) : AudioEvent
    class Data(override val lane: AudioLane, val pcm: ByteArray) : AudioEvent
    data class Stop(override val lane: AudioLane) : AudioEvent
    data class Pause(override val lane: AudioLane) : AudioEvent
    data class Resume(override val lane: AudioLane) : AudioEvent
}

/** 回调都在客户端自己的线程上，实现方不要在里面做耗时操作。 */
interface CarLifeListener {
    fun onState(state: CarLifeState, detail: String?) {}
    /** 手机车联实际采用的画面尺寸，触摸坐标也以它为准。 */
    fun onSource(width: Int, height: Int, fps: Int) {}
    fun onVideo(unit: AccessUnit) {}
    fun onAudio(event: AudioEvent) {}
    /** 本机端口持续无人监听，该重新打开车联入口了。每隔一段时间会再次回调。 */
    fun onListenerMissing(waitedMs: Long) {}
    /** 用户在车联界面里点了“返回车机”。 */
    fun onGoToDesktop() {}
    /** 一轮连接结束，解码器和播放器应当清空旧数据。 */
    fun onRoundEnded(reason: String) {}
}

data class CarLifeTiming(
    val connectTimeoutMs: Int = 3_000,
    /** 命令端口先开、其它端口稍晚，持有命令连接等这么久。 */
    val siblingWaitMs: Long = 1_500,
    val fastRetryMs: Long = 100,
    val fastRetryWindowMs: Long = 2_000,
    val slowRetryMs: Long = 1_000,
    val listenerMissingMs: Long = 7_000,
    val listenerMissingRepeatMs: Long = 15_000,
    val handshakeMs: Long = 8_000,
    val authenticatedHandshakeMs: Long = 30_000,
    val firstPictureResetMs: Long = 2_000,
    val firstPictureMs: Long = 8_000,
    val heartbeatMs: Long = 1_000,
    val resetThrottleMs: Long = 1_000,
    /** 画面停下这么久后，把压在手里的最后一帧放出去。 */
    val idleFlushMs: Long = 40,
) {
    /** 顺序与 rust/src/bridge.rs 一致。 */
    internal fun toArray() = longArrayOf(
        connectTimeoutMs.toLong(), siblingWaitMs, fastRetryMs, fastRetryWindowMs, slowRetryMs, listenerMissingMs, listenerMissingRepeatMs,
        handshakeMs, authenticatedHandshakeMs, firstPictureResetMs, firstPictureMs, heartbeatMs, resetThrottleMs, idleFlushMs,
    )
}

/**
 * 以车机身份连接手机自带的车联服务，取得原生车联画面和声音，并回传触摸。
 * 网络、握手、加密和分帧都在 Rust 里，这里只转发。
 */
class CarLifeClient(
    private val listener: CarLifeListener,
    request: VideoRequest,
    identity: HeadUnitIdentity = HeadUnitIdentity(),
    ports: CarLifePorts = CarLifePorts(),
    host: String = "127.0.0.1",
    timing: CarLifeTiming = CarLifeTiming(),
    /**
     * 对方是哪一版 CarLife 不确定（小米、OPPO 之外的系统组件）：自动试版本，并且只要求命令通道先通，
     * 其余通道可能要等协商完才开放。
     */
    probe: Boolean = false,
    private val log: (String) -> Unit = {},
) {
    @Volatile var state = CarLifeState.IDLE
        private set

    private val id = CarLifeNative.create(
        Events(), intArrayOf(request.width, request.height, request.fps), ports.all.toIntArray(),
        identity.run { arrayOf(manufacturer, model, btAddress, btName, host) }, timing.toArray(), probe,
    )

    fun start() = CarLifeNative.start(id)

    /** 可重复调用。返回后不会再有新的连接，之后的调用都不起作用。 */
    fun stop() = CarLifeNative.stop(id)

    fun requestKeyFrame() = CarLifeNative.keyFrame(id)
    fun touch(action: TouchAction, points: List<TouchPoint>, index: Int = 0) =
        CarLifeNative.touch(id, action.ordinal, points.flatMap { listOf(it.id, it.x, it.y) }.toIntArray(), index)
    fun releaseTouch() = CarLifeNative.releaseTouch(id)
    fun key(code: Int) = CarLifeNative.key(id, code)

    /** Rust 按名字调用这些方法，改名时两边要一起改。 */
    private inner class Events : CarLifeCallbacks {
        override fun state(value: Int, detail: String?) { state = CarLifeState.entries[value]; listener.onState(state, detail) }
        override fun source(width: Int, height: Int, fps: Int) = listener.onSource(width, height, fps)
        override fun video(data: ByteArray, key: Boolean) = listener.onVideo(AccessUnit(data, key))
        override fun audio(lane: Int, kind: Int, rate: Int, channels: Int, data: ByteArray?) {
            val from = AudioLane.entries[lane]
            listener.onAudio(when (kind) {
                0 -> AudioEvent.Init(from, rate, channels)
                1 -> AudioEvent.Data(from, data ?: return)
                2 -> AudioEvent.Stop(from)
                3 -> AudioEvent.Pause(from)
                else -> AudioEvent.Resume(from)
            })
        }
        override fun listenerMissing(waitedMs: Long) = listener.onListenerMissing(waitedMs)
        override fun goToDesktop() = listener.onGoToDesktop()
        override fun roundEnded(reason: String) = listener.onRoundEnded(reason)
        override fun log(line: String) = this@CarLifeClient.log.invoke(line)
    }
}

internal interface CarLifeCallbacks {
    fun state(value: Int, detail: String?)
    fun source(width: Int, height: Int, fps: Int)
    fun video(data: ByteArray, key: Boolean)
    fun audio(lane: Int, kind: Int, rate: Int, channels: Int, data: ByteArray?)
    fun listenerMissing(waitedMs: Long)
    fun goToDesktop()
    fun roundEnded(reason: String)
    fun log(line: String)
}

internal object CarLifeNative {
    init { System.loadLibrary("hamza_core") }

    @JvmStatic external fun create(events: CarLifeCallbacks, video: IntArray, ports: IntArray, texts: Array<String>, timing: LongArray, probe: Boolean): Long
    @JvmStatic external fun start(id: Long)
    @JvmStatic external fun stop(id: Long)
    @JvmStatic external fun keyFrame(id: Long)
    @JvmStatic external fun touch(id: Long, action: Int, points: IntArray, index: Int)
    @JvmStatic external fun releaseTouch(id: Long)
    @JvmStatic external fun key(id: Long, code: Int)
}
