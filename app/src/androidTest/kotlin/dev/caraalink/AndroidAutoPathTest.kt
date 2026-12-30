package dev.caraalink

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.caraalink.androidauto.AndroidAutoSession
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.settings.AppSettings
import dev.caraalink.source.SourceId
import net.prototux.aare.aap.SocketTransport
import net.prototux.aare.aap.sim.HeadUnitSimulator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** AARE 的模拟车机走真实的 TLS 和协议，经 TCP 代替 USB；画面真实编解码。 */
@RunWith(AndroidJUnit4::class)
class AndroidAutoPathTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context: Context = inst.targetContext
    private var session: AndroidAutoSession? = null
    private val frames = CopyOnWriteArrayList<ByteArray>()
    private var ended: String? = null

    @After fun stop() { session?.stop() }

    private fun connect(source: SourceId, prepare: (HeadUnitSimulator) -> Unit = {}): HeadUnitSimulator {
        AppSettings.setPassthrough(context, false)
        AppSettings.setSourceShortEdge(context, 0)
        inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val (phone, car) = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { s ->
            Socket(s.inetAddress, s.localPort) to s.accept()
        }
        val hu = HeadUnitSimulator(SocketTransport(car), W, H, videoOut = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) { frames += b.copyOfRange(off, off + len) }
        }).also(prepare)
        session = AndroidAutoSession(context, { SocketTransport(phone) }, source) { ended = it }.also { assertTrue(it.start()) }
        hu.start()
        return hu
    }

    /** 从头解码收到的全部码流，直到某一帧满足条件。 */
    private fun watch(hu: HeadUnitSimulator, name: String, timeoutMs: Long = 200_000, ok: ((Float, Float) -> Int) -> Boolean) {
        val codec = MediaCodec.createDecoderByType("video/avc")
        codec.configure(MediaFormat.createVideoFormat("video/avc", W, H), null, null, 0)
        codec.start()
        val info = MediaCodec.BufferInfo()
        var fed = 0
        var shown = 0
        var last = ""
        val end = SystemClock.uptimeMillis() + timeoutMs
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
                        val c = (fx * W).toInt(); val r = (fy * H).toInt()
                        val y = 1.164f * (s(0, c, r) - 16); val u = s(1, c / 2, r / 2) - 128; val v = s(2, c / 2, r / 2) - 128
                        fun k(f: Float) = f.toInt().coerceIn(0, 255)
                        Color.rgb(k(y + 1.6f * v), k(y - 0.39f * u - 0.81f * v), k(y + 2.02f * u))
                    }
                    last = listOf(.1f to .2f, .9f to .2f, .1f to .8f, .75f to .25f).joinToString { (x, y) -> Integer.toHexString(at(x, y)) }
                    ok(at)
                }
                codec.releaseOutputBuffer(o, false)
                if (shown % 20 == 1 || done) Log.i(TAG, "$name #$shown fed=$fed $last")
                if (done) return
            }
            throw AssertionError("$name: no matching picture; decoded=$shown received=${frames.size} last=$last hu=${hu.error} ended=$ended")
        } finally {
            codec.release()
        }
    }

    private fun corners(at: (Float, Float) -> Int): Boolean {
        val r = at(.1f, .2f); val g = at(.9f, .2f); val b = at(.1f, .8f)
        return Color.red(r) > 150 && Color.green(r) < 110 && Color.green(g) > 150 && Color.red(g) < 110 && Color.blue(b) > 150 && Color.red(b) < 110
    }

    @Test
    fun carWithReachesAnAndroidAutoCarAndTakesTouch() {
        val hu = connect(SourceId.CARWITH)
        watch(hu, "aa") { corners(it) }
        assertEquals(ConnectionPhase.STREAMING, ConnectionStateHolder.snapshot.phase)
        hu.tap((.75f * W).toInt(), (.25f * H).toInt())
        watch(hu, "aa-touch") { at -> corners(at) && at(.75f, .25f).let { Color.red(it) > 200 && Color.green(it) > 200 && Color.blue(it) > 200 } }
        session!!.stop()
        assertTrue("the car gets a clean goodbye", hu.byeBye.await(30, TimeUnit.SECONDS))
    }

    @Test
    fun refusedCertificateIsExplained() {
        val hu = connect(SourceId.TEST_PATTERN) { it.authStatus = -7 }
        assertTrue(hu.closed.await(120, TimeUnit.SECONDS))
        val end = SystemClock.uptimeMillis() + 20_000
        while (ended == null && SystemClock.uptimeMillis() < end) Thread.sleep(100)
        assertEquals(AndroidAutoSession.CERTIFICATE_REFUSED, ConnectionStateHolder.snapshot.lastError)
        assertTrue("no reconnect loop: $ended", ended != null && !ended!!.contains("read failed"))
    }

    private companion object {
        const val TAG = "AndroidAutoPathTest"
        const val W = 1280
        const val H = 720
    }
}
