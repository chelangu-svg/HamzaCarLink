package dev.caraalink.androidauto

import dev.caraalink.settings.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
class AndroidAutoTest {
    @Test fun `the generated certificate is kept, and a mismatched import is refused`() {
        val c = RuntimeEnvironment.getApplication()
        val first = PhoneCertificate.load(c)
        assertEquals(first.certificate, PhoneCertificate.load(c).certificate)
        fun pem(type: String, der: ByteArray) = "-----BEGIN $type-----\n${Base64.getMimeEncoder().encodeToString(der)}\n-----END $type-----\n"
        val a = SelfSignedCertificate.generate("a"); val b = SelfSignedCertificate.generate("b")
        val cert = pem("CERTIFICATE", a.certificate.encoded)
        assertThrows(IllegalArgumentException::class.java) { PhoneCertificate.import(c, listOf(cert, pem("PRIVATE KEY", b.keyPair.private.encoded))) }
        assertThrows(IllegalArgumentException::class.java) { PhoneCertificate.import(c, listOf(cert)) }
        assertFalse(PhoneCertificate.isImported(c))
        // PKCS#1 是去掉 26 字节 PKCS#8 头之后的部分。
        val pkcs1 = a.keyPair.private.encoded.let { it.copyOfRange(26, it.size) }
        PhoneCertificate.import(c, listOf(pem("RSA PRIVATE KEY", pkcs1), cert))
        assertEquals(a.certificate, PhoneCertificate.load(c).certificate)
        PhoneCertificate.removeImported(c)
        assertEquals(first.certificate, PhoneCertificate.load(c).certificate)
    }

    @Test fun `an old local output setting is carried over`() {
        val c = RuntimeEnvironment.getApplication()
        assertEquals(AppSettings.Output.AUTO, AppSettings.output(c))
        AppSettings.setPreferWireless(c, true)
        assertEquals(AppSettings.Output.CARBITLINK, AppSettings.output(c))
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(c).edit().putBoolean("output_local", true).commit()
        assertEquals(AppSettings.Output.LOCAL, AppSettings.output(c))
        AppSettings.setOutput(c, AppSettings.Output.ANDROID_AUTO)
        assertEquals(AppSettings.Output.ANDROID_AUTO, AppSettings.output(c))
    }
}
