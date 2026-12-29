package dev.caraalink.update

import dev.caraalink.BuildConfig
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** 查询 GitHub Releases 的最新正式版。只在用户点击时联网，不带任何设备信息，也不自动下载安装。 */
object UpdateCheck {
    /** “用户名/仓库名”，来自 gradle.properties 的 updateRepo；为空时界面不显示检查更新。 */
    val repo: String = BuildConfig.UPDATE_REPO

    class Release(val version: String, val page: String)

    /** 阻塞，不要在主线程调用。还没有发布过任何版本时返回 null。 */
    fun latest(): Release? {
        val c = URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 10_000
            c.readTimeout = 10_000
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("User-Agent", "HamzaCarLink")
            return when (val code = c.responseCode) {
                200 -> parse(c.inputStream.bufferedReader().readText())
                404 -> null
                else -> throw IOException("HTTP $code")
            }
        } finally {
            c.disconnect()
        }
    }

    /** 下载页地址由仓库名和标签拼出，不直接打开服务器返回的网址。 */
    internal fun parse(json: String): Release {
        val tag = JSONObject(json).getString("tag_name")
        require(Regex("[A-Za-z0-9._-]+").matches(tag)) { "unexpected tag" }
        return Release(tag.removePrefix("v"), "https://github.com/$repo/releases/tag/$tag")
    }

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
