package io.github.hypercar.wired

import android.content.Context
import java.io.File

/** 有线 CarPlay 的 Root 组件随应用附带，有完全对应手机内核的组件就用，没有就用系统自带的 USB 功能；开始连接时才复制到 /data/local/tmp，不需要刷模块或重启。 */
internal object WiredComponents {
    private const val ROOT = "wired"

    fun kernel(): String = System.getProperty("os.version").orEmpty()

    /** 解到应用目录并返回；安装包没有带组件时返回 null。对不上内核的组件绝不带上。 */
    fun unpack(context: Context, kernel: String = kernel()): File? {
        val assets = context.assets
        val module = "$ROOT/kernels/$kernel/carplay_gadget.ko"
        if (assets.list("$ROOT/bin").isNullOrEmpty()) return null
        val dir = File(context.filesDir, ROOT)
        dir.deleteRecursively()
        for (part in listOf("scripts", "bin")) assets.list("$ROOT/$part").orEmpty().forEach { copy(context, "$ROOT/$part/$it", File(dir, "$part/$it")) }
        copy(context, "$ROOT/deploy.sh", File(dir, "deploy.sh"))
        if (kernel.isNotEmpty() && runCatching { assets.open(module).close() }.isSuccess) {
            copy(context, module, File(dir, "modules/carplay_gadget.ko"))
        }
        return dir
    }

    private fun copy(context: Context, asset: String, to: File) {
        to.parentFile?.mkdirs()
        context.assets.open(asset).use { input -> to.outputStream().use(input::copyTo) }
    }

    /** 启动命令：先放好附带的组件（没有就用已经刷好的），再启动。 */
    fun startCommand(unpacked: File?, env: String): String =
        (unpacked?.let { "sh '${it.path}/deploy.sh' '${it.path}' || exit 1; " } ?: "") +
            "[ -f /data/local/tmp/m4-start.sh ] || exit 4; " +
            "$env sh /data/local/tmp/m4-start.sh"
}
