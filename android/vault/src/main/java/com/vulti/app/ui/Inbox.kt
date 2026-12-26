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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vulti.engine.Connections
import com.vulti.engine.NewsList
import com.vulti.engine.UnsyncedList
import com.vulti.engine.tr

// The Inbox (docs/APP-UI.md "Inbox"): the logins used on the other devices and by which, what is
// pending (not in this phone's vault yet, whether saved here while locked or changed on another
// device), and which devices are connected.

/** The tray at the top left of the locked home and the top right of the list; the number is what waits inside. */
@Composable
internal fun InboxButton(count: Int, a: Actions, modifier: Modifier = Modifier) {
    IconButton(onClick = { a.openInbox() }, modifier = modifier) {
        BadgedBox(badge = { if (count > 0) Badge { Text(if (count > 99) "99+" else "$count") } }) {
            Icon(Icons.Inbox, contentDescription = if (count > 0) tr("Inbox, {0} pending", count) else tr("Inbox"))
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
    val moreWaiting = if (refs == null) waiting.more else (refs - waiting.changes.map { it.ref }.toSet()).size
    // Everything not in this phone's vault yet, newest first: saves made while locked
    // (here, or held for another device) and what the other devices changed.
    val pending = (still + arrived.changes).sortedByDescending { it.atMs }
    val more = moreWaiting + maxOf(arrived.more, 0)
    // Something for this phone's own vault, not only saves for the owner of shared logins.
    val own = more > 0 || pending.any { !it.shared }
    // Recent Activity shows five until it is expanded.
    var allActivity by remember { mutableStateOf(false) }
    Scaffold(topBar = { TopAppBar(title = { Text(tr("Inbox")) }, navigationIcon = { BackArrow(a) }) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = Gutter).padding(top = 8.dp, bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---- the logins used on the other devices, newest first, each with the device ----
            InboxHeading(tr("Recent Activity"))
            if (arrived.used.isEmpty()) InboxNote(tr("No recent activity on your other devices."))
            else {
                UnsyncedGroup(if (allActivity) arrived.used else arrived.used.take(ACTIVITY_SHOWN), emptyList(), quiet = true)
                if (!allActivity && arrived.used.size > ACTIVITY_SHOWN) {
                    Word(tr("Show {0} more", arrived.used.size - ACTIVITY_SHOWN), { allActivity = true })
                }
            }

            // ---- one list, because one thing saves all of it: an unlock with another device ----
            InboxHeading(tr("Pending Items"))
            if (pending.isEmpty() && more == 0) {
                InboxNote(if (locked) tr("Nothing pending.") else tr("Nothing pending. Everything is in your vault."))
            } else {
                if (pending.isNotEmpty()) UnsyncedGroup(pending, emptyList())
                if (more > 0) Hint(if (pending.isEmpty()) tr("{0} pending", more) else tr("and {0} more", more))
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    pendingLines(LocalMainOneDevice.current, own,
                        sharedFrom = if (pending.any { it.shared }) sharedBy ?: "" else null).forEach { Hint(it) }
                }
                if (locked && own) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Word(tr("Unlock"), { a.startUnlock() })
                        Word(tr("Scan"), { a.startScan() }, icon = Icons.QrScan)
                    }
                } else if (locked) Word(tr("Scan"), { a.startScan() }, icon = Icons.QrScan)
            }
            // ---- who a session is open with right now, and which way it goes ----
            InboxHeading(tr("Connection"))
            val rows = connections.map { Triple(it.name, true, tr("Connected ({0})", wayText(it.way))) } +
                trying.map { Triple(inboxDeviceName(it), false, inboxSaid(it)) }
            if (rows.isEmpty()) InboxNote(tr("Not connected."))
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
                if (syncedAtMs > 0) Hint(tr("Last synced {0}.", ago(syncedAtMs)))
                inboxHint(trying, connections.isNotEmpty())?.let { Hint(it) }
            }
        }
    }
}

/** [Connections.Peer.way] in words. */
private fun wayText(way: String): String = when (way) {
    "local" -> tr("local")
    "direct" -> tr("direct")
    "relay" -> tr("relay")
    else -> way
}

/** A device the Inbox has no name for. */
internal fun inboxDeviceName(w: Connections.Waiting): String =
    w.name ?: if (w.key >= 1000) tr("Owner's device") else tr("Device {0}", w.key)

/** What became of the last try to reach a device, with when. */
internal fun inboxSaid(w: Connections.Waiting): String {
    val at = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(w.atMs))
    return when (w.attempt) {
        Connections.Attempt.TRYING -> tr("Connecting…")
        Connections.Attempt.NO_ANSWER -> tr("No answer, {0}", at)
        Connections.Attempt.REFUSED -> tr("Refused, {0}", at)
        Connections.Attempt.FAILED -> tr("Failed, {0}", at)
        Connections.Attempt.ENDED -> tr("Disconnected, {0}", at)
        Connections.Attempt.NO_ADDRESS -> tr("No address yet")
    }
}

/** One line on what to do about the rows that are not connected: the likeliest cause first. */
internal fun inboxHint(trying: List<Connections.Waiting>, connected: Boolean): String? = when {
    trying.any { it.attempt == Connections.Attempt.NO_ANSWER || it.attempt == Connections.Attempt.ENDED } -> tr("Open Vulti on the other device.")
    trying.any { it.attempt == Connections.Attempt.NO_ADDRESS } -> tr("Unlock with it once, on the same Wi-Fi.")
    trying.any { it.attempt == Connections.Attempt.REFUSED || it.attempt == Connections.Attempt.FAILED } -> tr("Tries again every minute.")
    trying.isEmpty() && !connected -> tr("Open Vulti on both devices.")
    else -> null
}

private const val ACTIVITY_SHOWN = 5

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
