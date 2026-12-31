package dev.caraalink.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** 应用自己的短提示，代替系统的 Toast。新的一条直接替换旧的。 */
object Tips {
    internal class Tip(val text: String)
    internal var shown by mutableStateOf<Tip?>(null)
        private set

    fun show(text: String) { if (text.isNotBlank()) shown = Tip(text) }
    fun clear() { shown = null }
}

/** 字越多停得越久，2 到 5 秒。 */
internal fun tipMillis(text: String) = (1400L + text.length * 110L).coerceIn(2000L, 5000L)

/** 从底部冒出来的玻璃提示，几秒后自己消失。 */
@Composable
internal fun TipHost(backdrop: Backdrop?, modifier: Modifier = Modifier) {
    val now = Tips.shown
    var last by remember { mutableStateOf(now) }
    if (now != null && last !== now) last = now
    LaunchedEffect(now) { if (now != null) { delay(tipMillis(now.text)); if (Tips.shown === now) Tips.clear() } }
    AnimatedVisibility(
        now != null, modifier.navigationBarsPadding().imePadding(),
        enter = slideInVertically(spring(0.75f, 500f, IntOffset(1, 1))) { it } + scaleIn(spring(0.75f, 500f), 0.85f) + fadeIn(tween(140)),
        exit = fadeOut(tween(200)) + scaleOut(tween(200), 0.94f),
    ) {
        val shape = RoundedCornerShape(24.dp)
        Text(
            last?.text.orEmpty(),
            Modifier.padding(horizontal = 24.dp, vertical = 12.dp).widthIn(max = 460.dp).shadow(10.dp, shape, clip = false, ambientColor = Shade, spotColor = Shade)
                .liquidGlass(backdrop, 24.dp, panel = true).semantics { liveRegion = LiveRegionMode.Polite }.padding(horizontal = 22.dp, vertical = 13.dp),
            fontSize = 15.sp, lineHeight = 21.sp, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
