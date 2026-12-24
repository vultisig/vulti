// The locked home's faint grid (as on Apple, Common.swift Lattice): even
// gold lines, a square every 40 dp, across the whole screen, edge to edge.
// Centred so it sits the same on both sides. It does not move and is not
// read aloud.
package com.vulti.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.luminance

/** Behind everything on the locked home; nothing to touch or read. */
@Composable
internal fun Lattice(modifier: Modifier = Modifier) {
    val gold = MaterialTheme.colorScheme.primary
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val color = gold.copy(alpha = if (dark) 0.06f else 0.08f)
    Canvas(modifier) {
        val cell = 40f * density
        val stroke = 0.75f * density
        var x = (size.width / 2) % cell
        while (x <= size.width) {
            drawLine(color, Offset(x, 0f), Offset(x, size.height), stroke)
            x += cell
        }
        var y = (size.height / 2) % cell
        while (y <= size.height) {
            drawLine(color, Offset(0f, y), Offset(size.width, y), stroke)
            y += cell
        }
    }
}
