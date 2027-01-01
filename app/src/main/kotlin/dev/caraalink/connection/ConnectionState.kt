package dev.caraalink.connection

import dev.caraalink.wireless.NearbyDevice
import dev.caraalink.wireless.RememberedCar

/**
 * Lifecycle state of the USB link to the head unit. Shared between the
 * foreground service, the session and the UI.
 */
enum class ConnectionPhase {
    DISCONNECTED,
    ATTACHED,
    STREAMING,
    RECONNECTING,
    ERROR,
}

enum class CarLink { NONE, CABLE, WIRELESS }

/** Wireless progress for Home; IDLE once connected or when nothing is happening. */
enum class WirelessPhase { IDLE, SEARCHING, CONNECTING, NOT_FOUND, FAILED, RECONNECTING, WIFI_OFF }

data class ConnectionSnapshot(
    val phase: ConnectionPhase = ConnectionPhase.DISCONNECTED,
    val accessoryManufacturer: String? = null,
    val accessoryModel: String? = null,
    val bytesRead: Long = 0,
    val bytesWritten: Long = 0,
    val lastError: String? = null,
    val reconnectAttempts: Int = 0,
    val carName: String? = null,
    val link: CarLink = CarLink.NONE,
    val wireless: WirelessPhase = WirelessPhase.IDLE,
    /** A device with the remembered car's name but another address, offered as a one-tap choice. */
    val suggestion: NearbyDevice? = null,
    /** The car the wireless search is for; kept after NOT_FOUND or FAILED so Try again retries it. */
    val target: RememberedCar? = null,
    /** Android Auto's server takes connections but never answers until it is stopped and started. */
    val aaNotResponding: Boolean = false,
    /** 当前连接实际使用的车机协议，没有连接时为 null。 */
    val protocol: String? = null,
    /** 画面来源的一行状态，没有会话时为 null。 */
    val sourceStatus: String? = null,
    /** 与车机协商出来的编码尺寸。 */
    val videoSize: Pair<Int, Int>? = null,
    /** 没连车载蓝牙、声音只能从手机出来时，是要连的蓝牙名；正常时为 null。 */
    val soundOnPhone: String? = null,
)

/**
 * Process-wide holder for [ConnectionSnapshot]. No persistence, no
 * cross-process IPC — just a shared in-memory spot so the service and the UI
 * agree on current state without wiring a bound-service interface for what's
 * still an early scaffold.
 */
object ConnectionStateHolder {
    @Volatile
    var snapshot: ConnectionSnapshot = ConnectionSnapshot()
        private set

    private val listeners = mutableListOf<(ConnectionSnapshot) -> Unit>()

    @Synchronized
    fun update(transform: (ConnectionSnapshot) -> ConnectionSnapshot) {
        snapshot = transform(snapshot)
        listeners.toList().forEach { it(snapshot) }
    }

    @Synchronized
    fun addListener(listener: (ConnectionSnapshot) -> Unit) {
        listeners.add(listener)
    }

    @Synchronized
    fun removeListener(listener: (ConnectionSnapshot) -> Unit) {
        listeners.remove(listener)
    }
}

/** 应用界面当前是否在前台，决定能不能直接打开别的应用的界面。 */
object AppVisibility : android.app.Application.ActivityLifecycleCallbacks {
    @Volatile private var started = 0
    val inForeground get() = started > 0

    override fun onActivityStarted(a: android.app.Activity) { started++ }
    override fun onActivityStopped(a: android.app.Activity) { started-- }
    override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {}
    override fun onActivityResumed(a: android.app.Activity) {}
    override fun onActivityPaused(a: android.app.Activity) {}
    override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
    override fun onActivityDestroyed(a: android.app.Activity) {}
}
