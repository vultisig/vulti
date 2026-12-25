// Settings, Backup and export (APP-UI.md "Settings"): save an encrypted
// backup of the open vault, restore one into it, and export its logins as a
// plain CSV behind a warning. The same in the decoy vault, on what it holds.
// Also the import page: "+", Import Passwords (APP-UI.md "Importing passwords").
@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.vulti.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBar
import androidx.compose.ui.Alignment
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.vulti.engine.fileSize
import com.vulti.engine.trn
import com.vulti.engine.tr

@Composable
fun ExportSection(state: UiState, a: Actions) {
    var withFiles by remember { mutableStateOf(true) }
    var warning by remember { mutableStateOf(state.openDialog == "export-csv") }
    val (count, bytes) = state.backupFiles
    if (count > 0) {
        ListItem(
            headlineContent = { Text(tr("Include files")) },
            supportingContent = { Text(trn(count, "{0} files, {1}", fileSize(bytes))) },
            trailingContent = { Switch(checked = withFiles, onCheckedChange = null) },
            modifier = Modifier.selectable(selected = withFiles, role = Role.Switch) { withFiles = !withFiles }.padding(horizontal = 8.dp),
        )
    }
    val enabled = !state.exportBusy
    ListItem(
        headlineContent = { Text(tr("Save encrypted backup"), color = MaterialTheme.colorScheme.primary) },
        modifier = Modifier.clickable(enabled = enabled, role = Role.Button) { a.saveBackup(withFiles && count > 0) }.padding(horizontal = 8.dp),
    )
    ListItem(
        headlineContent = { Text(tr("Restore from backup"), color = MaterialTheme.colorScheme.primary) },
        modifier = Modifier.clickable(enabled = enabled, role = Role.Button) { a.restoreBackup() }.padding(horizontal = 8.dp),
    )
    ListItem(
        headlineContent = { Text(tr("Export passwords as CSV"), color = MaterialTheme.colorScheme.primary) },
        modifier = Modifier.clickable(enabled = enabled, role = Role.Button) { warning = true }.padding(horizontal = 8.dp),
    )
    val note = if (state.exportBusy) tr("Working…") else state.exportNote
    if (note != null) {
        Text(note, Modifier.padding(horizontal = 24.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)
    }
    Text(tr("A backup is encrypted. It opens only in this vault, unlocked with two of your devices. Restoring adds what is missing and never undoes a newer change."),
        Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (warning) {
        AlertDialog(
            onDismissRequest = { warning = false },
            title = { Text(tr("Export every password in plain text?")) },
            text = { Text(tr("The CSV is not encrypted: anyone who gets the file can read every password in it. Delete it as soon as the other app has imported it.")) },
            confirmButton = {
                TextButton(onClick = { warning = false; a.exportCsv() },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(tr("Export CSV")) }
            },
            dismissButton = { TextButton(onClick = { warning = false }) { Text(tr("Cancel")) } },
        )
    }
    if (state.csvSaved) {
        AlertDialog(
            onDismissRequest = { a.doneWithCsv(false) },
            title = { Text(tr("CSV saved")) },
            text = { Text(tr("It holds every password in plain text. Delete it as soon as the other app has imported it.")) },
            confirmButton = {
                TextButton(onClick = { a.doneWithCsv(true) },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(tr("Delete CSV")) }
            },
            dismissButton = { TextButton(onClick = { a.doneWithCsv(false) }) { Text(tr("Keep")) } },
        )
    }
}


/**
 * The import page: how many are New, Already in Vulti, Repeated in the file,
 * Empty rows skipped, then the new logins; nothing is saved before Import.
 * After it, Delete CSV, since the file holds every password in plain text.
 */
@Composable
internal fun ImportScreen(sheet: ImportView?, a: Actions) {
    Scaffold(topBar = { TopAppBar(title = { Text(tr("Import passwords")) }, navigationIcon = { BackArrow(a) }) }) { padding ->
        if (sheet == null) return@Scaffold
        LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                Text(sheet.source, Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
            val imported = sheet.imported
            if (imported != null) {
                item {
                    Row(Modifier.padding(horizontal = 24.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.CheckCircle, contentDescription = null, tint = linkedGreen)
                        Spacer(Modifier.width(12.dp))
                        Text(trn(imported, "Imported {0} logins"), style = MaterialTheme.typography.titleMedium)
                    }
                    if (sheet.discarded) {
                        Text(tr("The CSV is deleted."), Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
                    } else {
                        Text(tr("The CSV holds every password in plain text. Delete it now that Vulti has them."),
                            Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
                        Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                            OutlinedButton(onClick = { a.discardImportFile() }, modifier = PageButton,
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                                Icon(Icons.Delete, contentDescription = null)
                                Spacer(Modifier.width(10.dp))
                                Text(tr("Delete CSV"), style = MaterialTheme.typography.titleMedium)
                            }
                        }
                    }
                    sheet.error?.let { ImportError(it) }
                    Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                        Primary(tr("Done"), { a.back() })
                    }
                }
                return@LazyColumn
            }
            if (sheet.error != null && sheet.new == 0 && sheet.duplicates == 0) {
                item { ImportError(sheet.error) }
                return@LazyColumn
            }
            item {
                ImportCount(tr("New"), trn(sheet.new, "{0} logins"))
                if (sheet.duplicates > 0) ImportCount(tr("Already in Vulti"), "${sheet.duplicates}")
                if (sheet.other > 0) ImportCount(tr("Already in Vulti, with other notes or codes"), "${sheet.other}")
                if (sheet.repeated > 0) ImportCount(tr("Repeated in the file"), "${sheet.repeated}")
                if (sheet.added > 0) ImportCount(tr("Notes or codes added from repeated rows"), "${sheet.added}")
                if (sheet.unusable > 0) ImportCount(tr("Empty rows skipped"), "${sheet.unusable}")
                if (sheet.noPasswords) ImportError(tr("No row of this file has a password. If it should have them, export it again."))
                sheet.error?.let { ImportError(it) }
                Box(Modifier.fillMaxWidth().padding(vertical = 16.dp), contentAlignment = Alignment.Center) {
                    Primary(if (sheet.busy) tr("Importing…") else tr("Import"), { a.confirmImport() }, enabled = sheet.new > 0 && !sheet.busy)
                }
                if (sheet.rows.isNotEmpty()) SectionHeader(tr("To import"))
            }
            itemsIndexed(sheet.rows) { _, (site, username) ->
                ListItem(headlineContent = { Text(site.ifEmpty { tr("Note") }) },
                    supportingContent = if (username.isEmpty()) null else ({ Text(username) }),
                    modifier = Modifier.padding(horizontal = 8.dp))
            }
            if (sheet.new > sheet.rows.size) item {
                ListItem(headlineContent = { Text(tr("and {0} more", sheet.new - sheet.rows.size), color = MaterialTheme.colorScheme.onSurfaceVariant) },
                    modifier = Modifier.padding(horizontal = 8.dp))
            }
        }
    }
}

@Composable
private fun ImportCount(label: String, value: String) {
    ListItem(headlineContent = { Text(label) }, trailingContent = { Text(value, style = MaterialTheme.typography.bodyLarge) },
        modifier = Modifier.padding(horizontal = 8.dp))
}

@Composable
private fun ImportError(text: String) {
    Text(text, Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error)
}
