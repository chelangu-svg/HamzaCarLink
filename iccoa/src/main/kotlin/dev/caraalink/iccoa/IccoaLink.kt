package dev.caraalink.iccoa

/** 和车机约定的画面。[screenWidth]、[screenHeight] 是车机自己的屏幕，没报告时为 0。 */
data class IccoaPlay(
    val width: Int, val height: Int, val fps: Int, val screenWidth: Int, val screenHeight: Int,
    val audio: Boolean, val touch: Boolean, val tcp: Boolean,
)

/** 顺序与 Rust 的 Failure 一致。 */
enum class IccoaFailure { CAR_DISCONNECTED, NEVER_CONNECTED, LOST, UNSUPPORTED, NOT_PLAYING, VIDEO_LOST }

/** Rust 按名字和参数调用这些方法，都在 Rust 的线程上，改名时两边要一起改。 */
interface IccoaCallbacks {
    /** 把还没连接的套接字绑到车机的网络；做不到返回 false。 */
    fun bind(fd: Int): Boolean
    /** 认证通过、确认消息发出之前；返回 false 表示不再继续。 */
    fun authenticated(local: String, key: ByteArray): Boolean
    fun log(line: String)
    fun connected()
    /** 车机需要一个新的关键帧。 */
    fun refresh()
    /** [android] 是对应的安卓按键码，没有时为 -1。 */
    fun key(action: Int, code: Int, android: Int)
    /** 动作、宽、高，之后每个触点三个数：编号、x、y。 */
    fun touch(data: IntArray)
    fun play(width: Int, height: Int, fps: Int, screenWidth: Int, screenHeight: Int, audio: Boolean, touch: Boolean, tcp: Boolean)
    /** 车机停止接收画面，会话还在，正在等它回来。 */
    fun videoStopped(reason: String)
    fun failed(why: Int, detail: String)
}

/** 车机给出的网络。[toString] 不带内容，里面有密码。 */
class CarNetwork(val ssid: String, val passphrase: String, val mac: String, val frequency: Int, val hotspot: Boolean)

/** 监听端口；测试里换成随机端口。 */
class IccoaPorts(val control: Int = 57219, val media: Int = 57229, val sensor: Int = 57239, val rtsp: Int = 7236, val touch: Int = 4321)

/** ICCOA CarLink 会话。协议、加密、网络、封装和混音都在 Rust 里，这里只转交。[close] 之后的调用都不起作用。 */
class IccoaLink(events: IccoaCallbacks, ports: IccoaPorts = IccoaPorts(), audio: Boolean = true) : AutoCloseable {
    private val id = IccoaNative.create(events, intArrayOf(ports.control, ports.media, ports.sensor, ports.rtsp, ports.touch), audio)

    /** 会阻塞几秒。返回只含结果代码的一行，可以写进日志；[pin] 用完即清零。 */
    fun authenticate(host: String, source: String, pin: ByteArray, clientId: String, model: String, port: Int = 57209): String =
        try { IccoaNative.authenticate(id, arrayOf(host, source, clientId, model), port, pin) } finally { pin.fill(0) }

    /** 打开所有监听端口，成功返回 null，失败返回原因。 */
    fun listen(local: String, key: ByteArray): String? = IccoaNative.listen(id, local, key)

    /** 换了编码器：等新的参数集和关键帧。 */
    fun resetVideo() = IccoaNative.resetVideo(id)
    fun videoConfig(data: ByteArray) { IccoaNative.video(id, data, 2) }
    /** 返回 false 表示车机在等关键帧，这一帧没有发送。 */
    fun video(data: ByteArray, key: Boolean) = IccoaNative.video(id, data, if (key) 1 else 0) != 2

    /** 一帧不带头的 AAC；[ageUs] 是第一个采样距现在多久。 */
    fun audioFrame(aac: ByteArray, ageUs: Long) = IccoaNative.audioFrame(id, aac, ageUs)
    /** 三路声音各自送入，参数与 CarLife 的声音事件相同。 */
    fun offerAudio(lane: Int, kind: Int, rate: Int = 0, channels: Int = 0, pcm: ByteArray = EMPTY) = IccoaNative.offerAudio(id, lane, kind, rate, channels, pcm)
    /** 取 20 毫秒混好的 48 kHz 立体声，返回字节数；还没到时间返回 0。 */
    fun readAudio(out: ByteArray) = IccoaNative.readAudio(id, out)

    override fun close() = IccoaNative.close(id)

    companion object {
        const val AUDIO_SLICE = 3840
        private val EMPTY = ByteArray(0)

        fun clientInfo(id: String, model: String, pin: String, mac: String, fiveGhz: Boolean): ByteArray? = IccoaNative.clientInfo(arrayOf(id, model, pin, mac), fiveGhz)
        /** 读不懂时抛出 IllegalArgumentException，消息只说明哪一项不对。 */
        fun serverInfo(data: ByteArray): CarNetwork {
            val v = requireNotNull(IccoaNative.serverInfo(data)) { "UNKNOWN" }
            require(v.size == 5) { v[0] }
            return CarNetwork(v[0], v[1], v[2], v[3].toInt(), v[4].toBoolean())
        }
        /** 从网卡的 “地址/前缀长度” 里选出和车机同网段的那一个。 */
        fun sourceAddress(owner: String, candidates: List<String>): String? = IccoaNative.sourceAddress(owner, candidates.toTypedArray())
    }
}

internal object IccoaNative {
    init { System.loadLibrary("hamza_core") }

    @JvmStatic external fun create(events: IccoaCallbacks, ports: IntArray, audio: Boolean): Long
    @JvmStatic external fun authenticate(id: Long, texts: Array<String>, port: Int, pin: ByteArray): String
    @JvmStatic external fun listen(id: Long, local: String, key: ByteArray): String?
    @JvmStatic external fun close(id: Long)
    @JvmStatic external fun resetVideo(id: Long)
    @JvmStatic external fun video(id: Long, data: ByteArray, kind: Int): Int
    @JvmStatic external fun audioFrame(id: Long, aac: ByteArray, ageUs: Long)
    @JvmStatic external fun offerAudio(id: Long, lane: Int, kind: Int, rate: Int, channels: Int, pcm: ByteArray)
    @JvmStatic external fun readAudio(id: Long, out: ByteArray): Int
    @JvmStatic external fun clientInfo(texts: Array<String>, fiveGhz: Boolean): ByteArray?
    @JvmStatic external fun serverInfo(data: ByteArray): Array<String>?
    @JvmStatic external fun sourceAddress(owner: String, candidates: Array<String>): String?
}
