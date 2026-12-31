package dev.caraalink

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.ParcelFileDescriptor
import android.os.SystemClock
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
        // 校准测试恢复的值可能没来得及写盘，进程就被结束了。
        AppSettings.setTouchCalibration(context, dev.caraalink.link.TouchCalibration.IDENTITY)
        inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val (phone, car) = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { s ->
            Socket(s.inetAddress, s.localPort) to s.accept()
        }
        val hu = HeadUnitSimulator(SocketTransport(car), W, H, videoOut = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) { frames += b.copyOfRange(off, off + len) }
        }).also(prepare)
        session = AndroidAutoSession(context, { ParcelFileDescriptor.fromSocket(phone).detachFd() }, source) { ended = it }.also { assertTrue(it.start()) }
        hu.start()
        return hu
    }

    private fun watch(hu: HeadUnitSimulator, name: String, ok: ((Float, Float) -> Int) -> Boolean) =
        watchPicture(frames, W, H, name, { "hu=${hu.error} ended=$ended" }, ok)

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
