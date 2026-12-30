package dev.caraalink.ui

import dev.caraalink.R
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.Image
import androidx.annotation.DrawableRes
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 设置行前面的彩色小图标。 */
class RowIcon(@DrawableRes val res: Int, val color: Color)

object Tile {
    val Blue = Color(0xFF2F7CF6)
    val Navy = Color(0xFF1B4DB8)
    val Indigo = Color(0xFF5E5CE6)
    val Teal = Color(0xFF14A3B8)
    val Green = Color(0xFF2FB45A)
    val Orange = Color(0xFFF08A24)
    val Red = Color(0xFFE5484D)
    val Purple = Color(0xFF9A55E0)
    val Grey = Color(0xFF76849E)
}

@Composable
private fun IconTile(icon: RowIcon) = Box(
    Modifier.size(32.dp).background(Brush.verticalGradient(listOf(lerp(icon.color, Color.White, 0.18f), icon.color)), RoundedCornerShape(9.dp)),
    contentAlignment = Alignment.Center,
) { Icon(painterResource(icon.res), null, Modifier.size(20.dp), tint = Color.White) }

/** 一页：大标题、可选副标题和返回入口，内容可滚动，底部给导航栏留位置。 */
@Composable
fun Page(title: String, subtitle: String? = null, onBack: (() -> Unit)? = null, bottom: Int = 110, logo: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    MovesUnderGlass(scroll) { scroll.value }
    Column(
        Modifier.fillMaxSize().statusBarsPadding().verticalScroll(scroll),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (onBack != null) {
                TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 4.dp), modifier = Modifier.padding(top = 6.dp)) { Text("‹ 返回", fontSize = 16.sp) }
            }
            Column(Modifier.padding(start = 4.dp, top = if (onBack == null) 22.dp else 0.dp, bottom = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (logo) Logo(Modifier.padding(end = 12.dp).size(44.dp))
                    Text(title, fontSize = 30.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onBackground)
                }
                if (subtitle != null) Text(subtitle, Modifier.padding(top = if (logo) 8.dp else 4.dp), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            content()
            Spacer(Modifier.navigationBarsPadding().padding(bottom = bottom.dp))
        }
    }
}

/** 应用图标，与桌面上的相同。前景图四周有留白，画大一些再裁掉。 */
@Composable
private fun Logo(modifier: Modifier) = Box(
    modifier.clip(RoundedCornerShape(11.dp)).background(Brush.linearGradient(listOf(Color(0xFF143F9A), Color(0xFF06163D)))),
    contentAlignment = Alignment.Center,
) {
    Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.requiredSize(66.dp))
}

@Composable
fun Section(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column {
        if (title != null) {
            Text(title, Modifier.padding(start = 6.dp, bottom = 8.dp, top = 4.dp), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp)).glass(26.dp).padding(vertical = 6.dp), content = content)
    }
}

@Composable
fun RowDivider(icons: Boolean = false) = HorizontalDivider(Modifier.padding(start = if (icons) 62.dp else 18.dp, end = 18.dp), color = MaterialTheme.colorScheme.outlineVariant)

@Composable
fun RowScaffold(title: String, note: String?, icon: RowIcon?, modifier: Modifier = Modifier, trailing: @Composable () -> Unit) {
    Row(modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = if (icon != null) 16.dp else 18.dp, end = 18.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) {
            IconTile(icon)
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurface)
            if (note != null) Text(note, Modifier.padding(top = 2.dp), fontSize = 12.sp, lineHeight = 17.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        trailing()
    }
}

@Composable
fun ValueRow(title: String, value: String, note: String? = null, icon: RowIcon? = null, onClick: (() -> Unit)? = null) =
    RowScaffold(title, note, icon, if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier) {
        Text(if (onClick != null) "$value ›" else value, fontSize = 15.sp,
            color = if (onClick != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    }

@Composable
fun SwitchRow(title: String, note: String? = null, initial: Boolean, icon: RowIcon? = null, onChange: (Boolean) -> Unit) {
    var on by remember(initial) { mutableStateOf(initial) }
    val set = { v: Boolean -> on = v; onChange(v) }
    RowScaffold(title, note, icon, Modifier.clickable(role = Role.Switch) { set(!on) }) { Switch(checked = on, onCheckedChange = set) }
}

class Choice<T>(val value: T, val label: String, val note: String? = null, val enabled: Boolean = true)

/** 点一下弹出单选框的设置行。 */
@Composable
fun <T> ChoiceRow(title: String, note: String? = null, choices: List<Choice<T>>, initial: T, icon: RowIcon? = null, onPick: (T) -> Unit) {
    var value by remember(initial) { mutableStateOf(initial) }
    var open by remember { mutableStateOf(false) }
    ValueRow(title, choices.firstOrNull { it.value == value }?.label ?: "—", note, icon) { open = true }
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

/** 胶囊按钮；[quiet] 是通透玻璃，否则是深蓝玻璃。 */
@Composable
fun BigButton(label: String, enabled: Boolean = true, quiet: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.fillMaxWidth().heightIn(min = 54.dp).clip(CircleShape)
            .then(if (quiet) Modifier.glass(27.dp) else Modifier.glass(27.dp, colors.primary.copy(alpha = if (enabled) 0.94f else 0.4f)))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = if (quiet) colors.onSurface else colors.onPrimary) }
}

/** 左右切换的分段选择。 */
@Composable
fun Segments(labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
    Row(Modifier.background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f), CircleShape).padding(3.dp)) {
        labels.forEachIndexed { i, label ->
            val on = i == selected
            Box(
                Modifier.clip(CircleShape).then(if (on) Modifier.glass(20.dp) else Modifier)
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
