package dev.caraalink.source

import android.content.Context
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import dev.caraalink.apps.AppHelper
import dev.caraalink.apps.IAppDisplay
import dev.caraalink.carlife.TouchAction
import dev.caraalink.carlife.TouchPoint
import dev.caraalink.settings.AppSettings
import dev.caraalink.video.CarStatus
import dev.caraalink.video.ScaleMode
import dev.caraalink.video.VideoLayer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 把手机上已安装的一个应用放到车机上独立运行，用的就是原应用本身，登录状态和收藏都在。
 * 目前只用于谷歌地图。声音仍由该应用自己经手机蓝牙播放。
 */
class AppSource(private val host: SourceHost, private val pkg: String, private val label: String) : ProjectionSource {
    private val context = host.context
    /** 辅助进程的调用会阻塞，全部放在这条线程上，也保证先后顺序。 */
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "app-source").apply { isDaemon = true } }
    @Volatile private var stopped = false
    @Volatile private var helper: IAppDisplay? = null
    @Volatile private var opened = false
    private var missing = 0
    private var downTime = 0L

    override fun start() {
        host.reportSource("正在打开$label")
        host.showStatus(CarStatus("正在打开$label…", busy = true))
        run {
            val h = AppHelper.connect(context, host::log)
            if (stopped) return@run
            if (h == null) {
                host.reportSource("没有获得 Root 权限")
                host.showStatus(CarStatus("无法打开$label", "需要 Root 权限。请在手机的 Root 管理器里允许 HamzaCarLink，然后重试。",
                    button = "重试") { start() })
                return@run
            }
            helper = h
            showLayer()
        }
        worker.scheduleWithFixedDelay({ runCatching { watch() } }, CHECK_S, CHECK_S, TimeUnit.SECONDS)
    }

    private fun run(block: () -> Unit) {
        runCatching { worker.execute { runCatching(block).onFailure { fail(it) } } }
    }

    private fun fail(e: Throwable) {
        host.log("app source failed: $e")
        if (stopped) return
        opened = false
        host.reportSource("$label 已中断")
        host.showStatus(CarStatus("$label 已中断", "辅助进程没有响应。", button = "重新打开") { start() })
    }

    private fun showLayer() {
        val c = host.canvas
        opened = false
        host.showVideo(VideoLayer(
            width = c.width, height = c.height, scale = ScaleMode.FIT, loading = "正在打开$label…",
            onSurface = { s -> onSurface(s, c) },
            onTouch = ::onTouch,
        ))
    }

    private fun onSurface(surface: Surface?, c: SourceCanvas) {
        val h = helper ?: return
        if (surface == null) {
            // 必须在 Surface 释放之前断开，所以这里同步调用。
            runCatching { h.detach() }
            return
        }
        run {
            if (stopped) return@run
            val dpi = dpi(c.width, c.height, AppSettings.appScale(context))
            val id = h.attach(surface, c.width, c.height, dpi)
            if (opened) return@run
            val launch = context.packageManager.getLaunchIntentForPackage(pkg)?.component ?: error("$pkg has no launcher entry")
            host.log("open $pkg on display $id dpi=$dpi: ${h.open(launch.flattenToString())}")
            opened = true
            missing = 0
            host.reportSource("$label 画面传输中")
        }
    }

    /** 用户在车机上一路返回退出了应用：别留一块黑屏。 */
    private fun watch() {
        val h = helper ?: return
        if (stopped || !opened) return
        if (!h.asBinder().isBinderAlive) { helper = null; fail(IllegalStateException("helper died")); return }
        missing = if (h.isShowing) 0 else missing + 1
        if (missing < 2) return
        opened = false
        host.log("$pkg is no longer on the car display")
        host.reportSource("$label 已退出")
        host.showStatus(CarStatus("$label 已退出", button = "重新打开") { run { showLayer() } })
    }

    private fun onTouch(action: TouchAction, points: List<TouchPoint>, index: Int) {
        val h = helper ?: return
        if (action == TouchAction.DOWN) downTime = SystemClock.uptimeMillis()
        val code = when (action) {
            TouchAction.DOWN -> MotionEvent.ACTION_DOWN
            TouchAction.UP -> MotionEvent.ACTION_UP
            TouchAction.MOVE -> MotionEvent.ACTION_MOVE
            TouchAction.CANCEL -> MotionEvent.ACTION_CANCEL
            TouchAction.POINTER_DOWN -> MotionEvent.ACTION_POINTER_DOWN or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            TouchAction.POINTER_UP -> MotionEvent.ACTION_POINTER_UP or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        }
        runCatching {
            h.touch(code, IntArray(points.size) { points[it].id }, FloatArray(points.size) { points[it].x.toFloat() },
                FloatArray(points.size) { points[it].y.toFloat() }, downTime)
        }
    }

    override fun onCanvasChanged() { if (helper != null) run { if (!stopped) showLayer() } }

    override fun onKey(key: CarKey): Boolean {
        if (key != CarKey.BACK || !opened) return false
        runCatching { helper?.key(KeyEvent.KEYCODE_BACK) }
        return true
    }

    override fun stop(handover: Boolean) {
        stopped = true
        val h = helper
        runCatching { worker.execute { runCatching { h?.release() } } }
        worker.shutdown()
    }

    companion object {
        private const val CHECK_S = 3L
        const val GOOGLE_MAPS = "com.google.android.apps.maps"

        internal fun dpi(w: Int, h: Int, percent: Int) = (minOf(w, h) / 720f * 213 * percent / 100).toInt().coerceIn(100, 400)

        fun installed(context: Context, pkg: String) = context.packageManager.getLaunchIntentForPackage(pkg) != null
    }
}
