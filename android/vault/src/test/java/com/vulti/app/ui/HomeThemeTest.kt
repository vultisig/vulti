package com.vulti.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.vulti.engine.HomeColour
import com.vulti.engine.HomeTones
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A vault's colour as the app's theme (Theme.kt `homeScheme`): every colour keeps 4.5:1, light and dark. */
class HomeThemeTest {
    private fun contrast(a: Color, b: Color) = HomeTones.contrast(a.toArgb() and 0xFFFFFF, b.toArgb() and 0xFFFFFF)

    @Test fun everyColoursSchemeKeepsItsContrast() {
        assertEquals(8, HomeColour.ALL.size)
        assertEquals(homeScheme(HomeColour.GOLD, false).primary, homeScheme("plaid", false).primary)
        for (c in HomeColour.ALL) for (dark in listOf(false, true)) {
            val s = homeScheme(c, dark)
            val pairs = listOf(
                "text on the accent" to (s.onPrimary to s.primary),
                "text on the accent's container" to (s.onPrimaryContainer to s.primaryContainer),
                "the accent on the surface" to (s.primary to s.surface),
                "text on the surface" to (s.onSurface to s.surface),
                "quiet text on the surface" to (s.onSurfaceVariant to s.surface),
                "quiet text on the highest container" to (s.onSurfaceVariant to s.surfaceContainerHighest),
                "text on the tonal container" to (s.onSecondaryContainer to s.secondaryContainer),
                "text on the third accent" to (s.onTertiary to s.tertiary),
                "text on the secondary" to (s.onSecondary to s.secondary),
            )
            for ((what, p) in pairs) assertTrue("$c ${if (dark) "dark" else "light"}: $what is ${contrast(p.first, p.second)}", contrast(p.first, p.second) >= 4.5)
            assertEquals("the accent used for a vault's logo is the scheme's", s.primary, homeAccent(c, dark))
            if (c != HomeColour.GOLD) assertTrue("$c has its own accent", s.primary != homeScheme(HomeColour.GOLD, dark).primary)
        }
    }
}
