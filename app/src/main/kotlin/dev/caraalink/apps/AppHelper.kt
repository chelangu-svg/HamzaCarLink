package dev.caraalink.apps

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/** 应用这一侧：用 Root 启动 [AppDisplayServer] 并等它把 Binder 交回来。 */
object AppHelper {
    internal const val METHOD = "helper"
    internal const val TOKEN = "token"
    internal const val BINDER = "binder"

    private val lock = ReentrantLock()
    private val arrived = lock.newCondition()
    private val token = UUID.randomUUID().toString()
    /** 辅助进程盯着它：本应用进程一死，辅助进程随之退出。 */
    private val alive = Binder()
    private var service: IAppDisplay? = null

    val connected: IAppDisplay? get() = lock.withLock { service?.takeIf { it.asBinder().isBinderAlive } }

    /** 以 uid 2000 执行的完整命令。 */
    internal fun command(context: Context) = "app_process -Djava.class.path=${context.applicationInfo.sourceDir} /system/bin " +
        "${AppDisplayServer::class.java.name} ${context.packageName}.helper $token ${Process.myUid() / 100_000}"

    /** 阻塞，不要在主线程调用。返回 null 时 [log] 里有原因。 */
    fun connect(context: Context, log: (String) -> Unit): IAppDisplay? {
        connected?.let { return it }
        val p = try {
            ProcessBuilder("su", "2000", "-c", command(context)).redirectErrorStream(true).start()
        } catch (e: Exception) {
            log("su failed: ${e.message}")
            return null
        }
        p.outputStream.close()
        thread(isDaemon = true, name = "app-helper-log") {
            runCatching { p.inputStream.bufferedReader().forEachLine(log) }
            log("app-helper exited: ${runCatching { p.waitFor() }.getOrNull()}")
            lock.withLock { arrived.signalAll() }
        }
        return lock.withLock {
            // 首次使用时 Root 管理器会弹窗，给用户留出点“允许”的时间。
            var left = TimeUnit.SECONDS.toNanos(20)
            while (connected == null && left > 0 && p.isAlive) left = arrived.awaitNanos(left)
            connected.also { if (it == null) { log("app-helper did not connect"); p.destroy() } }
        }
    }

    internal fun accept(extras: Bundle?, callerUid: Int): Bundle? {
        if (callerUid != 0 && callerUid != 2000) return null
        if (extras?.getString(TOKEN) != token) return null
        val s = IAppDisplay.Stub.asInterface(extras.getBinder(BINDER) ?: return null)
        lock.withLock { service = s; arrived.signalAll() }
        return Bundle().apply { putBinder(BINDER, alive) }
    }
}

/** 只用来接收辅助进程的 Binder：校验调用方 uid 和一次性口令，不提供任何数据。 */
class AppHelperProvider : ContentProvider() {
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? =
        if (method == AppHelper.METHOD) AppHelper.accept(extras, Binder.getCallingUid()) else null
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
