package com.visionguia.presentation.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.visionguia.data.settings.ThemePreference
import com.visionguia.data.settings.UserSettings

private val LightColors = lightColorScheme(
    primary = Color(0xFF005AC1), onPrimary = Color.White,
    primaryContainer = Color(0xFFD8E2FF), onPrimaryContainer = Color(0xFF001A41),
    secondary = Color(0xFF425E91), onSecondary = Color.White,
    background = Color(0xFFF9F9FF), onBackground = Color(0xFF191C20),
    surface = Color(0xFFF9F9FF), onSurface = Color(0xFF191C20),
    surfaceVariant = Color(0xFFE1E2EC), onSurfaceVariant = Color(0xFF44474F),
    error = Color(0xFFB3261E), onError = Color.White,
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFAEC6FF), onPrimary = Color(0xFF002E69),
    primaryContainer = Color(0xFF004494), onPrimaryContainer = Color(0xFFD8E2FF),
    secondary = Color(0xFFABC7FF), onSecondary = Color(0xFF0B2F60),
    background = Color(0xFF111318), onBackground = Color(0xFFE2E2E9),
    surface = Color(0xFF111318), onSurface = Color(0xFFE2E2E9),
    surfaceVariant = Color(0xFF44474F), onSurfaceVariant = Color(0xFFC4C6D0),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
)

private val HighContrastColors = darkColorScheme(
    primary = Color(0xFFFFFF00), onPrimary = Color.Black,
    primaryContainer = Color(0xFFFFFF00), onPrimaryContainer = Color.Black,
    secondary = Color.White, onSecondary = Color.Black,
    background = Color.Black, onBackground = Color.White,
    surface = Color.Black, onSurface = Color.White,
    surfaceVariant = Color(0xFF202020), onSurfaceVariant = Color.White,
    outline = Color.White, error = Color(0xFFFF6B6B), onError = Color.Black,
)

@Composable
fun VisionGuiaTheme(settings: UserSettings, content: @Composable () -> Unit) {
    val colors = when (settings.theme) {
        ThemePreference.LIGHT -> LightColors
        ThemePreference.DARK -> DarkColors
        ThemePreference.HIGH_CONTRAST -> HighContrastColors
        ThemePreference.SYSTEM -> if (isSystemInDarkTheme()) DarkColors else LightColors
    }
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale * settings.textScale)) {
        MaterialTheme(colorScheme = colors, content = content)
    }
}
