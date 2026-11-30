// The vault list's long-list parts (docs/APP-UI.md "Long lists"): Recent,
// letter sections under sticky headers, site rows, the letter tiles of a
// long list, and the site page. Which rows go where is in the engine's
// ListModel.kt (shared with the desktop app).
@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)

package com.vulti.app.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.size
import androidx.compose.ui.platform.testTag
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
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.vulti.engine.shownSite
import com.vulti.engine.INDEX_FROM
import com.vulti.engine.ListRow
import com.vulti.engine.ListSection
import com.vulti.engine.accountsLine
import com.vulti.engine.rowCount
import com.vulti.engine.siteLogins
import uniffi.vulti_ffi.Entry

/** The open letter tile (docs/APP-UI.md "Long lists"): kept while an entry opens and closes, cleared at lock. */
object OpenLetter {
    var letter by mutableStateOf<String?>(null)
    /** The first tile: every letter's section at once. */
    const val ALL = "All"
}

/** Recent (when there is any), then the letter sections, each under a sticky header, or for a long list the letter tiles. [row] draws one entry's row. */
internal fun LazyListScope.longListItems(recent: List<Entry>, sections: List<ListSection>, row: @Composable (Entry) -> Unit,
                                         openSite: (ListRow.Site) -> Unit) {
    if (recent.isNotEmpty()) {
        stickyHeader(key = "header:recent") { ListHeader("Recent") }
        items(recent, key = { "recent:" + it.id }) { e -> row(e) }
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
    stickyHeader(key = "section:" + s.letter) { ListHeader(s.letter) }
    items(s.rows, key = { it.key }) { r ->
        when (r) {
            is ListRow.One -> row(r.entry)
            is ListRow.Site -> SiteRow(r.host, r.logins.size) { openSite(r) }
        }
    }
}

/** A section's header: "Recent" or its letter, over the rows as they scroll under it. */
@Composable
private fun ListHeader(text: String) {
    Text(text, Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
        .padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

/** One site's logins as one row: the site and "N accounts". Its labels are on the logins in the site page. */
@Composable
private fun SiteRow(host: String, n: Int, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(host) },
        supportingContent = { Text(accountsLine(n)) },
        leadingContent = { Monogram(host) },
        trailingContent = { Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
        modifier = Modifier.clickable(onClick = onClick).padding(horizontal = 4.dp),
    )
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
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("letter-tiles"),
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
                Text(letter, style = if (letter == OpenLetter.ALL) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold, color = if (on) c.onPrimary else c.primary)
                Text("$count", style = MaterialTheme.typography.labelSmall,
                    color = if (on) c.onPrimary.copy(alpha = 0.8f) else c.onSurfaceVariant)
            }
        }
    }
}

/** A site row's page: its logins by username, with their shared and decoy labels; each opens its own detail. */
@Composable
internal fun SitePage(host: String, state: UiState, a: Actions) {
    val logins = remember(state.entries, host) { siteLogins(state.entries, host) }
    Scaffold(topBar = { TopAppBar(title = { Text(logins.firstOrNull()?.host?.let(::shownSite) ?: host) }, navigationIcon = { BackArrow(a) }) }) { padding ->
        if (logins.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Text("Deleted", textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return@Scaffold
        }
        LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            items(logins, key = { it.id }) { e ->
                val shared = e.passkey == null && e.id in state.sharedIds
                val inDecoy = e.id in state.decoyIds
                ListItem(
                    headlineContent = { Text(loginLine(e) ?: dash) },
                    trailingContent = if (shared || inDecoy) ({
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (shared) SharedLabel()
                            if (inDecoy) DecoyLabel()
                        }
                    }) else null,
                    modifier = Modifier.clickable { a.openDetail(e.id) }.padding(horizontal = 4.dp),
                )
            }
        }
    }
}
