package dev.caraalink.iccoa

import dev.caraalink.carlife.AudioEvent
import dev.caraalink.carlife.AudioLane
import org.aionlink.projection.UibcEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IccoaTest {
    private fun touch(action: Int, vararg ids: Int) = UibcEvent.Touch(action, 1280, 720, ids.map { UibcEvent.Pointer(it, 100 * it, 50) })
    private fun event(e: UibcEvent.Touch, held: List<Int> = emptyList()) = IccoaSession.pointerEvent(e, held, 1280, 720) { x, y -> x to y }

    @Test fun `touch keeps the position and works out which finger moved`() {
        val down = event(touch(0, 3))!!
        assertEquals(300f, down.points[0].x, .01f); assertEquals(50f, down.points[0].y, .01f)
        assertEquals(1, event(touch(5, 1, 2), held = listOf(1))!!.index)
        assertEquals(0, event(touch(5, 1, 2), held = listOf(2))!!.index)
        assertEquals(1, event(touch(6 or (1 shl 8), 1, 2), held = listOf(1, 2))!!.index)
        assertNull(event(touch(9, 1))); assertNull(event(touch(0)))
    }

    private fun pcm(ms: Int, value: Int) = ByteArray(ms * PcmMixer.BYTES_PER_MS) { if (it % 2 == 0) value.toByte() else (value shr 8).toByte() }
    private fun sample(b: ByteArray) = (b[0].toInt() and 255) or (b[1].toInt() shl 8)

    @Test fun `lanes are mixed at a steady pace with silence in between`() {
        var t = 1L
        val m = PcmMixer({ t })
        val out = ByteArray(20 * PcmMixer.BYTES_PER_MS)
        assertEquals(0, m.read(out, out.size))
        t += 20_000_000
        assertEquals(out.size, m.read(out, out.size)); assertEquals(0, sample(out))
        assertEquals("not ahead of time", 0, m.read(out, out.size))
        for ((lane, v) in listOf(AudioLane.MEDIA to 1000, AudioLane.TTS to 500)) {
            m.offer(AudioEvent.Init(lane, 48000, 2)); m.offer(AudioEvent.Data(lane, pcm(100, v)))
        }
        t += 20_000_000
        m.read(out, out.size); assertEquals(1500, sample(out))
        m.offer(AudioEvent.Pause(AudioLane.MEDIA))
        t += 20_000_000
        m.read(out, out.size); assertEquals(500, sample(out))
        t += 5_000_000_000
        assertEquals("no burst after a pause", 0, m.read(out, out.size)); assertEquals(0, m.read(out, out.size))
    }

    @Test fun `loud lanes are clipped and old audio is dropped`() {
        var t = 1L
        val m = PcmMixer({ t })
        val out = ByteArray(20 * PcmMixer.BYTES_PER_MS)
        m.read(out, out.size)
        for (lane in listOf(AudioLane.MEDIA, AudioLane.VR)) {
            m.offer(AudioEvent.Init(lane, 48000, 2)); repeat(10) { m.offer(AudioEvent.Data(lane, pcm(100, if (it < 6) 1 else 30000))) }
        }
        t += 20_000_000
        m.read(out, out.size); assertEquals(32767, sample(out))
    }

    @Test fun `pairing failures are explained`() {
        assertTrue("配对码不对" in IccoaNetwork.explain("RESPONSE_BAD_PROOF; resultado=0; versión=EXPECTED"))
        assertTrue("投屏方式" in IccoaNetwork.explain("RESPONSE_BAD_VERSION_OR_RESULT; resultado=4; versión=EXPECTED"))
        assertTrue("拒绝" in IccoaNetwork.explain("RESPONSE_BAD_VERSION_OR_RESULT; resultado=2; versión=EXPECTED"))
        assertTrue("没有回应" in IccoaNetwork.explain("RESPONSE_TIMEOUT"))
    }
}
