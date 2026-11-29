// Settings, Backup and export (APP-UI.md "Settings"): save an encrypted
// backup of the open vault, restore one into it, and export its logins as a
// plain CSV behind a warning. The same in the decoy vault, on what it holds.
package com.vulti.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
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

@Composable
fun ExportSection(state: UiState, a: Actions) {
    var withFiles by remember { mutableStateOf(true) }
    var warning by remember { mutableStateOf(state.openDialog == "export-csv") }
    val (count, bytes) = state.backupFiles
    SectionHeader("Backup and export")
    if (count > 0) {
        ListItem(
            headlineContent = { Text("Include files") },
            supportingContent = { Text("${if (count == 1) "1 file" else "$count files"}, ${fileSize(bytes)}") },
            trailingContent = { Switch(checked = withFiles, onCheckedChange = null) },
            modifier = Modifier.selectable(selected = withFiles, role = Role.Switch) { withFiles = !withFiles }.padding(horizontal = 8.dp),
        )
    }
    val enabled = !state.exportBusy
    ListItem(
        headlineContent = { Text("Save encrypted backup", color = MaterialTheme.colorScheme.primary) },
        modifier = Modifier.clickable(enabled = enabled, role = Role.Button) { a.saveBackup(withFiles && count > 0) }.padding(horizontal = 8.dp),
    )
    ListItem(
        headlineContent = { Text("Restore from backup", color = MaterialTheme.colorScheme.primary) },
        modifier = Modifier.clickable(enabled = enabled, role = Role.Button) { a.restoreBackup() }.padding(horizontal = 8.dp),
    )
    ListItem(
        headlineContent = { Text("Export passwords as CSV", color = MaterialTheme.colorScheme.primary) },
        modifier = Modifier.clickable(enabled = enabled, role = Role.Button) { warning = true }.padding(horizontal = 8.dp),
    )
    val note = if (state.exportBusy) "Working…" else state.exportNote
    if (note != null) {
        Text(note, Modifier.padding(horizontal = 24.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)
    }
    Text("A backup is encrypted. It opens only in this vault, unlocked with two of your devices. Restoring adds what is missing and never undoes a newer change.",
        Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (warning) {
        AlertDialog(
            onDismissRequest = { warning = false },
            title = { Text("Export every password in plain text?") },
            text = { Text("The CSV is not encrypted: anyone who gets the file can read every password in it. Delete it as soon as the other app has imported it.") },
            confirmButton = {
                TextButton(onClick = { warning = false; a.exportCsv() },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Export CSV") }
            },
            dismissButton = { TextButton(onClick = { warning = false }) { Text("Cancel") } },
        )
    }
    if (state.csvSaved) {
        AlertDialog(
            onDismissRequest = { a.doneWithCsv(false) },
            title = { Text("CSV saved") },
            text = { Text("It holds every password in plain text. Delete it as soon as the other app has imported it.") },
            confirmButton = {
                TextButton(onClick = { a.doneWithCsv(true) },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Delete CSV") }
            },
            dismissButton = { TextButton(onClick = { a.doneWithCsv(false) }) { Text("Keep") } },
        )
    }
}
