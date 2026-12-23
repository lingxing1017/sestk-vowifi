package com.furwolf.openvowifi.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

// G1 Liquid Glass palette: crisp sea-glass teal accent over translucent sky/ink surfaces.
private val LightColors = lightColorScheme(
    primary = Color(0xFF007A6E),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6F4EE),
    onPrimaryContainer = Color(0xFF04463E),
    secondary = Color(0xFF0284C7),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCEFF9),
    onSecondaryContainer = Color(0xFF0B4163),
    tertiary = Color(0xFFD97706),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFEF0D4),
    onTertiaryContainer = Color(0xFF6B3B04),
    background = Color(0xFFE7EEF5),
    onBackground = Color(0xFF0B1B2E),
    surface = Color(0xFFF7FBFF),
    onSurface = Color(0xFF0B1B2E),
    surfaceVariant = Color(0xFFE5EEF6),
    onSurfaceVariant = Color(0xFF3D546D),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF3F8FC),
    surfaceContainer = Color(0xFFEAF2F8),
    surfaceContainerHigh = Color(0xFFE1EBF4),
    surfaceContainerHighest = Color(0xFFD7E4F0),
    outline = Color(0xFF617890),
    outlineVariant = Color(0xFFC9D9E8),
    inverseSurface = Color(0xFF162435),
    inverseOnSurface = Color(0xFFEEF5FC),
    inversePrimary = Color(0xFF5EEAD4),
    error = Color(0xFFDC2626),
    onError = Color.White,
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF7F1D1D)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF34D399),
    onPrimary = Color(0xFF042419),
    primaryContainer = Color(0xFF0F4C45),
    onPrimaryContainer = Color(0xFFA7F3D0),
    secondary = Color(0xFF38BDF8),
    onSecondary = Color(0xFF062A3E),
    secondaryContainer = Color(0xFF172B3A),
    onSecondaryContainer = Color(0xFFBAE6FD),
    tertiary = Color(0xFFF59E0B),
    onTertiary = Color(0xFF3D2402),
    tertiaryContainer = Color(0xFF42300D),
    onTertiaryContainer = Color(0xFFFDE68A),
    background = Color(0xFF0A0A0D),
    onBackground = Color(0xFFF4F5F7),
    surface = Color(0xFF16181D),
    onSurface = Color(0xFFF4F5F7),
    surfaceVariant = Color(0xFF22242B),
    onSurfaceVariant = Color(0xFF9398A2),
    surfaceContainerLowest = Color(0xFF09090C),
    surfaceContainerLow = Color(0xFF111216),
    surfaceContainer = Color(0xFF191B21),
    surfaceContainerHigh = Color(0xFF202228),
    surfaceContainerHighest = Color(0xFF2A2D35),
    outline = Color(0xFF6B707B),
    outlineVariant = Color(0xFF2E313A),
    inverseSurface = Color(0xFFF4F5F7),
    inverseOnSurface = Color(0xFF0A0A0D),
    inversePrimary = Color(0xFF0F766E),
    error = Color(0xFFF87171),
    onError = Color(0xFF450A0A),
    errorContainer = Color(0xFF5C1E24),
    onErrorContainer = Color(0xFFFECACA)
)

@Composable
fun OpenVoWiFiTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColors
        else -> LightColors
    }
    val glassColors = if (darkTheme) DarkLiquidGlassColors else LightLiquidGlassColors

    CompositionLocalProvider(LocalLiquidGlassColors provides glassColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            content = content
        )
    }
}
