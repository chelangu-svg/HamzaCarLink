package dev.caraalink.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.caraalink.ui.theme.Headline
import dev.caraalink.ui.theme.Numbers
import kotlin.math.abs

/** 一页：标题直接写在纸面上，内容可滚动，底部给菜单留位置。 */
@Composable
fun Page(title: String, subtitle: String? = null, onBack: (() -> Unit)? = null, bottom: Int = 110, content: @Composable ColumnScope.() -> Unit) = Scrolling(bottom) {
    Column(Modifier.statusBarsPadding().widthIn(max = 640.dp).fillMaxWidth()) {
        Row(Modifier.padding(start = if (onBack == null) 24.dp else 10.dp, end = 24.dp, top = if (onBack == null) 26.dp else 14.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) BackArrow(onBack)
            Text(title, fontSize = if (onBack == null) 44.sp else 32.sp, fontFamily = Headline, color = MaterialTheme.colorScheme.onBackground)
        }
        if (subtitle != null) Text(subtitle, Modifier.padding(start = if (onBack == null) 24.dp else 58.dp, end = 24.dp, top = 6.dp), fontSize = 14.sp, lineHeight = 20.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        content()
    }
}

/** 可滚动的整页，浮在上面的玻璃菜单会跟着重画。 */
@Composable
fun Scrolling(bottom: Int, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    MovesUnderGlass(scroll) { scroll.value }
    Column(Modifier.fillMaxSize().verticalScroll(scroll), horizontalAlignment = Alignment.CenterHorizontally) {
        content()
        Spacer(Modifier.navigationBarsPadding().padding(bottom = bottom.dp))
    }
}

@Composable
private fun BackArrow(onBack: () -> Unit) {
    val color = MaterialTheme.colorScheme.onBackground
    Canvas(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onBack).semantics { contentDescription = "返回" }.padding(14.dp)) {
        val p = Path().apply { moveTo(size.width * 0.45f, 0f); lineTo(0f, size.height / 2); lineTo(size.width * 0.45f, size.height); moveTo(0f, size.height / 2); lineTo(size.width, size.height / 2) }
        drawPath(p, color, style = Stroke(2.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/** 一组设置。没有卡片，靠标题和留白分开。 */
@Composable
fun Section(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = if (title != null) 30.dp else 16.dp)) {
        if (title != null) Row(Modifier.padding(start = 24.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            // 车道线。
            Box(Modifier.width(5.dp).heightIn(min = 20.dp).background(MaterialTheme.colorScheme.tertiary, RoundedCornerShape(1.dp)))
            Text(title, Modifier.padding(start = 10.dp), fontSize = 22.sp, fontFamily = Headline, color = MaterialTheme.colorScheme.onBackground)
        }
        content()
    }
}

@Composable
fun RowDivider() = HorizontalDivider(Modifier.padding(horizontal = 24.dp), color = MaterialTheme.colorScheme.outlineVariant)

@Composable
private fun Label(title: String, note: String?, modifier: Modifier = Modifier) = Column(modifier) {
    Text(title, fontSize = 17.sp, color = MaterialTheme.colorScheme.onSurface)
    if (note != null) Text(note, Modifier.padding(top = 2.dp), fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
fun RowScaffold(title: String, note: String?, modifier: Modifier = Modifier, trailing: @Composable () -> Unit) {
    Row(modifier.fillMaxWidth().heightIn(min = 58.dp).padding(horizontal = 24.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        Label(title, note, Modifier.weight(1f))
        Spacer(Modifier.width(14.dp))
        trailing()
    }
}

@Composable
fun ValueRow(title: String, value: String, note: String? = null, onClick: (() -> Unit)? = null) =
    RowScaffold(title, note, if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier) {
        Text(value, Modifier.widthIn(max = 180.dp), fontSize = 15.sp, textAlign = TextAlign.End,
            color = if (onClick != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    }

@Composable
fun SwitchRow(title: String, note: String? = null, initial: Boolean, onChange: (Boolean) -> Unit) {
    var on by remember(initial) { mutableStateOf(initial) }
    RowScaffold(title, note, Modifier.toggleable(on, role = Role.Switch) { on = it; onChange(it) }) { Toggle(on) }
}

/** 拨杆开关。 */
@Composable
private fun Toggle(on: Boolean) {
    val colors = MaterialTheme.colorScheme
    val x by animateDpAsState(if (on) 24.dp else 0.dp, label = "x")
    val track by animateColorAsState(if (on) colors.secondary else colors.surfaceContainerHighest, label = "track")
    Box(Modifier.size(52.dp, 28.dp).background(track, RoundedCornerShape(8.dp)).padding(4.dp)) {
        Box(Modifier.offset(x = x).size(20.dp).background(if (on) colors.tertiary else colors.outline, RoundedCornerShape(5.dp)))
    }
}

class Choice<T>(val value: T, val label: String, val note: String? = null, val enabled: Boolean = true)

/** 选项少而短时直接摊开，点一下就换，选中的色块会滑到新选项上。[art] 在每个选项里画一个小图。 */
@Composable
fun <T> PickRow(title: String, note: String? = null, choices: List<Choice<T>>, initial: T, art: (@Composable (T, Color) -> Unit)? = null, onPick: (T) -> Unit) {
    var value by remember(initial) { mutableStateOf(initial) }
    val colors = MaterialTheme.colorScheme
    val at = choices.indexOfFirst { it.value == value }
    // 色块现在停在第几格，滑动途中是小数。
    val place by animateFloatAsState(at.coerceAtLeast(0).toFloat(), spring(dampingRatio = 0.82f, stiffness = 380f), label = "place")
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp)) {
        Label(title, choices.getOrNull(at)?.note ?: note)
        Row(
            Modifier.padding(top = 10.dp).fillMaxWidth().drawBehind {
                val gap = BlockGap.toPx()
                val width = (size.width - gap * (choices.size - 1)) / choices.size
                val round = CornerRadius(BlockCorner.toPx())
                val line = 1.dp.toPx()
                repeat(choices.size) { i ->
                    drawRoundRect(colors.outlineVariant, Offset(i * (width + gap) + line / 2, line / 2), Size(width - line, size.height - line), round, Stroke(line))
                }
                if (at >= 0) drawRoundRect(colors.primary, Offset(place * (width + gap), 0f), Size(width, size.height), round)
            },
            horizontalArrangement = Arrangement.spacedBy(BlockGap),
        ) {
            choices.forEachIndexed { i, c ->
                // 色块盖住多少，字就变色多少，经过中间那格时也看得清。
                val covered = if (at < 0) 0f else (1f - abs(place - i)).coerceIn(0f, 1f)
                Block(c.label, c.value == value, lerp(colors.onSurface, colors.onPrimary, covered), Modifier.weight(1f), art?.let { { color -> it(c.value, color) } }) {
                    value = c.value
                    onPick(c.value)
                }
            }
        }
    }
}

private val BlockGap = 8.dp
private val BlockCorner = 10.dp

@Composable
private fun Block(label: String, on: Boolean, ink: Color, modifier: Modifier, art: (@Composable (Color) -> Unit)?, onClick: () -> Unit) = Column(
    modifier.clip(RoundedCornerShape(BlockCorner)).selectable(selected = on, role = Role.RadioButton, onClick = onClick).heightIn(min = 46.dp).padding(vertical = if (art != null) 12.dp else 6.dp),
    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
) {
    if (art != null) { Box(Modifier.heightIn(min = 38.dp), contentAlignment = Alignment.Center) { art(ink) }; Spacer(Modifier.size(4.dp)) }
    Text(label, fontSize = if (label.first().isDigit()) 21.sp else 15.sp, fontFamily = if (label.first().isDigit()) Numbers else null, color = ink, maxLines = 1)
}

/** 点一下从底部拉出选项的设置行。 */
@Composable
fun <T> ChoiceRow(title: String, note: String? = null, choices: List<Choice<T>>, initial: T, onPick: (T) -> Unit) {
    var value by remember(initial) { mutableStateOf(initial) }
    var open by remember { mutableStateOf(false) }
    ValueRow(title, choices.firstOrNull { it.value == value }?.label ?: "—", note) { open = true }
    if (open) ChoiceSheet(title, choices, value, { open = false }) { value = it; onPick(it) }
}

@Composable
fun <T> ChoiceSheet(title: String, choices: List<Choice<T>>, value: T, onDismiss: () -> Unit, onPick: (T) -> Unit) = Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null, onClick = onDismiss), contentAlignment = Alignment.BottomCenter) {
        Column(
            Modifier.padding(top = 60.dp).widthIn(max = 640.dp).fillMaxWidth().clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)).background(colors.surface)
                .clickable(remember { MutableInteractionSource() }, null) {}.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(top = 22.dp, bottom = 18.dp),
        ) {
            Text(title, Modifier.padding(horizontal = 24.dp).padding(bottom = 8.dp), fontSize = 28.sp, fontFamily = Headline, color = colors.onSurface)
            choices.forEach { c ->
                val on = c.value == value
                Row(
                    Modifier.fillMaxWidth().background(if (on) colors.primary else Color.Transparent)
                        .selectable(selected = on, enabled = c.enabled, role = Role.RadioButton) { onDismiss(); onPick(c.value) }
                        .heightIn(min = 54.dp).padding(horizontal = 24.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val fade = if (c.enabled) 1f else 0.42f
                    Column(Modifier.weight(1f)) {
                        Text(c.label, fontSize = 18.sp, color = (if (on) colors.onPrimary else colors.onSurface).copy(alpha = fade))
                        if (c.note != null) Text(c.note, Modifier.padding(top = 1.dp), fontSize = 13.sp, lineHeight = 18.sp, color = if (on) colors.onPrimary.copy(alpha = 0.8f) else colors.onSurfaceVariant)
                    }
                    if (on) Tick(colors.tertiary)
                }
            }
        }
    }
}

@Composable
private fun Tick(color: Color) = Canvas(Modifier.padding(start = 14.dp).size(18.dp, 14.dp)) {
    drawPath(Path().apply { moveTo(0f, size.height * 0.5f); lineTo(size.width * 0.38f, size.height); lineTo(size.width, 0f) }, color, style = Stroke(3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
}

/** 大按钮。[quiet] 只有描边；[accent] 是深蓝底上的黄色按钮。 */
@Composable
fun BigButton(label: String, modifier: Modifier = Modifier, enabled: Boolean = true, quiet: Boolean = false, accent: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    val fill = if (accent) colors.tertiary else colors.primary
    Box(
        modifier.fillMaxWidth().heightIn(min = 56.dp).clip(shape)
            .then(if (quiet) Modifier.border(BorderStroke(1.6.dp, LocalContentColor.current.copy(alpha = 0.5f)), shape) else Modifier.background(fill.copy(alpha = if (enabled) 1f else 0.4f)))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, fontSize = 22.sp, fontFamily = Headline, color = if (quiet) LocalContentColor.current else if (accent) colors.onTertiary else colors.onPrimary) }
}

/** 接在汉字后面时，英文名前要空一格，中文名不用。 */
fun String.afterText() = if (first().code < 128) " $this" else this

/** 正文段落。 */
@Composable
fun Body(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.padding(horizontal = 24.dp, vertical = 8.dp), fontSize = 15.sp, lineHeight = 23.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

