package dev.caraalink.carplay

import android.graphics.Bitmap
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.media.ImageReader
import android.view.View
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ActivityScenario
import io.github.hypercar.HyperCarRuntime
import io.github.hypercar.ui.MainActivity
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 用真正的协议核心（本机版）启动 CarPlay 模块并打开它的页面。没有本机版时跳过。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w393dp-h851dp-xhdpi", application = android.app.Application::class)
class CarPlayScreenTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Before fun needsHostCore() = assumeTrue(System.getProperty("hostCore") != null)

    private fun open(wired: Boolean, shot: String, title: String) {
        HyperCarRuntime.start(RuntimeEnvironment.getApplication(), wired, "carwith")
        assertTrue(HyperCarRuntime.started)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            rule.waitForIdle()
            scenario.onActivity { save(it.window.decorView, shot) }
            assertTrue(title, rule.onAllNodesWithText(title, substring = true).fetchSemanticsNodes().isNotEmpty())
        }
    }

    @Test fun wireless() = open(false, "carplay-wireless", "无线 CarPlay")

    @Test fun wired() = open(true, "carplay-wired", "有线 CarPlay")

    private fun save(v: View, name: String) = ImageReader.newInstance(v.width, v.height, PixelFormat.RGBA_8888, 1).use { reader ->
        val node = RenderNode(name).apply { setPosition(0, 0, v.width, v.height) }
        v.draw(node.beginRecording()); node.endRecording()
        HardwareRenderer().apply {
            setSurface(reader.surface)
            setContentRoot(node)
            createRenderRequest().setWaitForPresent(true).syncAndDraw()
        }
        reader.acquireLatestImage().use { img ->
            val b = Bitmap.createBitmap(img.planes[0].rowStride / 4, v.height, Bitmap.Config.ARGB_8888)
            b.copyPixelsFromBuffer(img.planes[0].buffer)
            File("build/screenshots").mkdirs()
            File("build/screenshots/$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
