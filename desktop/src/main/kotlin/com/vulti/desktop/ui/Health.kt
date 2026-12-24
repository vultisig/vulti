// Password health (docs/APP-UI.md "Password health"), unlocked only: the
// list's "Password health" row and page, the flags on a login's detail,
// "Change password on site", and the breach check's switch in Settings.
// The same words as the Apple and Android apps.
package com.vulti.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.UiState
import com.vulti.engine.shownSite
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.LoginHealth
import uniffi.vulti_ffi.PasswordHealth
import uniffi.vulti_ffi.openSiteUrl
import com.vulti.engine.tr
import com.vulti.engine.Words
import com.vulti.engine.trn
import com.vulti.engine.shown
import com.vulti.engine.say

object HealthWords {
    val TITLE: String get() = tr("Password health")
    val CHANGE: String get() = tr("Change password on site")
    val BREACH_SWITCH: String get() = tr("Check for breached passwords")
    val BREACH_FOOTER: String get() = tr("Sends Have I Been Pwned the first 5 characters of each password's SHA-1 hash, never the password, and compares the rest here.")
    val AFTER_CHANGE: String get() = tr("After changing it on the site, Edit this login to save the new password.")
    val OLD: String get() = tr("Unchanged for over a year")
    val NO_TOTP: String get() = tr("No one-time code")
    val TURN_ON: String get() = tr("Turn on the breach check in Settings.")
    val BREACH_INCOMPLETE: String get() = tr("Breach check incomplete: some passwords could not be checked. Logins without a breach warning may still be breached.")
    val RETIRE: String get() = tr("Retire")

    /** "Not used since March 2026" (SPEC.md 6.28). */
    fun unused(since: ULong): String =
        tr("Not used since {0}", monthYear(java.util.Date(since.toLong() * 1000)))

    /** "March 2026", in the order the language writes it. */
    private fun monthYear(at: java.util.Date): String {
        val lang = Words.language
        val pattern = when (lang) {
            "ja", "zh-Hans" -> "yyyy年M月"
            "ko" -> "yyyy년 M월"
            "es", "pt-BR" -> "MMMM 'de' yyyy"
            else -> "MMMM yyyy"
        }
        return java.text.SimpleDateFormat(pattern, if (lang == "en") java.util.Locale.getDefault() else java.util.Locale.forLanguageTag(lang)).format(at)
    }

    fun breached(n: ULong) = trn(n.toLong(), "Seen {0} times in leaked password lists")
    fun reused(n: UInt) = trn(n.toInt() - 1, "Also used on {0} other logins")

    /** Every line for one login, most serious first; true = serious. */
    fun lines(h: LoginHealth): List<Pair<String, Boolean>> = buildList {
        if (h.breaches > 0uL) add(breached(h.breaches) to true)
        if (h.reused > 0u) add(reused(h.reused) to true)
        h.weak?.let { add(tr("Weak. {0}", say(it)) to true) }
        if (h.old) add(OLD to false)
        if (h.noTotp) add(NO_TOTP to false)
        if (h.unusedSince > 0uL) add(unused(h.unusedSince) to false)
    }

    fun summary(r: PasswordHealth): String = when (r.atRisk) {
        0u -> tr("No password needs changing.")
        else -> trn(r.atRisk.toInt(), "{0} of {1} logins need a new password.", r.checked)
    }
}

/** The page's issues, in its order. */
enum class HealthIssue(private val en: String) {
    BREACHED(shown("Breached")), REUSED(shown("Reused")), WEAK(shown("Weak")), OLD(shown("Old")), NO_TOTP(shown("No one-time code")),
    UNUSED(shown("Not used in 6 months"));

    val title: String get() = say(en)

    fun has(h: LoginHealth): Boolean = when (this) {
        BREACHED -> h.breaches > 0uL
        REUSED -> h.reused > 0u
        WEAK -> h.weak != null
        OLD -> h.old
        NO_TOTP -> h.noTotp
        UNUSED -> h.unusedSince > 0uL
    }

    fun count(r: PasswordHealth): UInt = when (this) {
        BREACHED -> r.breached
        REUSED -> r.reused
        WEAK -> r.weak
        OLD -> r.old
        NO_TOTP -> r.noTotp
        UNUSED -> r.unused
    }
}

/** The vault list's row: "Password health" and how many logins want a new password. */
@Composable
fun HealthBanner(h: PasswordHealth, a: DesktopActions) {
    Surface(onClick = { a.openHealth() }, shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("health")) {
        Row(Modifier.padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (h.atRisk > 0u) Icons.Alert else Icons.CheckCircle, contentDescription = null,
                tint = if (h.atRisk > 0u) reviewAmber else MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(16.dp))
            Text(HealthWords.TITLE, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            if (h.atRisk > 0u) Text("${h.atRisk}", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** "Change password on site": the login's login page, or https://<host>/, in the default browser. Nothing without either. */
@Composable
fun ChangePasswordButton(e: Entry, a: DesktopActions, modifier: Modifier = Modifier) {
    val url = openSiteUrl(e.host, e.loginUrl) ?: return
    TextButton(onClick = { a.openSite(url) }, modifier = modifier, contentPadding = PaddingValues(horizontal = 8.dp)) {
        Text(HealthWords.CHANGE)
    }
}

/** The page: flagged logins grouped by issue, with counts. */
@Composable
fun HealthScreen(state: UiState, a: DesktopActions) {
    val r = state.health
    val byId = state.entries.associateBy { it.id }
    BarPage(title = HealthWords.TITLE, leading = { BackArrow(a) }) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = Gutter, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (r == null) return@LazyColumn
            item(key = "summary") {
                Column(Modifier.padding(horizontal = 4.dp)) {
                    Text(HealthWords.summary(r), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!state.breachCheck) Hint(HealthWords.TURN_ON, align = androidx.compose.ui.text.style.TextAlign.Start)
                    if (state.breachIncomplete) {
                        Text(HealthWords.BREACH_INCOMPLETE, style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
                        TextButton({ a.retryBreachCheck() }) { Text(tr("Try again")) }
                    }
                }
            }
            state.agentRelay?.let { relay ->
                if (r.logins.isNotEmpty()) item(key = "agent") { AgentSetupCard(relay, a) }
            }
            for (issue in HealthIssue.entries) {
                val logins = r.logins.filter { issue.has(it) }.mapNotNull { h -> byId[h.id]?.let { it to h } }
                if (logins.isEmpty()) continue
                item(key = "issue:${issue.name}") { SectionHeader("${issue.title} (${issue.count(r)})") }
                item(key = "list:${issue.name}") {
                    VCard {
                        logins.forEachIndexed { i, (e, h) ->
                            if (i > 0) CardDivider()
                            HealthRow(e, h, issue, a)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HealthRow(e: Entry, h: LoginHealth, issue: HealthIssue, a: DesktopActions) {
    val extra = when (issue) {
        HealthIssue.BREACHED -> HealthWords.breached(h.breaches)
        HealthIssue.REUSED -> HealthWords.reused(h.reused)
        HealthIssue.UNUSED -> HealthWords.unused(h.unusedSince)
        else -> null
    }
    var retiring by remember { mutableStateOf(false) }
    val sub = listOfNotNull(e.username.ifEmpty { null }, extra).joinToString(" · ")
    Column(Modifier.fillMaxWidth().clickable { a.openDetail(e.id) }.padding(start = Gutter, end = 8.dp, top = 12.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(shownSite(e.host).ifEmpty { DASH }, style = MaterialTheme.typography.bodyLarge)
                if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // Unused: suggest Retire (SPEC.md 6.28), confirmed first.
        if (issue == HealthIssue.UNUSED) TextButton(onClick = { retiring = true }, Modifier.padding(top = 2.dp).testTag("retire:${e.id}"),
            contentPadding = PaddingValues(horizontal = 8.dp)) { Text(HealthWords.RETIRE) }
        else if (issue != HealthIssue.NO_TOTP) ChangePasswordButton(e, a, Modifier.padding(top = 2.dp))
    }
    if (retiring) Confirm(tr("Retire {0}?", shownSite(e.host)), RETIRE_LINE, tr("Retire"), destructive = false,
        onConfirm = { retiring = false; a.setRetired(e.id, true) }, onDismiss = { retiring = false })
}

/** On a login's detail: what is wrong with it, and "Change password on site". */
@Composable
fun HealthCard(e: Entry, h: LoginHealth?, a: DesktopActions) {
    val lines = h?.let { HealthWords.lines(it) } ?: emptyList()
    val url = openSiteUrl(e.host, e.loginUrl)
    if (lines.isEmpty() && url == null) return
    VCard {
        Column(Modifier.padding(horizontal = Gutter, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            lines.forEach { (text, serious) ->
                Row(verticalAlignment = Alignment.Top) {
                    Icon(Icons.Alert, contentDescription = null, Modifier.size(18.dp).padding(top = 2.dp),
                        tint = if (serious) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(8.dp))
                    Text(text, style = MaterialTheme.typography.bodyMedium,
                        color = if (serious) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (url != null) {
                ChangePasswordButton(e, a)
                Text(HealthWords.AFTER_CHANGE, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/**
 * Let an agent change them (docs/APP-UI.md "Password health"): Claude Code,
 * Codex or another MCP client; the prompt to copy names this copy's
 * vulti-relay, started as `vulti-relay mcp`.
 */
@Composable
private fun AgentSetupCard(relay: String, a: DesktopActions) {
    var kind by remember { mutableStateOf(0) }
    val setup = com.vulti.desktop.core.AgentMcpLocal.Setup.entries[kind]
    val prompt = setup.prompt(relay)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionHeader(tr("Let an agent change them"))
        VCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Segments(com.vulti.desktop.core.AgentMcpLocal.Setup.entries.map { say(it.title) }, kind, { kind = it }, "agentKind")
                Text(tr("1. Copy this to your agent. It installs Vulti's MCP server, then changes them."), style = MaterialTheme.typography.bodyMedium)
                androidx.compose.foundation.text.selection.SelectionContainer {
                    Text(prompt, Modifier.testTag("agentPrompt"), style = MaterialTheme.typography.bodySmall,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                }
                Secondary(tr("Copy prompt"), { a.copy(prompt, false) })
                Text(tr("2. Keep Vulti unlocked. When Vulti asks which logins the agent may change, pick them, and Allow."),
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

