package dev.caraalink.carlife

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** 只认一种明文版本的手机：先只开命令通道，协商完才开其余端口，全程不加密。 */
private class PlainPhone(private val dialect: Dialect, private val ackFeatures: Boolean = true) : AutoCloseable {
    private val loop = InetAddress.getByName("127.0.0.1")
    private val reserved = List(7) { ServerSocket(0, 5, loop) }
    private val numbers = reserved.map { it.localPort }
    private val open = CopyOnWriteArrayList<AutoCloseable>()
    val ports = numbers.let { CarLifePorts(it[0], it[1], it[2], it[3], it[4], it[5], it[6]) }
    val tried = CopyOnWriteArrayList<Pair<Int, Int>>()
    val received = CopyOnWriteArrayList<Int>()
    val control = LinkedBlockingQueue<Frame>()
    @Volatile var features: Map<String, Int> = emptyMap()

    init {
        reserved.drop(1).forEach { it.close() }
        open += reserved[0]
        thread(isDaemon = true) {
            while (true) {
                val s = runCatching { reserved[0].accept() }.getOrNull() ?: return@thread
                open += s
                runCatching { serve(s) }
                runCatching { s.close() }
            }
        }
    }

    private fun listen(index: Int, serve: (Socket) -> Unit) {
        val server = ServerSocket(numbers[index], 5, loop).also { open += it }
        thread(isDaemon = true) { runCatching { while (true) server.accept().let { open += it; serve(it) } } }
    }

    private fun serve(s: Socket) {
        val input = s.getInputStream().framed()
        fun tx(type: Int, body: ByteArray = Wire.EMPTY) = s.getOutputStream().write(Wire.cmd(type, body))
        while (true) {
            val f = Wire.readCmd(input)
            received += f.type
            val p = ProtoReader.parse(f.body)
            when (f.type) {
                Msg.HU_PROTOCOL_VERSION -> {
                    tried += p.int(1)!! to (p.int(2) ?: 0)
                    val ok = tried.last() == dialect.major to dialect.minor
                    tx(Msg.VERSION_MATCH_STATUS, ProtoWriter().varint(1, if (ok) 1 else 2).build())
                    if (!ok) return
                    tx(Msg.MD_INFO, ProtoWriter().string(4, "vivo").string(14, "V2309A").build())
                    if (dialect == Dialect.PLAIN_32) tx(Msg.MD_AUTH_RESULT, ProtoWriter().varint(1, 1).build())
                    if (dialect == Dialect.PLAIN_32) tx(Msg.MD_FEATURE_REQUEST)
                }
                Msg.HU_FEATURE_RESPONSE -> {
                    features = p.messages(2).associate { it.string(1)!! to it.int(2)!! }
                    if (ackFeatures) tx(Msg.MD_FEATURE_ACK)
                }
                Msg.VIDEO_ENCODER_INIT -> {
                    listen(1) { v -> TestStream.packets().forEach { v.getOutputStream().write(Wire.media(Msg.VIDEO_DATA, it, 1)) } }
                    listen(5) { c -> val i = c.getInputStream().framed(); while (true) control.add(Wire.readCmd(i)) }
                    tx(Msg.VIDEO_ENCODER_INIT_DONE, ProtoWriter().varint(1, 1280).varint(2, 480).varint(3, 30).build())
                }
            }
        }
    }

    override fun close() = open.forEach { runCatching { it.close() } }
}

class PlainDialectTest {
    private val video = LinkedBlockingQueue<AccessUnit>()
    private val sources = LinkedBlockingQueue<Triple<Int, Int, Int>>()
    private val closing = ArrayList<AutoCloseable>()

    @After fun tearDown() = closing.reversed().forEach { it.close() }

    private fun connect(phone: PlainPhone): CarLifeClient {
        closing += phone
        val listener = object : CarLifeListener {
            override fun onSource(width: Int, height: Int, fps: Int) { sources += Triple(width, height, fps) }
            override fun onVideo(unit: AccessUnit) { video += unit }
        }
        val timing = CarLifeTiming(fastRetryMs = 20, slowRetryMs = 50, siblingWaitMs = 300)
        return CarLifeClient(listener, VideoRequest(1920, 720, 30), ports = phone.ports, timing = timing, probe = true)
            .also { closing += AutoCloseable { it.stop() }; it.start() }
    }

    private fun checkPictureAndTouch(phone: PlainPhone) {
        val c = connect(phone)
        assertEquals(Triple(1280, 480, 30), sources.poll(15, TimeUnit.SECONDS))
        val key = video.poll(8, TimeUnit.SECONDS)!!
        assertTrue(key.isKey)
        assertArrayEquals(TestStream.sps + TestStream.pps + TestStream.idr(1), key.data)
        c.touch(TouchAction.DOWN, listOf(TouchPoint(0, 100, 200)))
        val touch = phone.control.poll(5, TimeUnit.SECONDS)!!
        assertEquals(Msg.TOUCH_DOWN, touch.type)
        assertEquals(100, ProtoReader.parse(touch.body).int(1))
        assertFalse(Msg.HU_RSA_PUBLIC_KEY in phone.received)
    }

    @Test fun `a 3_0 phone is found after 4_1 is refused`() {
        val phone = PlainPhone(Dialect.PLAIN_30)
        checkPictureAndTouch(phone)
        assertEquals(listOf(4 to 1, 3 to 0), phone.tried.toList())
        assertEquals(0, phone.features["CONTENT_ENCRYPTION"])
    }

    @Test fun `a 3_0 phone that never confirms the features still gets asked for video`() =
        checkPictureAndTouch(PlainPhone(Dialect.PLAIN_30, ackFeatures = false))

    @Test fun `a 3_2 phone is found last`() {
        val phone = PlainPhone(Dialect.PLAIN_32)
        checkPictureAndTouch(phone)
        assertEquals(listOf(4 to 1, 3 to 0, 3 to 2), phone.tried.toList())
        assertTrue(Msg.HU_AUTH_RESULT_ACK in phone.received)
    }

    @Test fun `probing still settles on 4_1 with an encrypted phone`() {
        val server = FakeCarWithServer().also { closing += it }
        val listener = object : CarLifeListener { override fun onVideo(unit: AccessUnit) { video += unit } }
        val c = CarLifeClient(listener, VideoRequest(1280, 720, 30), ports = server.ports, probe = true)
        closing += AutoCloseable { c.stop() }
        c.start()
        assertTrue(video.poll(10, TimeUnit.SECONDS)!!.isKey)
        assertEquals(1, server.rounds)
    }

    @Test fun `an authenticated phone is never downgraded`() {
        val p = DialectPicker(true)
        repeat(5) { p.ended(DialectPicker.Round(picture = false, authenticated = true, rejected = false, negotiating = true)) }
        assertEquals(Dialect.ENCRYPTED_41, p.current)
    }

    @Test fun `xiaomi and oppo are never probed`() {
        val p = DialectPicker(false)
        repeat(5) { p.ended(DialectPicker.Round(picture = false, authenticated = false, rejected = true, negotiating = true)) }
        assertEquals(Dialect.ENCRYPTED_41, p.current)
    }
}
