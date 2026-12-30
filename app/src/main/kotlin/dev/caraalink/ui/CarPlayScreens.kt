package dev.caraalink.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.caraalink.R
import io.github.hypercar.carplay.CarPlayControl
import io.github.hypercar.carplay.rememberCarSelection
import kotlinx.coroutines.launch

/** 设置页里 CarPlay 用得上的几项。 */
@Composable
internal fun CarPlaySections(wired: Boolean, onModel: () -> Unit) {
    val c = LocalContext.current
    val revision = CarPlayControl.revision
    if (wired) {
        Section("声音") {
            SwitchRow("从车机播放声音", "关闭后，声音留在手机上", CarPlayControl.wiredAudio, icon = RowIcon(R.drawable.ic_volume, Tile.Red)) { CarPlayControl.wiredAudio = it }
        }
        return
    }
    Section("车机") {
        ValueRow("车型", CarPlayControl.modelName(c), "连不上时，换成最接近的车型再试", icon = RowIcon(R.drawable.ic_directions_car, Tile.Orange), onClick = onModel)
        RowDivider(true)
        CarRow()
    }
    Section("连接") {
        var retry by remember { mutableIntStateOf(0) }
        key(revision, retry) {
            SwitchRow("自动连接", "上车后自动连上，不用打开应用", CarPlayControl.autoConnect, icon = RowIcon(R.drawable.ic_power, Tile.Green)) { on ->
                CarPlayControl.setAutoConnect(c, on)?.let { Toast.makeText(c, it, Toast.LENGTH_LONG).show(); retry++ }
            }
        }
        RowDivider(true)
        ChoiceRow("帧率", null, listOf(Choice(30, "30 帧", "更省电"), Choice(60, "60 帧", "更流畅，需要车机跟得上")),
            if (CarPlayControl.fps > 45) 60 else 30, icon = RowIcon(R.drawable.ic_timer, Tile.Indigo)) { CarPlayControl.fps = it }
        RowDivider(true)
        ResetAllRow()
    }
}

@Composable
private fun CarRow() {
    val c = LocalContext.current
    val select = rememberCarSelection()
    val revision = CarPlayControl.revision
    val cars = remember(revision) { CarPlayControl.cars(c) }
    val target = CarPlayControl.targetCar
    ChoiceRow("指定车机", null,
        listOf(Choice(ANY, "不指定", "哪台车机先连上就用哪台")) + cars.map { Choice(it.address.uppercase(), it.name, if (it.paired) "以前连过" else null) },
        target?.uppercase() ?: ANY, icon = RowIcon(R.drawable.ic_smartphone, Tile.Blue)) { address ->
        when {
            CarPlayControl.busy -> Toast.makeText(c, "断开后可以更换", Toast.LENGTH_SHORT).show()
            address == ANY -> select(null, null)
            else -> cars.firstOrNull { it.address.equals(address, true) }?.let { select(it.address, it.name) }
        }
    }
}

@Composable
private fun ResetAllRow() {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var ask by remember { mutableStateOf(false) }
    ValueRow("清除配对记录", "清除", "反复连不上时再用", icon = RowIcon(R.drawable.ic_restart_alt, Tile.Red)) {
        if (CarPlayControl.busy) Toast.makeText(c, "请先断开连接", Toast.LENGTH_SHORT).show() else ask = true
    }
    if (ask) ConfirmReset({ ask = false }) {
        scope.launch { Toast.makeText(c, CarPlayControl.resetAllPairings(c), Toast.LENGTH_LONG).show() }
    }
}

@Composable
internal fun ResetPairingButton(label: String, onConfirm: () -> Unit) {
    var ask by remember { mutableStateOf(false) }
    BigButton(label, quiet = true) { ask = true }
    if (ask) ConfirmReset({ ask = false }, onConfirm)
}

@Composable
private fun ConfirmReset(onDismiss: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("清除配对记录？") },
    text = { Text("清除后，请在车机上也删掉这台手机，再重新配对。手机系统里的蓝牙配对不受影响。") },
    confirmButton = { TextButton(onClick = { onDismiss(); onConfirm() }) { Text("清除") } },
    dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
)

/** 选择车型：一页列完，按品牌分组。 */
@Composable
fun CarModelScreen(onBack: () -> Unit) = Page("车型", "选最接近你车机的一项", onBack, 24) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val models = remember(CarPlayControl.revision) { CarPlayControl.models(c) }
    var picked by remember { mutableStateOf<CarPlayControl.CarModel?>(null) }
    val current = CarPlayControl.modelId
    models.groupBy { it.group }.forEach { (group, list) ->
        Section(group) {
            list.forEachIndexed { i, m ->
                if (i > 0) RowDivider()
                ValueRow(m.title, if (m.id == current) "已选" else "选择", m.detail.ifBlank { null }) { picked = m }
            }
        }
    }
    picked?.let { m ->
        AlertDialog(
            onDismissRequest = { picked = null },
            title = { Text(m.title) },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    Text("怎么连", Modifier.padding(bottom = 6.dp), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(m.hint ?: "点“开始连接”后，在车机上打开 CarPlay，选择这台手机。", fontSize = 15.sp, lineHeight = 22.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    picked = null
                    scope.launch {
                        val problem = CarPlayControl.selectModel(c, m.id)
                        if (problem == null) onBack() else Toast.makeText(c, problem, Toast.LENGTH_LONG).show()
                    }
                }) { Text("选这个") }
            },
            dismissButton = { TextButton(onClick = { picked = null }) { Text("取消") } },
        )
    }
}

private const val ANY = ""
