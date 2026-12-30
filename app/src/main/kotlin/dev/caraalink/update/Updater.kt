package dev.caraalink.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import dev.caraalink.BuildConfig
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** 应用内更新：查询 → 下载 → 核对 → 打开系统安装界面。最后一步始终由用户确认。 */
object Updater {
    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object NothingPublished : State
        data object UpToDate : State
        class Available(val release: UpdateCheck.Release) : State
        class Downloading(val release: UpdateCheck.Release, val percent: Int) : State
        class Ready(val release: UpdateCheck.Release, val file: File) : State
        class Failed(val message: String, val release: UpdateCheck.Release? = null) : State
    }

    var state by mutableStateOf<State>(State.Idle)
        private set

    fun check() {
        if (state is State.Checking || state is State.Downloading) return
        state = State.Checking
        background {
            state = try {
                val latest = UpdateCheck.latest()
                when {
                    latest == null -> State.NothingPublished
                    UpdateCheck.isNewer(latest.version, BuildConfig.VERSION_NAME) -> State.Available(latest)
                    else -> State.UpToDate
                }
            } catch (e: Exception) {
                Log.w(TAG, "check failed: $e")
                State.Failed("检查失败，请确认手机能访问 GitHub 后重试")
            }
        }
    }

    fun download(context: Context, release: UpdateCheck.Release) {
        val apk = release.apk ?: return
        if (state is State.Downloading) return
        state = State.Downloading(release, 0)
        val app = context.applicationContext
        background {
            // 放在应用私有目录，核对之后别的应用改不了它。
            val file = File(folder(app).apply { deleteRecursively(); mkdirs() }, "update.apk")
            state = try {
                fetch(apk, file) { state = State.Downloading(release, it) }
                val problem = inspect(app, file)
                if (problem == null) State.Ready(release, file) else {
                    file.delete()
                    State.Failed(problem, release)
                }
            } catch (e: Exception) {
                Log.w(TAG, "download failed: $e")
                file.delete()
                State.Failed(if (e is CorruptDownload) "安装包不完整，请重新下载" else "下载失败，请检查网络后重试", release)
            }
        }
    }

    fun canInstall(context: Context) = context.packageManager.canRequestPackageInstalls()

    fun permissionIntent(context: Context) =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    fun installIntent(context: Context, file: File): Intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file), "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)

    internal class CorruptDownload(message: String) : IOException(message)

    /** 边下载边算校验值，大小或校验值不符就抛出异常。 */
    internal fun fetch(apk: UpdateCheck.Apk, into: File, onPercent: (Int) -> Unit) {
        val c = UpdateCheck.open(apk.url)
        try {
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            var shown = 0
            c.inputStream.use { input ->
                into.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > apk.size) throw CorruptDownload("longer than ${apk.size}")
                        digest.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                        val percent = (total * 100 / apk.size).toInt()
                        if (percent != shown) { shown = percent; onPercent(percent) }
                    }
                }
            }
            if (total != apk.size) throw CorruptDownload("$total of ${apk.size} bytes")
            if (hex(digest.digest()) != apk.sha256) throw CorruptDownload("sha256 mismatch")
        } finally {
            c.disconnect()
        }
    }

    /** 核对安装包：同一个应用、同一个签名、版本更新。没有问题返回 null，否则返回给用户看的原因。 */
    @Suppress("DEPRECATION")
    internal fun inspect(context: Context, file: File): String? {
        val pm = context.packageManager
        // 有些系统读安装包时不给新式签名信息，所以旧式的也一起要。
        val flags = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        val next = pm.getPackageArchiveInfo(file.path, flags) ?: return "安装包无法识别，请重新下载"
        val mine = pm.getPackageInfo(context.packageName, flags)
        return when {
            next.packageName != mine.packageName -> "下载到的不是 HamzaCarLink，已删除"
            !sameSigner(signers(mine), signers(next)) -> "安装包签名与当前应用不一致，已删除。请到发布页手动下载"
            next.longVersionCode <= mine.longVersionCode -> "下载到的版本并不比现在的新，已删除"
            else -> null
        }
    }

    internal fun sameSigner(mine: Set<String>, next: Set<String>) = mine.isNotEmpty() && mine == next

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo): Set<String> {
        val certs = info.signingInfo?.apkContentsSigners?.takeIf { it.isNotEmpty() } ?: info.signatures ?: return emptySet()
        return certs.map { hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }.toSet()
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun folder(context: Context) = File(context.filesDir, "updates")
    private fun background(body: () -> Unit) = Thread(body, "updater").apply { isDaemon = true }.start()
    private const val TAG = "Updater"
}
