// Password health (docs/APP-UI.md "Password health"), unlocked only: the
// list's "Password health" row and page, the flags on a login's detail,
// "Change password on site", and the breach check's switch in Settings.
// The same words as the Apple apps (HealthViews.swift).
@file:OptIn(ExperimentalMaterial3Api::class)

package com.vulti.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.LoginHealth
import uniffi.vulti_ffi.PasswordHealth
import uniffi.vulti_ffi.openSiteUrl
import com.vulti.engine.shownSite
import com.vulti.engine.say
import com.vulti.engine.shown
import com.vulti.engine.trn
import com.vulti.engine.tr

object HealthWords {
    val TITLE: String get() = tr("Password health")
    val CHANGE: String get() = tr("Change password on site")
    val BREACH_SWITCH: String get() = tr("Check for breached passwords")
    val BREACH_INCOMPLETE: String get() = tr("Breach check incomplete: some passwords could not be checked. Logins without a breach warning may still be breached.")
    val BREACH_FOOTER: String get() = tr("Sends Have I Been Pwned the first 5 characters of each password's SHA-1 hash, never the password, and compares the rest here.")
    val AFTER_CHANGE: String get() = tr("After changing it on the site, Edit this login to save the new password.")
    val OLD: String get() = tr("Unchanged for over a year")
    val NO_TOTP: String get() = tr("No one-time code")
    val RETIRE: String get() = tr("Retire")
    val RETIRE_LINE: String get() = tr("Retire it if the account is gone or you no longer use it. It leaves the list, Get and AutoFill, and stays under Retired.")

    /** "Not used since March 2026" (SPEC.md 6.28). */
    fun unused(since: ULong): String =
        tr("Not used since {0}", java.util.Locale.getDefault().let { l ->
            // Month and year in the language's own order.
            java.text.SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(l, "MMMMyyyy"), l).format(java.util.Date(since.toLong() * 1000)) })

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

    fun summary(r: PasswordHealth): String = if (r.atRisk == 0u) tr("No password needs changing.")
        else trn(r.atRisk.toInt(), "{0} of {1} logins need a new password.", r.checked)
}

/** The page's issues, in its order. */
enum class HealthIssue(private val en: String) {
    BREACHED(shown("Breached")), REUSED(shown("Reused")), WEAK(shown("Weak")), OLD(shown("Old")),
    NO_TOTP(shown("No one-time code")), UNUSED(shown("Not used in 6 months"));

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
fun HealthBanner(h: PasswordHealth, a: Actions) {
    Surface(
        onClick = { a.openHealth() },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 8.dp),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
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
fun ChangePasswordButton(e: Entry, a: Actions, modifier: Modifier = Modifier) {
    val url = openSiteUrl(e.host, e.loginUrl) ?: return
    TextButton(onClick = { a.openSite(url) }, modifier = modifier, contentPadding = PaddingValues(horizontal = 8.dp)) {
        Text(HealthWords.CHANGE)
    }
}

/** The page: flagged logins grouped by issue, with counts. */
@Composable
fun HealthScreen(state: UiState, a: Actions) {
    val r = state.health
    val byId = state.entries.associateBy { it.id }
    Scaffold(topBar = {
        TopAppBar(title = { Text(HealthWords.TITLE) },
            navigationIcon = { IconButton(onClick = { a.back() }) { Icon(Icons.Back, contentDescription = tr("Back")) } })
    }) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
            contentPadding = PaddingValues(horizontal = Gutter, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (r == null) return@LazyColumn
            item(key = "summary") {
                Column(Modifier.padding(horizontal = 8.dp)) {
                    Text(HealthWords.summary(r), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!state.breachCheck) Text(tr("Turn on the breach check in Settings."), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (state.breachIncomplete) {
                        Text(HealthWords.BREACH_INCOMPLETE, style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
                        TextButton({ a.retryBreachCheck() }) { Text(tr("Try again")) }
                    }
                }
            }
            for (issue in HealthIssue.entries) {
                val logins = r.logins.filter { issue.has(it) }.mapNotNull { h -> byId[h.id]?.let { it to h } }
                if (logins.isEmpty()) continue
                item(key = "issue:${issue.name}") {
                    Text("${issue.title} (${issue.count(r)})", Modifier.padding(start = 8.dp, top = 12.dp).semantics { heading() },
                        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                }
                item(key = "list:${issue.name}") {
                    RowCard {
                        logins.forEachIndexed { i, (e, h) ->
                            if (i > 0) RowDivider()
                            HealthRow(e, h, issue, a)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HealthRow(e: Entry, h: LoginHealth, issue: HealthIssue, a: Actions) {
    val extra = when (issue) {
        HealthIssue.BREACHED -> HealthWords.breached(h.breaches)
        HealthIssue.REUSED -> HealthWords.reused(h.reused)
        HealthIssue.UNUSED -> HealthWords.unused(h.unusedSince)
        else -> null
    }
    val sub = listOfNotNull(e.username.ifEmpty { null }, extra).joinToString(" · ")
    Column(Modifier.fillMaxWidth().clickable { a.openDetail(e.id) }.padding(start = Gutter, end = 8.dp, top = 12.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(shownSite(e.host).ifEmpty { "—" }, style = MaterialTheme.typography.bodyLarge)
                if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (issue == HealthIssue.UNUSED) TextButton(onClick = { a.retire(e.id) }, Modifier.padding(top = 2.dp),
            contentPadding = PaddingValues(horizontal = 8.dp)) { Text(HealthWords.RETIRE) }
        else if (issue != HealthIssue.NO_TOTP) ChangePasswordButton(e, a, Modifier.padding(top = 2.dp))
    }
}

/** On a login's detail: what is wrong with it, and "Change password on site". */
@Composable
fun HealthCard(e: Entry, h: LoginHealth?, a: Actions) {
    val lines = h?.let { HealthWords.lines(it) } ?: emptyList()
    val url = openSiteUrl(e.host, e.loginUrl)
    if (lines.isEmpty() && url == null) return
    RowCard {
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
            if ((h?.unusedSince ?: 0uL) > 0uL) {
                Text(HealthWords.RETIRE_LINE, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Settings: the breach check's switch and its one sentence. */
@Composable
fun BreachCheckRow(on: Boolean, a: Actions) {
    Text(HealthWords.TITLE, Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
    ListItem(
        headlineContent = { Text(HealthWords.BREACH_SWITCH) },
        supportingContent = { Text(HealthWords.BREACH_FOOTER) },
        trailingContent = { Switch(checked = on, onCheckedChange = null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.toggleable(value = on, role = Role.Switch) { a.setBreachCheck(it) }.padding(horizontal = 8.dp),
    )
}
