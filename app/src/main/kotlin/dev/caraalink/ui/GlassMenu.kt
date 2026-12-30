package dev.caraalink.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

class MenuItem(val label: String, @DrawableRes val icon: Int)

/** 应用的外框：柔光底、当前页和浮在上面的菜单。[selected] 为 null 时是子页面，不显示菜单。 */
@Composable
fun GlassScaffold(items: List<MenuItem>, selected: Int?, onPick: (Int) -> Unit, content: @Composable () -> Unit) {
    val backdrop = rememberBackdrop()
    CompositionLocalProvider(LocalBackdrop provides backdrop) {
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().recordFor(backdrop).frost()) { content() }
            if (selected != null) GlassMenu(items, selected, Modifier.align(Alignment.BottomCenter), onPick)
        }
    }
}

/**
 * 悬浮在底部的液态玻璃菜单。选中项下面有一滴玻璃，切换时弹着滑过去；
 * 也可以按住左右拖，松手停在最近的一项。
 */
@Composable
fun GlassMenu(items: List<MenuItem>, selected: Int, modifier: Modifier = Modifier, onPick: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val pick by rememberUpdatedState(onPick)
    val at = remember { Animatable(selected.toFloat()) }
    var held by remember { mutableStateOf(false) }
    LaunchedEffect(selected) { if (!held) at.animateTo(selected.toFloat(), Bounce) }

    BoxWithConstraints(
        modifier.navigationBarsPadding().padding(bottom = 14.dp).width(300.dp).height(66.dp)
            .shadow(14.dp, CircleShape, clip = false, ambientColor = Shade, spotColor = Shade)
            .liquidGlass(LocalBackdrop.current).padding(5.dp),
    ) {
        val each = maxWidth / items.size
        val step = constraints.maxWidth.toFloat() / items.size
        val settle = {
            val target = at.value.roundToInt().coerceIn(items.indices)
            held = false
            pick(target)
            scope.launch { at.animateTo(target.toFloat(), Bounce) }
            Unit
        }
        Row(
            Modifier.fillMaxSize().selectableGroup().pointerInput(items.size, step) {
                detectHorizontalDragGestures(onDragStart = { held = true }, onDragEnd = settle, onDragCancel = settle) { change, by ->
                    change.consume()
                    scope.launch { at.snapTo((at.value + by / step).coerceIn(0f, items.lastIndex.toFloat())) }
                }
            },
        ) {
            items.forEachIndexed { i, item ->
                // 玻璃滴经过时图标和文字跟着变色。
                val near = (1f - abs(at.value - i)).coerceIn(0f, 1f)
                val color = lerp(colors.onSurface.copy(alpha = 0.78f), colors.primary, near)
                Column(
                    Modifier.width(each).fillMaxHeight().selectable(
                        selected = i == selected, role = Role.Tab, indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                    ) { onPick(i) },
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(painterResource(item.icon), null, Modifier.size(24.dp), tint = color)
                    Text(item.label, Modifier.padding(top = 1.dp), fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold, color = color)
                }
            }
        }
        Drop(each, step, at, held)
    }
}

/** 选中项的玻璃滴。移动得越快拉得越长，按住时略微鼓起。 */
@Composable
private fun Drop(width: Dp, step: Float, at: Animatable<Float, *>, held: Boolean) {
    val swell = remember { Animatable(1f) }
    LaunchedEffect(held) { swell.animateTo(if (held) 1.06f else 1f, spring(0.6f, 500f)) }
    Box(
        Modifier.offset { IntOffset((at.value * step).roundToInt(), 0) }.width(width).fillMaxHeight()
            .graphicsLayer {
                val stretch = (abs(at.velocity as Float) * 0.018f).coerceAtMost(0.16f)
                scaleX = swell.value + stretch
                scaleY = swell.value - stretch * 0.6f
            }
            .glass(40.dp, Tile.Blue.copy(alpha = 0.22f)),
    )
}

private val Bounce = spring<Float>(dampingRatio = 0.66f, stiffness = 420f)
private val Shade = Color(0xFF0A1F4D)
