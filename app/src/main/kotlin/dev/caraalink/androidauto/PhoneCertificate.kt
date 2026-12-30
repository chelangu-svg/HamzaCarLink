package dev.caraalink.androidauto

import android.content.Context
import net.prototux.aare.aap.PhoneIdentity
import net.prototux.aare.aap.cert.SelfSignedCertificate
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * 车机用来辨认手机的证书。默认在本机生成一张自签名的，多数原厂车机不认，部分第三方车机可以；
 * 用户自己有证书时可以导入。私钥只存在应用私有目录，不进日志，也不随备份带走。
 */
object PhoneCertificate {
    private fun file(context: Context) = File(context.noBackupFilesDir, "android-auto-phone.pem")
    private fun imported(context: Context) = File(context.noBackupFilesDir, "android-auto-imported.pem")

    fun isImported(context: Context) = imported(context).exists()

    @Synchronized
    fun load(context: Context): PhoneIdentity {
        imported(context).takeIf { it.exists() }?.let { f -> runCatching { parse(f.readText()) }.getOrNull()?.let { return it } }
        val own = file(context)
        own.takeIf { it.exists() }?.let { f -> runCatching { parse(f.readText()) }.getOrNull()?.let { return it } }
        val g = SelfSignedCertificate.generate("HamzaCarLink")
        own.writeText(pem("CERTIFICATE", g.certificate.encoded) + pem("PRIVATE KEY", g.keyPair.private.encoded))
        return PhoneIdentity(g.certificate, g.keyPair.private)
    }

    /** 证书和私钥可以在一个文件里，也可以分成两个。内容不成对时抛 [IllegalArgumentException]。 */
    @Synchronized
    fun import(context: Context, texts: List<String>) {
        val all = texts.joinToString("\n")
        parse(all)
        imported(context).writeText(all)
    }

    @Synchronized
    fun removeImported(context: Context) { imported(context).delete() }

    internal fun parse(text: String): PhoneIdentity {
        val blocks = BLOCK.findAll(text).map { it.groupValues[1] to Base64.getMimeDecoder().decode(it.groupValues[2]) }.toList()
        val factory = CertificateFactory.getInstance("X.509")
        val certs = blocks.filter { it.first == "CERTIFICATE" }
            .map { factory.generateCertificate(ByteArrayInputStream(it.second)) as X509Certificate }
        require(certs.isNotEmpty()) { "文件里没有证书" }
        val key = blocks.firstNotNullOfOrNull { (type, der) ->
            when (type) {
                "PRIVATE KEY" -> key(der)
                "RSA PRIVATE KEY" -> key(wrapPkcs1(der))
                else -> null
            }
        }
        requireNotNull(key) { "文件里没有可用的私钥（不支持带密码的私钥）" }
        val leaf = certs.firstOrNull { matches(it, key) }
        requireNotNull(leaf) { "证书和私钥不是一对" }
        return PhoneIdentity(leaf, key, certs - leaf)
    }

    private fun key(der: ByteArray): PrivateKey = runCatching { KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der)) }
        .getOrElse { throw IllegalArgumentException("私钥格式不对，需要 RSA 私钥") }

    private fun matches(cert: X509Certificate, key: PrivateKey): Boolean = runCatching {
        val probe = "HamzaCarLink".toByteArray()
        val signed = Signature.getInstance("SHA256withRSA").run { initSign(key); update(probe); sign() }
        Signature.getInstance("SHA256withRSA").run { initVerify(cert.publicKey); update(probe); verify(signed) }
    }.getOrDefault(false)

    /** PKCS#1 私钥外面套一层 PKCS#8 头。 */
    private fun wrapPkcs1(der: ByteArray): ByteArray {
        val algorithm = byteArrayOf(0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 1, 1, 1, 5, 0)
        return tlv(0x30, byteArrayOf(2, 1, 0) + algorithm + tlv(4, der))
    }

    private fun tlv(tag: Int, body: ByteArray): ByteArray {
        val n = body.size
        val length = when {
            n < 0x80 -> byteArrayOf(n.toByte())
            n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
            else -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        }
        return byteArrayOf(tag.toByte()) + length + body
    }

    private fun pem(type: String, der: ByteArray) =
        "-----BEGIN $type-----\n${Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)}\n-----END $type-----\n"

    private val BLOCK = Regex("-----BEGIN ([A-Z ]+)-----([A-Za-z0-9+/=\\s]+)-----END \\1-----")
}
