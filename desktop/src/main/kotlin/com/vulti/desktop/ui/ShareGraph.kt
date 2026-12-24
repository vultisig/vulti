// Show share code, once a phone scanned (docs/APP-UI.md "Sharing"): the
// shared logins going to that phone as a picture, the same one the phone
// shows from its side (Android's ui/ShareGraph.kt).
package com.vulti.desktop.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.Screen
import com.vulti.engine.ShareProgress
import com.vulti.engine.ShareProgress.Step
import com.vulti.engine.tr

/** The picture, a line under it ("Confirm on <name>", "Sending to <name>", "Sending files to <name>", or how it ended), and Cancel or Done. */
@Composable
fun SharingScreen(s: Screen.Sharing, a: DesktopActions) = CenteredPage {
    ShareSendGraph(s.progress, s.end)
    val them = s.progress.owner ?: tr("their phone")
    Guide(s.title ?: if (s.progress.step == Step.RECEIVING) (if (s.progress.files) tr("Sending files to {0}", them) else tr("Sending to {0}", them)) else tr("Confirm on {0}", them))
    if (s.end == null) Secondary(tr("Cancel"), { a.done() }) else Primary(tr("Done"), { a.done() })
}

/**
 * This computer on the left, the other phone (named by [ShareProgress.owner])
 * on the right, and the link between them. Waiting: that phone pulses with
 * a "?" while its user confirms. Receiving: logins flow to it, with the bar
 * it reports. Under it three steps (scanned, their OK, sent), ticked as
 * they pass. [end]: null while running, true done, false failed.
 */
@Composable
fun ShareSendGraph(p: ShareProgress, end: Boolean?) {
    val gold = MaterialTheme.colorScheme.primary
    val grey = MaterialTheme.colorScheme.onSurfaceVariant
    val red = MaterialTheme.colorScheme.error
    val running = end == null
    val done = end == true
    val failed = end == false
    val waiting = running && p.step != Step.RECEIVING
    val lineColor by animateColorAsState(when { done -> linkedGreen; failed -> red; else -> gold }, label = "line")
    val t = rememberInfiniteTransition(label = "send")
    val travel by t.animateFloat(0f, 1f, infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Restart), label = "travel")
    val pulse by t.animateFloat(1f, 1.12f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "pulse")
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp),
        modifier = Modifier.semantics {
            contentDescription = if (p.step == Step.RECEIVING) (if (failed) tr("Sending, {0} of {1}, failed", p.done, p.total) else tr("Sending, {0} of {1}", p.done, p.total))
                else if (failed) tr("Waiting for their OK, failed") else tr("Waiting for their OK")
        }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Node(Icons.Computer, if (done) linkedGreen else gold)
            Box(Modifier.width(120.dp).height(56.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxWidth().height(56.dp)) {
                    val y = size.height / 2
                    val a = Offset(6.dp.toPx(), y); val b = Offset(size.width - 6.dp.toPx(), y)
                    if (failed) drawLine(lineColor, a, b, 2.dp.toPx(), StrokeCap.Round,
                        PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 6.dp.toPx())))
                    else drawLine(lineColor, a, b, 3.dp.toPx(), StrokeCap.Round)
                    // Logins flow from this computer to the phone.
                    if (running && p.step == Step.RECEIVING) for (i in 0 until 3) {
                        val f = (travel + i / 3f) % 1f
                        drawCircle(gold, 4.dp.toPx(), a + (b - a) * f)
                    }
                }
                if (failed) Icon(Icons.Cancel, null, tint = red, modifier = Modifier.size(26.dp)
                    .background(MaterialTheme.colorScheme.surface, CircleShape))
            }
            Node(Icons.Phone, when { done -> linkedGreen; failed -> grey; else -> gold },
                scale = if (waiting) pulse else 1f,
                badge = when { done -> Icons.CheckCircle; waiting -> Icons.Help; else -> null },
                badgeTint = if (done) linkedGreen else gold, label = p.owner)
        }
        if (p.step == Step.RECEIVING && p.total > 0 && !failed) {
            val f by animateFloatAsState(if (done) 1f else p.done.toFloat() / p.total, tween(250), label = "bar")
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LinearProgressIndicator(progress = { f }, modifier = Modifier.width(220.dp).height(6.dp),
                    color = if (done) linkedGreen else gold, strokeCap = StrokeCap.Round)
                Text("${if (done) p.total else p.done} / ${p.total}", style = MaterialTheme.typography.labelMedium, color = grey)
            }
        }
        Steps(if (p.step == Step.RECEIVING) 2 else 1, end)
    }
}

@Composable
private fun Node(icon: ImageVector, tint: Color, scale: Float = 1f, badge: ImageVector? = null, badgeTint: Color = tint,
                 label: String? = null) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(72.dp).scale(scale)) {
            Box(Modifier.size(72.dp).border(2.dp, tint, CircleShape), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = tint, modifier = Modifier.size(34.dp))
            }
            if (badge != null) Icon(badge, null, tint = badgeTint, modifier = Modifier.size(24.dp).align(Alignment.TopEnd)
                .background(MaterialTheme.colorScheme.surface, CircleShape))
        }
        Text(label ?: "", Modifier.width(96.dp).padding(top = 4.dp), style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Scanned, their OK, sent: ticked when past, gold now, red where it failed. */
@Composable
private fun Steps(now: Int, end: Boolean?) {
    val gold = MaterialTheme.colorScheme.primary
    val grey = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    Row(verticalAlignment = Alignment.CenterVertically) {
        listOf(Icons.QrScan to tr("Scanned"), Icons.Check to tr("Their OK"), Icons.Download to tr("Sent")).forEachIndexed { i, (icon, name) ->
            if (i > 0) Box(Modifier.width(28.dp).height(2.dp).background(if (i <= now) gold else grey))
            val passed = i < now || end == true
            val here = i == now && end != true
            val tint = when {
                passed -> linkedGreen
                here && end == false -> MaterialTheme.colorScheme.error
                here -> gold
                else -> grey
            }
            Box(Modifier.size(34.dp).border(2.dp, tint, CircleShape)
                .background(if (passed) linkedGreen.copy(alpha = 0.15f) else Color.Transparent, CircleShape),
                contentAlignment = Alignment.Center) {
                Icon(if (passed) Icons.Check else if (here && end == false) Icons.Close else icon, name,
                    tint = tint, modifier = Modifier.size(18.dp))
            }
        }
    }
}
