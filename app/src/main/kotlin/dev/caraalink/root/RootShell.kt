package dev.caraalink.root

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

/** 一项可撤销的系统设置。界面会把两条命令原样显示给用户。 */
class RootTweak(val title: String, val why: String, val apply: String, val revert: String) {
    companion object {
        /** [app] 是要在后台打开的车联应用，来源不需要时为 null；[xiaomi] 表示系统有小米自己的“后台弹出界面”权限。 */
        fun all(pkg: String, app: String?, xiaomi: Boolean) = listOfNotNull(
            RootTweak(
                "加入电池优化白名单",
                "息屏后系统不会冻结本应用，画面不中断。",
                "cmd deviceidle whitelist +$pkg",
                "cmd deviceidle whitelist -$pkg",
            ),
            RootTweak(
                "允许后台弹出界面",
                "插上车机时，本应用在后台也能打开 $app。" + if (xiaomi) "10021 是小米系统里“后台弹出界面”的编号。" else "",
                "appops set $pkg SYSTEM_ALERT_WINDOW allow" + if (xiaomi) "; appops set $pkg 10021 allow" else "",
                "appops set $pkg SYSTEM_ALERT_WINDOW default" + if (xiaomi) "; appops set $pkg 10021 default" else "",
            ).takeIf { app != null },
        )
    }
}
