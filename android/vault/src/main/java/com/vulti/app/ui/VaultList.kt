// The unlocked vault list of docs/APP-UI.md: filter pill, search, sort,
// rows, link status, and the pending saves to review.
@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.vulti.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.vulti.engine.shownSite
import com.vulti.engine.FileTree
import com.vulti.engine.Items
import com.vulti.engine.Kind
import com.vulti.engine.Sort
import com.vulti.engine.fileLine
import com.vulti.engine.hasFiles
import com.vulti.engine.isLongList
import com.vulti.engine.LabelGroup
import com.vulti.engine.groupsFor
import com.vulti.engine.recentOf
import com.vulti.engine.recentFirst
import com.vulti.engine.sections
import com.vulti.engine.ListSection
import com.vulti.engine.pendingTitle
import com.vulti.engine.shownKinds
import com.vulti.engine.shownSorts
import com.vulti.engine.retiredTag
import com.vulti.engine.RETIRED_NOTE
import com.vulti.engine.updateTarget
import com.vulti.engine.visibleEntries
import java.text.DateFormat
import java.util.Date
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.PendingSave
import uniffi.vulti_ffi.SaveResolution
import com.vulti.engine.say
import com.vulti.engine.tr

// ------------------------------------------------------------- vault list

/** Above the decoy list, and in its help: what holding Get does. */
internal val DECOY_GET_LINE: String get() = tr("Hold Get while locked to find only what the decoy shows.")

@Composable
internal fun VaultList(state: UiState, a: Actions) {
    // All but a passkey shown with its login (PasskeyFolds).
    val all = state.passkeys.listed
    val only = when {
        state.decoyOnly -> state.decoyIds
        state.sharedOnly -> state.sharedIds
        else -> null
    }
    // Filtering, sorting and grouping a large vault is done off the main thread; until the
    // first result the list shows a spinner, and after it the last result stays up while the next is made.
    val shown by produceState<ListView?>(null, all, state.query, state.sort, state.kind, only, state.recent) {
        value = withContext(Dispatchers.Default) { listView(all, state.query, state.sort, state.kind, only, state.recent) }
    }
    val view = shown ?: ListView.EMPTY
    val logins = view.logins
    val withFiles = view.withFiles
    val kind = view.kind
    val visible = view.visible
    val long = view.long
    val secs = view.sections
    val recent = view.recent
    val flat = view.flat
    val recentIds = view.recentIds
    val files = state.filesMode
    val computing = shown == null
    val empty = state.ready && !computing && logins.isEmpty()
    val showHealth = !state.decoyOnly && !state.sharedOnly && (state.health?.checked ?: 0u) > 0u
    // The New Folder / Rename dialog, and the folder whose Delete is being confirmed.
    var naming by remember { mutableStateOf<FolderNaming?>(null) }
    var deleting by remember { mutableStateOf<String?>(null) }
    // A file being dragged onto a folder in the explorer.
    val drag = remember { FileDrag() }
    // Filling in browsers: once, after the first unlock on this device.
    HelpOnce(HelpTopic.Autofill)
    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("Vulti") },
                navigationIcon = {
                    TextButton(onClick = { a.lock() }, modifier = Modifier.padding(start = 4.dp)) {
                        Icon(Icons.Lock, contentDescription = null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(tr("Lock"))
                    }
                },
                actions = {
                    // Sort and the filter are the Passwords side's; files are never in the filter.
                    if (!files) {
                        if (withFiles && state.sort != Sort.RETIRED) KindMenu(kind, view.kindCounts, state.openDialog == "filter", a)
                        SortMenu(state.sort, remember(state.entries, state.sort) { shownSorts(state.entries, state.sort) }, state.openDialog == "sort", a)
                    }
                    // The Inbox: here, who is connected (nothing waits in an unlocked vault).
                    InboxButton(0, a)
                    IconButton(onClick = { a.openSettings() }) { Icon(Icons.Settings, contentDescription = tr("Settings")) }
                },
            )
        },
        floatingActionButton = {
            // The one +: always at the bottom right of the list.
            if (state.ready) {
                AddMenu(state.openDialog == "add", files, { naming = FolderNaming(true, state.fileFolder) }, a) { open ->
                    FloatingActionButton(onClick = open, shape = CircleShape, containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary) { Icon(Icons.Add, contentDescription = tr("Add")) }
                }
            }
        },
        bottomBar = { LinkStatus(state.linkedTo, state.syncedAtMs, if (state.openedWithKey || state.oneDevice) ({ a.askAddDevice() }) else null, state.openedWithKey, showCode = { a.showLinkCode() }) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
            if (state.keyNotSaved && !state.openedWithKey) KeyNotSavedLine(a)
            else if (state.backupDue) BackupDueLine(state.lastBackupAt == null, a)
            state.fetching?.let { FetchLine(it) }
            val withMe = state.sharedBy != null
            if (files) {
                if (state.ready) FileDragHost(drag, Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize()) {
                        FilesTopRow(state.fileFolder, a, drag)
                        SearchField(state.query, a)
                        FileExplorer(state, a, drag, onName = { naming = it }, onDelete = { deleting = it })
                    }
                } else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                return@Column
            }
            // One top row: the pill and its (?), then "with me" and the Passwords | Files switch at the right end.
            if (state.ready) DecoyPill(state.vaultName ?: "", state.decoyOnly, state.sharedOnly,
                if (withMe) state.withMeOnly else null, a)
            // How what is listed here is got while locked: holding Get.
            if (state.ready && state.decoyOnly && !(withMe && state.withMeOnly)) Text(DECOY_GET_LINE,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            if (!empty || (withMe && state.withMeOnly)) SearchField(state.query, a)
            when {
                // Until the first list is made; and while not ready, only if the vault shows nothing yet.
                computing || (!state.ready && logins.isEmpty()) -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                withMe && state.withMeOnly -> SharedWithMe(state, a)
                // Getting the vault: the bar above says so, not "Nothing here yet".
                empty -> if (state.fetching == null) EmptyVault()
                else -> {
                  // Sort Label: the groups folded from their header (kept while the app runs).
                  var foldedLabels by rememberSaveable { mutableStateOf("") }
                  // What the rows read, as one value: a row recomposes only when its own entry or these change.
                  val menuFirst = if (state.openDialog == "row") flat.firstOrNull()?.id else null
                  val rows = remember(state.decoyIds, state.sharedIds, state.sharing, state.decoyRetired, menuFirst, state.passkeys) {
                      RowContext(state.decoyIds, state.sharedIds, state.sharing, state.decoyRetired, menuFirst, state.passkeys.of.keys)
                  }
                  LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 88.dp)) {
                    if (state.pending.isNotEmpty()) item(key = "pending") { PendingBanner(state.pending.size, a) }
                    state.lostDevices.forEach { d -> item(key = "lost:${d.id}") { LostDeviceCard(d, a) } }
                    // The shared filter is where sharing is run from: the share code and who gets what, above its list.
                    if (state.sharedOnly) item(key = "sharing") {
                        Column {
                            ShowShareCode(a)
                            SectionHeader(tr("Shared with"))
                            MemberRows(state.members, state.memberDigests)
                            HorizontalDivider(Modifier.padding(top = 8.dp))
                        }
                    }
                    if (state.quickBuilding) item(key = "quick-building") {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(10.dp))
                            Text(tr("Preparing Get and AutoFill for these logins…"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (showHealth) state.health?.let { h -> item(key = "health") { HealthBanner(h, a) } }
                    val row: @Composable (Entry) -> Unit = { e -> VaultRow(e, rows, a) }
                    if (long) longListItems(recent, secs, row) { site -> a.openSitePage(site.host) }
                    else if (view.labels != null) view.labels.forEachIndexed { i, g ->
                        // Sort Label: a group a label, headed by its name, as Recent and All are.
                        val folded = foldKey(g.label) in foldedSet(foldedLabels)
                        item(key = "group:label:${g.label}") {
                            GroupHeader(g.name, Modifier.padding(start = 16.dp, end = 16.dp, top = if (i == 0) 0.dp else RECENT_GROUP_GAP),
                                count = g.entries.size, folded = folded) { foldedLabels = toggleFold(foldedLabels, g.label) }
                        }
                        if (!folded) items(g.entries, key = { it.id }) { e -> VaultRow(e, rows, a, recent = e.id in recentIds) }
                    }
                    else if (state.sort == Sort.RETIRED) {
                        // Retired logins (SPEC.md 6.28): apart under their own header, each with its date.
                        item(key = "group:retired") { GroupHeader(tr("Retired"), Modifier.padding(horizontal = 16.dp), count = flat.size) }
                        items(flat, key = { it.id }) { e -> VaultRow(e, rows, a) }
                        if (flat.isNotEmpty()) item(key = "retired-note") {
                            Text(RETIRED_NOTE, Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    else if (recent.isEmpty() || recent.size == flat.size) items(flat, key = { it.id }) { e -> VaultRow(e, rows, a, recent = e.id in recentIds) }
                    else {
                        // Recent as a group of its own, a space, then the rest under "All".
                        item(key = "group:recent") { RecentGroupHeader(true, Modifier.padding(horizontal = 16.dp)) }
                        items(recent, key = { it.id }) { e -> VaultRow(e, rows, a, recent = true) }
                        item(key = "group:all") { RecentGroupHeader(false, Modifier.padding(start = 16.dp, end = 16.dp, top = RECENT_GROUP_GAP)) }
                        items(flat.drop(recent.size), key = { it.id }) { e -> VaultRow(e, rows, a) }
                    }
                    if (visible.isEmpty()) item(key = "none") {
                        Text(tr("None found"), Modifier.fillMaxWidth().padding(top = 48.dp), textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                  }
                }
            }
        }
    }
    naming?.let { n -> FolderNameDialog(n, state.fileFolders, a) { naming = null } }
    deleting?.let { p -> DeleteFolderDialog(p, all, a) { deleting = null } }
}

/** What the Passwords side shows, made off the main thread by [listView]. */
internal class ListView(
    /** Everything but files: files live in the explorer (the Files side). */
    val logins: List<Entry>,
    /** The filter is there only while the vault holds a code or an item; without one it is All. */
    val withFiles: Boolean,
    val kind: Kind,
    val visible: List<Entry>,
    /** Long lists (APP-UI.md): Recent, letter sections, site rows and the index; otherwise one flat list. */
    val long: Boolean,
    val sections: List<ListSection>,
    val recent: List<Entry>,
    /** A flat list (a search, a short vault, a filter): its Recent first, each with the clock, then the rest. */
    val flat: List<Entry>,
    val recentIds: Set<String>,
    /** The filter's kinds and how many of each, when there is a filter. */
    val kindCounts: Map<Kind, Int>,
    /** Sort Label: the groups, in order; null for any other sort. */
    val labels: List<LabelGroup>? = null,
) {
    companion object { val EMPTY = ListView(emptyList(), false, Kind.ALL, emptyList(), false, emptyList(), emptyList(), emptyList(), emptySet(), emptyMap()) }
}

internal fun listView(all: List<Entry>, query: String, sort: Sort, stateKind: Kind, only: Set<String>?, used: Map<String, Long>): ListView {
    // Files and notes live in the explorer; a search here still finds notes.
    val logins = all.filter { it.file == null && (query.isNotBlank() || !FileTree.isNote(it)) }
    val withFiles = hasFiles(logins)
    val kind = if (withFiles && stateKind != Kind.FILES && stateKind != Kind.NOTES) stateKind else Kind.ALL
    val visible = visibleEntries(logins, query, sort, kind, only)
    val long = isLongList(sort, query, wholeVault = only == null)
    val counts = if (!withFiles) emptyMap() else shownKinds(logins, kind).filter { it != Kind.FILES && it != Kind.NOTES }
        .associateWith { k -> logins.count { k.matches(it) && (only == null || it.id in only) } }
    // Sort Retired has no Recent group: its rows are all under Retired.
    val recent = if (sort == Sort.RETIRED) emptyList() else recentOf(visible, used)
    // Sort Label: the groups in their order, Recent not moved out of them (its rows keep the clock).
    val labels = groupsFor(sort, visible)
    return ListView(logins, withFiles, kind, visible, long, if (long) sections(visible) else emptyList(), recent,
        if (long || labels != null || sort == Sort.RETIRED) visible else recentFirst(visible, recent), recent.mapTo(HashSet()) { it.id }, counts, labels)
}

/** One entry's row in the vault list, with its decoy and shared labels and its long-press menu. */
@Composable
private fun VaultRow(e: Entry, rows: RowContext, a: Actions, recent: Boolean = false) {
    // null: no decoy label or action (a file). Anything `shareableKinds` names can be
    // shared; while its kind's switch is on it is shared anyway and the row offers neither.
    val inDecoy = if (e.file == null) e.id in rows.decoyIds else null
    EntryRow(e, inDecoy, e.id == rows.menuFirst,
        onToggle = { on -> a.setInDecoy(e.id, on) },
        shared = if (rows.sharing.canShare(e.id)) e.id in rows.sharedIds else null, shareAll = rows.sharing.byKind(e.id),
        onShare = { on -> a.setShared(e.id, on) }, recent = recent,
        decoyFixed = rows.decoyRetired && e.retiredAt != 0uL, passkey = e.id in rows.withPasskey) { a.openDetail(e.id) }
}

/** What every row of the list reads besides its entry; [menuFirst]: the row whose menu the demo opens. */
@androidx.compose.runtime.Immutable
private class RowContext(val decoyIds: Set<String>, val sharedIds: Set<String>, val sharing: com.vulti.engine.Sharing.View,
                         val decoyRetired: Boolean, val menuFirst: String?, val withPasskey: Set<String> = emptySet())

/**
 * The filter pill at the top of the list: `<vault name as typed>` shows
 * everything, `shared` only what other people get, `decoy` only what is
 * marked for the decoy. Search and sort apply within each. The list's one
 * top row: "with me" (when shown) and the Passwords | Files switch at its right end.
 */
@Composable
private fun DecoyPill(vaultName: String, decoyOnly: Boolean, sharedOnly: Boolean, withMe: Boolean?, a: Actions) {
    val current = if (withMe == true) 3 else if (decoyOnly) 2 else if (sharedOnly) 1 else 0
    val colors = MaterialTheme.colorScheme
    // The same height and the same switch place as the Files side's top row, so Passwords | Files doesn't jump.
    Row(Modifier.fillMaxWidth().padding(top = 4.dp).padding(horizontal = 12.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
      // The pill and its (?) take what is left, so the switch is always at the right end.
      Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
        Surface(shape = CircleShape, color = colors.surfaceContainerHigh, modifier = Modifier.weight(1f, fill = false)) {
            Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                for ((label, value) in listOf(vaultName to 0, SHARED to 1, DECOY to 2)) {
                    val selected = current == value
                    Surface(
                        shape = CircleShape,
                        color = if (selected) colors.secondaryContainer else Color.Transparent,
                        contentColor = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                        modifier = Modifier.clip(CircleShape)
                            .selectable(selected = selected, role = Role.Tab) {
                                when (value) {
                                    0 -> { a.setDecoyOnly(false); a.setSharedOnly(false); a.setWithMeOnly(false) }
                                    1 -> a.setSharedOnly(true)
                                    else -> a.setDecoyOnly(true)
                                }
                            },
                    ) {
                        // With "with me" and the switch beside them the segments fit a narrow phone: the name gives way first.
                        val narrow = true
                        Box(Modifier.heightIn(min = 40.dp).widthIn(min = if (narrow) 56.dp else 72.dp, max = if (narrow) 110.dp else 140.dp)
                            .padding(horizontal = if (narrow) 8.dp else 12.dp),
                            contentAlignment = Alignment.Center) {
                            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        // The shared segment has its own help; the others the decoy's.
        // Each pill's own help: the vault, sharing, or the decoy.
        val topic = when (current) { 0 -> HelpTopic.Vault; 2 -> HelpTopic.Decoy; else -> HelpTopic.Sharing }
        key(topic) { HelpButton(topic) }
      }
        Spacer(Modifier.width(8.dp))
        // Someone else's logins: apart from this vault's, at the right end.
        if (withMe != null) {
            val on = current == 3
            Surface(
                shape = CircleShape,
                color = if (on) colors.primary else Color.Transparent,
                contentColor = if (on) colors.onPrimary else colors.primary,
                border = BorderStroke(1.dp, colors.primary),
                modifier = Modifier.clip(CircleShape).selectable(selected = on, role = Role.Tab) { a.setWithMeOnly(!on) },
            ) {
                Box(Modifier.heightIn(min = 36.dp).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                    Text(WITH_ME, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
            }
            Spacer(Modifier.width(6.dp))
        }
        // Passwords | Files, at the right end of the same row.
        ModeSwitch(false, a)
    }
}

/** "with me": what someone shared with this phone (sites, then notes, the other items and files), names only; who and Leave under them. */
@Composable
private fun SharedWithMe(state: UiState, a: Actions) {
    val from = state.sharedBy ?: return
    val q = state.query.trim().lowercase()
    val sites = state.sharedSites?.filter { q.isEmpty() || it.contains(q) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        when {
            state.sharedSitesMissing -> item { Hint(tr("Scan {0}'s code again to see them", from), Modifier.padding(Gutter)) }
            sites == null -> item {
                Box(Modifier.fillMaxWidth().padding(top = 48.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
            sites.isEmpty() -> item {
                Text(if (q.isEmpty()) tr("Nothing shared yet") else tr("None found"), Modifier.fillMaxWidth().padding(top = 48.dp),
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            // By position: a note, an item and a file may share a name with a site.
            else -> items(sites.size) { i ->
                ListItem(headlineContent = { Text(sites[i]) })
            }
        }
        item { Box(Modifier.padding(horizontal = 8.dp, vertical = 8.dp)) { SharedByLine(from, state.openDialog == "leave", a, state.sharedUpdatedMs) } }
    }
}

/**
 * Add's "Save to" on a device with its own vault and logins [from] shared
 * with it: My vault, or theirs (they get it when they next connect).
 */
@Composable
internal fun SaveToChoice(from: String, toShared: Boolean, set: (Boolean) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(tr("Save to"), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !toShared, onClick = { set(false) }, label = { Text(tr("My vault")) })
            FilterChip(selected = toShared, onClick = { set(true) }, label = { Text(tr("Shared by {0}", from)) })
        }
    }
}

/** The small "shared" pill on a row that other people get. */
@Composable
internal fun SharedLabel() = RowLabel(SHARED, linkedGreen)

/** The small clock beside a login in Recent (APP-UI.md "Recent"), in every list of logins. */
@Composable
internal fun RecentMark(modifier: Modifier = Modifier) =
    Icon(Icons.Recent, contentDescription = tr("Recent"), tint = MaterialTheme.colorScheme.primary, modifier = modifier.size(16.dp))

/** The space between a list's Recent group and the rest (APP-UI.md "Recent groups"). */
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

/** The small "decoy" pill on a row that is in the decoy. */
@Composable
internal fun DecoyLabel() = RowLabel(DECOY, decoyRed)

/** A retired login's pill in sort Retired: "retired 3 Dec 2026", in the quiet text colour. */
@Composable
internal fun RetiredLabel(at: ULong) = RowLabel(retiredTag(at), MaterialTheme.colorScheme.onSurfaceVariant)

/** A small tinted pill on a row: green "shared", red "decoy" (the same on Apple). */
@Composable
private fun RowLabel(text: String, color: Color) {
    Surface(shape = CircleShape, color = color.copy(alpha = 0.15f), contentColor = color) {
        Text(text, Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold))
    }
}

/** "+", per side: on the Files side ([files]) New Note, the photos, File, then New Folder; on Passwords Login, the item kinds and the imports. [button] opens the menu. */
@Composable
private fun AddMenu(openAtStart: Boolean, files: Boolean, newFolder: () -> Unit, a: Actions, button: @Composable (open: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(openAtStart) }
    Box {
        button { open = true }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (files) {
                DropdownMenuItem(text = { Text(tr("New Note")) }, leadingIcon = { Icon(itemIcon("note"), contentDescription = null) },
                    onClick = { open = false; a.openNewItem("note") })
                DropdownMenuItem(text = { Text(tr("Take Photo")) }, leadingIcon = { Icon(Icons.File, contentDescription = null) },
                    onClick = { open = false; a.takePhoto() })
                DropdownMenuItem(text = { Text(tr("Choose from Photos")) }, leadingIcon = { Icon(Icons.File, contentDescription = null) },
                    onClick = { open = false; a.pickPhotos() })
                DropdownMenuItem(text = { Text(tr("File")) }, leadingIcon = { Icon(Icons.File, contentDescription = null) },
                    onClick = { open = false; a.pickFile() })
                HorizontalDivider()
                DropdownMenuItem(text = { Text(tr("New Folder")) }, leadingIcon = { Icon(Icons.NewFolder, contentDescription = null) },
                    onClick = { open = false; newFolder() })
            } else {
                DropdownMenuItem(text = { Text(tr("Login")) }, leadingIcon = { Icon(Icons.Key, contentDescription = null) },
                    onClick = { open = false; a.openEdit(null) })
                // Notes live on the Files side, so they are added there.
                ItemAddItems(except = setOf("note")) { kind, preset -> open = false; a.openNewItem(kind, preset) }
                HorizontalDivider()
                DropdownMenuItem(text = { Text(tr("Import Passwords…")) }, leadingIcon = { Icon(Icons.Download, contentDescription = null) },
                    onClick = { open = false; a.pickPasswords() })
                DropdownMenuItem(text = { Text(tr("Import Codes…")) }, leadingIcon = { Icon(Icons.QrScan, contentDescription = null) },
                    onClick = { open = false; a.beginCodeImport() })
            }
        }
    }
}

/** All / Logins / Files, beside the sort menu. Its button names the current choice. */
@Composable
private fun KindMenu(kind: Kind, counts: Map<Kind, Int>, openAtStart: Boolean, a: Actions) {
    var open by remember { mutableStateOf(openAtStart) }
    Box {
        TextButton(onClick = { open = true }, modifier = Modifier.semantics { contentDescription = tr("Show {0}", kind.label) }) {
            Text(kind.label, style = MaterialTheme.typography.titleSmall)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            counts.keys.forEach { k ->
                DropdownMenuItem(
                    // What each option would show (the decoy segment applies; the search does not).
                    text = { Text("${k.label} (${counts[k] ?: 0})") },
                    onClick = { a.setKind(k); open = false },
                    trailingIcon = { if (k == kind) Icon(Icons.Check, contentDescription = tr("Selected")) },
                )
            }
        }
    }
}

@Composable
private fun SortMenu(sort: Sort, sorts: List<Sort>, openAtStart: Boolean, a: Actions) {
    var open by remember { mutableStateOf(openAtStart) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Sort, contentDescription = tr("Sort")) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            sorts.forEach { s ->
                DropdownMenuItem(
                    text = { Text(s.label) },
                    onClick = { a.setSort(s); open = false },
                    trailingIcon = { if (s == sort) Icon(Icons.Check, contentDescription = tr("Selected")) },
                )
            }
        }
    }
}

/** A pill search field under the app bar. */
@Composable
private fun SearchField(query: String, a: Actions) {
    var text by rememberSaveable { mutableStateOf(query) }
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = CircleShape, color = colors.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 8.dp).height(52.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 16.dp, end = 4.dp)) {
            Icon(Icons.Search, contentDescription = null, tint = colors.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (text.isEmpty()) Text(tr("Search"), style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
                BasicTextField(
                    value = text,
                    onValueChange = { text = it; a.setQuery(it) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Search),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = tr("Search") },
                )
            }
            if (text.isNotEmpty()) {
                IconButton(onClick = { text = ""; a.setQuery("") }) { Icon(Icons.Close, contentDescription = tr("Clear search")) }
            }
        }
    }
}

@Composable
private fun PendingBanner(count: Int, a: Actions) {
    Surface(
        onClick = { a.openPending() },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 8.dp),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Alert, contentDescription = null, tint = reviewAmber)
            Spacer(Modifier.width(16.dp))
            Text(pendingTitle(count), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * A device unseen for a month (SPEC.md 6.37), on the list and under
 * Settings' devices: Replace device starts Add device in its place (a
 * two-device vault: with the emergency key, read first);
 * I still have it hides the card for that device for 30 days.
 */
@Composable
internal fun LostDeviceCard(d: LostDevice, a: Actions) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 8.dp),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Alert, contentDescription = null, tint = reviewAmber)
                Spacer(Modifier.width(16.dp))
                Text(tr("{0} hasn't synced in a month. Still have it?", d.name), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { a.keepDevice(d.id) }) { Text(tr("I still have it")) }
                TextButton(onClick = { a.replaceDevice(d.name) }) { Text(tr("Replace device")) }
            }
        }
    }
}

@Composable
internal fun Monogram(host: String) {
    Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
        Text(shownSite(host).firstOrNull()?.uppercase() ?: dash, style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

/** A file's icon: a document instead of the login's monogram. */
@Composable
internal fun FileIcon() {
    Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
        Icon(Icons.File, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(22.dp))
    }
}

/**
 * [inDecoy]: whether a login is marked "Show in decoy"; null for a file,
 * which cannot be. [shared]: whether other people get it; null for an entry
 * that can never be shared. A long press opens its quick actions: Add to
 * decoy / Remove from decoy (disabled for a retired login while [decoyFixed]:
 * "Use retired logins as decoy" puts it there), and Share / Stop sharing
 * (neither while [shareAll]: its kind is switched on in Settings, Sharing).
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun EntryRow(e: Entry, inDecoy: Boolean?, menuOpen: Boolean, onToggle: (Boolean) -> Unit,
                     shared: Boolean? = null, shareAll: Boolean = false, onShare: (Boolean) -> Unit = {}, recent: Boolean = false,
                     decoyFixed: Boolean = false, passkey: Boolean = false, onClick: () -> Unit) {
    val line = loginLine(e, passkey)
    val f = e.file
    if (f != null) {
        // The label, and under it the type and size: "PDF · 1.2 MB"; a long press for Share / Stop sharing.
        var menu by remember { mutableStateOf(false) }
        val offer = shared != null && !shareAll
        Box {
            ListItem(
                headlineContent = { Text(f.label.ifEmpty { dash }) },
                supportingContent = { Text(fileLine(f)) },
                leadingContent = { FileIcon() },
                trailingContent = if (shared == true) ({ SharedLabel() }) else null,
                modifier = (if (offer) Modifier.combinedClickable(onClick = onClick, onLongClick = { menu = true },
                    onLongClickLabel = if (shared == true) tr("Stop sharing") else tr("Share")) else Modifier.clickable(onClick = onClick))
                    .padding(horizontal = 4.dp),
            )
            if (offer) DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text(if (shared == true) tr("Stop sharing") else tr("Share")) }, onClick = { menu = false; onShare(shared != true) })
            }
        }
        return
    }
    val item = e.item
    if (item != null && inDecoy != null) {
        // The title, the kind under it, and the decoy pill; a long press for Add to / Remove from decoy.
        var menu by remember { mutableStateOf(menuOpen) }
        val action = if (inDecoy) tr("Remove from decoy") else tr("Add to decoy")
        Box {
            ListItem(
                headlineContent = { Text(Items.title(item)) },
                supportingContent = { Text(say(Items.subtitle(item))) },
                leadingContent = { ItemIcon(item.kind) },
                trailingContent = if (inDecoy || shared == true) ({
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (shared == true) SharedLabel()
                        if (inDecoy) DecoyLabel()
                    }
                }) else null,
                modifier = Modifier
                    .combinedClickable(onClick = onClick, onLongClick = { menu = true }, onLongClickLabel = action)
                    .padding(horizontal = 4.dp),
            )
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text(action) }, onClick = { menu = false; onToggle(!inDecoy) })
                if (shared != null && !shareAll) {
                    DropdownMenuItem(text = { Text(if (shared) tr("Stop sharing") else tr("Share")) }, onClick = { menu = false; onShare(!shared) })
                }
            }
        }
        return
    }
    val retired = e.retiredAt > 0uL
    if (inDecoy == null) {
        ListItem(
            headlineContent = { WithRecent(recent) { Text(shownSite(e.host).ifEmpty { dash }) } },
            supportingContent = line?.let { { Text(it) } },
            leadingContent = { Monogram(e.host) },
            trailingContent = if (retired) ({ RetiredLabel(e.retiredAt) }) else null,
            modifier = Modifier.clickable(onClick = onClick).padding(horizontal = 4.dp),
        )
        return
    }
    var menu by remember { mutableStateOf(menuOpen) }
    val action = if (inDecoy) tr("Remove from decoy") else tr("Add to decoy")
    Box {
        ListItem(
            headlineContent = { WithRecent(recent) { Text(shownSite(e.host).ifEmpty { dash }) } },
            supportingContent = line?.let { { Text(it) } },
            leadingContent = { Monogram(e.host) },
            trailingContent = if (inDecoy || shared == true || retired) ({
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (retired) RetiredLabel(e.retiredAt)
                    if (shared == true) SharedLabel()
                    if (inDecoy) DecoyLabel()
                }
            }) else null,
            modifier = Modifier
                .combinedClickable(onClick = onClick, onLongClick = { menu = true }, onLongClickLabel = action)
                .padding(horizontal = 4.dp),
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(action) }, enabled = !decoyFixed, onClick = { menu = false; onToggle(!inDecoy) })
            if (shared != null && !shareAll) {
                DropdownMenuItem(text = { Text(if (shared) tr("Stop sharing") else tr("Share")) }, onClick = { menu = false; onShare(!shared) })
            }
        }
    }
}

/** Under a site in the list: its username, and "Passkey" for a passkey's own entry or a login shown with one ([passkey]). */
internal fun loginLine(e: Entry, passkey: Boolean = false): String? = when {
    e.passkey != null || passkey -> listOf(e.username, tr("Passkey")).filter { it.isNotEmpty() }.joinToString(" · ")
    e.username.isEmpty() -> null
    else -> e.username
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
 * Green dot "Linked to <name>" or grey dot "Not linked", and "Synced <time>": small, always there.
 * Opened with the emergency key there is no link to speak of: the bar says that instead, with Add device.
 */
@Composable
private fun LinkStatus(linkedTo: String?, syncedAtMs: Long, addDevice: (() -> Unit)? = null, withKey: Boolean = true, showCode: () -> Unit = {}) {
    val context = LocalContext.current
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (addDevice != null) {
                EmergencyStatus(withKey, addDevice)
            } else {
                // A tap shows the unlock code again, for another device to open too.
                Column(
                    Modifier.fillMaxWidth().clickable(onClickLabel = tr("Show the code your other device scans"), onClick = showCode)
                        .semantics(mergeDescendants = true) {},
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(if (linkedTo != null) linkedGreen else MaterialTheme.colorScheme.outline))
                        Spacer(Modifier.width(6.dp))
                        Text(linkedTo?.let { tr("Linked to {0}", it) } ?: tr("Not linked"), style = MaterialTheme.typography.labelLarge)
                    }
                    if (syncedAtMs > 0) {
                        val time = android.text.format.DateFormat.getTimeFormat(context).format(Date(syncedAtMs))
                        Text(tr("Synced {0}", time), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

/** In the status bar after "Opening with the emergency key": the key, the words in amber, and Add device. */
@Composable
private fun EmergencyStatus(withKey: Boolean, addDevice: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        // A one-device vault without the key held was opened by its watch.
        Icon(if (withKey) Icons.Key else Icons.Watch, contentDescription = null, tint = reviewAmber, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(if (withKey) tr("Opened with your key") else tr("Opened with your watch"), style = MaterialTheme.typography.labelMedium, color = reviewAmber)
        TextButton(onClick = addDevice, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            modifier = Modifier.heightIn(min = 32.dp)) { Text(tr("Add device"), style = MaterialTheme.typography.labelMedium) }
    }
}

// ----------------------------------------------------------------- pending

@Composable
internal fun PendingList(pending: List<PendingSave>, entries: List<Entry>, a: Actions) {
    // Nothing left to review: back to the list.
    LaunchedEffect(pending.isEmpty()) { if (pending.isEmpty()) a.back() }
    Scaffold(topBar = { TopAppBar(title = { Text(pendingTitle(pending.size)) }, navigationIcon = { BackArrow(a) }) }) { padding ->
        if (pending.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { Hint(tr("None||nothing here")) }
            return@Scaffold
        }
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
            contentPadding = PaddingValues(horizontal = Gutter, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(pending, key = { it.record }) { p ->
                // Resolved rows slide away; the rest close the gap.
                Card(Modifier.fillMaxWidth().animateItem(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    Column(Modifier.padding(16.dp)) {
                        // A member's Edit of a shared note is headed by the note's title now.
                        val heading = p.item?.let { entries.firstOrNull { e -> e.id == updateTarget(p.matches) }?.item?.title ?: it.title }
                        Text((heading ?: shownSite(p.host)).ifEmpty { dash }, style = MaterialTheme.typography.titleMedium)
                        pendingChanges(p, entries.firstOrNull { it.id == updateTarget(p.matches) }).forEach { line ->
                            Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3)
                        }
                        // An agent's new password (SPEC.md 6.22): kept only on purpose ("The site took it").
                        if (p.agentChange) {
                            Text(tr("An agent's new password that the site has not been seen to take. Keep it only if you saw the site accept it; otherwise the site still has the old one."),
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                        }
                        Spacer(Modifier.height(12.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            // A member agent's Retire: retired as the user's Retire does (SPEC.md 6.28).
                            // Colour by meaning: the one filled button applies it (gold Update, amber
                            // Retire), Keep both is neutral, Discard red, Keep it green.
                            if (p.agentChange) updateTarget(p.matches)?.let { target ->
                                OutlinedButton(onClick = { a.resolve(p, SaveResolution.Update(target)) }) { Text(tr("The site took it")) }
                            }
                            updateTarget(p.matches)?.takeIf { !p.agentChange }?.let { target ->
                                ReviewFilled(if (p.retire) tr("Retire") else tr("Update"), if (p.retire) reviewAmber else MaterialTheme.colorScheme.primary) {
                                    a.resolve(p, SaveResolution.Update(target))
                                }
                            }
                            if (p.retire) {
                                ReviewTinted(tr("Keep it"), linkedGreen) { a.resolve(p, SaveResolution.Reject) }
                            } else {
                                if (!p.agentChange) OutlinedButton(onClick = { a.resolve(p, SaveResolution.AddAsNew) }) { Text(tr("Keep both")) }
                                ReviewTinted(tr("Discard"), MaterialTheme.colorScheme.error) { a.resolve(p, SaveResolution.Reject) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** A review's main action, filled in [color]: Update (gold) or Retire (amber). */
@Composable
private fun ReviewFilled(text: String, color: Color, onClick: () -> Unit) =
    androidx.compose.material3.Button(onClick = onClick,
        colors = ButtonDefaults.buttonColors(containerColor = color, contentColor = MaterialTheme.colorScheme.surface)) { Text(text) }

/** A review's other answer, tinted in [color]: Discard (red) or Keep it (green). */
@Composable
private fun ReviewTinted(text: String, color: Color, onClick: () -> Unit) =
    FilledTonalButton(onClick = onClick,
        colors = ButtonDefaults.filledTonalButtonColors(containerColor = color.copy(alpha = 0.16f), contentColor = color)) { Text(text) }

/** What a held save shows: for a locked Edit, what it changes in the login it matches. */
private fun pendingChanges(p: PendingSave, current: Entry?): List<String> {
    p.item?.let { return pendingNoteChanges(p, it, current) }
    if (p.retire) return listOfNotNull(p.username.ifEmpty { null }, tr("Asked to retire: no longer used"))
    if (current == null) return listOfNotNull(p.username.ifEmpty { null })
    val edit = p.editOf != null
    // Only what Update sets (`changes`): the login keeps the rest.
    val sets = p.changes.toSet()
    val lines = mutableListOf(if (!edit || "username" !in sets || current.username == p.username) current.username.ifEmpty { p.username }
        else "${current.username} → ${p.username}")
    pendingPasswordLine(uniffi.vulti_ffi.pendingPassword(p, current))?.let { lines += it }
    if (edit && "notes" in sets && current.notes != p.notes) lines += if (p.notes.isEmpty()) tr("Notes removed") else tr("Notes: {0}", p.notes)
    if (edit && "note_line" in sets) lines += tr("Note added: {0}", p.noteLine)
    if (edit && "totp" in sets) lines += if (current.totp != null || current.ownerCode) tr("New 2FA code") else tr("2FA code added")
    val f = p.secondFactor
    if (edit && "second_factor" in sets && f != null && f != current.secondFactor)
        lines += tr("Other two-factor: {0}", listOf(say(uniffi.vulti_ffi.secondFactorLabel(f.method)), f.detail).filter { it.isNotEmpty() }.joinToString(" · "))
    return lines.filter { it.isNotEmpty() }
}

/** A member's Edit of a shared secure note (SPEC.md 6.11): its new title and text, as Update sets them. */
private fun pendingNoteChanges(p: PendingSave, item: uniffi.vulti_ffi.Item, current: Entry?): List<String> {
    val sets = p.changes.toSet()
    val lines = mutableListOf(tr("Shared note edited"))
    if ("title" in sets && current?.item?.title != item.title) lines += tr("Title: {0}", item.title.ifEmpty { tr("(none)") })
    if ("notes" in sets && current?.notes != p.notes) lines += if (p.notes.isBlank()) tr("Text removed") else tr("Text: {0}", p.notes)
    return lines
}

/** A held save's password line: "New password" only when the login never had it; null when it is the same. */
private fun pendingPasswordLine(p: uniffi.vulti_ffi.PendingPassword): String? {
    fun day(t: ULong) = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(t.toLong() * 1000))
    return when (p) {
        is uniffi.vulti_ffi.PendingPassword.Same -> null
        is uniffi.vulti_ffi.PendingPassword.Earlier -> tr("Earlier password, used until {0}", day(p.until))
        is uniffi.vulti_ffi.PendingPassword.Older -> tr("Older password, saved before the change on {0}", day(p.changed))
        is uniffi.vulti_ffi.PendingPassword.New -> tr("New password")
    }
}
