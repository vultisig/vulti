// Ask first on the owner's screens (docs/APP-UI.md "Sharing"; SPEC.md 6.33):
// a bot asking for logins, and a bot's Logins choice on its page.
package com.vulti.desktop.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.LoginAskState
import com.vulti.desktop.core.SharedRow
import com.vulti.desktop.core.UiState
import com.vulti.engine.LOGIN_GRANT_MINUTES
import com.vulti.engine.LoginAskWords
import com.vulti.engine.RunningGrant
import com.vulti.engine.shownSite
import java.text.DateFormat
import java.util.Date
import com.vulti.engine.tr

/**
 * "<name> wants 3 logins": the bot's
 * words in quotes, a row per login with a tick box (all ticked), For 1 day
 * / 1 week / 1 month / 1 year, Allow (the user check) and Decline. Allow closes it.
 */
@Composable
fun LoginAskOverlay(s: LoginAskState, a: DesktopActions, nowMs: Long) = Overlay({}, width = 440.dp) {
    val ask = s.ask
    var ticked by remember(ask.id) { mutableStateOf(ask.logins.map { it.id }.toSet()) }
    var choice by remember(ask.id) { mutableStateOf(LoginAskWords.DEFAULT_CHOICE) }
    Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 8.dp).testTag("loginAsk"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(LoginAskWords.title(ask), style = MaterialTheme.typography.titleLarge)
        // The bot's own words, never Vulti's.
        if (ask.reason.isNotEmpty()) Text(LoginAskWords.says(ask), style = MaterialTheme.typography.bodyMedium, fontStyle = FontStyle.Italic,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 300.dp).padding(horizontal = 12.dp)) {
        items(ask.logins, key = { it.id }) { l ->
            val on = l.id in ticked
            Row(Modifier.fillMaxWidth().toggleable(on, role = Role.Checkbox) { ticked = if (it) ticked + l.id else ticked - l.id }
                .testTag("loginTick-${l.id}"), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(on, onCheckedChange = null, Modifier.padding(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(LoginAskWords.rowTitle(l), style = MaterialTheme.typography.bodyLarge)
                    if (LoginAskWords.rowDetail(l).isNotEmpty()) Text(LoginAskWords.rowDetail(l), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    LoginAskWords.codesLine(ask, ticked)?.let {
        Text(it, Modifier.padding(horizontal = 24.dp, vertical = 4.dp).testTag("loginCodes"), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    LoginAskWords.needUnlockLine(s.needUnlock)?.let {
        Text(it, Modifier.padding(horizontal = 24.dp, vertical = 4.dp).testTag("loginNeedUnlock"), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("For||how long"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Segments(LoginAskWords.CHOICES, choice, { choice = it }, "loginFor")
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
        Small(tr("Decline"), { a.declineLoginAsk() }, Modifier.testTag("loginDecline"), enabled = !s.allowing)
        Small(tr("Allow"), { a.allowLoginAsk(ticked, LOGIN_GRANT_MINUTES[choice]) }, Modifier.testTag("loginAllow"), enabled = !s.allowing)
    }
}

/** When a grant ends: "15:40", in this computer's short time, if today; else the date. */
private fun untilTime(g: RunningGrant): String = LoginAskWords.until(g.untilSec, DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(g.untilSec * 1000)))

/**
 * A bot's page, after What <name> gets: Logins, Ask first / Always
 * available and its line; under Ask first the Always available row; each
 * grant running, which lists its logins, with End access.
 */
@Composable
fun BotLoginsSection(m: SharedRow, state: UiState, a: DesktopActions) {
    SectionHeader(tr("Logins"))
    VCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Segments(listOf(tr("Ask first"), tr("Always available")), if (m.askFirst) 0 else 1, { a.setAskFirst(m.id, it == 0) }, "botLogins")
            Text(LoginAskWords.choiceLine(m.name, m.askFirst), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (m.askFirst) {
            val gets = state.botLogins.map { it.id }.toSet()
            CardDivider()
            SettingRow(tr("Always available"), LoginAskWords.alwaysLine(m.openIds.count { it in gets }),
                Modifier.clickable { a.openBotAlways(m.id) }.testTag("botAlways"))
        }
        state.loginGrants.filter { it.memberId == m.id }.forEach { g ->
            CardDivider()
            SettingRow(LoginAskWords.grantLine(g, untilTime(g)), modifier = Modifier.clickable { a.openGrant(m.id, g.id) }.testTag("grant-${g.id}")) {
                Small(tr("End access"), { a.endLoginAccess(g.id) }, Modifier.testTag("endAccess-${g.id}"))
            }
        }
    }
}

/** Under Ask first: the logins the bot gets, each with a switch; on, it stays always available. */
@Composable
fun BotAlwaysScreen(member: String, state: UiState, a: DesktopActions) {
    val m = state.members.firstOrNull { it.id == member }
    BarPage(title = tr("Always available"), leading = { BackArrow(a) }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Gutter).padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (m == null) { Hint(tr("No longer shared with"), Modifier.padding(horizontal = 4.dp, vertical = 8.dp), align = TextAlign.Start); return@Column }
            if (state.botLogins.isEmpty()) Hint(tr("None yet"), Modifier.padding(horizontal = 4.dp, vertical = 8.dp), align = TextAlign.Start)
            else VCard {
                state.botLogins.forEachIndexed { i, l ->
                    if (i > 0) CardDivider()
                    SwitchRow(shownSite(l.host).ifEmpty { DASH }, l.id in m.openIds, detail = l.username.ifEmpty { null }, tag = "always-${l.id}") {
                        a.setAlwaysAvailable(member, l.id, it)
                    }
                }
            }
            Hint(LoginAskWords.ALWAYS_FOOTER, Modifier.padding(horizontal = 4.dp), align = TextAlign.Start)
        }
    }
}

/** A grant running: its logins, by site and username; End access under them. */
@Composable
fun GrantLoginsScreen(member: String, grant: String, state: UiState, a: DesktopActions) {
    val g = state.loginGrants.firstOrNull { it.id == grant && it.memberId == member }
    BarPage(title = g?.let { LoginAskWords.grantLine(it, untilTime(it)) } ?: tr("Ended"), leading = { BackArrow(a) }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Gutter).padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (g == null) { Hint(tr("This access has ended."), Modifier.padding(horizontal = 4.dp, vertical = 8.dp), align = TextAlign.Start); return@Column }
            val byId = state.entries.associateBy { it.id }
            VCard {
                g.ids.mapNotNull { byId[it] }.forEachIndexed { i, e ->
                    if (i > 0) CardDivider()
                    SettingRow(LoginAskWords.rowTitle(e).ifEmpty { DASH }, LoginAskWords.rowDetail(e).ifEmpty { null })
                }
            }
            VCard {
                SettingRow(tr("End access"), titleColor = MaterialTheme.colorScheme.error,
                    modifier = Modifier.clickable { a.endLoginAccess(g.id); a.back() }.testTag("endAccess")) {}
            }
        }
    }
}
