// The vault list's "Passwords | Files" switch and the Files side, the file
// explorer (docs/APP-UI.md "Files"): the top row (where it is, the way back
// up), the folders inside the open one, then its files; a search looks in every folder. Which folders
// and files go where is the engine's FileTree (ListModel.kt, shared with
// Android).
package com.vulti.desktop.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.UiState
import com.vulti.engine.FileTree
import com.vulti.engine.tr

/** New Folder inside [path] ([isNew]) or Rename of folder [path]. */
data class FolderNaming(val isNew: Boolean, val path: String)

/** "Passwords | Files" as two icons (key, folder) with tooltips, at the right end of the list's top row. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ModeSwitch(files: Boolean, a: DesktopActions) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = CircleShape, color = colors.surfaceContainerHigh) {
        Row(Modifier.padding(3.dp)) {
            for ((label, on) in listOf(tr("Passwords") to false, tr("Files") to true)) {
                val selected = files == on
                TooltipArea(tooltip = {
                    Surface(shape = RoundedCornerShape(6.dp), color = colors.inverseSurface, contentColor = colors.inverseOnSurface) {
                        Text(label, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
                    }
                }) {
                    Surface(
                        shape = CircleShape,
                        color = if (selected) colors.secondaryContainer else Color.Transparent,
                        contentColor = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                        modifier = Modifier.clip(CircleShape)
                            .selectable(selected = selected, role = Role.Tab) { if (!selected) a.setFilesMode(on) }
                            .semantics { contentDescription = label }
                            .testTag(if (on) "mode-files" else "mode-passwords"),
                    ) {
                        Box(Modifier.size(width = 40.dp, height = 30.dp), contentAlignment = Alignment.Center) {
                            Icon(if (on) Icons.Folder else Icons.Key, contentDescription = null, Modifier.size(18.dp))
                        }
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
internal fun FilesTopRow(folder: String, a: DesktopActions, drag: FileDrag) {
    Row(Modifier.fillMaxWidth().padding(top = 4.dp).padding(horizontal = Gutter).heightIn(min = 42.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val title = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
        if (folder.isEmpty()) {
            Text(tr("Files"), Modifier.weight(1f), style = title)
        } else {
            val up = FileTree.parent(folder)
            val upName = if (up.isEmpty()) tr("Files") else FileTree.name(up)
            // A file dropped on it goes up one level.
            IconButton(onClick = { a.openFolder(up) }, modifier = Modifier.clip(CircleShape).dropTarget(up, drag).testTag("folder-back")) {
                Icon(Icons.ChevronLeft, contentDescription = tr("Back to {0}", upName), tint = MaterialTheme.colorScheme.primary)
            }
            Text(FileTree.name(folder), Modifier.weight(1f), style = title, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        ModeSwitch(true, a)
    }
}

/**
 * The Files side: with a search, every matching file in any folder; else the
 * open folder's folders, then its files. Right-click on a
 * folder: Rename… and Delete; on a file: Move to. A file dragged onto a
 * folder moves into it ([drag]).
 */
@Composable
internal fun FileExplorer(state: UiState, a: DesktopActions, drag: FileDrag, onName: (FolderNaming) -> Unit, onDelete: (String) -> Unit) {
    val entries = state.entries
    val folder = state.fileFolder
    val targets = remember(state.fileFolders) { FileTree.moveTargets(state.fileFolders) }
    LazyColumn(Modifier.fillMaxSize().testTag("files"), contentPadding = PaddingValues(start = Gutter, end = Gutter, bottom = 88.dp)) {
        val divider = @Composable { HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)) }
        val fileRow = @Composable { e: uniffi.vulti_ffi.Entry ->
            Box(Modifier.fileDrag(e, drag, longPress = false, onDrop = { to -> a.moveFile(e.id, to) })) {
                EntryRow(e, state, a, moveTargets = targets)
            }
        }
        if (state.query.isNotBlank()) {
            val found = FileTree.search(entries, state.query)
            items(found, key = { it.id }) { e -> fileRow(e); divider() }
            if (found.isEmpty()) item(key = "none") { Empty(tr("None found")) }
            return@LazyColumn
        }
        val folders = FileTree.subfolders(folder, state.fileFolders)
        val files = FileTree.filesIn(folder, entries)
        items(folders, key = { "folder:$it" }) { p -> FolderRow(p, FileTree.count(p, entries), a, drag, onName, onDelete); divider() }
        items(files, key = { it.id }) { e -> fileRow(e); divider() }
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

/** One folder: a click opens it; right-click for Rename… and Delete; a file dropped on it moves in. */
@Composable
private fun FolderRow(p: String, n: Int, a: DesktopActions, drag: FileDrag, onName: (FolderNaming) -> Unit, onDelete: (String) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Box {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).dropTarget(p, drag).clickable { a.openFolder(p) }
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val ev = awaitPointerEvent()
                            if (ev.type == PointerEventType.Press && ev.buttons.isSecondaryPressed) menu = true
                        }
                    }
                }
                .padding(horizontal = 8.dp, vertical = 10.dp).testTag("folder-$p"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                Icon(Icons.Folder, contentDescription = null, tint = colors.primary, modifier = Modifier.size(26.dp))
            }
            Spacer(Modifier.width(14.dp))
            Text(FileTree.name(p), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(FileTree.countLine(n), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            Icon(Icons.Chevron, contentDescription = null, tint = colors.onSurfaceVariant)
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(tr("Rename…")) }, leadingIcon = { Icon(Icons.Edit, contentDescription = null) },
                onClick = { menu = false; onName(FolderNaming(false, p)) })
            DropdownMenuItem(text = { Text(tr("Delete"), color = colors.error) }, leadingIcon = { Icon(Icons.Delete, contentDescription = null, tint = colors.error) },
                onClick = { menu = false; onDelete(p) })
        }
    }
}

/** New Folder / Rename Folder: one name. A name already in that folder is refused. */
@Composable
internal fun FolderNameDialog(naming: FolderNaming, folders: Set<String>, a: DesktopActions, onDismiss: () -> Unit) {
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
    Confirm(if (naming.isNew) tr("New Folder") else tr("Rename Folder"), confirm = if (naming.isNew) tr("Create") else tr("Rename"),
        onConfirm = done, onDismiss = onDismiss, destructive = false, confirmEnabled = name.isNotBlank(), body = {
            OutlinedTextField(
                value = name, onValueChange = { name = it.replace('/', '-'); taken = false },
                label = { Text(tr("Folder name")) }, singleLine = true, isError = taken,
                supportingText = if (taken) ({ Text(tr("There is already a folder with that name here.")) }) else null,
                modifier = Modifier.fillMaxWidth().testTag("folderName"),
            )
        })
}

/** Delete folder "X"?: what it holds moves up one level; no file is deleted. */
@Composable
internal fun DeleteFolderDialog(path: String, state: UiState, a: DesktopActions, onDismiss: () -> Unit) {
    Confirm(FileTree.deleteTitle(path), FileTree.deleteMessage(path, state.entries), confirm = tr("Delete Folder"),
        onConfirm = { onDismiss(); a.deleteFolder(path) }, onDismiss = onDismiss)
}
