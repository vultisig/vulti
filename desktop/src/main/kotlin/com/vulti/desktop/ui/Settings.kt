// Settings (browsers, the breach check, sharing, this vault and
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
import com.vulti.engine.tr
import com.vulti.engine.trn
import com.vulti.engine.say

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(state: UiState, a: DesktopActions) {
    val env = LocalEnv.current
    var deleting by remember { mutableStateOf(false) }
    BarPage(title = tr("Settings"), leading = { BackArrow(a) }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Gutter).padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // On this computer only, not in the vault: the daily reminder about locked saves not synced yet.
            VCard {
                SwitchRow(tr("Remind me about unsynced passwords"), state.remindUnsynced, tag = "remindUnsynced") { a.setRemindUnsynced(it) }
            }
            // On this computer only, and only in a build with iroh (APP-PROTOCOL.md "Over iroh").
            state.irohTrial?.let { on ->
                SectionHeader(tr("On trial"))
                VCard {
                    SwitchRow(tr("Use iroh as well as tailcat"), on, tag = "irohTrial") { a.setIrohTrial(it) }
                }
                Text((state.irohLines + tr("Between networks, Vulti tries both and uses the first to connect. Close and open Vulti after changing this.")).joinToString("\n"),
                    Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionHeader(tr("Browsers"), Modifier.weight(1f))
                HelpButton(Help.BROWSERS, a)
            }
            VCard {
                SettingRow(tr("Chrome, Edge, Brave and Firefox"), tr("Add the Vulti extension. Each fill asks for {0}.", Bio.name))
                state.browsers.forEach { b ->
                    CardDivider()
                    SettingRow(b.name) {
                        val ready = b.installed && b.note == null
                        Box(Modifier.size(8.dp).clip(CircleShape).background(if (ready) linkedGreen else MaterialTheme.colorScheme.outline))
                        Spacer(Modifier.width(8.dp))
                        TrailingValue(b.note ?: if (b.installed) tr("Installed") else tr("Not installed"))
                    }
                }
            }

            SectionHeader(HealthWords.TITLE)
            VCard {
                SwitchRow(HealthWords.BREACH_SWITCH, state.breachCheck, tag = "breachCheck") { a.setBreachCheck(it) }
            }
            Hint(HealthWords.BREACH_FOOTER, Modifier.padding(horizontal = 4.dp), align = TextAlign.Start)

            SectionHeader(tr("Decoy"))
            VCard {
                SwitchRow(tr("Use retired logins as decoy"), state.decoyRetired, detail = tr("The decoy vault also shows every retired login."),
                    tag = "decoyRetired") { a.setDecoyRetired(it) }
            }

            SectionHeader(tr("Sharing"))
            VCard {
                SettingRow(tr("Sharing"), sharingLine(state.members.size, state.sharedIds.size), Modifier.clickable { a.openSharing() }.testTag("sharing")) {
                    Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            SectionHeader(tr("This vault"))
            VCard {
                SettingRow(tr("Name")) { TrailingValue(state.vaultName ?: "") }
                state.devices.forEach { d ->
                    CardDivider()
                    SettingRow(d.name) {
                        TrailingValue(when {
                            d.isThis -> tr("This device")
                            d.syncedAtMs == null -> tr("Not synced yet")
                            else -> tr("Synced {0}", ago(d.syncedAtMs, env.now()))
                        })
                    }
                }
                CardDivider()
                SettingRow(tr("Key storage")) { TrailingValue(state.keyStorage ?: "") }
                CardDivider()
                SettingRow(tr("Rename vault"), titleColor = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { a.openRename() }) {
                    Icon(Icons.Edit, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                }
                CardDivider()
                SettingRow(tr("Activity"), ACTIVITY_LINE, Modifier.clickable { a.openActivity() }.testTag("activity")) {
                    Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            VCard {
                SettingRow(tr("Add device"), addDeviceLine(state.twoDevices, state.oneDevice), Modifier.clickable { a.addDevice() }, titleColor = MaterialTheme.colorScheme.primary) {
                    HelpButton(Help.REPLACING, a)
                }
                CardDivider()
                SettingRow(tr("Backup and export"), tr("Encrypted backup, CSV, emergency key"), Modifier.clickable { a.openBackup() }.testTag("backup")) {
                    Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Column(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Button(onClick = { deleting = true }, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError)) { Text(tr("Delete vault")) }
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
    BarPage(title = tr("Sharing"), leading = { BackArrow(a) }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Gutter).padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            VCard {
                SettingRow(tr("Show share code"), titleColor = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { a.showShareCode() }) {
                    Icon(Icons.QrScan, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                }
            }
            Text(tr("Shared with"), Modifier.padding(start = 4.dp, top = 4.dp), style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            VCard { MemberRows(state.members, null, LocalEnv.current, open = { a.openSharingMember(it.id) }) }
            if (state.accountSharing) {
                Text(state.accountLabel, Modifier.padding(start = 4.dp, top = 4.dp), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                VCard {
                    if (state.shareAccounts.isEmpty()) Hint(NO_ACCOUNTS, Modifier.fillMaxWidth().padding(Gutter), align = TextAlign.Start)
                    state.shareAccounts.forEachIndexed { i, acct ->
                        if (i > 0) CardDivider()
                        SettingRow(acct.name) { Small(tr("Share"), { a.shareWithAccount(acct.uid) }) }
                    }
                }
            }
            SectionHeader(if (state.members.any { it.own }) tr("What they get by default") else tr("What they get"))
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
        SwitchRow(tr("Everything"), view.everything, enabled = !locked, tag = "shareEverything") { everything(it) }
        view.rows.forEach { r ->
            CardDivider()
            SettingRow(say(r.plural), r.line, Modifier.clickable { open(r.kind) }.testTag("shareKind-${r.kind}")) {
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
    BarPage(title = m?.name ?: tr("Sharing"), leading = { BackArrow(a) }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Gutter).padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (m == null) { Hint(tr("No longer shared with"), Modifier.padding(horizontal = 4.dp, vertical = 8.dp), align = TextAlign.Start); return@Column }
            VCard {
                SwitchRow(tr("Same as everyone else"), !m.own, tag = "sameAsEveryone",
                    detail = if (m.own) tr("Off: {0} gets only what you choose here", m.name) else tr("{0} gets what Sharing chooses by default", m.name)) { a.setOwnChoice(member, it) }
            }
            Hint(m.line { ago(it, env.now()) }, Modifier.padding(horizontal = 4.dp), align = TextAlign.Start)
            // On the default: what it gets now, greyed out.
            val view = state.memberSharing
            if (view != null) {
                SectionHeader(tr("What {0} gets", m.name))
                ShareChoice(view, everything = { a.setMemberShareKind(member, null, it) }, kind = { k, on -> a.setMemberShareKind(member, k, on) },
                    open = { a.openMemberKind(member, it) }, locked = !m.own)
            }
            // A bot only (SPEC.md 6.33): Ask first or Always available, and its grants.
            if (m.bot) BotLoginsSection(m, state, a)
            VCard {
                SettingRow(tr("Remove"), titleColor = MaterialTheme.colorScheme.error, modifier = Modifier.clickable { removing = true }.testTag("removeMember")) {}
            }
        }
    }
    if (removing && m != null) {
        Confirm(tr("Stop sharing with {0}?", m.name), REMOVE_MEMBER_LINE, tr("Remove"),
            onConfirm = { removing = false; a.removeMember(m.id); a.back() }, onDismiss = { removing = false })
    }
}

/** Under "Stop sharing with <name>?". */
private val REMOVE_MEMBER_LINE: String get() =
    tr("Their device deletes what you shared next time it connects to an unlocked device of yours. Anything they copied or saved stays, files too, so change those passwords if it matters.")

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
    val plural = say(row?.plural ?: "")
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
            if (entries.isEmpty()) Hint(tr("None yet"), Modifier.padding(horizontal = 4.dp, vertical = 8.dp), align = TextAlign.Start)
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
    Confirm(tr("Delete vault"), line, tr("Delete vault"), onConfirm = { onDelete(typed) }, onDismiss = onDismiss, confirmEnabled = typed == "DELETE",
        body = {
            OutlinedTextField(value = typed, onValueChange = { typed = it }, label = { Text(tr("Type DELETE")) }, singleLine = true,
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
        Guide(tr("Rename vault"), renameHint(twoDevices, oneDevice))
    }
    Column(Modifier.widthIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        CapsuleField(name, { name = it }, tr("New name"), Icons.Key, secure = true, focus = focus, onSubmit = { againFocus.requestFocus() })
        CapsuleField(again, { again = it }, tr("New name again"), Icons.Key, secure = true, focus = againFocus, error = formError, onSubmit = go)
        Warning(NAME_WARNING)
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Rename"), go, enabled = valid)
        Secondary(tr("Cancel"), { a.back() })
    }
    FocusOnShow(focus)
}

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
        Text(tr("Import passwords"), style = MaterialTheme.typography.titleLarge)
        val imported = sheet.imported
        if (imported != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.CheckCircle, contentDescription = null, tint = linkedGreen)
                Spacer(Modifier.width(10.dp))
                Text(trn(imported, "Imported {0} logins"), style = MaterialTheme.typography.titleMedium)
            }
            if (sheet.file != null) {
                if (sheet.discarded) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(10.dp))
                        Hint(tr("Moved to the Trash"))
                    }
                } else {
                    Secondary(tr("Move CSV to Trash"), { a.discardImportFile() }, icon = Icons.Delete, color = MaterialTheme.colorScheme.error)
                }
                Hint("${sheet.source}: $CSV_WARNING", align = TextAlign.Start)
            }
        } else {
            Text(sheet.source, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            VCard {
                SettingRow(tr("New")) { TrailingValue(trn(plan.count, "{0} logins")) }
                if (plan.duplicates > 0) { CardDivider(); SettingRow(tr("Already in Vulti")) { TrailingValue("${plan.duplicates}") } }
                if (plan.other > 0) { CardDivider(); SettingRow(tr("Already in Vulti, with other notes or codes")) { TrailingValue("${plan.other}") } }
                if (plan.repeated > 0) { CardDivider(); SettingRow(tr("Repeated in the file")) { TrailingValue("${plan.repeated}") } }
                if (plan.added > 0) { CardDivider(); SettingRow(tr("Notes or codes added from repeated rows")) { TrailingValue("${plan.added}") } }
                if (plan.unusable > 0) { CardDivider(); SettingRow(tr("Empty rows skipped")) { TrailingValue("${plan.unusable}") } }
            }
            if (plan.noPasswords) Text(tr("No row of this file has a password. If it should have them, export it again."), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            if (plan.count > 0) {
                SectionHeader(tr("To import"))
                VCard {
                    plan.listed.take(200).forEachIndexed { i, (site, username) ->
                        if (i > 0) CardDivider()
                        SettingRow(site.ifEmpty { tr("Note") }, username.ifEmpty { null })
                    }
                    if (plan.count > 200) { CardDivider(); SettingRow(tr("and {0} more", plan.count - 200)) }
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.End) {
        if (sheet.imported != null) {
            Small(tr("Done"), { a.closeImport() })
        } else {
            Small(tr("Cancel"), { a.closeImport() })
            Small(tr("Import"), { a.confirmImport() }, enabled = plan.count > 0)
        }
    }
}

/** How one gathered login reads in the sheet: its site, then its account if it has one. */
private fun loginName(entries: List<Entry>, id: String): String {
    val e = entries.firstOrNull { it.id == id } ?: return ""
    val host = e.host.ifEmpty { "—" }
    return if (e.username.isEmpty()) host else "$host · ${e.username}"
}

private fun skipReason(r: CodeSkipReason) = when (r) {
    CodeSkipReason.COUNTER -> tr("A counter-based (HOTP) code — set it up by hand.")
    CodeSkipReason.OTHER_KIND -> tr("Steam or another kind Vulti can't make codes for.")
    CodeSkipReason.UNREADABLE -> tr("Its secret or settings couldn't be read.")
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
        Text(tr("Import codes"), style = MaterialTheme.typography.titleLarge)
        val imported = sheet.imported
        when {
            imported != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.CheckCircle, contentDescription = null, tint = linkedGreen)
                Spacer(Modifier.width(10.dp))
                Text(trn(imported, "Imported {0} codes"), style = MaterialTheme.typography.titleMedium)
            }
            reviewing -> {
                if (gathered.codes.isEmpty()) Hint(tr("No time-based codes were found."), align = TextAlign.Start)
                if (gathered.batchIncomplete) Hint(tr("Keep scanning — some of Google's export codes are still missing."), align = TextAlign.Start)
                val plan = remember(gathered.codes, entries) { CodeImport.placements(entries, gathered.codes) }
                if (gathered.codes.isNotEmpty()) {
                    SectionHeader(tr("To import"))
                    VCard {
                        gathered.codes.forEachIndexed { i, code ->
                            if (i > 0) CardDivider()
                            SettingRow(code.issuer.ifEmpty { tr("Code") }, code.account.ifEmpty { null })
                            CodeDestination(i, code, plan, entries, choice)
                        }
                    }
                }
                if (gathered.skipped.isNotEmpty()) {
                    SectionHeader(tr("Not imported"))
                    VCard {
                        gathered.skipped.forEachIndexed { i, s ->
                            if (i > 0) CardDivider()
                            SettingRow(listOf(s.issuer, s.account).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { tr("Code") }, skipReason(s.reason))
                        }
                    }
                }
            }
            else -> {
                sheet.error?.let { Hint(it, align = TextAlign.Start) }
                Secondary(tr("Scan a code picture"), { env.openFile(tr("Scan a code picture"), picture = true)?.let(a::addCodePicture) }, icon = Icons.Image)
                Secondary(tr("Choose an export file"), { env.openFile(tr("Import codes"))?.let(a::pickCodeExport) }, icon = Icons.File)
                Hint(tr("Scan Google Authenticator's export codes (its Transfer accounts screen), one picture after another.") + " " +
                    tr("Or choose an Aegis or 2FAS export, or a text file of otpauth:// links.") + " " +
                    tr("An encrypted backup can't be read — export again without a password."), align = TextAlign.Start)
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.End) {
        if (sheet.imported != null) {
            Small(tr("Done"), { a.closeCodeImport() })
        } else if (reviewing) {
            Small(tr("Cancel"), { a.closeCodeImport() })
            Small(tr("Import"), { a.confirmCodeImport(choice.toMap()) }, enabled = gathered.codes.isNotEmpty())
        } else {
            Small(tr("Cancel"), { a.closeCodeImport() })
        }
    }
}

/**
 * Where one code goes: fixed text for a match or a new login, a menu when
 * several logins fit or the matching one already has a code.
 */
@Composable
private fun CodeDestination(i: Int, code: Totp, plan: List<CodePlacement>, entries: List<Entry>, choice: MutableMap<Int, String>) {
    when (val place = plan.getOrElse(i) { CodePlacement.NewLogin("") }) {
        is CodePlacement.AlreadyThere -> SettingRow(tr("Already in Vulti")) {}
        is CodePlacement.Attach -> SettingRow(tr("Add to"), loginName(entries, place.entryId)) {}
        is CodePlacement.NewLogin -> SettingRow(tr("New login"), CodeSite.of(code.issuer)) {}
        is CodePlacement.Place -> {
            val options = CodeImport.offered(entries, plan, choice, i) + ""
            // As Import has it: a new login until the user picks.
            val picked = choice[i]?.takeIf { it in options } ?: ""
            fun label(id: String) = if (id.isEmpty()) tr("New login") else loginName(entries, id)
            var open by remember { mutableStateOf(false) }
            Box {
                SettingRow(tr("Add to"), label(picked), modifier = Modifier.clickable { open = true })
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    options.forEach { id ->
                        DropdownMenuItem(text = { Text(label(id)) }, onClick = { choice[i] = id; open = false },
                            trailingIcon = { if (id == picked) Icon(Icons.Check, contentDescription = tr("Selected")) })
                    }
                }
            }
        }
    }
}

/** Settings, Activity (docs/APP-UI.md "Activity"): what happened with the vault on each device, newest first. */
@Composable
fun ActivityScreen(state: UiState, a: DesktopActions) {
    BarPage(title = tr("Activity"), leading = { BackArrow(a) }) {
        LazyColumn(Modifier.fillMaxSize().testTag("activityList"), contentPadding = PaddingValues(horizontal = Gutter, vertical = 8.dp)) {
            item(key = "rows") {
                VCard {
                    if (state.activity.isEmpty()) Hint(tr("Nothing yet"), Modifier.fillMaxWidth().padding(Gutter), align = TextAlign.Start)
                    state.activity.forEachIndexed { i, row ->
                        if (i > 0) CardDivider()
                        val time = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(row.atMs))
                        SettingRow(say(row.text), "${row.device} · $time")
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
    BarPage(title = tr("Backup and export"), leading = { BackArrow(a) }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Gutter).padding(top = 8.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // A one-device vault: when its last backup was saved (SPEC.md 6.27, "Reminders").
            if (state.oneDevice) Text(com.vulti.desktop.core.lastBackupLine(state.lastBackupAt, withTime = state.autoBackupFolder != null),
                Modifier.padding(horizontal = 4.dp).testTag("lastBackup"),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            // A one-device vault: the backup written to a folder after every change, so a lost device does not lose the vault.
            if (state.oneDevice) {
                val choose = { env.chooseFolder(tr("Choose a folder for the backup"))?.let(a::autoBackupTo); Unit }
                val folder = state.autoBackupFolder
                if (folder != null) {
                    Text(com.vulti.desktop.core.autoBackupLine(folder), Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodyMedium)
                    if (state.autoBackupFailed) Text(com.vulti.desktop.core.AUTO_BACKUP_FAILED, Modifier.padding(horizontal = 4.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
                VCard {
                    if (folder == null) SettingRow(tr("Back up automatically…"), titleColor = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable(onClick = choose).testTag("autoBackup"))
                    else {
                        SettingRow(tr("Change backup folder…"), titleColor = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable(onClick = choose).testTag("autoBackupChange"))
                        CardDivider()
                        SettingRow(tr("Stop automatic backup"), titleColor = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable { a.stopAutoBackup() }.testTag("autoBackupStop"))
                    }
                }
            }
            VCard {
                if (count > 0) {
                    SwitchRow(tr("Include files"), withFiles, detail = trn(count, "{0} files, {1}", fileSize(bytes)),
                        tag = "includeFiles") { withFiles = it }
                    CardDivider()
                }
                SettingRow(tr("Save encrypted backup…"), titleColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable(enabled = enabled) {
                        env.saveFile(tr("Save encrypted backup"), com.vulti.engine.BackupText.fileName(env.now()))
                            ?.let { a.saveBackup(it, withFiles && count > 0) }
                    }.testTag("saveBackup"))
                CardDivider()
                SettingRow(tr("Restore from backup…"), titleColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable(enabled = enabled) { env.openFile(tr("Restore from backup"))?.let(a::restoreBackup) }
                        .testTag("restoreBackup"))
                CardDivider()
                SettingRow(tr("Export passwords as CSV…"), titleColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable(enabled = enabled) { warning = true }.testTag("exportCsv"))
            }
            val note = if (state.exportBusy) tr("Working…") else state.exportNote
            if (note != null) Text(note, Modifier.padding(horizontal = 4.dp).testTag("exportNote"), style = MaterialTheme.typography.bodyMedium)
            Hint(if (state.oneDevice) com.vulti.desktop.core.BACKUP_FOOTER_ONE else BACKUP_FOOTER, Modifier.padding(horizontal = 4.dp), align = TextAlign.Start)
            VCard(Modifier.padding(top = 16.dp)) {
                // A one-device vault: no QR and no other device; a new code and key, made here.
                if (state.oneDevice) SettingRow(tr("Make a new code and key"), com.vulti.desktop.core.NEW_KEYS_LINE,
                    Modifier.clickable { a.makeNewKeys() }.testTag("newKeys"), titleColor = MaterialTheme.colorScheme.primary)
                else SettingRow(tr("Export emergency key"), exportKeyLine(state.twoDevices), Modifier.clickable { a.openExportKey() }.testTag("exportKey"),
                    titleColor = MaterialTheme.colorScheme.primary)
            }
        }
    }
    if (warning) Confirm(CSV_CONFIRM_TITLE, CSV_CONFIRM_TEXT, tr("Export CSV"), onDismiss = { warning = false }, onConfirm = {
        warning = false
        env.saveFile(tr("Export passwords"), com.vulti.engine.BackupText.csvName(env.now()))?.let(a::exportCsv)
    })
    state.csvSaved?.let { file ->
        Confirm(tr("CSV saved"), csvSavedLine(file.fileName.toString()), tr("Move CSV to Trash"),
            onConfirm = { a.doneWithCsv(true) }, onDismiss = { a.doneWithCsv(false) }, dismissLabel = tr("Keep"))
    }
}
