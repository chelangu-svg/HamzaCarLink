package dev.caraalink.androidauto

/** 16 位小端 PCM 的流式转换：换采样率（线性插值，跨数据块连续）和单双声道。 */
class PcmResampler(private val fromRate: Int, private val fromChannels: Int, private val toRate: Int, private val toChannels: Int) {
    private val same = fromRate == toRate && fromChannels == toChannels
    /** 下一个输出采样在当前数据块里的位置；-1..0 之间表示落在上一块最后一帧和这一块第一帧之间。 */
    private var position = 0.0
    private val last = ShortArray(2)

    fun convert(pcm: ByteArray): ByteArray {
        if (same) return pcm.copyOf(pcm.size - pcm.size % (2 * fromChannels))
        val frames = pcm.size / (2 * fromChannels)
        if (frames == 0) return ByteArray(0)
        fun sample(frame: Int, channel: Int): Int {
            if (frame < 0) return last[channel].toInt()
            val i = (frame * fromChannels + minOf(channel, fromChannels - 1)) * 2
            return (pcm[i].toInt() and 0xff) or (pcm[i + 1].toInt() shl 8)
        }
        val step = fromRate.toDouble() / toRate
        val count = maxOf(0, Math.ceil((frames - 1 - position) / step).toInt())
        val out = ByteArray(count * 2 * toChannels)
        var o = 0
        repeat(count) { n ->
            val p = position + n * step
            val i = Math.floor(p).toInt()
            val t = p - i
            fun at(c: Int) = sample(i, c) + (sample(i + 1, c) - sample(i, c)) * t
            val l = at(0); val r = at(1)
            for (c in 0 until toChannels) {
                val v = Math.round(if (toChannels == 1) (l + r) / 2 else if (c == 0) l else r).toInt().coerceIn(-32768, 32767)
                out[o++] = v.toByte(); out[o++] = (v shr 8).toByte()
            }
        }
        position += count * step - frames
        for (c in 0..1) last[c] = sample(frames - 1, c).toShort()
        return out
    }
}
