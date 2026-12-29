package dev.caraalink.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val CardShape = RoundedCornerShape(24.dp)

/** 一页：大标题、可选副标题和返回入口，内容可滚动，底部给导航栏留位置。 */
@Composable
fun Page(title: String, subtitle: String? = null, onBack: (() -> Unit)? = null, bottom: Int = 110, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding()
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (onBack != null) {
                TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 4.dp), modifier = Modifier.padding(top = 6.dp)) { Text("‹ 返回", fontSize = 16.sp) }
            }
            Column(Modifier.padding(start = 4.dp, top = if (onBack == null) 22.dp else 0.dp, bottom = 4.dp)) {
                Text(title, fontSize = 30.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onBackground)
                if (subtitle != null) Text(subtitle, Modifier.padding(top = 4.dp), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            content()
            Spacer(Modifier.navigationBarsPadding().padding(bottom = bottom.dp))
        }
    }
}

@Composable
fun Section(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column {
        if (title != null) {
            Text(title, Modifier.padding(start = 6.dp, bottom = 8.dp, top = 4.dp), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(Modifier.fillMaxWidth().clip(CardShape).background(MaterialTheme.colorScheme.surface).padding(vertical = 6.dp), content = content)
    }
}

@Composable
fun RowDivider() = HorizontalDivider(Modifier.padding(horizontal = 18.dp), color = MaterialTheme.colorScheme.outlineVariant)

@Composable
private fun RowScaffold(title: String, note: String?, modifier: Modifier, trailing: @Composable () -> Unit) {
    Row(modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 18.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurface)
            if (note != null) Text(note, Modifier.padding(top = 2.dp), fontSize = 12.sp, lineHeight = 17.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        trailing()
    }
}

@Composable
fun ValueRow(title: String, value: String, note: String? = null, onClick: (() -> Unit)? = null) =
    RowScaffold(title, note, if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier) {
        Text(if (onClick != null) "$value ›" else value, fontSize = 15.sp,
            color = if (onClick != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    }

@Composable
fun SwitchRow(title: String, note: String? = null, initial: Boolean, onChange: (Boolean) -> Unit) {
    var on by remember(initial) { mutableStateOf(initial) }
    val set = { v: Boolean -> on = v; onChange(v) }
    RowScaffold(title, note, Modifier.clickable(role = Role.Switch) { set(!on) }) { Switch(checked = on, onCheckedChange = set) }
}

class Choice<T>(val value: T, val label: String, val note: String? = null, val enabled: Boolean = true)

/** 点一下弹出单选框的设置行。 */
@Composable
fun <T> ChoiceRow(title: String, note: String? = null, choices: List<Choice<T>>, initial: T, onPick: (T) -> Unit) {
    var value by remember(initial) { mutableStateOf(initial) }
    var open by remember { mutableStateOf(false) }
    ValueRow(title, choices.firstOrNull { it.value == value }?.label ?: "—", note) { open = true }
    if (!open) return
    AlertDialog(
        onDismissRequest = { open = false },
        confirmButton = { TextButton(onClick = { open = false }) { Text("取消") } },
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                choices.forEach { c ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                            .selectable(selected = c.value == value, enabled = c.enabled, role = Role.RadioButton) { value = c.value; open = false; onPick(c.value) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = c.value == value, onClick = null, enabled = c.enabled)
                        Column(Modifier.padding(start = 12.dp)) {
                            Text(c.label, fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (c.enabled) 1f else 0.45f))
                            if (c.note != null) Text(c.note, fontSize = 12.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
    )
}

@Composable
fun BigButton(label: String, enabled: Boolean = true, quiet: Boolean = false, onClick: () -> Unit) = Button(
    onClick = onClick,
    enabled = enabled,
    modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
    shape = RoundedCornerShape(18.dp),
    colors = if (quiet) ButtonDefaults.buttonColors(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurface) else ButtonDefaults.buttonColors(),
) { Text(label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }

/** 左右切换的分段选择。 */
@Composable
fun Segments(labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(3.dp)) {
        labels.forEachIndexed { i, label ->
            val on = i == selected
            Box(
                Modifier.clip(RoundedCornerShape(11.dp))
                    .background(if (on) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceVariant)
                    .selectable(selected = on, role = Role.Tab) { onPick(i) }
                    .heightIn(min = 40.dp).padding(horizontal = 18.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, fontSize = 14.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** 悬浮在底部的胶囊导航。 */
@Composable
fun BottomNav(labels: List<String>, selected: Int, modifier: Modifier, onPick: (Int) -> Unit) {
    Surface(modifier.navigationBarsPadding().padding(bottom = 16.dp), shape = RoundedCornerShape(32.dp),
        color = MaterialTheme.colorScheme.surface, shadowElevation = 10.dp) {
        Row(Modifier.padding(6.dp)) {
            labels.forEachIndexed { i, label ->
                val on = i == selected
                Box(
                    Modifier.clip(RoundedCornerShape(26.dp))
                        .background(if (on) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)
                        .selectable(selected = on, role = Role.Tab) { onPick(i) }
                        .heightIn(min = 48.dp).padding(horizontal = 28.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, fontSize = 15.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                        color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
