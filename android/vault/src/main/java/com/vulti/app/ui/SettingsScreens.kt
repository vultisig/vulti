// Settings of docs/APP-UI.md: autofill, devices, activity, sharing, and
// the dialogs shared with other activities.
@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.vulti.app.ui

import android.app.Activity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.vulti.engine.Items
import com.vulti.engine.shownSite
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.SharedMember
import uniffi.vulti_ffi.activityMaxShown

// ---------------------------------------------------------------- settings

/**
 * Browsers and apps: says whether Vulti is the autofill service and opens
 * Android's picker for it (the same row as the Mac's Safari row).
 */
@Composable
private fun AutofillRow() {
    val context = LocalContext.current
    var on by remember { mutableStateOf(autofillIsVulti(context)) }
    // Back from the picker: read it again.
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val o = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) on = autofillIsVulti(context)
        }
        owner.lifecycle.addObserver(o)
        onDispose { owner.lifecycle.removeObserver(o) }
    }
    ListItem(
        headlineContent = { Text("Browsers and apps") },
        supportingContent = {
            Text(if (on) "On. In Chrome or Brave, also choose Autofill using another service."
                 else "Tap to choose Vulti as the autofill service.")
        },
        trailingContent = { HelpButton(HelpTopic.Autofill) },
        modifier = Modifier.clickable {
            val intent = android.content.Intent(android.provider.Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE,
                android.net.Uri.parse("package:${context.packageName}"))
            // Already the service: the picker refuses, so open the general page.
            try { context.startActivity(intent) } catch (e: android.content.ActivityNotFoundException) {
                context.startActivity(android.content.Intent(android.provider.Settings.ACTION_SETTINGS))
            }
        }.padding(horizontal = 8.dp),
    )
}

private fun autofillIsVulti(context: android.content.Context): Boolean =
    context.getSystemService(android.view.autofill.AutofillManager::class.java)?.hasEnabledAutofillServices() == true

@Composable
internal fun SettingsScreen(state: UiState, a: Actions) {
    var deleting by remember { mutableStateOf(state.openDialog == "delete-vault") }
    Scaffold(topBar = { TopAppBar(title = { Text("Settings") }, navigationIcon = { BackArrow(a) }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            SectionHeader("Auto-lock")
            for (m in listOf(1, 5, 15)) {
                val selected = state.autoLockMinutes == m
                ListItem(
                    headlineContent = { Text(if (m == 1) "1 minute" else "$m minutes") },
                    leadingContent = { RadioButton(selected = selected, onClick = null) },
                    modifier = Modifier.selectable(selected = selected, role = Role.RadioButton) { a.setAutoLock(m) }.padding(horizontal = 8.dp),
                )
            }
            // On this phone only, not in the vault: the daily reminder about locked saves not synced yet.
            ListItem(
                headlineContent = { Text("Remind me about unsynced passwords") },
                trailingContent = { Switch(checked = state.remindUnsynced, onCheckedChange = null) },
                modifier = Modifier.selectable(selected = state.remindUnsynced, role = Role.Switch) { a.setRemindUnsynced(!state.remindUnsynced) }.padding(horizontal = 8.dp),
            )
            SectionHeader("AutoFill")
            AutofillRow()
            BreachCheckRow(state.breachCheck, a)
            DecoySection(state, a)
            SectionHeader("Sharing")
            SharingRow(state, a)
            // On this phone only, and only in a build with iroh (APP-PROTOCOL.md "Over iroh").
            state.irohTrial?.let { on ->
                SectionHeader("On trial")
                ListItem(
                    headlineContent = { Text("Use iroh as well as tailcat") },
                    trailingContent = { Switch(checked = on, onCheckedChange = null) },
                    modifier = Modifier.selectable(selected = on, role = Role.Switch) { a.setIrohTrial(!on) }.padding(horizontal = 8.dp),
                )
                Text((state.irohLines + "Between networks, Vulti tries both and uses the first to connect. Close and open Vulti after changing this.").joinToString("\n"),
                    Modifier.padding(horizontal = 24.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            SectionHeader("This vault")
            ListItem(
                headlineContent = { Text("Name") },
                supportingContent = { Text(state.vaultName ?: "", style = MaterialTheme.typography.bodyLarge) },
                // One device: a rename needs a second device to agree (Add device first).
                trailingContent = { TextButton(onClick = { a.openRenameVault() }) { Text("Edit") } },
                modifier = Modifier.padding(horizontal = 8.dp),
            )
            // Each device, and when it last synced (recorded in the vault).
            state.devices.forEach { d ->
                ListItem(
                    headlineContent = { Text(d.name) },
                    trailingContent = {
                        Text(when {
                            d.isThis -> "This device"
                            d.syncedAtMs == null -> "Not synced yet"
                            else -> "Synced " + ago(d.syncedAtMs)
                        }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    },
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
            ListItem(
                headlineContent = { Text("Key storage") },
                trailingContent = { Text(state.keyStorage ?: "", style = MaterialTheme.typography.bodyLarge) },
                modifier = Modifier.padding(horizontal = 8.dp),
            )
            ListItem(
                headlineContent = { Text("Activity") },
                supportingContent = { Text("Unlocks, Gets and changes, on each device") },
                modifier = Modifier.clickable { a.openActivity() }.padding(horizontal = 8.dp),
            )
            ListItem(
                headlineContent = { Text("Add device", color = MaterialTheme.colorScheme.primary) },
                supportingContent = { Text(if (state.twoDevices) "Adds a third device. Needs your other device and the new one. Your emergency key stops working."
                    else "Replaces a lost device. Needs your other device and the new one. The lost device can no longer unlock the vault.") },
                trailingContent = { HelpButton(HelpTopic.NewDevice) },
                modifier = Modifier.clickable(role = Role.Button) { a.addDevice() }.padding(horizontal = 8.dp),
            )
            ListItem(
                headlineContent = { Text("Backup and export") },
                supportingContent = { Text("Encrypted backup, CSV, emergency key") },
                modifier = Modifier.clickable { a.openBackup() }.padding(horizontal = 8.dp),
            )
            Spacer(Modifier.height(32.dp))
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Button(
                    onClick = { deleting = true },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                    modifier = Modifier.heightIn(min = 48.dp).widthIn(min = 200.dp),
                ) { Text("Delete vault") }
                Hint(if (state.twoDevices) "Your other device keeps the vault." else "Your other two devices keep the vault.", Modifier.padding(top = 12.dp))
            }
            AboutSection(a)
        }
    }
    if (deleting) DeleteVaultDialog(state.twoDevices, onDismiss = { deleting = false }, onDelete = { deleting = false; a.deleteVault() })
}

/** Settings, Backup and export (APP-UI.md "Settings"): the encrypted backup, restore, the CSV, and the emergency key. */
@Composable
internal fun BackupScreen(state: UiState, a: Actions) {
    Scaffold(topBar = { TopAppBar(title = { Text("Backup and export") }, navigationIcon = { BackArrow(a) }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            ExportSection(state, a)
            // One device: when the last backup was saved (the list asks again after a change and 7 days).
            if (state.oneDevice) Text(state.lastBackupAt?.let { at ->
                "Last backup " + android.text.format.DateUtils.formatDateTime(androidx.compose.ui.platform.LocalContext.current, at * 1000,
                    android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_ABBREV_MONTH)
            } ?: "No backup yet", Modifier.padding(horizontal = 24.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)
            // One device: its code and key are made at setup, and made anew with Make a new code and key.
            if (!state.oneDevice) ListItem(
                headlineContent = { Text("Export emergency key", color = MaterialTheme.colorScheme.primary) },
                supportingContent = { Text(if (state.twoDevices) "For when one of your devices is lost. Needs both devices."
                    else "For when two of your devices are lost. Needs all three devices.") },
                modifier = Modifier.clickable(role = Role.Button) { a.openExportKey() }.padding(horizontal = 8.dp),
            ) else ListItem(
                headlineContent = { Text("Make a new code and key", color = MaterialTheme.colorScheme.primary) },
                supportingContent = { Text("For when the code or key is lost. Both are replaced.") },
                modifier = Modifier.clickable(role = Role.Button) { a.makeNewKeys() }.padding(horizontal = 8.dp),
            )
        }
    }
}

/** Settings, Activity (APP-UI.md "Activity"): what happened with the vault on each device, newest first. */
@Composable
internal fun ActivityScreen(state: UiState, a: Actions) {
    Scaffold(topBar = { TopAppBar(title = { Text("Activity") }, navigationIcon = { BackArrow(a) }) }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (state.activity.isEmpty()) item {
                ListItem(headlineContent = { Text("Nothing yet", color = MaterialTheme.colorScheme.onSurfaceVariant) },
                    modifier = Modifier.padding(horizontal = 8.dp))
            }
            items(state.activity, key = { it.id }) { row ->
                val time = android.text.format.DateUtils.formatDateTime(LocalContext.current, row.atMs,
                    android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_SHOW_TIME or
                        android.text.format.DateUtils.FORMAT_ABBREV_MONTH)
                ListItem(
                    headlineContent = { Text(row.text) },
                    supportingContent = { Text("${row.device} · $time") },
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
            item {
                Text("The last ${activityMaxShown()} events. Something you did not do here may mean someone else has one of your devices.",
                    Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Settings, Decoy (APP-UI.md "Decoy vault"): the same in the decoy vault, on its own record. */
@Composable
private fun DecoySection(state: UiState, a: Actions) {
    SectionHeader("Decoy")
    ListItem(
        headlineContent = { Text("Use retired logins as decoy") },
        supportingContent = { Text("The decoy vault also shows every retired login.") },
        trailingContent = { Switch(checked = state.decoyRetired, onCheckedChange = null) },
        modifier = Modifier.selectable(selected = state.decoyRetired, role = Role.Switch) { a.setDecoyRetired(!state.decoyRetired) }.padding(horizontal = 8.dp),
    )
}

/** Under the Settings row's title: "Off" while nobody is shared with, else "2 people · 41 shared". */
internal fun sharingLine(people: Int, shared: Int): String =
    if (people == 0) "Off" else "$people ${if (people == 1) "person" else "people"} · $shared shared"

/** Settings, Sharing: one row that opens the Sharing pane (APP-UI.md "Sharing"). The same in the decoy vault. */
@Composable
private fun SharingRow(state: UiState, a: Actions) {
    ListItem(
        headlineContent = { Text("Sharing") },
        supportingContent = { Text(sharingLine(state.members.size, state.sharedIds.size)) },
        modifier = Modifier.clickable { a.openSharing() }.padding(horizontal = 8.dp),
    )
}

/**
 * The Sharing pane (APP-UI.md "Sharing", **Settings, Sharing**): who it is
 * shared with, then what they get: Everything, and a row and a switch per
 * kind. The same in the decoy vault, on what the decoy holds.
 */
@Composable
internal fun SharingPane(state: UiState, a: Actions) {
    val view = state.sharing
    Scaffold(topBar = { TopAppBar(title = { Text("Sharing") }, navigationIcon = { BackArrow(a) }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            ShowShareCode(a)
            SectionHeader("Shared with")
            MemberRows(state.members, state.memberDigests, open = { a.openSharingMember(it.id) })
            SectionHeader(if (state.members.any { it.own }) "What they get by default" else "What they get")
            ShareChoice(view, everything = { a.setShareEverything(it) }, kind = { k, on -> a.setShareKind(k, on) }, open = { a.openSharingKind(it) })
        }
    }
}

/**
 * "What they get": Everything, and a row and a switch per kind (a row opens the kind's list; its
 * switch shares the whole kind, now and later). For the default or one member's own choice;
 * [locked]: a member on the default, its switches greyed out.
 */
@Composable
private fun ShareChoice(view: com.vulti.engine.Sharing.View, everything: (Boolean) -> Unit, kind: (String, Boolean) -> Unit, open: (String) -> Unit,
                        locked: Boolean = false) {
    ListItem(
        headlineContent = { Text("Everything") },
        trailingContent = { Switch(checked = view.everything, onCheckedChange = null, enabled = !locked) },
        modifier = Modifier.selectable(selected = view.everything, enabled = !locked, role = Role.Switch) { everything(!view.everything) }.padding(horizontal = 8.dp),
    )
    view.rows.forEach { row ->
        ListItem(
            headlineContent = { Text(row.plural) },
            supportingContent = { Text(row.line) },
            trailingContent = {
                Switch(checked = row.on, onCheckedChange = { kind(row.kind, it) }, enabled = !locked,
                    modifier = Modifier.semantics { contentDescription = "Share all ${row.plural}" })
            },
            modifier = Modifier.clickable { open(row.kind) }.padding(horizontal = 8.dp),
        )
    }
    // No switch for one-time codes: a code shows only with two of your own devices (SPEC.md 6.23).
    for (line in listOf(
        "Cards go without their CVV and PIN, and SSH keys without the private key. One-time codes stay with you. Photos on a card or ID are not shared.",
        "They can look up, update and add to logins and notes, and only look at the rest. They can't unlock or see anything else.")) {
        Text(line, Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * One member, from Sharing's "Shared with" (APP-UI.md "Sharing"): "Same as everyone else" (the
 * default), or off, its own choice of what it gets, starting as a copy of the default.
 */
@Composable
internal fun MemberSharePage(member: String, state: UiState, a: Actions) {
    val m = state.members.firstOrNull { it.id == member }
    var removing by remember { mutableStateOf(state.openDialog == "remove-member") }
    Scaffold(topBar = { TopAppBar(title = { Text(m?.name ?: "Sharing") }, navigationIcon = { BackArrow(a) }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            if (m == null) {
                Text("No longer shared with", Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                return@Column
            }
            ListItem(
                headlineContent = { Text("Same as everyone else") },
                supportingContent = { Text(if (m.own) "Off: ${m.name} gets only what you choose here" else "${m.name} gets what Sharing chooses by default") },
                trailingContent = { Switch(checked = !m.own, onCheckedChange = null) },
                modifier = Modifier.selectable(selected = !m.own, role = Role.Switch) { a.setOwnChoice(member, m.own) }.padding(horizontal = 8.dp),
            )
            Text(memberLine(m, state.memberDigests[m.id] ?: "", ::ago), Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            // On the default: what it gets now, greyed out.
            val view = state.memberSharing
            if (view != null) {
                SectionHeader("What ${m.name} gets")
                ShareChoice(view, everything = { a.setMemberShareKind(member, null, it) }, kind = { k, on -> a.setMemberShareKind(member, k, on) },
                    open = { a.openMemberKind(member, it) }, locked = !m.own)
            }
            ListItem(
                headlineContent = { Text("Remove", color = MaterialTheme.colorScheme.error) },
                modifier = Modifier.clickable(role = Role.Button) { removing = true }.padding(horizontal = 8.dp).padding(top = 16.dp),
            )
        }
    }
    if (removing && m != null) {
        AlertDialog(
            onDismissRequest = { removing = false },
            title = { Text("Stop sharing with ${m.name}?") },
            text = { Text("Their device deletes what you shared next time it connects to an unlocked device of yours. Anything they copied or saved stays, files too, so change those passwords if it matters.") },
            confirmButton = {
                TextButton(onClick = { removing = false; a.removeMember(m.id); a.back() },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { removing = false }) { Text("Cancel") } },
        )
    }
}

/** An entry in a kind's list: a login by its site (its username under it), a file by its label, an item by its title. */
internal fun shareTitle(e: Entry): String = e.file?.label ?: e.item?.let { Items.title(it) } ?: shownSite(e.host)

/**
 * A kind's list in the Sharing pane, titled with its plural name: every
 * entry of the kind that can be shared, A to Z, with a switch each, the same
 * as that entry's "Shared" switch. While the kind's switch is on they all
 * show on and disabled.
 */
@Composable
internal fun SharingKindList(kind: String, state: UiState, a: Actions, member: String? = null) {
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
    Scaffold(topBar = { TopAppBar(title = { Text(plural) }, navigationIcon = { BackArrow(a) }) }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (entries.isEmpty()) item {
                Text("None yet", Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (whole && !locked) item {
                Text("Turn off $plural to choose one by one", Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(entries, key = { it.id }) { e ->
                val shared = whole || e.id in view.shared
                ListItem(
                    headlineContent = { Text(shareTitle(e).ifEmpty { dash }) },
                    supportingContent = if (kind == "login" && e.username.isNotEmpty()) ({ Text(e.username) }) else null,
                    trailingContent = { Switch(checked = shared, onCheckedChange = null, enabled = !whole && !locked) },
                    modifier = Modifier.selectable(selected = shared, enabled = !whole && !locked, role = Role.Switch) {
                        if (member != null) a.setMemberShared(member, e.id, !shared) else a.setShared(e.id, !shared)
                    }.padding(horizontal = 8.dp),
                )
            }
        }
    }
}

/** "2 hours ago", "yesterday": the words Settings uses for every past time (device syncs, members). */
internal fun ago(ms: Long): String =
    android.text.format.DateUtils.getRelativeTimeSpanString(ms, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS)
        .toString().replaceFirstChar { it.lowercase() }

/**
 * "Shared with": one row per phone or Mac account, its name and then
 * "Phone · Up to date · Last connected 2 hours ago". [open]: Settings',
 * each row opens the member's page (where Remove is). Nobody: "Not shared with anyone yet".
 */
@Composable
internal fun MemberRows(members: List<SharedMember>, digests: Map<String, String>, open: ((SharedMember) -> Unit)? = null) {
    if (members.isEmpty()) {
        Text(NOT_SHARED_YET, Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    members.forEach { m ->
        ListItem(
            headlineContent = { Text(m.name) },
            supportingContent = { Text(memberLine(m, digests[m.id] ?: "", ::ago)) },
            modifier = (if (open != null) Modifier.clickable { open(m) } else Modifier).padding(horizontal = 8.dp),
        )
    }
}

/** Show share code: the share QR, then "Share with <name>?" for a new phone (Controller.startShareHost). */
@Composable
internal fun ShowShareCode(a: Actions) {
    ListItem(
        headlineContent = { Text("Show share code", color = MaterialTheme.colorScheme.primary) },
        leadingContent = { Icon(Icons.QrScan, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        modifier = Modifier.clickable(role = Role.Button) { a.startShare() }.padding(horizontal = 8.dp),
    )
}

@Composable
internal fun SectionHeader(text: String) {
    Text(text, Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

/** Confirm by typing DELETE. */
@Composable
fun DeleteVaultDialog(twoDevices: Boolean, onDismiss: () -> Unit, onDelete: () -> Unit) {
    var typed by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete vault") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(if (twoDevices) "Your other device keeps the vault." else "Your other two devices keep the vault.")
                OutlinedTextField(
                    value = typed, onValueChange = { typed = it },
                    label = { Text("Type DELETE") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDelete, enabled = typed == "DELETE",
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Delete vault") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Fill found nothing for the site: nothing is filled. */
@Composable
fun NoneFoundDialog(onDone: () -> Unit, title: String = "None found") {
    VultiTheme {
        AlertDialog(
            onDismissRequest = onDone,
            title = { Text(title) },
            confirmButton = { TextButton(onClick = onDone) { Text("Done") } },
        )
    }
}
