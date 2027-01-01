package dev.caraalink.phone

import dev.caraalink.root.RootTweak
import dev.caraalink.settings.AppSettings
import dev.caraalink.settings.AppSettings.Output
import dev.caraalink.source.SourceCatalog
import dev.caraalink.source.SourceId
import dev.caraalink.ui.helpFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowBuild

@RunWith(RobolectricTestRunner::class)
class PhoneBrandTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun phone(maker: String, brand: String = maker) { ShadowBuild.setManufacturer(maker); ShadowBuild.setBrand(brand) }

    @Test fun brandsAreRecognised() {
        assertEquals(PhoneBrand.XIAOMI, PhoneBrand.of("Xiaomi", "Redmi"))
        assertEquals(PhoneBrand.OPPO, PhoneBrand.of("OnePlus", "OnePlus"))
        assertEquals(PhoneBrand.VIVO, PhoneBrand.of("vivo", "iQOO"))
        // 早期荣耀手机的制造商写的是 HUAWEI。
        assertEquals(PhoneBrand.HONOR, PhoneBrand.of("HUAWEI", "HONOR"))
        assertEquals(PhoneBrand.OTHER, PhoneBrand.of("Google", "google"))
        assertEquals("realme UI", PhoneBrand.OPPO.systemName("realme", "realme"))
        assertEquals("ColorOS", PhoneBrand.OPPO.systemName("OPPO", "OPPO"))
    }

    @Test fun theFirstSourceIsTheOneThisPhoneHas() {
        phone("OPPO")
        assertEquals(SourceId.OPPO_CAR, AppSettings.source(context))
        assertEquals(SourceId.OPPO_CAR, SourceCatalog.list(context).first().id)
        phone("HONOR")
        assertEquals(SourceId.HONOR_AUTO, AppSettings.source(context))
        phone("Google")
        assertEquals(SourceId.TEST_PATTERN, AppSettings.source(context))
        AppSettings.setSource(context, SourceId.CARWITH)
        assertEquals(SourceId.CARWITH, AppSettings.source(context))
    }

    @Test fun otherSystemsAreNeverNamed() {
        val names = listOf("HyperOS", "MIUI", "ColorOS", "OriginOS", "MagicOS", "One UI")
        for (p in PhoneBrand.entries) for (s in SourceId.entries) for (o in Output.entries) {
            val own = p.systemName("x", "x")
            val text = helpFor(s, o, p, own).joinToString { x -> x.items.joinToString { it.title + it.text } }
            names.filter { it != own }.forEach { assertFalse("$p/$s/$o 提到了 $it", it in text) }
        }
        assertNull(PhoneBrand.OTHER.background)
    }

    @Test fun rootCommandsMatchThePhone() {
        assertTrue(RootTweak.all("p", "CarWith", true).last().apply.contains("10021"))
        val oppo = RootTweak.all("p", "Car+", false)
        assertFalse(oppo.any { "10021" in it.apply + it.revert + it.why || "CarWith" in it.title })
        assertEquals(1, RootTweak.all("p", null, true).size)
    }
}
