package dev.caraalink.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.caraalink.ui.theme.Night
import dev.caraalink.ui.theme.Numbers
import dev.caraalink.video.ScaleMode

/**
 * 首页的插画：一条路从手机通到车机，中间四段车道线就是连接进度。
 * [step] 段已经亮着；[working] 时下一段在闪。
 */
@Composable
fun RoadArt(step: Int, working: Boolean, problem: Boolean, dark: Boolean, modifier: Modifier = Modifier) {
    val blink = if (working && step < HomeUi.STEPS) rememberInfiniteTransition(label = "road")
        .animateFloat(0.15f, 1f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "blink") else null
    // 刚连通的那一下，一道光从手机沿路滑到车机，再扫过车机屏幕；只放一次。
    val shine = remember { Animatable(1f) }
    var before by remember { mutableIntStateOf(step) }
    LaunchedEffect(step) {
        val arrived = step == HomeUi.STEPS && before < step
        before = step
        if (arrived) { shine.snapTo(0f); shine.animateTo(1f, tween(1500, easing = LinearEasing)) } else shine.snapTo(1f)
    }
    Canvas(modifier) {
        val w = size.width; val h = size.height
        val road = Path().apply {
            moveTo(-w * 0.05f, h * 0.94f)
            cubicTo(w * 0.34f, h * 1.02f, w * 0.40f, h * 0.60f, w * 0.52f, h * 0.52f)
            cubicTo(w * 0.66f, h * 0.42f, w * 0.80f, h * 0.60f, w * 1.06f, h * 0.18f)
        }
        val asphalt = if (dark) Night.DeepRoad else Night.Road
        drawPath(road, Night.Line.copy(alpha = 0.55f), style = Stroke(62.dp.toPx()))
        drawPath(road, asphalt, style = Stroke(58.dp.toPx()))
        val lane = PathMeasure().apply { setPath(road, false) }
        // 路面中线在两台设备之间的一段分成四格。
        val from = lane.length * 0.27f; val to = lane.length * 0.595f
        val each = (to - from) / HomeUi.STEPS
        repeat(HomeUi.STEPS) { i ->
            val dash = Path().also { lane.getSegment(from + each * i, from + each * (i + 0.62f), it, true) }
            val lit = i < step
            val color = when {
                problem && i == 0 -> Night.Warn
                lit -> Night.Lamp
                i == step && blink != null -> Night.Lamp.copy(alpha = blink.value)
                else -> Night.Line
            }
            if (lit) drawPath(dash, Night.Lamp.copy(alpha = 0.18f), style = Stroke(15.dp.toPx(), cap = StrokeCap.Round))
            drawPath(dash, color, style = Stroke(5.dp.toPx()))
        }
        val s = shine.value
        if (s < 1f) {
            // 前六成时间在路上走，中间亮、两头渐隐。
            val middle = lane.length * (0.12f + 0.54f * FastOutSlowInEasing.transform((s / 0.6f).coerceAtMost(1f)))
            val half = lane.length * 0.13f
            val fade = 1f - ((s - 0.5f) / 0.12f).coerceIn(0f, 1f)
            val piece = Path().also { lane.getSegment(middle - half, middle + half, it, true) }
            fun light(color: Color, strength: Float) = Brush.radialGradient(0f to color.copy(alpha = strength * fade), 0.5f to color.copy(alpha = strength * 0.42f * fade), 1f to color.copy(alpha = 0f), center = lane.getPosition(middle), radius = half)
            drawPath(piece, light(Color.White, 0.5f), style = Stroke(57.dp.toPx()))
            drawPath(piece, light(Night.Lamp, 0.9f), style = Stroke(9.dp.toPx()))
        }
        phone(Offset(w * 0.065f, h * 0.10f), Size(66.dp.toPx(), 124.dp.toPx()))
        headUnit(Offset(w * 0.935f - 134.dp.toPx(), h * 0.10f), Size(134.dp.toPx(), 82.dp.toPx()), step == HomeUi.STEPS, if (step == HomeUi.STEPS) ((s - 0.48f) / 0.52f).coerceIn(0f, 1f) else 1f)
    }
}

private fun DrawScope.phone(at: Offset, s: Size) {
    val r = CornerRadius(13.dp.toPx())
    drawRoundRect(Color(0xFFF5F3EC), at, s, r)
    val inset = 4.dp.toPx()
    val screen = Rect(at.x + inset, at.y + inset, at.x + s.width - inset, at.y + s.height - inset)
    map(screen, 9.dp.toPx())
    drawRoundRect(Color(0xFF111B33), Offset(at.x + s.width / 2 - 9.dp.toPx(), at.y + 8.dp.toPx()), Size(18.dp.toPx(), 4.dp.toPx()), CornerRadius(2.dp.toPx()))
}

private fun DrawScope.headUnit(at: Offset, s: Size, on: Boolean, sweep: Float) {
    // 屏幕下面一排按键，中间是旋钮。
    val bar = 20.dp.toPx()
    drawRoundRect(Color(0xFFD9D5C7), at, Size(s.width, s.height + bar), CornerRadius(11.dp.toPx()))
    val inset = 5.dp.toPx()
    val screen = Rect(at.x + inset, at.y + inset, at.x + s.width - inset, at.y + s.height)
    if (on) map(screen, 7.dp.toPx()) else {
        drawRoundRect(Color(0xFF1A2440), screen.topLeft, screen.size, CornerRadius(7.dp.toPx()))
        drawLine(Color(0xFF2B3A63), Offset(screen.left + screen.width * 0.58f, screen.bottom), Offset(screen.left + screen.width * 0.86f, screen.top), 9.dp.toPx())
    }
    if (sweep > 0f && sweep < 1f) clipPath(Path().apply { addRoundRect(RoundRect(screen, CornerRadius(7.dp.toPx()))) }) {
        val x = screen.left + screen.width * (sweep * 1.7f - 0.35f)
        val half = screen.width * 0.24f
        drawRect(Brush.linearGradient(listOf(Color.Transparent, Color.White.copy(alpha = 0.85f), Color.Transparent), Offset(x - half, screen.top), Offset(x + half, screen.top + half * 0.6f)), screen.topLeft, screen.size)
    }
    val y = at.y + s.height + bar / 2
    drawCircle(Night.Road, 6.5.dp.toPx(), Offset(at.x + s.width / 2, y))
    drawLine(Night.Lamp, Offset(at.x + s.width / 2, y - 5.dp.toPx()), Offset(at.x + s.width / 2, y - 1.dp.toPx()), 1.6.dp.toPx())
    for (x in listOf(0.14f, 0.28f, 0.72f, 0.86f)) drawLine(Color(0xFF8A8673), Offset(at.x + s.width * x - 5.dp.toPx(), y), Offset(at.x + s.width * x + 5.dp.toPx(), y), 3.dp.toPx(), StrokeCap.Round)
}

/** 屏幕里的一小块地图：绿地、河、路和当前位置。 */
private fun DrawScope.map(r: Rect, corner: Float) {
    val clip = Path().apply { addRoundRect(RoundRect(r, CornerRadius(corner))) }
    fun p(x: Float, y: Float) = Offset(r.left + r.width * x, r.top + r.height * y)
    clipPath(clip) {
        drawRect(Color(0xFFE7E1CF), r.topLeft, r.size)
        drawPath(Path().apply { val a = p(0f, 0f); val b = p(0.46f, 0f); val c = p(0.3f, 0.36f); val d = p(0f, 0.42f); moveTo(a.x, a.y); lineTo(b.x, b.y); lineTo(c.x, c.y); lineTo(d.x, d.y); close() }, Color(0xFFA9CBA0))
        val t = minOf(r.width, r.height)
        drawPath(Path().apply { val a = p(1.05f, 0.34f); val b = p(0.7f, 0.5f); val c = p(0.92f, 0.8f); val d = p(0.6f, 1.05f); moveTo(a.x, a.y); cubicTo(b.x, b.y, c.x, c.y, d.x, d.y) }, Color(0xFF8DBBDD), style = Stroke(t * 0.17f))
        drawLine(Color.White, p(0f, 0.62f), p(1f, 0.24f), t * 0.08f)
        val route = Path().apply { val a = p(0.34f, 1.05f); val b = p(0.42f, 0.47f); val c = p(0.78f, -0.05f); moveTo(a.x, a.y); lineTo(b.x, b.y); lineTo(c.x, c.y) }
        drawPath(route, Color.White, style = Stroke(t * 0.15f, join = StrokeJoin.Round))
        drawPath(route, Color(0xFF2A63E0), style = Stroke(t * 0.09f, join = StrokeJoin.Round))
        val me = p(0.39f, 0.7f)
        drawCircle(Color.White, t * 0.12f, me); drawCircle(Color(0xFFE8542F), t * 0.08f, me)
    }
}

/** “关于”页的路牌：两根柱子撑着一块蓝牌，写着应用名和版本号。 */
@Composable
fun RoadSign(name: String, version: String, modifier: Modifier = Modifier) = Column(modifier.fillMaxWidth()) {
    Row(
        Modifier.fillMaxWidth().background(Night.Sky, RoundedCornerShape(16.dp)).padding(6.dp).border(2.5.dp, Color.White, RoundedCornerShape(11.dp)).padding(start = 20.dp, end = 22.dp, top = 12.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, fontSize = 25.sp, fontFamily = Numbers, color = Color.White)
            Text(version, fontSize = 88.sp, lineHeight = 88.sp, fontFamily = Numbers, color = Color.White)
        }
        // 路牌上的“前方直行，右侧汇入”。
        Canvas(Modifier.size(58.dp, 104.dp)) {
            val line = Stroke(9.dp.toPx(), join = StrokeJoin.Miter)
            val x = size.width * 0.36f
            drawPath(Path().apply { moveTo(x, size.height); lineTo(x, size.height * 0.16f) }, Color.White, style = line)
            drawPath(Path().apply { moveTo(size.width, size.height); lineTo(size.width, size.height * 0.80f); lineTo(x, size.height * 0.56f) }, Color.White, style = line)
            drawPath(Path().apply { moveTo(x, 0f); lineTo(x + size.width * 0.34f, size.height * 0.22f); lineTo(x - size.width * 0.34f, size.height * 0.22f); close() }, Color.White)
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 58.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        repeat(2) { Box(Modifier.size(9.dp, 30.dp).background(Color(0xFFA9A797))) }
    }
    Box(Modifier.fillMaxWidth().height(2.dp).background(Color(0xFFA9A797)))
}

/** 画面比例的三种示意：外框是车机屏幕，里面是手机车联的画面。 */
@Composable
fun ScaleArt(mode: ScaleMode, color: Color) = Canvas(Modifier.size(54.dp, 26.dp)) {
    val line = 1.6.dp.toPx()
    val frame = Path().apply { addRoundRect(RoundRect(0f, 0f, size.width, size.height, CornerRadius(4.dp.toPx()))) }
    clipPath(frame) {
        val circle = size.height * 0.30f
        when (mode) {
            ScaleMode.FIT -> {
                drawRect(color.copy(alpha = 0.28f), Offset(size.width * 0.2f, 0f), Size(size.width * 0.6f, size.height))
                drawCircle(color, circle, center, style = Stroke(line))
            }
            ScaleMode.FILL -> {
                drawRect(color.copy(alpha = 0.28f))
                drawCircle(color, circle * 1.75f, center, style = Stroke(line))
            }
            else -> {
                drawRect(color.copy(alpha = 0.28f))
                drawOval(color, Offset(center.x - circle * 1.9f, center.y - circle), Size(circle * 3.8f, circle * 2), style = Stroke(line))
            }
        }
    }
    drawPath(frame, color, style = Stroke(line))
}
