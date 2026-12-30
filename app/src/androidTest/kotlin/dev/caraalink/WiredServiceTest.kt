package dev.caraalink

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import io.github.hypercar.HyperCarRuntime
import io.github.hypercar.wired.WiredSessionService
import org.junit.Assert.assertTrue
import org.junit.Test

/** 有线 CarPlay 的保活服务：系统接受它的前台类型，会话不在时它自己退出。 */
class WiredServiceTest {
    @Test fun theKeepAliveServiceIsAllowedAndEndsItself() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val app = ins.targetContext.applicationContext
        app.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(HyperCarRuntime.CHANNEL_LINK, "link", NotificationManager.IMPORTANCE_LOW))
        val activity = ins.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val since = System.currentTimeMillis()
        WiredSessionService.start(app)
        SystemClock.sleep(4_000)
        val log = ins.uiAutomation.executeShellCommand("logcat -d -s HamzaCarLinkWired:* ActivityManager:* AndroidRuntime:*")
            .let { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText() }
        assertTrue("refused after $since: $log", "foreground service refused" !in log && "cannot start foreground" !in log)
        val running = app.getSystemService(android.app.ActivityManager::class.java).getRunningServices(100)
        assertTrue("still running", running.none { it.service.className.endsWith("WiredSessionService") })
        activity.finish()
    }
}
