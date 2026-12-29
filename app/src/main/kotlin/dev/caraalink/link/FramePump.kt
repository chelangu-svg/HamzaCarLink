package dev.caraalink.link

import java.util.ArrayDeque

/**
 * 把编码后的画面送上 CarBitLink 数据通道。逻辑取自 AA-Bridge 的 CarSession，独立出来后不依赖
 * Android，可以直接测试。车机有两种取流方式：主动来要（pull）或由我们推（push）。
 */
class FramePump(
    private val requestKeyFrame: () -> Unit,
    /** 画面静止时编码器没有输出，重画一次逼它出一帧。 */
    private val redraw: () -> Unit,
    private val schedule: (delayMs: Long, task: () -> Unit) -> Unit,
    private val log: (String) -> Unit,
    private val onDropped: (Int) -> Unit = {},
) {
    private val lock = Any()
    private var stream: MirrorStream? = null
    private var codecConfig: ByteArray? = null
    private var configSent = false
    private val queue = ArrayDeque<ByteArray>()
    private var pending = 0
    private var waitingForKey = true
    @Volatile private var pull = true
    @Volatile var requests = 0L; private set
    @Volatile var sent = 0L; private set
    @Volatile var encoded = 0L; private set

    /** 编码器重建：旧参数集和排队的帧全部作废。 */
    fun reset(pull: Boolean) = synchronized(lock) {
        this.pull = pull
        codecConfig = null
        configSent = false
        waitingForKey = true
        queue.clear()
    }

    /** 换了码流（重编码与直通互切）：车机必须从关键帧重新开始。 */
    fun restartFromKey() = synchronized(lock) { waitingForKey = true; configSent = false; queue.clear() }

    fun open(s: MirrorStream) {
        synchronized(lock) {
            stream = s
            configSent = false
            waitingForKey = true
            pending = 0
            queue.clear()
        }
        requestKeyFrame()
        redraw()
    }

    fun close(s: MirrorStream? = null) = synchronized(lock) {
        if (s == null || stream === s) { stream = null; queue.clear(); pending = 0 }
    }

    fun onRequest(s: MirrorStream) {
        requests++
        if (requests <= 3 || requests % 1000 == 0L) log("frame request #$requests")
        synchronized(lock) {
            val next = queue.poll()
            if (next != null) return send(s, next)
            // 车机会等，编码器一出帧就答复；200 ms 还没有就回一个空帧。
            pending++
        }
        val before = sent
        schedule(STALL_MS) {
            synchronized(lock) {
                if (sent == before && pending > 0 && stream === s) {
                    pending--
                    s.write(MirrorDataChannel.NO_FRAME)
                    redraw()
                }
            }
        }
    }

    fun onFrame(data: ByteArray, isConfig: Boolean, isKey: Boolean) {
        encoded++
        if (encoded <= 2) log("encoder output #$encoded config=$isConfig key=$isKey ${data.size} bytes")
        synchronized(lock) {
            if (isConfig) {
                codecConfig = data
                configSent = false
                return
            }
            val s = stream ?: return
            if (waitingForKey) {
                if (!isKey) { onDropped(1); requestKeyFrame(); return }
                waitingForKey = false
            }
            if (pull) {
                if (pending > 0) { pending--; return send(s, data) }
                if (queue.size >= MAX_QUEUE) {
                    // 后面的 P 帧都参考被丢的这一帧，只能等下一个关键帧。
                    if (!isKey) { waitingForKey = true; onDropped(1); requestKeyFrame(); return }
                    onDropped(queue.size)
                    queue.clear()
                }
                queue.add(data)
                return
            }
            if (s.backlogAgeMs() > MAX_PUSH_LAG_MS) {
                if (!isKey) { waitingForKey = true; onDropped(1); requestKeyFrame(); return }
                s.clearBacklog()
            }
            send(s, data)
        }
    }

    /** 调用方持有 [lock]。参数集总在第一帧之前送出。 */
    private fun send(s: MirrorStream, frame: ByteArray) {
        val cfg = codecConfig
        if (!configSent && cfg != null) {
            s.write(MirrorDataChannel.frame(cfg) + MirrorDataChannel.frame(frame))
            configSent = true
        } else {
            s.write(MirrorDataChannel.frame(frame))
        }
        sent++
        if (sent <= 3 || sent % 1000 == 0L) log("frame sent #$sent (${frame.size} bytes)")
    }

    val queued: Int get() = synchronized(lock) { queue.size }

    private companion object {
        const val MAX_QUEUE = 2
        const val STALL_MS = 200L
        /** 排队超过这个时间说明车机跟不上，跳到新的关键帧。 */
        const val MAX_PUSH_LAG_MS = 150L
    }
}
