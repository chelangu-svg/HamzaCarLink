package dev.caraalink.root

import java.util.concurrent.TimeUnit

/** 只在用户打开“使用 Root”后才会调用。每条命令单独起一个 su，执行完就退出，不常驻。 */
object RootShell {
    class Result(val code: Int, val output: String) { val ok get() = code == 0 }

    fun available(): Boolean = run("id").let { it.ok && it.output.contains("uid=0") }

    fun run(command: String, timeoutSeconds: Long = 15): Result {
        val p = try {
            ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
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

/** 一项可撤销的系统设置。界面会把两条命令原样显示给用户。 */
class RootTweak(val title: String, val why: String, val apply: String, val revert: String) {
    companion object {
        fun all(pkg: String) = listOf(
            RootTweak(
                "加入电池优化白名单",
                "息屏后系统不会冻结本应用，画面不中断。",
                "cmd deviceidle whitelist +$pkg",
                "cmd deviceidle whitelist -$pkg",
            ),
            RootTweak(
                "允许后台弹出界面",
                "插上车机时，本应用在后台也能打开 CarWith 入口。数字 10021 是 MIUI/HyperOS 自有的权限编号，其它系统会报错，可以忽略。",
                "appops set $pkg SYSTEM_ALERT_WINDOW allow; appops set $pkg 10021 allow",
                "appops set $pkg SYSTEM_ALERT_WINDOW default; appops set $pkg 10021 default",
            ),
        )
    }
}
