package dev.caraalink.carlife

import dev.caraalink.carlife.TestStream.idr
import dev.caraalink.carlife.TestStream.p
import dev.caraalink.carlife.TestStream.pps
import dev.caraalink.carlife.TestStream.sps
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoAssemblerTest {
    private val units = ArrayList<AccessUnit>()
    private var size: Pair<Int, Int>? = null
    private val a = VideoAssembler({ w, h -> size = w to h }) { units += it }

    @Test fun `every split position gives the same frames`() {
        val stream = sps + pps + idr(1) + p(2) + p(3) + p(4)
        for (cut in 1 until stream.size) {
            units.clear(); a.reset()
            a.feed(stream.copyOfRange(0, cut)); a.feed(stream.copyOfRange(cut, stream.size)); a.flush()
            assertEquals("cut=$cut", 4, units.size)
            assertArrayEquals("cut=$cut", sps + pps + idr(1), units[0].data)
            assertArrayEquals("cut=$cut", p(4), units[3].data)
        }
    }

    @Test fun `byte by byte works`() {
        (sps + pps + idr(1) + p(2)).forEach { a.feed(byteArrayOf(it)) }
        a.flush()
        assertEquals(2, units.size)
        assertArrayEquals(p(2), units[1].data)
    }

    @Test fun `size comes from the SPS`() {
        a.feed(sps + pps)
        assertEquals(1280 to 720, size)
    }

    @Test fun `three byte start codes and multi slice pictures stay together`() {
        val second = byteArrayOf(0, 0, 1, 0x41, 0x40, 0x55, 0x66) // first_mb != 0
        a.feed(sps + pps + idr(1) + p(2) + second + p(3)); a.flush()
        assertEquals(3, units.size)
        assertArrayEquals(p(2) + second, units[1].data)
    }

    @Test fun `later key frames get the cached parameter sets`() {
        a.feed(sps + pps + idr(1) + p(2) + idr(3) + p(4)); a.flush()
        assertTrue(units[2].isKey)
        assertArrayEquals(sps + pps + idr(3), units[2].data)
        assertFalse(units[3].isKey)
    }

    @Test fun `a frame is released as soon as the next one begins`() {
        a.feed(sps + pps + idr(1))
        assertEquals(0, units.size)
        a.feed(p(2).copyOf(6))
        assertEquals(1, units.size)
    }

    @Test fun `key frame without parameters is dropped`() {
        a.feed(idr(1) + p(2)); a.flush()
        assertEquals(1, units.size)
        assertFalse(units[0].isKey)
    }
}
