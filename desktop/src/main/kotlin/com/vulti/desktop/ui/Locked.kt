// The locked side: the home (Get, Add, Unlock, Scan, sharing), the vault
// name, "No vault on this computer", Scan, the codes, and the status screens
// of a flow (docs/APP-UI.md "Locked home", "Vault name", "Unlock", "Sharing").
package com.vulti.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.runtime.collectAsState
import com.vulti.desktop.core.PICTURE_KEY_HINT
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.Help
import com.vulti.desktop.core.LEAVE_CONFIRM
import com.vulti.desktop.core.NAMES_DIFFER
import com.vulti.desktop.core.NEW_NAME_WARNING
import com.vulti.desktop.core.Screen
import com.vulti.desktop.core.SharedFolder
import com.vulti.desktop.core.UiState
import com.vulti.desktop.core.sharedFileWaiting
import com.vulti.engine.UnsyncedChange
import com.vulti.engine.fullSite
import com.vulti.engine.newsLabel
import com.vulti.engine.unsyncedLabel
import com.vulti.engine.isBareName
import uniffi.vulti_ffi.FoundLogin
import com.vulti.engine.tr
import com.vulti.engine.trn
import com.vulti.engine.say

// ------------------------------------------------------------- locked home

/**
 * The top of the home: the logo, the name and what Vulti is for, with How Vulti works beside it.
 * Got it on that help: its (?) is gone, and so is the line beside it.
 */
@Composable
private fun Brand(a: DesktopActions) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        VultiMark(Modifier.size(64.dp))
        Text("VULTI", style = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.Bold, letterSpacing = 4.sp),
            color = MaterialTheme.colorScheme.onSurface)
        if (!HelpDone.isDone(Help.INTRO)) Row(verticalAlignment = Alignment.CenterVertically) {
            Hint(tr("A private vault for passwords, files and 2FA codes"), Modifier.weight(1f, fill = false))
            HelpButton(Help.INTRO, a)
        }
    }
}

/**
 * Get and Add belong to the main vault (`hasMain`); without one the home
 * is just the Unlock part. [Screen.Home.found] / [Screen.Home.notFound]
 * belong to the site they were asked for: once the field says something
 * else they step aside, and a click on empty space clears both.
 */
@Composable
fun LockedHome(s: Screen.Home, state: UiState, a: DesktopActions) {
    val asked = s.found?.site ?: s.notFound ?: ""
    var site by remember(s) { mutableStateOf(asked) }
    val focus = LocalFocusManager.current
    val current = site.trim().equals(asked, ignoreCase = true)
    val showingResult = current && (s.found != null || s.notFound != null)
    val get = { if (site.isNotBlank() && !showingResult) { focus.clearFocus(); a.get(site) } }
    // Get held searches what the decoy vault shows (docs/APP-UI.md "Locked home"), so a Get
    // someone watches answers as the decoy will. The click its release makes is not a Get too.
    val getPress = remember { MutableInteractionSource() }
    val holdMs = androidx.compose.ui.platform.LocalViewConfiguration.current.longPressTimeoutMillis
    var held by remember { mutableStateOf(false) }
    val getHeld by androidx.compose.runtime.rememberUpdatedState {
        if (site.isNotBlank() && !showingResult) { focus.clearFocus(); a.get(site, decoy = true) }
    }
    LaunchedEffect(getPress) {
        var hold: kotlinx.coroutines.Job? = null
        getPress.interactions.collect { i ->
            when (i) {
                is androidx.compose.foundation.interaction.PressInteraction.Press -> {
                    held = false
                    hold = launch { kotlinx.coroutines.delay(holdMs); held = true; getHeld() }
                }
                else -> hold?.cancel()
            }
        }
    }
    val getClicked = { if (held) held = false else get() }
    // Get in use (something typed or a result showing; not focus, which the field can hold from
    // launch): everything but the field and Get steps aside.
    val usingGet = site.isNotEmpty() || showingResult
    Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, indication = null) {
        focus.clearFocus()
        if (showingResult) site = ""
    }) {
        // A faint gold grid behind everything (as on Apple), edge to edge. It
        // fades out while Get is in use: something typed or a result showing
        // (not focus: the field can hold it from launch).
        val gridAlpha by animateFloatAsState(if (usingGet) 0f else 1f, tween(250))
        if (gridAlpha > 0f) Lattice(Modifier.fillMaxSize().graphicsLayer { alpha = gridAlpha }.testTag("lattice"))
        // Found cards scroll on their own under the field, so the page itself does not scroll then.
        val scrollingFound = showingResult && s.found != null && state.keyProblem == null && state.hasMain
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
            Column(
                Modifier.weight(1f).fillMaxWidth().then(if (scrollingFound) Modifier else Modifier.verticalScroll(rememberScrollState()))
                    .padding(top = if (showingResult) 40.dp else 36.dp, bottom = if (scrollingFound) 0.dp else 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                androidx.compose.animation.AnimatedVisibility(!usingGet,
                    enter = androidx.compose.animation.fadeIn(tween(300)) + androidx.compose.animation.expandVertically(tween(300)),
                    exit = androidx.compose.animation.fadeOut(tween(200)) + androidx.compose.animation.shrinkVertically(tween(300))) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) { Brand(a); Spacer(Modifier.height(28.dp)) }
                }
                val problem = state.keyProblem
                when {
                    // This computer cannot keep a device key: say why, in place of Get.
                    problem != null -> Box(Modifier.widthIn(max = 480.dp)) { Warning(problem) }
                    state.hasMain -> {
                        GetRow(site, { site = it }, get, getClicked, getPress, showingResult, usingGet, a, state.getting, state.hasOwnVault)
                    }
                }
                state.userCheckProblem?.let { Box(Modifier.widthIn(max = 480.dp).padding(top = 8.dp)) { Warning(it) } }
                if (problem == null && state.hasMain) {
                    if (showingResult && s.found != null) {
                        // The rest of the height under the field; a click between cards is not a click on empty space.
                        Column(Modifier.weight(1f, fill = false).widthIn(max = 480.dp).verticalScroll(rememberScrollState())
                            .clickable(remember { MutableInteractionSource() }, indication = null) {}
                            .padding(bottom = 16.dp).testTag("found"),
                            verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            // One login: its card. Several: their usernames, each opening its card.
                            val logins = s.found.logins
                            var picked by remember(s.found) { mutableStateOf<Int?>(null) }
                            val one = logins.singleOrNull() ?: picked?.let { logins.getOrNull(it) }
                            if (one != null) {
                                if (logins.size > 1) {
                                    Row(Modifier.clip(RoundedCornerShape(10.dp)).clickable { picked = null }.padding(vertical = 4.dp, horizontal = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.ChevronLeft, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                        Text(trn(logins.size, "{0} logins"), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                                    }
                                }
                                val file = one.file
                                val ref = one.fileRef
                                when {
                                    one.shared && ref != null -> SharedFileCard(one, ref, state.sharedBy ?: "", a)
                                    file != null -> FileCard(one.site, file) { a.startUnlock() }
                                    else -> LoginCard(one, a)
                                }
                            } else {
                                FoundList(logins) { picked = it }
                            }
                            // Only shared logins here: who shared them, and Leave, under what Get found.
                            if (!state.hasOwnVault) SharedByLeave(state, a, Modifier.align(Alignment.CenterHorizontally))
                        }
                    }
                    if (showingResult && s.notFound != null) {
                        // Room under the field, two quiet lines, then Add as a word (like Unlock).
                        Column(Modifier.padding(top = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(tr("None found"), style = MaterialTheme.typography.titleMedium)
                            if (isBareName(s.notFound)) Hint(tr("Try the full site, e.g. {0}", fullSite(s.notFound)), Modifier.padding(top = 4.dp))
                            Word(tr("Add"), { a.openAddLocked(s.notFound) }, Modifier.padding(top = 10.dp), icon = Icons.Add)
                            // Only shared logins here: who shared them, and Leave.
                            if (!state.hasOwnVault) SharedByLeave(state, a, Modifier.padding(top = 16.dp))
                        }
                    }
                }
            }
            androidx.compose.animation.AnimatedVisibility(!usingGet,
                enter = androidx.compose.animation.fadeIn(tween(250)) + androidx.compose.animation.slideInVertically(tween(250)) { it / 4 },
                exit = androidx.compose.animation.fadeOut(tween(200)) + androidx.compose.animation.slideOutVertically(tween(200)) { it / 4 }) {
                Column(Modifier.fillMaxWidth().padding(bottom = 24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    s.note?.let { Hint(it) }
                    ShareLines(state, a)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Word(tr("Unlock"), { a.startUnlock() })
                        Word(tr("Scan"), { a.startScan() }, icon = Icons.QrScan)
                    }
                    // Got it on the unlocking help: its (?) is gone, and so is the line beside it.
                    if (!HelpDone.isDone(Help.UNLOCKING)) Row(verticalAlignment = Alignment.CenterVertically) {
                        Hint(if (state.mainOneDevice) tr("Needs your key") else tr("Needs one of your other devices"))
                        HelpButton(Help.UNLOCKING, a)
                    }
                }
            }
        }
        // The version and build, tiny at the foot; it steps aside with the buttons.
        if (!usingGet) Text(appVersion, Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp).testTag("version")
            .semantics { contentDescription = tr("Version {0}", appVersion) },
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f))
        // The Inbox tray, top right: its number is what waits inside (saved here, changed there).
        if (state.hasMain && state.keyProblem == null && !usingGet) {
            InboxButton(state.unsynced + state.news.coerceAtLeast(0), a, Modifier.align(Alignment.TopEnd).padding(8.dp))
        }
    }
}

// -------------------------------------------------------- unsynced changes

/** The tray at the top right of the locked home and of the list; the number is what waits inside. */
@Composable
fun InboxButton(count: Int, a: DesktopActions, modifier: Modifier = Modifier) {
    IconButton(onClick = { a.openInbox() }, modifier = modifier.testTag("inbox")) {
        androidx.compose.material3.BadgedBox(badge = {
            if (count > 0) androidx.compose.material3.Badge { Text(if (count > 99) "99+" else "$count") }
        }) {
            Icon(Icons.Inbox, contentDescription = if (count > 0) tr("Inbox, {0} waiting", count) else tr("Inbox"))
        }
    }
}

/**
 * The Inbox (docs/APP-UI.md "Inbox"): the logins used on the other devices,
 * what is not in this computer's vault yet, and which devices are connected.
 */
@Composable
fun InboxScreen(s: Screen.Inbox, state: UiState, a: DesktopActions) {
    val refs = state.inboxRefs
    // A row whose save has reached the vault since the list was opened goes; saves with no row are counted.
    val still = if (refs == null) s.waiting.changes else s.waiting.changes.filter { it.ref.isEmpty() || it.ref in refs }
    val moreWaiting = if (refs == null) s.waiting.more else (refs - s.waiting.changes.map { it.ref }.toSet()).size
    val arrived = s.arrived
    // Everything not in this computer's vault yet, newest first: saves made while locked
    // (here, or held for another device) and what the other devices changed.
    val pending = (still + arrived.changes).sortedByDescending { it.atMs }
    val more = moreWaiting + maxOf(arrived.more, 0)
    // Something for this computer's own vault, not only saves for the owner of shared logins.
    val own = more > 0 || pending.any { !it.shared }
    // Recent Activity shows five until it is expanded.
    var allActivity by remember { mutableStateOf(false) }
    BarPage(title = tr("Inbox"), leading = { BackArrow(a) }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Gutter).padding(bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // ---- the logins used on the other devices, newest first, each with the device ----
            InboxHeading(tr("Recent Activity"))
            if (arrived.used.isEmpty()) InboxNote(tr("No recent activity on your other devices."))
            else {
                UnsyncedGroup(if (allActivity) arrived.used else arrived.used.take(ACTIVITY_SHOWN), emptyList(), quiet = true)
                if (!allActivity && arrived.used.size > ACTIVITY_SHOWN) {
                    Word(tr("Show {0} more", arrived.used.size - ACTIVITY_SHOWN), { allActivity = true })
                }
            }

            // ---- one list, because one thing saves all of it: an unlock with another device ----
            InboxHeading(tr("Pending Items"))
            if (pending.isEmpty() && more == 0) {
                InboxNote(if (s.locked) tr("Nothing pending.") else tr("Nothing pending. Everything is in your vault."))
            } else {
                if (pending.isNotEmpty()) UnsyncedGroup(pending, emptyList())
                if (more > 0) Hint(if (pending.isEmpty()) tr("{0} pending", more) else tr("and {0} more", more))
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    pendingLines(state.mainOneDevice, own,
                        sharedFrom = if (pending.any { it.shared }) state.sharedBy ?: tr("their owner") else null, folder = s.folder).forEach { Hint(it) }
                }
                if (s.locked && own) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Word(tr("Unlock"), { a.startUnlock() })
                        Word(tr("Scan"), { a.startScan() }, icon = Icons.QrScan)
                    }
                } else if (s.locked && !s.folder) Word(tr("Scan"), { a.startScan() }, icon = Icons.QrScan)
            }

            // ---- who a session is open with right now and which way it goes; then the devices this one keeps trying ----
            InboxHeading(tr("Connection"))
            val rows = state.connections.map { Triple(it.name, true, tr("Connected ({0})", routeLabel(it.way))) } +
                state.connectionsWaiting.map { Triple(inboxDeviceName(it), false, inboxSaid(it)) }
            if (rows.isEmpty()) InboxNote(tr("Not connected."))
            else VCard(Modifier.widthIn(max = 520.dp)) {
                rows.forEachIndexed { i, (name, on, text) ->
                    if (i > 0) CardDivider()
                    Row(Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).background(
                            if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, androidx.compose.foundation.shape.CircleShape))
                        Spacer(Modifier.width(12.dp))
                        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        Text(text, Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            val now = LocalEnv.current.now()
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (state.syncedAtMs > 0) Hint(tr("Last synced {0}.", ago(state.syncedAtMs, now)))
                inboxHint(state.connectionsWaiting, state.connections.isNotEmpty())?.let { Hint(it) }
            }
        }
    }
}

private const val ACTIVITY_SHOWN = 5

/**
 * What the Inbox says under its pending list, one short line each. [own]: something for this
 * computer's own vault is listed or counted; [sharedFrom]: saves for the owner of the shared
 * logins are listed; [folder]: an account on a shared computer, which hands those over itself.
 */
fun pendingLines(oneDevice: Boolean, own: Boolean, sharedFrom: String?, folder: Boolean): List<String> = buildList {
    if (own) {
        add(tr("Not in your vault on this computer yet."))
        add(if (oneDevice) tr("Open the vault with your key to save them.") else tr("Unlock with one of your other devices to save them."))
    }
    if (sharedFrom != null) {
        add(tr("Saved for {0}.", sharedFrom))
        add(if (folder) tr("{0} gets them at their next unlock.", sharedFrom)
            else tr("Sent when {0}'s device is unlocked nearby, or scan {1}'s share code.", sharedFrom, sharedFrom))
    }
}

/** A device the Inbox has no name for. */
fun inboxDeviceName(w: com.vulti.engine.Connections.Waiting): String =
    w.name ?: if (w.key >= 1000) tr("Owner's device") else tr("Device {0}", w.key)

/** What became of the last try to reach a device, with when. */
fun inboxSaid(w: com.vulti.engine.Connections.Waiting): String {
    val at = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(w.atMs))
    return when (w.attempt) {
        com.vulti.engine.Connections.Attempt.TRYING -> tr("Connecting…")
        com.vulti.engine.Connections.Attempt.NO_ANSWER -> tr("No answer, {0}", at)
        com.vulti.engine.Connections.Attempt.REFUSED -> tr("Refused, {0}", at)
        com.vulti.engine.Connections.Attempt.FAILED -> tr("Failed, {0}", at)
        com.vulti.engine.Connections.Attempt.ENDED -> tr("Disconnected, {0}", at)
        com.vulti.engine.Connections.Attempt.NO_ADDRESS -> tr("No address yet")
    }
}

/** One line on what to do about the rows that are not connected: the likeliest cause first. */
fun inboxHint(trying: List<com.vulti.engine.Connections.Waiting>, connected: Boolean): String? = when {
    trying.any { it.attempt == com.vulti.engine.Connections.Attempt.NO_ANSWER || it.attempt == com.vulti.engine.Connections.Attempt.ENDED } -> tr("Open Vulti on the other device.")
    trying.any { it.attempt == com.vulti.engine.Connections.Attempt.NO_ADDRESS } -> tr("Unlock with it once, on the same Wi-Fi.")
    trying.any { it.attempt == com.vulti.engine.Connections.Attempt.REFUSED || it.attempt == com.vulti.engine.Connections.Attempt.FAILED } -> tr("Tries again every minute.")
    trying.isEmpty() && !connected -> tr("Open Vulti on both devices.")
    else -> null
}

@Composable
private fun InboxHeading(text: String) {
    Text(text, Modifier.fillMaxWidth().widthIn(max = 520.dp).padding(top = 10.dp), style = MaterialTheme.typography.titleMedium)
}

/** A part with nothing in it: one quiet line in the part's card. */
@Composable
private fun InboxNote(text: String) {
    VCard(Modifier.widthIn(max = 520.dp)) {
        Text(text, Modifier.padding(horizontal = Gutter, vertical = 12.dp), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** [quiet]: already in the vault, on another device: nothing waits, so no amber. */
@Composable
private fun UnsyncedGroup(changes: List<UnsyncedChange>, lines: List<String>, quiet: Boolean = false) {
    val now = LocalEnv.current.now()
    VCard(Modifier.widthIn(max = 520.dp)) {
        changes.forEachIndexed { i, c ->
            if (i > 0) CardDivider()
            Row(Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(c.title ?: tr("Saved change"), style = MaterialTheme.typography.titleSmall, maxLines = 1)
                    if (c.username.isNotEmpty()) {
                        Text(c.username, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                }
                Column(Modifier.padding(start = 12.dp), horizontalAlignment = Alignment.End) {
                    if (c.site != null) {
                        Text(c.what, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = if (quiet) MaterialTheme.colorScheme.onSurfaceVariant else reviewAmber)
                    }
                    // A copy without its note: when it came here, not when it was saved.
                    if (c.atMs > 0) Text(if (c.kind == "carried") tr("Came {0}", ago(c.atMs, now)) else ago(c.atMs, now), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) { lines.forEach { Hint(it) } }
}

/** Get: the biggest field and the filled button, since it is what the home is for. */
@Composable
private fun GetRow(site: String, onSite: (String) -> Unit, get: () -> Unit, getClicked: () -> Unit, getPress: MutableInteractionSource, showingResult: Boolean, usingGet: Boolean, a: DesktopActions,
                   getting: Boolean = false, ownVault: Boolean = true) {
    Row(Modifier.widthIn(max = 520.dp), verticalAlignment = Alignment.CenterVertically) {
        CapsuleField(site, onSite, tr("Site, App or File"), Icons.Search, Modifier.weight(1f), tag = "get", onSubmit = get,
            trailing = if (site.isEmpty()) null else ({ IconButton(onClick = { onSite("") }) { Icon(Icons.Close, contentDescription = tr("Clear")) } }))
        Spacer(Modifier.width(8.dp))
        // Greyed while this site's result is showing: it has already been got.
        Button(onClick = getClicked, enabled = site.isNotBlank() && !showingResult && !getting, interactionSource = getPress, modifier = Modifier.height(56.dp).testTag("getButton")) {
            // A spinner in place of the word while the Get runs.
            Box(contentAlignment = Alignment.Center) {
                Text(tr("Get"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.graphicsLayer { alpha = if (getting) 0f else 1f })
                if (getting) CircularProgressIndicator(Modifier.size(20.dp).testTag("getting"), strokeWidth = 2.5.dp, color = LocalContentColor.current)
            }
        }
        Spacer(Modifier.width(8.dp))
        LockedAddMenu(a, ownVault) { open ->
            FilledTonalButton(onClick = open, modifier = Modifier.height(56.dp).testTag("lockedAdd"),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp)) {
                Icon(Icons.Add, contentDescription = tr("Add"))
            }
        }
        // Kept in place (so the field doesn't widen), faded while Get is in use.
        val helpAlpha by animateFloatAsState(if (usingGet) 0f else 1f, tween(250))
        Box(Modifier.then(if (HelpDone.isDone(Help.LOCKED)) Modifier else Modifier.width(48.dp)).graphicsLayer { alpha = helpAlpha }) {
            if (helpAlpha > 0f) HelpButton(Help.LOCKED, a)
        }
    }
}

/**
 * The locked home's "+": every kind, the likeliest first, each saved while locked into the main
 * vault's inbox. Login opens the locked Add form; Card, ID, Wi-Fi, Secure
 * note and SSH key the item form, locked; File the file picker, then the
 * locked file form. [ownVault]: items and files go to this computer's own
 * vault only, so with only shared logins the menu has Login alone.
 */
@Composable
private fun LockedAddMenu(a: DesktopActions, ownVault: Boolean, button: @Composable (open: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val env = LocalEnv.current
    Box {
        button { open = true }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text(tr("Login")) }, leadingIcon = { Icon(Icons.Key, contentDescription = null) },
                onClick = { open = false; a.openAddLocked("") }, modifier = Modifier.testTag("lockedAdd-login"))
            if (ownVault) {
                val item = { kind: String, preset: Map<String, String> -> open = false; a.openAddItemLocked(kind, preset) }
                ItemAddItems(only = listOf("note", "card"), tag = "lockedAdd", pick = item)
                DropdownMenuItem(text = { Text(tr("File")) }, leadingIcon = { Icon(Icons.File, contentDescription = null) },
                    onClick = { open = false; pickFileToAdd(env, a) }, modifier = Modifier.testTag("lockedAdd-file"))
                ItemAddItems(except = setOf("note", "card"), tag = "lockedAdd", pick = item)
            }
        }
    }
}

/** One Get result: the site, then username and password (masked, reveal), each with Copy; Edit proposes a change. */
@Composable
private fun LoginCard(c: FoundLogin, actions: DesktopActions) {
    // A copy from it counts as a use (docs/APP-UI.md "Locked home"): logins of this computer's own vault.
    val a = if (c.shared) actions else object : DesktopActions by actions {
        override fun copy(text: String, secret: Boolean) { actions.copy(text, secret); actions.usedLogin(c.site, c.username) }
    }
    c.card?.let { PaymentCard(c, it, a); return }
    c.item?.let { FoundItemCard(c, it, a); return }
    VCard(Modifier.clickable(remember { MutableInteractionSource() }, indication = null) {}) {
        // A code saved alone has no username or password; only the code shows.
        val standalone = c.username.isEmpty() && c.password.isEmpty() && c.totp != null
        Row(Modifier.fillMaxWidth().padding(start = Gutter, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(c.site, Modifier.weight(1f, fill = false).padding(top = 8.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            if (c.recent) RecentMark(Modifier.padding(start = 6.dp, top = 8.dp))
            // From the logins someone shared: an Edit goes to them.
            if (c.shared) Box(Modifier.padding(start = 8.dp, top = 8.dp)) { RowLabel(SHARED) }
            Spacer(Modifier.weight(1f))
            if (!standalone) Small(tr("Edit"), { a.editLocked(c) })
        }
        if (!standalone) {
            ValueRow(tr("Username"), c.username, secret = false, a)
            CardDivider()
            ValueRow(tr("Password"), c.password, secret = true, a)
            if (c.notes.isNotEmpty()) {
                CardDivider()
                ValueRow(tr("Notes"), c.notes, secret = false, a)
            }
        }
        c.totp?.let { code ->
            if (!standalone) CardDivider()
            TotpRow(code, a, LocalEnv.current::now)
        }
        // Shared with this computer: the login needs a code only its owner has.
        if (c.ownerCode) {
            CardDivider()
            OwnerCodeAsk(c, actions)
        }
    }
}

/**
 * A payment card Get found (SPEC.md 6.24): its title, then holder, number
 * (masked, with reveal) and expiry with Copy, and its CVV, which shows on
 * another device of the vault.
 */
@Composable
private fun PaymentCard(c: FoundLogin, card: uniffi.vulti_ffi.FoundCard, a: DesktopActions) {
    VCard(Modifier.clickable(remember { MutableInteractionSource() }, indication = null) {}) {
        Row(Modifier.fillMaxWidth().padding(start = Gutter, end = 4.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.CreditCard, contentDescription = null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            Text(c.site, Modifier.padding(start = 8.dp).weight(1f, fill = false), style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary)
            if (c.recent) RecentMark(Modifier.padding(start = 6.dp))
            // A card someone shared with this computer: looked at only, and it came without its CVV.
            if (c.shared) Box(Modifier.padding(start = 8.dp)) { RowLabel(SHARED) }
        }
        if (card.holder.isNotEmpty()) {
            ValueRow(tr("Cardholder"), card.holder, secret = false, a)
            CardDivider()
        }
        ValueRow(tr("Number"), card.number, secret = true, a, shown = spacedCardNumber(card.number))
        if (card.expiry.isNotEmpty()) {
            CardDivider()
            ValueRow(tr("Expiry"), card.expiry, secret = false, a)
        }
        c.totp?.let { cvv ->
            CardDivider()
            TotpRow(cvv, a, LocalEnv.current::now)
        }
    }
}

/**
 * An ID, Wi-Fi network, secure note or SSH key Get found (SPEC.md 6.25):
 * its title, then the fields the quick store keeps, in the form's order,
 * secret ones masked with reveal, each with Copy. A note shows its text.
 * An SSH key shows its public key; the private key needs an unlock.
 */
@Composable
private fun FoundItemCard(c: FoundLogin, item: uniffi.vulti_ffi.FoundItem, a: DesktopActions) {
    val kind = com.vulti.engine.Items.kind(item.kind)
    var qr by remember { mutableStateOf(false) }
    val qrText = remember(item) { if (item.kind == "wifi") uniffi.vulti_ffi.wifiQr(uniffi.vulti_ffi.Item(item.kind, c.site, item.fields)) else null }
    VCard(Modifier.clickable(remember { MutableInteractionSource() }, indication = null) {}) {
        Row(Modifier.fillMaxWidth().padding(start = Gutter, end = 4.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(itemIcon(item.kind), contentDescription = null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            Text(c.site, Modifier.padding(start = 8.dp).weight(1f, fill = false), style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary)
            if (c.recent) RecentMark(Modifier.padding(start = 6.dp))
            // A note someone shared with this computer (SPEC.md 6.11): an Edit goes to them.
            if (c.shared) Box(Modifier.padding(start = 8.dp)) { RowLabel(SHARED) }
            Spacer(Modifier.weight(1f))
            if (c.shared && item.kind == "note" && c.id.isNotEmpty()) Small(tr("Edit"), { a.editSharedNote(c) }, Modifier.testTag("editSharedNote"))
        }
        val rows = kind?.fields.orEmpty().mapNotNull { f -> item.fields[f.key]?.takeIf { it.isNotEmpty() }?.let { f to it } }
        rows.forEachIndexed { i, (f, v) ->
            if (i > 0) CardDivider()
            ValueRow(say(f.label), v, secret = f.secret, a)
        }
        if (c.notes.isNotEmpty()) {
            if (rows.isNotEmpty()) CardDivider()
            ValueRow(if (item.kind == "note") tr("Note") else tr("Notes"), c.notes, secret = false, a)
        }
        // A shared SSH key came without its private key: nothing an unlock here could show.
        if (item.kind == "ssh" && !c.shared) {
            if (rows.isNotEmpty()) CardDivider()
            Column(Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 10.dp)) {
                Text(tr("Private key"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(tr("Unlock to see it"), style = MaterialTheme.typography.bodyLarge)
            }
        }
        // A Wi-Fi network's Show QR, as on its detail.
        if (qrText != null) {
            if (rows.isNotEmpty()) CardDivider()
            Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                WifiButtons(item.fields, a) { qr = true }
            }
        }
    }
    // The standard join code: it carries the password in the clear to whoever sees the screen.
    if (qr && qrText != null) Overlay({ qr = false }) {
        Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(item.fields["ssid"] ?: c.site, style = MaterialTheme.typography.titleLarge)
            QrCard(qrText, side = 280.dp)
            Hint(tr("Scan with the camera to join"))
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
            Small(tr("Done"), { qr = false })
        }
    }
}

/** Several logins Get found: one row each, the username (and the site when they differ); a click opens its card. */
@Composable
private fun FoundList(logins: List<FoundLogin>, open: (Int) -> Unit) {
    // Recent on its own card, a gap, then All (docs/APP-UI.md "Recent groups"), when Get found both.
    val rows = logins.withIndex().toList()
    val recent = rows.filter { it.value.recent }
    if (recent.isEmpty() || recent.size == rows.size) { FoundCard(logins, rows, open); return }
    Column {
        RecentGroupHeader(true)
        FoundCard(logins, recent, open)
        RecentGroupHeader(false, Modifier.padding(top = RECENT_GROUP_GAP))
        FoundCard(logins, rows.filter { !it.value.recent }, open)
    }
}

@Composable
private fun FoundCard(logins: List<FoundLogin>, rows: List<IndexedValue<FoundLogin>>, open: (Int) -> Unit) {
    val sites = logins.map { it.site }.distinct().size > 1
    VCard {
        rows.forEachIndexed { n, (i, c) ->
            if (n > 0) CardDivider()
            val card = c.card
            val item = c.item
            val name = if (card != null || item != null) c.site else c.file ?: c.username.ifEmpty { if (c.totp != null && c.password.isEmpty()) tr("2FA code") else tr("(no username)") }
            Row(Modifier.fillMaxWidth().clickable { open(i) }.padding(start = Gutter, end = 12.dp, top = 12.dp, bottom = 12.dp)
                .testTag("found-row"), verticalAlignment = Alignment.CenterVertically) {
                // The vault list's icon: the site's letter, a card's or item's kind, a file.
                when {
                    c.file != null -> FileIcon()
                    card != null -> ItemIcon("card")
                    item != null -> ItemIcon(item.kind)
                    else -> Monogram(c.site)
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleMedium,
                            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        if (c.recent) RecentMark(Modifier.padding(start = 6.dp))
                        if (c.shared) Box(Modifier.padding(start = 8.dp)) { RowLabel(SHARED) }
                    }
                    if (item != null) Text(com.vulti.engine.Items.kind(item.kind)?.name?.let(::say) ?: tr("Item"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else if (card != null) Text(com.vulti.engine.Items.cardLine(card.number),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else if (sites) Text(c.site, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    // A 2FA code is never shown in the list; one held in pieces is on the other device (APP-UI.md "Locked home").
                    // One device: the other piece is the key, as on the login's page.
                    val oneDevice = LocalMainOneDevice.current
                    c.totp?.let { code ->
                        Text(if (code.fixed) (if (oneDevice) tr("CVV: open the vault with your key") else tr("CVV on your other device"))
                            else if (code.piece.toInt() != 0) (if (oneDevice) tr("2FA code: open the vault with your key") else tr("2FA code on your other device"))
                            else tr("Has a 2FA code"),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (c.ownerCode) Text(tr("Needs a 2FA code from the owner"), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** A file found by Get while locked: its name only. Opening it needs a full unlock. */
@Composable
private fun FileCard(label: String, fileName: String, unlock: () -> Unit) {
    VCard {
        Text(label, Modifier.padding(start = Gutter, end = Gutter, top = 12.dp), style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary)
        Row(Modifier.padding(horizontal = Gutter, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.File, contentDescription = null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            Text(fileName, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
        }
        CardDivider()
        TextButton(onClick = unlock, modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)) {
            Icon(Icons.Lock, contentDescription = null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(tr("Unlock to open"), style = MaterialTheme.typography.titleSmall)
        }
    }
}

/**
 * A file someone shared with this computer (docs/APP-UI.md "A shared
 * file"): its label with the "shared" pill, the file name, its type and
 * size, and Open and Save…, with no unlock and no Edit. Until the file
 * itself has arrived both are disabled under [sharedFileWaiting]; the line
 * and the buttons change by themselves when it does.
 */
@Composable
private fun SharedFileCard(c: FoundLogin, ref: uniffi.vulti_ffi.FileRef, owner: String, a: DesktopActions) {
    val env = LocalEnv.current
    var here by remember(ref.blob) { mutableStateOf(a.sharedFileHere(ref)) }
    if (!here) LaunchedEffect(ref.blob) {
        while (!here) { kotlinx.coroutines.delay(1_000); here = a.sharedFileHere(ref) }
    }
    VCard(Modifier.testTag("sharedFile")) {
        Row(Modifier.padding(start = Gutter, end = Gutter, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(c.site, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            Box(Modifier.padding(start = 8.dp)) { RowLabel(SHARED) }
        }
        Row(Modifier.padding(horizontal = Gutter, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.File, contentDescription = null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            Column {
                Text(ref.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                Text(com.vulti.engine.fileLine(ref), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (!here) Hint(sharedFileWaiting(owner), Modifier.padding(start = Gutter, end = Gutter, bottom = 10.dp), align = TextAlign.Start)
        CardDivider()
        Row(Modifier.fillMaxWidth()) {
            TextButton(onClick = { a.openSharedFile(ref) }, enabled = here, modifier = Modifier.weight(1f).heightIn(min = 44.dp).testTag("sharedFileOpen")) {
                Text(tr("Open"), style = MaterialTheme.typography.titleSmall)
            }
            TextButton(onClick = { env.saveFile(tr("Export"), ref.name)?.let { a.exportSharedFile(ref, it) } }, enabled = here,
                modifier = Modifier.weight(1f).heightIn(min = 44.dp).testTag("sharedFileSave")) {
                Text(tr("Save…"), style = MaterialTheme.typography.titleSmall)
            }
        }
    }
}

/**
 * The home's sharing lines: a member's "Shared by <name>" with a small
 * Leave (confirmed), and the logins other accounts here offer, each with
 * Use and Not now.
 */
@Composable
private fun ShareLines(state: UiState, a: DesktopActions) {
    SharedByLeave(state, a)
    state.offers.forEach { offer -> OfferCard(offer, a) }
}

/** A member's "Shared by <name> · Updated <time>" and Leave (confirmed); nothing when not a member. */
@Composable
private fun SharedByLeave(state: UiState, a: DesktopActions, modifier: Modifier = Modifier) {
    var leaving by remember { mutableStateOf(false) }
    val env = LocalEnv.current
    state.sharedBy?.let { from ->
        // One line, whether or not anything changed: when the owner's logins last came (a scan or automatic sync).
        Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            Hint(if (state.sharedUpdatedMs > 0) tr("Shared by {0} · Updated {1}", from, sameDayTime(state.sharedUpdatedMs, env.now()))
                else tr("Shared by {0}", from), Modifier.testTag("sharedBy"))
            Small(tr("Leave"), { leaving = true })
        }
    }
    if (leaving) Confirm(LEAVE_CONFIRM, confirm = tr("Leave"), onConfirm = { leaving = false; a.leaveSharing() }, onDismiss = { leaving = false })
}

@Composable
private fun OfferCard(offer: SharedFolder.Offer, a: DesktopActions) {
    Column(
        Modifier.widthIn(max = 480.dp).fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(16.dp)).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(tr("{0} shared logins with you", offer.ownerName), style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { a.useOffer(offer) }) { Text(tr("Use||this login")) }
            Small(tr("Not now"), { a.putOffOffer(offer) })
        }
    }
}

// -------------------------------------------------------------- vault name

/**
 * Unlock: which vault? Typed like a password (dots, an eye to show it),
 * never prefilled, nothing remembered: the vault's name opens the vault,
 * any other its decoy vault, and no screen after differs between the two.
 */
@Composable
fun VaultNameScreen(formError: String?, a: DesktopActions) = CenteredPage {
    var name by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val go = { if (name.isNotBlank()) a.unlock(name) }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Lock)
        Guide(tr("Unlock vault"), tr("Enter your vault name"))
    }
    Box(Modifier.widthIn(max = 400.dp)) {
        CapsuleField(name, { name = it }, tr("Vault name"), Icons.Key, secure = true, error = formError, focus = focus, tag = "vaultName", onSubmit = go)
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Unlock"), go, enabled = name.isNotBlank())
        Secondary(tr("Cancel"), { a.done() })
    }
    FocusOnShow(focus)
}

/**
 * Unlock found no vault at all on this computer: create one with the name
 * just typed. The name is not shown; it is typed once more, unseen, so a
 * slip is caught before it names a vault nobody knows.
 */
@Composable
fun NoVaultScreen(formError: String?, a: DesktopActions) = CenteredPage {
    var again by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    // The setup first, on its own (3 devices, 2, or 1 with a QR code and a picture key, SPEC.md 6.27); then the name again.
    var devices by remember { mutableStateOf<Int?>(null) }
    val chosen = devices
    if (chosen == null) {
        Guide(tr("No vault on this device"), tr("Create one with that name? Choose your setup"))
        SetupChoice { devices = it }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Secondary(tr("Scan instead"), { a.startScan() }, icon = Icons.QrScan)
            Small(tr("Cancel"), { a.done() })
        }
        return@CenteredPage
    }
    val create = { a.createVault(again, chosen == 2, chosen == 1) }
    val same = again.isNotEmpty() && a.matchesTypedName(again)
    Guide(tr("Type the name again"))
    SetupPictures(chosen)
    Column(Modifier.widthIn(max = 400.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CapsuleField(again, { again = it }, tr("Vault name again"), Icons.Key, secure = true, error = formError, focus = focus, tag = "vaultNameAgain",
            onSubmit = { if (same) create() })
        if (again.isNotEmpty() && !same) Hint(NAMES_DIFFER) else Warning(NEW_NAME_WARNING)
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Create vault"), create, enabled = same)
        Small(tr("Back"), { again = ""; devices = null })
    }
    FocusOnShow(focus)
}

// -------------------------------------------------------------------- scan

/**
 * Scan: the camera when there is one; always "Open picture…" and "Paste"
 * (a code's text or a picture of it on the clipboard). A picture dropped on
 * the window is read too. Errors ("No code in that picture") come in [formError].
 */
@Composable
fun ScanScreen(s: Screen.Scan, formError: String?, a: DesktopActions) = CenteredPage {
    val env = LocalEnv.current
    if (s.camera) {
        if (s.forKey) Guide(tr("Hold the key's QR up to the camera"), tr("Or drop its image here."))
        else Guide(tr("Hold the code up to the camera"), tr("The code on your other device"))
        CameraBox()
    } else {
        Badge(Icons.QrScan)
        Guide(tr("Scan"), if (s.forKey) tr("The emergency key's QR") else tr("The code on your other device"))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Word(tr("Open picture…"), { env.openFile(tr("Open picture"), picture = true)?.let(a::scanImage) }, icon = Icons.Image)
        Word(tr("Paste"), { a.scanClipboard() }, icon = Icons.Paste)
    }
    formError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
    // A picture key cannot be read through the camera: after four seconds with no code, say so.
    if (s.camera && !s.forKey) {
        var slow by remember(s) { mutableStateOf(false) }
        LaunchedEffect(s) { kotlinx.coroutines.delay(4_000); slow = true }
        if (slow && formError == null) Hint(PICTURE_KEY_HINT, Modifier.testTag("pictureKeyHint"))
    }
    // On the key check, back to the check.
    Secondary(tr("Cancel"), { if (s.forKey) a.back() else a.done() })
}

/** The camera's live picture, or a spinner until its first frame. */
@Composable
fun CameraBox() {
    val env = LocalEnv.current
    val frame by env.cameraFrames.collectAsState()
    Box(Modifier.size(420.dp, 315.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.inverseSurface),
        contentAlignment = Alignment.Center) {
        val f = frame
        if (f != null) {
            val bitmap = remember(f) { f.toComposeImageBitmap() }
            Image(bitmap, contentDescription = null, Modifier.fillMaxSize().testTag("camera-preview"), contentScale = ContentScale.Crop, filterQuality = FilterQuality.Low)
        } else {
            CircularProgressIndicator(color = MaterialTheme.colorScheme.inversePrimary)
        }
    }
}

/** Take Photo (APP-UI.md "Photos"): the camera, the shutter and Close. With no camera, says so. */
@Composable
fun TakePhotoScreen(s: Screen.TakePhoto, a: DesktopActions) = CenteredPage {
    val env = LocalEnv.current
    Guide(tr("Take Photo"), if (s.camera) null else tr("No camera found"))
    if (s.camera) {
        CameraBox()
        val frame by env.cameraFrames.collectAsState()
        Primary(tr("Take Photo"), { a.takePhoto() }, Modifier.testTag("shutter"), enabled = frame != null)
    } else {
        Badge(Icons.Image)
    }
    Secondary(tr("Close"), { a.back() })
}

// ---------------------------------------------------- codes, busy, result

/** A code to scan from this screen: setup's phones, an unlock, Add device, the share code. */
@Composable
fun ShowCodeScreen(s: Screen.ShowCode, a: DesktopActions, join: com.vulti.engine.JoinProgress? = null) = CenteredPage {
    if (join != null) JoinSteps(join)
    Guide(s.title, s.hint)
    QrCard(s.qr)
    if (s.copyable) {
        Secondary(tr("Copy code"), { a.copy(s.qr, true) })
        Secondary(tr("Send code…"), { a.sendCode(s.qr) }, Modifier.testTag("sendCode"))
        Hint(tr("Keep this open until they answer."))
    }
    Secondary(tr("Cancel"), { a.done() })
}

/** Owner: a new phone scanned the share code. */
@Composable
fun ShareAskScreen(name: String, a: DesktopActions) = CenteredPage {
    Badge(Icons.People)
    Guide(tr("Share with {0}?", name))
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Share"), { a.answerShare(true) })
        Secondary(tr("Don't"), { a.answerShare(false) })
    }
}

/** A key change with an old app: SSH keys two devices sign with would stop working (SPEC.md 6.31). */
@Composable
fun RootLossAskScreen(a: DesktopActions) = CenteredPage {
    Badge(Icons.Key)
    Guide(tr("SSH keys for two devices will stop working"))
    Hint(tr("One of your devices has an old version of Vulti. If you continue, SSH keys that two devices sign with stop working for good. Everything else keeps working. To make new ones later, update Vulti on every device, then make a new emergency key."))
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Continue"), { a.answerRootLoss(true) })
        Secondary(tr("Cancel"), { a.answerRootLoss(false) })
    }
}

/** Working: a spinner (a tick when done), the step, Cancel. During setup or Add device, the steps instead. */
@Composable
fun BusyScreen(s: Screen.Busy, a: DesktopActions, join: com.vulti.engine.JoinProgress? = null) = CenteredPage {
    if (join != null) JoinSteps(join)
    else if (s.done) StatusIcon(Icons.CheckCircle, linkedGreen)
    else CircularProgressIndicator(Modifier.size(52.dp), strokeWidth = 5.dp)
    Guide(s.title, s.hint)
    Secondary(tr("Cancel"), { a.done() })
}

/** The end of a flow: a tick or a cross, one line saying what happened, Done. */
@Composable
fun ResultScreen(s: Screen.Result, a: DesktopActions, join: com.vulti.engine.JoinProgress? = null) = CenteredPage {
    if (s.ok && join != null) JoinSteps(join)
    else if (s.ok) StatusIcon(Icons.CheckCircle, linkedGreen) else StatusIcon(Icons.Cancel, MaterialTheme.colorScheme.error)
    Guide(s.title, s.hint)
    Primary(tr("Done"), { a.done() })
}

/**
 * A shared login's code, which only its owner has (SPEC.md 6.30): Ask for
 * code asks the owner's devices; the code lives here only until it runs out.
 */
@Composable
private fun OwnerCodeAsk(c: FoundLogin, a: DesktopActions) {
    var askId by androidx.compose.runtime.remember(c.site, c.username) { androidx.compose.runtime.mutableStateOf<String?>(null) }
    var ask by androidx.compose.runtime.remember(c.site, c.username) { androidx.compose.runtime.mutableStateOf<com.vulti.engine.MyAsk?>(null) }
    var nowSec by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(System.currentTimeMillis() / 1000) }
    askId?.let { id ->
        androidx.compose.runtime.LaunchedEffect(id) {
            while (true) { ask = a.myAsk(id); nowSec = System.currentTimeMillis() / 1000; kotlinx.coroutines.delay(500) }
        }
    }
    val current = ask?.current(nowSec)
    val state = ask?.state
    Column(Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 10.dp)) {
        Text(tr("One-time code"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        when {
            current != null -> Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(current.first.chunked(3).joinToString(" "), style = MaterialTheme.typography.headlineMedium)
                    Spacer(Modifier.width(12.dp))
                    Text(tr("{0}s", current.second), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.weight(1f))
                    IconButton({ a.copy(current.first, true) }) { Icon(Icons.Copy, contentDescription = tr("Copy code"), tint = MaterialTheme.colorScheme.primary) }
                }
                // Sent with it: the one after, for when this one runs out before it is typed.
                ask?.following(nowSec)?.let { Text(tr("Next: {0}", it.chunked(3).joinToString(" ")), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            askId != null && state == com.vulti.engine.MyAsk.State.ASKING -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text(tr("Asking the owner's devices. Open Vulti on one of them."), style = MaterialTheme.typography.bodyMedium)
            }
            else -> {
                Text(when (state) {
                    com.vulti.engine.MyAsk.State.GIVEN -> tr("Expired.")
                    com.vulti.engine.MyAsk.State.DECLINED -> tr("The owner declined.")
                    com.vulti.engine.MyAsk.State.ENDED -> tr("No answer. Ask the owner to open Vulti, then try again.")
                    else -> tr("Needed. Only the owner has it")
                }, style = MaterialTheme.typography.bodyLarge)
                Small(tr("Ask for code"), { askId = a.askOwnerCode(c.site, c.username); ask = askId?.let { a.myAsk(it) } })
            }
        }
    }
}
