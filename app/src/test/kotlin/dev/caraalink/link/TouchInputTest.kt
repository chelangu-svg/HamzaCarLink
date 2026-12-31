package dev.caraalink.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TouchInputTest {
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
}
