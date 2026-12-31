// 改写自 AionLink Open（https://github.com/codepdbh/aionlink-open，GPL-3.0-or-later）的 AudioCapture.kt，2026-12 只保留编码部分。
package dev.caraalink.iccoa

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat

/** 从 [link] 取混好的 48 kHz 立体声，用系统编码器压成 AAC-LC，再交回 [link] 发给车机。 */
class AacPump(private val link: IccoaLink, private val onError: (String) -> Unit) : AutoCloseable {
    @Volatile private var running = false
    private var codec: MediaCodec? = null
    /** 读写编码器缓冲区和释放编码器都要拿着它，不然会写到已释放的内存。 */
    private val lock = Any()

    fun start() {
        val aac = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48000, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec = encoder
        encoder.configure(aac, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        running = true
        thread("iccoa-audio-in") { feed(encoder) }
        thread("iccoa-audio-out") { drain(encoder) }
    }

    private fun thread(name: String, body: () -> Unit) = Thread({
        try { while (running) body() } catch (e: Exception) { if (running) onError("$name ${e.javaClass.simpleName}") }
    }, name).apply { isDaemon = true; start() }

    private fun feed(encoder: MediaCodec) {
        val slice = ByteArray(IccoaLink.AUDIO_SLICE)
        while (running) {
            val count = link.readAudio(slice)
            if (count == 0) { Thread.sleep(5); continue }
            // 这一段第一个采样的时间，每毫秒 192 字节。
            val pts = System.nanoTime() / 1000 - count * 1000L / 192
            var offset = 0
            while (offset < count && running) {
                val index = encoder.dequeueInputBuffer(20_000)
                if (index < 0) continue
                synchronized(lock) {
                    if (!running) return
                    val buffer = encoder.getInputBuffer(index) ?: return@synchronized
                    buffer.clear()
                    val size = minOf(buffer.remaining(), count - offset)
                    buffer.put(slice, offset, size)
                    encoder.queueInputBuffer(index, 0, size, pts + offset * 1000L / 192, 0)
                    offset += size
                }
            }
        }
    }

    private fun drain(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val index = encoder.dequeueOutputBuffer(info, 50_000)
            if (index < 0) continue
            val frame = synchronized(lock) {
                if (!running) return
                val buffer = encoder.getOutputBuffer(index)
                val copy = if (buffer != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0)
                    ByteArray(info.size).also { buffer.position(info.offset); buffer.get(it) } else null
                encoder.releaseOutputBuffer(index, false)
                copy
            }
            if (frame != null) link.audioFrame(frame, System.nanoTime() / 1000 - info.presentationTimeUs)
        }
    }

    override fun close() {
        val encoder = synchronized(lock) { running = false; codec.also { codec = null } }
        encoder?.let { try { it.stop() } catch (_: IllegalStateException) { }; it.release() }
    }
}
