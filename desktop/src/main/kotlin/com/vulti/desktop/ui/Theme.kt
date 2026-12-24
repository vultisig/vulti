// Material 3 in Vulti's own palette: the same roles and colours as Android
// (android/vault/src/main/java/com/vulti/app/ui/Theme.kt) and the Apple apps.
// Light or dark follows the system's setting (SystemTheme), not Compose's
// isSystemInDarkTheme, which on Windows and Linux does not read it.
package com.vulti.desktop.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.ColorScheme
import com.vulti.engine.HomeColour
import com.vulti.engine.HomeTones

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

/** Whether the app is drawn dark (from the system's setting, or a screenshot's choice). */
private val LocalDark = staticCompositionLocalOf { false }

/** Whether the app is drawn dark: the help pages' screenshots match it. */
val appDark: Boolean
    @Composable @ReadOnlyComposable get() = LocalDark.current

/**
 * Desktop sizes: Material's phone type scale is a little large next to a
 * mouse pointer and a 96 dpi screen, so the body and title sizes step down one notch.
 */
private val DesktopType: Typography = Typography().let { t ->
    t.copy(
        headlineLarge = t.headlineMedium,
        headlineSmall = t.headlineSmall.copy(fontSize = t.headlineSmall.fontSize * 0.92f),
        titleLarge = t.titleLarge.copy(fontSize = t.titleLarge.fontSize * 0.95f),
        bodyLarge = t.bodyLarge.copy(fontSize = t.bodyLarge.fontSize * 0.94f),
    )
}

/** [colour]: the colour of the home in front (the open vault's home while unlocked); a sheet from a vault passes that vault's. */
@Composable
fun VultiTheme(dark: Boolean, colour: String = HomeColour.GOLD, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalDark provides dark) {
        MaterialTheme(colorScheme = androidx.compose.runtime.remember(colour, dark) { homeScheme(colour, dark) }, typography = DesktopType, content = content)
    }
}

/** Inside the app's theme: [content] in another vault's colour (a sheet that comes from that vault). */
@Composable
fun HomeTheme(colour: String, content: @Composable () -> Unit) {
    val dark = LocalDark.current
    MaterialTheme(colorScheme = androidx.compose.runtime.remember(colour, dark) { homeScheme(colour, dark) },
        typography = MaterialTheme.typography, content = content)
}

/** The window's dark setting, for [homeAccent]. */
val isDark: Boolean
    @Composable @ReadOnlyComposable get() = LocalDark.current

/**
 * The scheme of a home colour (docs/APP-UI.md "Homes": "The colour is the
 * app's colour"). Gold is the scheme the app always had; another colour
 * takes its accent, text on it and its tinted surfaces and outlines from
 * the engine's [HomeTones] (the same numbers on Apple), and the roles
 * Material adds are made from those.
 */
fun homeScheme(colour: String, dark: Boolean): ColorScheme {
    val base = if (dark) Dark else Light
    if (colour == HomeColour.GOLD || colour !in HomeColour.ALL) return base
    val t = HomeTones.of(colour)
    fun c(v: Int) = Color(0xFF000000 or v.toLong())
    fun mix(a: Int, b: Int, by: Double) = c(HomeTones.mix(a, b, by))
    val primary = t.primary.of(dark); val surface = t.surface.of(dark); val high = t.surfaceContainerHigh.of(dark)
    val variant = t.onSurfaceVariant.of(dark); val line = t.outlineVariant.of(dark); val container = t.surfaceContainer.of(dark)
    val highest = HomeTones.mix(high, line, 0.12)
    return base.copy(
        primary = c(primary), onPrimary = c(t.onPrimary.of(dark)),
        primaryContainer = c(t.primaryContainer.of(dark)), onPrimaryContainer = c(t.onPrimaryContainer.of(dark)),
        inversePrimary = c(t.primary.of(!dark)),
        secondary = c(variant), onSecondary = c(surface),
        secondaryContainer = mix(high, t.primaryContainer.of(dark), 0.35), onSecondaryContainer = c(t.onSurface.of(dark)),
        tertiary = c(primary), onTertiary = c(t.onPrimary.of(dark)),
        tertiaryContainer = c(t.primaryContainer.of(dark)), onTertiaryContainer = c(t.onPrimaryContainer.of(dark)),
        background = c(surface), onBackground = c(t.onSurface.of(dark)),
        surface = c(surface), onSurface = c(t.onSurface.of(dark)),
        surfaceVariant = c(highest), onSurfaceVariant = c(variant),
        surfaceTint = c(primary),
        inverseSurface = c(t.surface.of(!dark)), inverseOnSurface = c(t.onSurfaceVariant.of(!dark)),
        outline = mix(variant, line, 0.35), outlineVariant = c(line),
        surfaceBright = if (dark) mix(high, t.onSurface.of(true), 0.07) else c(surface),
        surfaceContainer = c(container), surfaceContainerHigh = c(high), surfaceContainerHighest = c(highest),
        surfaceContainerLow = mix(surface, container, 0.5),
        surfaceContainerLowest = if (dark) Color(0xFF000000) else Color(0xFFFFFFFF),
        surfaceDim = if (dark) c(surface) else mix(high, line, 0.25),
    )
}

/** A home colour's accent alone: a logo or a swatch drawn in a colour that is not the theme's. */
fun homeAccent(colour: String, dark: Boolean): Color = Color(0xFF000000 or HomeTones.of(colour).primary.of(dark).toLong())

/** The link dot: green when linked (the same meaning on every platform). */
val linkedGreen: Color
    @Composable @ReadOnlyComposable get() = if (LocalDark.current) Color(0xFF6DD58C) else Color(0xFF1E8E3E)

/**
 * "Needs a look" (pending saves, warnings), as on Apple: amber in the gold vault, the vault's
 * own accent in any other, where amber would read as the gold vault's. The icon beside it says
 * that it is a warning.
 */
val caution: Color
    @Composable @ReadOnlyComposable get() {
        val dark = LocalDark.current
        val accent = MaterialTheme.colorScheme.primary
        return if (accent != (if (dark) Dark else Light).primary) accent else if (dark) Color(0xFFFFB951) else Color(0xFF9A5B00)
    }
