package dev.caraalink.ui

import android.app.Activity
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

class MenuItem(val label: String, @DrawableRes val icon: Int)

/**
 * 应用的外框：可以左右滑动的主页面和浮在上面的菜单。
 * [sub] 不为 null 时在上面推入一个子页面，菜单收起。
 */
@Composable
fun <T : Any> GlassScaffold(items: List<MenuItem>, pager: PagerState, sub: T?, subPage: @Composable (T) -> Unit, page: @Composable (Int) -> Unit) {
    val backdrop = rememberBackdrop()
    val overlays = remember { Overlays() }
    StatusIcons(light = isSystemInDarkTheme() || sub == null && pager.targetPage == 0 && backdrop.nightTop)
    CompositionLocalProvider(LocalBackdrop provides backdrop, LocalOverlays provides overlays) {
        MovesUnderGlass(pager) { pager.currentPageOffsetFraction }
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().recordFor(backdrop).background(MaterialTheme.colorScheme.background)
                // 面板打开时，读屏软件不应读到后面的页面。
                .then(if (overlays.shown != null) Modifier.clearAndSetSemantics {} else Modifier)) {
                AnimatedContent(sub, Modifier.fillMaxSize(), label = "sub", transitionSpec = {
                    // 进子页面从右边推入，返回时原路退回。
                    if (targetState != null) (slideInHorizontally(Push) { it } + fadeIn()) togetherWith (slideOutHorizontally(Push) { -it / 4 } + fadeOut())
                    else (slideInHorizontally(Push) { -it / 4 } + fadeIn()) togetherWith (slideOutHorizontally(Push) { it } + fadeOut())
                }) { shown ->
                    if (shown != null) subPage(shown)
                    else HorizontalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = 1) { page(it) }
                }
            }
            AnimatedVisibility(sub == null && overlays.shown == null, Modifier.align(Alignment.BottomCenter), enter = slideInVertically { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut()) {
                GlassMenu(items, pager)
            }
            OverlayHost(overlays, backdrop)
            // 有菜单时停在菜单上方。
            val lift by animateDpAsState(if (sub == null && overlays.shown == null) 80.dp else 8.dp, label = "lift")
            TipHost(backdrop, Modifier.align(Alignment.BottomCenter).padding(bottom = lift))
        }
    }
}

/** 状态栏上的时间和电量用白字还是黑字。 */
@Composable
private fun StatusIcons(light: Boolean) {
    val view = LocalView.current
    LaunchedEffect(light) {
        val window = (view.context as? Activity)?.window ?: return@LaunchedEffect
        WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !light
    }
}

/**
 * 悬浮在底部的液态玻璃菜单。选中项下面有一滴玻璃，位置始终与 [pager] 一致：
 * 滑动页面、点菜单、按住菜单左右拖，页面和玻璃滴都一起动。
 */
@Composable
fun GlassMenu(items: List<MenuItem>, pager: PagerState, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var held by remember { mutableStateOf(false) }
    val press = remember { MutableInteractionSource() }
    val pressed by press.collectIsPressedAsState()
    val at = { (pager.currentPage + pager.currentPageOffsetFraction).coerceIn(0f, items.lastIndex.toFloat()) }

    BoxWithConstraints(
        modifier.navigationBarsPadding().padding(bottom = 14.dp).width(300.dp).height(66.dp)
            .shadow(10.dp, CircleShape, clip = false, ambientColor = Shade, spotColor = Shade)
            .liquidGlass(LocalBackdrop.current).padding(5.dp),
    ) {
        val each = maxWidth / items.size
        val step = constraints.maxWidth.toFloat() / items.size
        val settle = {
            held = false
            scope.launch { pager.animateScrollToPage(pager.currentPage, animationSpec = Glide) }
            Unit
        }
        Row(
            Modifier.fillMaxSize().selectableGroup().pointerInput(pager, step) {
                detectHorizontalDragGestures(onDragStart = { held = true }, onDragEnd = settle, onDragCancel = settle) { change, by ->
                    change.consume()
                    pager.dispatchRawDelta(by / step * pager.layoutInfo.pageSize)
                }
            },
        ) {
            items.forEachIndexed { i, item ->
                // 玻璃滴经过时图标和文字跟着变色。
                val color = lerp(colors.onSurface.copy(alpha = 0.95f), colors.primary, (1f - abs(at() - i)).coerceIn(0f, 1f))
                Column(
                    Modifier.width(each).fillMaxHeight().selectable(
                        selected = i == pager.targetPage, role = Role.Tab, indication = null,
                        interactionSource = press,
                    ) { scope.launch { pager.animateScrollToPage(i, animationSpec = Glide) } },
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(painterResource(item.icon), null, Modifier.size(24.dp), tint = color)
                    Text(item.label, Modifier.padding(top = 1.dp), fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold, color = color)
                }
            }
        }
        Drop(each, step, at, held || pressed)
    }
}

/** 选中项的玻璃滴。走到两项中间时拉长，停下后复原；按住时略微鼓起。 */
@Composable
private fun Drop(width: Dp, step: Float, at: () -> Float, held: Boolean) {
    val colors = MaterialTheme.colorScheme
    val swell by animateFloatAsState(if (held) 1.06f else 1f, spring(0.6f, 500f), label = "swell")
    Box(
        Modifier.offset { IntOffset((at() * step).roundToInt(), 0) }.width(width).fillMaxHeight()
            .graphicsLayer {
                val stretch = abs(at() - at().roundToInt()) * 0.32f
                scaleX = swell + stretch
                scaleY = swell - stretch * 0.5f
            }
            .glass(40.dp, colors.primary.copy(alpha = 0.13f)),
    )
}

private val Glide = spring<Float>(dampingRatio = 0.82f, stiffness = 380f)
private val Push = spring<IntOffset>(dampingRatio = 1f, stiffness = 420f, visibilityThreshold = IntOffset(1, 1))
internal val Shade = Color(0xFF0A1F4D)
