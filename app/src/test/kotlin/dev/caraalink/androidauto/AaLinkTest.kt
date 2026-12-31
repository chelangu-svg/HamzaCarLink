package dev.caraalink.androidauto

import dev.caraalink.link.TouchCalibration
import net.prototux.aare.aap.SocketTransport
import net.prototux.aare.aap.sim.HeadUnitSimulator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Rust 协议核心对 AARE 自带的模拟车机：真正的 TLS，双方的协议各写各的。
 * 其中两项来自实车日志：车机连续多次通知“显示画面”；车机收了一些画面后不再回应。
 */
class AaLinkTest {
    private lateinit var car: HeadUnitSimulator
    private lateinit var link: AaLink
    private val calls = CopyOnWriteArrayList<String>()
    @Volatile private var streaming = true

    private val identity = SelfSignedCertificate.generate("phone").let { PhoneIdentity(it.certificate, it.keyPair.private) }
    private lateinit var tls: SystemTls

    private val events = object : AaCallbacks {
        override fun log(line: String) { calls += "log $line" }
        override fun tls(step: Int, data: ByteArray) = runCatching { tls.step(step, data) }.getOrNull()
        override fun car(name: String) { calls += "car $name" }
        override fun startVideo(width: Int, height: Int, left: Int, top: Int, visibleWidth: Int, visibleHeight: Int, fps: Int) {
            calls += "start $width $height $left $top $visibleWidth $visibleHeight $fps"
            Thread {
                link.config(byteArrayOf(0, 0, 0, 1, 0x67))
                var n = 0
                while (streaming) { link.frame(ByteArray(if (n == 0) 40_000 else 1000), n++ % 10 == 0); Thread.sleep(5) }
            }.apply { isDaemon = true }.start()
        }
        override fun focus(projected: Boolean) { calls += "focus $projected" }
        override fun keyFrame() = Unit
        override fun touch(event: FloatArray) { calls += "touch " + event.joinToString(" ") }
        override fun key(code: Int) { calls += "key $code" }
        override fun muted(music: Boolean) = false
        override fun closed(reason: String, during: String, failed: Boolean, refused: Boolean, report: String) { calls += "closed $failed $refused $during $reason | $report" }
    }

    private fun connect(prepare: (HeadUnitSimulator) -> Unit = {}, build: (SocketTransport) -> HeadUnitSimulator = { HeadUnitSimulator(it, maxUnacked = 4) }) {
        tls = SystemTls(identity)
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { s ->
            val fd = AaNative.dial(s.localPort)
            car = build(SocketTransport(s.accept())).also(prepare)
            link = AaLink(events, fd, "Test", "1", 30, TouchCalibration.IDENTITY, stallMs = 300)
        }
        car.start()
    }

    private fun play() { connect(); assertTrue("video flows: $calls", eventually { car.videoFrames.get() > 20 }) }
    private fun eventually(condition: () -> Boolean): Boolean {
        repeat(1000) { if (condition()) return true; Thread.sleep(10) }
        return condition()
    }
    private fun called(start: String) = eventually { calls.any { it.startsWith(start) } }

    @After fun end() { streaming = false; car.stop(); link.release() }

    @Test fun `a real session from the handshake to goodbye`() {
        play()
        assertEquals(1, car.codecConfigs.get())
        assertTrue(calls.toString(), called("start 1280 720 0 0 1280 720 30") && called("car ") && called("focus true"))
        car.tap(640, 360)
        assertTrue(called("touch 0.0 0.0 0.0 639.5 359.5") && called("touch 1.0"))
        car.key(4)
        assertTrue(called("key 4"))
        assertTrue(eventually { link.audio(0, 0, 44100, 2) })
        repeat(20) { link.audio(0, 1, pcm = ByteArray(8820)) }
        assertTrue(eventually { car.audioChunks.get() > 10 })
        link.stop()
        assertTrue(car.byeBye.await(10, TimeUnit.SECONDS))
        assertTrue(called("closed false false"))
    }

    @Test fun `repeated focus leaves the running stream alone`() {
        play()
        val configs = car.codecConfigs.get()
        repeat(4) { car.requestFocusProjected() }
        val frames = car.videoFrames.get()
        assertTrue(eventually { car.videoFrames.get() > frames + 30 })
        assertEquals(configs, car.codecConfigs.get())
        assertEquals(1, car.starts[car.video]?.size)
        // 倒车影像之类的真正切走再回来，仍然要重新开始。
        car.requestFocusNative()
        assertTrue(eventually { car.videoStops.get() == 1 })
        car.requestFocusProjected()
        assertTrue(eventually { car.starts[car.video]?.size == 2 && car.codecConfigs.get() > configs })
    }

    @Test fun `a car that stops answering gets a fresh stream before it is flooded`() {
        play()
        car.ackVideo = false
        assertTrue(eventually { car.starts[car.video]?.size == 2 })
        assertFalse("not flooding yet", calls.any { "no longer waiting" in it })
        car.ackVideo = true
        // 第一次重启可能赶在恢复回应之前，最多再来一次就应恢复正常节奏。
        val frames = car.videoFrames.get()
        assertTrue(eventually { car.videoFrames.get() > frames + 50 })
        link.stop()
        assertTrue(called("closed"))
        assertFalse(calls.last { it.startsWith("closed") }, "unpaced" in calls.last { it.startsWith("closed") })
        assertTrue((car.starts[car.video]?.size ?: 0) <= 3)
    }

    @Test fun `a refused certificate is told apart from a lost cable`() {
        connect({ it.authStatus = -7 })
        assertTrue(called("closed true true"))
        link.release(); calls.clear()
        connect({ it.hangUpInHandshake = true })
        assertTrue(called("closed true true"))
        link.release(); calls.clear()
        play()
        car.stop()
        assertTrue(called("closed true false Running"))
    }

    @Test fun `cars that leave out fields, stay silent or list services in the clear`() {
        connect { HeadUnitSimulator(it, omitZeroFields = true, plaintextDiscovery = true, protocolMajor = 4, protocolMinor = 3) }
        assertTrue(eventually { car.videoFrames.get() > 20 })
        end(); streaming = true
        connect { HeadUnitSimulator(it, answerVideoFocus = false) }
        assertTrue(eventually { car.videoFrames.get() > 20 })
    }
}
