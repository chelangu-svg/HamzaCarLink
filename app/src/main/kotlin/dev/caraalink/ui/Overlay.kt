package dev.caraalink.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.caraalink.ui.theme.Headline

/**
 * 浮在页面上的面板。画在同一个窗口里而不是系统弹窗里，玻璃才能透出后面的页面。
 * 同一时间只有一个。
 */
class Overlays { internal var shown by mutableStateOf<Panel?>(null) }

internal class Panel(val title: String, val centered: Boolean, val dismiss: () -> Unit, val content: @Composable ColumnScope.() -> Unit)

val LocalOverlays = compositionLocalOf<Overlays?> { null }

/** 只要还在界面里，就在最上层显示一块玻璃面板。 */
@Composable
private fun ShowPanel(title: String, centered: Boolean, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val host = LocalOverlays.current ?: return
    val dismiss by rememberUpdatedState(onDismiss)
    val body by rememberUpdatedState(content)
    DisposableEffect(host, title) {
        val panel = Panel(title, centered, { dismiss() }) { body() }
        host.shown = panel
        onDispose { if (host.shown === panel) host.shown = null }
    }
}

/** 从底部升起的面板。 */
@Composable
fun GlassSheet(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) = ShowPanel(title, false, onDismiss, content)

/** 居中的确认框。 */
@Composable
fun GlassDialog(title: String, confirm: String, onDismiss: () -> Unit, onConfirm: () -> Unit, content: @Composable ColumnScope.() -> Unit) = ShowPanel(title, true, onDismiss) {
    Column(Modifier.padding(horizontal = 24.dp), content = content)
    Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 20.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        BigButton("取消", Modifier.weight(1f), quiet = true, onClick = onDismiss)
        BigButton(confirm, Modifier.weight(1f)) { onDismiss(); onConfirm() }
    }
}

/** 放在应用外框的最上层。 */
@Composable
internal fun OverlayHost(host: Overlays, backdrop: Backdrop) {
    val now = host.shown
    // 收起动画期间继续显示刚关掉的那块。
    var last by remember { mutableStateOf<Panel?>(null) }
    if (now != null && last !== now) last = now
    val panel = last ?: return
    val state = remember(panel) { MutableTransitionState(false) }
    state.targetState = now === panel
    if (now == null && state.isIdle && !state.currentState) { last = null; return }
    BackHandler(now != null) { panel.dismiss() }
    val colors = MaterialTheme.colorScheme
    val live = now != null
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(state, enter = fadeIn(tween(220)), exit = fadeOut(tween(200))) {
            Box(Modifier.fillMaxSize().background(Shade.copy(alpha = 0.26f)).then(if (live) Modifier.clickable(remember { MutableInteractionSource() }, null, onClickLabel = "关闭", onClick = panel.dismiss) else Modifier))
        }
        AnimatedVisibility(
            state, Modifier.align(if (panel.centered) Alignment.Center else Alignment.BottomCenter),
            enter = if (panel.centered) scaleIn(spring(0.8f, 500f), 0.92f) + fadeIn(tween(160)) else slideInVertically(Rise) { it } + fadeIn(tween(160)),
            exit = if (panel.centered) scaleOut(tween(150), 0.95f) + fadeOut(tween(150)) else slideOutVertically(tween(230)) { it } + fadeOut(tween(230)),
        ) {
            val shape = RoundedCornerShape(PanelCorner)
            Column(
                Modifier.safeDrawingPadding().padding(if (panel.centered) 24.dp else 10.dp).widthIn(max = if (panel.centered) 420.dp else 620.dp).fillMaxWidth()
                    .shadow(16.dp, shape, clip = false, ambientColor = Shade, spotColor = Shade)
                    .liquidGlass(backdrop, PanelCorner, panel = true).clip(shape)
                    .clickable(remember { MutableInteractionSource() }, null, enabled = live) {}.semantics { paneTitle = panel.title }
                    .verticalScroll(rememberScrollState()).padding(top = 22.dp, bottom = if (panel.centered) 24.dp else 14.dp),
            ) {
                Text(panel.title, Modifier.padding(horizontal = 24.dp).padding(bottom = 8.dp), fontSize = 28.sp, lineHeight = 34.sp, fontFamily = Headline, color = colors.onSurface)
                panel.content(this)
            }
        }
    }
}

private val PanelCorner = 30.dp
private val Rise = spring(0.86f, 420f, IntOffset(1, 1))
