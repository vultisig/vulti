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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vulti.engine.UnsyncedList
import com.vulti.engine.fileSize

// The Inbox (docs/APP-UI.md "Inbox"): what waits to join the vault, and the
// drops between this phone and the vault's other devices.

/** The tray at the top right of the locked home and of the list; the number is what waits inside. */
@Composable
internal fun InboxButton(count: Int, a: Actions, modifier: Modifier = Modifier) {
    IconButton(onClick = { a.openInbox() }, modifier = modifier) {
        BadgedBox(badge = { if (count > 0) Badge { Text(if (count > 99) "99+" else "$count") } }) {
            Icon(Icons.Inbox, contentDescription = if (count > 0) "Inbox, $count waiting" else "Inbox")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InboxScreen(list: UnsyncedList, files: List<InboxFile>, sent: List<InboxSent>, states: Map<String, DropState>,
                         sharedBy: String?, unlocked: Boolean, canSaveToVault: Boolean, canDrop: Boolean, a: Actions) {
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    // Drops first when there is one and nothing waits for the vault.
    var tab by rememberSaveable { mutableIntStateOf(if (list.changes.isEmpty() && (files.isNotEmpty() || sent.isNotEmpty())) 1 else 0) }
    Scaffold(topBar = { TopAppBar(title = { Text("Inbox") }, navigationIcon = { BackArrow(a) }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            TabRow(selectedTabIndex = tab) {
                Tab(tab == 0, { tab = 0 }, text = { Text(if (list.changes.isEmpty()) "Vault" else "Vault (${list.changes.size + list.more})") })
                Tab(tab == 1, { tab = 1 }, text = { Text(if (files.isEmpty()) "Drops" else "Drops (${files.size})") })
            }
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Gutter).padding(top = 16.dp, bottom = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (tab == 0) {
                    if (list.changes.isEmpty() && list.more == 0) {
                        Hint(if (unlocked) "Nothing is waiting. Your vault is open." else "Nothing is waiting to join your vault.")
                        Hint("What you save while locked shows here until it joins.")
                    } else UnsyncedBody(list, sharedBy, a)
                } else {
                    if (files.isEmpty() && sent.isEmpty()) {
                        Hint("No drops.")
                        Hint("Share a file to Vulti from another app and choose Drop. It shows here on your other devices.")
                    }
                    // The clipboard's text, handed over like a file.
                    if (canDrop) Word("Drop clipboard", { clipboard.getText()?.text?.let { a.dropClipboard(it) } })
                    if (files.isNotEmpty()) DropCard {
                        files.forEachIndexed { i, f ->
                            if (i > 0) HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
                            DropRow(f, states[f.id], canSaveToVault, a)
                        }
                    }
                    if (sent.isNotEmpty()) {
                        Hint("Dropped from this phone")
                        DropCard {
                            sent.forEachIndexed { i, d ->
                                if (i > 0) HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
                                SentRow(d, a)
                            }
                        }
                        Hint("Each leaves this phone once another device has it, or after 7 days.")
                    }
                }
            }
        }
    }
}

@Composable
private fun DropCard(content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth().widthIn(max = 480.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) { content() }
}

/** A drop from another device: Get takes it; once here, Save and the menu. */
@Composable
private fun DropRow(f: InboxFile, state: DropState?, canSaveToVault: Boolean, a: Actions) {
    var menu by remember { mutableStateOf(false) }
    val have = state?.have == true
    val taking = state?.taking == true && !have
    Column(Modifier.fillMaxWidth().padding(start = Gutter, end = 4.dp, top = 10.dp, bottom = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.File, contentDescription = null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(f.name, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                Text(if (taking && state?.far == true) "${fileSize(f.size)} · Not on the same Wi-Fi: slower"
                    else listOf(fileSize(f.size), "from ${f.from}", ago(f.atMs)).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            when {
                have && f.clip -> TextButton(onClick = { a.dropCopy(f.id) }) { Text("Copy") }
                have -> TextButton(onClick = { a.dropExport(f.id) }) { Text("Save") }
                taking -> Text("${((state?.progress ?: 0f) * 100).toInt()}%", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 12.dp))
                else -> TextButton(onClick = { a.dropGet(f.id) }) { Text("Get") }
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Sort, contentDescription = "More") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (have && canSaveToVault) DropdownMenuItem(text = { Text("Save to vault") }, onClick = { menu = false; a.dropToVault(f.id) })
                    DropdownMenuItem(text = { Text("Delete") }, onClick = { menu = false; a.dropDelete(f.id) })
                }
            }
        }
        if (taking) LinearProgressIndicator(progress = { state?.progress ?: 0f },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp, end = 12.dp))
    }
}

/** A drop made here that nobody has taken yet. Its name is not kept: the ticket is only for the others. */
@Composable
private fun SentRow(d: InboxSent, a: Actions) {
    Row(Modifier.fillMaxWidth().padding(start = Gutter, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(if (d.to.isEmpty()) "For your other devices" else "For ${d.to}", style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(listOf(fileSize(d.size), ago(d.atMs), "not taken yet").joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton(onClick = { a.dropDelete(d.id) }) { Icon(Icons.Delete, contentDescription = "Delete") }
    }
}

/** Files another app shared with Vulti: into the vault, or dropped to another device. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun IncomingScreen(names: List<String>, size: Long, canSave: Boolean, targets: List<DropTarget>, a: Actions) {
    Scaffold(topBar = { TopAppBar(title = { Text(if (names.size == 1) "Add file" else "Add ${names.size} files") }, navigationIcon = { BackArrow(a) }) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = Gutter).padding(top = 16.dp, bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            DropCard {
                Column(Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 12.dp)) {
                    names.take(5).forEach {
                        Text(it, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    }
                    if (names.size > 5) Text("and ${names.size - 5} more", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(fileSize(size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (canSave) {
                Word("Save to vault", { a.incomingSave() })
                Hint("Kept in your vault on every device.")
            } else Hint("Too large for the vault (16 MB at most). It can be dropped.")
            targets.forEach { t -> Word("Drop to ${t.label}", { a.incomingDrop(t) }) }
            Hint("A drop is not kept in the vault. It leaves this phone once the other device has it.")
        }
    }
}
