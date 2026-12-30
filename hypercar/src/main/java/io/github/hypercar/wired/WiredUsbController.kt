package io.github.hypercar.wired

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import io.github.hypercar.carui.CarHomePresentation
import io.github.hypercar.carui.CarHomeWindow
import io.github.hypercar.carui.CarTouchFrame
import io.github.hypercar.carui.CarUiCaster
import io.github.hypercar.carui.MapController
import io.github.hypercar.carui.MapPreview
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Iap2SenderSession
import io.github.hypercar.iap2.UsbIap2LinkChannel
import io.github.hypercar.net.PhoneIdentitySnapshot
import io.github.hypercar.session.CarLifeSourcePolicy
import io.github.hypercar.session.CarWithSourceProvider
import io.github.hypercar.net.UsbBridgeClient
import io.github.hypercar.net.UsbSocketProvider
import io.github.hypercar.settings.VideoCodec
import io.github.hypercar.settings.VideoEncodingPlan
import io.github.hypercar.spike.SpikeCaster
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal M4 wired USB CarPlay bring-up controller.
 *
 * Flow:
 *   1. Connect to `carplay-usbd` Unix socket (`/dev/socket/carplay_usb.sock`).
 *   2. Wait for `iap2Ready == true` (car enumerated as `iap2=true` after 0x51 role switch).
 *   3. Run [Iap2SenderSession] over [UsbIap2LinkChannel] with `wiredUsb = true`.
 *   4. On `0x4301` [CarPlayEndpoint], open TCP control FD bound to `ncmIfname` via
 *      `carplay-usbd` (`SCM_RIGHTS`) and hand it to [RustCoreBridge.nativeStart] with
 *      [UsbSocketProvider].
 */
object WiredUsbController {
    private const val TAG = "HamzaCarLinkWired"
    private const val NO_ROOT = "没有拿到 Root 权限，请在 KernelSU 或 Magisk 里允许 HamzaCarLink"
    private const val VIDEO_WIDTH = 800
    private const val VIDEO_HEIGHT = 456
    private const val VIDEO_FPS = 60
    private const val VIDEO_BITRATE = 8_000_000
    private const val UI_DPI = 160
    /** 这次连接用哪家手机的车联画面，开始连接时定下来，中途不变。 */
    @Volatile private var phoneCarLink = CarWithSourceProvider.Xiaomi

    private val carWithOwnerSeq = java.util.concurrent.atomic.AtomicLong(10_000L)
    @Volatile private var activeCarWithOwnerId: Long = 0L

    data class WiredState(
        val running: Boolean = false,
        val busy: Boolean = false,
        val stage: Stage = Stage.IDLE,
        /** 给用户看的失败原因；技术细节只进日志。 */
        val error: String? = null,
        /** 断开没有做完，数据线还不能拔。 */
        val mustStop: Boolean = false,
        val profileId: String = "generic",
        val mode: String = "ui",
        val audioEnabled: Boolean = true,
        val toneEnabled: Boolean = false,
    ) {
        /** 会话已经结束，不需要再保活。 */
        val ended get() = !running && !busy && (stage == Stage.IDLE || stage == Stage.FAILED)
    }

    /** 与内核组件 carplay_gadget.c 的 serial_str 默认值相同：车机枚举到的 USB 序列号。 */
    internal const val USB_SERIAL = "00008110000000000000001E"
    private const val FALLBACK_ADDRESS = "02:00:00:00:00:01"

    /** iAP2 和投屏会话必须报同一个设备地址，否则车机对不上是同一台手机。 */
    @Volatile private var deviceAddress = FALLBACK_ADDRESS

    /** 普通应用只能读到假的蓝牙地址，用已有的 Root 读真实的；读不到就两处都用同一个备用地址。 */
    private fun readDeviceAddress(): String {
        val raw = runCatching {
            val p = ProcessBuilder("su", "-c", "settings get secure bluetooth_address").redirectErrorStream(true).start()
            if (!p.waitFor(4L, TimeUnit.SECONDS)) { p.destroy(); null } else p.inputStream.bufferedReader().readText()
        }.getOrNull()
        return PhoneIdentitySnapshot.normalize(raw) ?: FALLBACK_ADDRESS
    }

    /** 车机公布了端口就先试它，再试两个常见的。 */
    internal fun airPlayPorts(announced: Int): List<Int> = (listOf(announced) + listOf(5000, 7000)).filter { it > 0 }.distinct()

    enum class Stage { IDLE, STARTING, WAITING_CAR, HANDSHAKE, CONNECTED, STREAMING, STOPPING, FAILED }

    private val _state = MutableStateFlow(WiredState())
    val state: StateFlow<WiredState> = _state.asStateFlow()

    private val running = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var worker: Thread? = null
    @Volatile private var bridge: UsbBridgeClient? = null
    @Volatile private var channel: UsbIap2LinkChannel? = null
    /** 车机是否已经要求手机切换成 CarPlay。 */
    @Volatile private var switchRequested = false
    @Volatile private var coreStarted = false
    /** 两条探测线程不能同时启动投屏。 */
    private val airPlayLock = Any()
    @Volatile private var carWithPrepared = false
    @Volatile private var carWithLaunched = false
    @Volatile private var activeVideoMode: String = "test"
    @Volatile private var activeEnableAudio: Boolean = false
    @Volatile private var activeEnableTone: Boolean = false
    @Volatile private var testEncoder: WiredTestPatternEncoder? = null
    /** 车机在 /info 里报的屏幕大小；测试画面照它画，免得被拉伸或拒收。 */
    @Volatile private var carDisplay: Pair<Int, Int>? = null
    @Volatile private var testTone: WiredTestTone? = null
    @Volatile private var sysAudio: WiredSystemAudioClient? = null
    @Volatile private var uiCaster: SpikeCaster? = null
    @Volatile private var privateHome: CarHomePresentation? = null
    @Volatile private var codecRecoveryAttempts = 0

    internal fun computeAdaptiveBitrateBps(expandedApp: Boolean, navActive: Boolean, thermalStatus: Int): Int {
        val base = when {
            expandedApp && navActive -> 8_000_000
            expandedApp || navActive -> 6_500_000
            else -> 3_500_000
        }
        val cap = when {
            thermalStatus >= 3 -> 2_500_000
            thermalStatus == 2 -> 4_000_000
            thermalStatus == 1 -> 5_500_000
            else -> Int.MAX_VALUE
        }
        return minOf(base, cap)
    }

    /** Update wired UI encoder bitrate based on active scene & thermal status. */
    fun updateAdaptiveBitrate(context: Context, expandedApp: Boolean, navActive: Boolean) {
        val caster = uiCaster ?: return
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        val thermal = pm?.currentThermalStatus ?: 0
        val target = computeAdaptiveBitrateBps(expandedApp, navActive, thermal)
        if (caster.setBitrate(target)) {
            log("BITRATE: adjusted to ${target / 1000}kbps (expanded=$expandedApp nav=$navActive thermal=$thermal)")
        }
    }

    fun start(
        context: Context,
        socketPath: String = UsbBridgeClient.DEFAULT_SOCKET_PATH,
        observeOnly: Boolean = false,
        profileId: String = "generic",
        videoMode: String = "test",
        enableAudio: Boolean = false,
        enableTone: Boolean = false,
    ) {
        val appCtx = context.applicationContext
        if (!running.compareAndSet(false, true)) {
            Log.w(TAG, "wired session already running; ignoring duplicate start")
            return
        }
        activeVideoMode = when (videoMode) {
            "ui" -> "ui"
            "carwith" -> "carwith"
            else -> "test"
        }
        activeEnableAudio = enableAudio
        activeEnableTone = enableTone && enableAudio
        codecRecoveryAttempts = 0
        _state.value = _state.value.copy(
            running = true,
            busy = false,
            stage = Stage.STARTING,
            error = null,
            mustStop = false,
            profileId = profileId,
            mode = activeVideoMode,
            audioEnabled = activeEnableAudio,
            toneEnabled = activeEnableTone,
        )
        worker = Thread({
            runSession(appCtx, socketPath, observeOnly, profileId)
        }, "hypercar-wired-usb").apply {
            isDaemon = true
            start()
        }
    }

    fun requestHostUi() {
        val ok = try {
            RustCoreBridge.nativeRequestHostUi()
        } catch (t: Throwable) {
            Log.w(TAG, "nativeRequestHostUi failed: ${t.message}")
            false
        }
        Log.i(TAG, "REQUEST_UI broadcast -> nativeRequestHostUi=$ok")
    }

    fun requestAudioOwnership() {
        val ok = try {
            RustCoreBridge.nativeRequestAudioOwnership()
        } catch (t: Throwable) {
            Log.w(TAG, "nativeRequestAudioOwnership failed: ${t.message}")
            false
        }
        Log.i(TAG, "REQUEST_AUDIO broadcast -> nativeRequestAudioOwnership=$ok")
    }

    fun forceKeyFrame() {
        testEncoder?.requestKeyFrame()
        uiCaster?.requestSyncFrame()
        main.post { CarHomeWindow.current?.refreshFrame() }
        Log.i(TAG, "FORCE_KEY_FRAME broadcast dispatched (mode=$activeVideoMode)")
    }

    /**
     * Office/offline smoke test: verifies CarHomePresentation + SpikeCaster H.264 encoder
     * work with applicationContext on this device with zero Shizuku and no car attached.
     */
    fun testPrivateUiLocal(context: Context) {
        val appCtx = context.applicationContext
        Thread({
            var localCaster: SpikeCaster? = null
            var localHome: CarHomePresentation? = null
            try {
                val c = SpikeCaster(
                    width = VIDEO_WIDTH,
                    height = VIDEO_HEIGHT,
                    fps = VIDEO_FPS,
                    bitrate = VIDEO_BITRATE,
                    tag = "HamzaCarLinkWiredUI",
                    preferredCodec = VideoCodec.H264,
                    receiverRateLimited = true,
                    engineToken = 0L,
                    projectionTimestamps = true,
                )
                localCaster = c
                val encInfo = c.startEncoder()
                val surface = c.encoderSurface ?: error("encoder returned null InputSurface")
                log("TEST_UI_LOCAL encoder ok: $encInfo")
                val latch = java.util.concurrent.CountDownLatch(1)
                var openErr: Throwable? = null
                main.post {
                    try {
                        localHome = CarHomePresentation.open(appCtx, surface, VIDEO_WIDTH, VIDEO_HEIGHT, UI_DPI)
                    } catch (t: Throwable) {
                        openErr = t
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
                openErr?.let { throw it }
                val pres = localHome ?: error("CarHomePresentation.open timed out")
                c.setPushing(false) // no Rust engine attached
                Thread.sleep(2000L)
                val drawn = pres.hasDrawn
                val active = pres.active
                val encoded = c.encodedFrameCount
                log("TEST_UI_LOCAL PASS display=${pres.displayId} active=$active hasDrawn=$drawn encodedFrames=$encoded")
            } catch (t: Throwable) {
                Log.e(TAG, "TEST_UI_LOCAL FAIL: ${t.message}", t)
            } finally {
                val h = localHome
                if (h != null) {
                    val closeLatch = java.util.concurrent.CountDownLatch(1)
                    main.post {
                        runCatching { h.close() }
                        closeLatch.countDown()
                    }
                    closeLatch.await(3, java.util.concurrent.TimeUnit.SECONDS)
                }
                runCatching { localCaster?.stop() }
                log("TEST_UI_LOCAL cleaned up")
            }
        }, "hypercar-ui-selftest").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) {
            Log.i(TAG, "wired session not running")
            return
        }
        Log.i(TAG, "stopping wired session...")
        // 会话自己结束时，USB 组件还开着：保留原因，并提醒先断开再拔线。用户点的断开由 stopFromUi 继续更新。
        _state.update {
            if (it.busy) it.copy(running = false)
            else it.copy(running = false, stage = Stage.FAILED, mustStop = true, error = it.error ?: "连接已经结束。拔线前请先点“断开连接”")
        }
        val home = privateHome
        privateHome = null
        CarUiCaster.wiredUiRunning = false
        home?.context?.applicationContext?.let {
            io.github.hypercar.carui.MusicNotificationListener.sync(it)
        }
        Thread({
            runCatching { kotlinx.coroutines.runBlocking { MapPreview.release() } }
        }, "wired-map-release").apply {
            isDaemon = true
            start()
        }
        if (home != null) {
            main.post {
                try {
                    home.close()
                } catch (_: Throwable) {
                }
            }
        }
        try {
            uiCaster?.stop()
        } catch (_: Throwable) {
        }
        uiCaster = null
        try {
            sysAudio?.stop()
        } catch (_: Throwable) {
        }
        sysAudio = null
        try {
            testTone?.stop()
        } catch (_: Throwable) {
        }
        testTone = null
        try {
            testEncoder?.stop()
        } catch (_: Throwable) {
        }
        testEncoder = null
        try {
            RustCoreBridge.setTouchListener(null)
        } catch (_: Throwable) {
        }
        try {
            if (carWithPrepared) {
                carWithPrepared = false
                carWithLaunched = false
                val owner = activeCarWithOwnerId
                activeCarWithOwnerId = 0L
                if (owner > 0L) RustCoreBridge.nativeStopCarWith(owner)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "nativeStopCarWith failed: ${t.message}")
        }
        try {
            if (coreStarted) {
                coreStarted = false
                RustCoreBridge.nativeStop()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "nativeStop failed: ${t.message}")
        }
        try {
            channel?.close()
        } catch (_: Throwable) {
        }
        channel = null
        try {
            bridge?.stopSession()
            bridge?.close()
        } catch (_: Throwable) {
        }
        bridge = null
        worker?.interrupt()
        worker = null
    }

    private fun log(line: String) {
        Log.i(TAG, line)
        // CORE 明细里也会出现这些词，只看会话自己的日志。
        val stage = when {
            line.contains("UI mode started") || line.contains("launched via") || line.contains("test card") -> Stage.STREAMING
            line.contains("CORE state=connected") -> Stage.CONNECTED
            line.startsWith("CORE") -> null
            line.contains("iap2Ready=true") || line.contains("MFi") -> Stage.HANDSHAKE
            line.startsWith("waiting") || line.startsWith("bridge state") -> Stage.WAITING_CAR
            else -> null
        }
        val error = when {
            line.startsWith("timed out waiting for iAP2") -> timeoutReason(switchRequested)
            line.startsWith("aborted before iAP2") -> "USB 连接中断，请重新插线后再试"
            line.startsWith("gave up: car network") -> "车机认可了手机，但没有找到它的投屏网络。请导出日志"
            line.startsWith("gave up: car refused") -> "找到了车机，但它没有接受投屏。请导出日志"
            line.contains(" launch failed: ") -> "打不开手机的 ${phoneCarLink.label}，请先确认它在手机上能正常使用"
            else -> null
        }
        _state.update {
            // 用户已经点了断开，或已经开始出画面后，不被迟到的日志改回去。
            val next = if (stage == null || !it.running || it.stage == Stage.STOPPING || it.stage > stage) it.stage else stage
            if (next == it.stage && error == null) it else it.copy(stage = next, error = error ?: it.error)
        }
    }

    /**
     * One-tap start from phone UI via Root `m4-start.sh` (loads gadget safely, starts
     * carplay-usbd & WiredAudioHelper, then broadcasts START_WIRED_USB back to this app).
     */
    fun startFromUi(
        context: Context,
        profileId: String = "generic",
        mode: String = "ui",
        audio: Boolean = true,
        tone: Boolean = false,
        provider: CarWithSourceProvider = CarWithSourceProvider.Xiaomi,
    ) {
        if (_state.value.busy) return
        phoneCarLink = provider
        val appCtx = context.applicationContext
        _state.value = _state.value.copy(
            busy = true,
            stage = Stage.STARTING,
            error = null,
            mustStop = false,
            profileId = profileId,
            mode = mode,
            audioEnabled = audio,
            toneEnabled = tone,
        )
        WiredSessionService.start(appCtx)
        Thread({
            try {
                val cmd = WiredComponents.startCommand(WiredComponents.unpack(appCtx),
                    "PROFILE='$profileId' MODE='$mode' AUDIO='$audio' TONE='$tone'")
                val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
                // 第一次会弹 Root 授权，多留一点时间。脚本输出很短，等它结束再读不会堵住。
                if (!proc.waitFor(40L, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                    stop()
                    failStart("启动超时，请先点“断开连接”，再重试", mustStop = true)
                    return@Thread
                }
                val out = readOutput(proc, "start")
                val code = runCatching { proc.exitValue() }.getOrDefault(-1)
                if (code != 0) startError(code, out).let { (reason, loaded) -> failStart(reason, loaded) }
                else _state.update { it.copy(busy = false, stage = if (it.stage == Stage.STARTING) Stage.WAITING_CAR else it.stage) }
            } catch (t: Throwable) {
                Log.w(TAG, "start failed", t)
                failStart(if (t is java.io.IOException) NO_ROOT else "启动失败，请重试")
            }
        }, "wired-ui-start").apply {
            isDaemon = true
            start()
        }
    }

    private fun readOutput(proc: Process, name: String): String = runCatching {
        if (proc.isAlive) "" else proc.inputStream.bufferedReader().readText()
    }.getOrDefault("").also { out -> out.lineSequence().filter { it.isNotBlank() }.forEach { Log.i(TAG, "$name: $it") } }

    private fun failStart(reason: String, mustStop: Boolean = false) =
        _state.update { it.copy(busy = false, running = false, stage = Stage.FAILED, error = reason, mustStop = mustStop) }

    internal fun timeoutReason(switched: Boolean) =
        if (switched) "车机认出了手机，但切换到 CarPlay 后没有接上。请导出日志"
        else "车机没有要求切换到 CarPlay。请在车机上打开 CarPlay，或重新插线再试"

    /** 失败原因，以及内核组件是否可能已经加载（加载了就必须先断开再拔线）。 */
    internal fun startError(code: Int, output: String): Pair<String, Boolean> = when {
        code == 4 -> "这个安装包没有带有线 CarPlay 的组件" to false
        code == 5 -> "认不出这台手机的 USB 接口，没有做任何改动。请导出日志发给开发者" to false
        code == 6 -> "这台手机的系统不支持有线 CarPlay 需要的 USB 功能，没有做任何改动" to false
        output.contains("denied", true) || output.contains("not allowed", true) -> NO_ROOT to false
        else -> "启动失败（$code）。请先点“断开连接”，再拔线重试" to true
    }

    /**
     * One-tap safe stop from phone UI via Root `m4-stop.sh` (unloads carplay_gadget BEFORE
     * resetting USB role to avoid dwc3 kernel panic).
     */
    fun stopFromUi() {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, stage = Stage.STOPPING, error = null, mustStop = false) }
        Thread({
            try {
                // MUST run off the main thread (closes sockets, stops encoder & Tokio runtime).
                stop()
                val proc = ProcessBuilder("su", "-c", "sh /data/local/tmp/m4-stop.sh").redirectErrorStream(true).start()
                val finished = proc.waitFor(15L, TimeUnit.SECONDS)
                if (!finished) proc.destroyForcibly()
                val code = if (finished) runCatching { proc.exitValue() }.getOrDefault(-1) else -1
                readOutput(proc, "stop")
                finishStop(code == 0)
            } catch (t: Throwable) {
                Log.w(TAG, "stop failed", t)
                finishStop(false)
            }
        }, "wired-ui-stop").apply {
            isDaemon = true
            start()
        }
    }

    private fun finishStop(ok: Boolean) = _state.update {
        it.copy(running = false, busy = false, stage = if (ok) Stage.IDLE else Stage.FAILED, mustStop = !ok,
            error = if (ok) null else "没有完全断开。先不要拔线，再点一次“断开连接”")
    }

    private fun runSession(
        context: Context,
        socketPath: String,
        observeOnly: Boolean,
        profileId: String,
    ) {
        val client = UsbBridgeClient(socketPath = socketPath, log = ::log)
        bridge = client
        client.onState = { snap ->
            log("bridge state=${snap.state} iap2Ready=${snap.iap2Ready} ncm=${snap.ncmIfname} v6=${snap.carIpv6} port=${snap.carPort} detail=${snap.detail}")
        }
        switchRequested = false
        client.onEp0VendorEvent = { ev ->
            if ("role_switch_req" in ev) switchRequested = true
            log("ep0 event: $ev")
        }

        try {
            log("connecting to $socketPath (observeOnly=$observeOnly profile=$profileId)")
            client.connect(observeOnly = observeOnly)

            if (observeOnly) {
                while (running.get() && client.isConnected) {
                    Thread.sleep(500L)
                }
                return
            }

            // Wait up to 60s for the car to enumerate with iAP2 bulk endpoints.
            val deadline = System.currentTimeMillis() + 60_000L
            while (running.get() && client.isConnected && !client.state.iap2Ready && System.currentTimeMillis() < deadline) {
                Thread.sleep(200L)
            }
            if (!running.get() || !client.isConnected) {
                log("aborted before iAP2 became ready (reason=${client.closeReason})")
                return
            }
            if (!client.state.iap2Ready) {
                log("timed out waiting for iAP2 interface")
                return
            }

            val link = UsbIap2LinkChannel(bridge = client, log = ::log)
            channel = link

            val profile = when (profileId) {
                HeadUnitProfiles.CITROEN_VISTEON_ID -> HeadUnitProfiles.CITROEN_VISTEON
                "citroen_generic" -> HeadUnitProfiles.CITROEN
                else -> HeadUnitProfiles.GENERIC
            }

            deviceAddress = readDeviceAddress()
            log("device address source=${if (deviceAddress == FALLBACK_ADDRESS) "fallback" else "bluetooth"}")
            log("starting Iap2SenderSession (wiredUsb=true profile=${profile.id})")
            val session = Iap2SenderSession(
                channel = link,
                log = ::log,
                bluetoothMac = deviceAddress,
                usbSerial = USB_SERIAL,
                deviceName = "HamzaCarLink",
                context = context,
                profile = profile,
                onIdentification = { ident ->
                    log("iAP2 identification: name=${ident.name} model=${ident.model} mfr=${ident.manufacturer}")
                },
                onMfiResult = { ok ->
                    log("MFi verification result: ok=$ok")
                    if (ok && !coreStarted) {
                        // Peugeot 308 RCC never sends 0x4301; start probing NCM IPv6 shortly after MFi passes
                        // instead of stalling 60s on Iap2SenderSession.run().
                        Thread({
                            var tries = 0
                            while (running.get() && client.isConnected && !coreStarted && tries < 25) {
                                Thread.sleep(1500L)
                                if (coreStarted || !running.get()) break
                                val peerV6 = client.state.carIpv6
                                if (peerV6.isNotBlank()) {
                                    for (port in airPlayPorts(client.state.carPort)) {
                                        if (coreStarted || !running.get()) break
                                        log("probing wired AirPlay peer $peerV6:$port")
                                        maybeStartAirPlayAt(context, client, peerV6, port, profileId)
                                    }
                                } else if (tries % 2 == 0) {
                                    val ncm = client.state.ncmIfname
                                    log("waiting NCM IPv6 peer (ncm=$ncm)")
                                }
                                tries++
                            }
                        }, "wired-airplay-probe").apply {
                            isDaemon = true
                            start()
                        }
                    }
                },
                onEndpoint = { ep ->
                    log("received 0x4301 CarPlayEndpoint: port=${ep.airPlayPort} ips=${ep.ipAddresses} gw=${ep.gateway} id=${ep.deviceIdentifier}")
                    maybeStartAirPlay(context, client, ep, profileId)
                },
                wiredUsb = true,
            )

            val endpoint = session.run(timeoutMillis = 60_000L)
            log("Iap2SenderSession returned endpoint: port=${endpoint.airPlayPort} ips=${endpoint.ipAddresses}")
            maybeStartAirPlay(context, client, endpoint, profileId)

            // Keep wired session alive while link/bridge remain connected; if 0x4301 wasn't
            // offered (e.g. Peugeot 308 RCC wired AirTunes/210.81 on port 5000), probe the
            // discovered CDC NCM IPv6 neighbor directly.
            var nextProbeAt = 0L
            val giveUpAt = System.currentTimeMillis() + 90_000L
            while (running.get() && client.isConnected && link.isAlive) {
                if (!coreStarted && System.currentTimeMillis() >= nextProbeAt) {
                    val peerV6 = client.state.carIpv6
                    if (peerV6.isNotBlank()) {
                        for (port in airPlayPorts(client.state.carPort)) {
                            if (coreStarted || !running.get()) break
                            log("probing wired AirPlay peer $peerV6:$port")
                            maybeStartAirPlayAt(context, client, peerV6, port, profileId)
                        }
                    } else {
                        log("waiting NCM IPv6 peer (ncm=${client.state.ncmIfname})")
                    }
                    nextProbeAt = System.currentTimeMillis() + 2000L
                    if (!coreStarted && System.currentTimeMillis() > giveUpAt) {
                        log(if (client.state.carIpv6.isBlank()) "gave up: car network not found" else "gave up: car refused AirPlay")
                        return
                    }
                }
                Thread.sleep(500L)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "wired session error: ${t.message}", t)
        } finally {
            stop()
        }
    }

    private fun maybeStartAirPlay(
        context: Context,
        client: UsbBridgeClient,
        ep: CarPlayEndpoint,
        profileId: String,
    ) {
        if (coreStarted || !running.get()) return
        val ncm = client.state.ncmIfname
        val rawHost = ep.ipAddresses.firstOrNull { it.startsWith("fe80", ignoreCase = true) }
            ?: ep.ipAddresses.firstOrNull()
            ?: ep.gateway
            ?: run {
                log("no target IP address in CarPlayEndpoint yet; waiting")
                return
            }
        val scopedHost = if (rawHost.startsWith("fe80", ignoreCase = true) && !rawHost.contains('%') && ncm.isNotEmpty()) {
            "$rawHost%$ncm"
        } else {
            rawHost
        }
        val port = if (ep.airPlayPort > 0) ep.airPlayPort else 5000
        maybeStartAirPlayAt(context, client, scopedHost, port, profileId)
    }

    private fun maybeStartAirPlayAt(
        context: Context,
        client: UsbBridgeClient,
        scopedHost: String,
        port: Int,
        profileId: String,
    ) = synchronized(airPlayLock) {
        if (coreStarted || !running.get()) return
        log("opening AirPlay TCP control FD via carplay-usbd -> $scopedHost:$port")
        val fd = client.openTcpFd(scopedHost, port, 3000)
        if (fd < 0) {
            log("openTcpFd failed for $scopedHost:$port")
            return
        }

        carDisplay = null
        RustCoreBridge.setListener(object : RustCoreBridge.EventListener {
            override fun onState(state: String, detail: String) {
                log("CORE state=$state detail=$detail")
                if (state == "connected" && running.get() && coreStarted) {
                    startVideoOutput(context.applicationContext)
                }
            }

            override fun onLog(line: String) {
                log("CORE: $line")
            }

            override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) {
                log("CORE stats fps=$fps frames=$frames kbps=$kbps audio=$audioPlaying duck=$ducking")
            }

            override fun onNightMode(night: Boolean) {
                log("CORE nightMode=$night")
            }

            override fun onDisplaySize(width: Int, height: Int, maxFps: Int) {
                log("CORE displaySize=${width}x${height}@${maxFps}")
                if (width >= 320 && height >= 240) carDisplay = (width and 1.inv()) to (height and 1.inv())
            }

            override fun onForceKeyFrame() {
                testEncoder?.requestKeyFrame()
                uiCaster?.requestSyncFrame()
                main.post { CarHomeWindow.current?.refreshFrame() }
            }

            override fun onMediaKey(usage: Int) {
                val keyCode = when (usage) {
                    0xb0 -> KeyEvent.KEYCODE_MEDIA_PLAY
                    0xb1 -> KeyEvent.KEYCODE_MEDIA_PAUSE
                    0xb5 -> KeyEvent.KEYCODE_MEDIA_NEXT
                    0xb6 -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    0xb7 -> KeyEvent.KEYCODE_MEDIA_STOP
                    0xcd -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                    else -> {
                        log("MEDIA_KEY ignored usage=0x${usage.toString(16)}")
                        return
                    }
                }
                val am = context.getSystemService(AudioManager::class.java) ?: return
                val now = SystemClock.uptimeMillis()
                am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
                am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
                log("MEDIA_KEY dispatched usage=0x${usage.toString(16)} -> keyCode=$keyCode")
            }
        })

        RustCoreBridge.setTouchListener(object : RustCoreBridge.TouchListener {
            override fun onTouchFrame(
                engineGeneration: Long,
                screenGrant: Long,
                canvasWidth: Int,
                canvasHeight: Int,
                action: Int,
                pointers: IntArray,
            ) {
                if (privateHome != null) {
                    val frame = CarTouchFrame.fromNative(action, pointers) ?: return
                    if (MapController.mapActive) {
                        MapController.onWiredTouch(frame)
                        return
                    }
                    main.post {
                        CarHomeWindow.current?.dispatchCarTouch(frame)
                    }
                    return
                }
                if (pointers.size >= 3) {
                    val x = pointers[1].toFloat()
                    val y = pointers[2].toFloat()
                    testEncoder?.updateTouch(x, y, action)
                    log("TOUCH action=$action x=$x y=$y canvas=${canvasWidth}x${canvasHeight}")
                }
            }
        })

        val identityFile = File(context.filesDir, "wired_ed25519_identity.bin")
        val isCarWith = activeVideoMode == "carwith"
        val carWithOwnerId = if (isCarWith) {
            carWithOwnerSeq.incrementAndGet().coerceAtLeast(SystemClock.uptimeMillis())
                .also { carWithOwnerSeq.set(it) }
        } else 0L
        val cfgJson = JSONObject()
            .put("device_id", deviceAddress)
            .put("device_name", "HamzaCarLink")
            .put("car_ip", scopedHost)
            .put("airplay_port", port)
            .put("width", VIDEO_WIDTH)
            .put("height", VIDEO_HEIGHT)
            .put("fps", VIDEO_FPS)
            .put("video_codec", "h264")
            // 车机可能先停在自己的页面：先说明用途再要屏幕，拿到屏幕才建视频通道，来回切换时重建。
            .put("screen_resource_lifecycle", true)
            .put("explicit_start", true)
            .put("enable_audio", activeEnableAudio)
            .apply {
                if (activeEnableAudio) put("audio_codec", "pcm")
                if (isCarWith) {
                    put("carlife_source", true)
                    put("carwith_source_owner", carWithOwnerId)
                    put("carwith_cached_canvas", false)
                    put("carlife_receiver_theme", CarLifeSourcePolicy.receiverTheme("carwith", phoneCarLink))
                    put("carwith_recover_missing_first_frame", false)
                    put("carwith_navigation_enabled", false)
                }
            }
            .put("head_unit_profile", profileId)
            .put("skip_bluetooth_handoff", true)
            .put("identity_path", identityFile.absolutePath)
            .toString()

        if (isCarWith) {
            carWithLaunched = false
            activeCarWithOwnerId = carWithOwnerId
            val prepared = runCatching {
                RustCoreBridge.nativePrepareCarWith(cfgJson, carWithOwnerId, 0, 0, null)
            }.getOrDefault(false)
            carWithPrepared = prepared
            log("CARWITH: nativePrepareCarWith=$prepared owner=$carWithOwnerId (${VIDEO_WIDTH}x${VIDEO_HEIGHT}@${VIDEO_FPS})")
        }

        val started = RustCoreBridge.nativeStart(cfgJson, fd, UsbSocketProvider(client))
        coreStarted = started
        log("RustCoreBridge.nativeStart returned $started (profile=$profileId mode=$activeVideoMode audio=$activeEnableAudio tone=$activeEnableTone)")
    }

    @Synchronized
    private fun startVideoOutput(appCtx: Context) {
        if (activeEnableAudio) {
            if (activeEnableTone) {
                if (testTone == null) {
                    val tone = WiredTestTone(log = ::log)
                    testTone = tone
                    tone.start()
                }
            } else if (activeVideoMode != "carwith" && sysAudio == null) {
                // CarWith already streams its own CarLife audio into rust-core; running
                // REMOTE_SUBMIX simultaneously causes double/distorted audio on Douyin/Youku.
                val client = WiredSystemAudioClient(log = ::log)
                sysAudio = client
                client.start()
            }
        }
        if (activeVideoMode == "carwith") {
            launchCarWithSource(appCtx)
            return
        }
        if (testEncoder != null || uiCaster != null) return
        if (activeVideoMode == "ui") {
            try {
                val engineToken = RustCoreBridge.nativeVoiceKeyToken()
                if (engineToken == 0L) {
                    log("UI mode unavailable (engineToken=0); falling back to test card")
                } else {
                    RustCoreBridge.nativeSetVideoSize(VIDEO_WIDTH, VIDEO_HEIGHT, engineToken)
                    val caster = SpikeCaster(
                        width = VIDEO_WIDTH,
                        height = VIDEO_HEIGHT,
                        fps = VIDEO_FPS,
                        bitrate = 4_000_000,
                        tag = "HamzaCarLinkWiredUI",
                        preferredCodec = VideoCodec.H264,
                        receiverRateLimited = true,
                        engineToken = engineToken,
                        projectionTimestamps = true,
                        onCodecError = { err ->
                            val attempt = ++codecRecoveryAttempts
                            log("UI encoder error (attempt=$attempt recoverable=${err.isRecoverable}): ${err.diagnosticInfo}")
                            if (!err.isRecoverable && attempt <= 3 && running.get()) {
                                main.postDelayed({
                                    if (running.get() && activeVideoMode == "ui") {
                                        log("UI encoder self-heal: requesting sync frame / fallback check")
                                        uiCaster?.requestSyncFrame()
                                    }
                                }, (attempt * 1000L).coerceAtMost(3000L))
                            }
                        },
                    )
                    val encInfo = caster.startEncoder()
                    val surface = caster.encoderSurface
                    if (surface == null) {
                        caster.stop()
                        log("UI mode encoder has no InputSurface; falling back to test card")
                    } else {
                        uiCaster = caster
                        main.post {
                            if (!running.get() || uiCaster !== caster) {
                                runCatching { caster.stop() }
                                return@post
                            }
                            try {
                                CarUiCaster.setPlanForWired(VIDEO_WIDTH, VIDEO_HEIGHT)
                                val pres = CarHomePresentation.open(appCtx, surface, VIDEO_WIDTH, VIDEO_HEIGHT, UI_DPI)
                                privateHome = pres
                                CarUiCaster.wiredUiRunning = true
                                io.github.hypercar.carui.MusicNotificationListener.sync(appCtx, forceLog = true)
                                caster.setPushing(true)
                                caster.requestSyncFrame()
                                Thread({
                                    try {
                                        kotlinx.coroutines.runBlocking { MapController.init(appCtx, caster) }
                                        log("MapController.init ok for ${VIDEO_WIDTH}x${VIDEO_HEIGHT}")
                                    } catch (t: Throwable) {
                                        Log.w(TAG, "MapController.init failed: ${t.message}", t)
                                    }
                                }, "wired-map-init").apply {
                                    isDaemon = true
                                    start()
                                }
                                log("UI mode started via private CarHomePresentation display=${pres.displayId} ${VIDEO_WIDTH}x${VIDEO_HEIGHT}@${VIDEO_FPS} ($encInfo)")
                            } catch (t: Throwable) {
                                Log.e(TAG, "CarHomePresentation.open failed; falling back to test card", t)
                                runCatching { caster.stop() }
                                if (uiCaster === caster) uiCaster = null
                                startTestCard()
                            }
                        }
                        return
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "UI mode start failed; falling back to test card", t)
                runCatching { uiCaster?.stop() }
                uiCaster = null
            }
        }
        startTestCard()
    }

    private fun launchCarWithSource(context: Context) {
        if (!running.get() || carWithLaunched) return
        carWithLaunched = true
        val appCtx = context.applicationContext
        val provider = phoneCarLink
        Thread({
            try {
                // 应用不在前台时系统会拦下普通启动；有线模式本来就有 Root，用它来打开。
                val opened = runCatching {
                    val p = ProcessBuilder("su", "-c", "am start -n ${provider.component}").redirectErrorStream(true).start()
                    p.waitFor(8L, TimeUnit.SECONDS) && p.exitValue() == 0 &&
                        !p.inputStream.bufferedReader().readText().contains("Error")
                }.getOrDefault(false)
                if (opened) {
                    log("${provider.label} launched via root shell")
                } else {
                    val intent = android.content.Intent()
                        .setComponent(android.content.ComponentName(provider.packageName, provider.activityName))
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    appCtx.startActivity(intent)
                    log("${provider.label} launched via startActivity fallback")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "CarWith launch failed: ${t.message}", t)
                log("${provider.label} launch failed: ${t.message}")
            }
        }, "wired-carwith-launch").apply {
            isDaemon = true
            start()
        }
    }

    private fun startTestCard() {
        if (!running.get() || testEncoder != null) return
        val (w, h) = carDisplay ?: (VIDEO_WIDTH to VIDEO_HEIGHT)
        val token = RustCoreBridge.nativeVoiceKeyToken()
        if (token != 0L) RustCoreBridge.nativeSetVideoSize(w, h, token)
        val enc = WiredTestPatternEncoder(width = w, height = h, fps = 30, log = ::log)
        testEncoder = enc
        enc.start()
    }
}
