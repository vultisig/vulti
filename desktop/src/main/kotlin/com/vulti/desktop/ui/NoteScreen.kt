// A note, full window (docs/APP-UI.md "Notes"): just the text, styled as it
// is typed (com.vulti.notes.NoteEditor), saved as you go.
package com.vulti.desktop.ui

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.vulti.desktop.core.DELETES_EVERYWHERE
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.Screen
import com.vulti.notes.NoteEdits
import com.vulti.notes.NoteEditor
import com.vulti.notes.NoteFormatBar
import com.vulti.notes.NoteMarkdown
import kotlinx.coroutines.delay
import uniffi.vulti_ffi.Entry
import androidx.compose.ui.platform.testTag
import com.vulti.engine.tr

/** [e]: the note, or null for a new one. */
@Composable
fun NoteScreen(key: Screen, e: Entry?, inDecoy: Boolean, a: DesktopActions, shared: Boolean = false, byKind: Boolean = false) {
    val env = LocalEnv.current
    var id by remember(key) { mutableStateOf(e?.id) }
    var value by remember(key) {
        val start = NoteMarkdown.opening(e?.item?.title ?: "", e?.notes ?: "")
        mutableStateOf(TextFieldValue(start, TextRange(start.length)))
    }
    var saved by remember(key) { mutableStateOf(e?.notes ?: "") }
    var saving by remember(key) { mutableStateOf(false) }
    var gone by remember(key) { mutableStateOf(false) }
    var menu by remember(key) { mutableStateOf(false) }
    var confirmDelete by remember(key) { mutableStateOf(false) }
    val pictures = remember(key) { mutableStateMapOf<String, ImageBitmap>() }
    val asked = remember(key) { mutableSetOf<String>() }
    // Pictures added on this page: any no longer in the note when it is left are deleted again.
    val added = remember(key) { mutableStateListOf<String>() }
    val focus = remember(key) { FocusRequester() }

    fun commit() {
        val t = value.text
        if (gone || saving || t == saved || (id == null && t.isBlank())) return
        saving = true
        a.saveNote(id, NoteMarkdown.title(t), t) { newId -> id = newId; saved = t; saving = false }
    }

    // Saved a moment after typing stops, so a note is not saved at every key.
    LaunchedEffect(value.text, saving) {
        delay(1500)
        commit()
    }
    LaunchedEffect(value.text) {
        NoteMarkdown.pictureIds(value.text).filter { it !in pictures && asked.add(it) }.forEach { pid ->
            a.notePicture(pid) { bytes ->
                val img = bytes?.let { runCatching { org.jetbrains.skia.Image.makeFromEncoded(it).toComposeImageBitmap() }.getOrNull() }
                if (img != null) pictures[pid] = img
            }
        }
    }
    LaunchedEffect(key) { runCatching { focus.requestFocus() } }
    // Leaving saves what is left unsaved; a note left empty is deleted, as in Notes.
    val leave by rememberUpdatedState {
        if (!gone) {
            val t = value.text
            if (t.isBlank()) {
                a.deleteQuietly(listOfNotNull(id) + added)
            } else {
                if (t != saved) a.saveNote(id, NoteMarkdown.title(t), t) {}
                a.deleteQuietly(added - NoteMarkdown.pictureIds(t).toSet())
            }
        }
    }
    DisposableEffect(key) { onDispose { leave() } }

    BarPage(
        title = NoteMarkdown.title(value.text).ifEmpty { tr("Note") },
        leading = { BackArrow(a) },
        actions = {
            if (id != null) {
                IconButton(onClick = { menu = true }) { Text("⋯", style = MaterialTheme.typography.titleLarge) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(if (inDecoy) tr("✓ Show in decoy") else tr("Show in decoy")) },
                        onClick = { menu = false; id?.let { a.setInDecoy(it, !inDecoy) } })
                    // Shared one by one (SPEC.md 6.11): the people it is shared with get it.
                    // Disabled while the Notes switch shares every note (Settings, Sharing).
                    DropdownMenuItem(text = { Text(if (shared) tr("✓ Shared") else tr("Shared")) }, enabled = !byKind,
                        onClick = { menu = false; id?.let { a.setShared(it, !shared) } }, modifier = Modifier.testTag("noteShared"))
                    DropdownMenuItem(text = { Text(tr("Delete"), color = MaterialTheme.colorScheme.error) },
                        onClick = { menu = false; confirmDelete = true })
                }
            }
        },
    ) {
        NoteFormatBar(value, { value = it }, picture = {
            env.openFile(tr("Add picture"), picture = true)?.let { path ->
                a.addNotePicture(path) { pid ->
                    added += pid
                    value = NoteEdits.picture(value, pid)
                }
            }
        }, Modifier.padding(horizontal = 8.dp))
        HorizontalDivider()
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val width = minOf(maxWidth.value - 2 * Gutter.value - 8, 640f)
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Gutter, vertical = 12.dp)) {
                NoteEditor(value, { value = it }, pictures, { a.openSite(it) }, Modifier.fillMaxWidth().widthIn(max = 760.dp).focusRequester(focus),
                    linksWhileTyping = true, maxPictureWidth = width)
            }
        }
    }
    if (confirmDelete) Confirm(tr("Delete this note?"), DELETES_EVERYWHERE, tr("Delete"),
        onConfirm = {
            confirmDelete = false
            gone = true
            a.deleteQuietly(NoteMarkdown.pictureIds(value.text) + added)
            id?.let { a.delete(it) } ?: a.back()
        },
        onDismiss = { confirmDelete = false })
}
