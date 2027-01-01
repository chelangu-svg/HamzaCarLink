package dev.caraalink.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.caraalink.ui.theme.Headline
import dev.caraalink.ui.theme.Night
import dev.caraalink.ui.theme.Numbers
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 一页：标题直接写在纸面上，内容可滚动，底部给菜单留位置。子页面左上角浮着一颗返回按钮。 */
@Composable
fun Page(title: String, subtitle: String? = null, onBack: (() -> Unit)? = null, bottom: Int = 110, content: @Composable ColumnScope.() -> Unit) = Scrolling(bottom, onBack = onBack) {
    Column(Modifier.statusBarsPadding().widthIn(max = 640.dp).fillMaxWidth()) {
        Row(Modifier.heightIn(min = if (onBack == null) 0.dp else 60.dp).padding(start = if (onBack == null) 24.dp else 74.dp, end = 24.dp, top = if (onBack == null) 26.dp else 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, fontSize = if (onBack == null) 44.sp else 32.sp, fontFamily = Headline, color = MaterialTheme.colorScheme.onBackground)
        }
        if (subtitle != null) FadeText(subtitle, Modifier.fillMaxWidth().padding(start = if (onBack == null) 24.dp else 74.dp, end = 24.dp, top = 6.dp), TextStyle(fontSize = 14.sp, lineHeight = 20.sp), MaterialTheme.colorScheme.onSurfaceVariant)
        content()
    }
}

/**
 * 可滚动的整页，浮在上面的玻璃会跟着重画。内容滑到状态栏后面时，顶上出现一条玻璃。
 * [nightUntil] 是顶部深蓝区域的高度，只有首页有。
 */
@Composable
fun Scrolling(bottom: Int, nightUntil: (() -> Int)? = null, onBack: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    MovesUnderGlass(scroll) { scroll.value }
    val own = rememberBackdrop()
    val root = LocalBackdrop.current
    val bar = WindowInsets.statusBars.getTop(LocalDensity.current)
    val night by remember(bar) { derivedStateOf { nightUntil != null && scroll.value < nightUntil() - bar } }
    if (nightUntil != null && root != null) SideEffect { root.nightTop = night }
    val paper = MaterialTheme.colorScheme.background
    val veil by animateColorAsState((if (night) Night.Sky else paper).copy(alpha = 0.45f), label = "veil")
    CompositionLocalProvider(LocalBackdrop provides own) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().recordFor(own).background(paper).verticalScroll(scroll), horizontalAlignment = Alignment.CenterHorizontally) {
                content()
                Spacer(Modifier.navigationBarsPadding().padding(bottom = bottom.dp))
            }
            MovesUnderGlass(scroll) { scroll.value }
            Box(Modifier.fillMaxWidth().height(with(LocalDensity.current) { bar.toDp() } + 14.dp).topGlass(own, veil) { (scroll.value / 40.dp.value).coerceIn(0f, 1f) })
            ToTop(scroll, Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(end = 18.dp, bottom = if (bottom >= 110) 94.dp else 20.dp))
            if (onBack != null) BackButton(onBack, Modifier.statusBarsPadding().padding(start = 14.dp, top = 12.dp))
        }
    }
}

/** 往下翻远了再往回滑时，右下角冒出“回到顶部”；停下几秒或继续往下滑就收起，不挡最后几行。 */
@Composable
private fun ToTop(scroll: ScrollState, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val wanted by remember(scroll) { derivedStateOf { scroll.lastScrolledBackward && scroll.value > scroll.viewportSize * 0.6f } }
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(wanted, scroll.isScrollInProgress) {
        shown = wanted
        if (wanted && !scroll.isScrollInProgress) { delay(2500); shown = false }
    }
    AnimatedVisibility(shown, modifier, enter = scaleIn(spring(0.6f, 500f), 0.4f) + fadeIn(), exit = scaleOut(targetScale = 0.6f) + fadeOut()) {
        GlassCircle("回到顶部", { scope.launch { scroll.animateScrollTo(0, tween(480)) } }) { color ->
            Canvas(Modifier.padding(bottom = 2.dp).size(18.dp, 10.dp)) {
                drawPath(Path().apply { moveTo(0f, size.height); lineTo(size.width / 2, 0f); lineTo(size.width, size.height) }, color, style = Stroke(2.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}

/** 按住时玻璃微微鼓起，松手弹回。 */
@Composable
internal fun Modifier.swellOnPress(source: InteractionSource): Modifier {
    val pressed by source.collectIsPressedAsState()
    val swell by animateFloatAsState(if (pressed) 1.12f else 1f, spring(0.5f, 600f), label = "press")
    return graphicsLayer { scaleX = swell; scaleY = swell }
}

@Composable
internal fun BackButton(onBack: () -> Unit, modifier: Modifier) = GlassCircle("返回", onBack, modifier) { color ->
    Canvas(Modifier.padding(end = 3.dp).size(10.dp, 18.dp)) {
        val p = Path().apply { moveTo(size.width, 0f); lineTo(0f, size.height / 2); lineTo(size.width, size.height) }
        drawPath(p, color, style = Stroke(2.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/** 浮在页面上的玻璃圆钮。 */
@Composable
private fun GlassCircle(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: @Composable (Color) -> Unit) {
    val color = MaterialTheme.colorScheme.onBackground
    val press = remember { MutableInteractionSource() }
    Box(
        modifier.size(48.dp).swellOnPress(press).shadow(6.dp, CircleShape, clip = false, ambientColor = Shade, spotColor = Shade).liquidGlass(LocalBackdrop.current)
            .clip(CircleShape).clickable(press, null, role = Role.Button, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { icon(color) }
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
    Appear(note) { FadeText(it, Modifier.fillMaxWidth().padding(top = 2.dp), TextStyle(fontSize = 13.sp, lineHeight = 18.sp), MaterialTheme.colorScheme.onSurfaceVariant) }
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
        FadeText(value, Modifier.widthIn(max = 180.dp), TextStyle(fontSize = 15.sp, textAlign = TextAlign.End), resize = false,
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
    val knob by animateColorAsState(if (on) colors.tertiary else colors.outline, label = "knob")
    val track by animateColorAsState(if (on) colors.secondary else colors.surfaceContainerHighest, label = "track")
    Box(Modifier.size(52.dp, 28.dp).background(track, RoundedCornerShape(8.dp)).padding(4.dp)) {
        Box(Modifier.offset(x = x).size(20.dp).background(knob, RoundedCornerShape(5.dp)))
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
                if (at >= 0) {
                    // 停着时是实心的；滑动途中变成一滴拉长、透亮的玻璃，到位再变回来。
                    val drop = (abs(place - place.roundToInt()) * 2f).coerceIn(0f, 1f)
                    val grow = 3.dp.toPx() * drop
                    val corner = Offset(place * (width + gap) - grow * 2, -grow)
                    val body = Size(width + grow * 4, size.height + grow * 2)
                    val bend = CornerRadius(round.x + grow * 3)
                    drawRoundRect(colors.primary.copy(alpha = 1f - 0.45f * drop), corner, body, bend)
                    if (drop > 0f) drawRoundRect(Brush.linearGradient(listOf(Color.White.copy(alpha = 0.9f * drop), Color.White.copy(alpha = 0.15f * drop), Color.White.copy(alpha = 0.6f * drop)), corner, corner + Offset(body.width, body.height)), corner, body, bend, style = Stroke(1.2.dp.toPx()))
                }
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
fun <T> ChoiceSheet(title: String, choices: List<Choice<T>>, value: T, onDismiss: () -> Unit, onPick: (T) -> Unit) = GlassSheet(title, onDismiss) {
    val colors = MaterialTheme.colorScheme
    choices.forEach { c ->
        val on = c.value == value
        Row(
            Modifier.padding(horizontal = 10.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(if (on) colors.primary else Color.Transparent)
                .selectable(selected = on, enabled = c.enabled, role = Role.RadioButton) { onDismiss(); onPick(c.value) }
                .heightIn(min = 54.dp).padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val fade = if (c.enabled) 1f else 0.5f
            Column(Modifier.weight(1f)) {
                Text(c.label, fontSize = 18.sp, color = (if (on) colors.onPrimary else colors.onSurface).copy(alpha = fade))
                if (c.note != null) Text(c.note, Modifier.padding(top = 1.dp), fontSize = 13.sp, lineHeight = 18.sp, color = if (on) colors.onPrimary.copy(alpha = 0.8f) else colors.onSurface.copy(alpha = 0.72f))
            }
            if (on) Tick(if (colors.background.luminance() < 0.5f) colors.onPrimary else colors.tertiary)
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

