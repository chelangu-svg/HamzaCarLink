package dev.caraalink.aa

import aap_protobuf.service.control.message.ServiceDiscoveryResponseOuterClass.ServiceDiscoveryResponse
import aap_protobuf.service.inputsource.message.InputReportOuterClass.InputReport
import aap_protobuf.service.media.sink.message.VideoConfigurationOuterClass.VideoConfiguration
import aap_protobuf.service.sensorsource.message.SensorBatchOuterClass.SensorBatch
import android.content.Context
import android.content.SharedPreferences
import net.prototux.aare.aap.AapSession
import net.prototux.aare.aap.PhoneDescription
import net.prototux.aare.aap.PhoneIdentity
import net.prototux.aare.aap.ServiceChannel
import net.prototux.aare.aap.SocketTransport
import net.prototux.aare.aap.cert.SelfSignedCertificate
import net.prototux.aare.aap.channels.InputChannel
import net.prototux.aare.aap.channels.MicrophoneChannel
import net.prototux.aare.aap.channels.SensorChannel
import net.prototux.aare.aap.channels.VideoChannel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

/** Rust 接收端对 AARE 的手机端：真正的 TLS 和应用自带的车机证书，双方的协议各写各的。 */
class AaReceiverTest {
    @get:Rule val tmp = TemporaryFolder()
    private val seen = CopyOnWriteArrayList<String>()
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private lateinit var receiver: AaReceiver
    @Volatile private var video: VideoChannel? = null

    @Before fun setUp() = prepare(versionTimeoutMs = 10_000)

    private fun prepare(versionTimeoutMs: Int) {
        val aa = File(tmp.root, "aa").apply { mkdirs() }
        listOf("headunit.crt", "headunit.key").forEach { File("src/main/assets/aa/$it").copyTo(File(aa, it), overwrite = true) }
        val prefs = mock(SharedPreferences::class.java) { call -> if (call.method.returnType == String::class.java || call.arguments.size == 2) call.arguments.getOrNull(1) else null }
        val context = mock(Context::class.java) { call -> if (call.method.returnType == SharedPreferences::class.java) prefs else null }
        `when`(context.getExternalFilesDir(null)).thenReturn(tmp.root)
        `when`(context.packageName).thenReturn("test")
        `when`(context.applicationContext).thenReturn(context)
        `when`(context.checkSelfPermission(org.mockito.ArgumentMatchers.anyString())).thenReturn(-1)
        receiver = AaReceiver(context, server.localPort, versionTimeoutMs, retryMs = 10)
        receiver.onEstablished = { seen += "established" }
        receiver.onAnswered = { seen += "answered" }
        receiver.onGaveUp = { seen += "gave up" }
    }

    @After fun end() { receiver.stop(); server.close() }

    private fun eventually(what: String, condition: () -> Boolean) {
        repeat(1000) { if (condition()) return; Thread.sleep(10) }
        throw AssertionError("$what: $seen")
    }

    private fun phone(): AapSession {
        val identity = SelfSignedCertificate.generate("phone").let { PhoneIdentity(it.certificate, it.keyPair.private) }
        return AapSession(SocketTransport(server.accept()), identity, PhoneDescription("Phone", "Android", instanceId = "1"), object : AapSession.Callbacks {
            override fun onServiceDiscovery(session: AapSession, response: ServiceDiscoveryResponse): List<ServiceChannel> {
                seen += "services ${response.channelsCount} ${response.displayName}"
                return response.channelsList.mapNotNull { s ->
                    when {
                        s.hasMediaSinkService() && s.mediaSinkService.videoConfigsCount > 0 -> VideoChannel(s, object : VideoChannel.Listener {
                            override fun chooseConfiguration(configs: List<VideoConfiguration>, preferred: List<Int>): Int {
                                seen += "video ${configs[0].codecResolution} ${configs[0].density}"
                                return 0
                            }
                            override fun onVideoStart(index: Int, config: VideoConfiguration) { byteArrayOf(0, 0, 0, 1, 0x67).let { video!!.sendCodecConfig(it, 0, it.size) } }
                            override fun onVideoFocus(projected: Boolean) { seen += "focus $projected" }
                            override fun onKeyFrameNeeded() = Unit
                        }).also { video = it }
                        s.hasMediaSourceService() -> MicrophoneChannel(s, object : MicrophoneChannel.Listener {
                            override fun onMicData(data: ByteArray, offset: Int, length: Int, timestampUs: Long) = Unit
                        })
                        s.hasInputSourceService() -> InputChannel(s, object : InputChannel.Listener {
                            override fun onInput(report: InputReport) {
                                if (report.hasTouchEvent()) seen += "touch ${report.touchEvent.action} ${report.touchEvent.pointerDataList.map { "${it.x},${it.y},${it.pointerId}" }}"
                            }
                        })
                        s.hasSensorSourceService() -> SensorChannel(s, object : SensorChannel.Listener {
                            override fun onSensors(batch: SensorBatch) { if (batch.drivingStatusDataCount > 0) seen += "driving ${batch.getDrivingStatusData(0).status}" }
                        })
                        else -> null
                    }
                }
            }
            override fun onRunning(session: AapSession) { seen += "running" }
            override fun onClosed(session: AapSession, reason: String, error: Throwable?) { seen += "closed $reason ${error ?: ""}" }
        }).also { it.start() }
    }

    private fun send(size: Int, key: Boolean) {
        val nal = ByteArray(10 + size).also { it[13] = 1; it[14] = if (key) 0x65 else 0x41 }
        video!!.sendFrame(nal, 10, size, 5_000, key) {}
    }

    @Test fun `a real session with pictures, touches and a goodbye`() {
        receiver.start()
        phone()
        eventually("running") { "running" in seen && "focus true" in seen }
        assertEquals(listOf("answered", "established"), seen.filter { it == "answered" || it == "established" })
        assertTrue(seen.toString(), seen.any { it.startsWith("services 11 HamzaCarLink") })
        eventually("driving state") { "driving 0" in seen }

        val frames = CopyOnWriteArrayList<ByteArray>()
        // 比一帧能装的多，要分段再拼回来。
        send(60_000, key = true)
        repeat(30) { send(2_000, key = false); Thread.sleep(5) }
        receiver.attachVideoSink { _, data -> frames += data }
        eventually("a new decoder starts from the stored key frame") { frames.size >= 2 }
        assertEquals(listOf(5, 60_000), frames.take(2).map { it.size })
        // 超过窗口很多，说明每一帧都得到了回应。
        repeat(40) { send(2_000, key = false); Thread.sleep(5) }
        eventually("frames keep flowing") { frames.count { it.size == 2_000 } >= 40 }
        assertTrue(receiver.status().let { it.connected && it.seenVideo && it.videoSilentMs < 5_000 })

        receiver.sendTouch(intArrayOf(10, 20, 0, 30, 40, 1), 1, 0)
        eventually("touch") { seen.any { it.startsWith("touch") && "[10,20,0, 30,40,1]" in it } }

        receiver.stop()
        assertNull(AaReceiver.active)
        eventually("goodbye") { seen.any { it.startsWith("closed") } }
        assertFalse("orderly: $seen", seen.any { it.startsWith("closed") && "Exception" in it })
        assertFalse("gave up" in seen)
    }

    @Test fun `a server that never answers is given up on after one attempt`() {
        prepare(versionTimeoutMs = 400)
        val accepted = CopyOnWriteArrayList<java.net.Socket>()
        Thread { runCatching { while (true) accepted += server.accept() } }.apply { isDaemon = true }.start()
        receiver.start()
        eventually("gave up") { "gave up" in seen }
        assertEquals(1, accepted.size)
        eventually("inactive") { AaReceiver.active == null }
    }
}
