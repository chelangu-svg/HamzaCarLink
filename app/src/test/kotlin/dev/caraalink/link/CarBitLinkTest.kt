package dev.caraalink.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList

/** 用替身车机走无线连接，核对 Kotlin 和 Rust 之间的每个回调。协议细节在 rust/src/carbit/tests.rs。 */
class CarBitLinkTest {
    private class Recorder : CarCallbacks {
        val calls = CopyOnWriteArrayList<String>()
        override fun log(line: String) = Unit
        override fun clientInfo(json: String) { calls += "info $json" }
        override fun carBluetooth(json: String) { calls += "bluetooth $json" }
        override fun answer(command: Int): ByteArray? = if (command == 0x10430) "位置".toByteArray() else null
        override fun allowed(local: String) = local == "127.0.0.1"
        override fun configure(width: Int, height: Int, encodeWidth: Int, encodeHeight: Int, fps: Int, bitRate: Int) { calls += "configure $width $height $encodeWidth $encodeHeight $fps $bitRate" }
        override fun startVideo() = true
        override fun redraw() = Unit
        override fun streaming() { calls += "streaming" }
        override fun touch(event: FloatArray) { calls += "touch " + event.joinToString(" ") }
        override fun key(key: Int) { calls += "key $key" }
        override fun closed(reason: String) { calls += "closed $reason" }
    }

    private fun le(size: Int, fill: ByteBuffer.() -> Unit) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array()
    private fun request(type: Int, body: ByteArray = ByteArray(0)) = le(8 + body.size) { putShort(type.toShort()); putShort(body.size.toShort()); putInt(0); put(body) }
    private fun pxc(cmd: Int, body: ByteArray = ByteArray(0)) = (16 + body.size).let { n -> le(n) { putInt(cmd); putInt(n); putInt(cmd xor n); putInt(0); put(body) } }
    private fun event(vararg v: Int) = request(0x20, le(10) { v.forEach { putShort(it.toShort()) } })
    private fun Socket.read(n: Int) = getInputStream().readNBytes(n)
    private fun Socket.write(b: ByteArray) = getOutputStream().write(b)
    private fun eventually(condition: () -> Boolean) { val end = System.nanoTime() + 10_000_000_000; while (!condition() && System.nanoTime() < end) Thread.sleep(5); assertTrue(condition()) }

    @Test fun `every callback and call crosses the bridge`() {
        val r = Recorder()
        val link = CarBitLink.wireless(r, CarPhone("小米", "Xiaomi", "M", 34, 1080, 2400), true, TouchCalibration(1f, 0.1f, 1f, 0f), false)
        val control = Socket("127.0.0.1", 10921).apply { soTimeout = 10_000 }
        control.write(request(0x10, le(24) { putShort(1290); putShort(720); putInt(30); putInt(1); putInt(0); putInt(0); putInt(4_000_000) }))
        assertEquals(0x11, control.read(16)[0].toInt())
        control.write(event(2, 645, 360, 0, 0) + event(4, 0, 0, 0, 1044))
        eventually { r.calls.size == 3 }
        assertEquals("configure 1290 720 1280 720 30 4000000", r.calls[0])
        val touch = r.calls[1].split(" ").drop(1).map { it.toFloat() }
        assertEquals(0.6f * 1279, touch[3], 0.1f)
        assertEquals("key 1044", r.calls[2])

        val main = Socket("127.0.0.1", 10922).apply { soTimeout = 10_000 }
        main.write(pxc(0x10000) + pxc(0x10010, "{\"HUName\":\"车\"}".toByteArray()) + pxc(0x10430))
        main.read(16)
        main.read(ByteBuffer.wrap(main.read(16)).order(ByteOrder.LITTLE_ENDIAN).getInt(4) - 16).let { assertTrue(String(it).contains("\"phoneBrand\":\"小米\"")) }
        assertEquals("位置", String(main.read(16 + 6), 16, 6))
        eventually { "info {\"HUName\":\"车\"}" in r.calls }
        main.write(pxc(0x10400, "{\"name\":\"蓝牙\"}".toByteArray()))
        eventually { "bluetooth {\"name\":\"蓝牙\"}" in r.calls }

        val video = Socket("127.0.0.1", 10920).apply { soTimeout = 10_000 }
        link.reset(pull = true)
        eventually { "streaming" in r.calls }
        link.config(byteArrayOf(7))
        video.write(request(0x72))
        eventually { link.stats(false).requests == 1L }
        assertFalse(link.frame(byteArrayOf(1), key = false))
        assertTrue(link.frame(byteArrayOf(5), key = true))
        assertArrayEquals(byteArrayOf(1, 0, 0, 0, 7, 1, 0, 0, 0, 5), video.read(10))
        assertTrue(CarBitLink.listening && CarBitLink.accepted >= 3)

        link.stop("再见")
        assertEquals("closed 再见", r.calls.last())
        link.release()
        assertTrue(link.frame(byteArrayOf(1), key = false))
        assertEquals(0L, link.stats(false).sent)
    }

    @Test fun `only the wifi direct interface is accepted`() {
        assertTrue(CarBitLink.acceptsInterface("p2p-wlan0-0"))
        listOf("wlan0", "lo", null).forEach { assertFalse(CarBitLink.acceptsInterface(it)) }
    }
}
