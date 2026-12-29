@file:Suppress("PackageDirectoryMismatch")

package com.miui.carlink.castfwk.usb

import android.app.Activity
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import android.widget.TextView
import dev.caraalink.carlife.CarLifePorts
import dev.caraalink.carlife.FakeCarWithServer
import dev.caraalink.carlife.Msg
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** 四角不同颜色的画面，收到触摸就在那里画一个白块。 */
class CarlifeAdbActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply { text = "Fake CarWith" })
        startServer()
    }

    companion object {
        private var server: FakeCarWithServer? = null
        @Volatile private var mark: Pair<Int, Int>? = null

        @Synchronized
        private fun startServer() {
            if (server != null) return
            val s = FakeCarWithServer(fixedPorts = CarLifePorts(), live = ::stream)
            server = s
            thread(isDaemon = true) {
                while (true) {
                    val c = s.control.take()
                    val at = if (c.type == Msg.TOUCH_COMPOUND) c.body.int(2) to c.body.int(3) else c.body.int(1) to c.body.int(2)
                    Log.i("FakeCarWith", "touch ${c.type.toString(16)} $at")
                    if (c.type != Msg.HARD_KEY) mark = (at.first ?: 0) to (at.second ?: 0)
                }
            }
        }

        private fun stream(size: Triple<Int, Int, Int>, send: (ByteArray) -> Unit): () -> Unit {
            val (w, h, fps) = size
            Log.i("FakeCarWith", "encoding ${w}x$h@$fps")
            val codec = MediaCodec.createEncoderByType("video/avc")
            codec.configure(MediaFormat.createVideoFormat("video/avc", w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 3_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()
            val open = AtomicBoolean(true)
            thread(isDaemon = true) {
                val p = Paint()
                var n = 0
                while (open.get()) {
                    val c = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: break
                    val cw = w / 2f
                    val ch = h / 2f
                    p.color = Color.RED; c.drawRect(0f, 0f, cw, ch, p)
                    p.color = Color.GREEN; c.drawRect(cw, 0f, w.toFloat(), ch, p)
                    p.color = Color.BLUE; c.drawRect(0f, ch, cw, h.toFloat(), p)
                    p.color = Color.DKGRAY; c.drawRect(cw, ch, w.toFloat(), h.toFloat(), p)
                    p.color = Color.YELLOW; val x = (n++ * 8 % w).toFloat(); c.drawRect(x, ch - 8, x + 40, ch + 8, p)
                    mark?.let { (mx, my) -> p.color = Color.WHITE; c.drawRect(mx - 30f, my - 30f, mx + 30f, my + 30f, p) }
                    surface.unlockCanvasAndPost(c)
                    Thread.sleep(1000L / fps)
                }
            }
            thread(isDaemon = true) {
                val info = MediaCodec.BufferInfo()
                runCatching {
                    while (true) {
                        val i = codec.dequeueOutputBuffer(info, 100_000)
                        if (i < 0) continue
                        val data = ByteArray(info.size)
                        codec.getOutputBuffer(i)!!.apply { position(info.offset); get(data) }
                        codec.releaseOutputBuffer(i, false)
                        send(data)
                    }
                }
                open.set(false)
                Thread.sleep(200)
                runCatching { codec.release(); surface.release() }
            }
            return { runCatching { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } }
        }
    }
}
