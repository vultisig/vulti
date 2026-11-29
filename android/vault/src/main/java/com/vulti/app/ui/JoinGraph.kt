package com.vulti.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.vulti.engine.JoinProgress

private val W = 260.dp
private val H = 132.dp

/** Dot centres, as on the Mac and iPhone: 1 at the top, 2 bottom left, 3 bottom right; two devices side by side. */
private fun point(id: Int, devices: Int = 3): Pair<Dp, Dp> = if (devices == 2) {
    (if (id == 1) 56.dp else W - 56.dp) to (H / 2 - 8.dp)
} else when (id) {
    1 -> W / 2 to 30.dp
    2 -> 56.dp to (H - 30.dp)
    else -> (W - 56.dp) to (H - 30.dp)
}

/**
 * Setup and Add device: the three devices as dots in a triangle. A dot
 * fills, with its name, when that device joins; a line fills when both its
 * ends have (the new device's lines in Add device once the key pieces are
 * handed out).
 */
@Composable
fun JoinGraph(join: JoinProgress) {
    val gold = MaterialTheme.colorScheme.primary
    val grey = MaterialTheme.colorScheme.onSurfaceVariant
    val n = if (join.devices == 2) 2 else 3
    val edges = if (n == 2) listOf(1 to 2) else listOf(1 to 2, 1 to 3, 2 to 3)
    val fill = edges.map { (a, b) ->
        animateFloatAsState(if (join.edge(a, b)) 1f else 0f, tween(500), label = "edge$a$b").value
    }
    val dots = (1..n).map { id ->
        animateFloatAsState(if (id in join.joined) 1f else 0.75f,
            spring(dampingRatio = 0.45f, stiffness = Spring.StiffnessMediumLow), label = "dot$id").value
    }
    Box(Modifier.size(W, H).semantics { contentDescription = "${join.joined.size} of $n joined" }) {
        Canvas(Modifier.fillMaxSize()) {
            fun at(id: Int) = point(id, n).let { (x, y) -> Offset(x.toPx(), y.toPx()) }
            edges.forEachIndexed { i, (a, b) ->
                val p = at(a); val q = at(b)
                drawLine(grey.copy(alpha = 0.3f), p, q, 1.5.dp.toPx(), StrokeCap.Round,
                    PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 4.dp.toPx())))
                if (fill[i] > 0f) drawLine(gold, p, p + (q - p) * fill[i], 2.5.dp.toPx(), StrokeCap.Round)
            }
            for (id in 1..n) {
                val r = 9.dp.toPx() * dots[id - 1]
                if (id in join.joined) drawCircle(gold, r, at(id))
                else drawCircle(grey.copy(alpha = 0.5f), r, at(id), style = Stroke(2.dp.toPx()))
            }
        }
        for (id in 1..n) {
            val (x, y) = point(id, n)
            val name = join.joined[id]
            AnimatedVisibility(name != null, enter = fadeIn(), exit = fadeOut(),
                modifier = Modifier.offset(x - 55.dp, if (id == 1 && n == 3) y - 31.dp else y + 13.dp)) {
                Text(name ?: "", Modifier.width(110.dp), style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
