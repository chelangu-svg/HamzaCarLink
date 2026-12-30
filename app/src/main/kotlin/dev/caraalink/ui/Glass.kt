/*
 * 液态玻璃的画法和镜片着色器移植自 HamzaLink（https://github.com/chelangu-svg/HamzaLink，Apache-2.0），用 Compose 重写。
 */
package dev.caraalink.ui

import android.graphics.BlurMaskFilter
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.PaintingStyle
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 玻璃背后的画面。 */
class Backdrop(internal val layer: GraphicsLayer) {
    /** 读取各处滚动位置的函数。滚动只移动图层、不触发重画，所以玻璃要在绘制时逐个读一遍来订阅。 */
    internal val movements = mutableStateListOf<() -> Any?>()
}

/** 内容按 [position] 移动时，让浮在上面的玻璃跟着重画。 */
@Composable
fun MovesUnderGlass(key: Any, position: () -> Any?) {
    val backdrop = LocalBackdrop.current ?: return
    DisposableEffect(backdrop, key) {
        backdrop.movements += position
        onDispose { backdrop.movements -= position }
    }
}

val LocalBackdrop = compositionLocalOf<Backdrop?> { null }

@Composable
fun rememberBackdrop(): Backdrop {
    val layer = rememberGraphicsLayer()
    return remember(layer) { Backdrop(layer) }
}

/** 把这里的内容同时录下来，供浮在上面的玻璃折射。 */
fun Modifier.recordFor(backdrop: Backdrop) = drawWithContent {
    if (drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
        backdrop.layer.record { this@drawWithContent.drawContent() }
        drawLayer(backdrop.layer)
    } else {
        drawContent()
    }
}

private class Light(val x: Float, val y: Float, val radius: Float, val color: Color)

private val LightSpots = listOf(
    Light(0.05f, 0.06f, 0.52f, Color(0xFF7DB2FF)), Light(0.98f, 0.24f, 0.48f, Color(0xFFABA6FF)),
    Light(0.66f, 1.00f, 0.52f, Color(0xFF8FDDF0)), Light(0.06f, 0.92f, 0.42f, Color(0xFFF3CBE4)),
)
private val DarkSpots = listOf(
    Light(0.05f, 0.04f, 0.52f, Color(0xB02458C8)), Light(1.00f, 0.30f, 0.46f, Color(0x99432FA8)),
    Light(0.70f, 1.00f, 0.50f, Color(0x99106C94)), Light(0.04f, 0.90f, 0.40f, Color(0x80622C78)),
)

/** 整个应用的底：深蓝调渐变加几团柔光。卡片半透明叠在上面，不需要实时模糊。 */
fun Modifier.frost() = composed {
    val dark = isSystemInDarkTheme()
    drawWithCache {
        val base = if (dark) Brush.linearGradient(listOf(Color(0xFF0A1838), Color(0xFF040A18)), Offset.Zero, Offset(size.width * 0.3f, size.height))
        else Brush.linearGradient(listOf(Color(0xFFB7CFFB), Color(0xFFE2EAFC)), Offset.Zero, Offset(size.width * 0.3f, size.height))
        val glows = (if (dark) DarkSpots else LightSpots).map { l ->
            fun a(f: Float) = l.color.copy(alpha = l.color.alpha * f)
            Brush.radialGradient(0f to a(1f), 0.35f to a(0.72f), 0.7f to a(0.26f), 1f to a(0f),
                center = Offset(size.width * l.x, size.height * l.y), radius = maxOf(size.maxDimension * l.radius, 1f))
        }
        onDrawBehind { drawRect(base); glows.forEach { drawRect(it) } }
    }
}

/** 静态玻璃片：半透明底色，边缘内侧聚光，左上进光、右下出光处各有一道高光。 */
private class Pane(scope: CacheDrawScope, private val radius: Float, tint: Color, dark: Boolean) {
    private val size = scope.size
    private val rim = with(scope) { 1.1.dp.toPx() }
    val path = Path().apply { addRoundRect(RoundRect(0f, 0f, this@Pane.size.width, this@Pane.size.height, CornerRadius(radius))) }
    private val fill = Brush.verticalGradient(0f to tint.lighter(1.3f), 0.55f to tint, 1f to tint.lighter(1.12f))
    private val edge = if (dark) diagonal(0.62f, 0.10f, 0.42f) else diagonal(1f, 0.45f, 0.94f)
    private val glow = Paint().apply {
        style = PaintingStyle.Stroke
        strokeWidth = with(scope) { 5.dp.toPx() }
        (if (dark) diagonal(0.24f, 0.03f, 0.16f) else diagonal(0.72f, 0.18f, 0.55f)).applyTo(size, this, 1f)
        asFrameworkPaint().maskFilter = BlurMaskFilter(with(scope) { 4.dp.toPx() }, BlurMaskFilter.Blur.NORMAL)
    }

    private fun diagonal(start: Float, middle: Float, end: Float) = Brush.linearGradient(
        0f to Color.White.copy(alpha = start), 0.35f to Color.White.copy(alpha = middle),
        0.65f to Color.White.copy(alpha = middle), 1f to Color.White.copy(alpha = end),
        start = Offset.Zero, end = Offset(size.width, size.height),
    )

    fun draw(on: DrawScope) = with(on) {
        drawPath(path, fill)
        clipPath(path) { drawIntoCanvas { it.drawPath(path, glow) } }
        drawRoundRect(edge, Offset(rim / 2, rim / 2), Size(this@Pane.size.width - rim, this@Pane.size.height - rim),
            CornerRadius(radius - rim / 2), style = Stroke(rim))
    }
}

private fun Color.lighter(f: Float) = copy(alpha = (alpha * f).coerceAtMost(1f))

private fun CacheDrawScope.pane(radius: Dp, tint: Color, dark: Boolean): DrawResult {
    val pane = Pane(this, minOf(radius.toPx(), size.minDimension / 2), tint, dark)
    return onDrawBehind { pane.draw(this) }
}

/** 卡片用的玻璃。[tint] 不给时用默认的通透底色。 */
fun Modifier.glass(radius: Dp, tint: Color? = null) = composed {
    val dark = isSystemInDarkTheme()
    val color = tint ?: if (dark) Color(0x2E7FA4F0) else Color(0x80FFFFFF)
    // 深色实底上的白色聚光要收敛，否则边缘发灰。
    val deep = dark || color.alpha > 0.5f && color.luminance() < 0.3f
    drawWithCache { pane(radius, color, deep) }
}

/**
 * 浮在内容上的胶囊玻璃：能看到 [backdrop] 被模糊（Android 12+）并在边缘像镜片一样弯折（Android 13+）。
 * 旧系统没有这些能力，改用接近不透明的玻璃。
 */
fun Modifier.liquidGlass(backdrop: Backdrop?) = composed {
    val dark = isSystemInDarkTheme()
    val lens = rememberGraphicsLayer()
    var at by remember { mutableStateOf(Offset.Zero) }
    onGloballyPositioned { at = it.positionInRoot() }.drawWithCache {
        val radius = size.minDimension / 2
        val clear = Pane(this, radius, if (dark) Color(0x4D1B3266) else Color(0x73FFFFFF), dark)
        val solid = Pane(this, radius, if (dark) Color(0xF2152547) else Color(0xEBFFFFFF), dark)
        if (Build.VERSION.SDK_INT >= 31 && !size.isEmpty()) lens.renderEffect = lensEffect(size, density).asComposeRenderEffect()
        onDrawBehind {
            if (backdrop != null && Build.VERSION.SDK_INT >= 31 && drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                backdrop.movements.forEach { it() }
                lens.record { translate(-at.x, -at.y) { drawLayer(backdrop.layer) } }
                clipPath(clear.path) { drawLayer(lens) }
                clear.draw(this)
            } else {
                solid.draw(this)
            }
        }
    }
}

@RequiresApi(31)
private fun lensEffect(size: Size, density: Float): RenderEffect {
    val blur = RenderEffect.createBlurEffect(9f * density, 9f * density, Shader.TileMode.CLAMP)
    if (Build.VERSION.SDK_INT < 33) return blur
    // 个别显卡驱动可能不认这段着色器，那就只留模糊，不能因此崩溃。
    return runCatching {
        val shader = RuntimeShader(LENS).apply {
            setFloatUniform("size", size.width, size.height)
            setFloatUniform("edge", 20f * density)
            setFloatUniform("power", 26f * density)
        }
        RenderEffect.createChainEffect(RenderEffect.createRuntimeShaderEffect(shader, "content"), blur)
    }.getOrDefault(blur)
}

/** 靠近胶囊边缘时把背后的画面向内弯折，并带一点色散。 */
internal const val LENS = """
    uniform shader content;
    uniform float2 size;
    uniform float edge;
    uniform float power;
    float sd(float2 p) {
        float r = min(size.x, size.y) * 0.5;
        float2 q = abs(p - size * 0.5) - size * 0.5 + r;
        return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r;
    }
    half4 main(float2 p) {
        float t = clamp(1.0 + sd(p) / edge, 0.0, 1.0);
        float2 n = float2(sd(p + float2(1.0, 0.0)) - sd(p - float2(1.0, 0.0)), sd(p + float2(0.0, 1.0)) - sd(p - float2(0.0, 1.0)));
        n = n / max(length(n), 0.001);
        float2 shift = n * t * t * power;
        half4 c = content.eval(p - shift);
        c.r = content.eval(p - shift * 1.12).r;
        c.b = content.eval(p - shift * 0.88).b;
        half grey = dot(c.rgb, half3(0.30, 0.59, 0.11));
        c.rgb = clamp(mix(half3(grey), c.rgb, 1.4), half3(0.0), half3(1.0));
        return c;
    }
"""
