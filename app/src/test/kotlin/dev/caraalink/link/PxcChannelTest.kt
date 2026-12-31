package dev.caraalink.link

import dev.caraalink.diagnostics.DiagnosticLogger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
class PxcChannelTest {
    private class Recorder : MirrorStream {
        val writes = CopyOnWriteArrayList<ByteArray>()
        override val localId = 1
        @Volatile override var closed = false
        override fun write(data: ByteArray) { writes += data }
        override fun backlogAgeMs() = 0L
        override fun clearBacklog() = Unit
        fun commands() = writes.map { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).int }
    }

    private fun open(cmd: Int) = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(cmd).putInt(16).putInt(cmd xor 16).putInt(0).array()

    @Test fun thePhoneKeepsTellingTheCarItIsInTheForeground() {
        val channel = PxcChannel(DiagnosticLogger(RuntimeEnvironment.getApplication(), "test"), {}, screen = { 1224 to 2912 })
        val stream = Recorder()
        channel.onOpen(stream)
        channel.onData(stream, open(PxcChannel.P2C_CHANNEL))
        val until = System.currentTimeMillis() + 5_000
        while (stream.commands().count { it == PxcChannel.APP_FOREGROUND } < 2 && System.currentTimeMillis() < until) Thread.sleep(20)
        stream.closed = true
        channel.onClose(stream)
        assertTrue(stream.commands().count { it == PxcChannel.APP_FOREGROUND } >= 2)
        val packet = stream.writes.first { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).int == PxcChannel.APP_FOREGROUND }
        val head = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(packet.size, head.getInt(4))
        assertEquals(PxcChannel.APP_FOREGROUND xor packet.size, head.getInt(8))
        val body = JSONObject(String(packet, 16, packet.size - 16))
        assertEquals(1224, body.getInt("width"))
        assertEquals(2, body.getInt("mode"))
    }

    @Test fun theCarChannelGetsNoStatus() {
        val channel = PxcChannel(DiagnosticLogger(RuntimeEnvironment.getApplication(), "test"), {})
        val stream = Recorder()
        channel.onOpen(stream)
        channel.onData(stream, open(0x10000))
        Thread.sleep(200)
        assertEquals(listOf(0x10001), stream.commands())
    }
}
