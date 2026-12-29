package dev.caraalink.source

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import dev.caraalink.link.TouchCalibration
import dev.caraalink.settings.AppSettings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 自己画的测试画面，不依赖任何车联应用。用来单独确认 CarBitLink 的连接、画面比例、流畅度和触摸回传，
 * 也承担两点触控校准。
 */
class TestPatternSource(private val host: SourceHost) : ProjectionSource {
    override fun start() {
        host.reportSource("测试画面传输中")
        host.showView { TestPatternView(it, host::log) }
    }
    override fun stop(handover: Boolean) = Unit
}

@SuppressLint("ViewConstructor")
class TestPatternView(context: Context, private val log: (String) -> Unit) : View(context) {
    private class Finger(val x: Float, val y: Float)

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(40, 70, 110); strokeWidth = 1f }
    private val edge = Paint().apply { color = Color.rgb(0, 200, 120); style = Paint.Style.STROKE; strokeWidth = 4f }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER }
    private val bar = Paint().apply { color = Color.rgb(30, 80, 190) }
    private val touch = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 180, 0); style = Paint.Style.STROKE; strokeWidth = 3f }
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var fingers = emptyList<Finger>()
    private var last = "点按、滑动、长按试试触摸"
    private var frames = 0
    private var fpsAt = SystemClock.uptimeMillis()
    private var fps = 0

    /** null 表示不在校准；0 等第一点，1 等第二点。 */
    private var step: Int? = null
    private var firstTap = 0f to 0f
    private val baseline = AppSettings.touchCalibration(context)

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val now = SystemClock.uptimeMillis()
        frames++
        if (now - fpsAt >= 1000) { fps = (frames * 1000L / (now - fpsAt)).toInt(); frames = 0; fpsAt = now }
        c.drawColor(Color.rgb(10, 16, 28))
        var x = 0f
        while (x <= w) { c.drawLine(x, 0f, x, h, line); x += CELL }
        var y = 0f
        while (y <= h) { c.drawLine(0f, y, w, y, line); y += CELL }
        c.drawRect(2f, 2f, w - 2f, h - 2f, edge)
        // 正圆：看着是椭圆就说明画面被拉伸了。
        c.drawCircle(w / 2, h / 2, minOf(w, h) * 0.42f, edge)
        val pos = (now % 3000) / 3000f * (w + 60f) - 60f
        c.drawRect(pos, h * 0.80f, pos + 60f, h * 0.84f, bar)

        text.textSize = h * 0.09f
        c.drawText(clock.format(Date()), w / 2, h * 0.36f, text)
        text.textSize = h * 0.05f
        c.drawText("${width} × $height   绘制 $fps fps", w / 2, h * 0.46f, text)
        c.drawText(last, w / 2, h * 0.54f, text)

        val s = step
        if (s == null) {
            c.drawRoundRect(button().let { android.graphics.RectF(it[0], it[1], it[2], it[3]) }, 20f, 20f, bar)
            c.drawText("触控校准", w / 2, h * 0.70f + h * 0.017f, text)
        } else {
            val (tx, ty) = TARGETS[s]
            val cx = tx * w
            val cy = ty * h
            c.drawCircle(cx, cy, 36f, touch)
            c.drawLine(cx - 60, cy, cx + 60, cy, touch)
            c.drawLine(cx, cy - 60, cx, cy + 60, touch)
            c.drawText("请点准第 ${s + 1} 个十字的中心", w / 2, h * 0.70f, text)
        }
        for (f in fingers) {
            c.drawLine(f.x, 0f, f.x, h, touch)
            c.drawLine(0f, f.y, w, f.y, touch)
            c.drawCircle(f.x, f.y, 30f, touch)
        }
        postInvalidateOnAnimation()
    }

    private fun button() = floatArrayOf(width * 0.40f, height * 0.62f, width * 0.60f, height * 0.75f)

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val up = e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL
        fingers = if (up) emptyList() else (0 until e.pointerCount).map { Finger(e.getX(it), e.getY(it)) }
        val name = when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> "按下"
            MotionEvent.ACTION_UP -> if (e.eventTime - e.downTime > 500) "长按后抬起" else "抬起"
            MotionEvent.ACTION_MOVE -> "移动"
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> "多指"
            else -> "其它"
        }
        if (step == null) last = "$name (${e.x.toInt()}, ${e.y.toInt()}) 触点 ${e.pointerCount}"
        if (e.actionMasked == MotionEvent.ACTION_UP) onTap(e.x, e.y)
        return true
    }

    private fun onTap(x: Float, y: Float) {
        val p = x / width to y / height
        when (step) {
            null -> button().let { b -> if (x in b[0]..b[2] && y in b[1]..b[3]) step = 0 }
            0 -> { firstTap = p; step = 1 }
            else -> {
                step = null
                val fix = TouchCalibration.fromTaps(TARGETS[0], firstTap, TARGETS[1], p)
                if (fix == null) {
                    last = "校准点偏差过大，未保存，请重试"
                } else {
                    // 这里收到的坐标已经套用过旧校准，要叠加上去。
                    val merged = fix.after(baseline)
                    AppSettings.setTouchCalibration(context, merged)
                    last = "校准已保存，重新连接后生效"
                    log("touch calibration saved: $merged")
                }
            }
        }
    }

    private companion object {
        const val CELL = 80f
        val TARGETS = listOf(0.15f to 0.2f, 0.85f to 0.8f)
    }
}
