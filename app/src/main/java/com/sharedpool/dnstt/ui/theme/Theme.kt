package com.sharedpool.dnstt.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val LightColors = lightColorScheme(
    primary = Color(0xFF0B5C7A),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFC4E8F8),
    onPrimaryContainer = Color(0xFF001F2B),
    secondary = Color(0xFF2F6B62),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFB4EEE2),
    onSecondaryContainer = Color(0xFF00201C),
    tertiary = Color(0xFF5C5E8A),
    background = Color(0xFFF6F8FB),
    surface = Color(0xFFF6F8FB),
    error = Color(0xFFBA1A1A),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF7DD3F0),
    onPrimary = Color(0xFF003545),
    primaryContainer = Color(0xFF0B4C63),
    onPrimaryContainer = Color(0xFFC4E8F8),
    secondary = Color(0xFF99D2C5),
    onSecondary = Color(0xFF003731),
    secondaryContainer = Color(0xFF145047),
    onSecondaryContainer = Color(0xFFB4EEE2),
    tertiary = Color(0xFFC3C4F5),
    background = Color(0xFF0E1418),
    surface = Color(0xFF0E1418),
    error = Color(0xFFFFB4AB),
)

@Composable
fun SharedPoolTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColors
        else -> LightColors
    }
    MaterialTheme(colorScheme = colorScheme, content = content)
}
