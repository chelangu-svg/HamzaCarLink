package dev.caraalink.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * 本机显示画面上的退出按钮和提示。画面由系统直接显示，取不到背后的内容，所以这颗玻璃只透不折射。
 * 几秒没碰屏幕就淡出，淡出后不挡画面上的操作；再碰一下（[touches] 变化）重新出现。
 */
@Composable
fun PreviewControls(touches: Int, onExit: () -> Unit) = Box(Modifier.fillMaxSize()) {
    var shown by remember { mutableStateOf(true) }
    LaunchedEffect(touches) { shown = true; delay(3500); shown = false }
    val alpha by animateFloatAsState(if (shown) 1f else 0f, tween(if (shown) 160 else 420), label = "exit")
    if (alpha > 0.02f) {
        val press = remember { MutableInteractionSource() }
        Box(
            Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(14.dp).graphicsLayer { this.alpha = alpha }.size(48.dp).swellOnPress(press)
                .shadow(8.dp, CircleShape, clip = false).glass(24.dp, Color(0x66101B36))
                .clip(CircleShape).clickable(press, null, role = Role.Button, onClick = onExit).semantics { contentDescription = "退出预览" },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(15.dp)) {
                val w = 2.6.dp.toPx()
                drawLine(Color.White, Offset.Zero, Offset(size.width, size.height), w, StrokeCap.Round)
                drawLine(Color.White, Offset(size.width, 0f), Offset(0f, size.height), w, StrokeCap.Round)
            }
        }
    }
    TipHost(null, Modifier.align(Alignment.BottomCenter))
}
