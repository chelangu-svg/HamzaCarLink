package dev.caraalink.carplay

import android.graphics.Bitmap
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.media.ImageReader
import android.view.View
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import io.github.hypercar.HyperCarRuntime
import dev.caraalink.MainActivity
import dev.caraalink.settings.AppSettings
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

/** 用真正的协议核心（本机版）打开主程序，检查 CarPlay 的首页、设置和车型页。没有本机版时跳过。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w393dp-h851dp-xhdpi", application = android.app.Application::class)
class CarPlayScreenTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Before fun needsHostCore() = assumeTrue(System.getProperty("hostCore") != null)

    private fun open(output: AppSettings.Output, check: (ActivityScenario<MainActivity>) -> Unit) {
        AppSettings.setOutput(RuntimeEnvironment.getApplication(), output)
        ActivityScenario.launch(MainActivity::class.java).use { rule.waitForIdle(); check(it) }
        assertTrue(HyperCarRuntime.started)
    }

    private fun ActivityScenario<MainActivity>.shot(name: String) { rule.waitForIdle(); onActivity { save(it.window.decorView, name) } }
    private fun count(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size

    @Test fun wireless() = open(AppSettings.Output.CARPLAY_WIRELESS) { s ->
        s.shot("carplay-app-home")
        rule.onNode(hasText("设置") and hasClickAction()).performClick()
        s.shot("carplay-settings")
        assertTrue(count("码率") == 0 && count("自动连接") > 0)
        rule.onNode(hasText("最接近的车型", substring = true) and hasClickAction()).performScrollTo().performClick()
        s.shot("carplay-models")
        assertTrue(count("通用车型") > 0)
        assertTrue(count("HyperCar") == 0)
        rule.onNode(hasText("不知道选什么", substring = true) and hasClickAction()).performClick()
        s.shot("carplay-model-dialog")
        rule.onNode(hasText("选这个") and hasClickAction()).performClick()
        rule.waitUntil(5000) { count("清除配对记录") > 0 }
    }

    @Test fun wired() = open(AppSettings.Output.CARPLAY_WIRED) { s ->
        s.shot("carplay-app-wired")
        assertTrue(count("开始连接") > 0)
        rule.onNode(hasText("设置") and hasClickAction()).performClick()
        s.shot("carplay-settings-wired")
        assertTrue(count("从车机播放声音") > 0 && count("车型") == 0)
    }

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
