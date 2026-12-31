package dev.caraalink

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.media.Image
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.caraalink.link.CarSession
import dev.caraalink.settings.AppSettings
import dev.caraalink.source.SourceId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 站在车机的位置：发 CONFIG_CAPTURE、一帧一帧地要画面、把收到的 H.264 解码出来看颜色，再发触摸。
 * 从 USB 描述符开始全部是正式代码，只是另一头换成了替身车机。CarWith 用例需要先安装 :fakecarwith。
 */
@RunWith(AndroidJUnit4::class)
class CarPathTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context: Context = inst.targetContext
    private var session: CarSession? = null

    /** 车机一侧的 ADB，接在真正的 USB 连接所在的位置。 */
    private class Car(fd: ParcelFileDescriptor) {
        private val input = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(fd))
        private val output = FileOutputStream(fd.fileDescriptor)
        val frames = CopyOnWriteArrayList<ByteArray>()
        val replies = LinkedBlockingQueue<Int>()
        private val opened = LinkedBlockingQueue<Int>()
        /** 手机一侧的编号，按我们自己的编号查。 */
        private val phone = ConcurrentHashMap<Int, Int>()
        private var control = 0
        @Volatile private var data = 0
        private var next = 100
        private var pending = ByteArray(0)

        init {
            input.readFully(ByteArray(24))
            send("CNXN", 0x01000001, 256 * 1024, "host::\u0000".toByteArray())
            thread(isDaemon = true) { runCatching { while (true) packet() } }
        }

        private fun code(s: String) = s.reversed().fold(0) { v, c -> v shl 8 or c.code }

        @Synchronized
        private fun send(cmd: String, a: Int, b: Int, payload: ByteArray = ByteArray(0)) {
            output.write(ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN).putInt(code(cmd)).putInt(a).putInt(b)
                .putInt(payload.size).putInt(payload.sumOf { it.toInt() and 255 }).putInt(code(cmd).inv()).put(payload).array())
        }

        private fun packet() {
            val h = ByteArray(24).also(input::readFully).let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) }
            val payload = ByteArray(h.getInt(12)).also(input::readFully)
            val (from, to) = h.getInt(4) to h.getInt(8)
            when (h.getInt(0)) {
                code("OKAY") -> if (phone.put(to, from) == null) opened += to
                code("WRTE") -> {
                    send("OKAY", to, from)
                    if (to == control) replies += payload[0].toInt() and 255 else if (to == data) video(payload)
                }
            }
        }

        /** 每一帧前面有 4 字节长度，可能分几段到达；长度为 0 表示没有新画面。 */
        private fun video(p: ByteArray) {
            pending += p
            while (pending.size >= 4) {
                val n = ByteBuffer.wrap(pending).order(ByteOrder.LITTLE_ENDIAN).int
                if (pending.size < 4 + n) return
                if (n > 0) frames += pending.copyOfRange(4, 4 + n)
                pending = pending.copyOfRange(4 + n, pending.size)
            }
        }

        private fun open(service: String): Int {
            val id = next++
            send("OPEN", id, 0, "$service\u0000".toByteArray())
            while (opened.poll(30, TimeUnit.SECONDS) != id) check(phone.containsKey(id)) { "$service was not opened" }
            return id
        }

        private fun request(stream: Int, type: Int, body: ByteArray = ByteArray(0)) = send("WRTE", stream, phone.getValue(stream),
            ByteBuffer.allocate(8 + body.size).order(ByteOrder.LITTLE_ENDIAN).putShort(type.toShort()).putShort(body.size.toShort()).putInt(0).put(body).array())

        fun start(w: Int, h: Int) {
            control = open("tcp:10921")
            request(control, 0x10, ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).putShort(w.toShort()).putShort(h.toShort())
                .putInt(0).putInt(1).putInt(0).putInt(0).putInt(2_000_000).array())
            assertEquals(0x11, replies.poll(60, TimeUnit.SECONDS))
            request(control, 0x70)
            assertEquals(0x71, replies.poll(60, TimeUnit.SECONDS))
        }

        /** 重新打开画面通道，手机会从关键帧开始。 */
        fun watch() { data = 0; pending = ByteArray(0); data = open("tcp:10920") }
        fun next() = request(data, 0x72)
        fun touch(type: Int, x: Int, y: Int) = request(control, 0x20,
            ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN).putShort(type.toShort()).putShort(x.toShort()).putShort(y.toShort()).array())
    }

    private lateinit var car: Car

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
        val (ours, phone) = ParcelFileDescriptor.createSocketPair()
        s.begin(phone.detachFd(), qd = false)
        car = Car(ours)
        car.start(W, H)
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
        car.watch()
        var shown = 0
        val end = SystemClock.uptimeMillis() + timeoutMs
        try {
            while (SystemClock.uptimeMillis() < end) {
                car.next()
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
        car.touch(2, (x * W).toInt(), (y * H).toInt())
        Thread.sleep(150)
        car.touch(1, (x * W).toInt(), (y * H).toInt())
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
