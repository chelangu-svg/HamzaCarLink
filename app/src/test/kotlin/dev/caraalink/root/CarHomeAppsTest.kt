package dev.caraalink.root

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.graphics.drawable.ColorDrawable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/** 电脑上的替身：CarWith 的名单缓存放在临时目录，脚本用真的 sh 执行，只是不需要 Root。 */
class FakeCarWith(private val context: Context) {
    val dir: File = Files.createTempDirectory("carwith").toFile()
    val cache = File(dir, "$KEY.0")
    val original = """{"code":"200","data":{"appWhiteList": [{"packageName":"com.autonavi.minimap","appCategory":0}],"other":1}}"""
    var commands = mutableListOf<String>()

    init {
        cache.writeText(original)
        File(dir, "journal").writeText("libcore.io.DiskLruCache\n1\n1\n1\n\nCLEAN $KEY ${original.toByteArray().size}\n")
        use()
    }

    fun use() { CarHomeApps.run = { exec(it) } }
    fun close() { CarHomeApps.run = { RootShell.run(it, 120) }; dir.deleteRecursively() }

    private fun exec(command: String): RootShell.Result {
        commands += command
        val p = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).apply { environment()["T_CACHE"] = dir.path; environment()["T_DIR"] = "$dir/state" }.start()
        val said = p.inputStream.bufferedReader().readText().trim()
        return RootShell.Result(p.waitFor(), said)
    }

    fun sh(args: String) = exec("sh src/main/assets/carwith-root.sh $args")
    fun added() = Regex("\"packageName\":\"([^\"]+)\",\"appName\"[^}]*\"appCategory\":(\\d+)").findAll(cache.readText()).associate { it.groupValues[1] to it.groupValues[2].toInt() }
    fun journal() = File(dir, "journal").readLines().last().substringAfterLast(' ').toLong()

    fun install(pkg: String, label: String, category: Int = ApplicationInfo.CATEGORY_UNDEFINED, color: Int = 0xFF3366CC.toInt()) {
        val pm = shadowOf(context.packageManager)
        val name = ComponentName(pkg, "$pkg.Main")
        pm.addActivityIfNotPresent(name)
        pm.addIntentFilterForActivity(name, IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER); addCategory(Intent.CATEGORY_DEFAULT) })
        pm.getInternalMutablePackageInfo(pkg).applicationInfo!!.apply { nonLocalizedLabel = label; this.category = category }
        pm.setApplicationIcon(pkg, ColorDrawable(color))
    }

    fun commonApps() {
        install("com.autonavi.minimap", "高德地图", ApplicationInfo.CATEGORY_MAPS, 0xFF2D7FF9.toInt())
        install("com.google.android.apps.maps", "谷歌地图", ApplicationInfo.CATEGORY_MAPS, 0xFF34A853.toInt())
        install("com.netease.cloudmusic", "网易云音乐", ApplicationInfo.CATEGORY_AUDIO, 0xFFDD3333.toInt())
        install("tv.danmaku.bili", "哔哩哔哩", ApplicationInfo.CATEGORY_VIDEO, 0xFFFB7299.toInt())
        install("com.tencent.mm", "微信", ApplicationInfo.CATEGORY_SOCIAL, 0xFF07C160.toInt())
        install("com.example.weather", "天气")
    }

    companion object { const val KEY = "4a4703f7413fb79316824c1c93f7b585" }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class CarHomeAppsTest {
    private val c: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var phone: FakeCarWith

    @Before fun setUp() { phone = FakeCarWith(c).apply { commonApps() } }
    @After fun tearDown() = phone.close()

    private val two = mapOf("com.google.android.apps.maps" to CarAppType.MAP, "com.tencent.mm" to CarAppType.OTHER)

    @Test fun `adding keeps the original list and writes each type`() {
        assertTrue(CarHomeApps.save(c, emptyMap(), two + ("tv.danmaku.bili" to CarAppType.VIDEO)).isSuccess)
        assertEquals(mapOf("com.google.android.apps.maps" to 0, "com.tencent.mm" to 17, "tv.danmaku.bili" to 2), phone.added())
        assertTrue("com.autonavi.minimap" in phone.cache.readText())
        assertEquals("缓存记录里的长度要跟着改", phone.cache.length(), phone.journal())
        org.json.JSONObject(phone.cache.readText())
        val s = CarHomeApps.status(c).getOrThrow()
        assertEquals(two + ("tv.danmaku.bili" to CarAppType.VIDEO), s.apps)
        assertTrue(s.cached && s.active && s.gone.isEmpty())
    }

    @Test fun `removing one leaves the others and removing all restores the file`() {
        CarHomeApps.save(c, emptyMap(), two).getOrThrow()
        CarHomeApps.save(c, two, two - "com.tencent.mm").getOrThrow()
        assertEquals(setOf("com.google.android.apps.maps"), phone.added().keys)
        CarHomeApps.save(c, two - "com.tencent.mm", emptyMap()).getOrThrow()
        assertEquals(phone.original, phone.cache.readText())
        assertFalse(File(phone.dir, "state").exists())
    }

    @Test fun `apps added by another app are seen and never overwritten`() {
        phone.sh("add com.example.weather=music")
        assertEquals(mapOf("com.example.weather" to CarAppType.MUSIC), CarHomeApps.status(c).getOrThrow().apps)
        val error = CarHomeApps.save(c, emptyMap(), two).exceptionOrNull()!!.message!!
        assertTrue(error, "其他应用修改" in error)
        assertEquals(setOf("com.example.weather"), phone.added().keys)
    }

    @Test fun `a failed save reports the reason and changes nothing`() {
        CarHomeApps.save(c, emptyMap(), two).getOrThrow()
        phone.cache.delete()
        val error = CarHomeApps.save(c, two, two - "com.tencent.mm").exceptionOrNull()!!.message!!
        assertTrue(error, error.startsWith("没找到 CarWith 的名单缓存"))
        assertEquals("记录的名单也要退回", two, CarHomeApps.status(c).getOrThrow().apps)
    }

    @Test fun `a list downloaded again is reported as inactive`() {
        CarHomeApps.save(c, emptyMap(), two).getOrThrow()
        phone.cache.writeText(phone.original)
        assertFalse(CarHomeApps.status(c).getOrThrow().active)
        CarHomeApps.save(c, two, two).getOrThrow()
        assertEquals(two.keys, phone.added().keys)
    }

    @Test fun `apps CarWith already lists are skipped and named`() {
        val note = CarHomeApps.save(c, emptyMap(), mapOf("com.autonavi.minimap" to CarAppType.MAP)).getOrThrow()
        assertTrue(note, "com.autonavi.minimap" in note)
    }

    @Test fun `uninstalled apps are recognised`() {
        phone.sh("set com.gone.app=map com.tencent.mm")
        assertEquals(setOf("com.gone.app"), CarHomeApps.status(c).getOrThrow().gone)
    }

    @Test fun `no root is explained`() {
        for (r in listOf(RootShell.Result(-1, "无法执行 su"), RootShell.Result(1, "Permission denied"), RootShell.Result(1, ""))) {
            CarHomeApps.run = { r }
            for (e in listOf(CarHomeApps.status(c), CarHomeApps.save(c, emptyMap(), two), CarHomeApps.diag(c)))
                assertTrue("未获得 Root 授权" in e.exceptionOrNull()!!.message!!)
        }
    }

    @Test fun `types are guessed and video is never the default`() {
        val guess = CarHomeApps.installed(c).associate { it.pkg to CarAppType.guess(c.packageManager, it) }
        assertEquals(CarAppType.MAP, guess["com.google.android.apps.maps"])
        assertEquals(CarAppType.MUSIC, guess["com.netease.cloudmusic"])
        assertEquals(CarAppType.VIDEO, guess["tv.danmaku.bili"])
        assertEquals(CarAppType.OTHER, guess["com.example.weather"])
        assertTrue(CarAppType.parkedOnly(ApplicationInfo.CATEGORY_GAME))
        assertFalse(CarAppType.parkedOnly(ApplicationInfo.CATEGORY_MAPS))
    }

    /** 少了它，循环里的 am 会把剩下的应用名读走，只处理第一个。 */
    @Test fun `am does not eat the list`() {
        assertTrue("am compat \$1 FORCE_RESIZE_APP \"\$p\" </dev/null" in File("src/main/assets/carwith-root.sh").readText())
    }
}
