package dev.caraalink.source

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Process
import android.os.SystemClock
import dev.caraalink.carlife.AudioEvent
import dev.caraalink.carlife.AudioLane
import dev.caraalink.settings.AppSettings
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 播放手机车联送来的 PCM。声音从手机出，经车载蓝牙到车上。
 *
 * 这里故意不申请音频焦点：这些 PCM 就是音乐应用、导航应用自己放出来的声音，它们各自持有焦点；
 * 本应用一旦抢焦点，音乐应用会以为被打断而暂停。电话由系统处理，这里只在通话时闭嘴。
 */
class CarLifeAudioPlayer(private val context: Context, private val log: (String) -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val route = AppSettings.audioOutput(context)
    private val lanes = AudioLane.entries.associateWith { Lane(it) }

    fun onEvent(e: AudioEvent) {
        if (route == AppSettings.AudioOutput.NATIVE_ONLY) return
        lanes.getValue(e.lane).offer(e)
    }

    fun flush() = lanes.values.forEach { it.offer(AudioEvent.Stop(it.lane)) }
    fun release() = lanes.values.forEach { it.close() }

    private inner class Lane(val lane: AudioLane) {
        private val queue = LinkedBlockingQueue<AudioEvent>(MAX_QUEUE)
        private var thread: Thread? = null
        @Volatile private var closed = false
        private var track: AudioTrack? = null
        private var format: AudioEvent.Init? = null
        private var gateAt = 0L
        private var gateOpen = true
        private var lastGate: String? = null

        @Synchronized
        fun offer(e: AudioEvent) {
            if (closed) return
            // 播放跟不上时丢最旧的声音，不让延迟越积越大。
            while (!queue.offer(e)) if (queue.poll() == null) break
            if (thread == null) thread = Thread(::run, "carlife-audio-$lane").apply { isDaemon = true; start() }
        }

        @Synchronized
        fun close() { closed = true; thread?.interrupt() }

        private fun run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            try {
                while (!closed) handle(queue.poll(5, TimeUnit.SECONDS) ?: run { pauseIdle(); null } ?: continue)
            } catch (_: InterruptedException) {
            } finally {
                drop()
            }
        }

        private fun pauseIdle() { track?.takeIf { it.playState == AudioTrack.PLAYSTATE_PLAYING }?.pause() }

        private fun handle(e: AudioEvent) {
            when (e) {
                is AudioEvent.Init -> if (e != format || track == null) { drop(); format = e }
                is AudioEvent.Data -> {
                    if (!gate()) { track?.let { if (it.playState == AudioTrack.PLAYSTATE_PLAYING) { it.pause(); it.flush() } }; return }
                    val t = track ?: create(format ?: return)?.also { track = it } ?: return
                    if (t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play()
                    if (t.write(e.pcm, 0, e.pcm.size and 1.inv()) < 0) drop()
                }
                is AudioEvent.Pause -> track?.pause()
                is AudioEvent.Resume -> Unit // 下一包数据会自动恢复播放
                is AudioEvent.Stop -> track?.let { runCatching { it.stop() } }
            }
        }

        private fun create(f: AudioEvent.Init): AudioTrack? = runCatching {
            val mask = if (f.channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val min = AudioTrack.getMinBufferSize(f.rate, mask, AudioFormat.ENCODING_PCM_16BIT)
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    // 不许再被录走，否则车联应用会把这份声音又采集一遍，形成回环。
                    .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                    .build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(f.rate).setChannelMask(mask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(min * 2, f.rate * f.channels * 2 / 5))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build().also { t ->
                    val bt = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type in BLUETOOTH }
                    if (bt != null) t.setPreferredDevice(bt)
                    log("audio $lane track ${f.rate}Hz x${f.channels} -> ${bt?.productName ?: "default output"}")
                }
        }.onFailure { log("audio $lane track failed: $it") }.getOrNull()

        private fun drop() {
            track?.let { runCatching { it.pause(); it.flush() }; it.release() }
            track = null
        }

        /** 半秒查一次：通话中不出声；自动模式下，音乐应用已经直接出声时不再重放一遍。 */
        private fun gate(): Boolean {
            val now = SystemClock.elapsedRealtime()
            if (now - gateAt < 500) return gateOpen
            gateAt = now
            val why = when {
                manager.mode != AudioManager.MODE_NORMAL -> "通话中"
                route == AppSettings.AudioOutput.AUTO && lane == AudioLane.MEDIA && nativeOutputActive() -> "音乐应用已直接出声"
                else -> null
            }
            if (why != lastGate) { log("audio $lane " + (why?.let { "muted: $it" } ?: "playing")); lastGate = why }
            gateOpen = why == null
            return gateOpen
        }
    }

    /**
     * 正在播放的媒体里，是否有别的应用真的接在扬声器或蓝牙上。车联应用接管声音时，它们的输出设备是
     * REMOTE_SUBMIX。系统可能对普通应用隐藏设备信息，查不到就当作已被接管，由本应用播放。
     */
    private fun nativeOutputActive(): Boolean {
        val types = manager.activePlaybackConfigurations.filter {
            val a = it.audioAttributes
            a.usage == AudioAttributes.USAGE_MEDIA && a.contentType != AudioAttributes.CONTENT_TYPE_UNKNOWN
        }.map { it.audioDeviceInfo?.type }
        if (types != lastTypes) { lastTypes = types; log("other media players output device types: $types") }
        return types.any { it != null && it != AudioDeviceInfo.TYPE_REMOTE_SUBMIX && it != AudioDeviceInfo.TYPE_UNKNOWN }
    }

    @Volatile private var lastTypes: List<Int?>? = null

    private companion object {
        const val MAX_QUEUE = 48
        val BLUETOOTH = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER)
    }
}
