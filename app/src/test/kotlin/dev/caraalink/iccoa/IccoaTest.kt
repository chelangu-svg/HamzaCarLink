package dev.caraalink.iccoa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IccoaTest {
    private fun touch(action: Int, vararg ids: Int) = intArrayOf(action, 1280, 720) + ids.flatMap { listOf(it, 100 * it, 50) }
    private fun event(e: IntArray, held: List<Int> = emptyList()) = IccoaSession.pointerEvent(e, held, 1280, 720) { x, y -> x to y }

    @Test fun `touch keeps the position and works out which finger moved`() {
        val down = event(touch(0, 3))!!
        assertEquals(300f, down.points[0].x, .01f); assertEquals(50f, down.points[0].y, .01f)
        assertEquals(1, event(touch(5, 1, 2), held = listOf(1))!!.index)
        assertEquals(0, event(touch(5, 1, 2), held = listOf(2))!!.index)
        assertEquals(1, event(touch(6 or (1 shl 8), 1, 2), held = listOf(1, 2))!!.index)
        assertNull(event(touch(9, 1))); assertNull(event(touch(0)))
    }

    @Test fun `pairing failures are explained`() {
        assertTrue("配对码不对" in IccoaNetwork.explain("RESPONSE_BAD_PROOF; result=0; version=EXPECTED"))
        assertTrue("投屏方式" in IccoaNetwork.explain("RESPONSE_BAD_VERSION_OR_RESULT; result=4; version=EXPECTED"))
        assertTrue("拒绝" in IccoaNetwork.explain("RESPONSE_BAD_VERSION_OR_RESULT; result=2; version=EXPECTED"))
        assertTrue("没有回应" in IccoaNetwork.explain("RESPONSE_TIMEOUT"))
    }
}
