package dev.caraalink.video

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import dev.caraalink.carlife.TouchAction
import dev.caraalink.carlife.TouchPoint
import dev.caraalink.diagnostics.PerfStats

/** FIT 完整显示、四周可能留黑边；FILL 铺满、裁掉多余部分；STRETCH 铺满但会变形。 */
enum class ScaleMode { FIT, FILL, STRETCH }

/** 一层来源视频：尺寸、缩放方式、解码目标和触摸去向。触摸坐标已换算成来源画面的像素。 */
class VideoLayer(
    val width: Int,
    val height: Int,
    /** 来源在画面四周自带的黑边（只有 Android Auto 有），显示时裁掉，触摸时扣除。 */
    val marginWidth: Int = 0,
    val marginHeight: Int = 0,
    val scale: ScaleMode = ScaleMode.FIT,
    val moveIntervalMs: Long = 16,
    val loading: String,
    val onSurface: (Surface?) -> Unit,
    val onTouch: (action: TouchAction, points: List<TouchPoint>, index: Int) -> Unit,
) {
    val contentWidth get() = (width - marginWidth).coerceAtLeast(1)
    val contentHeight get() = (height - marginHeight).coerceAtLeast(1)

    /** 整帧（含来源自带黑边）在 [areaW]x[areaH] 区域里应占的大小，居中放置。 */
    fun frameSize(areaW: Int, areaH: Int): Pair<Int, Int> {
        val sx = areaW.toFloat() / contentWidth
        val sy = areaH.toFloat() / contentHeight
        val (x, y) = when (scale) {
            ScaleMode.FIT -> minOf(sx, sy).let { it to it }
            ScaleMode.FILL -> maxOf(sx, sy).let { it to it }
            ScaleMode.STRETCH -> sx to sy
        }
        return Math.round(width * x) to Math.round(height * y)
    }

    /** 视图内的比例位置（0..1）换算成来源内容区的像素。 */
    fun toSource(fx: Float, fy: Float): Pair<Int, Int> {
        val x = ((fx * width).toInt() - marginWidth / 2).coerceIn(0, contentWidth - 1)
        val y = ((fy * height).toInt() - marginHeight / 2).coerceIn(0, contentHeight - 1)
        return x to y
    }

    /** 由 AA-Bridge 的 AaCarPresentation 改写而来，去掉了对 Android Auto 的依赖。 */
    @SuppressLint("ClickableViewAccessibility")
    fun view(context: Context): View {
        val root = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        val area = FrameLayout(context).apply { clipChildren = true }
        val texture = TextureView(context)
        val hint = TextView(context).apply {
            text = loading
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        var surface: Surface? = null
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                st.setDefaultBufferSize(width, height)
                surface = Surface(st).also(onSurface)
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = st.setDefaultBufferSize(width, height)
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                onSurface(null)
                surface?.release()
                surface = null
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                if (hint.visibility != View.GONE) hint.visibility = View.GONE
            }
        }
        var lastMoveAt = 0L
        texture.setOnTouchListener { v, ev ->
            val action = when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> TouchAction.DOWN
                MotionEvent.ACTION_POINTER_DOWN -> TouchAction.POINTER_DOWN
                MotionEvent.ACTION_MOVE -> TouchAction.MOVE
                MotionEvent.ACTION_POINTER_UP -> TouchAction.POINTER_UP
                MotionEvent.ACTION_UP -> TouchAction.UP
                MotionEvent.ACTION_CANCEL -> TouchAction.CANCEL
                else -> return@setOnTouchListener true
            }
            if (action == TouchAction.MOVE) {
                val now = SystemClock.uptimeMillis()
                if (now - lastMoveAt < moveIntervalMs) return@setOnTouchListener true
                lastMoveAt = now
            }
            val points = (0 until ev.pointerCount).map { i ->
                val (x, y) = toSource(ev.getX(i) / v.width, ev.getY(i) / v.height)
                TouchPoint(ev.getPointerId(i), x, y)
            }
            onTouch(action, points, ev.actionIndex)
            true
        }
        area.addView(texture, FrameLayout.LayoutParams(0, 0, Gravity.CENTER))
        area.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            if (r <= l || b <= t) return@addOnLayoutChangeListener
            val (w, h) = frameSize(r - l, b - t)
            val lp = texture.layoutParams as FrameLayout.LayoutParams
            if (lp.width != w || lp.height != h) {
                lp.width = w
                lp.height = h
                texture.post { texture.layoutParams = lp }
            }
        }
        val full = { FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT) }
        root.addView(area, full())
        root.addView(hint, full())
        PerfStats.attachHud(context, root)
        return root
    }
}
