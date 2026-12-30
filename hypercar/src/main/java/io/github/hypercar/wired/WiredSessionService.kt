package io.github.hypercar.wired

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import io.github.hypercar.HyperCarRuntime
import io.github.hypercar.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * HamzaCarLink 增加：有线 CarPlay 连接期间的前台服务。
 * 没有它，应用一离开屏幕就会被系统冻结几秒，车机等不到回应就断开。
 */
class WiredSessionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(this, ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: RuntimeException) {
            Log.w("HamzaCarLinkWired", "foreground service refused", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HamzaCarLink:wired").apply { acquire(12 * 60 * 60 * 1000L) }
            scope.launch { WiredUsbController.state.collect { if (it.ended) stopSelf() } }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val open = packageManager.getLaunchIntentForPackage(packageName)
            ?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE) }
        return Notification.Builder(this, HyperCarRuntime.CHANNEL_LINK)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle("正在使用有线 CarPlay")
            .setContentText("拔线前请先在应用里断开连接")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val ID = 7421

        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, WiredSessionService::class.java)) }
                .onFailure { Log.w("HamzaCarLinkWired", "cannot start foreground service", it) }
        }
    }
}
