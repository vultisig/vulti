// Ask first on the owner's screens (docs/APP-UI.md "Sharing"; SPEC.md 6.33):
// a bot asking for logins, and a bot's Logins choice on its page.
@file:OptIn(ExperimentalMaterial3Api::class)

package com.vulti.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.vulti.app.Screen
import com.vulti.engine.LOGIN_GRANT_MINUTES
import com.vulti.engine.LoginAskWords
import com.vulti.engine.RunningGrant
import uniffi.vulti_ffi.SharedMember
import com.vulti.engine.tr

/**
 * "<name> wants 3 logins" (APP-UI.md
 * "A bot asking for logins"): the bot's words in quotes, a row per login
 * with a tick box (all ticked), For 1 day / 1 week / 1 month / 1 year, Allow (the
 * user check) and Decline. Allow closes it.
 */
@Composable
internal fun LoginAskScreen(s: Screen.LoginAsk, a: Actions) {
    val ask = s.ask
    var ticked by remember(ask.id) { mutableStateOf(ask.logins.map { it.id }.toSet()) }
    var choice by remember(ask.id) { mutableStateOf(LoginAskWords.DEFAULT_CHOICE) }
    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            // With two vaults: that vault's logo, small, before the title.
            val homes = LocalHomes.current
            if (homes.two) HomeLogo(homes.colourOf(ask.home), Modifier.padding(top = 4.dp).size(24.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(LoginAskWords.title(ask), style = MaterialTheme.typography.headlineSmall)
                // The bot's own words, never Vulti's.
                if (ask.reason.isNotEmpty()) Text(LoginAskWords.says(ask), style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column {
                    ask.logins.forEachIndexed { i, l ->
                        if (i > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
                        // One login has nothing to choose: Allow or Decline is the answer.
                        val choose = ask.logins.size > 1
                        val on = l.id in ticked
                        Row((if (choose) Modifier.toggleable(on, role = Role.Checkbox) { ticked = if (it) ticked + l.id else ticked - l.id } else Modifier)
                            .fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            if (choose) Checkbox(on, onCheckedChange = null)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(LoginAskWords.rowTitle(l).ifEmpty { dash }, style = MaterialTheme.typography.titleMedium)
                                if (LoginAskWords.rowDetail(l).isNotEmpty()) Text(LoginAskWords.rowDetail(l), style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            LoginAskWords.codesLine(ask, ticked)?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("For||how long"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                LoginAskWords.CHOICES.forEachIndexed { i, label ->
                    // No tick: the fill says it, and the words get the room.
                    SegmentedButton(selected = choice == i, onClick = { choice = i }, icon = {},
                        shape = SegmentedButtonDefaults.itemShape(i, LoginAskWords.CHOICES.size)) { Text(label) }
                }
            }
        }
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Primary(tr("Allow"), { a.allowLoginAsk(ticked, LOGIN_GRANT_MINUTES[choice]) }, enabled = !s.allowing)
            Secondary(tr("Decline"), { a.declineLoginAsk() }, enabled = !s.allowing)
        }
    }
}

/** When a grant ends: "15:40", in the phone's time format, if today; else the date. */
@Composable
private fun untilTime(g: RunningGrant): String =
    LoginAskWords.until(g.untilSec, android.text.format.DateFormat.getTimeFormat(LocalContext.current).format(java.util.Date(g.untilSec * 1000)))

/**
 * A bot's page, after What <name> gets: Logins, Ask first / Always
 * available and its line; under Ask first the Always available row; each
 * grant running, which lists its logins, with End access.
 */
@Composable
internal fun BotLoginsSection(m: SharedMember, state: UiState, a: Actions) {
    SectionHeader(tr("Logins"))
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp)) {
        listOf(tr("Ask first") to true, tr("Always available") to false).forEachIndexed { i, (label, on) ->
            SegmentedButton(selected = m.ask == on, onClick = { if (m.ask != on) a.setAskFirst(m.id, on) },
                shape = SegmentedButtonDefaults.itemShape(i, 2)) { Text(label) }
        }
    }
    Text(LoginAskWords.choiceLine(m.name, m.ask), Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (m.ask) {
        val gets = state.botLogins.map { it.id }.toSet()
        ListItem(
            headlineContent = { Text(tr("Always available")) },
            supportingContent = { Text(LoginAskWords.alwaysLine(m.openIds.count { it in gets })) },
            modifier = Modifier.clickable { a.openBotAlways(m.id) }.padding(horizontal = 8.dp),
        )
    }
    state.loginGrants.filter { it.memberId == m.id }.forEach { g ->
        ListItem(
            headlineContent = { Text(LoginAskWords.grantLine(g, untilTime(g))) },
            trailingContent = { TextButton(onClick = { a.endLoginAccess(g.id) }) { Text(tr("End access")) } },
            modifier = Modifier.clickable { a.openGrant(m.id, g.id) }.padding(horizontal = 8.dp),
        )
    }
}

/** Under Ask first: the logins the bot gets, each with a switch; on, it stays always available. */
@Composable
internal fun BotAlwaysList(member: String, state: UiState, a: Actions) {
    val m = state.members.firstOrNull { it.id == member }
    Scaffold(topBar = { TopAppBar(title = { Text(tr("Always available")) }, navigationIcon = { BackArrow(a) }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            if (m == null || state.botLogins.isEmpty()) {
                Text(if (m == null) tr("No longer shared with") else tr("None yet"), Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (m != null) state.botLogins.forEach { l ->
                val on = l.id in m.openIds
                ListItem(
                    headlineContent = { Text(LoginAskWords.site(l.host).ifEmpty { dash }) },
                    supportingContent = if (l.username.isNotEmpty()) ({ Text(l.username) }) else null,
                    trailingContent = { Switch(checked = on, onCheckedChange = null) },
                    modifier = Modifier.selectable(selected = on, role = Role.Switch) { a.setAlwaysAvailable(member, l.id, !on) }.padding(horizontal = 8.dp),
                )
            }
            Text(LoginAskWords.ALWAYS_FOOTER, Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** A grant running: its logins, by site and username; End access under them. */
@Composable
internal fun GrantLoginsList(member: String, grant: String, state: UiState, a: Actions) {
    val g = state.loginGrants.firstOrNull { it.id == grant && it.memberId == member }
    Scaffold(topBar = { TopAppBar(title = { Text(g?.let { LoginAskWords.grantLine(it, untilTime(it)) } ?: tr("Ended")) }, navigationIcon = { BackArrow(a) }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            if (g == null) {
                Text(tr("This access has ended."), Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                return@Column
            }
            val byId = state.entries.associateBy { it.id }
            g.ids.mapNotNull { byId[it] }.forEach { e ->
                ListItem(
                    headlineContent = { Text(LoginAskWords.rowTitle(e).ifEmpty { dash }) },
                    supportingContent = LoginAskWords.rowDetail(e).takeIf { it.isNotEmpty() }?.let { d -> { Text(d) } },
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
            Spacer(Modifier.height(16.dp))
            ListItem(
                headlineContent = { Text(tr("End access"), color = MaterialTheme.colorScheme.error) },
                modifier = Modifier.clickable(role = Role.Button) { a.endLoginAccess(g.id); a.back() }.padding(horizontal = 8.dp),
            )
        }
    }
}
