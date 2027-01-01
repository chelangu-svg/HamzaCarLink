package dev.caraalink.root

import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import dev.caraalink.ui.afterText
import java.util.concurrent.TimeUnit

/** 只在用户打开“使用 Root”后才会调用。每条命令单独起一个 su，执行完就退出，不常驻。 */
object RootShell {
    class Result(val code: Int, val output: String) { val ok get() = code == 0 }

    fun available(): Boolean = run("id").let { it.ok && it.output.contains("uid=0") }

    /** [uid] 为 2000 时以 shell 身份执行，权限比 Root 小。 */
    fun run(command: String, timeoutSeconds: Long = 15, uid: Int = 0): Result {
        val p = try {
            ProcessBuilder(if (uid == 0) listOf("su", "-c", command) else listOf("su", "$uid", "-c", command)).redirectErrorStream(true).start()
        } catch (e: Exception) {
            return Result(-1, "无法执行 su：${e.message}")
        }
        p.outputStream.close()
        val text = StringBuilder()
        val reader = Thread { runCatching { p.inputStream.bufferedReader().forEachLine { synchronized(text) { text.appendLine(it) } } } }
        reader.start()
        if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            return Result(-1, "超时，请检查 Root 管理器里的授权")
        }
        reader.join(500)
        return Result(p.exitValue(), synchronized(text) { text.toString().trim() })
    }
}

/** 一项可撤销的系统设置，命令在使用教程里逐条列出。[isOn] 读系统里的实际状态。 */
class RootTweak(val title: String, val why: String, val apply: String, val revert: String, val isOn: (Context) -> Boolean) {
    companion object {
        /** [app] 是要在后台打开的车联应用，来源不需要时为 null；[xiaomi] 表示系统有小米自己的“后台弹出界面”权限，编号 10021。 */
        fun all(pkg: String, app: String?, xiaomi: Boolean) = listOfNotNull(
            RootTweak(
                "保持后台运行", "息屏时画面不中断",
                "cmd deviceidle whitelist +$pkg",
                "cmd deviceidle whitelist -$pkg",
            ) { it.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(pkg) == true },
            RootTweak(
                "后台打开${app?.afterText()}", "连接车机时不用再点通知",
                "appops set $pkg SYSTEM_ALERT_WINDOW allow" + if (xiaomi) "; appops set $pkg 10021 allow" else "",
                "appops set $pkg SYSTEM_ALERT_WINDOW default" + if (xiaomi) "; appops set $pkg 10021 default" else "",
            ) { Settings.canDrawOverlays(it) }.takeIf { app != null },
        )
    }
}
