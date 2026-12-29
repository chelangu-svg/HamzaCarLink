package dev.caraalink.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TouchInputTest {
    private fun PointerTracker.at(action: Int, slot: Int = 0, x: Float = 1f) = onTouch(action, x, 1f, slot)

    @Test
    fun `two taps undo a skewed panel`() {
        val t1 = 0.15f to 0.2f
        val t2 = 0.85f to 0.8f
        fun skew(p: Pair<Float, Float>) = p.first * 0.9f + 0.03f to p.second * 1.1f - 0.02f
        val c = TouchCalibration.fromTaps(t1, skew(t1), t2, skew(t2))!!
        val (x, y) = skew(0.5f to 0.4f).let { c.apply(it.first, it.second) }
        assertEquals(0.5f, x, 1e-4f)
        assertEquals(0.4f, y, 1e-4f)
    }

    @Test
    fun `calibrating again builds on the old correction`() {
        val old = TouchCalibration(1.1f, 0.01f, 0.95f, 0.02f)
        val fix = TouchCalibration(0.98f, 0.02f, 1.03f, -0.01f)
        val step = old.apply(0.4f, 0.6f).let { fix.apply(it.first, it.second) }
        val once = fix.after(old).apply(0.4f, 0.6f)
        assertEquals(step.first, once.first, 1e-5f)
        assertEquals(step.second, once.second, 1e-5f)
    }

    @Test
    fun `absurd taps are refused`() {
        assertNull(TouchCalibration.fromTaps(0.1f to 0.1f, 0.5f to 0.5f, 0.9f to 0.9f, 0.52f to 0.9f))
        assertNull(TouchCalibration.fromTaps(0.1f to 0.1f, 0.9f to 0.1f, 0.9f to 0.9f, 0.1f to 0.9f))
    }

    @Test
    fun `single touch ignores slots`() {
        val t = PointerTracker(multiTouch = false)
        assertEquals(0, t.at(0, slot = 3)!!.action)
        assertEquals(1, t.at(2, slot = 5)!!.points.size)
        assertEquals(1, t.at(1, slot = 3)!!.action)
        assertNull("没有按下就没有移动", t.at(2))
    }

    @Test
    fun `second finger becomes a pointer event`() {
        val t = PointerTracker(multiTouch = true)
        t.at(0, slot = 0)
        val down = t.at(0, slot = 1)!!
        assertEquals(5, down.action)
        assertEquals(1, down.index)
        val up = t.at(1, slot = 0)!!
        assertEquals(6, up.action)
        assertEquals(0, up.index)
        assertEquals(2, up.points.size)
        val last = t.at(1, slot = 1)!!
        assertEquals(1, last.action)
        assertEquals(1, last.points.single().id)
    }
}
