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
import com.vulti.engine.say
import com.vulti.engine.trn
import com.vulti.engine.tr

// ---------------------------------------------------------------- settings

/**
 * AutoFill: whether Vulti is the autofill service, with a tap to Android's
 * own page for it, and then each installed browser that has its own switch
 * for other services, with a tap to that switch.
 */
@Composable
private fun AutofillRows() {
    val context = LocalContext.current
    var on by remember { mutableStateOf(autofillIsVulti(context)) }
    var browsers by remember { mutableStateOf(emptyList<BrowserAutofill>()) }
    // Back from one of those pages: read them again.
    var resumes by remember { mutableStateOf(0) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val o = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) { on = autofillIsVulti(context); resumes++ }
        }
        owner.lifecycle.addObserver(o)
        onDispose { owner.lifecycle.removeObserver(o) }
    }
    // Asking a browser may start it: not on the main thread.
    androidx.compose.runtime.LaunchedEffect(resumes) {
        browsers = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { BrowserAutofill.installed(context) }
    }
    ListItem(
        headlineContent = { Text(tr("Browsers and apps"), color = MaterialTheme.colorScheme.primary) },
        supportingContent = { Text(if (on) tr("On") else tr("Tap to choose Vulti as the autofill service.")) },
        trailingContent = { HelpButton(HelpTopic.Autofill) },
        modifier = Modifier.clickable(role = Role.Button) { openAutofillSettings(context, on) }.padding(horizontal = 8.dp),
    )
    if (on) browsers.forEach { b ->
        ListItem(
            headlineContent = { Text(b.name, color = MaterialTheme.colorScheme.primary) },
            supportingContent = { Text(if (b.on == true) tr("On") else tr("Tap, then choose Autofill using another service.")) },
            modifier = Modifier.clickable(role = Role.Button) { openPage(context, BrowserAutofill.page(b.packageName)) }.padding(horizontal = 8.dp),
        )
    }
}

/**
 * A Chromium browser's own "Autofill using another service" switch, without
 * which Vulti is not asked there. [on]: null when the browser does not say.
 */
private class BrowserAutofill(val packageName: String, val name: String, val on: Boolean?) {
    companion object {
        /** The browser's page with the switch (developer.android.com, "Autofill in Chrome"). */
        fun page(packageName: String): android.content.Intent =
            android.content.Intent(android.content.Intent.ACTION_APPLICATION_PREFERENCES)
                .addCategory(android.content.Intent.CATEGORY_DEFAULT)
                .addCategory(android.content.Intent.CATEGORY_APP_BROWSER)
                .addCategory(android.content.Intent.CATEGORY_PREFERENCE)
                .setPackage(packageName)

        /** The browsers Fill serves that are installed and have that page (not Firefox: it has no switch). */
        fun installed(context: android.content.Context): List<BrowserAutofill> {
            val pm = context.packageManager
            return com.vulti.app.PasskeyOrigins.browsers.mapNotNull { p ->
                val found = pm.resolveActivity(page(p), 0) ?: return@mapNotNull null
                BrowserAutofill(p, found.activityInfo.applicationInfo.loadLabel(pm).toString(), state(context, p))
            }.sortedBy { it.name.lowercase() }
        }

        private fun state(context: android.content.Context, packageName: String): Boolean? = try {
            context.contentResolver.query(
                android.net.Uri.parse("content://$packageName.AutofillThirdPartyModeContentProvider/autofill_third_party_mode"),
                arrayOf("autofill_third_party_state"), null, null, null,
            )?.use { c -> if (c.moveToFirst()) c.getInt(c.getColumnIndexOrThrow("autofill_third_party_state")) != 0 else null }
        } catch (e: Exception) { null }
    }
}

/**
 * Not chosen yet: Android's picker. Already chosen: that picker closes at
 * once, so the page with the passwords services (Android 14), else Settings.
 */
private fun openAutofillSettings(context: android.content.Context, on: Boolean) {
    val uri = android.net.Uri.parse("package:${context.packageName}")
    val page = when {
        !on -> android.content.Intent(android.provider.Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE, uri)
        android.os.Build.VERSION.SDK_INT >= 34 -> android.content.Intent(android.provider.Settings.ACTION_CREDENTIAL_PROVIDER, uri)
        else -> null
    }
    if (page == null || !openPage(context, page)) openPage(context, android.content.Intent(android.provider.Settings.ACTION_SETTINGS))
}

private fun openPage(context: android.content.Context, page: android.content.Intent): Boolean =
    try { context.startActivity(page); true }
    catch (e: android.content.ActivityNotFoundException) { false }
    catch (e: SecurityException) { false }

private fun autofillIsVulti(context: android.content.Context): Boolean =
    context.getSystemService(android.view.autofill.AutofillManager::class.java)?.hasEnabledAutofillServices() == true

@Composable
internal fun SettingsScreen(state: UiState, a: Actions) {
    var deleting by remember { mutableStateOf(state.openDialog == "delete-vault") }
    var removing by remember { mutableStateOf(state.watches.firstOrNull().takeIf { state.openDialog == "remove-watch" }) }
    Scaffold(topBar = { TopAppBar(title = { Text(tr("Settings")) }, navigationIcon = { BackArrow(a) }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            // On this phone only, not in the vault: the daily reminder about locked saves not synced yet.
            ListItem(
                headlineContent = { Text(tr("Remind me about unsynced passwords")) },
                trailingContent = { Switch(checked = state.remindUnsynced, onCheckedChange = null) },
                modifier = Modifier.selectable(selected = state.remindUnsynced, role = Role.Switch) { a.setRemindUnsynced(!state.remindUnsynced) }.padding(horizontal = 8.dp),
            )
            SectionHeader(tr("AutoFill"))
            AutofillRows()
            BreachCheckRow(state.breachCheck, a)
            DecoySection(state, a)
            SectionHeader(tr("Sharing"))
            SharingRow(state, a)
            // On this phone only, and only in a build with iroh (APP-PROTOCOL.md "Over iroh").
            state.irohTrial?.let { on ->
                SectionHeader(tr("On trial"))
                ListItem(
                    headlineContent = { Text(tr("Use iroh as well as tailcat")) },
                    trailingContent = { Switch(checked = on, onCheckedChange = null) },
                    modifier = Modifier.selectable(selected = on, role = Role.Switch) { a.setIrohTrial(!on) }.padding(horizontal = 8.dp),
                )
                Text((state.irohLines + tr("Between networks, Vulti tries both and uses the first to connect. Close and open Vulti after changing this.")).joinToString("\n"),
                    Modifier.padding(horizontal = 24.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            SectionHeader(tr("This vault"))
            ListItem(
                headlineContent = { Text(tr("Name")) },
                supportingContent = { Text(state.vaultName ?: "", style = MaterialTheme.typography.bodyLarge) },
                // One device: a rename needs a second device to agree (Add device first).
                trailingContent = { TextButton(onClick = { a.openRenameVault() }) { Text(tr("Edit")) } },
                modifier = Modifier.padding(horizontal = 8.dp),
            )
            // This vault's colour on this phone: shows at once, here only.
            ListItem(
                headlineContent = { Text(tr("Colour")) },
                supportingContent = { ColourSwatches(state.homes.colour, state.homes.other, Modifier.padding(top = 8.dp)) { a.setColour(it) } },
                modifier = Modifier.padding(horizontal = 8.dp),
            )
            // Each device, and when it last synced (recorded in the vault).
            state.devices.forEach { d ->
                ListItem(
                    headlineContent = { Text(d.name) },
                    trailingContent = {
                        Text(when {
                            d.isThis -> tr("This device")
                            d.syncedAtMs == null -> tr("Not synced yet")
                            else -> tr("Synced {0}", ago(d.syncedAtMs))
                        }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    },
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                state.lostDevices.firstOrNull { it.id == d.id }?.let { LostDeviceCard(it, a) }
            }
            // The watch that helps unlock: with the devices, though it holds no vault.
            state.watches.forEach { w ->
                ListItem(
                    leadingContent = { Icon(Icons.Watch, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                    headlineContent = { Text(w.name) },
                    supportingContent = { Text(w.detail) },
                    trailingContent = {
                        androidx.compose.foundation.layout.Row {
                            if (w.leftOut && state.canAddWatch) TextButton(onClick = { a.addWatch() }) { Text(tr("Add again")) }
                            TextButton(onClick = { removing = w }) { Text(tr("Remove")) }
                        }
                    },
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
            ListItem(
                headlineContent = { Text(tr("Key storage")) },
                trailingContent = { Text(state.keyStorage ?: "", style = MaterialTheme.typography.bodyLarge) },
                modifier = Modifier.padding(horizontal = 8.dp),
            )
            ListItem(
                headlineContent = { Text(tr("Activity")) },
                supportingContent = { Text(tr("Unlocks, Gets and changes, on each device")) },
                modifier = Modifier.clickable { a.openActivity() }.padding(horizontal = 8.dp),
            )
            ListItem(
                headlineContent = { Text(tr("Add device"), color = MaterialTheme.colorScheme.primary) },
                supportingContent = { Text(if (state.oneDevice) tr("Adds a second device. Needs only the new one. Your code and key stop working.")
                    else if (state.twoDevices) tr("Adds a third device. Needs your other device and the new one. Your emergency key stops working.")
                    else tr("Replaces a lost device. Needs your other device and the new one. The lost device can no longer unlock the vault.")) },
                trailingContent = { HelpButton(HelpTopic.NewDevice) },
                modifier = Modifier.clickable(role = Role.Button) { a.askAddDevice() }.padding(horizontal = 8.dp),
            )
            ListItem(
                headlineContent = { Text(tr("Backup and export")) },
                supportingContent = { Text(tr("Encrypted backup, CSV, emergency key")) },
                modifier = Modifier.clickable { a.openBackup() }.padding(horizontal = 8.dp),
            )
            Spacer(Modifier.height(32.dp))
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Button(
                    onClick = { deleting = true },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                    modifier = Modifier.heightIn(min = 48.dp).widthIn(min = 200.dp),
                ) { Text(tr("Delete vault")) }
                Hint(deleteLine(state.twoDevices, state.oneDevice, state.homes.two, state.sharedHere), Modifier.padding(top = 12.dp))
            }
            AboutSection(a)
        }
    }
    removing?.let { w ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(tr("Remove {0}?", w.name)) },
            text = { Text(when {
                w.dead -> tr("It already can't help unlock.")
                state.oneDevice -> tr("Your code and spare key stop working too. You make new ones now.")
                state.twoDevices -> tr("Your emergency key stops working too. You make a new one now, with both devices.")
                else -> tr("Your emergency key stops working too. You make a new one now, with all three devices.")
            }) },
            confirmButton = { TextButton(onClick = { removing = null; a.removeWatch(w) }) { Text(tr("Remove"), color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(tr("Cancel")) } },
        )
    }
    if (deleting) DeleteVaultDialog(deleteLine(state.twoDevices, state.oneDevice, state.homes.two, state.sharedHere), onDismiss = { deleting = false }, onDelete = { deleting = false; a.deleteVault() })
}

/** Settings, Backup and export (APP-UI.md "Settings"): the encrypted backup, restore, the CSV, and the emergency key. */
@Composable
internal fun BackupScreen(state: UiState, a: Actions) {
    Scaffold(topBar = { TopAppBar(title = { Text(tr("Backup and export")) }, navigationIcon = { BackArrow(a) }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            ExportSection(state, a)
            // One device: when the last backup was saved (the list asks again after a change and 7 days).
            // With automatic backup the time too: it says the change just made is in it.
            if (state.oneDevice) Text(state.lastBackupAt?.let { at ->
                tr("Last backup {0}", android.text.format.DateUtils.formatDateTime(androidx.compose.ui.platform.LocalContext.current, at * 1000,
                    android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_ABBREV_MONTH or
                        (if (state.autoBackup) android.text.format.DateUtils.FORMAT_SHOW_TIME else 0)))
            } ?: tr("No backup yet"), Modifier.padding(horizontal = 24.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)
            // One device: the backup written to a folder after every change, so a lost device does not lose the vault.
            if (state.oneDevice) {
                if (!state.autoBackup) ListItem(
                    headlineContent = { Text(tr("Back up automatically…"), color = MaterialTheme.colorScheme.primary) },
                    modifier = Modifier.clickable(role = Role.Button) { a.chooseAutoBackup() }.padding(horizontal = 8.dp),
                ) else {
                    Text(tr("Backs up to “{0}” after every change, replacing the last backup.", state.autoBackupFolder ?: tr("the chosen folder")),
                        Modifier.padding(horizontal = 24.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)
                    if (state.autoBackupFailed) Text(tr("Automatic backup failed. Choose the folder again."),
                        Modifier.padding(horizontal = 24.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    ListItem(
                        headlineContent = { Text(tr("Change backup folder…"), color = MaterialTheme.colorScheme.primary) },
                        modifier = Modifier.clickable(role = Role.Button) { a.chooseAutoBackup() }.padding(horizontal = 8.dp),
                    )
                    ListItem(
                        headlineContent = { Text(tr("Stop automatic backup"), color = MaterialTheme.colorScheme.primary) },
                        modifier = Modifier.clickable(role = Role.Button) { a.stopAutoBackup() }.padding(horizontal = 8.dp),
                    )
                }
            }
            // One device: its code and key are made at setup, and made anew with Make a new code and key.
            if (!state.oneDevice) ListItem(
                headlineContent = { Text(tr("Export emergency key"), color = MaterialTheme.colorScheme.primary) },
                supportingContent = { Text(if (state.twoDevices) tr("For when one of your devices is lost. Needs both devices.")
                    else tr("For when two of your devices are lost. Needs all three devices.")) },
                modifier = Modifier.clickable(role = Role.Button) { a.openExportKey() }.padding(horizontal = 8.dp),
            ) else ListItem(
                headlineContent = { Text(tr("Make a new code and key"), color = MaterialTheme.colorScheme.primary) },
                supportingContent = { Text(tr("For when the code or key is lost. Both are replaced.")) },
                modifier = Modifier.clickable(role = Role.Button) { a.makeNewKeys() }.padding(horizontal = 8.dp),
            )
        }
    }
}

/** Settings, Activity (APP-UI.md "Activity"): what happened with the vault on each device, newest first. */
@Composable
internal fun ActivityScreen(state: UiState, a: Actions) {
    Scaffold(topBar = { TopAppBar(title = { Text(tr("Activity")) }, navigationIcon = { BackArrow(a) }) }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (state.activity.isEmpty()) item {
                ListItem(headlineContent = { Text(tr("Nothing yet"), color = MaterialTheme.colorScheme.onSurfaceVariant) },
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
                Text(tr("The last {0} events. Something you did not do here may mean someone else has one of your devices.", activityMaxShown()),
                    Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Settings, Decoy (APP-UI.md "Decoy vault"): the same in the decoy vault, on its own record. */
@Composable
private fun DecoySection(state: UiState, a: Actions) {
    SectionHeader(tr("Decoy"))
    ListItem(
        headlineContent = { Text(tr("Use retired logins as decoy")) },
        supportingContent = { Text(tr("The decoy vault also shows every retired login.")) },
        trailingContent = { Switch(checked = state.decoyRetired, onCheckedChange = null) },
        modifier = Modifier.selectable(selected = state.decoyRetired, role = Role.Switch) { a.setDecoyRetired(!state.decoyRetired) }.padding(horizontal = 8.dp),
    )
}

/** Under the Settings row's title: "Off" while nobody is shared with, else "2 people · 41 shared". */
internal fun sharingLine(people: Int, shared: Int): String =
    if (people == 0) tr("Off") else trn(people, "{0} people · {1} shared", shared)

/** Settings, Sharing: one row that opens the Sharing pane (APP-UI.md "Sharing"). The same in the decoy vault. */
@Composable
private fun SharingRow(state: UiState, a: Actions) {
    ListItem(
        headlineContent = { Text(tr("Sharing")) },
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
    Scaffold(topBar = { TopAppBar(title = { Text(tr("Sharing")) }, navigationIcon = { BackArrow(a) }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            ShowShareCode(a)
            SectionHeader(tr("Shared with"))
            MemberRows(state.members, state.memberDigests, open = { a.openSharingMember(it.id) })
            SectionHeader(if (state.members.any { it.own }) tr("What they get by default") else tr("What they get"))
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
        headlineContent = { Text(tr("Everything")) },
        trailingContent = { Switch(checked = view.everything, onCheckedChange = null, enabled = !locked) },
        modifier = Modifier.selectable(selected = view.everything, enabled = !locked, role = Role.Switch) { everything(!view.everything) }.padding(horizontal = 8.dp),
    )
    view.rows.forEach { row ->
        ListItem(
            headlineContent = { Text(say(row.plural)) },
            supportingContent = { Text(row.line) },
            trailingContent = {
                Switch(checked = row.on, onCheckedChange = { kind(row.kind, it) }, enabled = !locked,
                    modifier = Modifier.semantics { contentDescription = tr("Share all {0}", say(row.plural)) })
            },
            modifier = Modifier.clickable { open(row.kind) }.padding(horizontal = 8.dp),
        )
    }
    // No switch for one-time codes: a code shows only with two of your own devices (SPEC.md 6.23).
    for (line in listOf(
        tr("Cards go without their CVV and PIN, and SSH keys without the private key. One-time codes stay with you. Photos on a card or ID are not shared."),
        tr("They can look up, update and add to logins and notes, and only look at the rest. They can't unlock or see anything else."))) {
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
    Scaffold(topBar = { TopAppBar(title = { Text(m?.name ?: tr("Sharing")) }, navigationIcon = { BackArrow(a) }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            if (m == null) {
                Text(tr("No longer shared with"), Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                return@Column
            }
            ListItem(
                headlineContent = { Text(tr("Same as everyone else")) },
                supportingContent = { Text(if (m.own) tr("Off: {0} gets only what you choose here", m.name) else tr("{0} gets what Sharing chooses by default", m.name)) },
                trailingContent = { Switch(checked = !m.own, onCheckedChange = null) },
                modifier = Modifier.selectable(selected = !m.own, role = Role.Switch) { a.setOwnChoice(member, m.own) }.padding(horizontal = 8.dp),
            )
            Text(memberLine(m, state.memberDigests[m.id] ?: "", ::ago), Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            // On the default: what it gets now, greyed out.
            val view = state.memberSharing
            if (view != null) {
                SectionHeader(tr("What {0} gets", m.name))
                ShareChoice(view, everything = { a.setMemberShareKind(member, null, it) }, kind = { k, on -> a.setMemberShareKind(member, k, on) },
                    open = { a.openMemberKind(member, it) }, locked = !m.own)
            }
            // A bot only (SPEC.md 6.33): Ask first or Always available, and its grants.
            if (m.agent) BotLoginsSection(m, state, a)
            ListItem(
                headlineContent = { Text(tr("Remove"), color = MaterialTheme.colorScheme.error) },
                modifier = Modifier.clickable(role = Role.Button) { removing = true }.padding(horizontal = 8.dp).padding(top = 16.dp),
            )
        }
    }
    if (removing && m != null) {
        AlertDialog(
            onDismissRequest = { removing = false },
            title = { Text(tr("Stop sharing with {0}?", m.name)) },
            text = { Text(tr("Their device deletes what you shared next time it connects to an unlocked device of yours. Anything they copied or saved stays, files too, so change those passwords if it matters.")) },
            confirmButton = {
                TextButton(onClick = { removing = false; a.removeMember(m.id); a.back() },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(tr("Remove")) }
            },
            dismissButton = { TextButton(onClick = { removing = false }) { Text(tr("Cancel")) } },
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
    val plural = row?.plural?.let(::say) ?: ""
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
                Text(tr("None yet"), Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (whole && !locked) item {
                Text(tr("Turn off {0} to choose one by one", plural), Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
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
internal fun ago(ms: Long): String = if (System.currentTimeMillis() - ms < 60_000) tr("just now") else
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
        headlineContent = { Text(tr("Show share code"), color = MaterialTheme.colorScheme.primary) },
        leadingContent = { Icon(Icons.QrScan, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        modifier = Modifier.clickable(role = Role.Button) { a.startShare() }.padding(horizontal = 8.dp),
    )
}

@Composable
internal fun SectionHeader(text: String) {
    Text(text, Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

/** Under Delete vault, and in its dialog: what is left once it is gone from here. */
internal fun deleteLine(twoDevices: Boolean, oneDevice: Boolean, otherVault: Boolean = false, sharedHere: Boolean = false): String = when {
    oneDevice -> tr("This is the vault's only device. Only a backup and the code and the key bring it back.")
    twoDevices -> tr("Your other device keeps the vault.")
    else -> tr("Your other two devices keep the vault.")
    // Two vaults on this phone: the other one is not touched.
    // Logins shared with this phone are kept beside the vault, and go with it.
} + (if (sharedHere) " ${com.vulti.engine.SHARED_GO_TOO}" else "") + if (otherVault) " $OTHER_VAULT_STAYS" else ""

/** Confirm by typing DELETE. */
@Composable
fun DeleteVaultDialog(line: String, onDismiss: () -> Unit, onDelete: () -> Unit) {
    var typed by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Delete vault")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(line)
                OutlinedTextField(
                    value = typed, onValueChange = { typed = it },
                    label = { Text(tr("Type DELETE")) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDelete, enabled = typed == "DELETE",
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(tr("Delete vault")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}

/**
 * Fill found nothing for the site: the user may look for a login saved
 * under another site (Get, its own check) and pick it; the site then joins
 * that login's alternate sites (SPEC.md 6.32).
 */
@Composable
fun FillSearchDialog(site: String, found: List<uniffi.vulti_ffi.FoundLogin>?, busy: Boolean, problem: String?,
                     onGet: (String) -> Unit, onPick: (uniffi.vulti_ffi.FoundLogin) -> Unit, onDone: () -> Unit,
                     title: String = tr("None found for {0}", site),
                     intro: String = tr("Saved under another site? Look for it; the one you pick is filled here, and {0} is added to it as an alternate site.", site),
                     first: String = "") {
    var typed by remember { mutableStateOf(first) }
    VultiTheme {
        AlertDialog(
            onDismissRequest = onDone,
            title = { Text(title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(intro, style = MaterialTheme.typography.bodyMedium)
                    OutlinedTextField(value = typed, onValueChange = { typed = it }, singleLine = true,
                        label = { Text(tr("Site or name, e.g. northbank")) },
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                        modifier = Modifier.fillMaxWidth())
                    if (problem != null) Text(problem, color = MaterialTheme.colorScheme.error)
                    if (found != null && found.isEmpty() && !busy) Text(tr("None found. Try the site's name, e.g. northbank."))
                    if (!found.isNullOrEmpty()) LazyColumn(Modifier.heightIn(max = 240.dp)) {
                        items(found) { f ->
                            ListItem(
                                headlineContent = { Text(f.username.ifEmpty { tr("(no username)") }) },
                                supportingContent = { Text(f.site) },
                                modifier = Modifier.clickable { onPick(f) })
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { onGet(typed) }, enabled = typed.isNotBlank() && !busy) { Text(tr("Get")) } },
            dismissButton = { TextButton(onClick = onDone) { Text(tr("Cancel")) } },
        )
    }
}

/**
 * Fill on a code field, and the login's code needs two devices (SPEC.md
 * 6.23): its piece went to the vault's other devices with the ask to send
 * the code back. [picked] null: several logins, one is picked first.
 * [state]: "asking", "declined" or "ended".
 */
@Composable
fun CodeBackDialog(site: String, logins: List<uniffi.vulti_ffi.Credential>, picked: uniffi.vulti_ffi.Credential?, state: String,
                   onPick: (uniffi.vulti_ffi.Credential) -> Unit, onDone: () -> Unit) {
    VultiTheme {
        AlertDialog(
            onDismissRequest = onDone,
            title = { Text(if (picked == null) tr("2FA code for {0}", site) else tr("Send the code from your other device")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (picked == null) LazyColumn(Modifier.heightIn(max = 240.dp)) {
                        items(logins) { c ->
                            ListItem(headlineContent = { Text(c.username.ifEmpty { tr("(no username)") }) }, modifier = Modifier.clickable { onPick(c) })
                        }
                    } else {
                        Text(if (picked.username.isEmpty()) site else "$site · ${picked.username}", style = MaterialTheme.typography.bodyMedium)
                        when (state) {
                            "declined" -> Text(tr("Declined on your other device."))
                            "ended" -> Text(tr("No code came. Open Vulti on your other device, press Show code there and type it in."))
                            else -> {
                                Text(tr("On your other device, press Share."))
                                Text(tr("The code is filled in here."))
                                Text(tr("Waiting for the code…"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = onDone) { Text(if (picked != null && state != "asking") tr("OK") else tr("Cancel")) } },
        )
    }
}

/** Nothing to fill (no card, or too many tries): nothing is filled. */
@Composable
fun NoneFoundDialog(onDone: () -> Unit, title: String = tr("None found")) {
    VultiTheme {
        AlertDialog(
            onDismissRequest = onDone,
            title = { Text(title) },
            confirmButton = { TextButton(onClick = onDone) { Text(tr("Done")) } },
        )
    }
}
