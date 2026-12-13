package com.furwolf.openvowifi.ui.theme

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

// Ink surfaces and a mint signal accent, echoed by the launcher mark.
private val LightColors = lightColorScheme(
    primary = Color(0xFF005E54),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFBDF2E4),
    onPrimaryContainer = Color(0xFF09392F),
    secondary = Color(0xFF365875),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCEAF6),
    onSecondaryContainer = Color(0xFF17354E),
    tertiary = Color(0xFF735217),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFE7BB),
    onTertiaryContainer = Color(0xFF503603),
    background = Color(0xFFF3F6FA),
    onBackground = Color(0xFF10243A),
    surface = Color.White,
    onSurface = Color(0xFF10243A),
    surfaceVariant = Color(0xFFE6EDF4),
    onSurfaceVariant = Color(0xFF43576B),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF6F8FC),
    surfaceContainer = Color(0xFFECF1F7),
    surfaceContainerHigh = Color(0xFFE6EDF4),
    surfaceContainerHighest = Color(0xFFDDE6F0),
    outline = Color(0xFF687A8C),
    outlineVariant = Color(0xFFCFDAE5),
    inverseSurface = Color(0xFF22384D),
    inverseOnSurface = Color(0xFFF0F5FB),
    inversePrimary = Color(0xFF86E4CB),
    error = Color(0xFFAB2A36),
    onError = Color.White,
    errorContainer = Color(0xFFFCE0E2),
    onErrorContainer = Color(0xFF771722)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF86E4CB),
    onPrimary = Color(0xFF00382D),
    primaryContainer = Color(0xFF15473D),
    onPrimaryContainer = Color(0xFFBBF2E3),
    secondary = Color(0xFFB2CEE8),
    onSecondary = Color(0xFF17354E),
    secondaryContainer = Color(0xFF243D53),
    onSecondaryContainer = Color(0xFFD3E7FC),
    tertiary = Color(0xFFF5C879),
    onTertiary = Color(0xFF452F04),
    tertiaryContainer = Color(0xFF4C370E),
    onTertiaryContainer = Color(0xFFFFE5B1),
    background = Color(0xFF0E1724),
    onBackground = Color(0xFFE4EDF6),
    surface = Color(0xFF152333),
    onSurface = Color(0xFFE4EDF6),
    surfaceVariant = Color(0xFF253749),
    onSurfaceVariant = Color(0xFFADBED0),
    surfaceContainerLowest = Color(0xFF0A121D),
    surfaceContainerLow = Color(0xFF122030),
    surfaceContainer = Color(0xFF19293B),
    surfaceContainerHigh = Color(0xFF203144),
    surfaceContainerHighest = Color(0xFF2B3C50),
    outline = Color(0xFF8295AB),
    outlineVariant = Color(0xFF35485E),
    inverseSurface = Color(0xFFE4EDF6),
    inverseOnSurface = Color(0xFF12243A),
    inversePrimary = Color(0xFF005E54),
    error = Color(0xFFFFB3B9),
    onError = Color(0xFF5B1120),
    errorContainer = Color(0xFF5A2430),
    onErrorContainer = Color(0xFFFFD9DD)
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

    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
