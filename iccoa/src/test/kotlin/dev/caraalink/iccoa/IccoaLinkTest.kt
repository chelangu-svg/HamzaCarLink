package dev.caraalink.iccoa

import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.aionlink.iccoa.UCarFrameReader
import org.aionlink.iccoa.UCarFrameWriter
import org.aionlink.iccoa.ExperimentalAuthCrypto
import org.junit.Assert.*
import org.junit.Test

/** 车机一侧用 Java 自带的加密库独立实现（来自 AionLink Open 的测试），对着真实的 Rust 库和 JNI 接口跑。 */
class IccoaLinkTest {
    private val events = LinkedBlockingQueue<String>()
    private var sessionKey: ByteArray? = null
    private val callbacks = object : IccoaCallbacks {
        override fun bind(fd: Int) = false.also { check(fd > 0) }
        override fun authenticated(local: String, key: ByteArray): Boolean { sessionKey = key; return events.add("authenticated $local") }
        override fun log(line: String) = Unit
        override fun connected() { events.add("connected"); error("回调里的异常不能影响会话") }
        override fun refresh() { events.add("refresh") }
        override fun key(action: Int, code: Int, android: Int) { events.add("key $action $code $android") }
        override fun touch(data: IntArray) { events.add("touch ${data.toList()}") }
        override fun play(width: Int, height: Int, fps: Int, screenWidth: Int, screenHeight: Int, audio: Boolean, touch: Boolean, tcp: Boolean) { events.add("play") }
        override fun videoStopped(reason: String) { events.add("stopped $reason") }
        override fun failed(why: Int, detail: String) { events.add("failed ${IccoaFailure.entries[why]}") }
    }
    private fun next() = events.poll(5, TimeUnit.SECONDS)
    private fun ports() = List(5) { ServerSocket(0) }.map { s -> s.localPort.also { s.close() } }.let { IccoaPorts(it[0], it[1], it[2], it[3], it[4]) }

    private fun encoded(key: ECPublicKey): ByteArray {
        fun coordinate(n: BigInteger): ByteArray {
            val raw = n.toByteArray(); val size = minOf(32, raw.size)
            return ByteArray(32).also { System.arraycopy(raw, raw.size - size, it, 32 - size, size) }
        }
        return coordinate(key.w.affineX) + coordinate(key.w.affineY)
    }
    private fun peer(socket: Socket, wrongPin: Boolean) {
        socket.soTimeout = 3000
        val stream = DataInputStream(socket.getInputStream())
        val header = ByteArray(20); stream.readFully(header)
        val decoded = UCarFrameReader.header(header)
        val body = ByteArray(decoded.totalBytes - 20); stream.readFully(body)
        val proto = CodedInputStream.newInstance(body)
        val values = mutableMapOf<Int, ByteArray>()
        var workModes = -1
        while (true) {
            val tag = proto.readTag(); if (tag == 0) break
            if (tag in listOf(18, 26, 34, 42, 50)) values[tag] = proto.readByteArray()
            else if (tag == 80) workModes = proto.readInt32() else proto.skipField(tag)
        }
        check(decoded.sequence == 1L && workModes == 261)
        val localAuth = values.getValue(18); val localAgreement = values.getValue(34); val localNonce = values.getValue(50)
        val clientKey = MessageDigest.getInstance("SHA-256").digest(localNonce + "123456".toByteArray())
        val expectedClientProof = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(clientKey, "HmacSHA256")); doFinal(localAuth) }
        check(MessageDigest.isEqual(expectedClientProof, values.getValue(26)))
        val clientAuth = ExperimentalAuthCrypto.decodePublicPoint(localAuth)
        check(Signature.getInstance("SHA256withECDSA").run {
            initVerify(clientAuth); update(localAgreement + localNonce); verify(values.getValue(42))
        })
        val generator = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val auth = generator.generateKeyPair(); val agreement = generator.generateKeyPair()
        val peerAuth = encoded(auth.public as ECPublicKey); val peerAgreement = encoded(agreement.public as ECPublicKey)
        val peerNonce = ByteArray(32) { (it + 1).toByte() }
        val key = MessageDigest.getInstance("SHA-256").digest(peerNonce + localNonce + (if (wrongPin) "000000" else "123456").toByteArray())
        val proof = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(peerAuth + localAuth) }
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(auth.private); update(peerAgreement + localAgreement + peerNonce + localNonce); sign()
        }
        val output = ByteArrayOutputStream(); val writer = CodedOutputStream.newInstance(output)
        writer.writeInt32(1, 1793); writer.writeByteArray(2, peerAuth); writer.writeByteArray(3, proof)
        writer.writeByteArray(4, peerAgreement); writer.writeByteArray(5, signature); writer.writeByteArray(6, peerNonce)
        // A successful default result may be omitted by a protobuf encoder.
        writer.flush()
        val replyBody = output.toByteArray()
        val reply = ByteBuffer.allocate(20 + replyBody.size).putInt(20 + replyBody.size).putInt(decoded.sequence.toInt())
            .putInt(1).put(18).put(3).putShort(2).putShort(0).putShort(0).put(replyBody).array()
        val crc = UCarFrameReader.crc16Arc(reply, 18); reply[18] = (crc ushr 8).toByte(); reply[19] = crc.toByte()
        socket.getOutputStream().write(reply)
        if (wrongPin) return
        // Independent peer-side derivation: ECDH, salt SHA-256(client nonce || peer nonce), HKDF info "session_key".
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(agreement.private); doPhase(ExperimentalAuthCrypto.decodePublicPoint(localAgreement), true); generateSecret()
        }
        val salt = MessageDigest.getInstance("SHA-256").digest(localNonce + peerNonce)
        val prk = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(salt, "HmacSHA256")); doFinal(secret) }
        val sessionKey = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(prk, "HmacSHA256")); update("session_key".toByteArray()); doFinal(byteArrayOf(1))
        }.copyOf(16)
        val confirmHeader = ByteArray(20); stream.readFully(confirmHeader)
        val confirm = UCarFrameReader.header(confirmHeader)
        check(confirm.authMessageLabel == "AUTH_CONFIRM_STATIC_CANDIDATE" && confirm.source == 1 && confirm.sequence == 2L)
        val confirmBody = ByteArray(confirm.totalBytes - 20); stream.readFully(confirmBody)
        val confirmProto = CodedInputStream.newInstance(confirmBody)
        check(confirmProto.readTag() == 10)
        val envelope = ByteBuffer.wrap(confirmProto.readByteArray())
        val iv = ByteArray(envelope.int).also { envelope.get(it) }
        val sealed = ByteArray(envelope.int).also { envelope.get(it) }
        val plain = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(128, iv)); doFinal(sealed)
        }
        check(String(plain) == socket.inetAddress.hostAddress + ":0")
    }
    @Test fun loopbackPeerAuthenticatesProofAndRejectsWrongPin() {
        for (wrong in listOf(false, true)) ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 3000
            val worker = Executors.newSingleThreadExecutor()
            try {
                val serverResult = worker.submit { server.accept().use { peer(it, wrong) } }
                val pin = "123456".toByteArray()
                sessionKey = null
                val result = IccoaLink(callbacks, ports()).use { it.authenticate("127.0.0.1", "127.0.0.1", pin, "test-only", "test-phone", server.localPort) }
                assertEquals(if (wrong) "RESPONSE_BAD_PROOF; result=0; version=EXPECTED; workModes=NONE"
                    else "RESPONSE_VERIFIED_PROOF_AND_SIGNATURE; result=0; version=EXPECTED; workModes=NONE; CONFIRM_SENT; then=CLOSED_AFTER_CONFIRM", result)
                assertTrue(pin.all { it == 0.toByte() })
                assertEquals(if (wrong) null else 16, sessionKey?.size)
                serverResult.get(4, TimeUnit.SECONDS)
            } finally { worker.shutdownNow() }
        }
    }
    @Test fun carConnectsBackSendsKeysAndTouch() {
        val ports = ports()
        val key = ByteArray(16) { it.toByte() }
        val link = IccoaLink(callbacks, ports)
        assertNull(link.listen("127.0.0.1", key))
        assertNotNull("端口已被占用", IccoaLink(callbacks, ports).use { it.listen("127.0.0.1", key) })
        Socket("127.0.0.1", ports.control).use { car ->
            assertEquals("connected", next())
            val body = ExperimentalAuthCrypto.sessionSeal(key, UCarFrameWriter.varintField(2, 8103))
            car.getOutputStream().write(UCarFrameWriter.frame(UCarFrameWriter.flags(0, 1, 0), 1, 12, body, 1, 1))
            assertEquals("key 0 8103 3", next())
            Socket("127.0.0.1", ports.touch).use { touch ->
                touch.getOutputStream().write("""{"type":1,"action":0,"width":100,"height":50,"count":1,"trackID0":0,"x0":7,"y0":8}""".toByteArray())
                assertEquals("touch [0, 100, 50, 0, 7, 8]", next())
            }
            assertTrue("还没有画面连接", link.video(byteArrayOf(1), true))
        }
        assertEquals("failed LOST", next())
        link.close(); link.close()
        assertEquals("关闭后不起作用", 0, link.readAudio(ByteArray(IccoaLink.AUDIO_SLICE)))
        assertNull(link.listen("127.0.0.1", key))
        assertNull(events.poll(200, TimeUnit.MILLISECONDS))
    }
    @Test fun networkDetailsCrossTheBoundary() {
        val info = String(IccoaLink.clientInfo("A1B2C3", "测试 \"手机\"", "123456", "02:00:00:00:00:00", true)!!)
        assertTrue(info, "测试 \\\"手机\\\"" in info && "123456" in info)
        assertNull(IccoaLink.clientInfo("A1B2C3", "x", "12", "02:00:00:00:00:00", true))
        val n = IccoaLink.serverInfo("""{"ssid":"DIRECT-ab-test","psk":"test-only-passphrase","mac":"02:11:22:33:44:66","freq":5180}""".toByteArray())
        assertEquals("DIRECT-ab-test" to 5180, n.ssid to n.frequency); assertFalse(n.hotspot)
        val e = assertThrows(IllegalArgumentException::class.java) { IccoaLink.serverInfo("""{"ssid":"x","psk":"secret-value","mac":"0","freq":1}""".toByteArray()) }
        assertEquals("SSID", e.message)
        assertEquals("192.0.2.4", IccoaLink.sourceAddress("192.0.2.1", listOf("fe80::1/64", "192.0.2.4/24")))
        assertNull(IccoaLink.sourceAddress("192.0.2.1", emptyList()))
        assertThrows(IllegalArgumentException::class.java) { IccoaLink(callbacks).use { it.listen("nonsense", ByteArray(16)) } }
    }
}
