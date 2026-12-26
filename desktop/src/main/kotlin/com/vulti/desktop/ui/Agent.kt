// The agent's access sheet and banner (docs/APP-UI.md "Agent access"), as
// apple/Shared/UI/AgentViews.swift on the Mac.
package com.vulti.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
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
import com.vulti.engine.tr
import com.vulti.engine.trn

/** The times the sheet offers, in minutes. */
private val AGENT_MINUTES = listOf(60, 1440, 10080)
private val AGENT_TIMES get() = listOf(tr("1 hour"), tr("1 day"), tr("1 week"))

/** "Let an agent work on your logins?": which logins, for how long. */
@Composable
fun AgentAccessSheet(ask: AgentAsk, a: DesktopActions, lastMinutes: Int = 60) {
    var chosen by remember(ask) { mutableStateOf(ask.suggested) }
    // The time picked last time (a week, usually, for a long cleanup).
    var time by remember(ask) { mutableStateOf(AGENT_MINUTES.indexOf(lastMinutes).coerceAtLeast(0)) }
    var filter by remember(ask) { mutableStateOf("") }
    val f = filter.trim().lowercase()
    val shown = if (f.isEmpty()) ask.logins else ask.logins.filter { f in it.site.lowercase() || f in it.username.lowercase() }
    RequestOverlay({ a.declineAgent() }, tr("Let an agent work on your logins?"),
        notes = listOfNotNull(ask.reason.takeIf { it.isNotEmpty() }?.let { "“$it”" },
            tr("It can sign in, change passwords, and edit labels, notes and 2FA on the logins you tick. It never gets a password, but it can see one filled on a page.")),
        tag = "agentAccess", width = 520.dp, content = {
            Column(Modifier.weight(1f, fill = false), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedTextField(filter, { filter = it }, Modifier.weight(1f), placeholder = { Text(tr("Filter")) }, singleLine = true)
                    TextButton({ chosen = ask.suggested }, enabled = ask.suggested.isNotEmpty()) { Text(tr("At risk")) }
                    TextButton({ chosen = chosen + shown.map { it.id } }) { Text(tr("All")) }
                    TextButton({ chosen = chosen - shown.map { it.id }.toSet() }) { Text(tr("None||untick all")) }
                }
                VCard(Modifier.weight(1f, fill = false)) {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp).padding(vertical = 4.dp)) {
                        items(shown, key = { it.id }) { l ->
                            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = Gutter, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(l.id in chosen, { on -> chosen = if (on) chosen + l.id else chosen - l.id }, Modifier.testTag("agent-${l.id}"))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(l.site, style = MaterialTheme.typography.titleMedium)
                                    val line = listOfNotNull(l.username.takeIf { it.isNotEmpty() }) + agentFlags(l)
                                    if (line.isNotEmpty()) Hint(line.joinToString(" · "), align = TextAlign.Start)
                                }
                            }
                        }
                    }
                }
                Hint(tr("{0} of {1}", chosen.size, ask.logins.size))
            }
            RequestTimes(AGENT_TIMES, time, { time = it }, "agentTime")
        }) {
        Primary(tr("Allow"), { a.answerAgent(chosen, AGENT_MINUTES[time]) }, RequestButton.testTag("agentAllow"), enabled = chosen.isNotEmpty())
        Secondary(tr("Decline"), { a.declineAgent() }, RequestButton)
    }
}

/** What is wrong with a login's password, as the sheet lists it. */
fun agentFlags(l: AgentLogin): List<String> =
    (if (l.weak) listOf(tr("weak")) else emptyList()) + (if (l.reused) listOf(tr("reused")) else emptyList()) + (if (l.old) listOf(trn(l.ageDays, "{0} days old")) else emptyList())

/** Over the list while an agent may change passwords: how many, until when, and End. */
@Composable
fun AgentBanner(g: AgentGrantLine, a: DesktopActions) {
    Row(Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 6.dp).testTag("agentBanner"), verticalAlignment = Alignment.CenterVertically) {
        Text(agentBannerLine(g), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.tertiary)
        Small(tr("End"), { a.endAgent() })
    }
}

fun agentBannerLine(g: AgentGrantLine): String =
    trn(g.logins, "An agent may change {0} passwords until {1}.", DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(g.untilMs)))
