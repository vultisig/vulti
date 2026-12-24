// The vault list's "Passwords | Files" switch and the Files side, the file
// explorer (docs/APP-UI.md "Files"): the top row (where it is, the way back
// up), the folders inside the open one, then its files; a search looks in every folder. Which folders
// and files go where is the engine's FileTree (ListModel.kt, shared with the
// desktop app).
@file:OptIn(ExperimentalFoundationApi::class)

package com.vulti.app.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vulti.engine.FileTree
import com.vulti.engine.fileLine
import uniffi.vulti_ffi.Entry
import com.vulti.engine.tr

/** New Folder inside [path] ([isNew]) or Rename of folder [path]. */
internal data class FolderNaming(val isNew: Boolean, val path: String)

/** "Passwords | Files" as two icons (key, folder), at the right end of the list's top row. */
@Composable
internal fun ModeSwitch(files: Boolean, a: Actions) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = CircleShape, color = colors.surfaceContainerHigh) {
        Row(Modifier.padding(4.dp)) {
            for ((label, on) in listOf(tr("Passwords") to false, tr("Files") to true)) {
                val selected = files == on
                Surface(
                    shape = CircleShape,
                    color = if (selected) colors.secondaryContainer else Color.Transparent,
                    contentColor = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                    modifier = Modifier.clip(CircleShape)
                        .selectable(selected = selected, role = Role.Tab) { if (!selected) a.setFilesMode(on) }
                        .semantics { contentDescription = label },
                ) {
                    Box(Modifier.size(width = 44.dp, height = 36.dp), contentAlignment = Alignment.Center) {
                        Icon(if (on) Icons.Folder else Icons.Key, contentDescription = null, Modifier.size(20.dp))
                    }
                }
            }
        }
    }
}

/**
 * The Files side's top row: where the explorer is on the left ("Files" at the
 * top; inside a folder "‹" up one level and the folder's name), the switch on the right.
 */
@Composable
internal fun FilesTopRow(folder: String, a: Actions, drag: FileDrag) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(top = 4.dp).padding(horizontal = 12.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (folder.isEmpty()) {
            Text(tr("Files"), Modifier.padding(start = 4.dp).weight(1f), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
        } else {
            val up = FileTree.parent(folder)
            val upName = if (up.isEmpty()) tr("Files") else FileTree.name(up)
            // A file dropped on it goes up one level.
            IconButton(onClick = { a.openFolder(up) }, modifier = Modifier.clip(CircleShape).dropTarget(up, drag)) { Icon(Icons.ChevronLeft, contentDescription = tr("Back to {0}", upName), tint = colors.primary) }
            Text(FileTree.name(folder), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        ModeSwitch(true, a)
    }
}

/**
 * The Files side: with a search, every matching file in any folder; else the
 * open folder's folders, then its files. A long press on a
 * folder: Rename… and Delete; on a file: Move to.
 */
@Composable
internal fun FileExplorer(state: UiState, a: Actions, drag: FileDrag, onName: (FolderNaming) -> Unit, onDelete: (String) -> Unit) {
    val entries = state.entries
    val folder = state.fileFolder
    // The open folder went away (renamed or deleted elsewhere): back to the top.
    LaunchedEffect(folder, state.fileFolders) {
        if (folder.isNotEmpty() && folder !in state.fileFolders) a.openFolder("")
    }
    val targets = remember(state.fileFolders) { FileTree.moveTargets(state.fileFolders) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 88.dp)) {
        if (state.query.isNotBlank()) {
            val found = FileTree.search(entries, state.query)
            items(found, key = { it.id }) { e -> ExplorerFileRow(e, targets, a, drag) }
            if (found.isEmpty()) item(key = "none") { Empty(tr("None found")) }
            return@LazyColumn
        }
        val folders = FileTree.subfolders(folder, state.fileFolders)
        val files = FileTree.filesIn(folder, entries)
        items(folders, key = { "folder:$it" }) { p -> FolderRow(p, remember(p, entries) { FileTree.count(p, entries) }, a, drag, onName, onDelete) }
        items(files, key = { it.id }) { e -> ExplorerFileRow(e, targets, a, drag) }
        if (folders.isEmpty() && files.isEmpty()) item(key = "none") {
            Empty(if (folder.isEmpty()) tr("No files yet") else tr("This folder is empty"))
        }
    }
}

@Composable
private fun Empty(text: String) {
    Text(text, Modifier.fillMaxWidth().padding(top = 48.dp), textAlign = TextAlign.Center,
        style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** One folder: tap opens it; a long press for Rename… and Delete. */
@Composable
private fun FolderRow(p: String, n: Int, a: Actions, drag: FileDrag, onName: (FolderNaming) -> Unit, onDelete: (String) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Box {
        ListItem(
            headlineContent = { Text(FileTree.name(p), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingContent = {
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    Icon(Icons.Folder, contentDescription = null, tint = colors.primary, modifier = Modifier.size(28.dp))
                }
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(FileTree.countLine(n), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    Icon(Icons.Chevron, contentDescription = null, tint = colors.onSurfaceVariant)
                }
            },
            modifier = Modifier
                .dropTarget(p, drag)
                .combinedClickable(onClick = { a.openFolder(p) }, onLongClick = { menu = true }, onLongClickLabel = tr("Folder actions"))
                .padding(horizontal = 4.dp),
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(tr("Rename…")) }, onClick = { menu = false; onName(FolderNaming(false, p)) })
            DropdownMenuItem(text = { Text(tr("Delete"), color = colors.error) }, leadingIcon = { Icon(Icons.Delete, contentDescription = null, tint = colors.error) },
                onClick = { menu = false; onDelete(p) })
        }
    }
}

/**
 * A file in the explorer: tap opens it; a long press and a drag onto a folder
 * (or "‹") moves it there; a long press let go in place opens Move to (the
 * top, then every folder; not its own).
 */
@Composable
private fun ExplorerFileRow(e: Entry, targets: List<String>, a: Actions, drag: FileDrag) {
    val f = e.file
    if (f == null && !FileTree.isNote(e)) return
    var menu by remember { mutableStateOf(false) }
    Box {
        ListItem(
            headlineContent = { Text(FileTree.label(e).ifEmpty { dash }) },
            supportingContent = { Text(if (f != null) fileLine(f) else tr("Note")) },
            leadingContent = {
                if (f != null) FileIcon() else Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    Icon(itemIcon("note"), contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(26.dp))
                }
            },
            modifier = Modifier
                .clickable { a.openDetail(e.id) }
                // Inside the click: the drag sees the touch first, so a long press never also opens the file.
                .fileDrag(e, drag, longPress = true, onDrop = { to -> a.moveFile(e.id, to) }, onHold = { menu = true })
                .semantics { onLongClick(tr("Move to")) { menu = true; true } }
                .padding(horizontal = 4.dp),
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(tr("Move to"), style = MaterialTheme.typography.labelLarge) }, enabled = false, onClick = {},
                leadingIcon = { Icon(Icons.Folder, contentDescription = null) })
            targets.forEach { p ->
                DropdownMenuItem(text = { Text(p.ifEmpty { tr("Files") }) }, enabled = p != FileTree.folder(e),
                    onClick = { menu = false; a.moveFile(e.id, p) })
            }
        }
    }
}

/** New Folder / Rename Folder: one name. A name already in that folder is refused. */
@Composable
internal fun FolderNameDialog(naming: FolderNaming, folders: Set<String>, a: Actions, onDismiss: () -> Unit) {
    var name by remember(naming) { mutableStateOf(if (naming.isNew) "" else FileTree.name(naming.path)) }
    var taken by remember(naming) { mutableStateOf(false) }
    val done = {
        if (name.isNotBlank()) {
            val parent = if (naming.isNew) naming.path else FileTree.parent(naming.path)
            val path = FileTree.named(parent, name, folders, same = if (naming.isNew) null else naming.path)
            when {
                path == null -> taken = true
                naming.isNew -> { a.newFolder(path); onDismiss() }
                else -> { a.renameFolder(naming.path, path); onDismiss() }
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (naming.isNew) tr("New Folder") else tr("Rename Folder")) },
        text = {
            OutlinedTextField(
                value = name, onValueChange = { name = it.replace('/', '-'); taken = false },
                label = { Text(tr("Folder name")) }, singleLine = true,
                isError = taken, supportingText = if (taken) ({ Text(tr("There is already a folder with that name here.")) }) else null,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { TextButton(onClick = done, enabled = name.isNotBlank()) { Text(if (naming.isNew) tr("Create") else tr("Rename")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}

/** Delete folder "X"?: what it holds moves up one level; no file is deleted. */
@Composable
internal fun DeleteFolderDialog(path: String, entries: List<Entry>, a: Actions, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(FileTree.deleteTitle(path)) },
        text = { Text(FileTree.deleteMessage(path, entries)) },
        confirmButton = {
            TextButton(onClick = { onDismiss(); a.deleteFolder(path) },
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(tr("Delete Folder")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}
