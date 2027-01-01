package dev.caraalink.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import dev.caraalink.carplay.CarPlayOutput
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionSnapshot
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.root.CarAppType
import dev.caraalink.root.CarHomeApps
import dev.caraalink.settings.AppSettings
import dev.caraalink.ui.theme.Headline
import io.github.hypercar.carplay.CarPlayControl
import dev.caraalink.ui.theme.Night
import java.text.Collator
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 保存要重启 CarWith，正在投屏时会把画面断掉。 */
internal fun busyCasting(s: ConnectionSnapshot) =
    s.sourceStatus != null || s.phase in setOf(ConnectionPhase.ATTACHED, ConnectionPhase.STREAMING, ConnectionPhase.RECONNECTING)

private suspend fun carPlayOn(c: Context): Boolean {
    val output = AppSettings.output(c)
    if (!output.isCarPlay || !CarPlayOutput.available) return false
    return withTimeoutOrNull(1000) { CarPlayControl.status(c, output == AppSettings.Output.CARPLAY_WIRED).first().active } == true
}

/** 保存途中离开页面也要做完并给出结果，所以不跟着界面取消。 */
private val saving = CoroutineScope(SupervisorJob() + Dispatchers.Main)

/**
 * 把应用加到 CarWith 的车机主页。上面是车机屏，选中的应用出现在里面；点一下应用就按判断出的类型加入，
 * 类型在它下面直接改。[casting] 为 true 时不能保存。
 */
@Composable
fun CarHomeAppsScreen(onBack: () -> Unit, casting: () -> Boolean = { busyCasting(ConnectionStateHolder.snapshot) }) {
    val c = LocalContext.current
    val focus = LocalFocusManager.current
    var apps by remember { mutableStateOf<List<CarHomeApps.App>?>(null) }
    var status by remember { mutableStateOf<CarHomeApps.Status?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val chosen = remember { mutableStateMapOf<String, CarAppType>() }
    var open by remember { mutableStateOf<String?>(null) }
    var search by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableStateOf(0) }

    var here by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { here = false } }

    LaunchedEffect(attempt) {
        problem = null
        val list = withContext(Dispatchers.IO) { CarHomeApps.installed(c) }
        withContext(Dispatchers.IO) { CarHomeApps.status(c) }.onSuccess { s ->
            val names = list.associateBy { it.pkg }
            chosen.clear()
            (s.apps - s.gone).forEach { (pkg, type) -> chosen[pkg] = if (CarAppType.parkedOnly(names[pkg]?.category ?: -1)) CarAppType.VIDEO else type }
            val order = Collator.getInstance(Locale.CHINA)
            apps = (list + (s.apps.keys - s.gone - names.keys).map { CarHomeApps.App(it, it, -1) })
                .sortedWith(compareBy<CarHomeApps.App> { it.pkg !in s.apps }.then { a, b -> order.compare(a.label, b.label) })
            status = s
        }.onFailure { problem = it.message }
    }

    val was = status
    val changed = was != null && (chosen.toMap() != was.apps || !was.active && chosen.isNotEmpty())
    fun save() {
        val before = was ?: return
        focus.clearFocus()
        busy = true
        val after = chosen.toMap()
        saving.launch {
            if (casting() || carPlayOn(c)) { failure = "CarWith 正在投屏，请先断开连接"; busy = false; return@launch }
            withContext(Dispatchers.IO) { CarHomeApps.save(c, before.apps, after) }.onSuccess { note ->
                Tips.show(note.ifEmpty { if (after.isEmpty()) "已还原，重新连接后生效" else "已保存，重新连接后生效" })
                if (here) onBack()
            }.onFailure { failure = it.message }
            busy = false
        }
    }

    val scroll = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    LazyPage("添加投屏应用", onBack, scroll, bar = {
        AnimatedVisibility(changed, enter = slideInVertically(spring(0.8f, 400f)) { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut()) {
            BigButton(if (busy) "正在保存" else if (chosen.isEmpty()) "保存并还原" else "保存", Modifier.padding(horizontal = 24.dp, vertical = 14.dp).shadow(10.dp, RoundedCornerShape(14.dp), ambientColor = Shade, spotColor = Shade), enabled = !busy, onClick = ::save)
        }
    }) {
        item("screen") {
            CarScreen(apps.orEmpty().filter { it.pkg in chosen }, chosen, when {
                problem != null -> "无法读取"
                was == null -> "正在读取"
                else -> "还没有添加应用"
            }) { pkg ->
                search = ""
                open = pkg
                scope.launch { scroll.animateScrollToItem(ROWS_ABOVE + apps.orEmpty().indexOfFirst { it.pkg == pkg }, -with(density) { 96.dp.roundToPx() }) }
            }
        }
        item("note") {
            Column {
                Appear(problem) {
                    Column {
                        Body(it)
                        BigButton("重试", Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) { attempt++ }
                    }
                }
                Appear(when {
                    was == null -> null
                    !was.cached -> "CarWith 还没有下载应用名单，请先联网打开一次 CarWith"
                    !was.active && was.apps.isNotEmpty() -> "CarWith 已恢复原来的名单，需要重新保存"
                    was.gone.isNotEmpty() -> "有 ${was.gone.size} 个已添加的应用被卸载，保存后清除"
                    else -> null
                }) { Body(it) }
                Body("保存时 CarWith 会重启，请停车后操作。卸载本应用前，请先移除全部应用并保存。")
            }
        }
        val list = apps ?: return@LazyPage
        item("search") {
            OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                placeholder = { Text("搜索应用") }, singleLine = true, shape = RoundedCornerShape(10.dp))
        }
        val found = list.filter { search.isBlank() || it.label.contains(search.trim(), true) || it.pkg.contains(search.trim(), true) }
        if (found.isEmpty()) item("none") { Body("没有找到“${search.trim()}”") }
        items(found, { it.pkg }) { app ->
            AppRow(app, chosen[app.pkg], open == app.pkg, !busy,
                onRow = {
                    if (app.pkg !in chosen) chosen[app.pkg] = CarAppType.guess(c.packageManager, app).also { open = app.pkg }
                    else open = if (open == app.pkg) null else app.pkg
                },
                onToggle = {
                    if (chosen.remove(app.pkg) == null) { chosen[app.pkg] = CarAppType.guess(c.packageManager, app); open = app.pkg } else if (open == app.pkg) open = null
                },
                onType = { chosen[app.pkg] = it })
        }
    }
    failure?.let { reason ->
        GlassSheet("没有保存", { failure = null }) {
            Text(reason, Modifier.padding(horizontal = 24.dp, vertical = 8.dp), fontSize = 16.sp, lineHeight = 24.sp, color = MaterialTheme.colorScheme.onSurface)
            BigButton("知道了", Modifier.padding(start = 24.dp, end = 24.dp, top = 14.dp, bottom = 8.dp)) { failure = null }
        }
    }
}

@Composable
private fun AppRow(app: CarHomeApps.App, type: CarAppType?, open: Boolean, enabled: Boolean, onRow: () -> Unit, onToggle: () -> Unit, onType: (CarAppType) -> Unit) = Column {
    val parked = CarAppType.parkedOnly(app.category)
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onRow).heightIn(min = 58.dp).padding(start = 24.dp, end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
            Text(app.label, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurface)
            Appear(type?.let { if (parked) "视频，仅停车时可用" else it.label }.takeIf { !open || parked }) {
                Text(it, Modifier.padding(top = 2.dp), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        AddMark(app.label, type != null, enabled, onToggle)
    }
    Reveal(open && type != null && !parked) {
        PickRow("类型", null, CarAppType.entries.map { Choice(it, it.label, it.note) }, type ?: CarAppType.OTHER, art = { t, color -> TypeArt(t, color) }) { if (enabled) onType(it) }
        Spacer(Modifier.height(8.dp))
    }
    RowDivider()
}

/** 没加入时是加号，加入后转成黄底的勾。 */
@Composable
private fun AddMark(name: String, on: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val turn by animateFloatAsState(if (on) 1f else 0f, spring(0.65f, 420f), label = "mark")
    Box(Modifier.size(48.dp).clip(CircleShape).clickable(enabled = enabled, role = Role.Checkbox, onClick = onClick).semantics { contentDescription = (if (on) "移除" else "添加") + name }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(28.dp).rotate(-90f * (1f - turn))) {
            val w = size.width
            val f = turn.coerceIn(0f, 1f)
            drawRoundRect(colors.tertiary.copy(alpha = f), cornerRadius = CornerRadius(w * 0.28f))
            drawRoundRect(colors.outline.copy(alpha = 1f - f), cornerRadius = CornerRadius(w * 0.28f), style = Stroke(1.6.dp.toPx()))
            val line = Stroke(2.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            if (f < 0.5f) {
                drawPath(Path().apply { moveTo(w * 0.28f, w / 2); lineTo(w * 0.72f, w / 2); moveTo(w / 2, w * 0.28f); lineTo(w / 2, w * 0.72f) }, colors.primary.copy(alpha = 1f - f * 2), style = line)
            } else {
                drawPath(Path().apply { moveTo(w * 0.27f, w * 0.52f); lineTo(w * 0.44f, w * 0.68f); lineTo(w * 0.74f, w * 0.34f) }, colors.onTertiary.copy(alpha = f * 2 - 1), style = line)
            }
        }
    }
}

/** 每种类型一个小图：路线、音符、播放键、四个方块。 */
@Composable
private fun TypeArt(type: CarAppType, color: Color) = Canvas(Modifier.size(34.dp, 30.dp)) {
    val w = size.width
    val h = size.height
    val line = Stroke(2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    when (type) {
        CarAppType.MAP -> {
            drawPath(Path().apply { moveTo(w * 0.16f, h * 0.92f); cubicTo(w * 0.75f, h * 0.9f, w * 0.1f, h * 0.45f, w * 0.64f, h * 0.48f) }, color, style = line)
            drawCircle(color, w * 0.17f, Offset(w * 0.72f, h * 0.26f), style = line)
            drawCircle(color, w * 0.05f, Offset(w * 0.72f, h * 0.26f))
        }
        CarAppType.MUSIC -> {
            drawPath(Path().apply { moveTo(w * 0.36f, h * 0.78f); lineTo(w * 0.36f, h * 0.18f); lineTo(w * 0.78f, h * 0.08f); lineTo(w * 0.78f, h * 0.68f) }, color, style = line)
            drawCircle(color, w * 0.11f, Offset(w * 0.26f, h * 0.79f))
            drawCircle(color, w * 0.11f, Offset(w * 0.68f, h * 0.69f))
        }
        CarAppType.VIDEO -> {
            drawRoundRect(color, Offset(w * 0.06f, h * 0.12f), Size(w * 0.88f, h * 0.76f), CornerRadius(5.dp.toPx()), line)
            drawPath(Path().apply { moveTo(w * 0.41f, h * 0.33f); lineTo(w * 0.64f, h * 0.5f); lineTo(w * 0.41f, h * 0.67f); close() }, color)
        }
        CarAppType.OTHER -> {
            val side = h * 0.34f
            for (x in 0..1) for (y in 0..1) drawRoundRect(color, Offset(w / 2 - side - 2.dp.toPx() + x * (side + 4.dp.toPx()), h * 0.12f + y * (side + 4.dp.toPx())), Size(side, side), CornerRadius(3.dp.toPx()), if (x + y == 2) androidx.compose.ui.graphics.drawscope.Fill else Stroke(2.dp.toPx()))
        }
    }
}

/** 车机屏：已选的应用图标排在里面，点图标就去改它的类型。 */
@Composable
private fun CarScreen(shown: List<CarHomeApps.App>, types: Map<String, CarAppType>, empty: String, onPick: (String) -> Unit) {
    Column(Modifier.padding(horizontal = 24.dp, vertical = 16.dp).fillMaxWidth().background(Color(0xFFD9D6C9), RoundedCornerShape(20.dp)).padding(start = 9.dp, end = 9.dp, top = 9.dp)) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp)).background(Night.Sky).heightIn(min = 168.dp).padding(horizontal = 8.dp, vertical = 14.dp).smoothHeight(), verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
            if (shown.isEmpty()) Text(empty, Modifier.fillMaxWidth(), fontSize = 20.sp, fontFamily = Headline, textAlign = TextAlign.Center, color = Color.White.copy(alpha = 0.6f))
            shown.chunked(COLUMNS).forEach { row ->
                Row(Modifier.fillMaxWidth()) {
                    row.forEach { app -> key(app.pkg) { CarIcon(app, types[app.pkg] == CarAppType.VIDEO, Modifier.weight(1f)) { onPick(app.pkg) } } }
                    repeat(COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        // 车机面板上的按键和旋钮，和首页那台是同一个。
        Row(Modifier.fillMaxWidth().height(24.dp), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
            repeat(5) { i ->
                if (i == 2) Box(Modifier.size(14.dp).background(Night.Sky, CircleShape), contentAlignment = Alignment.TopCenter) { Box(Modifier.padding(top = 2.dp).size(2.dp, 4.dp).background(MaterialTheme.colorScheme.tertiary)) }
                else Box(Modifier.size(18.dp, 4.dp).background(Color(0xFF8E8B7C), CircleShape))
            }
        }
    }
}

private const val COLUMNS = 4

/** 应用列表前面的几项：标题、车机屏、说明、搜索框。 */
private const val ROWS_ABOVE = 4

@Composable
private fun CarIcon(app: CarHomeApps.App, parked: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val c = LocalContext.current
    val icon by produceState<Bitmap?>(null, app.pkg) { value = withContext(Dispatchers.IO) { icon(c, app.pkg) } }
    val seen = remember { MutableTransitionState(false) }.apply { targetState = true }
    AnimatedVisibility(seen, modifier, enter = scaleIn(spring(0.55f, 420f), 0.3f) + fadeIn()) {
        Column(Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(46.dp)) {
                icon?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize().clip(RoundedCornerShape(13.dp))) }
                    ?: Box(Modifier.fillMaxSize().background(Color.White.copy(alpha = 0.14f), RoundedCornerShape(13.dp)))
                if (parked) Box(Modifier.align(Alignment.TopEnd).size(17.dp).background(MaterialTheme.colorScheme.tertiary, RoundedCornerShape(5.dp)), contentAlignment = Alignment.Center) {
                    Text("P", fontSize = 11.sp, lineHeight = 13.sp, fontFamily = Headline, color = MaterialTheme.colorScheme.onTertiary)
                }
            }
            Text(app.label, Modifier.padding(top = 5.dp), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Color.White.copy(alpha = 0.86f))
        }
    }
}

private fun icon(c: Context, pkg: String): Bitmap? = runCatching { c.packageManager.getApplicationIcon(pkg).toBitmap(144, 144) }.getOrNull()

/** 内容很长的子页面，只画看得见的行。[bar] 浮在最下面。 */
@Composable
private fun LazyPage(title: String, onBack: () -> Unit, scroll: LazyListState, bar: @Composable () -> Unit, content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit) {
    val own = rememberBackdrop()
    val paper = MaterialTheme.colorScheme.background
    val top = with(LocalDensity.current) { WindowInsets.statusBars.getTop(this).toDp() }
    val amount by remember { derivedStateOf { if (scroll.firstVisibleItemIndex > 0) 1f else (scroll.firstVisibleItemScrollOffset / 40f).coerceIn(0f, 1f) } }
    CompositionLocalProvider(LocalBackdrop provides own) {
        Box(Modifier.fillMaxSize().background(paper)) {
            LazyColumn(Modifier.fillMaxSize().recordFor(own).background(paper).imePadding(), scroll, horizontalAlignment = Alignment.CenterHorizontally, contentPadding = PaddingValues(bottom = 130.dp)) {
                item("title") {
                    Row(Modifier.statusBarsPadding().widthIn(max = 640.dp).fillMaxWidth().heightIn(min = 60.dp).padding(start = 74.dp, end = 24.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, fontSize = 32.sp, fontFamily = Headline, color = MaterialTheme.colorScheme.onBackground)
                    }
                }
                content()
            }
            MovesUnderGlass(scroll) { scroll.firstVisibleItemIndex to scroll.firstVisibleItemScrollOffset }
            Box(Modifier.fillMaxWidth().height(top + 14.dp).topGlass(own, paper.copy(alpha = 0.45f)) { amount })
            BackButton(onBack, Modifier.statusBarsPadding().padding(start = 14.dp, top = 12.dp))
            Box(Modifier.align(Alignment.BottomCenter).widthIn(max = 640.dp).imePadding().navigationBarsPadding()) { bar() }
        }
    }
}
