package dev.caraalink

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.caraalink.update.Updater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 用真实安装包验证应用内更新的核对。事先把四个包推到 /data/local/tmp/up/，没有就跳过。 */
@RunWith(AndroidJUnit4::class)
class UpdaterTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun apk(name: String) = File(context.filesDir, "updates/update.apk").also {
        val from = File("/data/local/tmp/up/$name.apk")
        assumeTrue(from.canRead())
        it.parentFile!!.mkdirs()
        from.copyTo(it, overwrite = true)
    }

    @Test fun newerWithTheSameSignatureIsAccepted() = assertNull(Updater.inspect(context, apk("newer")))
    @Test fun sameVersionIsRejected() = assertTrue(Updater.inspect(context, apk("same"))!!.contains("并不比现在的新"))
    @Test fun anotherSignatureIsRejected() = assertTrue(Updater.inspect(context, apk("other-key"))!!.contains("签名"))
    @Test fun anotherAppIsRejected() = assertTrue(Updater.inspect(context, apk("other-app"))!!.contains("不是 HamzaCarLink"))

    @Test fun systemInstallerCanReadThePackage() {
        val intent = Updater.installIntent(context, apk("newer"))
        assertEquals("content", intent.data!!.scheme)
        assertTrue(context.packageManager.queryIntentActivities(intent, 0).isNotEmpty())
        assertTrue(context.contentResolver.openInputStream(intent.data!!)!!.use { it.read() } == 'P'.code)
    }
}
