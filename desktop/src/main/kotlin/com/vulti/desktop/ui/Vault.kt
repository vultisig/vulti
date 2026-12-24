// The unlocked vault: the list (search, sort, kind, the name | shared | decoy
// pill, pending saves, link status), an entry's and a file's detail, Open,
// the pending saves, and Add code to (docs/APP-UI.md "Unlocked", "Files",
// "Decoy vault", "Sharing", "One-time-code setup links").
package com.vulti.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.DELETES_EVERYWHERE
import com.vulti.desktop.core.DELETES_WITH_PHOTOS
import com.vulti.desktop.core.PHOTOS
import com.vulti.desktop.core.KEY_NOT_SAVED
import com.vulti.desktop.core.OPENED_WITH_KEY
import com.vulti.engine.FileTree
import com.vulti.engine.Items
import uniffi.vulti_ffi.LoginHealth
import uniffi.vulti_ffi.openSiteUrl
import uniffi.vulti_ffi.wifiQr
import com.vulti.desktop.core.FilePreview
import com.vulti.desktop.core.Help
import com.vulti.desktop.core.NOT_SHARED_YET
import com.vulti.desktop.core.Pill
import com.vulti.desktop.core.SharedRow
import com.vulti.desktop.core.UiState
import com.vulti.desktop.core.pendingChanges
import com.vulti.desktop.core.pendingTitle
import com.vulti.engine.shownSite
import com.vulti.engine.Kind
import com.vulti.engine.Sort
import com.vulti.engine.fileLine
import com.vulti.engine.fileSize
import com.vulti.engine.isLongList
import com.vulti.engine.LabelChoices
import com.vulti.engine.groupsFor
import com.vulti.engine.recentOf
import com.vulti.engine.recentFirst
import com.vulti.engine.sections
import com.vulti.engine.updateTarget
import com.vulti.engine.shownSorts
import com.vulti.engine.retiredTag
import com.vulti.engine.RETIRED_NOTE
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.SaveResolution
import uniffi.vulti_ffi.Totp
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import com.vulti.engine.tr
import com.vulti.engine.LOGIN_LABELS
import com.vulti.engine.say

// ------------------------------------------------------------------- list

@Composable
fun VaultList(state: UiState, a: DesktopActions) {
    val env = LocalEnv.current
    val files = state.filesMode
    // The Passwords side: everything but the files (the model leaves them out of `visible`).
    val empty = state.ready && state.entries.none { it.file == null }
    // The New Folder / Rename dialog, and the folder whose Delete is being confirmed.
    var naming by remember { mutableStateOf<FolderNaming?>(null) }
    var deleting by remember { mutableStateOf<String?>(null) }
    // A file being dragged onto a folder in the explorer.
    val drag = remember { FileDrag() }
    Box(Modifier.fillMaxSize()) {
    BarPage(
        title = "Vulti",
        leading = {
            TextButton(onClick = { a.lock() }) {
                Icon(Icons.Lock, contentDescription = null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(tr("Lock"))
            }
        },
        actions = {
            // Sort and the filter are the Passwords side's.
            if (!files) {
                if (state.hasFiles && state.sort != Sort.RETIRED) KindMenu(state.kind, state.kindCounts, a)
                SortMenu(state.sort, shownSorts(state.entries, state.sort), a)
            }
            InboxButton(0, a)
            IconButton(onClick = { a.openSettings() }) { Icon(Icons.Settings, contentDescription = tr("Settings")) }
        },
        bottom = { LinkStatus(state.linkedTo, state.linkedBy, state.syncedAtMs, state.openedWithKey, a) },
    ) {
        state.agentGrant?.let { AgentBanner(it, a) }
        if (state.keyNotSaved && !state.openedWithKey) KeyNotSavedLine(a)
        else if (state.backupDue) BackupDueLine(state.lastBackupAt == null, a)
        state.fetching?.let { FetchLine(it) }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Column(Modifier.fillMaxSize()) {
                when {
                    !state.ready && state.entries.isEmpty() -> Waiting(tr("Waiting for your other device"))
                    files -> FileDragHost(drag, Modifier.fillMaxSize()) {
                        Column(Modifier.fillMaxSize()) {
                            FilesTopRow(state.fileFolder, a, drag)
                            SearchField(state.query, a)
                            FileExplorer(state, a, drag, onName = { naming = it }, onDelete = { deleting = it })
                        }
                    }
                    empty -> {
                        // The top row stays: the switch to the Files side is on it.
                        FilterPill(state.vaultName ?: "", state.pill, a)
                        DecoyGetLine(state.pill)
                        // Getting the vault: the bar above says so, not "Nothing here yet".
                        if (state.fetching == null) EmptyVault()
                    }
                    else -> PasswordRows(state, a)
                }
            }
            // The one +: always at the bottom right of the list.
            if (state.ready) Box(Modifier.align(Alignment.BottomEnd).padding(20.dp)) {
                AddMenu(a, env, if (files) ({ naming = FolderNaming(true, state.fileFolder) }) else null) { open ->
                    FloatingActionButton(onClick = open, shape = CircleShape, containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(56.dp).testTag("add")) {
                        Icon(Icons.Add, contentDescription = tr("Add"))
                    }
                }
            }
        }
    }
    naming?.let { n -> FolderNameDialog(n, state.fileFolders, a) { naming = null } }
    deleting?.let { p -> DeleteFolderDialog(p, state, a) { deleting = null } }
    }
}

/** Above the decoy list: how what it lists is got while locked, holding Get. */
@Composable
private fun DecoyGetLine(pill: Pill) {
    if (pill == Pill.DECOY) Hint(tr("Hold Get while locked to find only what the decoy shows."),
        Modifier.padding(horizontal = Gutter).padding(top = 4.dp), align = TextAlign.Start)
}

/** The Passwords side: the pill, the search, pending saves, the rows. */
@Composable
private fun PasswordRows(state: UiState, a: DesktopActions) {
    FilterPill(state.vaultName ?: "", state.pill, a)
    DecoyGetLine(state.pill)
    SearchField(state.query, a)
    // Long lists (docs/APP-UI.md): Recent, letter sections or tiles, site rows; otherwise one flat list.
    val long = isLongList(state.sort, state.query, wholeVault = state.pill == Pill.ALL)
    val secs = remember(state.visible, long) { if (long) sections(state.visible) else emptyList() }
    // Sort Retired has no Recent group: its rows are all under Retired.
    val retiredSort = state.sort == Sort.RETIRED
    val recent = remember(state.visible, state.recent, retiredSort) { if (retiredSort) emptyList() else recentOf(state.visible, state.recent) }
    // A flat list (a search, a short vault, a filter): its Recent first, each with the clock, then the rest.
    // Sort Label: the groups in their order, Recent not moved out of them (its rows keep the clock).
    val labels = remember(state.visible, state.sort) { groupsFor(state.sort, state.visible) }
    val flat = remember(state.visible, recent, long, labels) { if (long || labels != null) state.visible else recentFirst(state.visible, recent) }
    val recentIds = remember(recent) { recent.mapTo(HashSet()) { it.id } }
    // Sort Label: the groups folded from their header (kept while the app runs).
    var foldedLabels by remember { mutableStateOf("") }
    LazyColumn(Modifier.fillMaxSize().testTag("list"), contentPadding = PaddingValues(start = Gutter, end = Gutter, bottom = 88.dp)) {
        // Password health: the whole vault's logins only, once there is a report.
        val health = state.health
        if (state.pill == Pill.ALL && health != null && health.checked > 0u) item(key = "health") { HealthBanner(health, a) }
        if (state.pending.isNotEmpty()) item(key = "pending") { PendingBanner(state.pending.size, a) }
        if (state.pill == Pill.SHARED) item(key = "sharing") { SharedHeader(state, a) }
        val row: @Composable (Entry) -> Unit = { e ->
            EntryRow(e, state, a)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        }
        if (long) longListItems(recent, secs, row) { site -> a.openSitePage(site.host) }
        else if (labels != null) labels.forEachIndexed { i, g ->
            // A group a label, headed by its name, as Recent and All are.
            val folded = foldKey(g.label) in foldedSet(foldedLabels)
            item(key = "group:label:${g.label}") {
                GroupHeader(g.name, Modifier.padding(top = if (i == 0) 0.dp else RECENT_GROUP_GAP).testTag("group-label-${g.label.ifEmpty { "none" }}"),
                    count = g.entries.size, folded = folded) { foldedLabels = toggleFold(foldedLabels, g.label) }
            }
            if (!folded) items(g.entries, key = { it.id }) { e ->
                EntryRow(e, state, a, recent = e.id in recentIds)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            }
        }
        else if (retiredSort) {
            // Retired logins (SPEC.md 6.28): apart under their own header, each with its date.
            item(key = "group:retired") { GroupHeader(tr("Retired"), Modifier.testTag("group-retired"), count = flat.size) }
            items(flat, key = { it.id }) { e ->
                EntryRow(e, state, a)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            }
            if (flat.isNotEmpty()) item(key = "retired-note") {
                Text(RETIRED_NOTE, Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        else if (recent.isEmpty() || recent.size == flat.size) items(flat, key = { it.id }) { e ->
            EntryRow(e, state, a, recent = e.id in recentIds)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        } else {
            // Recent as its own group, a gap, then All (docs/APP-UI.md "Recent groups").
            item(key = "group:recent") { RecentGroupHeader(true, Modifier.testTag("group-recent")) }
            items(flat.take(recent.size), key = { "recent:" + it.id }) { e ->
                EntryRow(e, state, a, recent = true)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            }
            item(key = "group:all") { RecentGroupHeader(false, Modifier.padding(top = RECENT_GROUP_GAP).testTag("group-all")) }
            items(flat.drop(recent.size), key = { it.id }) { e ->
                EntryRow(e, state, a)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            }
        }
        if (state.visible.isEmpty()) item(key = "none") {
            Text(tr("None found"), Modifier.fillMaxWidth().padding(top = 48.dp), textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * The filter pill: `<vault name as typed>` shows everything, `shared` only
 * what other people get, `decoy` only what shows in the decoy. Search and
 * sort apply within each. The list's one top row: the Passwords | Files
 * switch is at its right end.
 */
@Composable
private fun FilterPill(vaultName: String, pill: Pill, a: DesktopActions) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(top = 4.dp).padding(horizontal = Gutter), verticalAlignment = Alignment.CenterVertically) {
        Surface(shape = CircleShape, color = colors.surfaceContainerHigh, modifier = Modifier.weight(1f, fill = false)) {
            Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                for ((label, value) in listOf(vaultName to Pill.ALL, SHARED to Pill.SHARED, DECOY to Pill.DECOY)) {
                    val selected = pill == value
                    Surface(
                        shape = CircleShape,
                        color = if (selected) colors.secondaryContainer else Color.Transparent,
                        contentColor = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                        modifier = Modifier.clip(CircleShape).selectable(selected = selected, role = Role.Tab) { a.setPill(value) }.testTag("pill-${value.name}"),
                    ) {
                        Box(Modifier.heightIn(min = 34.dp).widthIn(min = 76.dp, max = 180.dp).padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
                            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        // The (?) follows the pill: Your vault, Sharing or The decoy vault.
        HelpButton(when (pill) { Pill.ALL -> Help.VAULT; Pill.SHARED -> Help.SHARING; Pill.DECOY -> Help.DECOY }, a)
        Spacer(Modifier.weight(0.01f).widthIn(min = 8.dp))
        // Passwords | Files, at the right end of the same row.
        ModeSwitch(false, a)
    }
}

/** A pill search field under the bar. Ctrl+F puts the cursor in it. */
@Composable
private fun SearchField(query: String, a: DesktopActions) {
    var text by remember { mutableStateOf(query) }
    val focus = remember { FocusRequester() }
    val bus = LocalBus.current
    LaunchedEffect(bus.focusSearch) { if (bus.focusSearch > 0) try { focus.requestFocus() } catch (_: Exception) {} }
    PillSearch(text, { text = it; a.setQuery(it) }, Modifier.padding(horizontal = Gutter, vertical = 8.dp), focus, tag = "search")
}

/** The rounded search field: a magnifier, "Search", and a clear button once something is typed. */
@Composable
private fun PillSearch(text: String, onChange: (String) -> Unit, modifier: Modifier = Modifier,
                       focus: FocusRequester = remember { FocusRequester() }, tag: String = "") {
    val colors = MaterialTheme.colorScheme
    Surface(shape = CircleShape, color = colors.surfaceContainerHigh, modifier = modifier.fillMaxWidth().height(44.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 16.dp, end = 4.dp)) {
            Icon(Icons.Search, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (text.isEmpty()) Text(tr("Search"), style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
                BasicTextField(
                    value = text,
                    onValueChange = onChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag(tag).semantics { contentDescription = tr("Search") },
                )
            }
            if (text.isNotEmpty()) IconButton(onClick = { onChange("") }) { Icon(Icons.Close, contentDescription = tr("Clear search")) }
        }
    }
}

/**
 * "+", per side. Passwords: Login, the item kinds but notes (Card, ID,
 * Wi-Fi, Secret key, SSH keys under it), Import Passwords…, Import Codes…, How to
 * import. Files ([newFolder] set): New Note, File, Take Photo, New Folder.
 * [button] opens it.
 */
@Composable
private fun AddMenu(a: DesktopActions, env: UiEnv, newFolder: (() -> Unit)?, button: @Composable (open: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        button { open = true }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (newFolder != null) {
                DropdownMenuItem(text = { Text(tr("New Note")) }, leadingIcon = { Icon(itemIcon("note"), contentDescription = null) },
                    onClick = { open = false; a.openAddItem("note") }, modifier = Modifier.testTag("add-note"))
                DropdownMenuItem(text = { Text(tr("File")) }, leadingIcon = { Icon(Icons.File, contentDescription = null) },
                    onClick = { open = false; pickFileToAdd(env, a) }, modifier = Modifier.testTag("add-file"))
                DropdownMenuItem(text = { Text(tr("Take Photo")) }, leadingIcon = { Icon(Icons.Camera, contentDescription = null) },
                    onClick = { open = false; a.startPhoto() }, modifier = Modifier.testTag("takePhoto"))
                HorizontalDivider()
                DropdownMenuItem(text = { Text(tr("New Folder")) }, leadingIcon = { Icon(Icons.NewFolder, contentDescription = null) },
                    onClick = { open = false; newFolder() })
            } else {
                DropdownMenuItem(text = { Text(tr("Login")) }, leadingIcon = { Icon(Icons.Key, contentDescription = null) },
                    onClick = { open = false; a.openEdit(null) })
                // Notes live on the Files side, so they are added there.
                ItemAddItems(except = setOf("note"), tag = "add") { kind, preset -> open = false; a.openAddItem(kind, preset) }
                HorizontalDivider()
                DropdownMenuItem(text = { Text(tr("Import Passwords…")) }, onClick = { open = false; pickPasswordsToImport(env, a) })
                DropdownMenuItem(text = { Text(tr("Import Codes…")) }, onClick = { open = false; a.beginCodeImport() })
                DropdownMenuItem(text = { Text(tr("How to import")) }, leadingIcon = { Icon(Icons.Help, contentDescription = null) },
                    onClick = { open = false; a.showHelp(Help.IMPORT) })
            }
        }
    }
}

/** Passwords / Files / 2FA / All, beside the sort menu: each with how many the pill's entries have. */
@Composable
private fun KindMenu(kind: Kind, counts: Map<Kind, Int>, a: DesktopActions) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }, modifier = Modifier.semantics { contentDescription = tr("Show {0}", kind.label) }) {
            Icon(Icons.Filter, contentDescription = null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(kind.label, style = MaterialTheme.typography.titleSmall)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            // Item kinds (cards, IDs, ...) only while the vault holds one, so the menu stays short.
            // Files are not here: they are on the Files side.
            Kind.entries.filter { it != Kind.FILES && it != Kind.NOTES && (it.item == null || it == kind || (counts[it] ?: 0) > 0) }.forEach { k ->
                DropdownMenuItem(
                    text = { Text("${k.label} (${counts[k] ?: 0})") },
                    onClick = { a.setKind(k); open = false },
                    trailingIcon = { if (k == kind) Icon(Icons.Check, contentDescription = tr("Selected")) },
                )
            }
        }
    }
}

@Composable
private fun SortMenu(sort: Sort, sorts: List<Sort>, a: DesktopActions) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Sort, contentDescription = tr("Sort")) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            sorts.forEach { s ->
                DropdownMenuItem(text = { Text(s.label) }, onClick = { a.setSort(s); open = false },
                    trailingIcon = { if (s == sort) Icon(Icons.Check, contentDescription = tr("Selected")) })
            }
        }
    }
}

@Composable
private fun PendingBanner(count: Int, a: DesktopActions) {
    Surface(onClick = { a.openPending() }, shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(Modifier.padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Alert, contentDescription = null, tint = reviewAmber)
            Spacer(Modifier.width(16.dp))
            Text(pendingTitle(count), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * The list's top line, one-device vaults (SPEC.md 6.27, "Reminders"): the
 * vault changed since its last backup, 7 days ago or more ([none]: no backup
 * yet). Back up saves one with its files; Not now hides it until the next unlock.
 */
@Composable
private fun BackupDueLine(none: Boolean, a: DesktopActions) {
    val env = LocalEnv.current
    Column(Modifier.padding(horizontal = Gutter, vertical = 8.dp).testTag("backupDue"), horizontalAlignment = Alignment.CenterHorizontally) {
        Hint(if (none) com.vulti.desktop.core.NO_BACKUP_YET else com.vulti.desktop.core.BACKUP_DUE)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Small(tr("Back up"), { env.saveFile(tr("Save encrypted backup"), com.vulti.engine.BackupText.fileName(env.now()))?.let { a.saveBackup(it, true) } },
                Modifier.testTag("backUp"))
            Small(tr("Not now"), { a.backupNotNow() })
        }
    }
}

/**
 * "Password history (N)" (docs/APP-UI.md "Password history"): the login's
 * earlier passwords, newest first, folded away until clicked; each masked
 * until revealed, with Copy, and the date it was replaced.
 */
@Composable
private fun PasswordHistoryCard(history: List<uniffi.vulti_ffi.PastPassword>, a: DesktopActions) {
    var open by remember { mutableStateOf(false) }
    VCard {
        SettingRow(tr("Password history ({0})", history.size), tr("Earlier passwords. Only the current one is filled, shared or shown in the decoy."),
            Modifier.clickable { open = !open }.testTag("passwordHistory")) {
            Icon(Icons.Chevron, contentDescription = if (open) tr("Hide") else tr("Show"), Modifier.rotate(if (open) 90f else 0f),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (open) history.forEach { p ->
            CardDivider()
            ValueRow(tr("Replaced {0}", DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(p.replacedAt.toLong() * 1000))), p.password, secret = true, a)
        }
    }
}

/** The list's top line while the emergency key of a two-device vault was never checked, and Export emergency key. */
@Composable
private fun KeyNotSavedLine(a: DesktopActions) {
    Column(Modifier.padding(horizontal = Gutter, vertical = 8.dp).testTag("keyNotSaved"), horizontalAlignment = Alignment.CenterHorizontally) {
        Warning(KEY_NOT_SAVED)
        Small(tr("Export emergency key"), { a.openExportKey() }, Modifier.testTag("exportKey"))
    }
}

/** The `shared` segment is where sharing is run from: Show share code, and who it is shared with. */
@Composable
private fun SharedHeader(state: UiState, a: DesktopActions) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            FilledTonalButton(onClick = { a.showShareCode() }) {
                Icon(Icons.QrScan, contentDescription = null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(tr("Show share code"))
            }
        }
        SectionHeader(tr("Shared with"))
        VCard { MemberRows(state.members, null, LocalEnv.current) }
    }
}

/** The "Shared with" rows: the name, then "Phone · Up to date · Last connected 2 h ago". [remove]: Settings' Remove. */
@Composable
fun MemberRows(members: List<SharedRow>, remove: ((SharedRow) -> Unit)?, env: UiEnv, open: ((SharedRow) -> Unit)? = null) {
    if (members.isEmpty()) {
        Hint(NOT_SHARED_YET, Modifier.fillMaxWidth().padding(Gutter), align = TextAlign.Start)
        return
    }
    members.forEachIndexed { i, m ->
        if (i > 0) CardDivider()
        SettingRow(m.name, m.line { ago(it, env.now()) }, if (open != null) Modifier.clickable { open(m) }.testTag("member-${m.id}") else Modifier) {
            if (remove != null) Small(tr("Remove"), { remove(m) }, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
internal fun Monogram(host: String) {
    Box(Modifier.size(36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
        Text(shownSite(host).firstOrNull()?.uppercase() ?: DASH, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

/** The row's, the menu's and the detail's icon for an item kind. */
internal fun itemIcon(kind: String): ImageVector = when (kind) {
    "card" -> Icons.CreditCard
    "identity" -> Icons.IdCard
    "wifi" -> Icons.Wifi
    "note" -> Icons.Note
    "ssh" -> Icons.Terminal
    "secret" -> Icons.Key
    else -> Icons.File
}

/** An item's icon in a tinted circle, like a file's. */
@Composable
internal fun ItemIcon(kind: String) {
    Box(Modifier.size(36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.tertiaryContainer), contentAlignment = Alignment.Center) {
        Icon(itemIcon(kind), contentDescription = null, tint = MaterialTheme.colorScheme.onTertiaryContainer, modifier = Modifier.size(20.dp))
    }
}

/** A file's icon: a document instead of the login's monogram. */
@Composable
internal fun FileIcon() {
    Box(Modifier.size(36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
        Icon(Icons.File, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(20.dp))
    }
}

/** The small clock beside a login in Recent (docs/APP-UI.md "Recent"), in every list of logins. */
@Composable
internal fun RecentMark(modifier: Modifier = Modifier) =
    Icon(Icons.Recent, contentDescription = tr("Recent"), tint = MaterialTheme.colorScheme.primary, modifier = modifier.size(16.dp))

/** The gap between a list's Recent group and the rest (docs/APP-UI.md "Recent groups"). */
internal val RECENT_GROUP_GAP = 20.dp

/**
 * The header over a group of sort Label: the label's name, drawn as "All" is.
 * With [onToggle] it folds the group: a chevron (right folded, down open) and its [count].
 */
@Composable
internal fun GroupHeader(title: String, modifier: Modifier = Modifier, count: Int? = null, folded: Boolean = false,
                         onToggle: (() -> Unit)? = null) {
    val tap = if (onToggle == null) Modifier
        else Modifier.clickable(onClickLabel = if (folded) tr("Show {0}", title) else tr("Hide {0}", title)) { onToggle() }
    Row(modifier.fillMaxWidth().then(tap).padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 6.dp)
        .semantics(mergeDescendants = true) { heading() }, verticalAlignment = Alignment.CenterVertically) {
        if (onToggle != null) Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 4.dp).size(18.dp).rotate(if (folded) 0f else 90f))
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (count != null) {
            Spacer(Modifier.weight(1f))
            Text("$count", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Sort Label's folded groups, by label ("none" for No label), as one saveable string. */
internal fun foldedSet(raw: String): Set<String> = raw.split(',').filter { it.isNotEmpty() }.toSet()
internal fun foldKey(label: String) = label.ifEmpty { "none" }
internal fun toggleFold(raw: String, label: String): String =
    foldedSet(raw).let { s -> if (foldKey(label) in s) s - foldKey(label) else s + foldKey(label) }.sorted().joinToString(",")

/** A label as it is shown: No label and the built-in ones in the person's language, their own as typed. */
internal fun labelName(label: String): String = uniffi.vulti_ffi.loginLabelName(label).let { if (label.isEmpty() || label in LOGIN_LABELS) say(it) else it }

/**
 * No label, the built-in labels, the user's own already in the vault, Other,
 * then "Your own…" to type a new one; the current one ticked (SPEC.md 6.29).
 */
@Composable
internal fun LabelMenu(open: Boolean, current: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    var typing by remember { mutableStateOf(false) }
    DropdownMenu(expanded = open, onDismissRequest = onDismiss) {
        val menu = LabelChoices.menu().let { m -> if (current.isEmpty() || m.any { it == current }) m else m + current }
        (listOf("") + menu).forEach { l ->
            DropdownMenuItem(text = { Text(labelName(l)) }, onClick = { onPick(l); onDismiss() },
                modifier = Modifier.testTag("label-${l.ifEmpty { "none" }}"),
                trailingIcon = { if (l == current) Icon(Icons.Check, contentDescription = tr("Selected")) })
        }
        DropdownMenuItem(text = { Text(OWN_LABEL) }, onClick = { onDismiss(); typing = true }, modifier = Modifier.testTag("label-own"))
    }
    if (typing) OwnLabelDialog({ typing = false }) { onPick(it); typing = false }
}

/** The menu's last item: a label of the user's own words. */
val OWN_LABEL: String get() = tr("Your own…")

/** Typing a label: a built-in's name gives the built-in (`cleanLabel`); at most 24 characters. */
@Composable
internal fun OwnLabelDialog(onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    val clean = uniffi.vulti_ffi.cleanLabel(text)
    Confirm(tr("Label"), text = if (clean == null) tr("24 characters at most.") else null, confirm = tr("Save"),
        onConfirm = { clean?.takeIf { it.isNotEmpty() }?.let(onSave) }, onDismiss = onDismiss, destructive = false,
        confirmEnabled = !clean.isNullOrEmpty(),
        body = { OutlinedTextField(value = text, onValueChange = { text = it }, label = { Text(tr("Your own label")) }, singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("ownLabel")) })
}

/** The detail's Label row: the label's name; a click opens the menu, and a pick is saved at once. */
@Composable
internal fun LabelRow(label: String, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.fillMaxWidth().clickable { open = true }.testTag("labelRow").padding(start = Gutter, end = 12.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(tr("Label"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(2.dp))
                Text(labelName(label), style = MaterialTheme.typography.bodyLarge)
            }
            Icon(Icons.Chevron, contentDescription = tr("Change label"), Modifier.rotate(90f))
        }
        LabelMenu(open, label, { open = false }, onPick)
    }
}

/** The form's Label: a menu of No label and the labels. */
@Composable
internal fun LabelField(label: String, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Text(tr("Label"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp))
    Box {
        androidx.compose.material3.OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().testTag("labelField")) {
            Text(labelName(label), Modifier.weight(1f))
            Icon(Icons.Chevron, contentDescription = null, Modifier.rotate(90f))
        }
        LabelMenu(open, label, { open = false }, onPick)
    }
}

/** The header over a list's Recent group ("Recent", with the clock) or over the rest ("All"). */
@Composable
internal fun RecentGroupHeader(recent: Boolean, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 6.dp)
        .semantics(mergeDescendants = true) { heading() }, verticalAlignment = Alignment.CenterVertically) {
        if (recent) Icon(Icons.Recent, contentDescription = null, tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(end = 6.dp).size(16.dp))
        Text(if (recent) tr("Recent") else tr("All"), style = MaterialTheme.typography.titleSmall,
            color = if (recent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A login's name with the Recent clock after it when [recent]. */
@Composable
internal fun WithRecent(recent: Boolean, text: @Composable () -> Unit) {
    if (!recent) return text()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f, fill = false)) { text() }
        RecentMark(Modifier.padding(start = 6.dp))
    }
}

/** The small "shared" / "decoy" / "retired …" pill on a row. */
@Composable
fun RowLabel(text: String, color: Color = reviewAmber) {
    Surface(shape = CircleShape, color = color.copy(alpha = 0.15f), contentColor = color) {
        Text(text, Modifier.padding(horizontal = 8.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall)
    }
}

/**
 * One row: a login (site, username, its "shared" and "decoy" pills) or a
 * file (label, "PDF · 1.2 MB"). Right-click on a login: Add to decoy /
 * Remove from decoy, and Share / Stop sharing (disabled while its kind switch is
 * on). A file in the explorer ([moveTargets]): Move to, the top or any
 * folder but its own.
 */
@Composable
internal fun EntryRow(e: Entry, state: UiState, a: DesktopActions, moveTargets: List<String>? = null, recent: Boolean = false) {
    var menu by remember { mutableStateOf(false) }
    val f = e.file
    val inDecoy = e.id in state.decoyIds
    val shared = e.id in state.sharedIds
    // Share / Stop sharing: on every entry that can be shared, unless its kind's switch decides (Settings, Sharing).
    val shareItem = state.sharing.canShare(e.id) && !state.sharing.byKind(e.id)
    Box {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { a.openDetail(e.id) }
                .pointerInput(f == null, moveTargets != null, shareItem) {
                    if (f != null && moveTargets == null && !shareItem) return@pointerInput
                    awaitPointerEventScope {
                        while (true) {
                            val ev = awaitPointerEvent()
                            if (ev.type == PointerEventType.Press && ev.buttons.isSecondaryPressed) menu = true
                        }
                    }
                }
                .padding(horizontal = 8.dp, vertical = 10.dp).testTag("row-${e.id}"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val item = e.item
            when {
                f != null -> FileIcon()
                item != null -> ItemIcon(item.kind)
                else -> Monogram(e.host)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                val first = when {
                    f != null -> f.label
                    item != null -> Items.title(item)
                    else -> shownSite(e.host)
                }
                WithRecent(recent) { Text(first.ifEmpty { DASH }, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                val second = when {
                    f != null -> fileLine(f)
                    item != null -> say(Items.subtitle(item))
                    // "Passkey": a passkey's own entry, or a login shown with one.
                    e.passkey != null || e.id in state.passkeys.of -> listOf(e.username, tr("Passkey")).filter { it.isNotEmpty() }.joinToString(" · ")
                    else -> e.username
                }
                if (second.isNotEmpty()) Text(second, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (f != null && shared) RowLabel(SHARED)
            if (f == null) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (e.retiredAt != 0uL) Box(Modifier.testTag("retired-${e.id}")) { RowLabel(retiredTag(e.retiredAt), MaterialTheme.colorScheme.onSurfaceVariant) }
                if (shared) RowLabel(SHARED)
                if (inDecoy) RowLabel(DECOY)
            }
        }
        val movable = moveTargets != null && (f != null || FileTree.isNote(e))
        if (!movable) DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            if (shareItem) DropdownMenuItem(text = { Text(if (shared) tr("Stop sharing") else tr("Share")) },
                onClick = { menu = false; a.setShared(e.id, !shared) }, modifier = Modifier.testTag("share-${e.id}"))
            // A retired login while "Use retired logins as decoy" is on: Settings decides. A file is never in the decoy.
            if (f == null) DropdownMenuItem(text = { Text(if (inDecoy) tr("Remove from decoy") else tr("Add to decoy")) },
                enabled = !(state.decoyRetired && e.retiredAt != 0uL),
                onClick = { menu = false; a.setInDecoy(e.id, !inDecoy) })
        }
        if (movable && moveTargets != null) DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            // In the explorer: Share / Stop sharing above Move to.
            if (shareItem) DropdownMenuItem(text = { Text(if (shared) tr("Stop sharing") else tr("Share")) },
                onClick = { menu = false; a.setShared(e.id, !shared) }, modifier = Modifier.testTag("share-${e.id}"))
            DropdownMenuItem(text = { Text(tr("Move to"), style = MaterialTheme.typography.labelLarge) }, enabled = false, onClick = {},
                leadingIcon = { Icon(Icons.Folder, contentDescription = null) })
            moveTargets.forEach { p ->
                DropdownMenuItem(text = { Text(p.ifEmpty { tr("Files") }) }, enabled = p != FileTree.folder(e),
                    onClick = { menu = false; a.moveFile(e.id, p) }, modifier = Modifier.testTag("move-$p"))
            }
        }
    }
}

/** Getting the vault from the linked device: "Getting your vault from Mac", a bar, "340 of 1,234 changes". */
@Composable
private fun FetchLine(f: com.vulti.engine.Fetching) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).semantics(mergeDescendants = true) {}) {
        Text(tr("Getting your vault from {0}", f.from), style = MaterialTheme.typography.titleSmall)
        androidx.compose.material3.LinearProgressIndicator(
            progress = { if (f.total > 0) f.have.toFloat() / f.total else 0f },
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        )
        Text(f.line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Nothing on the Passwords side yet: the + at the bottom right adds. */
@Composable
private fun EmptyVault() {
    Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(tr("Nothing here yet"), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * Green dot "Linked to <name>" or grey dot "Not linked", and "Synced <time>":
 * small, always there. Opened with the emergency key: says so, with Add device.
 */
@Composable
private fun LinkStatus(linkedTo: String?, linkedBy: String?, syncedAtMs: Long, withKey: Boolean, a: DesktopActions) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).semantics(mergeDescendants = !withKey) {}, horizontalAlignment = Alignment.CenterHorizontally) {
            if (withKey) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag("openedWithKey")) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(reviewAmber))
                Spacer(Modifier.width(6.dp))
                Text(OPENED_WITH_KEY, style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.width(8.dp))
                Small(tr("Add device"), { a.addDevice() })
            } else Row(verticalAlignment = Alignment.CenterVertically,
                // A click shows the unlock code again, for another device to open too.
                modifier = Modifier.clickable(onClickLabel = tr("Show the code your other device scans")) { a.showLinkCode() }.testTag("linkStatus")) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(if (linkedTo != null) linkedGreen else MaterialTheme.colorScheme.outline))
                Spacer(Modifier.width(6.dp))
                Text(if (linkedTo == null) tr("Not linked") else if (linkedBy == null) tr("Linked to {0}", linkedTo)
                    else tr("Linked to {0} ({1})", linkedTo, routeLabel(linkedBy)), style = MaterialTheme.typography.labelLarge)
            }
            if (syncedAtMs > 0) Text(tr("Synced {0}", timeOf(syncedAtMs)), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun timeOf(ms: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ms))

/** The time if [ms] is today (as of [now]), else the date: "Updated 10:42", "Updated 3 Dec 2026". */
fun sameDayTime(ms: Long, now: Long): String {
    val zone = java.time.ZoneId.systemDefault()
    val day = java.time.Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    return if (day == java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()) timeOf(ms)
        else DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(ms))
}
/** The detail's date line: "Added <day>", then "Last used <day, time>" for the use before this open. */
private fun addedAndUsed(e: Entry, used: Long): String? = listOfNotNull(
    if (e.createdAt > 0u) tr("Added {0}", dateOf(e.createdAt)) else null,
    if (used > 0) tr("Last used {0}", com.vulti.engine.lastUsedText(used)) else null,
).joinToString(" · ").ifEmpty { null }

private fun dateOf(seconds: ULong): String = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(seconds.toLong() * 1000))

/** "2 h ago", for "Last connected" and a device's "Synced". */
fun ago(ms: Long, now: Long): String {
    val min = ((now - ms) / 60_000).coerceAtLeast(0)
    return when {
        min < 1 -> tr("just now")
        min < 60 -> tr("{0} min ago", min)
        min < 60 * 24 -> tr("{0} h ago", min / 60)
        else -> tr("{0} d ago", min / (60 * 24))
    }
}

// ----------------------------------------------------------------- detail

/** A switch row: the whole row toggles it. */
@Composable
fun SwitchRow(title: String, on: Boolean, enabled: Boolean = true, detail: String? = null, tag: String? = null, onChange: (Boolean) -> Unit) {
    SettingRow(title, detail, Modifier.selectable(selected = on, enabled = enabled, role = Role.Switch) { onChange(!on) }
        .let { if (tag != null) it.testTag(tag) else it }) {
        Switch(checked = on, onCheckedChange = null, enabled = enabled)
    }
}

/**
 * A login: username and password with Copy, the code, its health and Change
 * password on site, the login page and Open site, notes, "Shared" and "Show
 * in decoy", "Added <date>", Delete.
 */
@Composable
fun EntryDetail(e: Entry?, state: UiState, a: DesktopActions) {
    var confirm by remember { mutableStateOf(false) }
    var retiring by remember { mutableStateOf(false) }
    // A passkey for this login, kept as its own entry and shown here; "Remove passkey" asks about one.
    val stored = e?.let { state.passkeys.of[it.id] } ?: emptyList()
    var removing by remember { mutableStateOf<Entry?>(null) }
    val health: LoginHealth? = e?.let { x -> state.health?.logins?.firstOrNull { it.id == x.id } }
    BarPage(
        title = e?.host?.let(::shownSite)?.ifEmpty { DASH } ?: "",
        leading = { BackArrow(a) },
        actions = {
            // Open site (an icon) and Edit, at the top right.
            if (e != null) {
                openSiteUrl(e.host, e.loginUrl)?.let { open ->
                    IconButton(onClick = { a.openSite(open) }, Modifier.testTag("openSite")) {
                        Icon(Icons.OpenInNew, contentDescription = tr("Open site"), tint = MaterialTheme.colorScheme.primary)
                    }
                }
                TextButton(onClick = { a.openEdit(e.id) }, Modifier.testTag("edit")) { Text(tr("Edit")) }
            }
        },
    ) {
        if (e == null) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Hint(tr("Deleted")) }; return@BarPage }
        ScrollBody {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp, bottom = 4.dp)) {
                Monogram(e.host)
                Spacer(Modifier.width(16.dp))
                Text(shownSite(e.host).ifEmpty { DASH }, style = MaterialTheme.typography.headlineSmall)
            }
            // Retired (SPEC.md 6.28): out of the list, Get and AutoFill until restored.
            if (e.retiredAt != 0uL) VCard {
                Column(Modifier.padding(horizontal = Gutter, vertical = 12.dp)) {
                    Text(tr("Retired"), style = MaterialTheme.typography.titleSmall)
                    Text(tr("Not in the list, Get or AutoFill."), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Small(tr("Restore"), { a.setRetired(e.id, false) }, Modifier.padding(horizontal = 4.dp).testTag("restore"))
            }
            if (!(e.username.isEmpty() && e.password.isEmpty())) VCard {
                ValueRow(tr("Username"), e.username, secret = false, a)
                CardDivider()
                ValueRow(tr("Password"), e.password, secret = true, a)
            }
            // Its own passkey (a passkey's entry), then the ones shown with this login.
            e.passkey?.let { pk -> VCard { InfoRow(tr("Passkey"), tr("Sign in to {0} with Vulti on a phone or a Mac", pk.rpId)) } }
            stored.forEach { p ->
                val pk = p.passkey ?: return@forEach
                VCard {
                    InfoRow(tr("Passkey stored"), tr("Sign in to {0} with Vulti on a phone or a Mac", pk.rpId))
                    Small(tr("Remove passkey"), { removing = p }, Modifier.padding(horizontal = 4.dp).testTag("removePasskey"))
                }
            }
            e.totp?.let { VCard { TotpRow(it, a, LocalEnv.current::now) } }
            e.secondFactor?.let { f ->
                VCard { InfoRow(tr("Other two-factor"), say(uniffi.vulti_ffi.secondFactorLabel(f.method)) + if (f.detail.isBlank()) "" else " · ${f.detail}") }
            }
            VCard { LabelRow(e.label) { a.setLabel(e.id, it) } }
            if (e.password.isNotEmpty()) HealthCard(e, health, a)
            UsageCard(e.id, a, addedAndUsed(e, state.usedBefore[e.id] ?: 0L))
            // The login page and alternate sites, if the login has them (Open site is at the top).
            val page = com.vulti.engine.shownPage(e)
            if (page != null || e.altHosts.isNotEmpty()) VCard {
                page?.let { InfoRow(tr("Login page"), it) }
                if (e.altHosts.isNotEmpty()) InfoRow(tr("Alternate sites"), e.altHosts.joinToString(", "))
            }
            if (e.notes.isNotEmpty()) VCard {
                Column(Modifier.padding(horizontal = Gutter, vertical = 12.dp)) {
                    Text(tr("Notes"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    SelectionContainer { Text(e.notes, style = MaterialTheme.typography.bodyLarge) }
                }
            }
            if (e.passwordHistory.isNotEmpty()) PasswordHistoryCard(e.passwordHistory, a)
            VCard {
                if (state.sharing.canShare(e.id)) {
                    SwitchRow(tr("Shared"), e.id in state.sharedIds, enabled = !state.sharing.byKind(e.id), tag = "shared") { a.setShared(e.id, it) }
                    CardDivider()
                }
                SwitchRow(tr("Show in decoy"), e.id in state.decoyIds, enabled = !(state.decoyRetired && e.retiredAt != 0uL), tag = "decoy") { a.setInDecoy(e.id, it) }
            }
            Hint(tr("The decoy vault opens when any other vault name is typed."), Modifier.padding(horizontal = 4.dp), align = TextAlign.Start)
            // Retire and Delete, side by side at the end.
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally)) {
                // Retire (SPEC.md 6.28): the account is gone or unused; it leaves the list, Get and AutoFill.
                if (e.retiredAt == 0uL) Secondary(tr("Retire"), { retiring = true }, Modifier.testTag("retire"), icon = Icons.Archive)
                Secondary(tr("Delete"), { confirm = true }, icon = Icons.Delete, color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (confirm && e != null) {
        if (stored.isEmpty()) Confirm(tr("Delete {0}?", shownSite(e.host)), confirm = tr("Delete"), onConfirm = { confirm = false; a.delete(e.id) }, onDismiss = { confirm = false })
        else Confirm(tr("Delete {0}?", shownSite(e.host)), tr("Its passkey stays in the vault as its own entry."), tr("Delete"),
            onConfirm = { confirm = false; a.delete(e.id) }, onDismiss = { confirm = false })
    }
    removing?.let { p ->
        Confirm(tr("Remove the passkey?"), tr("You can no longer sign in to {0} with it. The password stays.", p.passkey?.rpId ?: shownSite(p.host)), tr("Remove passkey"),
            onConfirm = { removing = null; a.deleteQuietly(listOf(p.id)) }, onDismiss = { removing = null })
    }
    if (retiring && e != null) Confirm(tr("Retire {0}?", shownSite(e.host)), RETIRE_LINE, tr("Retire"), destructive = false,
        onConfirm = { retiring = false; a.setRetired(e.id, true) }, onDismiss = { retiring = false })
}

/** What Retire does (SPEC.md 6.28). */
internal val RETIRE_LINE: String get() = tr("Retire it if the account is gone or you no longer use it. It leaves the list, Get and AutoFill, and stays under Retired.")

/** "Use": how often and where the login is used (SPEC.md 6.28), with a bar a month for the last 12. */
@Composable
private fun UsageCard(id: String, a: DesktopActions, dates: String?) {
    val usage = a.usageOf(id)
    if (usage == null) { dates?.let { Hint(it, Modifier.padding(horizontal = 4.dp), align = TextAlign.Start) }; return }
    val (u, line) = usage
    // Before a use is counted (opening the login counts one a moment later): "Not used yet"
    // over flat bars, at the same height, so the page does not jump when the count comes in.
    val counted = u.total > 0u && line != null
    VCard {
        Column(Modifier.padding(horizontal = Gutter, vertical = 12.dp)) {
            Text(tr("Use"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(4.dp))
            Text(if (counted) say(line!!) else tr("Not used yet"), style = MaterialTheme.typography.bodyLarge,
                color = if (counted) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            Text(if (u.recent == 0u) tr("None in the last 90 days") else tr("{0} in the last 90 days", u.recent),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(10.dp))
            UsageBars(if (counted) u.months.map { it.toInt() } else List(12) { 0 })
            // When it was added and last used.
            dates?.let {
                Spacer(Modifier.height(10.dp))
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** A bar a month, the current month last, scaled to the busiest; months without a use are a thin line. */
@Composable
internal fun UsageBars(months: List<Int>) {
    val top = (months.maxOrNull() ?: 0).coerceAtLeast(1)
    val bar = MaterialTheme.colorScheme.primary
    val empty = MaterialTheme.colorScheme.outlineVariant
    val label = months.joinToString(", ")
    androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(40.dp)
        .semantics { contentDescription = tr("Uses per month, last 12 months: {0}", label) }) {
        val n = months.size.coerceAtLeast(1)
        val gap = 4.dp.toPx()
        val w = (size.width - gap * (n - 1)) / n
        months.forEachIndexed { i, c ->
            val h = if (c == 0) 2.dp.toPx() else (size.height * c / top).coerceAtLeast(3.dp.toPx())
            drawRect(if (c == 0) empty else bar, topLeft = androidx.compose.ui.geometry.Offset(i * (w + gap), size.height - h),
                size = androidx.compose.ui.geometry.Size(w, h))
        }
    }
}

/**
 * An item's detail: its fields (secrets masked, with Reveal and Copy), a
 * card's or ID's Photos (a click opens the gallery), Show QR for a Wi-Fi network,
 * notes, "Show in decoy", "Added <date>", Edit and Delete (with its photos).
 * Items are never shared.
 */
@Composable
fun ItemDetail(e: Entry, state: UiState, a: DesktopActions) {
    val item = e.item!!
    val kind = Items.kind(item.kind)
    val title = Items.title(item)
    var confirm by remember { mutableStateOf(false) }
    var qr by remember { mutableStateOf(false) }
    // The photo the gallery shows; null when closed.
    var gallery by remember(e.id) { mutableStateOf<Int?>(null) }
    val filled = kind?.fields?.filter { !item.fields[it.key].isNullOrEmpty() } ?: emptyList()
    // Fields this version does not know: masked, since it cannot tell whether they are secret.
    // A secret key's type (picked from +) names it; it is not a row.
    val unknown = item.fields.filterKeys { k -> k != PHOTOS && !(k == "type" && kind?.types?.isNotEmpty() == true) && kind?.fields?.none { it.key == k } ?: true }.filterValues { it.isNotEmpty() }.toSortedMap()
    // A card's or ID's photos; one whose entry is gone is skipped.
    val photos = if (item.kind == "card" || item.kind == "identity") {
        val ids = uniffi.vulti_ffi.itemPhotos(item)
        ids.filter { id -> state.entries.any { it.id == id && it.file != null && !it.deleted } }
    } else emptyList()
    BarPage(title = title.ifEmpty { DASH }, leading = { BackArrow(a) },
        actions = { if (kind != null) Small(tr("Edit"), { a.openEdit(e.id) }) }) {
        ScrollBody {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp, bottom = 4.dp)) {
                ItemIcon(item.kind)
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(title.ifEmpty { DASH }, style = MaterialTheme.typography.headlineSmall)
                    Text(say(Items.subtitle(item)), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (filled.isNotEmpty()) VCard {
                filled.forEachIndexed { i, f ->
                    if (i > 0) CardDivider()
                    val v = item.fields[f.key] ?: ""
                    val shown = when {
                        item.kind == "card" && f.key == "number" -> spacedCardNumber(v)
                        f.date -> readableDate(v)
                        else -> v
                    }
                    ValueRow(say(f.label), v, secret = f.secret, a, shown = shown)
                }
            }
            if (unknown.isNotEmpty()) VCard {
                unknown.entries.forEachIndexed { i, (k, v) ->
                    if (i > 0) CardDivider()
                    ValueRow(k, v, secret = true, a)
                }
            }
            if (photos.isNotEmpty()) PhotosRow {
                photos.forEachIndexed { i, id ->
                    PhotoTile(id, tr("Photo {0}", i + 1), load = { photoOf(a, id) }, tag = "photo-$id", onClick = { gallery = i })
                }
            }
            if (item.kind == "wifi" && wifiQr(item) != null) WifiButtons(item.fields, a) { qr = true }
            if (e.notes.isNotEmpty()) VCard {
                Column(Modifier.padding(horizontal = Gutter, vertical = 12.dp)) {
                    Text(if (item.kind == "note") tr("Text") else tr("Notes"), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    SelectionContainer { Text(e.notes, style = MaterialTheme.typography.bodyLarge) }
                }
            }
            VCard {
                // As on a login; the item's photos are never shared with it.
                if (state.sharing.canShare(e.id)) {
                    SwitchRow(tr("Shared"), e.id in state.sharedIds, enabled = !state.sharing.byKind(e.id), tag = "shared") { a.setShared(e.id, it) }
                    CardDivider()
                }
                SwitchRow(tr("Show in decoy"), e.id in state.decoyIds, tag = "decoy") { a.setInDecoy(e.id, it) }
            }
            addedAndUsed(e, state.usedBefore[e.id] ?: 0L)?.let { Hint(it, Modifier.padding(horizontal = 4.dp), align = TextAlign.Start) }
            Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
                Secondary(tr("Delete"), { confirm = true }, icon = Icons.Delete, color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (confirm) Confirm(tr("Delete {0}?", title), if (photos.isNotEmpty()) DELETES_WITH_PHOTOS else DELETES_EVERYWHERE, tr("Delete"),
        onConfirm = { confirm = false; a.delete(e.id) }, onDismiss = { confirm = false })
    gallery?.let { start ->
        if (start < photos.size) PhotoGallery(photos.size, start, photoLabels(item.kind, photos.size), onClose = { gallery = null }) { i ->
            photoFull(a, photos[i])
        }
    }
    // The standard join code: it carries the password in the clear to whoever sees the screen.
    if (qr) Overlay({ qr = false }) {
        Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(item.fields["ssid"] ?: title, style = MaterialTheme.typography.titleLarge)
            wifiQr(item)?.let { QrCard(it, side = 280.dp) }
            Hint(tr("Scan with the camera to join"))
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
            Small(tr("Done"), { qr = false })
        }
    }
}

/**
 * A file: label, file name, size, notes, the "Shared" switch, "Added
 * <date>", and the status line ("On this device", or "Not on this device
 * yet" with Open and Export disabled). Export asks where, with the system's
 * "save as". [shared] is null for a file that cannot be shared (a photo
 * kept with a card or an ID): no switch. [byKind]: the Files switch decides.
 */
@Composable
fun FileDetail(e: Entry, here: Boolean, note: String?, a: DesktopActions, usedBefore: Long = 0L, shared: Boolean? = null, byKind: Boolean = false) {
    val f = e.file!!
    val env = LocalEnv.current
    var confirm by remember { mutableStateOf(false) }
    BarPage(title = f.label.ifEmpty { DASH }, leading = { BackArrow(a) }, actions = { Small(tr("Edit"), { a.openEdit(e.id) }) }) {
        ScrollBody {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp, bottom = 4.dp)) {
                FileIcon()
                Spacer(Modifier.width(16.dp))
                Text(f.label.ifEmpty { DASH }, style = MaterialTheme.typography.headlineSmall)
            }
            if (here) FilePeekCard(e, a)
            VCard {
                InfoRow(tr("File"), f.name)
                CardDivider()
                InfoRow(tr("Size"), fileSize(f.size.toLong()))
            }
            if (e.notes.isNotEmpty()) VCard {
                Column(Modifier.padding(horizontal = Gutter, vertical = 12.dp)) {
                    Text(tr("Notes"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    SelectionContainer { Text(e.notes, style = MaterialTheme.typography.bodyLarge) }
                }
            }
            if (shared != null) VCard { SwitchRow(tr("Shared"), shared, enabled = !byKind, tag = "shared") { a.setShared(e.id, it) } }
            addedAndUsed(e, usedBefore)?.let { Hint(it, Modifier.padding(horizontal = 4.dp), align = TextAlign.Start) }
            Column(Modifier.padding(horizontal = 4.dp).semantics(mergeDescendants = true) {}) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(if (here) linkedGreen else MaterialTheme.colorScheme.outline))
                    Spacer(Modifier.width(8.dp))
                    Text(if (here) tr("On this device") else tr("Not on this device yet"), style = MaterialTheme.typography.bodyLarge)
                }
                if (!here) Hint(tr("Unlock with a device that has it"), Modifier.padding(start = 16.dp, top = 2.dp), align = TextAlign.Start)
            }
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Primary(tr("Open"), { a.openFile(e.id) }, enabled = here)
                Secondary(tr("Export"), { env.saveFile(tr("Export"), f.name)?.let { a.exportFile(e.id, it) } }, enabled = here)
                note?.let { Hint(it) }
            }
            Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
                Secondary(tr("Delete"), { confirm = true }, icon = Icons.Delete, color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (confirm) Confirm(tr("Delete {0}?", f.label), DELETES_EVERYWHERE, tr("Delete"),
        onConfirm = { confirm = false; a.delete(e.id) }, onDismiss = { confirm = false })
}

/**
 * A file's preview on its detail: an image, a PDF's first page or a text's
 * first lines, with "Click to open" under it. A click opens it, as Open does.
 * Nothing shows for a file it can't preview, or while it is read.
 */
@Composable
private fun FilePeekCard(e: Entry, a: DesktopActions) {
    val f = e.file ?: return
    val peek by produceState<com.vulti.desktop.core.FilePeek?>(null, e.id, f.blob) {
        val bytes = suspendCoroutine<ByteArray?> { c -> a.photoBytes(e.id) { c.resume(it) } }
        value = bytes?.let { withContext(Dispatchers.Default) { com.vulti.desktop.core.filePeek(f, it, PEEK_PX) } }
    }
    val p = peek ?: return
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).clickable(onClickLabel = tr("Open")) { a.openFile(e.id) }.testTag("filePeek")
            .semantics(mergeDescendants = true) { contentDescription = tr("Preview of {0}", f.label.ifEmpty { f.name }) },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        when (p) {
            is com.vulti.desktop.core.FilePeek.Picture -> {
                val bitmap = remember(p) { p.image.toComposeImageBitmap() }
                val ratio = bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1)
                Image(bitmap, contentDescription = null,
                    Modifier.heightIn(max = PEEK_HEIGHT.dp).aspectRatio(ratio, matchHeightConstraintsFirst = ratio < 1f).clip(shape)
                        .then(if (p.page) Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape) else Modifier),
                    contentScale = ContentScale.Fit, filterQuality = FilterQuality.Medium)
            }
            is com.vulti.desktop.core.FilePeek.Text -> Text(p.text,
                Modifier.fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(12.dp),
                style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                maxLines = com.vulti.engine.PEEK_TEXT_LINES + 1, overflow = TextOverflow.Ellipsis)
        }
        Text(tr("Click to open"), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private const val PEEK_HEIGHT = 280
/** The preview's longest side in pixels: twice its height on screen. */
private const val PEEK_PX = 2 * PEEK_HEIGHT

/** Open: an image, a text or a PDF inside Vulti, from memory. Closing it drops the decrypted bytes. */
@Composable
fun PreviewScreen(e: Entry?, preview: FilePreview?, a: DesktopActions, title: String? = null) {
    val label = title ?: e?.file?.label ?: ""
    BarPage(title = label, leading = { CloseButton(tr("Close")) { a.back() } }) {
        when (preview) {
            null -> Waiting()
            is FilePreview.Image -> {
                val bitmap = remember(preview) {
                    try { org.jetbrains.skia.Image.makeFromEncoded(preview.bytes).toComposeImageBitmap() } catch (t: Throwable) { null }
                }
                if (bitmap != null) Image(bitmap, contentDescription = label, Modifier.fillMaxSize().padding(8.dp), contentScale = ContentScale.Fit)
                else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Hint(com.vulti.desktop.core.NO_PREVIEW) }
            }
            is FilePreview.Text -> SelectionContainer(Modifier.fillMaxSize()) {
                Text(preview.text, Modifier.verticalScroll(rememberScrollState()).padding(Gutter),
                    style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
            }
            is FilePreview.Pdf -> PdfPreview(preview.pages, label)
        }
    }
}

/** A PDF's pages one under the other, each drawn when it scrolls into view. */
@Composable
private fun PdfPreview(pages: com.vulti.desktop.core.PdfPages, label: String) {
    LazyColumn(Modifier.fillMaxSize().testTag("pdfPages"), contentPadding = PaddingValues(Gutter),
        verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        items(pages.count) { i ->
            val aspect = remember(pages, i) { pages.aspect(i) }
            val page by androidx.compose.runtime.produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, pages, i) {
                value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { pages.render(i)?.toComposeImageBitmap() }
            }
            Box(Modifier.widthIn(max = 900.dp).fillMaxWidth().aspectRatio(aspect)
                .background(androidx.compose.ui.graphics.Color.White, RoundedCornerShape(4.dp))) {
                page?.let { Image(it, contentDescription = tr("{0}, page {1}", label, i + 1), Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
            }
        }
    }
}

// ---------------------------------------------------------------- pending

/** The held saves: each with its site, what it changes, and Update (when it matches a login), Keep both, Discard. */
@Composable
fun PendingList(state: UiState, a: DesktopActions) {
    BarPage(title = pendingTitle(state.pending.size), leading = { BackArrow(a) }) {
        if (state.pending.isEmpty()) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Hint(tr("None||nothing here")) }; return@BarPage }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = Gutter, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(state.pending, key = { it.record }) { p ->
                VCard {
                    Column(Modifier.padding(16.dp)) {
                        // A member's Edit of a shared note is headed by the note's title now.
                        val heading = p.item?.let { state.entries.firstOrNull { e -> e.id == p.matches.firstOrNull() }?.item?.title ?: it.title }
                        Text((heading ?: shownSite(p.host)).ifEmpty { DASH }, style = MaterialTheme.typography.titleMedium)
                        pendingChanges(p, state.entries).filter { it.isNotEmpty() }.forEach { line ->
                            Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3)
                        }
                        // An agent's new password (SPEC.md 6.22): kept only on purpose ("The site took it").
                        if (p.agentChange) {
                            Text(tr("An agent's new password that the site has not been seen to take. Keep it only if you saw the site accept it; otherwise the site still has the old one."),
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("agent-change"))
                        }
                        Spacer(Modifier.height(12.dp))
                        @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            // A member agent's Retire: retired as the user's Retire does (SPEC.md 6.28).
                            // Colour by meaning: the one filled button applies it (gold Update, amber
                            // Retire), Keep both is neutral, Discard red, Keep it green.
                            if (p.agentChange) updateTarget(p.matches)?.let { target ->
                                androidx.compose.material3.OutlinedButton(onClick = { a.resolve(p, SaveResolution.Update(target)) },
                                    modifier = Modifier.testTag("site-took-it")) { Text(tr("The site took it")) }
                            }
                            updateTarget(p.matches)?.takeIf { !p.agentChange }?.let { target ->
                                androidx.compose.material3.Button(onClick = { a.resolve(p, SaveResolution.Update(target)) },
                                    colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                                        containerColor = if (p.retire) reviewAmber else MaterialTheme.colorScheme.primary,
                                        contentColor = MaterialTheme.colorScheme.surface)) { Text(if (p.retire) tr("Retire") else tr("Update")) }
                            }
                            if (p.retire) {
                                ReviewTinted(tr("Keep it"), linkedGreen) { a.resolve(p, SaveResolution.Reject) }
                            } else {
                                if (!p.agentChange) androidx.compose.material3.OutlinedButton(onClick = { a.resolve(p, SaveResolution.AddAsNew) }) { Text(tr("Keep both")) }
                                ReviewTinted(tr("Discard"), MaterialTheme.colorScheme.error) { a.resolve(p, SaveResolution.Reject) }
                            }
                        }
                    }
                }
            }
        }
    }
}

// --------------------------------------------------------------- add code

/**
 * A site's "set up two-factor" link (otpauth://): which login the code goes
 * on (Suggested first), or a new login with it. A login that has a code
 * says "Replaces its code".
 */
@Composable
fun AddCodeScreen(totp: Totp, entries: List<Entry>, a: DesktopActions, used: Map<String, Long> = emptyMap()) {
    var query by remember { mutableStateOf("") }
    // Recent first (with the clock), then by site.
    val loginsBySite = remember(entries) { entries.filter { it.file == null && !it.deleted }.sortedBy { it.host } }
    val recent = remember(loginsBySite, used) { recentOf(loginsBySite, used) }
    val recentIds = remember(recent) { recent.mapTo(HashSet()) { it.id } }
    val logins = remember(loginsBySite, recent) { recentFirst(loginsBySite, recent) }
    val suggested = remember(logins, totp) { logins.filter { codeLooksLike(it, totp) } }
    val others = remember(logins, suggested, query) {
        val q = query.trim().lowercase()
        val ids = suggested.map { it.id }.toSet()
        logins.filter { it.id !in ids && (q.isEmpty() || q in it.host.lowercase() || q in it.username.lowercase()) }.take(200)
    }
    BarPage(title = tr("Add code to"), leading = { CloseButton { a.back() } }) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = Gutter, end = Gutter, bottom = 24.dp)) {
            item(key = "code") {
                SectionHeader(tr("One-time code"))
                VCard {
                    if (totp.issuer.isNotEmpty()) SettingRow(tr("For||a site")) { TrailingValue(totp.issuer) }
                    if (totp.account.isNotEmpty()) SettingRow(tr("Account")) { TrailingValue(totp.account) }
                }
                TextButton(onClick = { a.newLoginWithCode(totp) }, modifier = Modifier.padding(vertical = 8.dp)) {
                    Icon(Icons.Add, contentDescription = null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(tr("New login with this code"))
                }
            }
            if (suggested.isNotEmpty()) {
                item(key = "suggested") { SectionHeader(tr("Suggested")) }
                items(suggested, key = { "s" + it.id }) { e -> CodeTargetRow(e, e.id in recentIds) { a.addCode(e.id, totp) } }
            }
            item(key = "all") {
                SectionHeader(tr("All logins"))
                PillSearch(query, { query = it }, Modifier.padding(vertical = 4.dp))
            }
            items(others, key = { "o" + it.id }) { e -> CodeTargetRow(e, e.id in recentIds) { a.addCode(e.id, totp) } }
        }
    }
}

@Composable
private fun CodeTargetRow(e: Entry, recent: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            WithRecent(recent) { Text(shownSite(e.host).ifEmpty { DASH }, style = MaterialTheme.typography.bodyLarge) }
            if (e.username.isNotEmpty()) Text(e.username, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (e.totp != null) Text(tr("Replaces its code"), style = MaterialTheme.typography.labelMedium, color = reviewAmber)
    }
}

/** Same site name as the code's issuer, or (with no issuer) the same account. */
private fun codeLooksLike(e: Entry, t: Totp): Boolean {
    fun squash(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
    val issuer = squash(t.issuer)
    val name = squash(e.host.substringBefore('.'))
    if (issuer.isNotEmpty() && name.isNotEmpty() && (name in issuer || issuer in name)) return true
    return issuer.isEmpty() && t.account.isNotEmpty() && e.username.equals(t.account, ignoreCase = true)
}

/** A review's other answer, tinted in [color]: Discard (red) or Keep it (green). */
@Composable
private fun ReviewTinted(text: String, color: Color, onClick: () -> Unit) =
    FilledTonalButton(onClick = onClick,
        colors = androidx.compose.material3.ButtonDefaults.filledTonalButtonColors(containerColor = color.copy(alpha = 0.16f), contentColor = color)) { Text(text) }

/** The "+" menu's item kinds: each kind that is its own group (Secret key is one; its form's tab bar picks the type). [tag]: the test tags' prefix. */
@Composable
fun ItemAddItems(except: Set<String> = emptySet(), /** Just these kinds, in this order. */ only: List<String>? = null, tag: String,
                 pick: (kind: String, preset: Map<String, String>) -> Unit) {
    val kinds = Items.kinds.filter { it.group == it.kind && it.kind !in except }
    (only?.mapNotNull { o -> kinds.find { it.kind == o } } ?: kinds).forEach { k ->
        DropdownMenuItem(text = { Text(say(k.name)) }, leadingIcon = { Icon(itemIcon(k.kind), contentDescription = null) },
            onClick = { pick(k.kind, emptyMap()) }, modifier = Modifier.testTag("$tag-${k.kind}"))
    }
}
