package dev.caraalink.source

import org.junit.Assert.assertEquals
import org.junit.Test

class CarLifeSourceTest {
    @Test
    fun `request follows the car unless a limit is set`() {
        assertEquals(1920 to 720, CarLifeSource.sourceSize(1920, 720, 0))
        assertEquals(1920 to 720, CarLifeSource.sourceSize(1920, 720, 1080))
        assertEquals(1280 to 480, CarLifeSource.sourceSize(1920, 720, 480))
        assertEquals("竖屏也按短边算", 720 to 1280, CarLifeSource.sourceSize(1080, 1920, 720))
    }

    @Test
    fun `limited sizes stay even for the encoder`() {
        val (w, h) = CarLifeSource.sourceSize(1366, 768, 720)
        assertEquals(0, w % 2)
        assertEquals(720, h)
    }
}
