package dev.caraalink.carlife

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class CarLifeClientTest {
    private class Recorder : CarLifeListener {
        val states = CopyOnWriteArrayList<CarLifeState>()
        val sources = LinkedBlockingQueue<Triple<Int, Int, Int>>()
        val video = LinkedBlockingQueue<AccessUnit>()
        val audio = LinkedBlockingQueue<AudioEvent>()
        val missing = LinkedBlockingQueue<Long>()
        val desktop = LinkedBlockingQueue<Unit>()
        val ended = LinkedBlockingQueue<String>()
        override fun onState(state: CarLifeState, detail: String?) { states += state }
        override fun onSource(width: Int, height: Int, fps: Int) { sources += Triple(width, height, fps) }
        override fun onVideo(unit: AccessUnit) { video += unit }
        override fun onAudio(event: AudioEvent) { audio += event }
        override fun onListenerMissing(waitedMs: Long) { missing += waitedMs }
        override fun onGoToDesktop() { desktop += Unit }
        override fun onRoundEnded(reason: String) { ended += reason }
    }

    private val r = Recorder()
    private val closing = ArrayList<AutoCloseable>()

    private fun <T> LinkedBlockingQueue<T>.next(): T = poll(8, TimeUnit.SECONDS) ?: error("timed out; states=${r.states} ended=${r.ended}")

    private fun connect(server: FakeCarWithServer, w: Int = 1920, h: Int = 720, timing: CarLifeTiming = FAST): CarLifeClient {
        closing += server
        return CarLifeClient(r, VideoRequest(w, h, 30), ports = server.ports, timing = timing)
            .also { closing += AutoCloseable { it.stop() }; it.start() }
    }

    @After fun tearDown() = closing.reversed().forEach { it.close() }

    @Test fun `full encrypted handshake delivers picture at the requested size`() {
        val server = FakeCarWithServer()
        connect(server)
        assertEquals(Triple(1920, 720, 30), r.sources.next())
        val key = r.video.next()
        assertTrue(key.isKey)
        assertArrayEquals(TestStream.sps + TestStream.pps + TestStream.idr(1), key.data)
        assertArrayEquals(TestStream.p(2), r.video.next().data)
        // 最后一帧后面没有数据了，靠静止冲刷放出来。
        assertArrayEquals(TestStream.p(3), r.video.next().data)
        assertEquals(Triple(1920, 720, 30), server.requested)
        assertEquals(mapOf("CONTENT_ENCRYPTION" to 1, "VOICE_MIC" to 1, "DISABLE_RESOLUTION_OPTION" to 1), server.features)
        assertNotNull(server.heartbeats.poll(3, TimeUnit.SECONDS))
        assertTrue(CarLifeState.STREAMING in r.states)
    }

    @Test fun `touch is encrypted and clamped to the size the phone actually chose`() {
        val server = FakeCarWithServer(actualSize = 1280 to 480)
        val c = connect(server)
        assertEquals(Triple(1280, 480, 30), r.sources.next())
        r.video.next()
        c.touch(TouchAction.DOWN, listOf(TouchPoint(0, 100, 200)))
        server.nextControl().let { assertEquals(Msg.TOUCH_DOWN, it.type); assertEquals(100, it.body.int(1)); assertEquals(200, it.body.int(2)) }
        c.touch(TouchAction.MOVE, listOf(TouchPoint(0, 5000, -5)))
        server.nextControl().let { assertEquals(Msg.TOUCH_MOVE, it.type); assertEquals(1279, it.body.int(1)); assertEquals(0, it.body.int(2)) }
        c.touch(TouchAction.UP, listOf(TouchPoint(0, 50, 60)))
        server.nextControl().let { assertEquals(Msg.TOUCH_UP, it.type); assertEquals(50, it.body.int(1)) }
        c.key(14)
        server.nextControl().let { assertEquals(Msg.HARD_KEY, it.type); assertEquals(14, it.body.int(1)) }
    }

    @Test fun `music is plain and navigation is encrypted`() {
        val server = FakeCarWithServer()
        connect(server)
        r.video.next()
        val init = ProtoWriter().varint(1, 48000).varint(2, 2).varint(3, 16).build()
        val pcm = ByteArray(1024) { it.toByte() }
        server.sendAudio(2, Msg.MEDIA_INIT, init, encrypted = true)
        server.sendAudio(2, Msg.MEDIA_DATA, pcm, encrypted = false)
        assertEquals(AudioEvent.Init(AudioLane.MEDIA, 48000, 2), r.audio.next())
        assertArrayEquals(pcm, (r.audio.next() as AudioEvent.Data).pcm)
        server.sendAudio(3, Msg.TTS_INIT, ProtoWriter().varint(1, 16000).varint(2, 4).varint(3, 16).build(), encrypted = true)
        server.sendAudio(3, Msg.TTS_DATA, pcm, encrypted = true)
        server.sendAudio(3, Msg.TTS_STOP, Wire.EMPTY, encrypted = true)
        assertEquals(AudioEvent.Init(AudioLane.TTS, 16000, 1), r.audio.next())
        assertArrayEquals(pcm, (r.audio.next() as AudioEvent.Data).pcm)
        assertEquals(AudioEvent.Stop(AudioLane.TTS), r.audio.next())
    }

    @Test fun `a dropped round reconnects with fresh keys`() {
        val server = FakeCarWithServer()
        connect(server)
        r.video.next()
        server.dropRound()
        r.ended.next()
        r.video.clear()
        r.sources.clear()
        assertEquals(Triple(1920, 720, 30), r.sources.next())
        assertTrue(r.video.next().isKey)
        assertEquals(2, server.rounds)
    }

    @Test fun `return to car and foreground commands are handled`() {
        val server = FakeCarWithServer()
        connect(server)
        r.video.next()
        server.sendCommand(Msg.GO_TO_DESKTOP)
        r.desktop.next()
        server.sendCommand(Msg.FOREGROUND)
        val until = System.currentTimeMillis() + 3000
        while (Msg.HU_GO_TO_FOREGROUND !in server.commands && System.currentTimeMillis() < until) Thread.sleep(10)
        assertTrue(Msg.HU_GO_TO_FOREGROUND in server.commands)
    }

    @Test fun `missing first picture triggers an encoder reset`() {
        val server = FakeCarWithServer(pictureOnlyAfterReset = true)
        connect(server, timing = FAST.copy(firstPictureResetMs = 100))
        assertTrue(r.video.next().isKey)
        assertTrue(Msg.VIDEO_ENCODER_RESET in server.commands)
    }

    @Test fun `wrong challenge proof ends the round`() {
        connect(FakeCarWithServer(badProof = true))
        assertTrue(r.ended.next().contains("挑战应答"))
        assertTrue(r.video.isEmpty())
    }

    @Test fun `nobody listening is reported so the entry can be reopened`() {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val c = CarLifeClient(r, VideoRequest(1280, 720, 30), ports = CarLifePorts(cmd = port), timing = FAST.copy(listenerMissingMs = 200))
        closing += AutoCloseable { c.stop() }
        c.start()
        assertTrue(r.missing.next() >= 200)
        assertEquals(CarLifeState.WAITING_LISTENER, c.state)
        c.stop()
        assertEquals(CarLifeState.IDLE, c.state)
    }

    @Test fun `a silent peer hits the handshake deadline`() {
        val loop = InetAddress.getByName("127.0.0.1")
        val s = List(7) { ServerSocket(0, 5, loop) }
        closing += s
        val p = s.map { it.localPort }
        val c = CarLifeClient(r, VideoRequest(1280, 720, 30), ports = CarLifePorts(p[0], p[1], p[2], p[3], p[4], p[5], p[6]),
            timing = FAST.copy(handshakeMs = 300))
        closing += AutoCloseable { c.stop() }
        c.start()
        assertTrue(r.ended.next().contains("握手超时"))
    }

    /** 回调里抛异常、停掉以后再调用，都不能影响连接或让进程崩溃。 */
    @Test fun `listener errors and calls after stop are harmless`() {
        val server = FakeCarWithServer().also { closing += it }
        val seen = LinkedBlockingQueue<Boolean>()
        val c = CarLifeClient(object : CarLifeListener {
            override fun onSource(width: Int, height: Int, fps: Int) = error("boom")
            override fun onVideo(unit: AccessUnit) { seen += unit.isKey; error("boom") }
        }, VideoRequest(1280, 720, 30), ports = server.ports, timing = FAST)
        c.start()
        assertEquals(listOf(true, false, false), List(3) { seen.next() })
        assertEquals(1, server.rounds)
        repeat(2) { c.stop() }
        c.start(); c.key(1); c.requestKeyFrame(); c.releaseTouch(); c.touch(TouchAction.DOWN, listOf(TouchPoint(0, 1, 1)))
        Thread.sleep(100)
        assertEquals(1, server.rounds)
    }

    /** 大画面、高码率下一帧不少、顺序不乱。 */
    @Test fun `a long stream arrives complete and in order`() {
        val big = List(600) { i -> TestStream.p(i and 63) + ByteArray(60_000) { (it % 250 + 4).toByte() } }
        val out = java.io.ByteArrayOutputStream()
        (listOf(TestStream.sps, TestStream.pps, TestStream.idr(1)) + big).forEach(out::write)
        val stream = out.toByteArray()
        val server = FakeCarWithServer(frames = (stream.indices step 50_021).map { stream.copyOfRange(it, minOf(it + 50_021, stream.size)) })
        connect(server)
        assertTrue(r.video.next().isKey)
        big.forEachIndexed { i, want -> assertArrayEquals("frame $i", want, r.video.next().data) }
        assertEquals(1, server.rounds)
    }

    @Test fun `stop during streaming leaves no worker behind`() {
        val server = FakeCarWithServer()
        val c = connect(server)
        r.video.next()
        assertTrue(workers().isNotEmpty())
        c.stop()
        Thread.sleep(200)
        assertTrue(workers().isEmpty())
    }

    /** Rust 线程不一定挂在虚拟机上，直接看系统里的线程名。 */
    private fun workers() = java.io.File("/proc/self/task").listFiles().orEmpty()
        .mapNotNull { runCatching { it.resolve("comm").readText().trim() }.getOrNull() }.filter { it.startsWith("cl-") }

    private companion object {
        val FAST = CarLifeTiming(fastRetryMs = 20, slowRetryMs = 50, heartbeatMs = 200, siblingWaitMs = 300, listenerMissingRepeatMs = 500)
    }
}
