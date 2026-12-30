package dev.caraalink.androidauto

import aap_protobuf.service.control.message.ServiceDiscoveryResponseOuterClass.ServiceDiscoveryResponse
import aap_protobuf.service.media.sink.message.VideoConfigurationOuterClass.VideoConfiguration
import net.prototux.aare.aap.AapSession
import net.prototux.aare.aap.PhoneDescription
import net.prototux.aare.aap.PhoneIdentity
import net.prototux.aare.aap.ServiceChannel
import net.prototux.aare.aap.SocketTransport
import net.prototux.aare.aap.cert.SelfSignedCertificate
import net.prototux.aare.aap.channels.VideoChannel
import net.prototux.aare.aap.sim.HeadUnitSimulator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket

/** 实车日志里的两种情况：车机连续多次通知“显示画面”；车机收了一些画面后不再回应。 */
class CarVideoRecoveryTest {
    private lateinit var car: HeadUnitSimulator
    private lateinit var video: VideoChannel
    @Volatile private var streaming = true

    private fun connect() {
        val server = ServerSocket(0)
        val carSocket = Socket("127.0.0.1", server.localPort)
        val phoneSocket = server.accept().also { server.close() }
        car = HeadUnitSimulator(SocketTransport(carSocket), maxUnacked = 4)
        val id = SelfSignedCertificate.generate("phone")
        AapSession(SocketTransport(phoneSocket), PhoneIdentity(id.certificate, id.keyPair.private), PhoneDescription("Test", "Test", instanceId = "1"),
            object : AapSession.Callbacks {
                override fun onServiceDiscovery(session: AapSession, response: ServiceDiscoveryResponse): List<ServiceChannel> =
                    listOf(VideoChannel(response.channelsList.first { it.hasMediaSinkService() && it.mediaSinkService.videoConfigsCount > 0 },
                        encoder, startOnFocus = true).also { it.ackStallMs = 300; video = it })
                override fun onRunning(session: AapSession) = Unit
                override fun onClosed(session: AapSession, reason: String, error: Throwable?) = Unit
            }).start()
        car.start()
        assertTrue("video flows", eventually { car.videoFrames.get() > 20 })
    }

    private val encoder = object : VideoChannel.Listener {
        override fun chooseConfiguration(configs: List<VideoConfiguration>, preferred: List<Int>) = 0
        override fun onVideoStart(index: Int, config: VideoConfiguration) {
            video.sendCodecConfig(byteArrayOf(0, 0, 0, 1, 0x67), 0, 5)
            Thread {
                var n = 0
                while (streaming) { video.sendFrame(ByteArray(1010), 10, 1000, n * 33_333L, n++ % 10 == 0) {}; Thread.sleep(5) }
            }.apply { isDaemon = true }.start()
        }
        override fun onVideoFocus(projected: Boolean) = Unit
        override fun onKeyFrameNeeded() = Unit
    }

    private fun eventually(condition: () -> Boolean): Boolean {
        repeat(1000) { if (condition()) return true; Thread.sleep(10) }
        return condition()
    }

    @After fun end() { streaming = false; car.stop() }

    @Test fun `repeated focus leaves the running stream alone`() {
        connect()
        val configs = car.codecConfigs.get()
        repeat(4) { car.requestFocusProjected() }
        val frames = car.videoFrames.get()
        assertTrue(eventually { car.videoFrames.get() > frames + 30 })
        assertEquals(configs, car.codecConfigs.get())
        assertEquals(1, car.starts[car.video]?.size)
        // 倒车影像之类的真正切走再回来，仍然要重新开始。
        car.requestFocusNative()
        assertTrue(eventually { car.videoStops.get() == 1 })
        car.requestFocusProjected()
        assertTrue(eventually { car.starts[car.video]?.size == 2 && car.codecConfigs.get() > configs })
    }

    @Test fun `a car that stops answering gets a fresh stream before it is flooded`() {
        connect()
        car.ackVideo = false
        assertTrue(eventually { car.starts[car.video]?.size == 2 })
        assertFalse("not flooding yet", video.ackless)
        car.ackVideo = true
        // 第一次重启可能赶在恢复回应之前，最多再来一次就应恢复正常节奏。
        val frames = car.videoFrames.get()
        assertTrue(eventually { car.videoFrames.get() > frames + 50 })
        assertFalse(video.ackless)
        assertTrue((car.starts[car.video]?.size ?: 0) <= 3)
    }
}
