package io.github.hypercar.wired

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.view.Surface
import io.github.hypercar.core.RustCoreBridge
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-permission, zero-Shizuku H.264 test card encoder for M5 wired CarPlay bring-up.
 *
 * Uses `MediaCodec` (`video/avc`) with an input [Surface] drawn via [Canvas] at ~30 fps,
 * prepending cached SPS/PPS before every IDR frame, and visualizing live HID touch events
 * returned by the car head unit.
 */
class WiredTestPatternEncoder(
    width: Int = 800,
    height: Int = 456,
    private val fps: Int = 30,
    private val log: (String) -> Unit = {},
) {
    // H.264 encoders require even dimensions.
    val width: Int = width and 1.inv()
    val height: Int = height and 1.inv()

    private val running = AtomicBoolean(false)
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var renderThread: Thread? = null
    private var drainThread: Thread? = null
    @Volatile private var spsPps: ByteArray? = null
    @Volatile private var touchX = -1f
    @Volatile private var touchY = -1f
    @Volatile private var touchAction = -1

    fun updateTouch(x: Float, y: Float, action: Int) {
        touchX = x
        touchY = y
        touchAction = action
    }

    fun requestKeyFrame() {
        try {
            val b = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
            codec?.setParameters(b)
        } catch (_: Throwable) {
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, (width * height * fps / 5).coerceIn(2_500_000, 12_000_000))
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                setInteger(MediaFormat.KEY_LEVEL, avcLevel(width, height, fps))
                setInteger(MediaFormat.KEY_LATENCY, 0)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
            val mc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = mc.createInputSurface()
            mc.start()
            codec = mc
            surface = inputSurface
            log("test pattern encoder started (${width}x${height}@${fps}fps)")

            drainThread = Thread(::drainLoop, "wired-h264-drain").apply {
                isDaemon = true
                start()
            }
            renderThread = Thread(::renderLoop, "wired-h264-render").apply {
                isDaemon = true
                start()
            }
        } catch (t: Throwable) {
            log("test pattern encoder start failed: ${t.message}")
            stop()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        val rt = renderThread
        val dt = drainThread
        renderThread = null
        drainThread = null
        rt?.interrupt()
        dt?.interrupt()
        // Wait for render/drain loops to exit before tearing down native MediaCodec/Surface
        // to avoid native use-after-free crashes when stopping test-card mode.
        runCatching { rt?.join(500L) }
        runCatching { dt?.join(500L) }
        try {
            codec?.stop()
        } catch (_: Throwable) {
        }
        try {
            codec?.release()
        } catch (_: Throwable) {
        }
        try {
            surface?.release()
        } catch (_: Throwable) {
        }
        codec = null
        surface = null
        spsPps = null
    }

    private fun renderLoop() {
        val frameMs = (1000L / fps).coerceAtLeast(16L)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            isSubpixelText = true
        }
        val barColors = intArrayOf(
            Color.rgb(0x2E, 0x86, 0xDE),
            Color.rgb(0x10, 0xAC, 0x84),
            Color.rgb(0xF3, 0x9C, 0x12),
            Color.rgb(0xEE, 0x52, 0x53),
        )
        val labels = arrayOf("导航", "音乐", "电话", "设置")
        var frameIdx = 0L

        while (running.get()) {
            val s = surface ?: break
            val t0 = System.currentTimeMillis()
            try {
                val canvas: Canvas = s.lockCanvas(null)
                try {
                    drawFrame(canvas, bgPaint, textPaint, barColors, labels, frameIdx++)
                } finally {
                    s.unlockCanvasAndPost(canvas)
                }
            } catch (_: Throwable) {
                if (!running.get()) break
            }
            val elapsed = System.currentTimeMillis() - t0
            val wait = frameMs - elapsed
            if (wait > 0) {
                try {
                    Thread.sleep(wait)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun drawFrame(
        c: Canvas,
        p: Paint,
        tp: Paint,
        colors: IntArray,
        labels: Array<String>,
        frameIdx: Long,
    ) {
        c.drawColor(Color.rgb(0x0B, 0x1B, 0x3A))
        // 按 800x456 排版，整体缩放，任何车机屏幕都不变形。
        val k = minOf(width / 800f, height / 456f)
        val w = width / k
        val h = height / k
        c.save()
        c.scale(k, k)

        p.style = Paint.Style.FILL
        p.color = Color.rgb(0x1E, 0x90, 0xFF)
        c.drawRect(0f, 0f, w, 6f, p)

        tp.textSize = 34f
        tp.color = Color.WHITE
        c.drawText("HamzaCarLink 测试画面", 32f, 64f, tp)
        tp.textSize = 22f
        tp.color = Color.rgb(0x9A, 0xB0, 0xCC)
        c.drawText("有线 CarPlay  ·  ${width}x${height}  ·  第 $frameIdx 帧", 32f, 102f, tp)

        val pad = 32f
        val gap = 20f
        val cardW = (w - pad * 2 - gap * 3) / 4f
        for (i in 0 until 4) {
            val left = pad + i * (cardW + gap)
            p.color = colors[i]
            c.drawRoundRect(RectF(left, 140f, left + cardW, 315f), 22f, 22f, p)
            tp.color = Color.WHITE
            tp.textSize = 26f
            c.drawText(labels[i], left + 20f, 242f, tp)
        }

        // 滑块一直在动，说明画面是实时的
        p.color = Color.rgb(0x2A, 0x35, 0x4A)
        c.drawRoundRect(RectF(pad, 355f, w - pad, 373f), 9f, 9f, p)
        val frac = ((frameIdx % (fps * 3L)).toFloat()) / (fps * 3L)
        val knobW = (w - pad * 2) * 0.25f
        val knobX = pad + ((w - pad * 2) - knobW) * frac
        p.color = Color.rgb(0x38, 0xD9, 0xA9)
        c.drawRoundRect(RectF(knobX, 355f, knobX + knobW, 373f), 9f, 9f, p)

        val tx = touchX
        val ty = touchY
        val touched = tx >= 0 && ty >= 0
        tp.textSize = 20f
        tp.color = Color.rgb(0xCE, 0xDA, 0xEA)
        c.drawText(if (touched) "收到触摸：${tx.toInt()}, ${ty.toInt()}" else "点一下屏幕，试试触摸", pad, h - 30f, tp)
        c.restore()

        if (touched) {
            p.color = Color.argb(210, 0xFF, 0x47, 0x57)
            c.drawCircle(tx, ty, 22f * k, p)
            p.color = Color.WHITE
            c.drawCircle(tx, ty, 6f * k, p)
        }
    }

    private fun drainLoop() {
        val info = MediaCodec.BufferInfo()
        var pushed = 0L
        while (running.get()) {
            val mc = codec ?: break
            val idx = try {
                mc.dequeueOutputBuffer(info, 50_000L)
            } catch (_: Throwable) {
                break
            }
            if (idx >= 0) {
                try {
                    val buf = mc.getOutputBuffer(idx)
                    if (buf != null && info.size > 0) {
                        val raw = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        buf.get(raw)

                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        if (isConfig) {
                            spsPps = raw
                            log("cached H.264 SPS/PPS (${raw.size}B)")
                        } else {
                            val payload = if (isKey) {
                                val cfg = spsPps
                                if (cfg != null) {
                                    ByteArrayOutputStream(cfg.size + raw.size).apply {
                                        write(cfg)
                                        write(raw)
                                    }.toByteArray()
                                } else raw
                            } else raw
                            RustCoreBridge.nativePushVideoFrame(payload, info.presentationTimeUs)
                            pushed++
                            if (pushed == 1L || pushed % 90L == 0L) {
                                log("pushed H.264 frame #$pushed (${payload.size}B key=$isKey)")
                            }
                        }
                    }
                } finally {
                    try {
                        mc.releaseOutputBuffer(idx, false)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    companion object {
        /** H.264 等级要装得下车机的屏幕，例如 1152x1136 已经超出 3.1。 */
        internal fun avcLevel(width: Int, height: Int, fps: Int): Int {
            val blocks = ((width + 15) / 16) * ((height + 15) / 16)
            return when {
                blocks <= 3600 && blocks * fps <= 108_000 -> MediaCodecInfo.CodecProfileLevel.AVCLevel31
                blocks <= 8192 && blocks * fps <= 245_760 -> MediaCodecInfo.CodecProfileLevel.AVCLevel4
                blocks <= 8704 && blocks * fps <= 522_240 -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
                else -> MediaCodecInfo.CodecProfileLevel.AVCLevel51
            }
        }
    }
}
