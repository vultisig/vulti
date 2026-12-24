// The vault list's long-list parts (docs/APP-UI.md "Long lists"): Recent,
// letter sections under sticky headers, site rows, the letter tiles of a
// long list, and the site page. Which rows go where is in the engine's
// ListModel.kt (shared with Android).
@file:OptIn(ExperimentalFoundationApi::class)

package com.vulti.desktop.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.ui.semantics.selected
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.UiState
import com.vulti.engine.shownSite
import com.vulti.engine.INDEX_FROM
import com.vulti.engine.ListRow
import com.vulti.engine.ListSection
import com.vulti.engine.accountsLine
import com.vulti.engine.rowCount
import com.vulti.engine.siteLogins
import uniffi.vulti_ffi.Entry
import com.vulti.engine.tr
import com.vulti.engine.trn

/** The open letter tile (docs/APP-UI.md "Long lists"): kept while an entry opens and closes, cleared at lock. */
object OpenLetter {
    var letter by mutableStateOf<String?>(null)
    /** The first tile, every letter's section at once: its key, not its text. */
    const val ALL = "All"
}

/** Recent (when there is any), then the letter sections, each under a sticky header, or for a long list the letter tiles. [row] draws one entry's row. */
internal fun LazyListScope.longListItems(recent: List<Entry>, sections: List<ListSection>, row: @Composable (Entry) -> Unit,
                                         openSite: (ListRow.Site) -> Unit) {
    if (recent.isNotEmpty()) {
        stickyHeader(key = "header:recent") { ListHeader(tr("Recent"), "header-recent", recent = true) }
        items(recent, key = { "recent:" + it.id }) { e -> row(e) }
        // Recent apart from the rest (docs/APP-UI.md "Recent groups").
        item(key = "recent-gap") { Spacer(Modifier.padding(top = RECENT_GROUP_GAP)) }
    }
    if (rowCount(sections) < INDEX_FROM) {
        for (s in sections) section(s, row, openSite)
        return
    }
    // Long: the letters as tiles, and the open one's section under them.
    item(key = "letter-tiles") { LetterTiles(sections) }
    if (OpenLetter.letter == OpenLetter.ALL) for (s in sections) section(s, row, openSite)
    else sections.firstOrNull { it.letter == OpenLetter.letter }?.let { section(it, row, openSite) }
}

/** One letter's section: its sticky header, then its site rows and entries. */
private fun LazyListScope.section(s: ListSection, row: @Composable (Entry) -> Unit, openSite: (ListRow.Site) -> Unit) {
    stickyHeader(key = "section:" + s.letter) { ListHeader(s.letter, "section-" + s.letter) }
    items(s.rows, key = { it.key }) { r ->
        when (r) {
            is ListRow.One -> row(r.entry)
            is ListRow.Site -> {
                SiteRow(r.host, r.logins.size) { openSite(r) }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            }
        }
    }
}

/** A section's header: "Recent" or its letter, over the rows as they scroll under it. */
@Composable
private fun ListHeader(text: String, tag: String, recent: Boolean = false) {
    Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
        .padding(start = 8.dp, end = 8.dp, top = 12.dp, bottom = 4.dp).semantics(mergeDescendants = true) { heading() }.testTag(tag),
        verticalAlignment = Alignment.CenterVertically) {
        if (recent) Icon(Icons.Recent, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(end = 6.dp).size(16.dp))
        Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
    }
}

/** One site's logins as one row: the site and "N accounts". Its labels are on the logins in the site page. */
@Composable
private fun SiteRow(host: String, n: Int, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp).testTag("site-" + host.lowercase()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Monogram(host)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(host, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(accountsLine(n), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
    }
}

/**
 * A long list's letters as tiles, each with how many rows it holds: tap one
 * to open its section under them, again to close it. "All" first opens every section.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LetterTiles(sections: List<ListSection>) {
    val c = MaterialTheme.colorScheme
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 0.dp, vertical = 8.dp).testTag("letter-tiles"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val tiles = listOf(OpenLetter.ALL to rowCount(sections)) + sections.map { it.letter to it.rows.size }
        tiles.forEach { (letter, count) ->
            val on = OpenLetter.letter == letter
            Column(
                Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)).background(if (on) c.primary else c.surfaceContainer)
                    .clickable { OpenLetter.letter = if (on) null else letter }
                    .semantics(mergeDescendants = true) { selected = on }.testTag("tile-$letter"),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(if (letter == OpenLetter.ALL) tr("All") else letter, style = if (letter == OpenLetter.ALL) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold, color = if (on) c.onPrimary else c.primary)
                Text("$count", style = MaterialTheme.typography.labelSmall,
                    color = if (on) c.onPrimary.copy(alpha = 0.8f) else c.onSurfaceVariant)
            }
        }
    }
}

/** A site row's page: its logins, recently used first then by username, with their shared and decoy labels; each opens its own detail. */
@Composable
fun SitePage(host: String, state: UiState, a: DesktopActions) {
    val logins = remember(state.passkeys, state.entries, host, state.recent) {
        if (state.passkeys.of.isEmpty()) siteLogins(state.entries, host, state.recent) else siteLogins(state.passkeys, host, state.recent)
    }
    BarPage(title = logins.firstOrNull()?.host?.let(::shownSite) ?: host, leading = { BackArrow(a) }) {
        if (logins.isEmpty()) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Hint(tr("Deleted")) }; return@BarPage }
        val title = logins.firstOrNull()?.host?.let(::shownSite) ?: host
        val c = MaterialTheme.colorScheme
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = Gutter, end = Gutter, top = 8.dp, bottom = 24.dp)) {
            // The site, big, and how many accounts it has.
            item(key = "header") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)).background(c.primary), contentAlignment = Alignment.Center) {
                        Text(title.take(1).uppercase(), style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold), color = c.onPrimary)
                    }
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text(title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = c.onSurface)
                        Text(trn(logins.size, "{0} accounts"), style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
                    }
                }
            }
            // The accounts on one rounded card, inset like the main list; Recent on its own card
            // above the rest when there are both (docs/APP-UI.md "Recent groups").
            val recentOnes = logins.filter { it.id in state.recent }
            val groups = if (recentOnes.isEmpty() || recentOnes.size == logins.size) listOf(null to logins)
                else listOf(true to recentOnes, false to logins.filter { it.id !in state.recent })
            for ((isRecent, group) in groups) {
              if (isRecent != null) item(key = "group:$isRecent") {
                  RecentGroupHeader(isRecent, if (isRecent) Modifier else Modifier.padding(top = RECENT_GROUP_GAP))
              }
              items(group.size, key = { group[it].id }) { i ->
                val logins = group
                val e = logins[i]
                val shared = e.id in state.sharedIds
                val inDecoy = e.id in state.decoyIds
                val top = if (i == 0) 16.dp else 0.dp
                val bottom = if (i == logins.lastIndex) 16.dp else 0.dp
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(top, top, bottom, bottom)).background(c.surfaceContainerHigh)) {
                    Row(
                        Modifier.fillMaxWidth().clickable { a.openDetail(e.id) }.padding(horizontal = 14.dp, vertical = 12.dp).testTag("login-${e.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(34.dp).clip(androidx.compose.foundation.shape.CircleShape).background(c.primary.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                            Text(e.username.ifEmpty { "?" }.take(1).uppercase(), style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = c.primary)
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            WithRecent(e.id in state.recent) {
                                Text(e.username.ifEmpty { tr("No username") }, style = MaterialTheme.typography.bodyLarge,
                                    color = if (e.username.isEmpty()) c.onSurfaceVariant else c.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Text(siteAccountDetail(e, title), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (e.passkey != null || e.id in state.passkeys.of) Icon(Icons.Key, contentDescription = tr("Passkey"), tint = c.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp).size(18.dp))
                        if (shared || inDecoy) Row(Modifier.padding(start = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (shared) RowLabel(SHARED)
                            if (inDecoy) RowLabel(DECOY)
                        }
                    }
                    if (i != logins.lastIndex) HorizontalDivider(Modifier.padding(start = 60.dp), color = c.outlineVariant.copy(alpha = 0.5f))
                }
              }
            }
        }
    }
}

/** What tells two accounts of the same name apart: another host, when it was added and last changed. */
internal fun siteAccountDetail(e: Entry, title: String): String {
    val fmt = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM)
    fun day(s: ULong) = fmt.format(java.util.Date(s.toLong() * 1000))
    val parts = mutableListOf<String>()
    val shown = shownSite(e.host)
    if (shown != title) parts += shown
    if (e.createdAt > 0u) parts += tr("Added {0}", day(e.createdAt))
    if (e.updatedAt > e.createdAt + 60u) parts += tr("changed {0}", day(e.updatedAt))
    return parts.joinToString(" · ")
}
