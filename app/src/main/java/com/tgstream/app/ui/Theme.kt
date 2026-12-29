package com.tgstream.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val TgDarkColors = darkColorScheme(
    primary = Color(0xFF2AABEE),
    onPrimary = Color(0xFFFFFFFF),
    secondary = Color(0xFF58A6FF),
    onSecondary = Color(0xFF0D1117),
    background = Color(0xFF0D1117),
    onBackground = Color(0xFFE6EDF3),
    surface = Color(0xFF161B22),
    onSurface = Color(0xFFE6EDF3),
    surfaceVariant = Color(0xFF21262D),
    onSurfaceVariant = Color(0xFF8B949E),
    error = Color(0xFFF85149),
    onError = Color(0xFFFFFFFF),
    outline = Color(0xFF30363D)
)

@Composable
fun TgStreamTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = TgDarkColors,
        content = content
    )
}
