// Material 3 in Vulti's own palette, the same on every Android phone and the
// same roles as on the Mac and iPhone (apple/Shared/UI/Palette.swift). Taken
// from the warm amber scheme Android derived for the owner's Pixel (seed
// #F0C180, tonal spot), so it no longer changes with the wallpaper.
package com.vulti.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color

private val Light = lightColorScheme(
    primary = Color(0xFF7D581D),
    onPrimary = Color(0xFFFFF8F2),
    primaryContainer = Color(0xFFFFCC85),
    onPrimaryContainer = Color(0xFF644206),
    inversePrimary = Color(0xFFFFCC85),
    secondary = Color(0xFF705C41),
    onSecondary = Color(0xFFFFF8F2),
    secondaryContainer = Color(0xFFFADEBC),
    onSecondaryContainer = Color(0xFF624F34),
    tertiary = Color(0xFF86523A),
    onTertiary = Color(0xFFFFF7F5),
    tertiaryContainer = Color(0xFFFBB799),
    onTertiaryContainer = Color(0xFF61341E),
    background = Color(0xFFFFF8F4),
    onBackground = Color(0xFF3A3125),
    surface = Color(0xFFFFF8F4),
    onSurface = Color(0xFF3A3125),
    surfaceVariant = Color(0xFFF0E0CE),
    onSurfaceVariant = Color(0xFF695D4F),
    surfaceTint = Color(0xFF7D581D),
    inverseSurface = Color(0xFF120D08),
    inverseOnSurface = Color(0xFFA49B92),
    error = Color(0xFFA73B21),
    onError = Color(0xFFFFF7F6),
    errorContainer = Color(0xFFFD795A),
    onErrorContainer = Color(0xFF6E1400),
    outline = Color(0xFF85796A),
    outlineVariant = Color(0xFFBEB09F),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFFFFF8F4),
    surfaceContainer = Color(0xFFFAECDD),
    surfaceContainerHigh = Color(0xFFF5E6D6),
    surfaceContainerHighest = Color(0xFFF0E0CE),
    surfaceContainerLow = Color(0xFFFFF1E4),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceDim = Color(0xFFE8D7C6),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFE9C088),
    onPrimary = Color(0xFF563B0F),
    primaryContainer = Color(0xFF6A4D20),
    onPrimaryContainer = Color(0xFFFFDEB4),
    inversePrimary = Color(0xFF78592B),
    secondary = Color(0xFFDDC2A1),
    onSecondary = Color(0xFF4F3D24),
    secondaryContainer = Color(0xFF4A3820),
    onSecondaryContainer = Color(0xFFD5BB9A),
    tertiary = Color(0xFFFFC9B1),
    onTertiary = Color(0xFF6C3D26),
    tertiaryContainer = Color(0xFFFBB799),
    onTertiaryContainer = Color(0xFF61341E),
    background = Color(0xFF120D08),
    onBackground = Color(0xFFF3E3D1),
    surface = Color(0xFF120D08),
    onSurface = Color(0xFFF3E3D1),
    surfaceVariant = Color(0xFF2D2419),
    onSurfaceVariant = Color(0xFFB7A998),
    surfaceTint = Color(0xFFE9C088),
    inverseSurface = Color(0xFFFFF8F4),
    inverseOnSurface = Color(0xFF5B544C),
    error = Color(0xFFF97758),
    onError = Color(0xFF450900),
    errorContainer = Color(0xFF85230A),
    onErrorContainer = Color(0xFFFF9B82),
    outline = Color(0xFF807365),
    outlineVariant = Color(0xFF514639),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF342B1F),
    surfaceContainer = Color(0xFF1F1810),
    surfaceContainerHigh = Color(0xFF261E15),
    surfaceContainerHighest = Color(0xFF2D2419),
    surfaceContainerLow = Color(0xFF18120B),
    surfaceContainerLowest = Color(0xFF000000),
    surfaceDim = Color(0xFF120D08),
)

@Composable
fun VultiTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}

/** The link dot: green when linked (the same meaning on every platform). */
val linkedGreen: Color
    @Composable @ReadOnlyComposable get() = if (isSystemInDarkTheme()) Color(0xFF6DD58C) else Color(0xFF1E8E3E)

/** The "decoy" row label: a muted red (the same on Apple). */
val decoyRed: Color
    @Composable @ReadOnlyComposable get() = if (isSystemInDarkTheme()) Color(0xFFFF8A95) else Color(0xFFB3404A)

/** Pending saves: the amber "needs a look" colour (orange on Apple). */
val reviewAmber: Color
    @Composable @ReadOnlyComposable get() = if (isSystemInDarkTheme()) Color(0xFFFFB951) else Color(0xFF9A5B00)
