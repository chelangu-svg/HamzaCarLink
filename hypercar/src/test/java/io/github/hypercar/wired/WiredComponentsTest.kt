package io.github.hypercar.wired

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** 组件文件不在仓库里，只有放好之后才检查。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class WiredComponentsTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test fun `every phone gets the component built for its own kernel`() {
        val kernels = context.assets.list("wired/kernels").orEmpty().map { it.substringBefore('/') }.distinct()
        assumeTrue(kernels.isNotEmpty())
        for (kernel in kernels) {
            val dir = WiredComponents.unpack(context, kernel)!!
            val module = File(dir, "modules/carplay_gadget.ko").readBytes()
            assertArrayEquals(context.assets.open("wired/kernels/$kernel/carplay_gadget.ko").readBytes(), module)
            assertTrue("built for another kernel: $kernel", String(module, Charsets.ISO_8859_1).contains("vermagic=$kernel "))
            assertTrue(File(dir, "deploy.sh").isFile)
        }
        assertEquals("MIX Flip 2 and Find N3", 2, kernels.size)
    }

    @Test fun `other kernels get the tools but never a foreign module`() {
        for (kernel in listOf("", "5.15.197", "6.6.118-android15-8-other")) {
            val dir = WiredComponents.unpack(context, kernel)
            if (context.assets.list("wired/bin").isNullOrEmpty()) { assertNull(dir); continue }
            assertTrue(File(dir, "bin/carplay-usbd").isFile)
            assertFalse(File(dir, "modules/carplay_gadget.ko").exists())
        }
    }

    @Test fun `the test card declares a level the picture fits in`() {
        assertEquals(android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel31, WiredTestPatternEncoder.avcLevel(800, 456, 30))
        assertEquals(android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel4, WiredTestPatternEncoder.avcLevel(1152, 1136, 30))
        assertEquals(android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel51, WiredTestPatternEncoder.avcLevel(2560, 1440, 30))
    }
}
