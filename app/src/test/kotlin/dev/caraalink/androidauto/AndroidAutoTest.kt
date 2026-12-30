package dev.caraalink.androidauto

import aap_protobuf.service.media.shared.message.MediaCodecTypeOuterClass.MediaCodecType
import aap_protobuf.service.media.sink.message.VideoCodecResolutionTypeOuterClass.VideoCodecResolutionType
import aap_protobuf.service.media.sink.message.VideoConfigurationOuterClass.VideoConfiguration
import aap_protobuf.service.media.sink.message.VideoFrameRateTypeOuterClass.VideoFrameRateType
import dev.caraalink.settings.AppSettings
import net.prototux.aare.aap.cert.SelfSignedCertificate
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.Base64
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
class AndroidAutoTest {
    private fun config(r: VideoCodecResolutionType, fps60: Boolean = false, mw: Int = 0, mh: Int = 0, codec: MediaCodecType? = null) =
        VideoConfiguration.newBuilder().setCodecResolution(r).setWidthMargin(mw).setHeightMargin(mh)
            .setFrameRate(if (fps60) VideoFrameRateType.VIDEO_FPS_60 else VideoFrameRateType.VIDEO_FPS_30)
            .apply { codec?.let { videoCodecType = it } }.build()

    @Test fun `margins are split around the visible picture`() {
        val g = AaGeometry.of(config(VideoCodecResolutionType.VIDEO_1920x1080, mh = 360))
        assertEquals(AaGeometry(1920, 1080, 0, 180, 1920, 720, 30), g)
    }

    @Test fun `the sharpest h264 stream up to 1080p wins and frame rate breaks the tie`() {
        val list = listOf(
            config(VideoCodecResolutionType.VIDEO_800x480), config(VideoCodecResolutionType.VIDEO_1920x1080, fps60 = true),
            config(VideoCodecResolutionType.VIDEO_1920x1080), config(VideoCodecResolutionType.VIDEO_2560x1440),
            config(VideoCodecResolutionType.VIDEO_1920x1080, codec = MediaCodecType.MEDIA_CODEC_VIDEO_H265))
        assertEquals(2, AaGeometry.choose(list, emptyList(), 30))
        assertEquals(1, AaGeometry.choose(list, emptyList(), 60))
        assertEquals("the car asked for this one", 0, AaGeometry.choose(list, listOf(0), 30))
    }

    @Test fun `touch is scaled from the panel the car declared`() {
        val g = AaGeometry.of(config(VideoCodecResolutionType.VIDEO_1920x1080, mh = 360))
        assertEquals(0.5f to 0.5f, g.visibleFraction(400, 240, 800, 480))
        assertEquals("no panel: visible pixels", 0.5f to 0.5f, g.visibleFraction(960, 360, 0, 0))
        // 申报的屏幕更大、比例相同：车机报的其实是可见区域像素。
        assertEquals(0.5f to 0.5f, g.visibleFraction(960, 360, 2880, 1080))
        assertEquals("a stray report stays on screen", 1f to 0f, g.visibleFraction(9999, -5, 800, 480))
    }

    @Test fun `music keeps its pitch and its two channels when resampled in pieces`() {
        fun tone(frames: Int, rate: Int, hz: Double, at: Int) = ByteArray(frames * 4).also { b ->
            repeat(frames) { i ->
                val v = (12000 * sin(2 * PI * hz * (i + at) / rate)).toInt()
                b[i * 4] = v.toByte(); b[i * 4 + 1] = (v shr 8).toByte() // 只有左声道有声音
            }
        }
        val r = PcmResampler(44100, 2, 48000, 2)
        val out = (0 until 10).map { r.convert(tone(441, 44100, 440.0, it * 441)) }.reduce { a, b -> a + b }
        assertTrue("${out.size / 4} frames", abs(out.size / 4 - 4800) <= 2)
        fun s(frame: Int, c: Int) = ((out[(frame * 2 + c) * 2].toInt() and 0xff) or (out[(frame * 2 + c) * 2 + 1].toInt() shl 8))
        for (i in 0 until out.size / 4) {
            assertEquals(12000 * sin(2 * PI * 440 * i / 48000), s(i, 0).toDouble(), 60.0)
            assertEquals(0, s(i, 1))
        }
    }

    @Test fun `mono speech becomes stereo and equal formats pass through`() {
        assertArrayEquals(byteArrayOf(1, 2, 1, 2), PcmResampler(16000, 1, 16000, 2).run { convert(byteArrayOf(1, 2)); convert(byteArrayOf(1, 2)) }.copyOf(4))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), PcmResampler(48000, 2, 48000, 2).convert(byteArrayOf(1, 2, 3, 4)))
    }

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
