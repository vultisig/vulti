package com.vulti.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vulti.engine.Connections
import com.vulti.engine.NewsList
import com.vulti.engine.UnsyncedList
import com.vulti.engine.newsLabel

// The Inbox (docs/APP-UI.md "Inbox"): what arrived from the other devices,
// what waits here to be saved to the vault, and which devices are connected.

/** The tray at the top right of the locked home and of the list; the number is what waits inside. */
@Composable
internal fun InboxButton(count: Int, a: Actions, modifier: Modifier = Modifier) {
    IconButton(onClick = { a.openInbox() }, modifier = modifier) {
        BadgedBox(badge = { if (count > 0) Badge { Text(if (count > 99) "99+" else "$count") } }) {
            Icon(Icons.Inbox, contentDescription = if (count > 0) "Inbox, $count waiting" else "Inbox")
        }
    }
}

/** [locked]: opened from the locked home; [syncedAtMs]: the last sync over a link, 0 for none. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InboxScreen(arrived: NewsList, waiting: UnsyncedList, connections: List<Connections.Peer>, sharedBy: String?,
                         locked: Boolean, syncedAtMs: Long, a: Actions) {
    val own = waiting.changes.filter { !it.shared }
    val shared = waiting.changes.filter { it.shared }
    Scaffold(topBar = { TopAppBar(title = { Text("Inbox") }, navigationIcon = { BackArrow(a) }) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = Gutter).padding(top = 8.dp, bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---- what the other devices changed or used since this one last had the vault ----
            InboxHeading("Arrived")
            if (arrived.changes.isEmpty() && arrived.used.isEmpty() && arrived.more <= 0) {
                InboxNote(if (locked) "Nothing new from your other devices." else "Everything from your other devices is in your vault.")
            } else {
                if (arrived.changes.isNotEmpty()) UnsyncedGroup(arrived.changes, emptyList(), quiet = true)
                if (arrived.more > 0) Hint(if (arrived.changes.isEmpty()) newsLabel(arrived.more) else "and ${arrived.more} more")
                if (arrived.used.isNotEmpty()) {
                    Hint("Used there")
                    UnsyncedGroup(arrived.used, emptyList(), quiet = true)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Hint("These are in your vault on the other devices.")
                    Hint("Unlock to have them here.")
                }
            }

            // ---- saves made while locked, here or carried for another device, not in the vault yet ----
            InboxHeading("Waiting for your vault")
            if (own.isEmpty() && shared.isEmpty()) {
                InboxNote("Nothing waiting. Saves made while locked wait here until they are in your vault.")
            }
            if (own.isNotEmpty()) UnsyncedGroup(own, unsyncedOwnLines(own.count { it.carried }, own.size))
            if (shared.isNotEmpty()) UnsyncedGroup(shared, unsyncedSharedLines(sharedBy ?: "their owner"))
            if (waiting.more > 0) Hint("and ${waiting.more} more")
            if (locked && (own.isNotEmpty() || arrived.changes.isNotEmpty() || arrived.more > 0)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Word("Unlock", { a.startUnlock() })
                    Word("Scan", { a.startScan() }, icon = Icons.QrScan)
                }
            } else if (locked && shared.isNotEmpty()) Word("Scan", { a.startScan() }, icon = Icons.QrScan)

            // ---- who a session is open with right now, and which way it goes ----
            InboxHeading("Connection")
            if (connections.isEmpty()) InboxNote("Not connected to another device.")
            else InboxCard {
                connections.forEachIndexed { i, p ->
                    if (i > 0) HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
                    Row(Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
                        Spacer(Modifier.width(12.dp))
                        Text(p.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("Connected by ${p.way}", Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (syncedAtMs > 0) Hint("Last synced ${ago(syncedAtMs)}.")
                if (connections.isEmpty()) Hint("Devices connect when Vulti is open on both.")
            }
        }
    }
}

@Composable
private fun InboxHeading(text: String) {
    Text(text, Modifier.fillMaxWidth().widthIn(max = 480.dp).padding(top = 10.dp), style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface)
}

@Composable
private fun InboxCard(content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth().widthIn(max = 480.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) { content() }
}

/** A part with nothing in it: one quiet line in the part's card. */
@Composable
private fun InboxNote(text: String) {
    InboxCard {
        Text(text, Modifier.padding(horizontal = Gutter, vertical = 14.dp), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
