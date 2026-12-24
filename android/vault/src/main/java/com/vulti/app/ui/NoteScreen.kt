// A note, full screen (docs/APP-UI.md "Notes"): just the text, styled as it
// is typed (com.vulti.notes.NoteEditor), saved as you go.
@file:OptIn(ExperimentalMaterial3Api::class)

package com.vulti.app.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.vulti.app.Screen
import com.vulti.notes.NoteEditor
import com.vulti.notes.NoteFormatBar
import com.vulti.notes.NoteMarkdown
import kotlinx.coroutines.delay
import uniffi.vulti_ffi.Entry
import com.vulti.engine.tr

/**
 * [e]: the note, or null for a new one. [shared]: other people get it (SPEC.md 6.11), from the menu;
 * [shareAll]: Notes is switched on in Settings, Sharing, so it is shared anyway and the menu's Shared is disabled.
 */
@Composable
internal fun NoteScreen(key: Screen, e: Entry?, inDecoy: Boolean, a: Actions, shared: Boolean = false, shareAll: Boolean = false) {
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
    val uri = LocalUriHandler.current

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
                bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.let { pictures[pid] = it.asImageBitmap() }
            }
        }
    }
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

    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { IconButton(onClick = { a.back() }) { Icon(Icons.Back, contentDescription = tr("Back")) } },
                actions = {
                    if (id != null) {
                        IconButton(onClick = { menu = true }) { Text("⋯", style = MaterialTheme.typography.titleLarge) }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text(if (inDecoy) tr("✓ Show in decoy") else tr("Show in decoy")) },
                                onClick = { menu = false; id?.let { a.setInDecoy(it, !inDecoy) } })
                            DropdownMenuItem(text = { Text(if (shared) tr("✓ Shared") else tr("Shared")) }, enabled = !shareAll,
                                onClick = { menu = false; id?.let { a.setShared(it, !shared) } })
                            DropdownMenuItem(text = { Text(tr("Delete"), color = MaterialTheme.colorScheme.error) },
                                onClick = { menu = false; confirmDelete = true })
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val width = maxWidth.value - 2 * Gutter.value - 8
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Gutter, vertical = 8.dp)) {
                    NoteEditor(value, { value = it }, pictures, { uri.openUri(it) }, Modifier.fillMaxWidth(),
                        maxPictureWidth = width)
                }
            }
            HorizontalDivider()
            NoteFormatBar(value, { value = it }, picture = {
                a.pickNotePicture { pid ->
                    added += pid
                    value = com.vulti.notes.NoteEdits.picture(value, pid)
                }
            }, Modifier.padding(horizontal = 4.dp))
        }
    }
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text(tr("Delete this note?")) },
        text = { Text(tr("Deletes it from all your devices")) },
        confirmButton = {
            TextButton(onClick = {
                confirmDelete = false
                gone = true
                a.deleteQuietly(NoteMarkdown.pictureIds(value.text) + added)
                id?.let { a.delete(it) } ?: a.back()
            }) { Text(tr("Delete"), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(tr("Cancel")) } },
    )
}
