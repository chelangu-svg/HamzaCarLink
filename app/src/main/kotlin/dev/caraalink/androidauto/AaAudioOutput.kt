package dev.caraalink.androidauto

import aap_protobuf.service.control.message.AudioFocusRequestTypeOuterClass.AudioFocusRequestType
import aap_protobuf.service.media.shared.message.AudioConfigurationOuterClass.AudioConfiguration
import aap_protobuf.service.media.sink.message.AudioStreamTypeOuterClass.AudioStreamType
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import dev.caraalink.carlife.AudioEvent
import dev.caraalink.carlife.AudioLane
import dev.caraalink.settings.AppSettings
import dev.caraalink.settings.AppSettings.AudioOutput
import net.prototux.aare.aap.AapSession
import net.prototux.aare.aap.Priority
import net.prototux.aare.aap.channels.AudioChannel
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 把车联声音经数据线送进车机。Android Auto 连上后，不少车会断开手机的蓝牙音乐，再走蓝牙就没声音了。
 * 音乐用媒体通道，导航和语音助手用导航通道。
 */
class AaAudioOutput(context: Context, private val session: AapSession, private val log: (String) -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val route = AppSettings.audioOutput(context)
    private val media = Lane("media", AudioFocusRequestType.AUDIO_FOCUS_GAIN)
    private val guidance = Lane("guidance", AudioFocusRequestType.AUDIO_FOCUS_GAIN_TRANSIENT_MAY_DUCK)

    fun attach(channel: AudioChannel) {
        when (channel.streamType) {
            AudioStreamType.AUDIO_STREAM_MEDIA -> media.channel = channel
            AudioStreamType.AUDIO_STREAM_GUIDANCE -> guidance.channel = channel
            else -> Unit
        }
    }

    /** 返回 false 表示车机没有合适的通道，由手机自己播放。 */
    fun offer(e: AudioEvent): Boolean {
        if (route == AudioOutput.NATIVE_ONLY) return true
        val lane = if (e.lane == AudioLane.MEDIA || guidance.channel == null) media else guidance
        if (lane.channel?.ready != true) return false
        lane.offer(e)
        return true
    }

    fun release() { media.close(); guidance.close() }

    private inner class Lane(private val name: String, private val focus: AudioFocusRequestType) {
        @Volatile var channel: AudioChannel? = null
        private val queue = LinkedBlockingQueue<AudioEvent>(48)
        private var thread: Thread? = null
        @Volatile private var closed = false
        private val formats = HashMap<AudioLane, AudioEvent.Init>()
        private var resampler: Pair<AudioEvent.Init, PcmResampler>? = null
        private var mutedAt = 0L
        private var muted = false

        @Synchronized
        fun offer(e: AudioEvent) {
            if (closed) return
            while (!queue.offer(e)) if (queue.poll() == null) break
            if (thread == null) thread = Thread(::run, "aa-audio-$name").apply { isDaemon = true; start() }
        }

        @Synchronized
        fun close() { closed = true; thread?.interrupt() }

        private fun run() {
            try {
                while (!closed) {
                    // 停了一小会儿才关闭通道，让车机恢复自己的声音；歌曲之间的空隙不算停。
                    val e = queue.poll(IDLE_MS, TimeUnit.MILLISECONDS)
                    if (e == null) { idle(); continue }
                    if (e is AudioEvent.Init) formats[e.lane] = e
                    if (e is AudioEvent.Data) play(e)
                }
            } catch (_: InterruptedException) {
            }
        }

        private fun idle() {
            val c = channel ?: return
            if (!c.started) return
            c.stopPlayback()
            session.requestAudioFocus(AudioFocusRequestType.AUDIO_FOCUS_RELEASE, Priority.AUDIO)
            log("car audio $name stopped")
        }

        private fun play(e: AudioEvent.Data) {
            val c = channel ?: return
            val from = formats[e.lane] ?: return
            val to: AudioConfiguration = c.config ?: return
            if (quiet(e.lane)) return idle()
            if (!c.started) {
                session.requestAudioFocus(focus)
                c.startPlayback()
                log("car audio $name ${from.rate}Hz x${from.channels} -> ${to.samplingRate}Hz x${to.numberOfChannels}")
            }
            val r = resampler?.takeIf { it.first == from }?.second
                ?: PcmResampler(from.rate, from.channels, to.samplingRate, to.numberOfChannels).also { resampler = from to it }
            val pcm = r.convert(e.pcm)
            var at = 0
            while (at < pcm.size) {
                val n = minOf(CHUNK, pcm.size - at)
                var waited = 0
                while (!c.hasRoom && c.started && waited < ROOM_WAIT_MS) { Thread.sleep(5); waited += 5 }
                val buf = ByteArray(HEADROOM + n)
                System.arraycopy(pcm, at, buf, HEADROOM, n)
                c.sendPcm(buf, HEADROOM, n, System.nanoTime() / 1000)
                at += n
            }
        }

        /** 通话时不出声；自动模式下，音乐应用已经经蓝牙直接放到车上时不再重复送一遍。 */
        private fun quiet(lane: AudioLane): Boolean {
            val now = System.nanoTime() / 1_000_000
            if (mutedAt != 0L && now - mutedAt < 500) return muted
            mutedAt = now
            val was = muted
            muted = manager.mode != AudioManager.MODE_NORMAL || lane == AudioLane.MEDIA && route == AudioOutput.AUTO && nativeOverBluetooth()
            if (muted != was) log("car audio $name ${if (muted) "muted" else "playing"}")
            return muted
        }
    }

    private fun nativeOverBluetooth() = manager.activePlaybackConfigurations.any {
        it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA && it.audioDeviceInfo?.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
    }

    private companion object {
        const val HEADROOM = 10
        const val CHUNK = 4096
        const val IDLE_MS = 1_500L
        const val ROOM_WAIT_MS = 200
    }
}
