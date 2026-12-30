package dev.caraalink

import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log

/** 从头解码收到的全部码流，直到某一帧满足条件。 */
fun watchPicture(frames: List<ByteArray>, w: Int, h: Int, name: String, state: () -> String, ok: ((Float, Float) -> Int) -> Boolean) {
    val codec = MediaCodec.createDecoderByType("video/avc")
    codec.configure(MediaFormat.createVideoFormat("video/avc", w, h), null, null, 0)
    codec.start()
    val info = MediaCodec.BufferInfo()
    var fed = 0
    var shown = 0
    var last = ""
    val end = SystemClock.uptimeMillis() + 200_000
    try {
        while (SystemClock.uptimeMillis() < end) {
            while (fed < frames.size) {
                val i = codec.dequeueInputBuffer(20_000)
                if (i < 0) break
                val f = frames[fed++]
                codec.getInputBuffer(i)!!.put(f)
                codec.queueInputBuffer(i, 0, f.size, fed * 33_000L, 0)
            }
            val o = codec.dequeueOutputBuffer(info, 20_000)
            if (o < 0) continue
            shown++
            val done = codec.getOutputImage(o)!!.use { img ->
                val p = img.planes
                fun s(i: Int, x: Int, y: Int) = p[i].buffer.get(y * p[i].rowStride + x * p[i].pixelStride).toInt() and 255
                val at = { fx: Float, fy: Float ->
                    val c = (fx * w).toInt(); val r = (fy * h).toInt()
                    val y = 1.164f * (s(0, c, r) - 16); val u = s(1, c / 2, r / 2) - 128; val v = s(2, c / 2, r / 2) - 128
                    fun k(f: Float) = f.toInt().coerceIn(0, 255)
                    Color.rgb(k(y + 1.6f * v), k(y - 0.39f * u - 0.81f * v), k(y + 2.02f * u))
                }
                last = listOf(.1f to .2f, .9f to .2f, .1f to .8f, .75f to .25f).joinToString { (x, y) -> Integer.toHexString(at(x, y)) }
                ok(at)
            }
            codec.releaseOutputBuffer(o, false)
            if (shown % 20 == 1 || done) Log.i("PictureWatch", "$name #$shown fed=$fed $last")
            if (done) return
        }
        throw AssertionError("$name: no matching picture; decoded=$shown received=${frames.size} last=$last ${state()}")
    } finally {
        codec.release()
    }
}

fun corners(at: (Float, Float) -> Int): Boolean {
    val r = at(.1f, .2f); val g = at(.9f, .2f); val b = at(.1f, .8f)
    return Color.red(r) > 150 && Color.green(r) < 110 && Color.green(g) > 150 && Color.red(g) < 110 && Color.blue(b) > 150 && Color.red(b) < 110
}
