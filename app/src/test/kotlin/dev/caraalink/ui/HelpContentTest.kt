package dev.caraalink.ui

import dev.caraalink.settings.AppSettings.Output
import dev.caraalink.source.CarLifeApp
import dev.caraalink.source.SourceId
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HelpContentTest {
    private fun text(s: SourceId, o: Output) = helpFor(s, o).joinToString("\n") { x -> x.title + x.items.joinToString("\n") { it.title + it.text } }

    @Test fun onlyTheChosenSourceIsMentioned() {
        val names = CarLifeApp.entries.associate { it.source to it.label } + (SourceId.GOOGLE_MAPS to "谷歌地图")
        for (s in SourceId.entries) for (o in Output.entries) {
            // 厂商自己的菜单里就叫“百度 CarLife+”，照抄的步骤不算。
            val t = text(s, o).replace(CarLifeApp.entries.firstOrNull { it.source == s }?.guide ?: "\u0000", "")
            // “这个组合用不了”要说明哪些来源可以用；无线 CarLink 是车机协议，和三星 Carlink 只差大小写。
            if ("这个组合用不了" in t) continue
            names.filterKeys { it != s }.values.forEach { assertFalse("$s/$o 提到了 $it", it in t) }
        }
    }

    @Test fun androidAutoExplainsThePhoneSettings() {
        val t = text(SourceId.ANDROID_AUTO, Output.CARBITLINK)
        assertTrue("版本" in t && "启动车机服务器" in t)
        assertFalse("音频输出方式" in t)
        assertFalse("启动车机服务器" in text(SourceId.CARWITH, Output.ANDROID_AUTO))
    }

    @Test fun everyCombinationHasAllSections() {
        for (s in SourceId.entries) for (o in Output.entries) assertTrue("$s/$o", helpFor(s, o).size == 3 && helpFor(s, o).all { it.items.isNotEmpty() })
    }

    @Test fun wiredCarPlayWarnsBeforeUnplugging() {
        assertTrue("断开连接" in text(SourceId.CARWITH, Output.CARPLAY_WIRED))
        assertFalse("CarPlay 图标" in text(SourceId.GOOGLE_MAPS, Output.CARPLAY_WIRED).substringBefore("遇到问题"))
    }
}
