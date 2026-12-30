package dev.caraalink.update

import dev.caraalink.BuildConfig
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** 查询 GitHub Releases 的最新正式版。只在用户点击时联网，不带任何设备信息。 */
object UpdateCheck {
    /** “用户名/仓库名”，来自 gradle.properties 的 updateRepo；为空时界面不显示检查更新。 */
    val repo: String = BuildConfig.UPDATE_REPO

    /** 发布页上的安装包。[sha256] 由 GitHub 计算。 */
    data class Apk(val url: String, val size: Long, val sha256: String)

    /** [apk] 为空表示这个版本没有可以核对的安装包，只能去网页下载。 */
    class Release(val version: String, val page: String, val apk: Apk?)

    /** 阻塞，不要在主线程调用。还没有发布过任何版本时返回 null。 */
    fun latest(): Release? {
        val c = open("https://api.github.com/repos/$repo/releases/latest")
        try {
            c.setRequestProperty("Accept", "application/vnd.github+json")
            return when (val code = c.responseCode) {
                200 -> parse(c.inputStream.bufferedReader().readText())
                404 -> null
                else -> throw IOException("HTTP $code")
            }
        } finally {
            c.disconnect()
        }
    }

    internal fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 20_000
        setRequestProperty("User-Agent", "HamzaCarLink")
    }

    /** 网址都由仓库名、标签和文件名拼出，不直接使用服务器返回的网址。 */
    internal fun parse(json: String): Release {
        val o = JSONObject(json)
        val tag = o.getString("tag_name")
        require(SAFE_NAME.matches(tag)) { "unexpected tag" }
        val assets = o.optJSONArray("assets")
        val apk = (0 until (assets?.length() ?: 0)).map { assets!!.getJSONObject(it) }.firstNotNullOfOrNull { a ->
            val name = a.optString("name")
            val sha = a.optString("digest").removePrefix("sha256:").lowercase()
            val size = a.optLong("size")
            if (name.endsWith(".apk") && SAFE_NAME.matches(name) && SHA256.matches(sha) && size in 1..MAX_APK) {
                Apk("https://github.com/$repo/releases/download/$tag/$name", size, sha)
            } else null
        }
        return Release(tag.removePrefix("v"), "https://github.com/$repo/releases/tag/$tag", apk)
    }

    private val SAFE_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
    private val SHA256 = Regex("[0-9a-f]{64}")
    private const val MAX_APK = 200L * 1024 * 1024

    /** 逐段按数字比较，所以 1.10 比 1.9 新，1.1 与 1.1.0 相同。 */
    fun isNewer(candidate: String, current: String): Boolean {
        fun parts(v: String) = v.removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val a = parts(candidate)
        val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val d = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
            if (d != 0) return d > 0
        }
        return false
    }
}
