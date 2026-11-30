// The vault list's long-list parts (docs/APP-UI.md "Long lists"): Recent,
// letter sections under sticky headers, site rows, the letter index down the
// trailing edge, and the site page. Which rows go where is in the engine's
// ListModel.kt (shared with Android).
@file:OptIn(ExperimentalFoundationApi::class)

package com.vulti.desktop.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.UiState
import com.vulti.engine.shownSite
import com.vulti.engine.INDEX_FROM
import com.vulti.engine.ListRow
import com.vulti.engine.ListSection
import com.vulti.engine.accountsLine
import com.vulti.engine.rowCount
import com.vulti.engine.siteLogins
import kotlinx.coroutines.launch
import uniffi.vulti_ffi.Entry

/**
 * The list with the letter index over its trailing edge, when [sections]
 * hold [INDEX_FROM] rows or more. [lead]: the list's items above Recent
 * (banners); [recentRows]: Recent's rows (its header is one more item).
 */
@Composable
internal fun LongListBox(sections: List<ListSection>, lead: Int, recentRows: Int, list: @Composable (LazyListState) -> Unit) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val letters = if (rowCount(sections) >= INDEX_FROM) sections.map { it.letter } else emptyList()
    val at = remember(sections, lead, recentRows) { headerIndexes(sections, lead, recentRows) }
    Box(Modifier.fillMaxSize()) {
        list(listState)
        if (letters.isNotEmpty()) {
            LetterIndex(letters, Modifier.align(Alignment.CenterEnd)) { l ->
                at[l]?.let { i -> scope.launch { listState.scrollToItem(i) } }
            }
        }
    }
}

/** Each section header's item index in the list [longListItems] fills. */
private fun headerIndexes(sections: List<ListSection>, lead: Int, recentRows: Int): Map<String, Int> {
    var i = lead + if (recentRows > 0) recentRows + 1 else 0
    return sections.associate { s -> (s.letter to i).also { i += 1 + s.rows.size } }
}

/** Recent (when there is any), then the letter sections, each under a sticky header. [row] draws one entry's row. */
internal fun LazyListScope.longListItems(recent: List<Entry>, sections: List<ListSection>, row: @Composable (Entry) -> Unit,
                                         openSite: (ListRow.Site) -> Unit) {
    if (recent.isNotEmpty()) {
        stickyHeader(key = "header:recent") { ListHeader("Recent", "header-recent") }
        items(recent, key = { "recent:" + it.id }) { e -> row(e) }
    }
    for (s in sections) {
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
}

/** A section's header: "Recent" or its letter, over the rows as they scroll under it. */
@Composable
private fun ListHeader(text: String, tag: String) {
    Text(text, Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
        .padding(start = 8.dp, end = 8.dp, top = 12.dp, bottom = 4.dp).semantics { heading() }.testTag(tag),
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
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

/** The letters present, down the trailing edge: click one, or drag along them, to jump to its section. */
@Composable
private fun LetterIndex(letters: List<String>, modifier: Modifier = Modifier, jump: (String) -> Unit) {
    BoxWithConstraints(modifier.fillMaxHeight().width(20.dp).testTag("letter-index"), contentAlignment = Alignment.Center) {
        val rowHeight = min(16.dp, maxHeight / letters.size)
        Column(
            Modifier.height(rowHeight * letters.size).fillMaxWidth()
                .semantics { contentDescription = "Letter index" }
                .pointerInput(letters) {
                    var last: String? = null
                    fun pick(y: Float) {
                        val i = (y / size.height * letters.size).toInt().coerceIn(0, letters.size - 1)
                        if (letters[i] != last) { last = letters[i]; jump(letters[i]) }
                    }
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        down.consume()
                        pick(down.position.y)
                        while (true) {
                            val ev = awaitPointerEvent()
                            val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!c.pressed) break
                            c.consume()
                            pick(c.position.y)
                        }
                        last = null
                    }
                },
            verticalArrangement = Arrangement.Center,
        ) {
            letters.forEach { l ->
                Box(Modifier.height(rowHeight).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(l, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

/** A site row's page: its logins by username, with their shared and decoy labels; each opens its own detail. */
@Composable
fun SitePage(host: String, state: UiState, a: DesktopActions) {
    val logins = remember(state.entries, host) { siteLogins(state.entries, host) }
    BarPage(title = logins.firstOrNull()?.host?.let(::shownSite) ?: host, leading = { BackArrow(a) }) {
        if (logins.isEmpty()) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Hint("Deleted") }; return@BarPage }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = Gutter, end = Gutter, bottom = 24.dp)) {
            items(logins, key = { it.id }) { e ->
                val shared = e.passkey == null && e.id in state.sharedIds
                val inDecoy = e.id in state.decoyIds
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { a.openDetail(e.id) }
                        .padding(horizontal = 8.dp, vertical = 14.dp).testTag("login-${e.id}"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(e.username.ifEmpty { DASH }, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (shared) RowLabel(SHARED)
                        if (inDecoy) RowLabel(DECOY)
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            }
        }
    }
}
