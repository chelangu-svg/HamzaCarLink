package dev.caraalink.carlife

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchGestureTest {
    private val g = TouchGesture()
    private fun send(a: TouchAction, vararg p: TouchPoint, index: Int = 0) = g.accept(a, p.toList(), index, 1920, 720)
    private fun Frame.f() = ProtoReader.parse(body).let { p -> listOf(p.int(1), p.int(2), p.int(3), p.int(4), p.int(5)) }

    @Test fun `move or up without a down is ignored`() {
        assertTrue(send(TouchAction.MOVE, TouchPoint(0, 1, 1)).isEmpty())
        assertTrue(send(TouchAction.UP, TouchPoint(0, 1, 1)).isEmpty())
    }

    @Test fun `pinch uses compound messages`() {
        val a = TouchPoint(0, 10, 20); val b = TouchPoint(1, 30, 40)
        send(TouchAction.DOWN, a)
        assertEquals(listOf(0x105, 10, 20, 30, 40), send(TouchAction.POINTER_DOWN, a, b, index = 1).single().f())
        assertEquals(listOf(2, 11, 20, 33, 40), send(TouchAction.MOVE, a.copy(x = 11), b.copy(x = 33)).single().f())
        assertEquals(listOf(0x106, 11, 20, 33, 40), send(TouchAction.POINTER_UP, a.copy(x = 11), b.copy(x = 33), index = 1).single().f())
        assertEquals(listOf(1, 11, 20, null, null), send(TouchAction.UP, a.copy(x = 11)).single().f())
        assertTrue(g.release().isEmpty())
    }

    @Test fun `lifting the first finger rebases the second one`() {
        val a = TouchPoint(0, 10, 20); val b = TouchPoint(1, 30, 40)
        send(TouchAction.DOWN, a); send(TouchAction.POINTER_DOWN, a, b, index = 1)
        assertEquals(listOf(6, 1, 0), send(TouchAction.POINTER_UP, a, b, index = 0).map { it.f()[0] })
        assertEquals(listOf(2, 31, 40, null, null), send(TouchAction.MOVE, b.copy(x = 31)).single().f())
    }

    @Test fun `forced release cancels instead of tapping`() {
        send(TouchAction.DOWN, TouchPoint(0, 5, 6))
        val f = g.release().single()
        assertEquals(Msg.TOUCH_COMPOUND, f.type)
        assertEquals(3, f.f()[0])
    }

    @Test fun `a second down cancels the gesture in progress`() {
        send(TouchAction.DOWN, TouchPoint(0, 5, 6))
        assertEquals(listOf(Msg.TOUCH_COMPOUND, Msg.TOUCH_DOWN), send(TouchAction.DOWN, TouchPoint(0, 7, 8)).map { it.type })
    }
}
