package dev.caraalink.apps

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.AttributionSource
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import kotlin.system.exitProcess

/**
 * 在单独的 app_process 进程里以 uid 2000（shell）运行，不在应用进程里。
 *
 * 普通应用建的虚拟显示器不允许放别人的界面；shell 可以建“受信任、始终解锁”的显示器，把手机上已安装的
 * 应用放上去独立运行，并向它注入触摸。做法来自 HeadLink 的 AppDisplayService
 * （https://github.com/headlink-app/headlink，Apache-2.0），改为由 Root 直接启动，不依赖 Shizuku。
 *
 * 主进程一退出它就跟着退出，不常驻、不改系统设置。
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi", "BlockedPrivateApi")
class AppDisplayServer : IAppDisplay.Stub() {
    private var display: VirtualDisplay? = null
    private var size = Triple(0, 0, 0)
    /** 必须在有 Looper 的主线程上创建，不能等到 Binder 调用时再建。 */
    private val shell: Context = ShellContext(systemContext())

    @Synchronized
    override fun attach(surface: Surface, width: Int, height: Int, dpi: Int): Int {
        val wanted = Triple(width, height, dpi)
        display?.let {
            if (size != wanted) it.resize(width, height, dpi)
            size = wanted
            it.surface = surface
            return it.display.displayId
        }
        val dm = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(shell)
        val vd = dm.createVirtualDisplay("HamzaCarLink-apps", width, height, dpi, surface, FLAGS)
            ?: error("createVirtualDisplay returned null")
        display = vd
        size = wanted
        say("display ${vd.display.displayId} ${width}x$height@$dpi created")
        showKeyboardHere(vd.display.displayId)
        return vd.display.displayId
    }

    @Synchronized override fun detach() { display?.surface = null }

    override fun open(component: String): String {
        val id = displayId() ?: return "no display"
        val pkg = component.substringBefore('/')
        val tasks = tasks().filter { it.pkg == pkg }
        // 单实例应用（谷歌地图就是）如果已经在手机上，直接启动只会唤醒手机上那个，车机仍是空的。
        val elsewhere = tasks.firstOrNull { it.display != id }
        if (elsewhere != null && tasks.none { it.display == id }) {
            val out = exec("am", "display", "move-stack", "${elsewhere.id}", "$id")
            if (!out.contains("Exception")) return "moved task ${elsewhere.id} from display ${elsewhere.display} $out".trim()
            say("move-stack failed: $out")
        }
        return exec("am", "start", "--display", "$id", "-n", component)
    }

    override fun isShowing(): Boolean {
        val id = displayId() ?: return false
        // 查不到时当作还在，免得误把用户踢出去。
        return runCatching { readTasks() }.getOrNull()?.any { it.display == id && it.visible } ?: true
    }

    override fun touch(action: Int, ids: IntArray, xs: FloatArray, ys: FloatArray, downTime: Long) {
        val id = displayId() ?: return
        val n = minOf(ids.size, xs.size, ys.size)
        if (n == 0) return
        val props = Array(n) { i -> MotionEvent.PointerProperties().apply { this.id = ids[i]; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coords = Array(n) { i -> MotionEvent.PointerCoords().apply { x = xs[i]; y = ys[i]; pressure = 1f; size = 1f } }
        val ev = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, n, props, coords, 0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, 0)
        inject(ev, id)
        ev.recycle()
    }

    override fun key(keyCode: Int) {
        val id = displayId() ?: return
        val now = SystemClock.uptimeMillis()
        for (a in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            inject(KeyEvent(now, now, a, keyCode, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD), id)
        }
    }

    @Synchronized
    override fun release() {
        display?.release()
        display = null
    }

    @Synchronized private fun displayId() = display?.display?.displayId

    private class Task(val id: Int, val display: Int, val pkg: String?, val visible: Boolean)

    private fun tasks() = runCatching { readTasks() }.onFailure { say("task query failed: $it") }.getOrDefault(emptyList())

    /** Android 12 起叫 RootTaskInfo，之前叫 StackInfo。 */
    private fun readTasks(): List<Task> {
        val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
        val old = Build.VERSION.SDK_INT < 31
        val list = atm.javaClass.getMethod(if (old) "getAllStackInfos" else "getAllRootTaskInfos").invoke(atm) as List<*>
        return list.filterNotNull().map { t ->
            fun field(name: String) = runCatching { t.javaClass.getField(name).get(t) }.getOrNull()
            val top = field("topActivity") as? ComponentName
            Task(
                (field(if (old) "stackId" else "taskId") as? Int) ?: -1,
                (field("displayId") as? Int) ?: -1,
                (field("baseActivity") as? ComponentName ?: top)?.packageName ?: top?.packageName,
                field("visible") as? Boolean ?: true,
            )
        }
    }

    /** 默认情况下输入法会弹在手机屏幕上；让它显示在车机上。 */
    private fun showKeyboardHere(id: Int) = runCatching {
        val wm = Class.forName("android.view.IWindowManager\$Stub").getMethod("asInterface", IBinder::class.java)
            .invoke(null, service("window"))!!
        val int = Int::class.javaPrimitiveType
        if (Build.VERSION.SDK_INT >= 31) wm.javaClass.getMethod("setDisplayImePolicy", int, int).invoke(wm, id, 0)
        else wm.javaClass.getMethod("setShouldShowIme", int, Boolean::class.javaPrimitiveType).invoke(wm, id, true)
    }.onFailure { say("keyboard stays on the phone: ${it.cause ?: it}") }

    private val inputManager: Any by lazy {
        runCatching { Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)!! }
            .getOrElse { android.hardware.input.InputManager::class.java.getDeclaredMethod("getInstance").invoke(null)!! }
    }
    private val injectEvent by lazy {
        inputManager.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
    }
    private val setDisplayId by lazy { InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType) }

    private fun inject(e: InputEvent, id: Int) {
        runCatching { setDisplayId.invoke(e, id); injectEvent.invoke(inputManager, e, 0) }
            .onFailure { say("inject failed: ${it.cause ?: it}") }
    }

    private fun exec(vararg args: String): String {
        val p = ProcessBuilder(*args).redirectErrorStream(true).start()
        return p.inputStream.bufferedReader().readText().trim().also { p.waitFor() }
    }

    /** 系统要求包名与 uid 相符：uid 2000 对应 com.android.shell。 */
    private class ShellContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName() = SHELL
        override fun getOpPackageName() = SHELL
        override fun getApplicationContext(): Context = this
        @SuppressLint("NewApi")
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(Process.myUid()).setPackageName(SHELL).build()
    }

    companion object {
        private const val SHELL = "com.android.shell"

        // PUBLIC | OWN_CONTENT_ONLY；Android 13 起再加 TRUSTED | OWN_DISPLAY_GROUP | ALWAYS_UNLOCKED |
        // TOUCH_FEEDBACK_DISABLED | OWN_FOCUS，手机息屏、锁屏时车机照常。
        // 故意不设 DESTROY_CONTENT_ON_REMOVAL：断开后地图回到手机屏幕，导航不中断。
        private val FLAGS = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            (if (Build.VERSION.SDK_INT >= 33) (1 shl 10) or (1 shl 11) or (1 shl 12) or (1 shl 13) or (1 shl 14) else 0)

        /** 标准输出由启动它的应用读走，写进诊断日志。 */
        private fun say(s: String) = println("app-helper: $s")

        private fun service(name: String) = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java).invoke(null, name) as IBinder

        private fun systemContext(): Context {
            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getMethod("currentActivityThread").invoke(null)
                ?: at.getDeclaredConstructor().apply { isAccessible = true }.newInstance().also {
                    at.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, it)
                }
            return at.getMethod("getSystemContext").invoke(thread) as Context
        }

        /** 参数：provider authority、一次性口令、用户编号。 */
        @JvmStatic
        fun main(args: Array<String>) {
            say("start uid=${Process.myUid()} sdk=${Build.VERSION.SDK_INT}")
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
            try {
                val server = AppDisplayServer()
                val reply = handOver(args[0], args[2].toInt(), Bundle().apply {
                    putString(AppHelper.TOKEN, args[1])
                    putBinder(AppHelper.BINDER, server)
                })
                val client = reply?.getBinder(AppHelper.BINDER) ?: error("app refused the helper")
                client.linkToDeath({ server.release(); exitProcess(0) }, 0)
                say("connected")
            } catch (e: Throwable) {
                say("failed: ${e.cause ?: e}")
                exitProcess(1)
            }
            Looper.loop()
        }

        /** 通过本应用的 ContentProvider 把 Binder 交回去。shell 不是正式应用，只能走系统的 External 入口。 */
        private fun handOver(authority: String, user: Int, extras: Bundle): Bundle? {
            val am = ActivityManager::class.java.getMethod("getService").invoke(null)!!
            val str = String::class.java
            val holder = am.javaClass.getMethod("getContentProviderExternal", str, Int::class.javaPrimitiveType, IBinder::class.java, str)
                .invoke(am, authority, user, Binder(), null) ?: error("provider not found")
            val provider = holder.javaClass.getField("provider").get(holder)!!
            val bundle = Bundle::class.java
            val method = AppHelper.METHOD
            return provider.javaClass.run {
                when {
                    Build.VERSION.SDK_INT >= 31 -> {
                        val who = AttributionSource.Builder(Process.myUid()).setPackageName(SHELL).build()
                        getMethod("call", AttributionSource::class.java, str, str, str, bundle).invoke(provider, who, authority, method, null, extras)
                    }
                    Build.VERSION.SDK_INT == 30 -> getMethod("call", str, str, str, str, str, bundle)
                        .invoke(provider, SHELL, null, authority, method, null, extras)
                    else -> getMethod("call", str, str, str, str, bundle).invoke(provider, SHELL, authority, method, null, extras)
                }
            } as Bundle?
        }
    }
}
