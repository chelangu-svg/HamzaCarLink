package dev.caraalink.iccoa

import dev.caraalink.androidauto.PcmResampler
import dev.caraalink.carlife.AudioEvent
import dev.caraalink.carlife.AudioLane

/**
 * CarLink 只有一路声音：把音乐、导航、语音换算成 48 kHz 立体声后混成一路，按真实时间匀速输出，没有声音时输出静音。
 * 每一路最多积压 [MAX_MS]，超过就丢最旧的，延迟不会越积越大。
 */
class PcmMixer(private val now: () -> Long = System::nanoTime, private val muted: (AudioLane) -> Boolean = { false }) {
    private class Lane { val data = ArrayDeque<ByteArray>(); var size = 0; var head = 0; var primed = false; var from: AudioEvent.Init? = null; var convert: PcmResampler? = null }
    private val lanes = AudioLane.entries.associateWith { Lane() }
    private var startedAt = 0L
    private var produced = 0L

    fun offer(e: AudioEvent) {
        val lane = lanes.getValue(e.lane)
        if (e is AudioEvent.Data && muted(e.lane)) return synchronized(lane) { clear(lane) }
        synchronized(lane) {
            when (e) {
                is AudioEvent.Init -> if (e != lane.from) { lane.from = e; lane.convert = PcmResampler(e.rate, e.channels, RATE, 2) }
                is AudioEvent.Data -> {
                    val pcm = lane.convert?.convert(e.pcm)?.takeIf { it.isNotEmpty() } ?: return
                    lane.data.addLast(pcm); lane.size += pcm.size
                    while (lane.size > MAX_MS * BYTES_PER_MS && lane.data.size > 1) { lane.size -= lane.data.removeFirst().size - lane.head; lane.head = 0 }
                    if (lane.size >= PRIME_MS * BYTES_PER_MS) lane.primed = true
                }
                is AudioEvent.Pause -> clear(lane)
                is AudioEvent.Stop -> if (lane.size > 0) lane.primed = true // 很短的提示音也要放完
                is AudioEvent.Resume -> Unit
            }
        }
    }

    private fun clear(l: Lane) { l.data.clear(); l.size = 0; l.head = 0; l.primed = false }

    /** 填满一个时间片；还没到时间返回 0。 */
    fun read(out: ByteArray, max: Int): Int {
        val t = now()
        if (startedAt == 0L) startedAt = t
        val due = (t - startedAt) / 1_000_000 * BYTES_PER_MS
        // 被系统暂停过一阵，从现在重新计时，不补发。
        if (due - produced > 1000L * BYTES_PER_MS) { startedAt = t; produced = 0; return 0 }
        val n = SLICE_MS * BYTES_PER_MS
        if (due - produced < n || max < n) return 0
        val mix = IntArray(n / 2)
        lanes.values.forEach { l -> synchronized(l) { if (l.primed) add(l, mix) } }
        for (i in mix.indices) {
            val v = mix[i].coerceIn(-32768, 32767)
            out[2 * i] = v.toByte(); out[2 * i + 1] = (v shr 8).toByte()
        }
        produced += n
        return n
    }

    private fun add(l: Lane, mix: IntArray) {
        var i = 0
        while (i < mix.size) {
            val chunk = l.data.firstOrNull() ?: run { l.primed = false; return }
            while (i < mix.size && l.head + 1 < chunk.size) {
                mix[i++] += (chunk[l.head].toInt() and 0xff) or (chunk[l.head + 1].toInt() shl 8)
                l.head += 2; l.size -= 2
            }
            if (l.head + 1 >= chunk.size) { l.data.removeFirst(); l.head = 0 }
        }
    }

    companion object {
        const val RATE = 48_000
        const val BYTES_PER_MS = RATE * 4 / 1000
        const val SLICE_MS = 20
        const val PRIME_MS = 60
        const val MAX_MS = 400
    }
}
