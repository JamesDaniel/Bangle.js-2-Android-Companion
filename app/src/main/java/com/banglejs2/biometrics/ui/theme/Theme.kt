package com.banglejs2.biometrics.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFF4DD0E1),
    secondary = Color(0xFFFF6E7A),
    tertiary = Color(0xFFB388FF),
)

private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF006874),
    secondary = Color(0xFFC62828),
    tertiary = Color(0xFF6A1B9A),
)

@Composable
fun BangleBiometricsTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme,
        content = content,
    )
}
