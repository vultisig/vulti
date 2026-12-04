// The agent's access sheet and banner (docs/APP-UI.md "Agent access"), as
// apple/Shared/UI/AgentViews.swift on the Mac.
package com.vulti.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.vulti.desktop.core.AgentAsk
import com.vulti.desktop.core.AgentGrantLine
import com.vulti.desktop.core.AgentLogin
import com.vulti.desktop.core.DesktopActions
import java.text.DateFormat
import java.util.Date

/** The times the sheet offers, in minutes. */
private val AGENT_MINUTES = listOf(15, 30, 60, 120)
private val AGENT_TIMES = listOf("15 minutes", "30 minutes", "1 hour", "2 hours")

/** "Let an agent change passwords?": which logins, for how long. */
@Composable
fun AgentAccessSheet(ask: AgentAsk, a: DesktopActions) = Overlay({ a.declineAgent() }, width = 520.dp) {
    var chosen by remember(ask) { mutableStateOf(ask.suggested) }
    var time by remember(ask) { mutableStateOf(1) }
    var filter by remember(ask) { mutableStateOf("") }
    val f = filter.trim().lowercase()
    val shown = if (f.isEmpty()) ask.logins else ask.logins.filter { f in it.site.lowercase() || f in it.username.lowercase() }
    Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp).testTag("agentAccess"),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Let an agent change passwords?", style = MaterialTheme.typography.titleLarge)
        if (ask.reason.isNotEmpty()) Hint("The agent says: “${ask.reason}”")
        Text("It can change the passwords of the logins you pick, through the Vulti extension. It never sees a password. " +
            "Each new password waits as a pending save until the agent confirms the site took it.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedTextField(filter, { filter = it }, Modifier.weight(1f), placeholder = { Text("Filter") }, singleLine = true)
            TextButton({ chosen = ask.suggested }, enabled = ask.suggested.isNotEmpty()) { Text("At risk") }
            TextButton({ chosen = chosen + shown.map { it.id } }) { Text("All") }
            TextButton({ chosen = chosen - shown.map { it.id }.toSet() }) { Text("None") }
        }
    }
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp).padding(horizontal = 12.dp)) {
        items(shown, key = { it.id }) { l ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(l.id in chosen, { on -> chosen = if (on) chosen + l.id else chosen - l.id }, Modifier.testTag("agent-${l.id}"))
                Column(Modifier.weight(1f)) {
                    Text(l.site, style = MaterialTheme.typography.bodyLarge)
                    val line = listOfNotNull(l.username.takeIf { it.isNotEmpty() }) + agentFlags(l)
                    if (line.isNotEmpty()) Text(line.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Segments(AGENT_TIMES, time, { time = it }, "agentTime")
            Spacer(Modifier.width(12.dp))
            Text("${chosen.size} of ${ask.logins.size}", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Primary("Allow", { a.answerAgent(chosen, AGENT_MINUTES[time]) }, Modifier.testTag("agentAllow"), enabled = chosen.isNotEmpty())
        Secondary("Cancel", { a.declineAgent() })
    }
}

/** What is wrong with a login's password, as the sheet lists it. */
fun agentFlags(l: AgentLogin): List<String> =
    (if (l.weak) listOf("weak") else emptyList()) + (if (l.reused) listOf("reused") else emptyList()) + (if (l.old) listOf("${l.ageDays} days old") else emptyList())

/** Over the list while an agent may change passwords: how many, until when, and End. */
@Composable
fun AgentBanner(g: AgentGrantLine, a: DesktopActions) {
    Row(Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 6.dp).testTag("agentBanner"), verticalAlignment = Alignment.CenterVertically) {
        Text(agentBannerLine(g), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.tertiary)
        Small("End", { a.endAgent() })
    }
}

fun agentBannerLine(g: AgentGrantLine): String =
    "An agent may change ${g.logins} ${if (g.logins == 1) "password" else "passwords"} until ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(g.untilMs))}."
