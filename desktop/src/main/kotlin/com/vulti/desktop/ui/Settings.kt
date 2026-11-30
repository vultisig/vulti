// Settings (auto-lock, browsers, sharing, this vault and its devices, Add
// device, Delete vault), Rename vault, and the import sheet
// (docs/APP-UI.md "Settings", "Sharing", "Importing passwords").
package com.vulti.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.vulti.desktop.core.addDeviceLine
import com.vulti.desktop.core.CSV_WARNING
import com.vulti.desktop.core.deleteLine
import com.vulti.desktop.core.renameHint
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.Help
import com.vulti.desktop.core.ImportSheet
import com.vulti.desktop.core.NAME_WARNING
import com.vulti.desktop.core.NO_ACCOUNTS
import com.vulti.desktop.core.SHARING_LINE
import com.vulti.desktop.core.SharedRow
import com.vulti.desktop.core.UiState
import com.vulti.desktop.core.removeMemberLine

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(state: UiState, a: DesktopActions) {
    val env = LocalEnv.current
    var deleting by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<SharedRow?>(null) }
    BarPage(title = "Settings", leading = { BackArrow(a) }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Gutter).padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionHeader("Auto-lock")
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                val options = listOf(1, 5, 15)
                options.forEachIndexed { i, m ->
                    SegmentedButton(
                        selected = state.autoLockMinutes == m,
                        onClick = { a.setAutoLock(m) },
                        shape = SegmentedButtonDefaults.itemShape(i, options.size),
                    ) { Text(if (m == 1) "1 minute" else "$m minutes") }
                }
            }
            // On this computer only, not in the vault: the daily reminder about locked saves not synced yet.
            VCard {
                SwitchRow("Remind me about unsynced passwords", state.remindUnsynced, tag = "remindUnsynced") { a.setRemindUnsynced(it) }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionHeader("Browsers", Modifier.weight(1f))
                HelpButton(Help.BROWSERS, a)
            }
            VCard {
                SettingRow("Chrome, Edge, Brave and Firefox", "Add the Vulti extension. Each fill asks for ${Bio.name}.")
                state.browsers.forEach { b ->
                    CardDivider()
                    SettingRow(b.name) {
                        val ready = b.installed && b.note == null
                        Box(Modifier.size(8.dp).clip(CircleShape).background(if (ready) linkedGreen else MaterialTheme.colorScheme.outline))
                        Spacer(Modifier.width(8.dp))
                        TrailingValue(b.note ?: if (b.installed) "Installed" else "Not installed")
                    }
                }
            }

            SectionHeader("Sharing")
            VCard {
                SwitchRow("Share all logins", state.shareAll, tag = "shareAll") { a.setShareAll(it) }
                SwitchRow("Share 2FA codes", state.shareCodes, tag = "shareCodes") { a.setShareCodes(it) }
                CardDivider()
                SettingRow("Show share code", titleColor = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { a.showShareCode() }) {
                    Icon(Icons.QrScan, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                }
            }
            Text("Shared with", Modifier.padding(start = 4.dp, top = 4.dp), style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            VCard { MemberRows(state.members, { removing = it }, env) }
            if (state.accountSharing) {
                Text("Share with a ${state.accountLabel}", Modifier.padding(start = 4.dp, top = 4.dp), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                VCard {
                    if (state.shareAccounts.isEmpty()) Hint(NO_ACCOUNTS, Modifier.fillMaxWidth().padding(Gutter), align = TextAlign.Start)
                    state.shareAccounts.forEachIndexed { i, acct ->
                        if (i > 0) CardDivider()
                        SettingRow(acct.name) { Small("Share", { a.shareWithAccount(acct.uid) }) }
                    }
                }
            }
            Hint(SHARING_LINE, Modifier.padding(horizontal = 4.dp), align = TextAlign.Start)

            SectionHeader("This vault")
            VCard {
                SettingRow("Name") { TrailingValue(state.vaultName ?: "") }
                state.devices.forEach { d ->
                    CardDivider()
                    SettingRow(d.name) {
                        TrailingValue(when {
                            d.isThis -> "This device"
                            d.syncedAtMs == null -> "Not synced yet"
                            else -> "Synced ${ago(d.syncedAtMs, env.now())}"
                        })
                    }
                }
                CardDivider()
                SettingRow("Key storage") { TrailingValue(state.keyStorage ?: "") }
                CardDivider()
                SettingRow("Rename vault", titleColor = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { a.openRename() }) {
                    Icon(Icons.Edit, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                }
            }
            VCard {
                SettingRow("Add device", addDeviceLine(state.twoDevices), Modifier.clickable { a.addDevice() }, titleColor = MaterialTheme.colorScheme.primary) {
                    HelpButton(Help.REPLACING, a)
                }
            }
            Column(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Button(onClick = { deleting = true }, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError)) { Text("Delete vault") }
                Hint(deleteLine(state.twoDevices), Modifier.padding(top = 10.dp))
            }
        }
    }
    removing?.let { m ->
        Confirm("Stop sharing with ${m.name}?", removeMemberLine(m.name).removePrefix("Stop sharing with ${m.name}? "), "Remove",
            onConfirm = { removing = null; a.removeMember(m.id) }, onDismiss = { removing = null })
    }
    if (deleting) DeleteVaultDialog(state.formError, deleteLine(state.twoDevices), onDismiss = { deleting = false }) { a.deleteVault(it) }
}

/** Delete vault: confirmed by typing DELETE. */
@Composable
private fun DeleteVaultDialog(formError: String?, line: String, onDismiss: () -> Unit, onDelete: (String) -> Unit) {
    var typed by remember { mutableStateOf("") }
    Confirm("Delete vault", line, "Delete vault", onConfirm = { onDelete(typed) }, onDismiss = onDismiss, confirmEnabled = typed == "DELETE",
        body = {
            OutlinedTextField(value = typed, onValueChange = { typed = it }, label = { Text("Type DELETE") }, singleLine = true,
                isError = formError != null, supportingText = formError?.let { { Text(it) } }, modifier = Modifier.fillMaxWidth())
        })
}

/** Rename vault: laid out like Unlock vault; the new name twice, unseen, and the warning. */
@Composable
fun RenameScreen(formError: String?, twoDevices: Boolean, a: DesktopActions) = CenteredPage {
    var name by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val againFocus = remember { FocusRequester() }
    val valid = name.isNotBlank() && again.isNotBlank()
    val go = { if (valid) a.renameVault(name, again) }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Edit)
        Guide("Rename vault", renameHint(twoDevices))
    }
    Column(Modifier.widthIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        CapsuleField(name, { name = it }, "New name", Icons.Key, secure = true, focus = focus, onSubmit = { againFocus.requestFocus() })
        CapsuleField(again, { again = it }, "New name again", Icons.Key, secure = true, focus = againFocus, error = formError, onSubmit = go)
        Warning(NAME_WARNING)
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary("Rename", go, enabled = valid)
        Secondary("Cancel", { a.back() })
    }
    FocusOnShow(focus)
}

private fun logins(n: Int) = if (n == 1) "1 login" else "$n logins"

/**
 * The import sheet: how many are New, Already in Vulti, Repeated in the
 * file, Empty rows skipped, then the new logins; nothing is saved before Import. After it,
 * Move CSV to Trash, since the file holds every password in plain text.
 */
@Composable
fun ImportSheetView(sheet: ImportSheet, a: DesktopActions) = Overlay({ a.closeImport() }, width = 480.dp) {
    val plan = sheet.plan
    Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Import passwords", style = MaterialTheme.typography.titleLarge)
        val imported = sheet.imported
        if (imported != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.CheckCircle, contentDescription = null, tint = linkedGreen)
                Spacer(Modifier.width(10.dp))
                Text("Imported ${logins(imported)}", style = MaterialTheme.typography.titleMedium)
            }
            if (sheet.file != null) {
                if (sheet.discarded) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(10.dp))
                        Hint("Moved to the Trash")
                    }
                } else {
                    Secondary("Move CSV to Trash", { a.discardImportFile() }, icon = Icons.Delete, color = MaterialTheme.colorScheme.error)
                }
                Hint("${sheet.source}: $CSV_WARNING", align = TextAlign.Start)
            }
        } else {
            Text(sheet.source, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            VCard {
                SettingRow("New") { TrailingValue(logins(plan.entries.size)) }
                if (plan.duplicates > 0) { CardDivider(); SettingRow("Already in Vulti") { TrailingValue("${plan.duplicates}") } }
                if (plan.repeated > 0) { CardDivider(); SettingRow("Repeated in the file") { TrailingValue("${plan.repeated}") } }
                if (plan.unusable > 0) { CardDivider(); SettingRow("Empty rows skipped") { TrailingValue("${plan.unusable}") } }
            }
            if (plan.entries.isNotEmpty()) {
                SectionHeader("To import")
                VCard {
                    plan.entries.take(200).forEachIndexed { i, e ->
                        if (i > 0) CardDivider()
                        SettingRow(e.host.ifEmpty { "Note" }, e.username.ifEmpty { null })
                    }
                    if (plan.entries.size > 200) { CardDivider(); SettingRow("and ${plan.entries.size - 200} more") }
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.End) {
        if (sheet.imported != null) {
            Small("Done", { a.closeImport() })
        } else {
            Small("Cancel", { a.closeImport() })
            Small("Import", { a.confirmImport() }, enabled = plan.entries.isNotEmpty())
        }
    }
}
