// Settings (auto-lock, browsers, the breach check, sharing, this vault and
// its devices, Activity, Add device, Backup and export, Delete vault), Rename
// vault, Activity, Backup and export, and the import sheet (docs/APP-UI.md
// "Settings", "Activity", "Sharing", "Importing passwords").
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.runtime.mutableStateMapOf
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
import com.vulti.desktop.core.CodeImportSheet
import com.vulti.desktop.core.NAME_WARNING
import com.vulti.desktop.core.NO_ACCOUNTS
import com.vulti.desktop.core.SHARING_LINES
import com.vulti.desktop.core.chooseOneByOne
import com.vulti.desktop.core.sharingLine
import com.vulti.desktop.core.SharedRow
import com.vulti.desktop.core.UiState
import com.vulti.desktop.core.removeMemberLine
import com.vulti.desktop.core.ACTIVITY_LINE
import com.vulti.desktop.core.BACKUP_FOOTER
import com.vulti.desktop.core.CSV_CONFIRM_TEXT
import com.vulti.desktop.core.CSV_CONFIRM_TITLE
import com.vulti.desktop.core.activityFooter
import com.vulti.desktop.core.csvSavedLine
import com.vulti.desktop.core.exportKeyLine
import com.vulti.engine.fileSize
import com.vulti.engine.shownSite
import androidx.compose.material3.Switch
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.platform.testTag
import uniffi.vulti_ffi.activityMaxShown
import uniffi.vulti_ffi.CodePlacement
import uniffi.vulti_ffi.CodeSkipReason
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.Totp
import com.vulti.engine.CodeImport
import com.vulti.engine.CodeSite
import java.text.DateFormat
import java.util.Date

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(state: UiState, a: DesktopActions) {
    val env = LocalEnv.current
    var deleting by remember { mutableStateOf(false) }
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
            // On this computer only, and only in a build with iroh (APP-PROTOCOL.md "Over iroh").
            state.irohTrial?.let { on ->
                SectionHeader("On trial")
                VCard {
                    SwitchRow("Use iroh as well as tailcat", on, tag = "irohTrial") { a.setIrohTrial(it) }
                }
                Text((state.irohLines + "Between networks, Vulti tries both and uses the first to connect. Close and open Vulti after changing this.").joinToString("\n"),
                    Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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

            SectionHeader(HealthWords.TITLE)
            VCard {
                SwitchRow(HealthWords.BREACH_SWITCH, state.breachCheck, tag = "breachCheck") { a.setBreachCheck(it) }
            }
            Hint(HealthWords.BREACH_FOOTER, Modifier.padding(horizontal = 4.dp), align = TextAlign.Start)

            SectionHeader("Decoy")
            VCard {
                SwitchRow("Use retired logins as decoy", state.decoyRetired, detail = "The decoy vault also shows every retired login.",
                    tag = "decoyRetired") { a.setDecoyRetired(it) }
            }

            SectionHeader("Sharing")
            VCard {
                SettingRow("Sharing", sharingLine(state.members.size, state.sharedIds.size), Modifier.clickable { a.openSharing() }.testTag("sharing")) {
                    Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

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
                CardDivider()
                SettingRow("Activity", ACTIVITY_LINE, Modifier.clickable { a.openActivity() }.testTag("activity")) {
                    Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            VCard {
                SettingRow("Add device", addDeviceLine(state.twoDevices, state.oneDevice), Modifier.clickable { a.addDevice() }, titleColor = MaterialTheme.colorScheme.primary) {
                    HelpButton(Help.REPLACING, a)
                }
                CardDivider()
                SettingRow("Backup and export", "Encrypted backup, CSV, emergency key", Modifier.clickable { a.openBackup() }.testTag("backup")) {
                    Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Column(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Button(onClick = { deleting = true }, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError)) { Text("Delete vault") }
                Hint(deleteLine(state.twoDevices, state.oneDevice), Modifier.padding(top = 10.dp))
            }
            AboutSection(a)
        }
    }
    if (deleting) DeleteVaultDialog(state.formError, deleteLine(state.twoDevices, state.oneDevice), onDismiss = { deleting = false }) { a.deleteVault(it) }
}

/**
 * Settings, Sharing: Show share code, the Shared with rows (each with
 * Remove) and the other accounts here; then "What they get": Everything
 * and a row per kind ("<n> of <m> shared", a switch for the whole kind; a
 * click on the row opens the kind's list); then the two quiet lines.
 */
@Composable
fun SharingPaneScreen(state: UiState, a: DesktopActions) {
    BarPage(title = "Sharing", leading = { BackArrow(a) }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Gutter).padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            VCard {
                SettingRow("Show share code", titleColor = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { a.showShareCode() }) {
                    Icon(Icons.QrScan, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                }
            }
            Text("Shared with", Modifier.padding(start = 4.dp, top = 4.dp), style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            VCard { MemberRows(state.members, null, LocalEnv.current, open = { a.openSharingMember(it.id) }) }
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
            SectionHeader(if (state.members.any { it.own }) "What they get by default" else "What they get")
            ShareChoice(state.sharing, everything = { a.setShareEverything(it) }, kind = { k, on -> a.setShareKind(k, on) }, open = { a.openSharingKind(it) })
        }
    }
}

/**
 * "What they get": Everything and a row per kind (the row opens the kind's list; its switch alone
 * turns the whole kind on or off), then the two quiet lines. For the default or a member's own choice;
 * [locked]: a member on the default, its switches greyed out.
 */
@Composable
private fun ShareChoice(view: com.vulti.engine.Sharing.View, everything: (Boolean) -> Unit, kind: (String, Boolean) -> Unit, open: (String) -> Unit,
                        locked: Boolean = false) {
    VCard {
        SwitchRow("Everything", view.everything, enabled = !locked, tag = "shareEverything") { everything(it) }
        view.rows.forEach { r ->
            CardDivider()
            SettingRow(r.plural, r.line, Modifier.clickable { open(r.kind) }.testTag("shareKind-${r.kind}")) {
                Switch(checked = r.on, onCheckedChange = { kind(r.kind, it) }, enabled = !locked, modifier = Modifier.testTag("shareSwitch-${r.kind}"))
            }
        }
    }
    SHARING_LINES.forEach { Hint(it, Modifier.padding(horizontal = 4.dp), align = TextAlign.Start) }
}

/** One member (APP-UI.md "Sharing"): "Same as everyone else", or off, its own choice of what it gets. */
@Composable
fun SharingMemberScreen(member: String, state: UiState, a: DesktopActions) {
    val env = LocalEnv.current
    val m = state.members.firstOrNull { it.id == member }
    var removing by remember { mutableStateOf(false) }
    BarPage(title = m?.name ?: "Sharing", leading = { BackArrow(a) }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Gutter).padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (m == null) { Hint("No longer shared with", Modifier.padding(horizontal = 4.dp, vertical = 8.dp), align = TextAlign.Start); return@Column }
            VCard {
                SwitchRow("Same as everyone else", !m.own, tag = "sameAsEveryone",
                    detail = if (m.own) "Off: ${m.name} gets only what you choose here" else "${m.name} gets what Sharing chooses by default") { a.setOwnChoice(member, it) }
            }
            Hint(m.line { ago(it, env.now()) }, Modifier.padding(horizontal = 4.dp), align = TextAlign.Start)
            // On the default: what it gets now, greyed out.
            val view = state.memberSharing
            if (view != null) {
                SectionHeader("What ${m.name} gets")
                ShareChoice(view, everything = { a.setMemberShareKind(member, null, it) }, kind = { k, on -> a.setMemberShareKind(member, k, on) },
                    open = { a.openMemberKind(member, it) }, locked = !m.own)
            }
            VCard {
                SettingRow("Remove", titleColor = MaterialTheme.colorScheme.error, modifier = Modifier.clickable { removing = true }.testTag("removeMember")) {}
            }
        }
    }
    if (removing && m != null) {
        Confirm("Stop sharing with ${m.name}?", removeMemberLine(m.name).removePrefix("Stop sharing with ${m.name}? "), "Remove",
            onConfirm = { removing = false; a.removeMember(m.id); a.back() }, onDismiss = { removing = false })
    }
}

/** An entry in a kind's list: a login by its site (its username under it), a file by its label, an item by its title. */
private fun shareTitle(e: Entry): String = e.file?.label ?: e.item?.let { com.vulti.engine.Items.title(it) } ?: shownSite(e.host)

/**
 * A kind's list in the Sharing pane, titled with its plural name: every
 * entry of the kind that can be shared, A to Z, with a switch each, the
 * same as that entry's "Shared" switch. While the kind's switch is on they
 * all show on and disabled, under [chooseOneByOne]. None: "None yet".
 */
@Composable
fun SharingKindScreen(kind: String, state: UiState, a: DesktopActions, member: String? = null) {
    // A member's own choice, or the default.
    val view = if (member != null) state.memberSharing ?: return else state.sharing
    val row = view.rows.firstOrNull { it.kind == kind }
    val plural = row?.plural ?: ""
    val whole = row?.on == true
    // A member on the default: greyed out.
    val locked = member != null && state.members.firstOrNull { it.id == member }?.own != true
    val entries = remember(state.entries, view, kind) {
        state.entries.filter { view.kinds[it.id] == kind }
            .sortedWith(compareBy<Entry, String>(String.CASE_INSENSITIVE_ORDER) { shareTitle(it) }.thenBy { it.username.lowercase() })
    }
    BarPage(title = plural, leading = { BackArrow(a) }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Gutter).padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (entries.isEmpty()) Hint("None yet", Modifier.padding(horizontal = 4.dp, vertical = 8.dp), align = TextAlign.Start)
            else {
                if (whole && !locked) Hint(chooseOneByOne(plural), Modifier.padding(horizontal = 4.dp), align = TextAlign.Start)
                VCard {
                    entries.forEachIndexed { i, e ->
                        if (i > 0) CardDivider()
                        SwitchRow(shareTitle(e).ifEmpty { DASH }, whole || e.id in view.shared, enabled = !whole && !locked,
                            detail = e.username.takeIf { kind == "login" && it.isNotEmpty() }, tag = "shareOne-${e.id}") {
                            if (member != null) a.setMemberShared(member, e.id, it) else a.setShared(e.id, it)
                        }
                    }
                }
            }
        }
    }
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
fun RenameScreen(formError: String?, twoDevices: Boolean, a: DesktopActions, oneDevice: Boolean = false) = CenteredPage {
    var name by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val againFocus = remember { FocusRequester() }
    val valid = name.isNotBlank() && again.isNotBlank()
    val go = { if (valid) a.renameVault(name, again) }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Edit)
        Guide("Rename vault", renameHint(twoDevices, oneDevice))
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

private fun codesWord(n: Int) = if (n == 1) "1 code" else "$n codes"

/** How one gathered login reads in the sheet: its site, then its account if it has one. */
private fun loginName(entries: List<Entry>, id: String): String {
    val e = entries.firstOrNull { it.id == id } ?: return ""
    val host = e.host.ifEmpty { "—" }
    return if (e.username.isEmpty()) host else "$host · ${e.username}"
}

private fun skipReason(r: CodeSkipReason) = when (r) {
    CodeSkipReason.COUNTER -> "A counter-based (HOTP) code — set it up by hand."
    CodeSkipReason.OTHER_KIND -> "Steam or another kind Vulti can't make codes for."
    CodeSkipReason.UNREADABLE -> "Its secret or settings couldn't be read."
}

/**
 * Import codes (docs/APP-UI.md "Importing one-time codes"): scan Google
 * Authenticator transfer codes one after another, or choose an Aegis / 2FAS /
 * otpauth text export, then place each code onto a login or a new one.
 */
@Composable
fun CodeImportSheetView(sheet: CodeImportSheet, entries: List<Entry>, a: DesktopActions) = Overlay({ a.closeCodeImport() }, width = 480.dp) {
    val env = LocalEnv.current
    val choice = remember { mutableStateMapOf<Int, String>() }
    val gathered = sheet.gathered
    val reviewing = gathered.codes.isNotEmpty() || gathered.skipped.isNotEmpty()
    Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Import codes", style = MaterialTheme.typography.titleLarge)
        val imported = sheet.imported
        when {
            imported != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.CheckCircle, contentDescription = null, tint = linkedGreen)
                Spacer(Modifier.width(10.dp))
                Text("Imported ${codesWord(imported)}", style = MaterialTheme.typography.titleMedium)
            }
            reviewing -> {
                if (gathered.codes.isEmpty()) Hint("No time-based codes were found.", align = TextAlign.Start)
                if (gathered.batchIncomplete) Hint("Keep scanning — some of Google's export codes are still missing.", align = TextAlign.Start)
                val plan = remember(gathered.codes, entries) { CodeImport.placements(entries, gathered.codes) }
                if (gathered.codes.isNotEmpty()) {
                    SectionHeader("To import")
                    VCard {
                        gathered.codes.forEachIndexed { i, code ->
                            if (i > 0) CardDivider()
                            SettingRow(code.issuer.ifEmpty { "Code" }, code.account.ifEmpty { null })
                            CodeDestination(i, code, plan.getOrElse(i) { CodePlacement.NewLogin("") }, entries, choice)
                        }
                    }
                }
                if (gathered.skipped.isNotEmpty()) {
                    SectionHeader("Not imported")
                    VCard {
                        gathered.skipped.forEachIndexed { i, s ->
                            if (i > 0) CardDivider()
                            SettingRow(listOf(s.issuer, s.account).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { "Code" }, skipReason(s.reason))
                        }
                    }
                }
            }
            else -> {
                sheet.error?.let { Hint(it, align = TextAlign.Start) }
                Secondary("Scan a code picture", { env.openFile("Scan a code picture", picture = true)?.let(a::addCodePicture) }, icon = Icons.Image)
                Secondary("Choose an export file", { env.openFile("Import codes")?.let(a::pickCodeExport) }, icon = Icons.File)
                Hint("Scan Google Authenticator's export codes (its Transfer accounts screen), one picture after another. "
                    + "Or choose an Aegis or 2FAS export, or a text file of otpauth:// links. "
                    + "An encrypted backup can't be read — export again without a password.", align = TextAlign.Start)
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.End) {
        if (sheet.imported != null) {
            Small("Done", { a.closeCodeImport() })
        } else if (reviewing) {
            Small("Cancel", { a.closeCodeImport() })
            Small("Import", { a.confirmCodeImport(choice.toMap()) }, enabled = gathered.codes.isNotEmpty())
        } else {
            Small("Cancel", { a.closeCodeImport() })
        }
    }
}

/**
 * Where one code goes: fixed text for a match or a new login, a menu when
 * several logins fit or the matching one already has a code.
 */
@Composable
private fun CodeDestination(i: Int, code: Totp, place: CodePlacement, entries: List<Entry>, choice: MutableMap<Int, String>) {
    when (place) {
        is CodePlacement.AlreadyThere -> SettingRow("Already in Vulti") {}
        is CodePlacement.Attach -> SettingRow("Add to", loginName(entries, place.entryId)) {}
        is CodePlacement.NewLogin -> SettingRow("New login", CodeSite.of(code.issuer)) {}
        is CodePlacement.Place -> {
            val options = place.candidates + ""
            val picked = choice[i] ?: place.candidates.firstOrNull() ?: ""
            fun label(id: String) = if (id.isEmpty()) "New login" else loginName(entries, id)
            var open by remember { mutableStateOf(false) }
            Box {
                SettingRow("Add to", label(picked), modifier = Modifier.clickable { open = true })
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    options.forEach { id ->
                        DropdownMenuItem(text = { Text(label(id)) }, onClick = { choice[i] = id; open = false },
                            trailingIcon = { if (id == picked) Icon(Icons.Check, contentDescription = "Selected") })
                    }
                }
            }
        }
    }
}

/** Settings, Activity (docs/APP-UI.md "Activity"): what happened with the vault on each device, newest first. */
@Composable
fun ActivityScreen(state: UiState, a: DesktopActions) {
    BarPage(title = "Activity", leading = { BackArrow(a) }) {
        LazyColumn(Modifier.fillMaxSize().testTag("activityList"), contentPadding = PaddingValues(horizontal = Gutter, vertical = 8.dp)) {
            item(key = "rows") {
                VCard {
                    if (state.activity.isEmpty()) Hint("Nothing yet", Modifier.fillMaxWidth().padding(Gutter), align = TextAlign.Start)
                    state.activity.forEachIndexed { i, row ->
                        if (i > 0) CardDivider()
                        val time = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(row.atMs))
                        SettingRow(row.text, "${row.device} · $time")
                    }
                }
            }
            item(key = "footer") {
                Hint(activityFooter(activityMaxShown().toInt()), Modifier.padding(horizontal = 4.dp, vertical = 8.dp), align = TextAlign.Start)
            }
        }
    }
}

/**
 * Settings, Backup and export (docs/APP-UI.md "Settings"): save an encrypted
 * backup of the open vault, restore one into it, export its logins as a plain
 * CSV behind a warning, and Export emergency key.
 */
@Composable
fun BackupScreen(state: UiState, a: DesktopActions) {
    val env = LocalEnv.current
    var withFiles by remember { mutableStateOf(true) }
    var warning by remember { mutableStateOf(false) }
    val (count, bytes) = state.backupFiles
    val enabled = !state.exportBusy
    BarPage(title = "Backup and export", leading = { BackArrow(a) }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Gutter).padding(top = 8.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // A one-device vault: when its last backup was saved (SPEC.md 6.27, "Reminders").
            if (state.oneDevice) Text(com.vulti.desktop.core.lastBackupLine(state.lastBackupAt), Modifier.padding(horizontal = 4.dp).testTag("lastBackup"),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            VCard {
                if (count > 0) {
                    SwitchRow("Include files", withFiles, detail = "${if (count == 1) "1 file" else "$count files"}, ${fileSize(bytes)}",
                        tag = "includeFiles") { withFiles = it }
                    CardDivider()
                }
                SettingRow("Save encrypted backup…", titleColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable(enabled = enabled) {
                        env.saveFile("Save encrypted backup", com.vulti.engine.BackupText.fileName(env.now()))
                            ?.let { a.saveBackup(it, withFiles && count > 0) }
                    }.testTag("saveBackup"))
                CardDivider()
                SettingRow("Restore from backup…", titleColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable(enabled = enabled) { env.openFile("Restore from backup")?.let(a::restoreBackup) }
                        .testTag("restoreBackup"))
                CardDivider()
                SettingRow("Export passwords as CSV…", titleColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable(enabled = enabled) { warning = true }.testTag("exportCsv"))
            }
            val note = if (state.exportBusy) "Working…" else state.exportNote
            if (note != null) Text(note, Modifier.padding(horizontal = 4.dp).testTag("exportNote"), style = MaterialTheme.typography.bodyMedium)
            Hint(if (state.oneDevice) com.vulti.desktop.core.BACKUP_FOOTER_ONE else BACKUP_FOOTER, Modifier.padding(horizontal = 4.dp), align = TextAlign.Start)
            VCard(Modifier.padding(top = 16.dp)) {
                // A one-device vault: no QR and no other device; a new code and key, made here.
                if (state.oneDevice) SettingRow("Make a new code and key", com.vulti.desktop.core.NEW_KEYS_LINE,
                    Modifier.clickable { a.makeNewKeys() }.testTag("newKeys"), titleColor = MaterialTheme.colorScheme.primary)
                else SettingRow("Export emergency key", exportKeyLine(state.twoDevices), Modifier.clickable { a.openExportKey() }.testTag("exportKey"),
                    titleColor = MaterialTheme.colorScheme.primary)
            }
        }
    }
    if (warning) Confirm(CSV_CONFIRM_TITLE, CSV_CONFIRM_TEXT, "Export CSV", onDismiss = { warning = false }, onConfirm = {
        warning = false
        env.saveFile("Export passwords", com.vulti.engine.BackupText.csvName(env.now()))?.let(a::exportCsv)
    })
    state.csvSaved?.let { file ->
        Confirm("CSV saved", csvSavedLine(file.fileName.toString()), "Move CSV to Trash",
            onConfirm = { a.doneWithCsv(true) }, onDismiss = { a.doneWithCsv(false) }, dismissLabel = "Keep")
    }
}
