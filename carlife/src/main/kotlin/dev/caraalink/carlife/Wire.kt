/*
 * CarLife 4.1 本机接入（车机侧角色）。
 * 协议事实与状态机移植自 HyperCar（https://github.com/fw867/hypercar，GPL-3.0），用 Kotlin 重新实现。
 * SPDX-License-Identifier: GPL-3.0-only
 */
package dev.caraalink.carlife

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** 手机端车联服务在 127.0.0.1 上监听的七个端口，顺序就是拨号顺序。 */
data class CarLifePorts(
    val cmd: Int = 7240,
    val video: Int = 8240,
    val media: Int = 9240,
    val tts: Int = 9241,
    val vr: Int = 9242,
    val ctrl: Int = 9340,
    val data: Int = 9440,
) {
    val all get() = listOf(cmd, video, media, tts, vr, ctrl, data)
}

/** 0x0001_8xxx 是车机发给手机，0x0001_0xxx 是手机发给车机。 */
object Msg {
    const val HU_PROTOCOL_VERSION = 0x18001
    const val VERSION_MATCH_STATUS = 0x10002
    const val HU_INFO = 0x18003
    const val MD_INFO = 0x10004
    const val VIDEO_ENCODER_INIT = 0x18007
    const val VIDEO_ENCODER_INIT_DONE = 0x10008
    const val VIDEO_ENCODER_START = 0x18009
    const val VIDEO_ENCODER_RESET = 0x1800B
    const val SCREEN_ON = 0x10018
    const val FOREGROUND = 0x1001B
    const val GO_TO_DESKTOP = 0x10021
    /** 手机上报各模块（导航、音乐、语音等）是否开启。 */
    const val MODULE_STATUS = 0x10026
    const val MODULE_CONTROL = 0x18028
    /** 旧版明文协议里，手机确认收到功能列表。 */
    const val MD_FEATURE_ACK = 0x10022
    const val HU_GO_TO_FOREGROUND = 0x18025
    const val HU_STATISTIC_INFO = 0x18027
    const val HU_AUTH_REQUEST = 0x18048
    const val MD_AUTH_RESPONSE = 0x10049
    const val HU_AUTH_RESULT = 0x1804A
    const val MD_AUTH_RESULT = 0x1004B
    const val HU_AUTH_RESULT_ACK = 0x1804C
    const val MD_FEATURE_REQUEST = 0x10051
    const val HU_FEATURE_RESPONSE = 0x18052
    const val MD_EXIT = 0x10059
    const val MD_RSA_KEY_REQUEST = 0x1006A
    const val HU_RSA_PUBLIC_KEY = 0x1806B
    const val MD_AES_SEED = 0x1006C
    const val HU_AES_ACK = 0x1806D
    const val MD_ENCRYPT_READY = 0x1006E
    const val HU_THEME = 0x18078

    const val VIDEO_DATA = 0x20001
    const val VIDEO_HEARTBEAT = 0x20002

    const val MEDIA_INIT = 0x30001
    const val MEDIA_STOP = 0x30002
    const val MEDIA_PAUSE = 0x30003
    const val MEDIA_RESUME = 0x30004
    const val MEDIA_DATA = 0x30006
    const val TTS_INIT = 0x40001
    const val TTS_STOP = 0x40002
    const val TTS_DATA = 0x40003
    const val VR_INIT = 0x50002
    const val VR_DATA = 0x50003
    const val VR_STOP = 0x50004

    const val TOUCH_COMPOUND = 0x68001
    const val TOUCH_DOWN = 0x68002
    const val TOUCH_UP = 0x68003
    const val TOUCH_MOVE = 0x68004
    const val HARD_KEY = 0x68008
}

class Frame(val type: Int, val body: ByteArray, val timestamp: Int = 0) {
    override fun toString() = "0x%05X len=%d".format(type, body.size)
}

/** CMD/CTRL/DATA 用 8 字节头，视频和三路音频用 12 字节头，全部大端。 */
object Wire {
    private const val MAX_MEDIA_BODY = 32 * 1024 * 1024

    fun cmd(type: Int, body: ByteArray = EMPTY): ByteArray {
        require(body.size <= 0xFFFF) { "CMD body too large: ${body.size}" }
        return ByteBuffer.allocate(8 + body.size)
            .putShort(body.size.toShort()).putShort(0).putInt(type).put(body).array()
    }

    fun media(type: Int, body: ByteArray = EMPTY, timestamp: Int = 0): ByteArray =
        ByteBuffer.allocate(12 + body.size).putInt(body.size).putInt(timestamp).putInt(type).put(body).array()

    /** 流正常结束时抛 [java.io.EOFException]。 */
    fun readCmd(input: DataInputStream): Frame {
        val len = input.readUnsignedShort()
        input.readUnsignedShort()
        val type = input.readInt()
        return Frame(type, input.readBody(len))
    }

    fun readMedia(input: DataInputStream): Frame {
        val len = input.readInt()
        if (len < 0 || len > MAX_MEDIA_BODY) throw IOException("bad media length $len")
        val ts = input.readInt()
        val type = input.readInt()
        return Frame(type, input.readBody(len), ts)
    }

    private fun DataInputStream.readBody(len: Int): ByteArray =
        if (len == 0) EMPTY else ByteArray(len).also { readFully(it) }

    val EMPTY = ByteArray(0)
}

/** 握手完成后的正文加密。算法由对端协议规定（AES/ECB/PKCS7），空正文保持为空。 */
class BodyCipher(seed: ByteArray) {
    private val key = SecretKeySpec(seed.also {
        require(it.size == 16 || it.size == 24 || it.size == 32) { "bad AES seed length ${it.size}" }
    }, "AES")

    // Cipher 不是线程安全的，各通道线程各用一份。
    private val enc = ThreadLocal.withInitial { cipher(Cipher.ENCRYPT_MODE) }
    private val dec = ThreadLocal.withInitial { cipher(Cipher.DECRYPT_MODE) }

    private fun cipher(mode: Int) = Cipher.getInstance("AES/ECB/PKCS5Padding").also { it.init(mode, key) }

    fun encrypt(b: ByteArray): ByteArray = if (b.isEmpty()) b else enc.get().doFinal(b)
    fun decrypt(b: ByteArray): ByteArray = if (b.isEmpty()) b else dec.get().doFinal(b)
}

/** 只用到 varint 和 length-delimited 两种线型，手写即可，不引入 protobuf 运行库。 */
class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun varint(field: Int, value: Long) = apply { raw(field.toLong() shl 3); raw(value) }
    fun varint(field: Int, value: Int) = varint(field, value.toLong())
    fun bool(field: Int, value: Boolean) = varint(field, if (value) 1L else 0L)
    fun bytes(field: Int, value: ByteArray) = apply {
        raw((field.toLong() shl 3) or 2)
        raw(value.size.toLong())
        out.write(value)
    }
    fun string(field: Int, value: String) = bytes(field, value.toByteArray(Charsets.UTF_8))
    fun build(): ByteArray = out.toByteArray()

    private fun raw(value: Long) {
        var v = value
        while (v and 0x7FL.inv() != 0L) {
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }
}

class ProtoReader private constructor(private val fields: Map<Int, List<Any>>) {
    fun long(field: Int): Long? = fields[field]?.firstNotNullOfOrNull { it as? Long }
    fun int(field: Int): Int? = long(field)?.toInt()
    fun bytes(field: Int): ByteArray? = fields[field]?.firstNotNullOfOrNull { it as? ByteArray }
    fun string(field: Int): String? = bytes(field)?.toString(Charsets.UTF_8)
    fun messages(field: Int): List<ProtoReader> =
        fields[field].orEmpty().filterIsInstance<ByteArray>().map { parse(it) }

    companion object {
        /** 截断或损坏的尾部直接丢弃，已解析的字段仍然有效。 */
        fun parse(b: ByteArray): ProtoReader {
            val fields = LinkedHashMap<Int, MutableList<Any>>()
            var i = 0
            fun varint(): Long? {
                var shift = 0
                var value = 0L
                while (i < b.size && shift < 64) {
                    val c = b[i++].toInt()
                    value = value or ((c and 0x7F).toLong() shl shift)
                    if (c and 0x80 == 0) return value
                    shift += 7
                }
                return null
            }
            while (i < b.size) {
                val tag = varint() ?: break
                val field = (tag ushr 3).toInt()
                val value: Any? = when ((tag and 7).toInt()) {
                    0 -> varint()
                    1 -> if (b.size - i >= 8) b.copyOfRange(i, i + 8).also { i += 8 } else null
                    2 -> {
                        val len = varint()
                        if (len == null || len < 0 || len > b.size - i) null
                        else b.copyOfRange(i, i + len.toInt()).also { i += len.toInt() }
                    }
                    5 -> if (b.size - i >= 4) b.copyOfRange(i, i + 4).also { i += 4 } else null
                    else -> null
                }
                if (value == null) break
                fields.getOrPut(field) { mutableListOf() }.add(value)
            }
            return ProtoReader(fields)
        }
    }
}

fun InputStream.framed() = DataInputStream(buffered(64 * 1024))
