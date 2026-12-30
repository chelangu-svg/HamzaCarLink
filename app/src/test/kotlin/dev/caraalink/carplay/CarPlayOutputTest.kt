package dev.caraalink.carplay

import android.content.ComponentName
import android.content.pm.PackageManager
import dev.caraalink.settings.AppSettings
import dev.caraalink.settings.AppSettings.Output
import dev.caraalink.source.SourceId
import io.github.hypercar.HyperCarRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class CarPlayOutputTest {
    private val app = RuntimeEnvironment.getApplication()

    @Test fun `without its native core CarPlay stays hidden and off`() {
        org.junit.Assume.assumeTrue(System.getProperty("hostCore") == null)
        assertFalse(CarPlayOutput.available)
        AppSettings.setOutput(app, Output.CARPLAY_WIRELESS)
        CarPlayOutput.restore(app)
        assertFalse("nothing was started", HyperCarRuntime.started)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, app.packageManager.getComponentEnabledSetting(
            ComponentName(app.packageName, "io.github.hypercar.autowake.CarBluetoothReceiver")))
    }

    @Test fun `our sources map to the ones the CarPlay module knows`() {
        assertEquals("carwith", CarPlayOutput.sourceKey(SourceId.CARWITH))
        assertEquals("carwith", CarPlayOutput.sourceKey(SourceId.OPPO_CAR))
        assertEquals("system_carlife", CarPlayOutput.sourceKey(SourceId.HONOR_AUTO))
        assertEquals("system_carlife", CarPlayOutput.sourceKey(SourceId.BAIDU_CARLIFE))
        assertNull(CarPlayOutput.sourceKey(SourceId.GOOGLE_MAPS))
    }

    @Test fun `sources an output cannot use are explained`() {
        assertNull(CarPlayOutput.unsupported(SourceId.CARWITH, wired = true))
        assertNull(CarPlayOutput.unsupported(SourceId.TEST_PATTERN, wired = true))
        assertNull(CarPlayOutput.unsupported(SourceId.OPPO_CAR, wired = true))
        assertNull(CarPlayOutput.unsupported(SourceId.VIVO_JOVI, wired = false))
        org.junit.Assert.assertNotNull(CarPlayOutput.unsupported(SourceId.VIVO_JOVI, wired = true))
        org.junit.Assert.assertNotNull(CarPlayOutput.unsupported(SourceId.TEST_PATTERN, wired = false))
    }
}
