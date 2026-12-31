package dev.caraalink

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.iccoa.IccoaPorts
import dev.caraalink.iccoa.IccoaSession
import dev.caraalink.settings.AppSettings
import dev.caraalink.source.SourceId
import org.aionlink.iccoa.ExperimentalAuthCrypto
import org.aionlink.iccoa.UCarFrameWriter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** 模拟 CarLink 车机：从配对完成之后开始，走真实的控制、RTSP、RTP 和触摸通道。蓝牙和 Wi-Fi 直连只能在实车上测。 */
@RunWith(AndroidJUnit4::class)
class IccoaPathTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context: Context = inst.targetContext
    private val host = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val key = ByteArray(16) { (it * 7).toByte() }
    private val ports = List(5) { ServerSocket(0) }.map { s -> s.localPort.also { s.close() } }.let { IccoaPorts(it[0], it[1], it[2], it[3], it[4]) }
    private var session: IccoaSession? = null
    private var ended: String? = null
    private val open = CopyOnWriteArrayList<AutoCloseable>()

    @After fun stop() { open.forEach { runCatching { it.close() } }; session?.stop() }

    /** 一次画面连接：协商到播放，并把收到的 TS 还原成 H.264。 */
    private inner class Screen {
        val frames = CopyOnWriteArrayList<ByteArray>()
        val audioPackets = AtomicInteger()
        private val rtp = DatagramSocket(0, host).also { it.receiveBufferSize = 4 shl 20; open += it }
        private val rtsp = Socket(host, ports.rtsp).also { it.soTimeout = 30_000; open += it }
        private val input = rtsp.getInputStream()

        init {
            Thread { runCatching { receive() } }.start()
            reply(message())
            send("OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nRequire: org.wfa.wfd1.0\r\n\r\n"); message()
            val body = "wfd_video_formats: 00 00 01 02 00000021 00000000 00000000 00 0000 0000 00 none none\r\n" +
                "wfd_audio_codecs: LPCM 00000002 00, AAC 00000001 00\r\nwfd_client_rtp_ports: RTP/AVP/UDP;unicast ${rtp.localPort} 0 mode=play\r\n" +
                "wfd_uibc_capability: input_category_list=GENERIC;generic_cap_list=SingleTouch;hidc_cap_list=none;port=none\r\n"
            reply(message(), body)
            reply(message()); reply(message())
            send("SETUP rtsp://127.0.0.1/wfd1.0/streamid=0 RTSP/1.0\r\nCSeq: 2\r\nTransport: RTP/AVP/UDP;unicast;client_port=${rtp.localPort}\r\n\r\n"); message()
            send("PLAY rtsp://127.0.0.1/wfd1.0/streamid=0 RTSP/1.0\r\nCSeq: 3\r\nSession: 1\r\n\r\n")
            assertTrue(message().startsWith("RTSP/1.0 200"))
        }

        fun leave() { send("TEARDOWN rtsp://127.0.0.1/wfd1.0/streamid=0 RTSP/1.0\r\nCSeq: 4\r\nSession: 1\r\n\r\n"); message(); rtsp.close(); rtp.close() }

        private fun send(text: String) { rtsp.getOutputStream().run { write(text.toByteArray()); flush() } }
        private fun reply(m: String, body: String = "") = send("RTSP/1.0 200 OK\r\nCSeq: ${Regex("(?i)cseq: *(\\d+)").find(m)!!.groupValues[1]}\r\n" +
            (if (body.isEmpty()) "" else "Content-Type: text/parameters\r\nContent-Length: ${body.length}\r\n") + "\r\n" + body)

        private fun message(): String {
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { check(it >= 0) { "rtsp closed after $head" } }.toChar())
            val n = Regex("(?i)content-length: *(\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
            return head.toString() + String(input.readExactly(n))
        }

        private fun InputStream.readExactly(n: Int) = ByteArray(n).also { b -> var i = 0; while (i < n) i += read(b, i, n - i) }

        private fun receive() {
            val packet = DatagramPacket(ByteArray(2048), 2048)
            val pes = ByteArrayOutputStream()
            fun finish() { if (pes.size() > 14) frames += pes.toByteArray().let { it.copyOfRange(9 + it[8], it.size) }; pes.reset() }
            while (true) {
                rtp.receive(packet)
                val d = packet.data
                for (at in 12 until packet.length step 188) {
                    check(d[at].toInt() == 0x47)
                    val pid = (d[at + 1].toInt() and 0x1f shl 8) or (d[at + 2].toInt() and 255)
                    if (pid == 0x1100) audioPackets.incrementAndGet()
                    if (pid != 0x1011) continue
                    if (d[at + 1].toInt() and 0x40 != 0) finish()
                    val start = if (d[at + 3].toInt() and 0x20 != 0) at + 5 + (d[at + 4].toInt() and 255) else at + 4
                    pes.write(d, start, at + 188 - start)
                }
            }
        }
    }

    private fun waitFor(what: String, ok: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 60_000
        while (!ok()) { check(SystemClock.uptimeMillis() < end) { "$what; ended=$ended" }; Thread.sleep(50) }
    }

    private fun connect(source: SourceId) {
        AppSettings.setPassthrough(context, false)
        AppSettings.setSourceShortEdge(context, 0)
        // 校准测试恢复的值可能没来得及写盘，进程就被结束了。
        AppSettings.setTouchCalibration(context, dev.caraalink.link.TouchCalibration.IDENTITY)
        inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val s = IccoaSession(context, "", "", source, ports) { ended = it }.also { session = it }
        s.onAuthenticated(host, key.copyOf())
        val control = Socket(host, ports.control).also { open += it }
        Thread { runCatching { val b = ByteArray(4096); while (control.getInputStream().read(b) >= 0) Unit } }.start()
        Thread {
            runCatching {
                var n = 1L
                while (true) {
                    val body = ExperimentalAuthCrypto.sessionSeal(key, UCarFrameWriter.varintField(1, System.currentTimeMillis()))
                    control.getOutputStream().write(UCarFrameWriter.frame(UCarFrameWriter.flags(1, UCarFrameWriter.FORMAT_PB3, UCarFrameWriter.TYPE_SEND),
                        UCarFrameWriter.CATEGORY_CONTROL, 1, body, n++, System.currentTimeMillis() / 1000))
                    Thread.sleep(2000)
                }
            }
        }.start()
    }

    @Test
    fun carWithReachesACarLinkCarAndTakesTouch() {
        connect(SourceId.CARWITH)
        val first = Screen()
        watchPicture(first.frames, W, H, "carlink", { "ended=$ended" }) { corners(it) }
        assertEquals(ConnectionPhase.STREAMING, ConnectionStateHolder.snapshot.phase)
        waitFor("no audio track") { first.audioPackets.get() > 5 }
        val touch = Socket(host, ports.touch).also { open += it }
        for (action in 0..1) {
            touch.getOutputStream().write("""{"type":1,"action":$action,"width":$W,"height":$H,"count":1,"trackID0":0,"x0":${W * 3 / 4},"y0":${H / 4}}""".toByteArray())
            Thread.sleep(80)
        }
        watchPicture(first.frames, W, H, "carlink-touch", { "ended=$ended" }) { at ->
            corners(at) && at(.75f, .25f).let { Color.red(it) > 200 && Color.green(it) > 200 && Color.blue(it) > 200 }
        }
        // 车机切走再切回来：只断开画面，会话要还在，并能重新出画面。
        first.leave()
        waitFor("not waiting for the car") { ConnectionStateHolder.snapshot.phase == ConnectionPhase.ATTACHED }
        Thread.sleep(500)
        val again = Screen()
        watchPicture(again.frames, W, H, "carlink-again", { "ended=$ended" }) { corners(it) }
        session!!.stop()
        assertEquals("stopped", ended)
        assertEquals(ConnectionPhase.DISCONNECTED, ConnectionStateHolder.snapshot.phase)
    }

    private companion object { const val W = 1280; const val H = 720 }
}
