package dev.caraalink.video

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoLayerTest {
    private fun layer(w: Int, h: Int, scale: ScaleMode, mw: Int = 0, mh: Int = 0) =
        VideoLayer(w, h, mw, mh, scale, loading = "", onSurface = {}, onTouch = { _, _, _ -> })

    @Test
    fun scaling() {
        assertEquals(1280 to 720, layer(1920, 1080, ScaleMode.FIT).frameSize(1920, 720))
        assertEquals(1920 to 1080, layer(1920, 1080, ScaleMode.FILL).frameSize(1920, 720))
        assertEquals(1920 to 720, layer(1920, 1080, ScaleMode.STRETCH).frameSize(1920, 720))
    }

    @Test
    fun marginsAreCroppedAndTouchStaysInside() {
        val l = layer(1920, 1080, ScaleMode.FIT, mh = 360)
        assertEquals(1920 to 1080, l.frameSize(1920, 720))
        assertEquals(960 to 360, l.toSource(0.5f, 0.5f))
        assertEquals(0 to 0, l.toSource(-1f, 0f))
        assertEquals(1919 to 719, l.toSource(2f, 1f))
    }
}
