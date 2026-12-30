/*
 * CarLife 4.1 本机接入（车机侧角色）。
 * 协议事实与状态机移植自 HyperCar（https://github.com/fw867/hypercar，GPL-3.0），用 Kotlin 重新实现。
 * SPDX-License-Identifier: GPL-3.0-only
 */
package dev.caraalink.carlife

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher

/** 我们以车机身份报给手机的信息。蓝牙地址和名称是协议必填字段。 */
data class HeadUnitIdentity(
    val manufacturer: String = "HamzaCarLink",
    val model: String = "HamzaCarLink HU",
    val btAddress: String = "00:11:22:33:44:55",
    val btName: String = "HamzaCarLink",
)

data class VideoRequest(val width: Int, val height: Int, val fps: Int) {
    /** 宽高取偶数，长边不超过 2560，等比缩小。 */
    fun normalized(): VideoRequest {
        val longest = maxOf(width, height)
        val scale = if (longest > MAX_EDGE) MAX_EDGE.toDouble() / longest else 1.0
        fun edge(v: Int) = ((v * scale).toInt() and 1.inv()).coerceAtLeast(2)
        return VideoRequest(edge(width), edge(height), fps.coerceIn(1, 60))
    }
    companion object { const val MAX_EDGE = 2560 }
}

class HandshakeException(message: String) : Exception(message)

/**
 * 命令通道的状态机。只处理消息，不碰 socket：[receive] 吃一条已解密的消息，返回要发出去的消息。
 * 挑战应答、通道准入、加密就绪是三道独立的门，都过了才请求视频。
 */
class Handshake(
    private val identity: HeadUnitIdentity,
    private val video: VideoRequest,
    private val log: (String) -> Unit = {},
    private val nonce: String = UUID.randomUUID().toString().replace("-", ""),
    private val dialect: Dialect = Dialect.ENCRYPTED_41,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val keyPair: () -> KeyPair = { KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair() },
) {
    class Source(val width: Int, val height: Int, val fps: Int)

    @Volatile var cipher: BodyCipher? = null
        private set
    @Volatile var source: Source? = null
        private set
    @Volatile var phone: String? = null
        private set
    /** 对端已经开始认证，说明它是活的，握手期限可以放宽。 */
    @Volatile var sawAuthentication = false
        private set

    @Volatile var versionRejected = false
        private set

    val started: Boolean get() = source != null
    val encryptedReady: Boolean get() = proofOk && admitted && ready

    private var matched = false
    private var info: Triple<String, String, String>? = null
    private var proofOk = false
    private var admitted = false
    private var featuresRequested = false
    private var featuresSent = false
    private var ready = false
    private var initSent = false
    private var rsa: KeyPair? = null
    private var plainInfo = false
    private var featureAck = false
    private var featureDeadline = Long.MAX_VALUE

    fun open(): List<Frame> = listOf(Frame(Msg.HU_PROTOCOL_VERSION, ProtoWriter().varint(1, dialect.major).varint(2, dialect.minor).build()))

    /** 定时调用：明文 3.0 的对端可能不回应功能列表，等够两秒就直接请求画面。 */
    @Synchronized
    fun tick(): List<Frame> = if (dialect.plain) mutableListOf<Frame>().also(::advancePlain) else emptyList()

    @Synchronized
    fun receive(type: Int, body: ByteArray): List<Frame> {
        val out = mutableListOf<Frame>()
        if (dialect.plain && receivePlain(type, body, out)) { advancePlain(out); return out }
        when (type) {
            Msg.VERSION_MATCH_STATUS -> {
                val status = ProtoReader.parse(body).int(1)
                if (status != 1) reject(status)
                if (!matched) {
                    matched = true
                    out += statistics()
                }
            }
            Msg.MD_INFO -> {
                if (!matched) fail("MD_INFO 先于版本确认到达")
                if (info == null) {
                    val p = ProtoReader.parse(body)
                    fun text(id: Int) = p.string(id)?.takeIf { it.isNotBlank() } ?: fail("MD_INFO 缺少字段 $id")
                    info = Triple(text(4), text(14), text(20))
                    phone = "${info!!.first} ${info!!.second} (SDK ${info!!.third})"
                    log("phone=$phone")
                    out += Frame(Msg.HU_INFO, ProtoWriter().string(1, "Android").string(13, identity.manufacturer)
                        .string(14, identity.model).string(19, "14").string(23, identity.btAddress)
                        .string(24, identity.btName).build())
                    out += Frame(Msg.HU_AUTH_REQUEST, ProtoWriter().string(1, "2.0;$nonce").build())
                }
            }
            Msg.MD_AUTH_RESPONSE -> {
                sawAuthentication = true
                val (brand, model, sdk) = info ?: fail("认证应答先于 MD_INFO 到达")
                if (!proofOk) {
                    val proof = ProtoReader.parse(body).string(1)
                    val expected = md5("CARLIFE$brand$model$sdk$nonce")
                    if (proof != expected) fail("手机车联的挑战应答不匹配")
                    proofOk = true
                    out += Frame(Msg.HU_AUTH_RESULT, ProtoWriter().bool(1, true).build())
                }
            }
            Msg.MD_AUTH_RESULT -> {
                sawAuthentication = true
                val result = ProtoReader.parse(body).int(1)
                if (info == null || result != 1) fail("手机车联未准入本次连接（result=$result）")
                if (!admitted) {
                    admitted = true
                    out += Frame(Msg.HU_AUTH_RESULT_ACK, Wire.EMPTY)
                }
            }
            Msg.MD_FEATURE_REQUEST -> featuresRequested = true
            Msg.MD_RSA_KEY_REQUEST -> {
                val pair = rsa ?: keyPair().also { rsa = it }
                val spki = Base64.getEncoder().encodeToString(pair.public.encoded)
                out += Frame(Msg.HU_RSA_PUBLIC_KEY, ProtoWriter().string(1, spki).build())
            }
            Msg.MD_AES_SEED -> {
                val pair = rsa ?: fail("AES 种子先于 RSA 公钥到达")
                val wrapped = ProtoReader.parse(body).string(1) ?: fail("AES 种子为空")
                val seed = Cipher.getInstance("RSA/ECB/PKCS1Padding").run {
                    init(Cipher.DECRYPT_MODE, pair.private)
                    doFinal(Base64.getMimeDecoder().decode(wrapped))
                }
                // 应答必须在装上密钥之后发出；正文为空，加不加密都一样。
                cipher = BodyCipher(seed)
                out += Frame(Msg.HU_AES_ACK, Wire.EMPTY)
            }
            Msg.MD_ENCRYPT_READY -> {
                if (cipher == null) fail("加密就绪先于密钥到达")
                ready = true
            }
            Msg.VIDEO_ENCODER_INIT_DONE -> if (initSent && source == null) {
                val p = ProtoReader.parse(body)
                val w = p.int(1) ?: 0
                val h = p.int(2) ?: 0
                if (w < 2 || h < 2) fail("手机车联返回了无效画面尺寸 ${w}x$h")
                out += Frame(Msg.VIDEO_ENCODER_START, Wire.EMPTY)
                source = Source(w, h, p.int(3)?.takeIf { it > 0 } ?: video.fps)
                log("video init done: ${w}x$h@${source!!.fps}")
            }
            Msg.FOREGROUND, Msg.SCREEN_ON -> if (matched) out += Frame(Msg.HU_GO_TO_FOREGROUND, Wire.EMPTY)
            // 只在开始加密之前应答，与 HyperCar 一致；之后的上报只表示播放状态变化。
            Msg.MODULE_STATUS -> if (matched && cipher == null) modulesToOpen(body)?.let { out += Frame(Msg.MODULE_CONTROL, it) }
            Msg.MD_EXIT -> fail("手机车联主动退出")
        }
        if (dialect.plain) { advancePlain(out); return out }
        if (!featuresSent && proofOk && featuresRequested) {
            featuresSent = true
            // VOICE_MIC=1：语音助手用手机麦克风，本应用不采集车机麦克风。
            out += Frame(Msg.HU_FEATURE_RESPONSE,
                features(listOf("CONTENT_ENCRYPTION" to 1, "VOICE_MIC" to 1, "DISABLE_RESOLUTION_OPTION" to 1)).build())
        }
        if (!initSent && encryptedReady) requestVideo(out)
        return out
    }

    private fun requestVideo(out: MutableList<Frame>) {
        initSent = true
        val v = video.normalized()
        log("request video ${v.width}x${v.height}@${v.fps}")
        out += Frame(Msg.VIDEO_ENCODER_INIT, ProtoWriter().varint(1, v.width).varint(2, v.height).varint(3, v.fps).build())
    }

    /** 明文版本与 4.1 不同的消息在这里处理并返回 true，其余走公共分支。 */
    private fun receivePlain(type: Int, body: ByteArray, out: MutableList<Frame>): Boolean {
        when (type) {
            Msg.VERSION_MATCH_STATUS -> {
                val status = ProtoReader.parse(body).int(1)
                if (status != 1) reject(status)
                if (matched) return true
                matched = true
                out += statistics()
                if (dialect == Dialect.PLAIN_32) out += Frame(Msg.HU_AUTH_REQUEST, ProtoWriter().string(1, "CarLife_1.0.0").build())
            }
            Msg.MD_INFO -> if (!plainInfo) {
                plainInfo = true
                val p = ProtoReader.parse(body)
                phone = listOfNotNull(p.string(4), p.string(14)).joinToString(" ").ifBlank { null }
                log("phone=$phone (CarLife ${dialect.major}.${dialect.minor})")
                val v = video.normalized()
                out += Frame(Msg.HU_INFO, ProtoWriter().string(1, "Android").string(2, "unknown").string(3, "unknown")
                    .string(4, identity.manufacturer).string(5, "arm64-v8a").string(6, "arm64-v8a").string(7, identity.model)
                    .string(8, "${v.width}x${v.height}").string(13, identity.manufacturer).string(14, identity.model)
                    .string(19, "14").string(23, identity.btAddress).string(24, identity.btName).build())
            }
            Msg.MD_AUTH_RESPONSE -> if (dialect != Dialect.PLAIN_32) encryptedPeer()
            Msg.MD_RSA_KEY_REQUEST, Msg.MD_AES_SEED, Msg.MD_ENCRYPT_READY -> encryptedPeer()
            Msg.MD_AUTH_RESULT -> {
                val result = ProtoReader.parse(body).int(1)
                if (!matched || result != 1) fail("手机车联未准入本次连接（result=$result）")
                admitted = true
                out += Frame(Msg.HU_AUTH_RESULT_ACK, Wire.EMPTY)
            }
            Msg.MD_FEATURE_ACK -> featureAck = featuresSent
            else -> return false
        }
        return true
    }

    private fun advancePlain(out: MutableList<Frame>) {
        val v32 = dialect == Dialect.PLAIN_32
        if (!featuresSent && matched && plainInfo && (!v32 || featuresRequested)) {
            featuresSent = true
            featureDeadline = clockMs() + FEATURE_WAIT_MS
            val features = if (v32) listOf("FOCUS_UI" to 0, "VOICE_MIC" to 1, "AUDIO_TRANSMISSION_MODE" to 0)
                else listOf("CONTENT_ENCRYPTION" to 0, "VOICE_MIC" to 1, "CONNECT_TYPE" to 5, "I_FRAME_INTERVAL" to 20, "DISABLE_RESOLUTION_OPTION" to 1)
            val w = features(features)
            if (!v32) w.varint(3, 0).string(4, identity.btName).string(5, identity.btAddress)
            out += Frame(Msg.HU_FEATURE_RESPONSE, w.build())
        }
        if (!initSent && featuresSent && (if (v32) admitted else featureAck || clockMs() >= featureDeadline)) requestVideo(out)
    }

    private fun features(list: List<Pair<String, Int>>) = ProtoWriter().varint(1, list.size).also { w ->
        list.forEach { (k, v) -> w.bytes(2, ProtoWriter().string(1, k).varint(2, v).build()) }
    }

    private fun statistics() = Frame(Msg.HU_STATISTIC_INFO, ProtoWriter().string(1, "carlinkbridge").string(2, "4.0.0")
        .varint(3, 16).string(4, "20352101").varint(5, 0).varint(6, 0).varint(7, 0).build())

    private fun reject(status: Int?): Nothing {
        versionRejected = true
        fail("手机车联拒绝了协议 ${dialect.major}.${dialect.minor}（status=$status）")
    }

    private fun encryptedPeer(): Nothing {
        sawAuthentication = true
        fail("手机车联要求加密，改用协议 4.1")
    }

    /**
     * 请手机打开它报上来的模块，否则导航等声音可能没有数据。
     * 音乐（3）关着表示已暂停，语音（4）和麦克风（6）关着表示没在用，都不能替用户打开。
     */
    private fun modulesToOpen(body: ByteArray): ByteArray? {
        val modules = ProtoReader.parse(body).messages(2).mapNotNull { m -> (m.int(1) ?: return@mapNotNull null) to (m.int(2) ?: 0) }
        log("modules " + modules.joinToString(" ") { (id, on) -> "$id=$on" })
        val open = modules.filter { (id, on) -> id in 1..9 && (on != 0 || id !in KEEP_CLOSED) }.map { it.first }.distinct()
        if (open.isEmpty()) return null
        return ProtoWriter().varint(1, open.size).also { w ->
            open.forEach { w.bytes(2, ProtoWriter().varint(1, it).varint(2, 1).build()) }
        }.build()
    }

    private fun fail(message: String): Nothing = throw HandshakeException(message)

    companion object {
        const val FEATURE_WAIT_MS = 2_000L
        private val KEEP_CLOSED = setOf(3, 4, 6)

        fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
