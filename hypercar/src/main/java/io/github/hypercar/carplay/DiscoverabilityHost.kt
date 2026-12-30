package io.github.hypercar.carplay

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import io.github.hypercar.bluetooth.SystemDiscoverabilityPrompt
import io.github.hypercar.bluetooth.SystemDiscoverabilityRequest
import io.github.hypercar.session.HyperCarRepo
import java.lang.ref.WeakReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 有些车机要先搜索到手机：替连接流程弹出系统的“允许被发现”确认。必须在 Activity 创建时构造。 */
class DiscoverabilityHost(private val activity: ComponentActivity) {
    private class Pending(val stillWaiting: () -> Boolean, val request: SystemDiscoverabilityRequest)

    private var pending: Pending? = null

    private val dialog = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        finish(it.resultCode.coerceAtLeast(0))
    }
    private val permission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) finish(0) else activity.lifecycleScope.launch { activity.lifecycle.withResumed { show() } }
    }

    init {
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) = finish(null)
        })
    }

    internal val prompt: SystemDiscoverabilityPrompt = WeakReference(this).let { ref ->
        { stillWaiting, request -> ref.get()?.ask(stillWaiting, request) }
    }

    private suspend fun ask(stillWaiting: () -> Boolean, request: SystemDiscoverabilityRequest) = withContext(Dispatchers.Main.immediate) {
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || pending != null || !stillWaiting() || !request.takeOwnership()) return@withContext
        pending = Pending(stillWaiting, request)
        if (activity.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED) show()
        else runCatching {
            permission.launch(Manifest.permission.BLUETOOTH_ADVERTISE)
            request.notePromptLaunched()
        }.onFailure { finish(null) }
    }

    private fun show() {
        val p = pending ?: return
        if (!p.stillWaiting() || activity.isFinishing) return finish(null)
        runCatching {
            dialog.launch(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, p.request.durationSeconds))
            p.request.notePromptLaunched()
        }.onFailure {
            HyperCarRepo.log("BT-DISCOVERY: 系统可发现确认无法启动：${it.javaClass.simpleName}")
            finish(null)
        }
    }

    private fun finish(seconds: Int?) {
        val p = pending ?: return
        pending = null
        p.request.finish(seconds)
    }
}
