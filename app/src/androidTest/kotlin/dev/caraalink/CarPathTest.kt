package dev.caraalink

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.media.Image
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.caraalink.link.CaptureConfig
import dev.caraalink.link.CarSession
import dev.caraalink.link.MirrorStream
import dev.caraalink.settings.AppSettings
import dev.caraalink.source.SourceId
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 站在车机的位置：发 CONFIG_CAPTURE、一帧一帧地要画面、把收到的 H.264 解码出来看颜色，再发触摸。
 * 只跳过 USB 本身，其余全部是正式代码。CarWith 用例需要先安装 :fakecarwith。
 */
@RunWith(AndroidJUnit4::class)
class CarPathTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context: Context = inst.targetContext
    private var session: CarSession? = null

    private class Car : MirrorStream {
        val frames = CopyOnWriteArrayList<ByteArray>()
        override val localId = 1
        override val closed = false
        override fun backlogAgeMs() = 0L
        override fun clearBacklog() = Unit
        override fun write(data: ByteArray) {
            // 去掉每段前面的 4 字节长度。
            val out = ByteArrayOutputStream()
            var i = 0
            while (i + 4 <= data.size) {
                val n = (data[i].toInt() and 255) or (data[i + 1].toInt() and 255 shl 8) or (data[i + 2].toInt() and 255 shl 16)
                out.write(data, i + 4, n)
                i += 4 + n
            }
            if (out.size() > 0) frames += out.toByteArray()
        }
    }

    private val car = Car()

    @Before
    fun clean() {
        AppSettings.setPassthrough(context, false)
        AppSettings.setSourceShortEdge(context, 0)
        // 校准测试恢复的值可能没来得及写盘，进程就被结束了。
        AppSettings.setTouchCalibration(context, dev.caraalink.link.TouchCalibration.IDENTITY)
    }

    @After fun stop() { session?.stop() }

    private fun connect(source: SourceId): CarSession {
        val s = CarSession(context, null, source) {}
        session = s
        s.onCaptureConfig(CaptureConfig(W, H, 0, 1, 2_000_000, 0, 0, 0))
        s.onStartVideo()
        s.onDataStreamOpen(car)
        return s
    }

    /** 像车机那样不断要帧，直到解码出的画面满足条件。 */
    private fun watch(s: CarSession, name: String, timeoutMs: Long = 240_000, ok: (Frame) -> Boolean) {
        val codec = MediaCodec.createDecoderByType("video/avc")
        codec.configure(MediaFormat.createVideoFormat("video/avc", W, H), null, null, 0)
        codec.start()
        val info = MediaCodec.BufferInfo()
        // 新解码器只能从关键帧起步。
        var fed = car.frames.size
        s.onDataStreamOpen(car)
        var shown = 0
        val end = SystemClock.uptimeMillis() + timeoutMs
        try {
            while (SystemClock.uptimeMillis() < end) {
                s.onFrameRequested(car)
                Thread.sleep(30)
                while (fed < car.frames.size) {
                    val i = codec.dequeueInputBuffer(20_000)
                    if (i < 0) break
                    val f = car.frames[fed++]
                    codec.getInputBuffer(i)!!.put(f)
                    codec.queueInputBuffer(i, 0, f.size, fed * 33_000L, 0)
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                if (o < 0) continue
                shown++
                val done = codec.getOutputImage(o)!!.use { img ->
                    val f = Frame(img)
                    Log.i(TAG, "$name #$shown received=${car.frames.size} q=" + listOf(.1f to .2f, .9f to .2f, .1f to .8f).joinToString { (x, y) -> Integer.toHexString(f.at(x, y)) })
                    val good = ok(f)
                    if (good || SystemClock.uptimeMillis() > end - 5_000) save(f.small(), name)
                    good
                }
                codec.releaseOutputBuffer(o, false)
                if (done) return
            }
            throw AssertionError("$name: no matching picture; decoded=$shown received=${car.frames.size}")
        } finally {
            codec.release()
        }
    }

    private fun save(b: Bitmap, name: String) =
        File(context.filesDir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }

    /** 一帧的取样器：只算要看的点，整图转换在软件模拟器上要好几秒。 */
    private class Frame(img: Image) {
        private val p = img.planes
        fun px(c: Int, r: Int): Int {
            fun s(i: Int, x: Int, y: Int) = p[i].buffer.get(y * p[i].rowStride + x * p[i].pixelStride).toInt() and 255
            val yy = 1.164f * (s(0, c, r) - 16)
            val uu = s(1, c / 2, r / 2) - 128
            val vv = s(2, c / 2, r / 2) - 128
            fun k(f: Float) = f.toInt().coerceIn(0, 255)
            return Color.rgb(k(yy + 1.6f * vv), k(yy - 0.39f * uu - 0.81f * vv), k(yy + 2.02f * uu))
        }
        fun at(x: Float, y: Float) = px((x * W).toInt(), (y * H).toInt())
        fun small(): Bitmap = Bitmap.createBitmap(IntArray(W / 2 * (H / 2)) { px(it % (W / 2) * 2, it / (W / 2) * 2) }, W / 2, H / 2, Bitmap.Config.ARGB_8888)
    }

    private fun red(c: Int) = Color.red(c) > 150 && Color.green(c) < 110 && Color.blue(c) < 110
    private fun green(c: Int) = Color.green(c) > 150 && Color.red(c) < 110 && Color.blue(c) < 110
    private fun blue(c: Int) = Color.blue(c) > 150 && Color.red(c) < 110 && Color.green(c) < 110
    private fun white(c: Int) = Color.red(c) > 200 && Color.green(c) > 200 && Color.blue(c) > 200

    private fun corners(b: Frame) = red(b.at(.1f, .2f)) && green(b.at(.9f, .2f)) && blue(b.at(.1f, .8f))

    private fun tap(s: CarSession, x: Float, y: Float) {
        s.onTouch(0, (x * W).toInt(), (y * H).toInt(), 0)
        Thread.sleep(150)
        s.onTouch(1, (x * W).toInt(), (y * H).toInt(), 0)
    }

    private fun openApp() {
        inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    @Test
    fun testPatternReachesTheCarAndCalibratesByTouch() {
        AppSettings.setTouchCalibration(context, dev.caraalink.link.TouchCalibration.IDENTITY)
        val s = connect(SourceId.TEST_PATTERN)
        // 边框是绿色的。
        watch(s, "pattern") { b -> Color.green(b.px(W / 2, 2)) > 120 }
        tap(s, .5f, .69f)
        Thread.sleep(1500)
        // 故意每次都偏右 5%，校准应当算出向左 5%。
        tap(s, .20f, .20f); Thread.sleep(1500)
        tap(s, .90f, .80f); Thread.sleep(2000)
        val c = AppSettings.touchCalibration(context)
        AppSettings.setTouchCalibration(context, dev.caraalink.link.TouchCalibration.IDENTITY)
        assertTrue("$c", c.offsetX in -0.07f..-0.03f && c.scaleX in 0.97f..1.03f && c.offsetY in -0.02f..0.02f)
    }

    @Test
    fun carWithPictureAndTouch() {
        openApp()
        val s = connect(SourceId.CARWITH)
        watch(s, "carwith", ok = ::corners)
        tap(s, .75f, .25f)
        watch(s, "carwith-touch") { corners(it) && white(it.at(.75f, .25f)) }
    }

    @Test
    fun carWithPassthrough() {
        AppSettings.setPassthrough(context, true)
        openApp()
        val s = connect(SourceId.CARWITH)
        watch(s, "passthrough", ok = ::corners)
        tap(s, .25f, .75f)
        watch(s, "passthrough-touch") { corners(it) && white(it.at(.25f, .75f)) }
    }

    @Test
    fun carWithScaledDownKeepsTouchAligned() {
        AppSettings.setSourceShortEdge(context, 320)
        openApp()
        val s = connect(SourceId.CARWITH)
        watch(s, "scaled", ok = ::corners)
        tap(s, .65f, .35f)
        watch(s, "scaled-touch") { corners(it) && white(it.at(.65f, .35f)) }
    }

    /** 模拟器上的应用不能调用 su，所以用测试框架的 shell 身份执行同一条命令。 */
    @Test
    fun googleMapsRunsOnTheCarAndTakesTouch() {
        AppSettings.setRootEnabled(context, true)
        val out = inst.uiAutomation.executeShellCommand(dev.caraalink.apps.AppHelper.command(context))
        Thread { android.os.ParcelFileDescriptor.AutoCloseInputStream(out).bufferedReader().forEachLine { Log.i(TAG, it) } }.start()
        val end = SystemClock.uptimeMillis() + 60_000
        while (dev.caraalink.apps.AppHelper.connected == null && SystemClock.uptimeMillis() < end) Thread.sleep(200)
        val s = connect(SourceId.GOOGLE_MAPS)
        watch(s, "maps", ok = ::corners)
        tap(s, .75f, .25f)
        watch(s, "maps-touch") { corners(it) && white(it.at(.75f, .25f)) }
    }

    private companion object {
        const val TAG = "CarPathTest"
        const val W = 800
        const val H = 480
    }
}
