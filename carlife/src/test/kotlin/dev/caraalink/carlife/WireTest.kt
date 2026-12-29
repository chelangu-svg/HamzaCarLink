package dev.caraalink.carlife

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WireTest {
    @Test fun `command header is length reserved type in big endian`() {
        assertArrayEquals(byteArrayOf(0, 2, 0, 0, 0, 1, 0x80.toByte(), 1, 9, 8), Wire.cmd(Msg.HU_PROTOCOL_VERSION, byteArrayOf(9, 8)))
    }

    @Test fun `media header carries a four byte length and a timestamp`() {
        val b = Wire.media(Msg.VIDEO_HEARTBEAT, Wire.EMPTY, 0x01020304)
        assertArrayEquals(byteArrayOf(0, 0, 0, 0, 1, 2, 3, 4, 0, 2, 0, 2), b)
        val f = Wire.readMedia(Wire.media(Msg.VIDEO_DATA, byteArrayOf(1, 2, 3), 7).inputStream().framed())
        assertEquals(Msg.VIDEO_DATA, f.type); assertEquals(7, f.timestamp); assertArrayEquals(byteArrayOf(1, 2, 3), f.body)
    }

    @Test fun `absurd media length is rejected before allocating`() {
        val b = byteArrayOf(0x7F, 0, 0, 0, 0, 0, 0, 0, 0, 2, 0, 1)
        try { Wire.readMedia(b.inputStream().framed()); fail() } catch (e: java.io.IOException) { assertTrue(e.message!!.contains("length")) }
    }

    @Test fun `protobuf known vector and round trip`() {
        // protobuf 官方文档的例子：字段 1 = 150，字段 2 = "testing"。
        assertArrayEquals(byteArrayOf(8, 0x96.toByte(), 1), ProtoWriter().varint(1, 150).build())
        assertArrayEquals(byteArrayOf(0x12, 7) + "testing".toByteArray(), ProtoWriter().string(2, "testing").build())
        val p = ProtoReader.parse(ProtoWriter().varint(1, 300).string(2, "小米").bytes(3, ProtoWriter().varint(1, 5).build()).build())
        assertEquals(300, p.int(1)); assertEquals("小米", p.string(2)); assertEquals(5, p.messages(3).single().int(1)); assertNull(p.int(9))
    }

    @Test fun `truncated protobuf keeps the fields before the damage`() {
        val good = ProtoWriter().varint(1, 1).build()
        assertEquals(1, ProtoReader.parse(good + byteArrayOf(0x12, 50, 1)).int(1))
    }

    @Test fun `cipher matches the FIPS 197 vector and leaves empty bodies alone`() {
        val key = ByteArray(16) { it.toByte() }
        val plain = ByteArray(16) { (it * 0x11).toByte() }
        val c = BodyCipher(key)
        val expect = "69c4e0d86a7b0430d8cdb78070b4c55a".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(expect, c.encrypt(plain).copyOf(16))
        assertArrayEquals(plain, c.decrypt(c.encrypt(plain)))
        assertEquals(0, c.encrypt(Wire.EMPTY).size)
    }

    @Test fun `video request keeps the ratio and even edges`() {
        assertEquals(VideoRequest(1920, 720, 30), VideoRequest(1920, 720, 30).normalized())
        assertEquals(VideoRequest(2560, 960, 60), VideoRequest(3840, 1440, 90).normalized())
        assertEquals(VideoRequest(1278, 718, 30), VideoRequest(1279, 719, 30).normalized())
    }
}
