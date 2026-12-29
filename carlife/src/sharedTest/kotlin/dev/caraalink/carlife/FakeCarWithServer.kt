package dev.caraalink.carlife

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import kotlin.concurrent.thread

/**
 * 站在手机车联那一侧的假服务：真实 TCP、真实 RSA/AES/MD5，监听七个随机端口。
 * 它按协议文档独立组包，用来检查客户端，不能替代真机上的小米 CarWith。
 */
class FakeCarWithServer(
    private val actualSize: Pair<Int, Int>? = null,
    private val badProof: Boolean = false,
    private val frames: List<ByteArray> = TestStream.packets(),
    private val pictureOnlyAfterReset: Boolean = false,
    /** null 时用随机端口；真机同款固定端口给 :fakecarwith 用。 */
    fixedPorts: CarLifePorts? = null,
    /** 真实编码器：开始时用请求的宽高帧率启动，返回“要关键帧”的回调。 */
    private val live: ((Triple<Int, Int, Int>, (ByteArray) -> Unit) -> () -> Unit)? = null,
) : AutoCloseable {
    private val loop = InetAddress.getByName("127.0.0.1")
    private val servers = List(7) { ServerSocket(fixedPorts?.all?.get(it) ?: 0, 5, loop) }
    val ports = servers.map { it.localPort }.let { CarLifePorts(it[0], it[1], it[2], it[3], it[4], it[5], it[6]) }

    class Ctrl(val type: Int, val body: ProtoReader)

    val control = LinkedBlockingQueue<Ctrl>()
    val commands = CopyOnWriteArrayList<Int>()
    val heartbeats = LinkedBlockingQueue<Int>()
    @Volatile var requested: Triple<Int, Int, Int>? = null
    @Volatile var features: Map<String, Int> = emptyMap()
    @Volatile var rounds = 0
    @Volatile private var closed = false
    @Volatile private var current: List<Socket> = emptyList()
    @Volatile private var cipher: BodyCipher? = null

    init {
        thread(isDaemon = true, name = "fake-carwith") {
            while (!closed) {
                val socks = runCatching { servers.map { it.accept() } }.getOrNull() ?: return@thread
                current = socks
                rounds++
                runCatching { serve(socks) }
                socks.forEach { runCatching { it.close() } }
            }
        }
    }

    fun dropRound() = current.forEach { runCatching { it.close() } }

    fun sendCommand(type: Int, body: ByteArray = Wire.EMPTY) =
        current[0].getOutputStream().write(Wire.cmd(type, cipher!!.encrypt(body)))

    fun sendAudio(lane: Int, type: Int, body: ByteArray, encrypted: Boolean) =
        current[lane].getOutputStream().write(Wire.media(type, if (encrypted) cipher!!.encrypt(body) else body))

    fun nextControl(): Ctrl = control.poll(5, TimeUnit.SECONDS) ?: error("no control message")

    private fun serve(s: List<Socket>) {
        cipher = null
        val input = s[0].getInputStream().framed()
        val out = s[0].getOutputStream()
        fun tx(type: Int, body: ByteArray = Wire.EMPTY) = out.write(Wire.cmd(type, cipher?.encrypt(body) ?: body))

        val seed = ByteArray(16).also { SecureRandom().nextBytes(it) }
        thread(isDaemon = true) {
            runCatching {
                val hb = s[1].getInputStream().framed()
                while (true) Wire.readMedia(hb).let { if (it.type == Msg.VIDEO_HEARTBEAT) heartbeats.add(it.timestamp) }
            }
        }
        thread(isDaemon = true) {
            runCatching {
                val c = s[5].getInputStream().framed()
                while (true) Wire.readCmd(c).let { control.add(Ctrl(it.type, ProtoReader.parse(cipher!!.decrypt(it.body)))) }
            }
        }
        var askKey: () -> Unit = {}
        while (true) {
            val f = Wire.readCmd(input)
            val body = cipher?.decrypt(f.body) ?: f.body
            commands += f.type
            val p = ProtoReader.parse(body)
            when (f.type) {
                Msg.HU_PROTOCOL_VERSION -> {
                    check(p.int(1) == 4 && p.int(2) == 1)
                    tx(Msg.VERSION_MATCH_STATUS, ProtoWriter().varint(1, 1).build())
                    tx(Msg.MD_INFO, ProtoWriter().string(4, "Xiaomi").string(14, "24129PN74C").string(20, "36").build())
                }
                Msg.HU_INFO -> check(!p.string(23).isNullOrBlank() && !p.string(24).isNullOrBlank())
                Msg.HU_AUTH_REQUEST -> {
                    val challenge = p.string(1)!!
                    check(challenge.startsWith("2.0;") && '-' !in challenge)
                    val nonce = challenge.substring(4)
                    val proof = Handshake.md5("CARLIFEXiaomi24129PN74C36$nonce")
                    tx(Msg.MD_AUTH_RESPONSE, ProtoWriter().string(1, if (badProof) proof.reversed() else proof).build())
                }
                Msg.HU_AUTH_RESULT -> {
                    tx(Msg.MD_AUTH_RESULT, ProtoWriter().varint(1, 1).build())
                    tx(Msg.MD_FEATURE_REQUEST)
                }
                Msg.HU_FEATURE_RESPONSE -> {
                    features = p.messages(2).associate { it.string(1)!! to it.int(2)!! }
                    tx(Msg.MD_RSA_KEY_REQUEST)
                }
                Msg.HU_RSA_PUBLIC_KEY -> {
                    val key = KeyFactory.getInstance("RSA")
                        .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(p.string(1))))
                    val wrapped = Cipher.getInstance("RSA/ECB/PKCS1Padding").run { init(Cipher.ENCRYPT_MODE, key); doFinal(seed) }
                    tx(Msg.MD_AES_SEED, ProtoWriter().string(1, Base64.getEncoder().encodeToString(wrapped)).build())
                }
                Msg.HU_AES_ACK -> { cipher = BodyCipher(seed); tx(Msg.MD_ENCRYPT_READY) }
                Msg.VIDEO_ENCODER_INIT -> {
                    requested = Triple(p.int(1)!!, p.int(2)!!, p.int(3)!!)
                    val (w, h) = actualSize ?: (p.int(1)!! to p.int(2)!!)
                    tx(Msg.VIDEO_ENCODER_INIT_DONE, ProtoWriter().varint(1, w).varint(2, h).varint(3, 30).build())
                }
                Msg.VIDEO_ENCODER_START -> if (live != null) askKey = live.invoke(requested!!) { data ->
                    s[1].getOutputStream().write(Wire.media(Msg.VIDEO_DATA, cipher!!.encrypt(data), 1))
                } else if (!pictureOnlyAfterReset) sendVideo(s[1])
                Msg.VIDEO_ENCODER_RESET -> if (live != null) askKey() else sendVideo(s[1])
            }
        }
    }

    private fun sendVideo(s: Socket) = frames.forEach {
        s.getOutputStream().write(Wire.media(Msg.VIDEO_DATA, cipher!!.encrypt(it), 1))
    }

    override fun close() {
        closed = true
        servers.forEach { runCatching { it.close() } }
        dropRound()
    }
}

/** 手工拼的最小 H.264 码流：只有 NAL 头和切片首位有意义，足够检查分帧。 */
object TestStream {
    /** 1280x720 Baseline 的 SPS。 */
    val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0xC0.toByte(), 0x1F, 0xD9.toByte(), 0x00, 0x50, 0x05, 0xBB.toByte(), 0x01, 0x10, 0x00, 0x00, 0x03, 0x00, 0x10, 0x00, 0x00, 0x03, 0x03, 0xC0.toByte(), 0xF1.toByte(), 0x83.toByte(), 0x24, 0x80.toByte())
    val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xCB.toByte(), 0x83.toByte(), 0xCB.toByte(), 0x20)
    fun idr(tag: Int) = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x11, tag.toByte(), 0x22)
    fun p(tag: Int) = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x33, tag.toByte(), 0x44)

    fun packets(): List<ByteArray> {
        val stream = sps + pps + idr(1) + p(2) + p(3)
        // 故意切在 NAL 中间甚至起始码中间。
        return listOf(stream.copyOfRange(0, 7), stream.copyOfRange(7, 31), stream.copyOfRange(31, 47), stream.copyOfRange(47, stream.size))
    }
}
