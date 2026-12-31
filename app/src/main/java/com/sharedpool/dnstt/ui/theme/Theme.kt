package com.sharedpool.dnstt.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Design tokens for the cockpit UI. Dark and light palettes follow the
 * MultDnstt Mini Android UI guidelines: deep teal-black surfaces, teal accent,
 * soft status tints and hairline borders.
 */
data class SpColors(
    val bg: Color,
    val pane: Color,
    val surface: Color,
    val surface2: Color,
    val surface3: Color,
    val border: Color,
    val border2: Color,
    val text: Color,
    val muted: Color,
    val faint: Color,
    val accent: Color,
    val accentHi: Color,
    val accentSoft: Color,
    val onAccent: Color,
    val green: Color,
    val greenSoft: Color,
    val amber: Color,
    val amberSoft: Color,
    val red: Color,
    val redSoft: Color,
    val blue: Color,
    val blueSoft: Color,
    val isDark: Boolean,
)

val DarkSpColors = SpColors(
    bg = Color(0xFF0D1214),
    pane = Color(0xFF11181B),
    surface = Color(0xFF151D20),
    surface2 = Color(0xFF1A2428),
    surface3 = Color(0xFF202C31),
    border = Color(0x13FFFFFF),
    border2 = Color(0x24FFFFFF),
    text = Color(0xFFE9F0F2),
    muted = Color(0xFF93A3A9),
    faint = Color(0xFF6B7B81),
    accent = Color(0xFF0E8A95),
    accentHi = Color(0xFF35C2C8),
    accentSoft = Color(0x2435C2C8),
    onAccent = Color.White,
    green = Color(0xFF45C486),
    greenSoft = Color(0x2445C486),
    amber = Color(0xFFE3A640),
    amberSoft = Color(0x24E3A640),
    red = Color(0xFFEC6A62),
    redSoft = Color(0x24EC6A62),
    blue = Color(0xFF62AEF5),
    blueSoft = Color(0x2462AEF5),
    isDark = true,
)

val LightSpColors = SpColors(
    bg = Color(0xFFF2F5F6),
    pane = Color(0xFFE9EEF0),
    surface = Color(0xFFFFFFFF),
    surface2 = Color(0xFFF4F7F8),
    surface3 = Color(0xFFE7EDEF),
    border = Color(0x170A1E23),
    border2 = Color(0x290A1E23),
    text = Color(0xFF142023),
    muted = Color(0xFF586A70),
    faint = Color(0xFF7B8B91),
    accent = Color(0xFF087E8C),
    accentHi = Color(0xFF087E8C),
    accentSoft = Color(0x1C087E8C),
    onAccent = Color.White,
    green = Color(0xFF168A52),
    greenSoft = Color(0x1C168A52),
    amber = Color(0xFFA86A05),
    amberSoft = Color(0x1FA86A05),
    red = Color(0xFFC33A33),
    redSoft = Color(0x1CC33A33),
    blue = Color(0xFF1F6FC4),
    blueSoft = Color(0x1C1F6FC4),
    isDark = false,
)

val LocalSpColors = staticCompositionLocalOf { DarkSpColors }

/** Toggles between the dark and light palette. Provided by AppRoot. */
val LocalThemeToggle = staticCompositionLocalOf<() -> Unit> { {} }

@Composable
fun SharedPoolTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit,
) {
    val c = if (darkTheme) DarkSpColors else LightSpColors
    val scheme = if (darkTheme) {
        darkColorScheme(
            primary = c.accentHi,
            onPrimary = Color(0xFF06282B),
            primaryContainer = c.accent,
            onPrimaryContainer = Color.White,
            secondary = c.accentHi,
            onSecondary = Color(0xFF06282B),
            background = c.bg,
            onBackground = c.text,
            surface = c.surface,
            onSurface = c.text,
            surfaceVariant = c.surface2,
            onSurfaceVariant = c.muted,
            surfaceContainerLowest = c.surface,
            surfaceContainerLow = c.surface,
            surfaceContainer = c.surface,
            surfaceContainerHigh = c.surface,
            surfaceContainerHighest = c.surface2,
            outline = c.border2,
            outlineVariant = c.border,
            error = c.red,
            onError = Color.White,
        )
    } else {
        lightColorScheme(
            primary = c.accent,
            onPrimary = Color.White,
            primaryContainer = c.accentSoft,
            onPrimaryContainer = c.accent,
            secondary = c.accent,
            onSecondary = Color.White,
            background = c.bg,
            onBackground = c.text,
            surface = c.surface,
            onSurface = c.text,
            surfaceVariant = c.surface2,
            onSurfaceVariant = c.muted,
            surfaceContainerLowest = c.surface,
            surfaceContainerLow = c.surface,
            surfaceContainer = c.surface,
            surfaceContainerHigh = c.surface,
            surfaceContainerHighest = c.surface2,
            outline = c.border2,
            outlineVariant = c.border,
            error = c.red,
            onError = Color.White,
        )
    }
    CompositionLocalProvider(LocalSpColors provides c) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
