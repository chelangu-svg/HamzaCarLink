/*
 * CarLife 4.1 本机接入（车机侧角色）。
 * 协议事实与状态机移植自 HyperCar（https://github.com/fw867/hypercar，GPL-3.0），用 Kotlin 重新实现。
 * SPDX-License-Identifier: GPL-3.0-only
 */
package dev.caraalink.carlife

import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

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
)

/**
 * 以车机身份连接手机自带的车联服务，取得原生车联画面和声音，并回传触摸。
 * 七个连接同生共死：任何一个断开就整轮重来，不混用两轮的密钥、参数集或半帧数据。
 */
class CarLifeClient(
    private val listener: CarLifeListener,
    private val request: VideoRequest,
    private val identity: HeadUnitIdentity = HeadUnitIdentity(),
    private val ports: CarLifePorts = CarLifePorts(),
    private val host: String = "127.0.0.1",
    private val timing: CarLifeTiming = CarLifeTiming(),
    /**
     * 对方是哪一版 CarLife 不确定（小米、OPPO 之外的系统组件）：自动试版本，并且只要求命令通道先通，
     * 其余通道可能要等协商完才开放。
     */
    private val probe: Boolean = false,
    private val log: (String) -> Unit = {},
) {
    @Volatile private var stopped = false
    @Volatile private var round: Round? = null
    private var supervisor: Thread? = null
    @Volatile var state = CarLifeState.IDLE
        private set

    @Synchronized
    fun start() {
        if (supervisor != null || stopped) return
        supervisor = Thread(::supervise, "carlife-supervisor").apply { isDaemon = true; start() }
    }

    /** 可重复调用。返回后不会再有新的连接。 */
    fun stop() {
        stopped = true
        round?.end("已停止")
        val t = synchronized(this) { supervisor }
        t?.interrupt()
        if (t != null && t !== Thread.currentThread()) runCatching { t.join(2_000) }
        setState(CarLifeState.IDLE, null)
    }

    fun requestKeyFrame() { round?.requestKeyFrame() }
    fun touch(action: TouchAction, points: List<TouchPoint>, index: Int = 0) { round?.touch(action, points, index) }
    fun releaseTouch() { round?.releaseTouch() }
    fun key(code: Int) { round?.key(code) }

    private fun setState(s: CarLifeState, detail: String?) {
        if (state == s && detail == null) return
        state = s
        runCatching { listener.onState(s, detail) }
    }

    private fun supervise() {
        var number = 0
        var waitingSince = now()
        var nextMissingAt = timing.listenerMissingMs
        var throttle = 0L
        val picker = DialectPicker(probe)
        while (!stopped) {
            val sockets = try {
                dialAll()
            } catch (e: IOException) {
                val waited = now() - waitingSince
                setState(CarLifeState.WAITING_LISTENER, null)
                if (now() >= throttle) {
                    throttle = now() + 5_000
                    log("waiting for car service: ${e.message} (${waited}ms)")
                }
                if (waited >= nextMissingAt && !stopped) {
                    nextMissingAt = waited + timing.listenerMissingRepeatMs
                    runCatching { listener.onListenerMissing(waited) }
                }
                if (!pause(if (waited < timing.fastRetryWindowMs) timing.fastRetryMs else timing.slowRetryMs)) return
                continue
            }
            number++
            log("round #$number: ${sockets.size} channels connected, trying CarLife ${picker.current.major}.${picker.current.minor}")
            setState(CarLifeState.HANDSHAKING, null)
            val r = Round(sockets, picker.current)
            round = r
            if (stopped) r.end("已停止")
            val reason = r.run()
            round = null
            picker.ended(r.outcome())
            log("round #$number ended: $reason")
            runCatching { listener.onRoundEnded(reason) }
            if (stopped) return
            setState(CarLifeState.WAITING_LISTENER, reason)
            waitingSince = now()
            nextMissingAt = timing.listenerMissingMs
            if (!pause(timing.slowRetryMs)) return
        }
    }

    private fun pause(ms: Long): Boolean = try { Thread.sleep(ms); !stopped } catch (_: InterruptedException) { !stopped }

    /** 只有七个端口都通了才算数；失败时已连上的全部关闭。 */
    private fun dialAll(): List<Socket> {
        val open = ArrayList<Socket>()
        try {
            var deadline = 0L
            for (port in if (probe) ports.all.take(1) else ports.all) {
                while (true) {
                    if (stopped) throw IOException("stopped")
                    try {
                        open += dial(port)
                        if (open.size == 1) deadline = now() + timing.siblingWaitMs
                        break
                    } catch (e: ConnectException) {
                        if (open.isEmpty() || now() >= deadline) throw IOException("port $port: ${e.message}", e)
                        Thread.sleep(50)
                    }
                }
            }
            return open
        } catch (e: Exception) {
            open.forEach { runCatching { it.close() } }
            throw e as? IOException ?: IOException("dial interrupted", e)
        }
    }

    private fun dial(port: Int): Socket {
        val s = Socket()
        try {
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), timing.connectTimeoutMs)
            return s
        } catch (e: IOException) {
            runCatching { s.close() }
            throw e
        }
    }

    private fun now() = System.nanoTime() / 1_000_000

    private inner class Round(connected: List<Socket>, private val dialect: Dialect) {
        private val sockets = connected.toMutableList()
        private val cmd = connected[0]
        private val handshake = Handshake(identity, request, log, dialect = dialect)
        private val finished = CountDownLatch(1)
        private val reason = AtomicReference<String>()
        private val startedAt = now()

        private val cmdLock = Any()
        private val resetLock = Any()
        private var lastReset = 0L
        @Volatile private var videoStartAt = 0L
        @Volatile private var sawKey = false

        private val assembler = VideoAssembler(
            onSize = { w, h -> log("video SPS ${w}x$h") },
            onUnit = ::onUnit,
        )
        @Volatile private var lastVideoAt = 0L
        @Volatile private var videoSocket: Socket? = null

        private val gesture = TouchGesture()
        private val ctrlQueue = LinkedBlockingDeque<Frame>()

        fun outcome() = DialectPicker.Round(sawKey, handshake.sawAuthentication, handshake.versionRejected, !handshake.started)

        /** 取得一个通道：已经连好就直接用；试探模式下等对方开放端口。 */
        private fun channel(index: Int): Socket {
            synchronized(sockets) { if (!probe) return sockets[index] }
            while (true) {
                try {
                    val s = dial(ports.all[index])
                    synchronized(sockets) {
                        if (finished.count == 0L) { runCatching { s.close() }; throw InterruptedException() }
                        sockets += s
                    }
                    return s
                } catch (e: IOException) {
                    if (finished.await(200, TimeUnit.MILLISECONDS)) throw InterruptedException()
                }
            }
        }

        /** 声音和数据通道在试探模式下可有可无，断了就重连，不影响画面。 */
        private fun spare(index: Int, body: (Socket) -> Unit) {
            while (true) {
                try { body(channel(index)) } catch (e: IOException) { if (!probe) throw e }
                if (!probe) return
                if (finished.await(500, TimeUnit.MILLISECONDS)) return
            }
        }

        /** 明文协议没有密钥；加密协议在密钥到位之前的内容不可用。 */
        private fun unseal(body: ByteArray): ByteArray? = handshake.cipher?.decrypt(body) ?: body.takeIf { dialect.plain }
        private fun seal(body: ByteArray): ByteArray? = handshake.cipher?.encrypt(body) ?: body.takeIf { dialect.plain }

        fun run(): String {
            val threads = listOf(
                worker("cmd", ::cmdLoop),
                worker("video") { channel(1).let { videoSocket = it; videoLoop(it) } },
                worker("media") { spare(2) { audioLoop(it, AudioLane.MEDIA) } },
                worker("tts") { spare(3) { audioLoop(it, AudioLane.TTS) } },
                worker("vr") { spare(4) { audioLoop(it, AudioLane.VR) } },
                worker("ctrl") { channel(5).let { ctrl -> worker("ctrl-in") { drain(ctrl) }; ctrlLoop(ctrl) } },
                worker("data") { spare(6, ::drain) },
                worker("tick", ::tickLoop),
            )
            while (true) {
                try { finished.await(); break } catch (_: InterruptedException) { if (stopped) end("已停止") }
            }
            synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
            threads.forEach { it.interrupt() }
            // 等旧线程全部退出再开新一轮，旧数据才不会混进来。
            val until = now() + 1_000
            for (t in threads) {
                val left = until - now()
                if (left > 0) runCatching { t.join(left) }
            }
            return reason.get() ?: "连接结束"
        }

        fun end(why: String) {
            if (reason.compareAndSet(null, why)) finished.countDown()
        }

        private fun worker(name: String, body: () -> Unit) = Thread({
            try {
                body()
                end("$name 通道关闭")
            } catch (e: HandshakeException) {
                end(e.message ?: "握手失败")
            } catch (_: InterruptedException) {
                end("$name 通道中断")
            } catch (e: Exception) {
                end("$name 通道断开：${e.message ?: e.javaClass.simpleName}")
            }
        }, "carlife-$name").apply { isDaemon = true; start() }

        // --- 命令通道 ---

        private fun cmdLoop() {
            val input = cmd.getInputStream().framed()
            handshake.open().forEach(::sendCmd)
            while (true) {
                val raw = Wire.readCmd(input)
                val body = handshake.cipher?.decrypt(raw.body) ?: raw.body
                if (!handshake.started) log("CMD rx 0x%05X len=%d".format(raw.type, body.size))
                val wasStarted = handshake.started
                val replies = handshake.receive(raw.type, body)
                val s = handshake.source
                if (!wasStarted && s != null) {
                    // 先通知尺寸再发 START，第一帧到达时解码器已经准备好。
                    videoStartAt = now()
                    listener.onSource(s.width, s.height, s.fps)
                    setState(CarLifeState.WAITING_VIDEO, handshake.phone)
                }
                replies.forEach(::sendCmd)
                if (raw.type == Msg.GO_TO_DESKTOP) listener.onGoToDesktop()
            }
        }

        private fun sendCmd(f: Frame) {
            synchronized(cmdLock) {
                val body = handshake.cipher?.encrypt(f.body) ?: f.body
                cmd.getOutputStream().write(Wire.cmd(f.type, body))
            }
        }

        fun requestKeyFrame() {
            if (!handshake.started) return
            synchronized(resetLock) {
                if (now() - lastReset < timing.resetThrottleMs) return
                lastReset = now()
            }
            // 调用方可能在主线程，不能在那里写 socket。
            Thread({
                runCatching { sendCmd(Frame(Msg.VIDEO_ENCODER_RESET, Wire.EMPTY)) }
                    .onFailure { end("cmd 通道写入失败") }
            }, "carlife-reset").apply { isDaemon = true }.start()
        }

        // --- 视频通道 ---

        private fun videoLoop(video: Socket) {
            val input = video.getInputStream().framed()
            while (true) {
                val f = Wire.readMedia(input)
                if (f.type != Msg.VIDEO_DATA || f.body.isEmpty()) continue
                val data = unseal(f.body) ?: continue
                synchronized(assembler) {
                    lastVideoAt = now()
                    assembler.feed(data)
                }
            }
        }

        private fun onUnit(u: AccessUnit) {
            if (!sawKey) {
                if (!u.isKey) return
                sawKey = true
                log("first key frame after ${now() - startedAt}ms")
                setState(CarLifeState.STREAMING, handshake.phone)
            }
            listener.onVideo(u)
        }

        // --- 音频通道 ---

        private fun audioLoop(socket: Socket, lane: AudioLane) {
            val input = socket.getInputStream().framed()
            var ready = false
            while (true) {
                val f = Wire.readMedia(input)
                if (!handshake.started && !dialect.plain) continue
                when (f.type) {
                    Msg.MEDIA_INIT, Msg.TTS_INIT, Msg.VR_INIT -> {
                        val p = ProtoReader.parse(handshake.cipher?.decrypt(f.body) ?: f.body)
                        val rate = p.int(1)?.takeIf { it in 4_000..96_000 } ?: 44_100
                        // 有的版本直接给声道数，有的给 Android 的声道常量。
                        val channels = when (p.int(2) ?: 2) { 1, 4, 16 -> 1; else -> 2 }
                        ready = true
                        log("audio $lane init ${rate}Hz x$channels")
                        listener.onAudio(AudioEvent.Init(lane, rate, channels))
                    }
                    // 音乐 PCM 是明文，导航和语音是密文，这是对端的既定行为。
                    Msg.MEDIA_DATA -> if (ready && f.body.isNotEmpty()) listener.onAudio(AudioEvent.Data(lane, f.body))
                    Msg.TTS_DATA, Msg.VR_DATA -> if (ready && f.body.isNotEmpty()) {
                        listener.onAudio(AudioEvent.Data(lane, handshake.cipher?.decrypt(f.body) ?: f.body))
                    }
                    Msg.MEDIA_STOP, Msg.TTS_STOP, Msg.VR_STOP -> listener.onAudio(AudioEvent.Stop(lane))
                    Msg.MEDIA_PAUSE -> listener.onAudio(AudioEvent.Pause(lane))
                    Msg.MEDIA_RESUME -> listener.onAudio(AudioEvent.Resume(lane))
                }
            }
        }

        private fun drain(socket: Socket) {
            val sink = ByteArray(4096)
            val input = socket.getInputStream()
            while (input.read(sink) >= 0) Unit
        }

        // --- 控制通道 ---

        fun touch(action: TouchAction, points: List<TouchPoint>, index: Int) {
            val s = handshake.source ?: return
            synchronized(ctrlQueue) {
                gesture.accept(action, points, index, s.width, s.height).forEach { f ->
                    // 写得慢时只保留最新的移动位置。
                    if (action == TouchAction.MOVE && ctrlQueue.peekLast()?.let { it.type == f.type && isMove(it) } == true) {
                        ctrlQueue.pollLast()
                    }
                    ctrlQueue.add(f)
                }
            }
        }

        private fun isMove(f: Frame) = f.type == Msg.TOUCH_MOVE ||
            f.type == Msg.TOUCH_COMPOUND && ProtoReader.parse(f.body).int(1) == 2

        fun releaseTouch() {
            synchronized(ctrlQueue) { gesture.release().forEach(ctrlQueue::add) }
        }

        fun key(code: Int) {
            if (!handshake.started) return
            ctrlQueue.add(Frame(Msg.HARD_KEY, ProtoWriter().varint(1, code).build()))
        }

        private fun ctrlLoop(ctrl: Socket) {
            val out = ctrl.getOutputStream()
            var lastKeyAt = 0L
            while (true) {
                val f = ctrlQueue.take()
                if (f.type == Msg.HARD_KEY) {
                    // 对端会吞掉 55 ms 内的重复按键。
                    val wait = lastKeyAt + 55 - now()
                    if (wait > 0) Thread.sleep(wait)
                    lastKeyAt = now()
                }
                val body = seal(f.body) ?: continue
                out.write(Wire.cmd(f.type, body))
            }
        }

        // --- 心跳与期限 ---

        private fun tickLoop() {
            var nextBeat = now() + timing.heartbeatMs
            while (true) {
                if (finished.await(20, TimeUnit.MILLISECONDS)) return
                val t = now()
                handshake.tick().forEach(::sendCmd)
                synchronized(assembler) {
                    if (assembler.hasPending && t - lastVideoAt >= timing.idleFlushMs) assembler.flush()
                }
                if (t >= nextBeat) {
                    nextBeat = t + timing.heartbeatMs
                    videoSocket?.getOutputStream()?.let { out ->
                        out.write(Wire.media(Msg.VIDEO_HEARTBEAT, Wire.EMPTY, (System.currentTimeMillis() / 1000).toInt()))
                    }
                }
                val started = videoStartAt
                if (started == 0L) {
                    val limit = if (handshake.sawAuthentication) timing.authenticatedHandshakeMs else timing.handshakeMs
                    if (t - startedAt > limit) throw HandshakeException("手机车联握手超时")
                } else if (!sawKey) {
                    if (t - started > timing.firstPictureMs) throw HandshakeException("手机车联没有送出画面")
                    if (t - started > timing.firstPictureResetMs) requestKeyFrame()
                }
            }
        }
    }
}
