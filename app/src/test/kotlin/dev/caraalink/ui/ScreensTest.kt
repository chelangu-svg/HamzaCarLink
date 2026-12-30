package dev.caraalink.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.media.ImageReader
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.assertIsSelected
import dev.caraalink.R
import dev.caraalink.settings.AppSettings
import dev.caraalink.source.SourceId
import dev.caraalink.ui.theme.BridgeTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w393dp-h851dp-xhdpi", application = android.app.Application::class)
class ScreensTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val menu = listOf(MenuItem("首页", R.drawable.ic_home), MenuItem("设置", R.drawable.ic_settings), MenuItem("关于", R.drawable.ic_info))
    private var tab by mutableStateOf<Int?>(null)
    private fun show(selected: Int? = null, content: @Composable () -> Unit) {
        tab = selected
        rule.setContent { BridgeTheme { GlassScaffold(menu, tab, { tab = it }, content) } }
    }

    /** 用硬件渲染截图，液态玻璃的模糊和折射才会画出来。 */
    private fun shot(name: String) {
        rule.waitForIdle()
        val v: View = rule.activity.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        ImageReader.newInstance(v.width, v.height, PixelFormat.RGBA_8888, 1).use { reader ->
            val node = RenderNode("shot").apply { setPosition(0, 0, v.width, v.height) }
            rule.runOnUiThread { v.draw(node.beginRecording()); node.endRecording() }
            HardwareRenderer().apply {
                setSurface(reader.surface)
                setContentRoot(node)
                createRenderRequest().setWaitForPresent(true).syncAndDraw()
            }
            reader.acquireNextImage().use { image ->
                val p = image.planes[0]
                val row = IntArray(v.width)
                for (y in 0 until v.height) {
                    for (x in 0 until v.width) {
                        val i = y * p.rowStride + x * p.pixelStride
                        fun c(o: Int) = p.buffer.get(i + o).toInt() and 0xFF
                        row[x] = android.graphics.Color.rgb(c(2), c(1), c(0)) // 测试环境的渲染器输出 BGR
                    }
                    b.setPixels(row, 0, v.width, 0, y, v.width, 1)
                }
            }
        }
        val f = File("build/screenshots/$name.png").apply { parentFile!!.mkdirs() }
        f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private val sources = listOf(Choice(SourceId.CARWITH, "小米 CarWith"), Choice(SourceId.TEST_PATTERN, "测试画面"))
    private fun model(ui: HomeUi, local: Boolean = false, wireless: Boolean = false) = HomeModel(
        ui, sources, SourceId.CARWITH, local, wireless, null, "1920 × 720", "30 fps")

    @Test
    fun homeIdle() {
        var started = 0
        show(0) { HomeScreen(model(homeUi(dev.caraalink.connection.ConnectionSnapshot())), HomeActions(onStart = { started++ })) }
        shot("home")
        rule.onNodeWithText("开始连接").performClick()
        assertEquals(1, started)
        rule.onNodeWithText("断开连接").assertDoesNotExist()
    }

    @Test
    fun homeConnected() {
        var stopped = 0
        show(0) { HomeScreen(model(HomeUi("已连接", "小米 CarWith 画面传输中", 4, true)), HomeActions(onStop = { stopped++ })) }
        shot("home-connected")
        rule.onNodeWithText("断开连接").performClick()
        assertEquals(1, stopped)
    }

    @Test
    fun choosingASettingSavesIt() {
        show(1) { SettingsScreen {} }
        shot("settings")
        rule.onNodeWithText("帧率").performClick()
        rule.onNodeWithText("60 帧").performClick()
        assertEquals(60, AppSettings.frameRateOverride(rule.activity))
        // 先滚到底再回来，让这一行停在屏幕上方，不被悬浮菜单挡住。
        rule.onNodeWithText("清空日志").performScrollTo()
        rule.onNodeWithText("断线重连").performScrollTo().performClick()
        assertEquals(false, AppSettings.autoReconnectUsb(rule.activity))
        rule.onNodeWithText("清空日志").performScrollTo().assertIsDisplayed()
        shot("settings-bottom")
    }

    @Test
    @Config(qualifiers = "+night")
    fun homeDark() {
        show(0) { HomeScreen(model(HomeUi("已连接", "小米 CarWith 画面传输中", 4, true)), HomeActions()) }
        shot("home-dark")
    }

    @Test
    fun menuSwitchesByTapAndByDragging() {
        show(0) { Text(listOf("甲页", "乙页", "丙页")[tab ?: 0]) }
        rule.onNodeWithText("设置").performClick()
        rule.onNodeWithText("乙页").assertIsDisplayed()
        rule.onNodeWithText("设置").performTouchInput { down(center); repeat(10) { moveBy(Offset(width / 10f, 0f)) }; up() }
        rule.onNodeWithText("丙页").assertIsDisplayed()
        rule.onNodeWithText("关于").assertIsSelected()
        rule.onNodeWithText("关于").performTouchInput { down(center); repeat(10) { moveBy(Offset(-width * 0.3f, 0f)) }; up() }
        rule.onNodeWithText("甲页").assertIsDisplayed()
    }

    @Test
    fun lensShaderCompiles() {
        android.graphics.RuntimeShader(LENS).setFloatUniform("size", 300f, 66f)
    }

    @Test
    fun subPageHidesTheMenu() {
        show { Text("子页面") }
        rule.onNodeWithText("关于").assertDoesNotExist()
    }

    @Test
    fun launcherIcon() {
        val b = Bitmap.createBitmap(432, 432, Bitmap.Config.ARGB_8888)
        rule.activity.getDrawable(dev.caraalink.R.mipmap.ic_launcher)!!.apply { setBounds(0, 0, 432, 432); draw(Canvas(b)) }
        File("build/screenshots/icon.png").apply { parentFile!!.mkdirs() }.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val corner = b.getPixel(216, 40)
        org.junit.Assert.assertTrue("图标底色应为深蓝", android.graphics.Color.blue(corner) > android.graphics.Color.red(corner) * 2)
    }

    @Test fun calibration() { show { CalibrationScreen {} }; shot("calibration") }
    @Test fun root() { show { RootScreen {} }; shot("root") }
    @Test fun help() { show { HelpScreen {} }; shot("help") }
    @Test fun about() { show(2) { AboutScreen() }; shot("about") }
}
