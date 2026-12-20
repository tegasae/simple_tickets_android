package ru.tegasae.tickets

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

internal val headerBrush @Composable get() = if (isSystemInDarkTheme())
    Brush.linearGradient(listOf(Color(0xFF0C244B), Color(0xFF13468B)))
else Brush.linearGradient(listOf(Color(0xFF103E93), Color(0xFF135ED9)))

@Composable
internal fun BlueTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val primary = if (dark) Color(0xFF9BC5FF) else Color(0xFF1056CB)
    val text = if (dark) Color(0xFFF0F5FF) else Color(0xFF122849)
    val muted = if (dark) Color(0xFFB7CAEA) else Color(0xFF465E83)
    val accent = if (dark) Color(0xFF234679) else Color(0xFFE6F0FF)
    val onAccent = if (dark) Color(0xFFE2EEFF) else Color(0xFF1049A8)
    val surface = if (dark) Color(0xFF102442) else Color.White
    val bg = if (dark) Color(0xFF07162C) else Color(0xFFF1F6FE)
    val line = if (dark) Color(0xFF345078) else Color(0xFFD1E1F8)
    val onButton = if (dark) Color(0xFF052752) else Color.White
    val base = if (dark) darkColorScheme() else lightColorScheme()
    MaterialTheme(colorScheme = base.copy(
        primary = primary, onPrimary = onButton, primaryContainer = accent, onPrimaryContainer = onAccent,
        secondary = primary, onSecondary = onButton, secondaryContainer = accent, onSecondaryContainer = onAccent,
        tertiary = primary, onTertiary = onButton, tertiaryContainer = accent, onTertiaryContainer = onAccent,
        background = bg, onBackground = text, surface = surface, onSurface = text,
        surfaceVariant = accent, onSurfaceVariant = muted, surfaceTint = primary, outline = muted, outlineVariant = line,
        surfaceContainerLowest = bg, surfaceContainerLow = surface, surfaceContainer = surface,
        surfaceContainerHigh = surface, surfaceContainerHighest = accent, inversePrimary = onButton,
        inverseSurface = text, inverseOnSurface = bg
    ), content = content)
}
