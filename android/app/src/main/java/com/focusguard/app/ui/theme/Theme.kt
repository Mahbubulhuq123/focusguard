package com.focusguard.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val FgBg = Color(0xFF0B1220)
val FgSurface = Color(0xFF111B2E)
val FgSurfaceAlt = Color(0xFF162238)
val FgBorder = Color(0xFF1E293B)
val FgTeal = Color(0xFF14B8A6)
val FgDanger = Color(0xFFEF4444)
val FgAmber = Color(0xFFF59E0B)
val FgText = Color(0xFFF8FAFC)
val FgMuted = Color(0xFF94A3B8)

private val FocusGuardDarkColors = darkColorScheme(
    primary = FgTeal,
    onPrimary = FgBg,
    secondary = FgAmber,
    onSecondary = FgBg,
    background = FgBg,
    onBackground = FgText,
    surface = FgSurface,
    onSurface = FgText,
    surfaceVariant = FgSurfaceAlt,
    onSurfaceVariant = FgMuted,
    outline = FgBorder,
    error = FgDanger,
    onError = FgText
)

@Composable
fun FocusGuardTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = FocusGuardDarkColors,
        content = content
    )
}
