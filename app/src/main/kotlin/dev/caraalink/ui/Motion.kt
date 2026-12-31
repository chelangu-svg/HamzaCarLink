package dev.caraalink.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow

/** 全应用共用的过渡节奏：高度变化约三分之一秒，先快后慢，不回弹。 */
internal const val RESIZE_MS = 320
private const val OUT_MS = 110
private const val IN_MS = 210

/** 内容增减时高度平滑变化，下面的东西跟着移动。 */
fun Modifier.smoothHeight() = animateContentSize(tween(RESIZE_MS, easing = FastOutSlowInEasing))

/** 出现时展开并淡入，消失时收起并淡出。 */
@Composable
fun Reveal(visible: Boolean, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) = AnimatedVisibility(
    visible, modifier,
    enter = expandVertically(tween(RESIZE_MS, easing = FastOutSlowInEasing), Alignment.Top) + fadeIn(tween(IN_MS, delayMillis = OUT_MS)),
    exit = shrinkVertically(tween(RESIZE_MS, easing = FastOutSlowInEasing), Alignment.Top) + fadeOut(tween(OUT_MS)),
) { Column(content = content) }

/** 同 [Reveal]，[value] 为 null 时收起；收起途中仍显示最后一次的内容。 */
@Composable
fun <T : Any> Appear(value: T?, modifier: Modifier = Modifier, content: @Composable ColumnScope.(T) -> Unit) {
    val last = remember { Holder<T>() }
    if (value != null) last.value = value
    Reveal(value != null, modifier) { last.value?.let { content(it) } }
}

private class Holder<T> { var value: T? = null }

/** 只有数字在跳的文字（帧率、下载进度、倒计时）直接更新，不然会一直闪。 */
internal fun sameWords(a: String, b: String) = a.filterNot(Char::isDigit) == b.filterNot(Char::isDigit)

/**
 * 换内容时旧字淡出、新字淡入的文字。连续变化时直接换成最新的一条，不排队。
 * [resize] 让行数变化引起的高度也平滑过渡，这时应占满整行。
 */
@Composable
fun FadeText(text: String, modifier: Modifier = Modifier, style: TextStyle, color: Color, resize: Boolean = true, maxLines: Int = Int.MAX_VALUE) {
    var shown by remember { mutableStateOf(text) }
    var ink by remember { mutableStateOf(color) }
    val alpha = remember { Animatable(1f) }
    LaunchedEffect(text, color) {
        if (!sameWords(text, shown)) alpha.animateTo(0f, tween(OUT_MS))
        shown = text
        ink = color
        alpha.animateTo(1f, tween(IN_MS))
    }
    val settled = sameWords(text, shown)
    Text(if (settled) text else shown, modifier.then(if (resize) Modifier.smoothHeight() else Modifier).graphicsLayer { this.alpha = alpha.value },
        color = if (settled) color else ink, style = LocalTextStyle.current.merge(style), maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}
