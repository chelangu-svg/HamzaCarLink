package dev.caraalink.aa

import android.content.Context
import dev.caraalink.androidauto.PhoneIdentity
import java.io.File
import java.security.KeyFactory
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * 扮演车机时出示的证书和私钥，来源见 `assets/aa/PROVENANCE.md`。改写自 AA-Bridge。
 * `<外部文件目录>/aa/` 里有同名文件时优先使用，不用重新编译就能替换。
 * 只出示第一张证书：带上签发者以后握手数据会变长，与手机接受过的不同。
 */
object AaIdentity {
    @Volatile private var cached: PhoneIdentity? = null

    @Synchronized
    fun load(context: Context): PhoneIdentity = cached ?: run {
        val leaf = CertificateFactory.getInstance("X.509").generateCertificates(read(context, "headunit.crt").inputStream()).first() as X509Certificate
        val pem = String(read(context, "headunit.key"), Charsets.US_ASCII)
        require("BEGIN RSA PRIVATE KEY" !in pem) { "headunit.key must be PKCS#8" }
        val der = Base64.getMimeDecoder().decode(pem.lineSequence().filterNot { it.startsWith("-----") }.joinToString(""))
        PhoneIdentity(leaf, KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der)))
    }.also { cached = it }

    private fun read(context: Context, name: String): ByteArray =
        File(context.getExternalFilesDir(null), "aa/$name").takeIf { it.isFile && it.length() > 0 }?.readBytes()
            ?: context.assets.open("aa/$name").use { it.readBytes() }
}
