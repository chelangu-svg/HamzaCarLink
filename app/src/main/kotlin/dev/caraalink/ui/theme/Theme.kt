package dev.caraalink.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import dev.caraalink.R

/** 标题用站酷庆科黄油体，数字用 Barlow Condensed，都像路牌上的字。 */
val Headline = FontFamily(Font(R.font.headline))
val Numbers = FontFamily(Font(R.font.numbers))

/** 首页顶上那块夜路的颜色，深浅模式通用。 */
object Night {
    val Sky = Color(0xFF0B2A6B)
    val DeepSky = Color(0xFF10234F)
    val Road = Color(0xFF07194A)
    val DeepRoad = Color(0xFF08142F)
    val Line = Color(0xFF5570AE)
    val Lamp = Color(0xFFFFC02E)
    val Warn = Color(0xFFFFB59B)
}

/** 纸面、深蓝墨水和车道线的黄。 */
private val Light = lightColorScheme(
    primary = Color(0xFF0B2A6B), onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE5F8), onPrimaryContainer = Color(0xFF0B2A6B),
    secondaryContainer = Color(0xFFC9D8F7), onSecondaryContainer = Color(0xFF0B2A6B),
    secondary = Color(0xFF0B2A6B), tertiary = Night.Lamp, onTertiary = Color(0xFF0A1A40),
    background = Color(0xFFF5F3EC), onBackground = Color(0xFF111B33),
    surface = Color(0xFFFBFAF5), surfaceContainerHigh = Color(0xFFFBFAF5), surfaceContainerHighest = Color(0xFFDFDCD0), onSurface = Color(0xFF111B33),
    surfaceVariant = Color(0xFFE9E6DB), onSurfaceVariant = Color(0xFF5D6374),
    error = Color(0xFFB93815), outline = Color(0xFF8A8C92), outlineVariant = Color(0x1F111B33),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFA9C1FF), onPrimary = Color(0xFF0A1C48),
    primaryContainer = Color(0xFF1A3878), onPrimaryContainer = Color(0xFFD8E3FF),
    secondaryContainer = Color(0xFF2A4076), onSecondaryContainer = Color(0xFFD8E3FF),
    secondary = Color(0xFF34549F), tertiary = Night.Lamp, onTertiary = Color(0xFF0A1A40),
    background = Color(0xFF0C0F16), onBackground = Color(0xFFEDEBE4),
    surface = Color(0xFF171B25), surfaceContainerHigh = Color(0xFF171B25), surfaceContainerHighest = Color(0xFF303644), onSurface = Color(0xFFEDEBE4),
    surfaceVariant = Color(0xFF232836), onSurfaceVariant = Color(0xFFA3A8B5),
    error = Color(0xFFFFA58A), outline = Color(0xFF7F8593), outlineVariant = Color(0x24EDEBE4),
)

@Composable
fun BridgeTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
