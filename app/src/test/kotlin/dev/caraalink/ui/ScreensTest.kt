package dev.caraalink.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
@Config(sdk = [34], qualifiers = "w393dp-h851dp-xhdpi", application = android.app.Application::class)
class ScreensTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun show(content: @Composable () -> Unit) = rule.setContent { BridgeTheme(content) }

    private fun shot(name: String) {
        rule.waitForIdle()
        val v: View = rule.activity.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread { v.draw(Canvas(b)) }
        val f = File("build/screenshots/$name.png").apply { parentFile!!.mkdirs() }
        f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private val sources = listOf(Choice(SourceId.CARWITH, "小米 CarWith"), Choice(SourceId.TEST_PATTERN, "测试画面"))
    private fun model(ui: HomeUi, local: Boolean = false, wireless: Boolean = false) = HomeModel(
        ui, sources, SourceId.CARWITH, local, wireless, null, "1920 × 720", "30 fps")

    @Test
    fun homeIdle() {
        var started = 0
        show { HomeScreen(model(homeUi(dev.caraalink.connection.ConnectionSnapshot())), HomeActions(onStart = { started++ })) }
        shot("home")
        rule.onNodeWithText("开始连接").performClick()
        assertEquals(1, started)
        rule.onNodeWithText("断开连接").assertDoesNotExist()
    }

    @Test
    fun homeConnected() {
        var stopped = 0
        show { HomeScreen(model(HomeUi("已连接", "小米 CarWith 画面传输中", 4, true)), HomeActions(onStop = { stopped++ })) }
        shot("home-connected")
        rule.onNodeWithText("断开连接").performClick()
        assertEquals(1, stopped)
    }

    @Test
    fun choosingASettingSavesIt() {
        show { SettingsScreen {} }
        shot("settings")
        rule.onNodeWithText("帧率").performClick()
        rule.onNodeWithText("60 帧").performClick()
        assertEquals(60, AppSettings.frameRateOverride(rule.activity))
        rule.onNodeWithText("断线重连").performScrollTo().performClick()
        assertEquals(false, AppSettings.autoReconnectUsb(rule.activity))
        rule.onNodeWithText("清空日志").performScrollTo().assertIsDisplayed()
        shot("settings-bottom")
    }

    @Test
    @Config(qualifiers = "+night")
    fun homeDark() {
        show { androidx.compose.foundation.layout.Box { HomeScreen(model(HomeUi("已连接", "小米 CarWith 画面传输中", 4, true)), HomeActions())
            BottomNav(listOf("首页", "设置", "关于"), 0, androidx.compose.ui.Modifier.align(androidx.compose.ui.Alignment.BottomCenter)) {} } }
        shot("home-dark")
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
    @Test fun about() { show { AboutScreen() }; shot("about") }
}
