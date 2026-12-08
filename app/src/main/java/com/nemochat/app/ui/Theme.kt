package com.nemochat.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Estética tipo ChatGPT: fondo liso, burbuja gris solo para el usuario y acento verde discreto. */
private val Green = Color(0xFF10A37F)

private val LightColors = lightColorScheme(
    primary = Color(0xFF0D0D0D), onPrimary = Color.White,
    primaryContainer = Color(0xFFF4F4F4), onPrimaryContainer = Color(0xFF0D0D0D),
    secondary = Color(0xFF5D5D5D), tertiary = Green,
    background = Color.White, onBackground = Color(0xFF0D0D0D),
    surface = Color.White, onSurface = Color(0xFF0D0D0D),
    surfaceVariant = Color(0xFFF4F4F4), onSurfaceVariant = Color(0xFF6B6B6B),
    surfaceContainerLowest = Color(0xFFF9F9F9), surfaceContainerLow = Color.White,
    surfaceContainer = Color(0xFFF4F4F4), surfaceContainerHigh = Color(0xFFF4F4F4), surfaceContainerHighest = Color(0xFFE9E9E9),
    outline = Color(0xFFD0D0D0), outlineVariant = Color(0xFFE5E5E5),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFECECEC), onPrimary = Color(0xFF212121),
    primaryContainer = Color(0xFF2F2F2F), onPrimaryContainer = Color(0xFFECECEC),
    secondary = Color(0xFFB4B4B4), tertiary = Green,
    background = Color(0xFF212121), onBackground = Color(0xFFECECEC),
    surface = Color(0xFF212121), onSurface = Color(0xFFECECEC),
    surfaceVariant = Color(0xFF2F2F2F), onSurfaceVariant = Color(0xFFB4B4B4),
    surfaceContainerLowest = Color(0xFF171717), surfaceContainerLow = Color(0xFF212121),
    surfaceContainer = Color(0xFF262626), surfaceContainerHigh = Color(0xFF2F2F2F), surfaceContainerHighest = Color(0xFF3A3A3A),
    outline = Color(0xFF4A4A4A), outlineVariant = Color(0xFF3A3A3A),
)

@Composable
fun NemoTheme(themeMode: Int, content: @Composable () -> Unit) {
    val dark = when (themeMode) { 1 -> false; 2 -> true; else -> isSystemInDarkTheme() }
    MaterialTheme(colorScheme = if (dark) DarkColors else LightColors, content = content)
}
