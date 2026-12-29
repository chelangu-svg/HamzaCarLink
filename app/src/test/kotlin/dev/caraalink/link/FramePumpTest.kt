package dev.caraalink.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class FramePumpTest {
    private var keyRequests = 0
    private var redraws = 0
    private var dropped = 0
    private val timers = mutableListOf<() -> Unit>()
    private val pump = FramePump({ keyRequests++ }, { redraws++ }, { _, t -> timers += t }, {}, { dropped += it })
    private val car = FakeStream()

    private fun frame(n: Int) = byteArrayOf(0, 0, 0, 1, n.toByte())
    private fun wrapped(vararg n: Int) = n.map { MirrorDataChannel.frame(frame(it)) }.reduce { a, b -> a + b }

    private fun start(pull: Boolean) {
        pump.reset(pull)
        pump.open(car)
        pump.onFrame(frame(0), isConfig = true, isKey = false)
    }

    @Test
    fun `parameter sets go out with the first key frame only`() {
        start(pull = true)
        pump.onRequest(car)
        pump.onFrame(frame(1), false, true)
        pump.onRequest(car)
        pump.onFrame(frame(2), false, false)
        assertArrayEquals(wrapped(0, 1), car.written[0])
        assertArrayEquals(wrapped(2), car.written[1])
    }

    @Test
    fun `nothing is sent before a key frame`() {
        start(pull = false)
        pump.onFrame(frame(1), false, false)
        assertEquals(0, car.written.size)
        assertEquals(1, dropped)
        pump.onFrame(frame(2), false, true)
        assertEquals(1, car.written.size)
    }

    @Test
    fun `a still picture answers with an empty frame and asks for a redraw`() {
        start(pull = true)
        val before = redraws
        pump.onRequest(car)
        timers.single()()
        assertArrayEquals(MirrorDataChannel.NO_FRAME, car.written.single())
        assertEquals(before + 1, redraws)
        // 已经答复过的请求不能再占用下一帧。
        pump.onFrame(frame(1), false, true)
        assertEquals(1, car.written.size)
        assertEquals(1, pump.queued)
    }

    @Test
    fun `a slow car restarts from the next key frame`() {
        start(pull = true)
        pump.onFrame(frame(1), false, true)
        pump.onFrame(frame(2), false, false)
        val asked = keyRequests
        pump.onFrame(frame(3), false, false)
        assertEquals(asked + 1, keyRequests)
        pump.onFrame(frame(4), false, false)
        pump.onFrame(frame(5), false, true)
        pump.onRequest(car)
        assertArrayEquals(wrapped(0, 5), car.written.single())
    }

    @Test
    fun `switching streams resends the parameter sets`() {
        start(pull = false)
        pump.onFrame(frame(1), false, true)
        pump.restartFromKey()
        pump.onFrame(frame(2), false, false)
        pump.onFrame(frame(3), false, true)
        assertEquals(2, car.written.size)
        assertArrayEquals(wrapped(0, 3), car.written[1])
    }
}
