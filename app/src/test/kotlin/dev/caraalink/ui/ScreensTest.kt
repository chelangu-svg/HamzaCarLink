package dev.caraalink.ui

import org.junit.Assert.assertTrue
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.media.ImageReader
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.assertIsSelected
import dev.caraalink.R
import dev.caraalink.settings.AppSettings
import dev.caraalink.settings.AppSettings.Output
import dev.caraalink.source.SourceId
import io.github.hypercar.carplay.CarPlayControl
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
    private var sub by mutableStateOf<String?>(null)

    /** [tab] 为 null 时把内容当作子页面显示。 */
    private fun show(tab: Int? = null, content: @Composable () -> Unit) {
        sub = if (tab == null) "sub" else null
        showPages(tab ?: 0, content) { if (it == tab) content() }
    }

    private fun showPages(first: Int, subPage: @Composable () -> Unit = {}, page: @Composable (Int) -> Unit) =
        rule.setContent { BridgeTheme { GlassScaffold(menu, rememberPagerState(first) { menu.size }, sub, { subPage() }, page) } }

    /** 用硬件渲染截图，液态玻璃的模糊和折射才会画出来。 */
    private fun shot(name: String, v: View = rule.activity.window.decorView, idle: Boolean = true) {
        if (idle) rule.waitForIdle()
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
    private fun model(ui: HomeUi, output: Output = Output.CARBITLINK, wireless: Boolean = false) = HomeModel(
        ui, sources, SourceId.CARWITH, output, true, wireless, null, "1920 × 720", "30")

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
    fun homeAuto() {
        var picked = 0
        show(0) { HomeScreen(model(homeUi(dev.caraalink.connection.ConnectionSnapshot()), Output.AUTO), HomeActions(onPickCar = { picked++ })) }
        shot("home-auto")
        rule.onNodeWithText("附近的车机").performScrollTo().performClick()
        assertEquals(1, picked)
    }

    @Test
    fun nearbyCarsShareOneList() {
        val easy = NearbyCar(dev.caraalink.wireless.NearbyDevice("亿连示例", "02:00:00:00:00:01", true), false)
        val link = NearbyCar(dev.caraalink.wireless.NearbyDevice("CarLink 示例", "02:00:00:00:00:02", true), true)
        var pairing by mutableStateOf<String?>(null)
        val picked = mutableListOf<NearbyCar>()
        var code = ""
        show { Page("附近的车机", "请让车机停留在手机互联页面", {}) {
            NearbyCarList(listOf(link, easy), null, null, pairing, { picked += it; if (it.carLink) pairing = it.device.address }, { _, c -> code = c })
        } }
        rule.onNodeWithText("亿连示例").performClick()
        rule.onNodeWithText("CarLink 示例").performClick()
        assertEquals(listOf(easy, link), picked)
        rule.onNodeWithText("车机上的六位配对码").performTextInput("12a34 567")
        shot("nearby-pairing")
        rule.onNodeWithText("配对并连接").performClick()
        assertEquals("123456", code)
    }

    @Test
    fun homeConnected() {
        var stopped = 0
        show(0) { HomeScreen(model(HomeUi("已连接", "小米 CarWith 画面传输中", 4, true)), HomeActions(onStop = { stopped++ })) }
        shot("home-connected")
        rule.onNodeWithText("断开连接").performClick()
        assertEquals(1, stopped)
    }

    @Test fun `sound on the phone offers the bluetooth settings`() {
        var opened = 0
        show(0) { HomeScreen(model(HomeUi("已连接", "小米 CarWith 画面传输中", 4, true)).copy(bluetooth = "CAR-1234"), HomeActions(onBluetooth = { opened++ })) }
        shot("home-bluetooth")
        rule.onNodeWithText("CAR-1234").performScrollTo().performClick()
        assertEquals(1, opened)
    }

    @Test
    fun choosingASettingSavesIt() {
        show(1) { SettingsScreen(0) {} }
        shot("settings")
        rule.onNodeWithText("60").performScrollTo().performClick()
        assertEquals(60, AppSettings.frameRateOverride(rule.activity))
        // 先滚到底再回来，让这一行停在屏幕上方，不被悬浮菜单挡住。
        rule.onNodeWithText("清空日志").performScrollTo()
        rule.onNodeWithText("断线重连").performScrollTo().performClick()
        assertEquals(false, AppSettings.autoReconnectUsb(rule.activity))
        rule.onNodeWithText("清空日志").performScrollTo().assertIsDisplayed()
        shot("settings-bottom")
    }

    @Test
    fun settingsFollowTheChosenSource() {
        var revision by androidx.compose.runtime.mutableIntStateOf(0)
        val rows = listOf("分辨率", "画面比例", "谷歌地图界面大小", "视频直通（实验）", "音频输出", "悬浮窗权限")
        AppSettings.setSource(rule.activity, SourceId.CARWITH)
        show(1) { SettingsScreen(revision) {} }
        for ((source, shown) in listOf(
            SourceId.CARWITH to rows - "谷歌地图界面大小",
            SourceId.GOOGLE_MAPS to listOf("谷歌地图界面大小"),
            SourceId.ANDROID_AUTO to listOf("画面比例"),
            SourceId.TEST_PATTERN to emptyList(),
            SourceId.HONOR_AUTO to rows - "谷歌地图界面大小",
        )) {
            AppSettings.setSource(rule.activity, source)
            rule.runOnIdle { revision++ }
            rule.waitForIdle()
            for (row in rows) rule.onAllNodesWithText(row).assertCountEquals(if (row in shown) 1 else 0)
            for (row in listOf("帧率", "触控校准", "断线重连", "Root")) rule.onAllNodesWithText(row).assertCountEquals(1)
            if (source == SourceId.GOOGLE_MAPS) shot("settings-maps")
        }
    }

    @Test
    @Config(qualifiers = "+night")
    fun homeDark() {
        show(0) { HomeScreen(model(HomeUi("已连接", "小米 CarWith 画面传输中", 4, true)), HomeActions()) }
        shot("home-dark")
    }

    private fun carPlay(ui: HomeUi, output: Output, info: CarPlayInfo) = model(ui, output).copy(carPlayInfo = info)

    @Test
    fun carPlayHomeListsOnlyWhatIsMissing() {
        var asked: CarPlayControl.Need? = null
        val info = CarPlayInfo(listOf(CarPlayControl.Need.PERMISSIONS, CarPlayControl.Need.BLUETOOTH), model = "通用车型")
        show(0) { HomeScreen(carPlay(HomeUi("未连接", "点“开始连接”，再到车机上打开 CarPlay", 0, false), Output.CARPLAY_WIRELESS, info), HomeActions(onNeed = { asked = it })) }
        shot("carplay-wireless")
        rule.onNodeWithText("开始连接").assertIsDisplayed()
        rule.onNodeWithText("手机蓝牙").performScrollTo().performClick()
        assertEquals(CarPlayControl.Need.BLUETOOTH, asked)
        rule.onNodeWithText("手机 Wi-Fi").assertDoesNotExist()
    }

    @Test
    fun carPlayWiredUsesTheSameHome() {
        var stopped = 0
        show(0) { HomeScreen(carPlay(HomeUi("已连接", "拔线前请先点“断开连接”", 4, true), Output.CARPLAY_WIRED, CarPlayInfo()), HomeActions(onStop = { stopped++ })) }
        shot("carplay-wired")
        rule.onNodeWithText("断开连接").performClick()
        assertEquals(1, stopped)
        rule.onNodeWithText("车型").assertDoesNotExist()
    }

    private val names = listOf("甲页", "乙页", "丙页")

    @Test
    fun menuSwitchesByTapAndByDragging() {
        showPages(0) { Text(names[it]) }
        rule.onNodeWithText("设置").performClick()
        rule.onNodeWithText("乙页").assertIsDisplayed()
        rule.onNodeWithText("设置").performTouchInput { down(center); repeat(10) { moveBy(Offset(width / 10f, 0f)) }; up() }
        rule.onNodeWithText("丙页").assertIsDisplayed()
        rule.onNodeWithText("关于").assertIsSelected()
        rule.onNodeWithText("关于").performTouchInput { down(center); repeat(10) { moveBy(Offset(-width * 0.3f, 0f)) }; up() }
        rule.onNodeWithText("甲页").assertIsDisplayed()
    }

    @Test
    fun swipingThePageMovesTheMenuToo() {
        showPages(0) { Box(Modifier.fillMaxSize().testTag(names[it])) { Text(names[it]) } }
        rule.onNodeWithTag("甲页").performTouchInput { swipeLeft() }
        rule.onNodeWithText("乙页").assertIsDisplayed()
        rule.onNodeWithText("设置").assertIsSelected()
        rule.onNodeWithTag("乙页").performTouchInput { swipeLeft() }
        rule.onNodeWithText("关于").assertIsSelected()
        rule.onNodeWithTag("丙页").performTouchInput { swipeLeft() }
        rule.onNodeWithText("丙页").assertIsDisplayed()
        rule.onNodeWithTag("丙页").performTouchInput { swipeRight() }
        rule.onNodeWithText("设置").assertIsSelected()
    }

    @Test
    fun aShortSwipeReturnsToTheSamePage() {
        showPages(1) { Box(Modifier.fillMaxSize().testTag(names[it])) { Text(names[it]) } }
        rule.onNodeWithTag("乙页").performTouchInput { down(center); repeat(10) { moveBy(Offset(-width * 0.02f, 0f), 60) }; advanceEventTime(400); up() }
        rule.onNodeWithText("乙页").assertIsDisplayed()
        rule.onNodeWithText("设置").assertIsSelected()
    }

    @Test
    fun halfwayThroughASwipeBothPagesAreVisible() {
        showPages(0) { if (it == 0) HomeScreen(model(homeUi(dev.caraalink.connection.ConnectionSnapshot())), HomeActions()) else SettingsScreen(0) {} }
        rule.onRoot().performTouchInput { down(center); repeat(10) { moveBy(Offset(-width * 0.05f, 0f)) } }
        shot("swipe")
        rule.onRoot().performTouchInput { up() }
    }

    @Test
    fun returningFromASubPageKeepsTheTab() {
        showPages(1, { Text("子页面") }) { Text(names[it]) }
        rule.runOnIdle { sub = "x" }
        rule.onNodeWithText("子页面").assertIsDisplayed()
        rule.onNodeWithText("乙页").assertDoesNotExist()
        rule.runOnIdle { sub = null }
        rule.onNodeWithText("乙页").assertIsDisplayed()
        rule.onNodeWithText("设置").assertIsSelected()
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
    @Test fun rootOptionsFollowTheSourceAndTheSwitch() {
        org.robolectric.Shadows.shadowOf(rule.activity.packageManager).installPackage(android.content.pm.PackageInfo().apply {
            packageName = "com.miui.carlink"; applicationInfo = android.content.pm.ApplicationInfo().apply { packageName = "com.miui.carlink" }
        })
        AppSettings.setSource(rule.activity, SourceId.CARWITH)
        AppSettings.setRootEnabled(rule.activity, true)
        var opened: SettingsPage? = null
        var revision by mutableStateOf(0)
        show(1) { SettingsScreen(revision) { opened = it } }
        rule.onNodeWithText("清空日志").performScrollTo()
        shot("settings-root")
        rule.onNodeWithText("添加投屏应用").performScrollTo().performClick()
        assertEquals(SettingsPage.CAR_APPS, opened)
        rule.onNodeWithText("保持后台运行").assertExists()
        rule.onNodeWithText("后台打开 CarWith").assertExists()
        rule.onNodeWithText("电池优化").assertDoesNotExist()
        AppSettings.setSource(rule.activity, SourceId.TEST_PATTERN); revision++
        rule.onNodeWithText("添加投屏应用").assertDoesNotExist()
        rule.onNodeWithText("使用 Root").performScrollTo().performClick()
        rule.onNodeWithText("保持后台运行").assertDoesNotExist()
        rule.onNodeWithText("电池优化").assertExists()
    }
    @Test fun withoutRootNothingElseIsOffered() {
        AppSettings.setSource(rule.activity, SourceId.CARWITH)
        show(1) { SettingsScreen(0) {} }
        rule.onNodeWithText("使用 Root").assertExists()
        rule.onNodeWithText("添加投屏应用").assertDoesNotExist()
        rule.onNodeWithText("投屏应用画面").assertDoesNotExist()
    }

    /** 在应用列表里滚到这一行再点它右边的按钮；[icon] 为 true 时点车机屏里的图标。 */
    private fun press(what: String, icon: Boolean = false) {
        val list = rule.onNode(androidx.compose.ui.test.hasScrollToNodeAction())
        if (icon) { list.performScrollToIndex(0); rule.onAllNodes(androidx.compose.ui.test.hasText(what))[0].performClick() }
        else { list.performScrollToNode(androidx.compose.ui.test.hasContentDescription(what)); rule.onNode(androidx.compose.ui.test.hasContentDescription(what)).performClick() }
        rule.waitForIdle()
    }

    /** 保存在自己的协程里跑，等待时要让主线程把它的后半段做完。 */
    private fun waitLeft(done: () -> Boolean) = rule.waitUntil(8000) { org.robolectric.shadows.ShadowLooper.idleMainLooper(); done() }

    private fun waitFor(text: String) = rule.waitUntil(8000) { rule.onAllNodes(androidx.compose.ui.test.hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }

    @Test fun addingChangingAndRestoringCarApps() {
        val phone = dev.caraalink.root.FakeCarWith(rule.activity).apply { commonApps() }
        try {
            phone.sh("set com.netease.cloudmusic=music")
            var left = 0
            var casting = false
            var shown by mutableStateOf(0)
            show { androidx.compose.runtime.key(shown) { CarHomeAppsScreen({ left++ }) { casting } } }
            waitFor("高德地图")
            rule.onNodeWithText("保存").assertDoesNotExist()
            press("添加哔哩哔哩")
            rule.onNodeWithText("仅停车时可用", substring = true).assertExists()
            rule.onAllNodes(androidx.compose.ui.test.hasText("类型")).fetchSemanticsNodes().let { assertEquals("视频应用不能改类型", 0, it.size) }
            press("添加谷歌地图")
            press("网易云音乐", icon = true)
            rule.onNodeWithText("音乐").assertIsDisplayed()
            press("谷歌地图", icon = true)
            shot("car-apps-type")
            rule.onNode(androidx.compose.ui.test.hasScrollToNodeAction()).performTouchInput { down(center); moveBy(Offset(0f, 900f)); moveBy(Offset(0f, 900f)); up() }
            shot("car-apps")
            press("谷歌地图", icon = true)
            rule.onNodeWithText("其他").performClick()
            casting = true
            rule.onNodeWithText("保存").performClick()
            waitFor("请先断开连接")
            shot("car-apps-refused")
            rule.onNodeWithText("知道了").performClick()
            casting = false
            rule.onNodeWithText("保存").performClick()
            waitLeft { left == 1 }
            assertEquals(mapOf("com.netease.cloudmusic" to 1, "com.google.android.apps.maps" to 17, "tv.danmaku.bili" to 2), phone.added())

            shown++
            waitFor("高德地图")
            rule.onNodeWithText("保存").assertDoesNotExist()
            for (n in listOf("网易云音乐", "谷歌地图", "哔哩哔哩")) press("移除$n")
            rule.onNodeWithText("保存并还原").performClick()
            waitLeft { left == 2 }
            assertEquals(phone.original, phone.cache.readText())
        } finally { phone.close() }
    }
    @Test @Config(qualifiers = "+night") fun carAppsDark() {
        val phone = dev.caraalink.root.FakeCarWith(rule.activity).apply { commonApps() }
        try {
            phone.sh("set com.netease.cloudmusic=music com.google.android.apps.maps=map")
            show { CarHomeAppsScreen({}) { false } }
            waitFor("高德地图")
            shot("car-apps-dark")
        } finally { phone.close() }
    }
    @Test fun carAppsWithoutRootExplainsAndCannotSave() {
        val phone = dev.caraalink.root.FakeCarWith(rule.activity).apply { commonApps() }
        dev.caraalink.root.CarHomeApps.run = { dev.caraalink.root.RootShell.Result(-1, "无法执行 su") }
        try {
            show { CarHomeAppsScreen({}) { false } }
            waitFor("未获得 Root 授权")
            shot("car-apps-noroot")
            rule.onNodeWithText("高德地图").assertDoesNotExist()
            rule.onNodeWithText("保存").assertDoesNotExist()
            phone.use()
            rule.onNodeWithText("重试").performClick()
            waitFor("高德地图")
        } finally { phone.close() }
    }
    @Test fun help() { show { HelpScreen(dev.caraalink.source.SourceId.CARWITH, dev.caraalink.settings.AppSettings.Output.CARBITLINK) {} }; shot("help") }
    @Test fun settingsFollowThePhoneBrand() {
        org.robolectric.shadows.ShadowBuild.setManufacturer("HONOR"); org.robolectric.shadows.ShadowBuild.setBrand("HONOR")
        AppSettings.setSource(rule.activity, SourceId.HONOR_AUTO)
        show(1) { SettingsScreen(0) {} }
        rule.onNodeWithText("应用启动管理").assertExists()
        rule.onNodeWithText("MagicOS 需要单独允许", substring = true).assertExists()
        rule.onNodeWithText("HyperOS", substring = true).assertDoesNotExist()
        rule.onNodeWithText("CarWith", substring = true).assertDoesNotExist()
        rule.onNodeWithText("应用启动管理").performScrollTo()
        shot("settings-honor")
    }
    @Test fun helpAndroidAuto() {
        show { HelpScreen(dev.caraalink.source.SourceId.ANDROID_AUTO, dev.caraalink.settings.AppSettings.Output.AUTO) {} }
        rule.onNodeWithText("打开 Android Auto 设置").assertExists()
        shot("help-aa")
    }
    /** 首页用短名字，字体调大也放得下；菜单里还是全名。 */
    @Test fun homeUsesShortSourceNames() {
        org.robolectric.RuntimeEnvironment.setFontScale(1.3f)
        val now = androidx.compose.runtime.mutableStateOf(SourceId.CARWITH)
        show(0) { HomeScreen(model(homeUi(dev.caraalink.connection.ConnectionSnapshot()), Output.ANDROID_AUTO).copy(source = now.value), HomeActions()) }
        shot("home-large")
        for ((id, name) in listOf(SourceId.CARWITH to "小米", SourceId.OPPO_CAR to "OPPO", SourceId.VIVO_JOVI to "vivo", SourceId.HONOR_AUTO to "荣耀", SourceId.SAMSUNG_CARLINK to "三星",
            SourceId.BAIDU_CARLIFE to "百度", SourceId.GOOGLE_MAPS to "谷歌地图", SourceId.ANDROID_AUTO to "Auto", SourceId.TEST_PATTERN to "测试画面")) {
            now.value = id
            rule.onNodeWithText("$name ▾").assertExists()
        }
        rule.onNodeWithText("Android Auto ▾").assertExists()
        now.value = SourceId.CARWITH
        rule.onNodeWithText("小米 ▾").performClick()
        rule.onNodeWithText("小米 CarWith").assertExists()
        shot("sheet-source")
    }
    @Test fun theEndsOfTheRoadOpenTheChoices() {
        var output: Output? = null
        show(0) { HomeScreen(model(homeUi(dev.caraalink.connection.ConnectionSnapshot())), HomeActions(onOutput = { output = it })) }
        rule.onNodeWithText("CarBitLink ▾").performClick()
        rule.onNodeWithText("无线 CarPlay").assertExists()
        rule.waitForIdle()
        shot("sheet")
        rule.onNodeWithText("Android Auto 车机").performClick()
        assertEquals(Output.ANDROID_AUTO, output)
        rule.onNodeWithText("无线 CarPlay").assertDoesNotExist()
    }
    @Test @Config(qualifiers = "+night") fun settingsDark() { show(1) { SettingsScreen(0) {} }; shot("settings-dark") }
    @Test fun settingsCarWith() { AppSettings.setSource(rule.activity, SourceId.CARWITH); show(1) { SettingsScreen(0) {} }; shot("settings-carwith") }
    /** 点另一个选项时，色块要滑过去，而不是直接跳过去。 */
    @Test fun theChosenBlockSlides() {
        AppSettings.setSource(rule.activity, SourceId.CARWITH)
        show(1) { SettingsScreen(0) {} }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithText("60").performClick()
        for (i in 0..12) { rule.mainClock.advanceTimeBy(48); shot("slide-$i", idle = false) }
        rule.mainClock.autoAdvance = true
        val frame = { i: Int -> File("build/screenshots/slide-$i.png").readBytes() }
        assertTrue("途中应该有中间位置", !frame(2).contentEquals(frame(0)) && !frame(2).contentEquals(frame(12)))
    }
    @Test fun about() { show(2) { AboutScreen() }; shot("about") }
    /** 一行字变两行、按钮换掉时，下面的内容要平滑移动，不能一下跳过去。 */
    @Test fun theBlueAreaGrowsSmoothly() {
        val short = model(HomeUi("未连接", "点“开始连接”", 0, false), Output.CARPLAY_WIRED)
        var now by mutableStateOf(short)
        show(0) { HomeScreen(now, HomeActions()) }
        rule.waitForIdle()
        val top = { rule.onNodeWithText("连接帮助").fetchSemanticsNode().positionInRoot.y }
        val before = top()
        rule.mainClock.autoAdvance = false
        now = short.copy(ui = HomeUi("连接失败", "车机没有响应。请检查数据线是否插好，车机是否停在手机互联页面，然后再试一次；仍然不行时换一根数据线", 0, false, true), notice = "请先断开再试")
        val seen = (0..16).map { i -> rule.mainClock.advanceTimeBy(48); shot("grow-$i", idle = false); top() }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        val after = top()
        assertTrue("应该变高：$before → $after", after > before + 40)
        assertTrue("途中应有多个中间位置：$seen", seen.distinct().count { it > before + 1 && it < after - 1 } >= 4)
        assertTrue("不能倒退：$seen", seen.zipWithNext().all { (a, b) -> b >= a - 1 })
        rule.onNodeWithText("未连接").assertDoesNotExist()
    }
    @Test fun rapidChangesEndOnTheLatestText() {
        var text by mutableStateOf("正在识别车机")
        show(2) { FadeText(text, style = androidx.compose.ui.text.TextStyle.Default, color = androidx.compose.ui.graphics.Color.Black) }
        rule.mainClock.autoAdvance = false
        for (t in listOf("正在握手", "正在协商", "已连接")) { text = t; rule.mainClock.advanceTimeBy(60) }
        rule.mainClock.autoAdvance = true
        rule.onNodeWithText("已连接").assertIsDisplayed()
    }
    @Test fun runningNumbersDoNotFlicker() {
        assertTrue(sameWords("12%", "13%") && sameWords("5 秒后重试", "14 秒后重试") && !sameWords("检查", "检查中…"))
    }
    /** 面板打开时点外面或按返回键都能关掉，读屏软件读不到后面的页面。 */
    @Test fun theGlassSheetClosesFromOutsideAndByBack() {
        show(0) { HomeScreen(model(homeUi(dev.caraalink.connection.ConnectionSnapshot())), HomeActions()) }
        for (close in listOf<() -> Unit>({ rule.onRoot().performTouchInput { down(Offset(width / 2f, 60f)); up() } }, { rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() } })) {
            rule.onNodeWithText("小米 ▾").performClick()
            rule.onNodeWithText("车联来源").assertIsDisplayed()
            rule.onNodeWithText("连接帮助").assertDoesNotExist()
            rule.onNodeWithText("关于").assertDoesNotExist()
            close()
            rule.onNodeWithText("车联来源").assertDoesNotExist()
            rule.onNodeWithText("关于").assertIsDisplayed()
        }
    }
    @Test @Config(qualifiers = "+night") fun sheetDark() {
        show(0) { HomeScreen(model(homeUi(dev.caraalink.connection.ConnectionSnapshot())), HomeActions()) }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithText("CarBitLink ▾").performClick()
        for (i in 0..12) { rule.mainClock.advanceTimeBy(48); shot("rise-$i", idle = false) }
        rule.mainClock.autoAdvance = true
        shot("sheet-dark")
    }
    @Test fun confirmingInTheGlassDialog() {
        var confirmed = 0
        var open by mutableStateOf(true)
        show(1) { SettingsScreen(0) {}; if (open) GlassDialog("清除配对记录？", "清除", { open = false }, { confirmed++ }) { Text("清除后，请在车机上也删除这台手机，再重新配对。手机系统的蓝牙配对不受影响。") } }
        rule.waitForIdle()
        shot("dialog")
        rule.onNodeWithText("清除").performClick()
        assertEquals(1, confirmed)
        rule.onNodeWithText("取消").assertDoesNotExist()
    }
    /** 往下滑以后返回按钮仍浮在左上角，顶上出现玻璃条。 */
    @Test fun backStaysWhileScrolling() {
        var back = 0
        show { HelpScreen(SourceId.CARWITH, Output.CARBITLINK) { back++ } }
        rule.onRoot().performTouchInput { swipeUp(durationMillis = 600) }
        shot("help-scrolled")
        rule.onNodeWithContentDescription("返回").assertIsDisplayed().performClick()
        assertEquals(1, back)
    }
    @Test fun homeScrolled() {
        show(0) { HomeScreen(carPlay(HomeUi("未连接", "点“开始连接”，再到车机上打开 CarPlay", 0, false), Output.CARPLAY_WIRELESS, CarPlayInfo(listOf(CarPlayControl.Need.PERMISSIONS, CarPlayControl.Need.BLUETOOTH, CarPlayControl.Need.WIFI), model = "通用车型")), HomeActions()) }
        rule.onRoot().performTouchInput { swipeUp(durationMillis = 600) }
        shot("home-scrolled")
    }
    @org.junit.After fun noTipLeft() = Tips.clear()
    /** 提示停在菜单上方，新的替换旧的，几秒后自己消失。 */
    @Test fun tipsReplaceEachOtherAndLeave() {
        AppSettings.setSource(rule.activity, SourceId.CARWITH)
        show(1) { SettingsScreen(0) {} }
        rule.mainClock.autoAdvance = false
        Tips.show("这台手机没有这个页面"); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(500)
        Tips.show("日志已清空"); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("这台手机没有这个页面").assertDoesNotExist()
        val tip = rule.onNodeWithText("日志已清空").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("不能盖住菜单", tip.bottom <= rule.onNodeWithText("关于").fetchSemanticsNode().boundsInRoot.top)
        shot("tip", idle = false)
        rule.mainClock.advanceTimeBy(6000)
        rule.onNodeWithText("日志已清空").assertDoesNotExist()
        rule.mainClock.autoAdvance = true
        assertTrue(tipMillis("短") == 2000L && tipMillis("长".repeat(200)) == 5000L)
    }
    @Test fun previewExitFadesAndComesBack() {
        var touches by androidx.compose.runtime.mutableIntStateOf(0)
        var exits = 0
        rule.setContent { BridgeTheme { Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFF7FA58A))) { PreviewControls(touches) { exits++ } } } }
        rule.mainClock.autoAdvance = false
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithContentDescription("退出预览").assertIsDisplayed()
        shot("preview-exit", idle = false)
        rule.mainClock.advanceTimeBy(4500)
        rule.onNodeWithContentDescription("退出预览").assertDoesNotExist()
        touches++; androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithContentDescription("退出预览").performClick()
        rule.mainClock.advanceTimeBy(100)
        assertEquals(1, exits)
        rule.mainClock.autoAdvance = true
    }
    @Test fun backToTop() {
        AppSettings.setSource(rule.activity, SourceId.CARWITH)
        show(1) { SettingsScreen(0) {} }
        repeat(4) { rule.onRoot().performTouchInput { swipeUp(durationMillis = 300) } }
        rule.onNodeWithContentDescription("回到顶部").assertDoesNotExist()
        rule.mainClock.autoAdvance = false
        rule.onRoot().performTouchInput { swipe(center, center + Offset(0f, 260f), 300) }
        rule.mainClock.advanceTimeBy(700)
        shot("to-top", idle = false)
        rule.onNodeWithContentDescription("回到顶部").assertIsDisplayed().performClick()
        rule.mainClock.advanceTimeBy(1500)
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        rule.onNodeWithText("当前来源为", substring = true).assertIsDisplayed()
        rule.onNodeWithContentDescription("回到顶部").assertDoesNotExist()
    }
    /** 连通时有一道光沿路滑过，放完就恢复原样；已经连着再进来不重放。 */
    @Test fun theRoadShinesOnceWhenConnected() {
        var now by mutableStateOf(model(HomeUi("正在连接", "等待车机响应", 3, true)))
        show(0) { HomeScreen(now, HomeActions()) }
        rule.mainClock.autoAdvance = false
        rule.mainClock.advanceTimeBy(300)
        now = model(HomeUi("已连接", "小米 CarWith 画面传输中", 4, true))
        for (i in 0..24) { rule.mainClock.advanceTimeBy(80); shot("shine-$i", idle = false) }
        rule.mainClock.autoAdvance = true
        val frame = { i: Int -> File("build/screenshots/shine-$i.png").readBytes() }
        assertTrue(!frame(8).contentEquals(frame(24)) && !frame(14).contentEquals(frame(24)))
        assertTrue(frame(23).contentEquals(frame(24)))
    }
}
