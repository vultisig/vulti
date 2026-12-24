package com.vulti.app.ui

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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import com.vulti.engine.ShareProgress
import com.vulti.engine.ShareProgress.Step
import com.vulti.engine.tr

/** How the share picture ends: still going, done, or failed at its current step. */
enum class ShareEnd { RUNNING, DONE, FAILED }

/**
 * Taking in shared logins, as a picture (APP-UI.md "Sharing", "On the other
 * person's phone"): this phone, the owner's device, and the link between
 * them. Finding: a dot searches along a dashed line. Waiting: the line is
 * made and the owner's device pulses (they tap Share there). Receiving:
 * logins flow to the phone, with a bar. Under it the three steps, ticked as
 * they pass; a failed one is red, and a failed search shows what to check.
 *
 * [sending]: the same picture on the owner's device, mirrored: this device
 * on the left, the other phone ([ShareProgress.owner] names it) on the
 * right. Waiting: that phone pulses while its user confirms. Receiving:
 * logins flow to it, with the bar it reports.
 */
@Composable
fun ShareGraph(p: ShareProgress, end: ShareEnd, sending: Boolean = false) {
    val gold = MaterialTheme.colorScheme.primary
    val grey = MaterialTheme.colorScheme.onSurfaceVariant
    val red = MaterialTheme.colorScheme.error
    val failed = end == ShareEnd.FAILED
    val done = end == ShareEnd.DONE
    val linked = p.step != Step.FINDING
    val lineColor by animateColorAsState(when {
        done -> linkedGreen
        failed -> red
        linked -> gold
        else -> grey.copy(alpha = 0.4f)
    }, label = "line")
    val t = rememberInfiniteTransition(label = "share")
    val travel by t.animateFloat(0f, 1f, infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Restart), label = "travel")
    val pulse by t.animateFloat(1f, 1.12f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "pulse")
    val running = end == ShareEnd.RUNNING
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp),
        modifier = Modifier.semantics { contentDescription = stepName(p.step, sending).let { if (failed) tr("{0}, failed", it) else it } }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (sending) Node(Icons.Phone, if (done) linkedGreen else if (failed) grey else gold)
            else Node(Icons.Phone, when { done -> linkedGreen; p.step == Step.RECEIVING && running -> gold; else -> grey },
                badge = if (done) Icons.CheckCircle else null, badgeTint = linkedGreen)
            Box(Modifier.width(120.dp).height(56.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxWidth().height(56.dp)) {
                    val y = size.height / 2
                    val a = Offset(6.dp.toPx(), y); val b = Offset(size.width - 6.dp.toPx(), y)
                    if (linked && !failed) drawLine(lineColor, a, b, 3.dp.toPx(), StrokeCap.Round)
                    else drawLine(lineColor, a, b, 2.dp.toPx(), StrokeCap.Round,
                        PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 6.dp.toPx())))
                    if (running) when (p.step) {
                        // Searching: one dot goes out from the phone and back.
                        Step.FINDING -> {
                            val f = if (travel < 0.5f) travel * 2 else (1 - travel) * 2
                            drawCircle(gold, 5.dp.toPx(), a + (b - a) * f)
                        }
                        // Logins flow from the owner's device to the other phone.
                        Step.RECEIVING -> for (i in 0 until 3) {
                            val f = (travel + i / 3f) % 1f
                            drawCircle(gold, 4.dp.toPx(), if (sending) a + (b - a) * f else b + (a - b) * f)
                        }
                        Step.WAITING -> {}
                    }
                }
                if (failed) Icon(Icons.Cancel, null, tint = red, modifier = Modifier.size(26.dp)
                    .background(MaterialTheme.colorScheme.surface, CircleShape))
                else if (p.step == Step.FINDING && running) Icon(Icons.Wifi, null, tint = grey,
                    modifier = Modifier.size(20.dp).offset(y = (-18).dp))
            }
            if (sending) Node(Icons.Phone, when { done -> linkedGreen; failed -> grey; else -> gold },
                scale = if (p.step == Step.WAITING && running) pulse else 1f,
                badge = when { done -> Icons.CheckCircle; p.step == Step.WAITING && running -> Icons.Help; else -> null },
                badgeTint = if (done) linkedGreen else gold, label = p.owner)
            else Node(Icons.Computer, if (linked && !failed || done) gold else grey,
                scale = if (p.step == Step.WAITING && running) pulse else 1f,
                badge = if (p.step == Step.WAITING && running) Icons.Help else null, badgeTint = gold,
                label = p.owner)
        }
        if (p.step == Step.RECEIVING && p.total > 0 && !failed) {
            val f by animateFloatAsState(if (done) 1f else p.done.toFloat() / p.total, tween(250), label = "bar")
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LinearProgressIndicator(progress = { f }, modifier = Modifier.width(220.dp).height(6.dp),
                    color = if (done) linkedGreen else gold, strokeCap = StrokeCap.Round)
                Text("${if (done) p.total else p.done} / ${p.total}", style = MaterialTheme.typography.labelMedium, color = grey)
            }
        }
        Steps(p.step, end, sending)
        if (failed && p.step == Step.FINDING) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Tip(Icons.Wifi, tr("Same Wi-Fi"))
                Tip(Icons.Computer, tr("Code on screen"))
            }
        }
    }
}

private fun stepName(s: Step, sending: Boolean = false) = if (sending) when (s) {
    Step.FINDING -> tr("Scanned")
    Step.WAITING -> tr("Waiting for their OK")
    Step.RECEIVING -> tr("Sending")
} else when (s) {
    Step.FINDING -> tr("Finding")
    Step.WAITING -> tr("Waiting for Share")
    Step.RECEIVING -> tr("Receiving")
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

/** Find, the owner's OK, Receive (sending: scanned, their OK, send): ticked when past, gold now, red if it failed here. */
@Composable
private fun Steps(step: Step, end: ShareEnd, sending: Boolean = false) {
    val gold = MaterialTheme.colorScheme.primary
    val grey = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    Row(verticalAlignment = Alignment.CenterVertically) {
        listOf(Step.FINDING to (if (sending) Icons.QrScan else Icons.Search), Step.WAITING to Icons.Check,
            Step.RECEIVING to Icons.Download).forEachIndexed { i, (s, icon) ->
            if (i > 0) Box(Modifier.width(28.dp).height(2.dp).background(if (s.ordinal <= step.ordinal) gold else grey))
            val passed = s.ordinal < step.ordinal || end == ShareEnd.DONE
            val here = s == step && end != ShareEnd.DONE
            val tint = when {
                passed -> linkedGreen
                here && end == ShareEnd.FAILED -> MaterialTheme.colorScheme.error
                here -> gold
                else -> grey
            }
            Box(Modifier.size(34.dp).border(2.dp, tint, CircleShape)
                .background(if (passed) linkedGreen.copy(alpha = 0.15f) else Color.Transparent, CircleShape),
                contentAlignment = Alignment.Center) {
                Icon(if (passed) Icons.Check else if (here && end == ShareEnd.FAILED) Icons.Close else icon, stepName(s, sending),
                    tint = tint, modifier = Modifier.size(18.dp))
            }
        }
    }
}

/** What to check after a failed search: an icon and two words. */
@Composable
private fun Tip(icon: ImageVector, text: String) {
    Row(Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(50))
        .padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}
