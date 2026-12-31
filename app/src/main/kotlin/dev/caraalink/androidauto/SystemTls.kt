package dev.caraalink.androidauto

import java.io.ByteArrayOutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
import javax.net.ssl.SSLException
import javax.net.ssl.X509ExtendedTrustManager

/** 手机出示给车机的证书和私钥。 */
class PhoneIdentity(val certificate: X509Certificate, val privateKey: PrivateKey, val chain: List<X509Certificate> = emptyList())

/**
 * Android Auto 的 TLS：手机是服务端，车机是客户端（[client]），数据装在协议自己的帧里。改写自 AARE 的 Cryptor。
 * 用系统的实现：有的老车机只支持 RSA 密钥交换加 CBC，系统还保留着，Rust 的 TLS 库已经去掉。
 * 读和写可以在两个线程上同时进行，各用各的缓冲区。
 */
class SystemTls(id: PhoneIdentity, private val client: Boolean = false) {
    private val engine: SSLEngine
    private var output: ByteBuffer
    private var input: ByteBuffer
    /** 不够一个记录的尾巴，等下一段。 */
    private var rest = ByteArray(0)

    init {
        val keys = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        keys.setKeyEntry("phone", id.privateKey, CharArray(0), (listOf(id.certificate) + id.chain).toTypedArray())
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, CharArray(0)) }.keyManagers
        engine = SSLContext.getInstance("TLS").apply { init(managers, arrayOf(AnyCar), SecureRandom()) }.createSSLEngine().apply {
            useClientMode = client
            // 车机用 TLS 1.2，有的遇到 1.3 的扩展会出错。
            supportedProtocols.filter { it == "TLSv1.2" }.let { if (it.isNotEmpty()) enabledProtocols = it.toTypedArray() }
            if (!client) wantClientAuth = true
            if (!client) enabledCipherSuites = supportedCipherSuites.filter { s -> s.startsWith("TLS_") && WEAK.none { it in s } }
                .sortedBy { if ("GCM" in it || "CHACHA" in it) 0 else 1 }.toTypedArray()
            beginHandshake()
        }
        output = ByteBuffer.allocate(engine.session.packetBufferSize)
        input = ByteBuffer.allocate(engine.session.applicationBufferSize)
    }

    /** 0 握手：第一个字节表示是否完成，后面是要发给车机的数据；1 加密；2 解密。编号与 Rust 的 Tls 一致。 */
    fun step(step: Int, data: ByteArray): ByteArray = when (step) {
        0 -> handshake(data)
        1 -> run(data) { seal(it) }
        else -> if (client) join(data) else run(data) { open(it) }
    }

    private fun handshake(data: ByteArray): ByteArray {
        val from = ByteBuffer.wrap(rest + data)
        val out = ByteArrayOutputStream().apply { write(0) }
        while (true) {
            when (engine.handshakeStatus) {
                HandshakeStatus.NEED_TASK -> while (true) engine.delegatedTask?.run() ?: break
                HandshakeStatus.NEED_WRAP -> out.write(seal(ByteBuffer.allocate(0)))
                HandshakeStatus.NEED_UNWRAP -> if (!from.hasRemaining() || open(from) == null) break // 等下一段
                else -> break
            }
        }
        rest = ByteArray(from.remaining()).also { from.get(it) }
        val done = engine.handshakeStatus.let { it == HandshakeStatus.NOT_HANDSHAKING || it == HandshakeStatus.FINISHED }
        return out.toByteArray().also { it[0] = if (done) 1 else 0 }
    }

    /** 手机的记录可能跨两帧，不完整的留到下一帧。 */
    private fun join(data: ByteArray): ByteArray {
        val from = ByteBuffer.wrap(rest + data)
        val out = ByteArrayOutputStream(data.size)
        while (from.hasRemaining()) out.write(open(from) ?: break)
        rest = ByteArray(from.remaining()).also { from.get(it) }
        return out.toByteArray()
    }

    private inline fun run(data: ByteArray, one: (ByteBuffer) -> ByteArray?): ByteArray {
        val from = ByteBuffer.wrap(data)
        val out = ByteArrayOutputStream(data.size + 64)
        while (from.hasRemaining()) {
            val before = from.remaining()
            val b = one(from) ?: throw SSLException("truncated TLS record in frame")
            out.write(b)
            if (b.isEmpty() && from.remaining() == before) break
        }
        return out.toByteArray()
    }

    private fun seal(from: ByteBuffer): ByteArray {
        while (true) {
            output.clear()
            val r = engine.wrap(from, output)
            if (r.status == Status.BUFFER_OVERFLOW) { output = ByteBuffer.allocate(output.capacity() * 2); continue }
            if (r.status == Status.CLOSED) throw SSLException("TLS closed")
            return output.array().copyOf(output.position())
        }
    }

    /** 数据不够一个记录时返回 null。 */
    private fun open(from: ByteBuffer): ByteArray? {
        while (true) {
            input.clear()
            val r = engine.unwrap(from, input)
            when (r.status) {
                Status.BUFFER_OVERFLOW -> input = ByteBuffer.allocate(input.capacity() * 2)
                Status.BUFFER_UNDERFLOW -> return null
                Status.CLOSED -> throw SSLException("TLS closed")
                else -> return input.array().copyOf(input.position())
            }
        }
    }

    /** 车机的证书不检查：开源和后装车机没有谷歌签发的证书。 */
    private object AnyCar : X509ExtendedTrustManager() {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?) = Unit
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?, socket: Socket?) = Unit
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?, engine: SSLEngine?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, type: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, type: String?, socket: Socket?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, type: String?, engine: SSLEngine?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private companion object { val WEAK = listOf("_anon_", "_NULL_", "_EXPORT_", "_DES_", "_RC4_", "_SCSV") }
}
