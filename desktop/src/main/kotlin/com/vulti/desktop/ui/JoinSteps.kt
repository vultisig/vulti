// Setup and Add device (docs/APP-UI.md "Joining"): the run as numbered steps,
// the same as the phones show (Android's ui/JoinSteps.kt).
package com.vulti.desktop.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vulti.engine.JoinProgress
import com.vulti.engine.JoinProgress.Step.State
import com.vulti.engine.tr

/**
 * Setup and Add device: the run as numbered steps, one per device, under a
 * progress bar (APP-UI.md "Joining"), as on the phones and the Mac. A step ticks,
 * with the device's name, when that device joins (the new device in Add
 * device once its key pieces are handed out); the step under way shows a spinner.
 */
@Composable
fun JoinSteps(join: JoinProgress) {
    val steps = join.steps()
    val done = join.stepsDone()
    val progress = animateFloatAsState(done.toFloat() / steps.size, tween(400), label = "joinProgress").value
    Column(Modifier.widthIn(max = 320.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(if (done == steps.size) tr("All {0} devices joined", steps.size) else tr("Step {0} of {1}", done + 1, steps.size),
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth())
        }
        steps.forEachIndexed { i, step -> StepRow(i + 1, steps.size, step) }
    }
}

@Composable
private fun StepRow(n: Int, total: Int, step: JoinProgress.Step) {
    val label = tr("Step {0} of {1}", n, total) + ", " + step.title + if (step.detail.isEmpty()) "" else ", ${step.detail}"
    Row(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Badge(n, step.state)
        Column(Modifier.weight(1f)) {
            Text(step.title, style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (step.state == State.NEXT) FontWeight.Normal else FontWeight.Medium,
                color = if (step.state == State.NEXT) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (step.detail.isNotEmpty()) Text(step.detail, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (step.state == State.NOW) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
    }
}

@Composable
private fun Badge(n: Int, state: State) {
    val gold = MaterialTheme.colorScheme.primary
    val grey = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
    val fill = animateColorAsState(if (state == State.DONE) gold else Color.Transparent, tween(300), label = "badgeFill").value
    Box(Modifier.size(28.dp).background(fill, CircleShape).border(2.dp, if (state == State.NEXT) grey else gold, CircleShape),
        contentAlignment = Alignment.Center) {
        if (state == State.DONE) Icon(Icons.Check, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onPrimary)
        else Text("$n", style = MaterialTheme.typography.titleSmall,
            color = if (state == State.NEXT) MaterialTheme.colorScheme.onSurfaceVariant else gold)
    }
}
