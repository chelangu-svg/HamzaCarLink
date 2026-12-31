package dev.caraalink.preview

import android.content.Context
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.caraalink.connection.CarLink
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.link.CarScreenInfo
import dev.caraalink.settings.AppSettings
import dev.caraalink.source.CarKey
import dev.caraalink.source.ProjectionSource
import dev.caraalink.source.SourceCanvas
import dev.caraalink.source.SourceCatalog
import dev.caraalink.source.SourceHost
import dev.caraalink.ui.PreviewControls
import dev.caraalink.ui.Tips
import dev.caraalink.ui.theme.BridgeTheme
import dev.caraalink.video.CarStatus
import dev.caraalink.video.VideoLayer

/**
 * “本机显示”输出：在手机上直接看来源画面并操作。不需要车就能确认 CarWith 接入是否正常。
 */
class PreviewActivity : ComponentActivity(), SourceHost {
    private lateinit var root: FrameLayout
    private val logger by lazy { DiagnosticLogger(this, "preview") }
    private var source: ProjectionSource? = null
    /** 每碰一次屏幕加一，退出按钮据此重新出现。 */
    private var touches by mutableIntStateOf(0)

    override val context: Context get() = this
    @Volatile override var released = false
        private set
    @Volatile override var showingContent = false
        private set
    override lateinit var canvas: SourceCanvas
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ConnectionStateHolder.snapshot.link != CarLink.NONE) {
            // 手机车联只接受一个连接，和车机会话抢会两边都断。
            Tips.show("车机连接进行中，请先断开再预览")
            released = true
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        root = FrameLayout(this)
        val content = FrameLayout(this)
        content.addView(root)
        content.addView(ComposeView(this).apply { setContent { BridgeTheme { PreviewControls(touches, ::finish) } } })
        setContentView(content)
        val w = CarScreenInfo.width.takeIf { it > 0 } ?: 1920
        val h = CarScreenInfo.height.takeIf { it > 0 } ?: 720
        canvas = SourceCanvas(w and 15.inv(), h and 15.inv(), AppSettings.frameRateOverride(this) ?: 30)
        // 返回键先交给车联界面，连按两次才退出预览。
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            private var at = 0L
            override fun handleOnBackPressed() {
                val now = System.currentTimeMillis()
                if (now - at < 2500 || source?.onKey(CarKey.BACK) != true) finish()
                else { at = now; Tips.show("再按一次退出预览") }
            }
        })
        val id = AppSettings.source(this)
        log("preview start source=${id.key} canvas=$canvas")
        source = SourceCatalog.create(id, this).also { it.start() }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) touches++
        return super.dispatchTouchEvent(event)
    }

    override fun finish() {
        if (!released) Tips.clear()
        super.finish()
    }

    override fun onDestroy() {
        released = true
        source?.stop(handover = false)
        source = null
        super.onDestroy()
    }

    override fun log(message: String) = logger.log(message)
    override fun reportSource(text: String) = logger.log("source: $text")
    override fun showStatus(status: CarStatus) = show(false, status::view)
    override fun showVideo(layer: VideoLayer) = show(true, layer::view)
    override fun showView(create: (Context) -> View) = show(true, create)

    private fun show(isContent: Boolean, create: (Context) -> View) {
        showingContent = isContent
        runOnUiThread {
            if (released) return@runOnUiThread
            root.removeAllViews()
            root.addView(create(this))
        }
    }
}
