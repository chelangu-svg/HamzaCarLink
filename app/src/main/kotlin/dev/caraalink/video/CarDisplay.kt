package dev.caraalink.video

import android.app.Presentation
import android.content.Context
import android.widget.FrameLayout
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.link.PointerEvent

/**
 * 车机看到的内容。一块私有虚拟显示器渲染到编码器的输入 Surface，上面放来源画面或状态页。
 * 手机主屏息屏、锁屏或在用别的应用都不影响它。所有操作都在主线程执行。
 */
class CarDisplay(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val logger = DiagnosticLogger(context, "car-display")
    private var carDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var content: ((Context) -> View)? = null
    private var touchDownAt = 0L
    private var insets = intArrayOf(0, 0, 0, 0)

    /** 立即反映最近一次请求，不等主线程执行完。 */
    @Volatile var showingContent = false
        private set

    /** 把显示器接到（新的）编码器 Surface 上。 */
    fun attach(surface: Surface, w: Int, h: Int) = main.post {
        val dpi = (minOf(w, h) / 720f * 213).toInt().coerceIn(120, 320)
        val existing = carDisplay
        if (existing == null) {
            val dm = context.getSystemService(DisplayManager::class.java)
            carDisplay = dm.createVirtualDisplay("HamzaCarLink", w, h, dpi, surface, 0)
            if (carDisplay == null) logger.log("createVirtualDisplay returned null -- the car gets no picture")
        } else {
            existing.resize(w, h, dpi)
            existing.surface = surface
        }
        rebuild()
    }

    /** 车机会遮住画面四周的一部分时，内容往里收。在 [attach] 之前调用。 */
    fun setInsets(left: Int, top: Int, right: Int, bottom: Int) = main.post { insets = intArrayOf(left, top, right, bottom) }

    fun showStatus(status: CarStatus) = show(false, status::view)
    fun showVideo(layer: VideoLayer) = show(true, layer::view)
    fun showView(create: (Context) -> View) = show(true, create)

    private fun show(isContent: Boolean, create: (Context) -> View) {
        showingContent = isContent
        main.post { content = create; rebuild() }
    }

    private fun rebuild() {
        val display = carDisplay?.display ?: return
        val create = content ?: return
        presentation?.dismiss()
        presentation = try {
            Presentation(context, display).also {
                val view = create(it.context)
                it.setContentView(if (insets.all { v -> v == 0 }) view else FrameLayout(it.context).apply {
                    setBackgroundColor(Color.BLACK)
                    setPadding(insets[0], insets[1], insets[2], insets[3])
                    addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                })
                it.show()
            }
        } catch (e: WindowManager.InvalidDisplayException) {
            logger.log("presentation failed: $e")
            null
        }
    }

    /** 车机触摸，坐标是车载显示器像素。 */
    fun touch(e: PointerEvent) = main.post {
        val view = presentation?.window?.decorView ?: return@post
        val now = SystemClock.uptimeMillis()
        if (e.action == MotionEvent.ACTION_DOWN) touchDownAt = now
        val props = Array(e.points.size) { i ->
            MotionEvent.PointerProperties().apply { id = e.points[i].id; toolType = MotionEvent.TOOL_TYPE_FINGER }
        }
        val coords = Array(e.points.size) { i ->
            MotionEvent.PointerCoords().apply { x = e.points[i].x; y = e.points[i].y; pressure = 1f; size = 1f }
        }
        val ev = MotionEvent.obtain(touchDownAt, now, e.action or (e.index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            e.points.size, props, coords, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
        view.dispatchTouchEvent(ev)
        ev.recycle()
    }

    /** 重画一次，让静止画面也能给编码器一帧新内容。 */
    fun redraw() = main.post { presentation?.window?.decorView?.invalidate() }

    fun release() = main.post {
        presentation?.dismiss()
        presentation = null
        carDisplay?.release()
        carDisplay = null
        content = null
    }
}
