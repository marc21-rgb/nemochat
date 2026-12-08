package com.nemochat.app.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val LightColors = lightColorScheme(primary = Color(0xFF5B4BD5), secondary = Color(0xFF625B71))
private val DarkColors = darkColorScheme(primary = Color(0xFFC9BFFF), secondary = Color(0xFFCCC2DC))

/** Material 3 con Material You (colores dinámicos del fondo de pantalla en Android 12+). */
@Composable
fun NemoTheme(themeMode: Int, content: @Composable () -> Unit) {
    val dark = when (themeMode) { 1 -> false; 2 -> true; else -> isSystemInDarkTheme() }
    val ctx = LocalContext.current
    val scheme = if (Build.VERSION.SDK_INT >= 31) {
        if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    } else if (dark) DarkColors else LightColors
    MaterialTheme(colorScheme = scheme, content = content)
}
