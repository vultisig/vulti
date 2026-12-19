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
internal fun InboxScreen(arrived: NewsList, waiting: UnsyncedList, connections: List<Connections.Peer>,
                         trying: List<Connections.Waiting>, refs: Set<String>?, sharedBy: String?,
                         locked: Boolean, syncedAtMs: Long, a: Actions) {
    // A row whose save has reached the vault since the list was opened goes; saves with no row are counted.
    val still = if (refs == null) waiting.changes else waiting.changes.filter { it.ref.isEmpty() || it.ref in refs }
    val more = if (refs == null) waiting.more else (refs - waiting.changes.map { it.ref }.toSet()).size
    val own = still.filter { !it.shared }
    val shared = still.filter { it.shared }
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
                InboxNote("Nothing new.")
            } else {
                if (arrived.changes.isNotEmpty()) UnsyncedGroup(arrived.changes, emptyList(), quiet = true)
                if (arrived.more > 0) Hint(if (arrived.changes.isEmpty()) newsLabel(arrived.more) else "and ${arrived.more} more")
                if (arrived.used.isNotEmpty()) {
                    Hint("Used there")
                    UnsyncedGroup(arrived.used, emptyList(), quiet = true)
                }
                Hint("Already in your vault. Unlock to have them here.")
            }

            // ---- saves made while locked, here or carried for another device, not in the vault yet ----
            InboxHeading("Waiting for your vault")
            if (own.isEmpty() && shared.isEmpty() && more <= 0) InboxNote("Nothing waiting.")
            if (own.isNotEmpty()) UnsyncedGroup(own, listOf(inboxOwnLine(own.count { it.carried }, own.size)))
            if (shared.isNotEmpty()) UnsyncedGroup(shared, listOf("For ${sharedBy ?: "their owner"}, when their device is unlocked nearby."))
            if (more > 0) Hint(if (own.isEmpty() && shared.isEmpty()) com.vulti.engine.unsyncedLabel(more) else "and $more more")
            if (locked && (own.isNotEmpty() || arrived.changes.isNotEmpty() || arrived.more > 0)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Word("Unlock", { a.startUnlock() })
                    Word("Scan", { a.startScan() }, icon = Icons.QrScan)
                }
            } else if (locked && shared.isNotEmpty()) Word("Scan", { a.startScan() }, icon = Icons.QrScan)

            // ---- who a session is open with right now and which way it goes; then the devices this one keeps trying ----
            InboxHeading("Connection")
            val rows = connections.map { Triple(it.name, true, "Connected (${it.way})") } +
                trying.map { Triple(inboxDeviceName(it), false, inboxSaid(it)) }
            if (rows.isEmpty()) InboxNote("Not connected.")
            else InboxCard {
                rows.forEachIndexed { i, (name, on, text) ->
                    if (i > 0) HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
                    Row(Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).background(
                            if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, CircleShape))
                        Spacer(Modifier.width(12.dp))
                        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(text, Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (syncedAtMs > 0) Hint("Last synced ${ago(syncedAtMs)}.")
                inboxHint(trying, connections.isNotEmpty())?.let { Hint(it) }
            }
        }
    }
}

/** The Inbox's one line for this device's own vault. */
internal fun inboxOwnLine(carried: Int, of: Int): String = when (carried) {
    0 -> "Saved while locked."
    of -> "Saved on other devices."
    else -> "Saved while locked, here and elsewhere."
} + " Syncs when a device is unlocked, here or nearby."

/** A device the Inbox has no name for. */
internal fun inboxDeviceName(w: Connections.Waiting): String =
    w.name ?: if (w.key >= 1000) "Owner's device" else "Device ${w.key}"

/** What became of the last try to reach a device, with when. */
internal fun inboxSaid(w: Connections.Waiting): String {
    val at = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(w.atMs))
    return when (w.attempt) {
        Connections.Attempt.TRYING -> "Connecting…"
        Connections.Attempt.NO_ANSWER -> "No answer, $at"
        Connections.Attempt.REFUSED -> "Refused, $at"
        Connections.Attempt.FAILED -> "Failed, $at"
        Connections.Attempt.ENDED -> "Disconnected, $at"
        Connections.Attempt.NO_ADDRESS -> "No address yet"
    }
}

/** One line on what to do about the rows that are not connected: the likeliest cause first. */
internal fun inboxHint(trying: List<Connections.Waiting>, connected: Boolean): String? = when {
    trying.any { it.attempt == Connections.Attempt.NO_ANSWER || it.attempt == Connections.Attempt.ENDED } -> "Open Vulti on the other device."
    trying.any { it.attempt == Connections.Attempt.NO_ADDRESS } -> "Unlock with it once, on the same Wi-Fi."
    trying.any { it.attempt == Connections.Attempt.REFUSED || it.attempt == Connections.Attempt.FAILED } -> "Tries again every minute."
    trying.isEmpty() && !connected -> "Open Vulti on both devices."
    else -> null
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
