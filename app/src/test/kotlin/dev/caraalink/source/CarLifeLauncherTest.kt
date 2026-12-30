package dev.caraalink.source

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageInfo
import android.content.pm.ApplicationInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class CarLifeLauncherTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun install(pkg: String, activity: String, action: String? = null) {
        val pm = shadowOf(context.packageManager)
        val app = ApplicationInfo().apply { packageName = pkg; enabled = true }
        pm.installPackage(PackageInfo().apply { packageName = pkg; applicationInfo = app })
        val name = ComponentName(pkg, activity)
        pm.addOrUpdateActivity(ActivityInfo().apply { packageName = pkg; this.name = activity; exported = true; applicationInfo = app })
        if (action != null) pm.addIntentFilterForActivity(name, IntentFilter(action).apply { addCategory(Intent.CATEGORY_DEFAULT) })
    }

    @Test fun `phone brands are always listed with a reason and the rest only when installed`() {
        val list = SourceCatalog.list(context)
        for (id in listOf(SourceId.CARWITH, SourceId.OPPO_CAR, SourceId.VIVO_JOVI, SourceId.HONOR_AUTO)) {
            val entry = list.first { it.id == id }
            assertTrue(!entry.ready && "手机自带，这台手机没有" in entry.note)
        }
        assertTrue(list.none { it.id == SourceId.SAMSUNG_CARLINK || it.id == SourceId.BAIDU_CARLIFE })
    }

    @Test fun `oppo is always listed and becomes selectable when the phone has it`() {
        fun entry() = SourceCatalog.list(context).first { it.id == SourceId.OPPO_CAR }
        assertTrue(!entry().ready && "OPPO" in entry().note)
        install("com.oplus.ocar", "com.oplus.ocar.CarlifeActivity")
        assertTrue(entry().ready)
        assertEquals("com.oplus.ocar.CarlifeActivity", CarLifeLauncher.intent(context, CarLifeApp.OPPO)!!.component!!.className)
    }

    @Test fun `vivo is opened through the first route the phone has`() {
        install("com.vivo.carlauncher", "com.vivo.Guide", "vivo.carlauncher.intent.action.WIRELESS_CONNECT_GUIDE")
        assertEquals(CarLifeLauncher.Availability.READY, CarLifeLauncher.check(context, CarLifeApp.VIVO))
        assertEquals("vivo.carlauncher.intent.action.WIRELESS_CONNECT_GUIDE", CarLifeLauncher.intent(context, CarLifeApp.VIVO)!!.action)
        assertTrue(SourceCatalog.list(context).first { it.id == SourceId.VIVO_JOVI }.ready)
    }

    @Test fun `honor without its carlife page is reported, not offered as ready`() {
        install("com.hihonor.auto", "com.hihonor.auto.Other")
        assertEquals(CarLifeLauncher.Availability.NO_ENTRY, CarLifeLauncher.check(context, CarLifeApp.HONOR))
    }

    @Test fun `root arguments are quoted`() {
        val i = Intent("a.b").setClassName("p.q", "p.q.R")
        assertEquals("'-a' 'a.b' '-n' 'p.q/p.q.R'", CarLifeLauncher.rootArguments(i))
    }

    @Test fun `every source in the registry has a constructor and a unique key`() {
        assertEquals(SourceId.entries.size, SourceId.entries.map { it.key }.toSet().size)
        assertEquals(CarLifeApp.entries.size, CarLifeApp.entries.map { it.source }.toSet().size)
    }
}
