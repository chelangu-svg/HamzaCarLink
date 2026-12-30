package dev.caraalink.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** 主色是深蓝。深色模式下深蓝按钮配浅蓝文字，保证看得清。 */
private val Light = lightColorScheme(
    primary = Color(0xFF0B2A6B), onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE5F8), onPrimaryContainer = Color(0xFF0B2A6B),
    secondaryContainer = Color(0xFFC9D8F7), onSecondaryContainer = Color(0xFF0B2A6B),
    background = Color(0xFFEFF2F8), onBackground = Color(0xFF0A1733),
    surface = Color(0xFFF7F9FE), surfaceContainerHigh = Color(0xFFF7F9FE), surfaceContainerHighest = Color(0xFFDCE4F4), onSurface = Color(0xFF0A1733),
    surfaceVariant = Color(0xFFE4E9F3), onSurfaceVariant = Color(0xFF445273),
    error = Color(0xFFB93815), outline = Color(0xFF8792AA), outlineVariant = Color(0x1F0A1F4D),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF9DB9FF), onPrimary = Color(0xFF061B4A),
    primaryContainer = Color(0xFF1A3878), onPrimaryContainer = Color(0xFFD8E3FF),
    secondaryContainer = Color(0xFF2A4076), onSecondaryContainer = Color(0xFFD8E3FF),
    background = Color(0xFF060E20), onBackground = Color(0xFFE6ECF9),
    surface = Color(0xFF13213F), surfaceContainerHigh = Color(0xFF13213F), surfaceContainerHighest = Color(0xFF24355C), onSurface = Color(0xFFE6ECF9),
    surfaceVariant = Color(0xFF1B2A4D), onSurfaceVariant = Color(0xFFAEBBD8),
    error = Color(0xFFFFA36B), outline = Color(0xFF6B7A9C), outlineVariant = Color(0x24FFFFFF),
)

@Composable
fun BridgeTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
