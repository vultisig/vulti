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
import com.vulti.desktop.core.THREE_DEVICES_LINE
import com.vulti.desktop.core.TWO_DEVICES_LINE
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
            Hint("A private vault for passwords, files and 2FA codes", Modifier.weight(1f, fill = false))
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
                        // Two fixed places above Get, so neither line moves when the other comes or goes:
                        // saves made while locked that have not joined the vault yet (a click lists them), then
                        // what the other devices changed since this computer last had the vault (a click unlocks).
                        if (!usingGet) Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.heightIn(min = 40.dp), contentAlignment = Alignment.Center) {
                                if (state.unsynced > 0) UnsyncedLabel(state.unsynced, a)
                            }
                            Box(Modifier.heightIn(min = 40.dp), contentAlignment = Alignment.Center) {
                                if (state.news != 0) NewsLabel(state.news, a)
                            }
                        }
                        GetRow(site, { site = it }, get, getClicked, getPress, showingResult, usingGet, a, state.getting, state.hasOwnVault)
                    }
                }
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
                                        Text("${logins.size} logins", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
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
                            Text("None found", style = MaterialTheme.typography.titleMedium)
                            if (isBareName(s.notFound)) Hint("Try the full site, e.g. ${fullSite(s.notFound)}", Modifier.padding(top = 4.dp))
                            Word("Add", { a.openAddLocked(s.notFound) }, Modifier.padding(top = 10.dp), icon = Icons.Add)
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
                        Word("Unlock", { a.startUnlock() })
                        Word("Scan", { a.startScan() }, icon = Icons.QrScan)
                    }
                    // Got it on the unlocking help: its (?) is gone, and so is the line beside it.
                    if (!HelpDone.isDone(Help.UNLOCKING)) Row(verticalAlignment = Alignment.CenterVertically) {
                        Hint(if (state.mainOneDevice) "Needs your key" else "Needs one of your other devices")
                        HelpButton(Help.UNLOCKING, a)
                    }
                }
            }
        }
    }
}

// -------------------------------------------------------- unsynced changes

/** "2 changes from your other devices" (SPEC.md 6.26): quiet, under the unsynced label; a click lists them. */
@Composable
private fun NewsLabel(count: Int, a: DesktopActions) {
    Small(newsLabel(count), { a.openNews() }, Modifier.testTag("news"), color = reviewAmber)
}

/** "3 unsynced changes" above the Get field, only while there are some. A click asks for the user check and opens the list. */
@Composable
private fun UnsyncedLabel(count: Int, a: DesktopActions) {
    Small(unsyncedLabel(count), { a.openUnsynced() }, Modifier.testTag("unsynced"), color = reviewAmber)
}

/** How this computer's own unsynced changes sync, one short line each, in the order shown. */
fun unsyncedOwnLines(carried: Int = 0, of: Int = 0): List<String> = listOf(
    when (carried) {
        0 -> "Saved on this computer while locked."
        of -> "Saved on other devices while locked. This computer holds them for your vault."
        else -> "Saved while locked, on this computer and on other devices."
    },
    // Automatic sync first: it needs nothing done here.
    "Syncs when one of your other devices is unlocked nearby, or unlock here.",
)

/** The same for saves to the logins [from] shares with this computer. [folder]: they go through the shared folder. */
fun unsyncedSharedLines(from: String, folder: Boolean): List<String> =
    if (folder) listOf("Saved for $from.", "$from gets them at their next unlock.")
    else listOf(
        "Saved for $from.",
        "Sent when $from's device is unlocked nearby, or scan $from's share code.",
    )

/** The list behind the label: what was saved (never a password), then how it syncs. */
@Composable
fun UnsyncedScreen(s: Screen.Unsynced, state: UiState, a: DesktopActions) {
    s.news?.let { NewsScreen(it, a); return }
    val own = s.list.changes.filter { !it.shared }
    val shared = s.list.changes.filter { it.shared }
    BarPage(title = "Unsynced changes", leading = { BackArrow(a) }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Gutter).padding(bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (own.isNotEmpty()) {
                UnsyncedGroup(own, unsyncedOwnLines(own.count { it.carried }, own.size))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Word("Unlock", { a.startUnlock() })
                    Word("Scan", { a.startScan() }, icon = Icons.QrScan)
                }
            }
            if (shared.isNotEmpty()) {
                UnsyncedGroup(shared, unsyncedSharedLines(state.sharedBy ?: "their owner", s.folder))
                if (own.isEmpty() && !s.folder) Word("Scan", { a.startScan() }, icon = Icons.QrScan)
            }
            if (s.list.more > 0) Hint("and ${s.list.more} more")
        }
    }
}

/** The list behind "changes from your other devices": what changed there, what was used there (never a password), and the unlock. */
@Composable
private fun NewsScreen(list: com.vulti.engine.NewsList, a: DesktopActions) {
    BarPage(title = "From your other devices", leading = { BackArrow(a) }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Gutter).padding(bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (list.changes.isNotEmpty()) {
                Hint("Changed")
                UnsyncedGroup(list.changes, emptyList(), quiet = true)
                if (list.more > 0) Hint("and ${list.more} more")
            } else if (list.more > 0) Hint(newsLabel(list.more))
            if (list.used.isNotEmpty()) {
                Hint("Used")
                UnsyncedGroup(list.used, emptyList(), quiet = true)
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Hint("These are in your vault on the other devices.")
                Hint("Unlock to have them here.")
            }
            Word("Unlock", { a.startUnlock() })
        }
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
                    Text(c.title ?: "Saved change", style = MaterialTheme.typography.titleSmall, maxLines = 1)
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
                    if (c.atMs > 0) Text(if (c.kind == "carried") "Came ${ago(c.atMs, now)}" else ago(c.atMs, now), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
        CapsuleField(site, onSite, "Site, e.g. bank", Icons.Search, Modifier.weight(1f), tag = "get", onSubmit = get,
            trailing = if (site.isEmpty()) null else ({ IconButton(onClick = { onSite("") }) { Icon(Icons.Close, contentDescription = "Clear") } }))
        Spacer(Modifier.width(8.dp))
        // Greyed while this site's result is showing: it has already been got.
        Button(onClick = getClicked, enabled = site.isNotBlank() && !showingResult && !getting, interactionSource = getPress, modifier = Modifier.height(56.dp).testTag("getButton")) {
            // A spinner in place of the word while the Get runs.
            Box(contentAlignment = Alignment.Center) {
                Text("Get", style = MaterialTheme.typography.titleMedium, modifier = Modifier.graphicsLayer { alpha = if (getting) 0f else 1f })
                if (getting) CircularProgressIndicator(Modifier.size(20.dp).testTag("getting"), strokeWidth = 2.5.dp, color = LocalContentColor.current)
            }
        }
        Spacer(Modifier.width(8.dp))
        LockedAddMenu(a, ownVault) { open ->
            FilledTonalButton(onClick = open, modifier = Modifier.height(56.dp).testTag("lockedAdd"),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp)) {
                Icon(Icons.Add, contentDescription = "Add")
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
 * The locked home's "+": every kind, each saved while locked into the main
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
            DropdownMenuItem(text = { Text("Login") }, leadingIcon = { Icon(Icons.Key, contentDescription = null) },
                onClick = { open = false; a.openAddLocked("") }, modifier = Modifier.testTag("lockedAdd-login"))
            if (ownVault) {
                com.vulti.engine.Items.kinds.forEach { k ->
                    DropdownMenuItem(text = { Text(k.name) }, leadingIcon = { Icon(itemIcon(k.kind), contentDescription = null) },
                        onClick = { open = false; a.openAddItemLocked(k.kind) }, modifier = Modifier.testTag("lockedAdd-${k.kind}"))
                }
                DropdownMenuItem(text = { Text("File") }, leadingIcon = { Icon(Icons.File, contentDescription = null) },
                    onClick = { open = false; pickFileToAdd(env, a) }, modifier = Modifier.testTag("lockedAdd-file"))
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
            if (!standalone) Small("Edit", { a.editLocked(c) })
        }
        if (!standalone) {
            ValueRow("Username", c.username, secret = false, a)
            CardDivider()
            ValueRow("Password", c.password, secret = true, a)
            if (c.notes.isNotEmpty()) {
                CardDivider()
                ValueRow("Notes", c.notes, secret = false, a)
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
            ValueRow("Cardholder", card.holder, secret = false, a)
            CardDivider()
        }
        ValueRow("Number", card.number, secret = true, a, shown = spacedCardNumber(card.number))
        if (card.expiry.isNotEmpty()) {
            CardDivider()
            ValueRow("Expiry", card.expiry, secret = false, a)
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
            if (c.shared && item.kind == "note" && c.id.isNotEmpty()) Small("Edit", { a.editSharedNote(c) }, Modifier.testTag("editSharedNote"))
        }
        val rows = kind?.fields.orEmpty().mapNotNull { f -> item.fields[f.key]?.takeIf { it.isNotEmpty() }?.let { f to it } }
        rows.forEachIndexed { i, (f, v) ->
            if (i > 0) CardDivider()
            ValueRow(f.label, v, secret = f.secret, a)
        }
        if (c.notes.isNotEmpty()) {
            if (rows.isNotEmpty()) CardDivider()
            ValueRow(if (item.kind == "note") "Note" else "Notes", c.notes, secret = false, a)
        }
        // A shared SSH key came without its private key: nothing an unlock here could show.
        if (item.kind == "ssh" && !c.shared) {
            if (rows.isNotEmpty()) CardDivider()
            Column(Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 10.dp)) {
                Text("Private key", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Unlock to see it", style = MaterialTheme.typography.bodyLarge)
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
            Hint("Scan with the camera to join")
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
            Small("Done", { qr = false })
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
            val name = if (card != null || item != null) c.site else c.file ?: c.username.ifEmpty { if (c.totp != null && c.password.isEmpty()) "2FA code" else "(no username)" }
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
                    if (item != null) Text(com.vulti.engine.Items.kind(item.kind)?.name ?: "Item",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else if (card != null) Text("Card ending ${card.number.filter { it.isDigit() }.takeLast(4)}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else if (sites) Text(c.site, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    // A 2FA code is never shown in the list; one held in pieces is on the other device (APP-UI.md "Locked home").
                    c.totp?.let { code ->
                        Text(if (code.fixed) "CVV on your other device"
                            else if (code.piece.toInt() != 0) "2FA code on your other device" else "Has a 2FA code",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (c.ownerCode) Text("Needs a 2FA code from the owner", style = MaterialTheme.typography.bodySmall,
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
            Text("Unlock to open", style = MaterialTheme.typography.titleSmall)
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
                Text("Open", style = MaterialTheme.typography.titleSmall)
            }
            TextButton(onClick = { env.saveFile("Export", ref.name)?.let { a.exportSharedFile(ref, it) } }, enabled = here,
                modifier = Modifier.weight(1f).heightIn(min = 44.dp).testTag("sharedFileSave")) {
                Text("Save…", style = MaterialTheme.typography.titleSmall)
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
        val updated = if (state.sharedUpdatedMs > 0) " · Updated ${sameDayTime(state.sharedUpdatedMs, env.now())}" else ""
        Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            Hint("Shared by $from$updated", Modifier.testTag("sharedBy"))
            Small("Leave", { leaving = true })
        }
    }
    if (leaving) Confirm(LEAVE_CONFIRM, confirm = "Leave", onConfirm = { leaving = false; a.leaveSharing() }, onDismiss = { leaving = false })
}

@Composable
private fun OfferCard(offer: SharedFolder.Offer, a: DesktopActions) {
    Column(
        Modifier.widthIn(max = 480.dp).fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(16.dp)).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("${offer.ownerName} shared logins with you", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { a.useOffer(offer) }) { Text("Use") }
            Small("Not now", { a.putOffOffer(offer) })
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
        Guide("Unlock vault", "Enter your vault name")
    }
    Box(Modifier.widthIn(max = 400.dp)) {
        CapsuleField(name, { name = it }, "Vault name", Icons.Key, secure = true, error = formError, focus = focus, tag = "vaultName", onSubmit = go)
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary("Unlock", go, enabled = name.isNotBlank())
        Secondary("Cancel", { a.done() })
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
    // 3 devices first and chosen; then 2, and 1 (with a QR code and a picture key, SPEC.md 6.27).
    var devices by remember { mutableStateOf(3) }
    val create = { a.createVault(again, devices == 2, devices == 1) }
    val same = again.isNotEmpty() && a.matchesTypedName(again)
    Guide("No vault on this device", "Create one with that name?")
    Column(Modifier.widthIn(max = 400.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CapsuleField(again, { again = it }, "Vault name again", Icons.Key, secure = true, error = formError, focus = focus, tag = "vaultNameAgain",
            onSubmit = { if (same) create() })
        if (again.isNotEmpty() && !same) Hint(NAMES_DIFFER) else Warning(NEW_NAME_WARNING)
    }
    Column(Modifier.widthIn(max = 400.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Segments(listOf("3 devices", "2 devices", "1 device"), 3 - devices, { devices = 3 - it }, "devices")
        Text(when (devices) { 3 -> THREE_DEVICES_LINE; 2 -> TWO_DEVICES_LINE; else -> com.vulti.desktop.core.ONE_DEVICE_LINE }, style = MaterialTheme.typography.bodyMedium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary("Create vault", create, enabled = same)
        Secondary("Scan instead", { a.startScan() }, icon = Icons.QrScan)
    }
    Small("Cancel", { a.done() })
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
        if (s.forKey) Guide("Hold the key's QR up to the camera", "Or drop its image here.")
        else Guide("Hold the code up to the camera", "The code on your other device")
        CameraBox()
    } else {
        Badge(Icons.QrScan)
        Guide("Scan", if (s.forKey) "The emergency key's QR" else "The code on your other device")
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Word("Open picture…", { env.openFile("Open picture", picture = true)?.let(a::scanImage) }, icon = Icons.Image)
        Word("Paste", { a.scanClipboard() }, icon = Icons.Paste)
    }
    formError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
    // A picture key cannot be read through the camera: after four seconds with no code, say so.
    if (s.camera && !s.forKey) {
        var slow by remember(s) { mutableStateOf(false) }
        LaunchedEffect(s) { kotlinx.coroutines.delay(4_000); slow = true }
        if (slow && formError == null) Hint(PICTURE_KEY_HINT, Modifier.testTag("pictureKeyHint"))
    }
    // On the key check, back to the check.
    Secondary("Cancel", { if (s.forKey) a.back() else a.done() })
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
    Guide("Take Photo", if (s.camera) null else "No camera found")
    if (s.camera) {
        CameraBox()
        val frame by env.cameraFrames.collectAsState()
        Primary("Take Photo", { a.takePhoto() }, Modifier.testTag("shutter"), enabled = frame != null)
    } else {
        Badge(Icons.Image)
    }
    Secondary("Close", { a.back() })
}

// ---------------------------------------------------- codes, busy, result

/** A code to scan from this screen: setup's phones, an unlock, Add device, the share code. */
@Composable
fun ShowCodeScreen(s: Screen.ShowCode, a: DesktopActions, join: com.vulti.engine.JoinProgress? = null) = CenteredPage {
    if (join != null) JoinSteps(join)
    Guide(s.title, s.hint)
    QrCard(s.qr)
    if (s.copyable) {
        Secondary("Copy code", { a.copy(s.qr, true) })
        Secondary("Send code…", { a.sendCode(s.qr) }, Modifier.testTag("sendCode"))
        Hint("Keep this open until they answer.")
    }
    Secondary("Cancel", { a.done() })
}

/** Owner: a new phone scanned the share code. */
@Composable
fun ShareAskScreen(name: String, a: DesktopActions) = CenteredPage {
    Badge(Icons.People)
    Guide("Share with $name?")
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary("Share", { a.answerShare(true) })
        Secondary("Don't", { a.answerShare(false) })
    }
}

/** Working: a spinner (a tick when done), the step, Cancel. During setup or Add device, the steps instead. */
@Composable
fun BusyScreen(s: Screen.Busy, a: DesktopActions, join: com.vulti.engine.JoinProgress? = null) = CenteredPage {
    if (join != null) JoinSteps(join)
    else if (s.done) StatusIcon(Icons.CheckCircle, linkedGreen)
    else CircularProgressIndicator(Modifier.size(52.dp), strokeWidth = 5.dp)
    Guide(s.title, s.hint)
    Secondary("Cancel", { a.done() })
}

/** The end of a flow: a tick or a cross, one line saying what happened, Done. */
@Composable
fun ResultScreen(s: Screen.Result, a: DesktopActions, join: com.vulti.engine.JoinProgress? = null) = CenteredPage {
    if (s.ok && join != null) JoinSteps(join)
    else if (s.ok) StatusIcon(Icons.CheckCircle, linkedGreen) else StatusIcon(Icons.Cancel, MaterialTheme.colorScheme.error)
    Guide(s.title, s.hint)
    Primary("Done", { a.done() })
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
        Text("One-time code", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        when {
            current != null -> Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(current.first.chunked(3).joinToString(" "), style = MaterialTheme.typography.headlineMedium)
                    Spacer(Modifier.width(12.dp))
                    Text("${current.second}s", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.weight(1f))
                    Small("Copy", { a.copy(current.first, true) })
                }
                // Sent with it: the one after, for when this one runs out before it is typed.
                ask?.following(nowSec)?.let { Text("Next: ${it.chunked(3).joinToString(" ")}", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            askId != null && state == com.vulti.engine.MyAsk.State.ASKING -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text("Asking the owner's devices. Open Vulti on one of them.", style = MaterialTheme.typography.bodyMedium)
            }
            else -> {
                Text(when (state) {
                    com.vulti.engine.MyAsk.State.GIVEN -> "Expired."
                    com.vulti.engine.MyAsk.State.DECLINED -> "The owner declined."
                    com.vulti.engine.MyAsk.State.ENDED -> "No answer. Ask the owner to open Vulti, then try again."
                    else -> "Needed. Only the owner has it"
                }, style = MaterialTheme.typography.bodyLarge)
                Small("Ask for code", { askId = a.askOwnerCode(c.site, c.username); ask = askId?.let { a.myAsk(it) } })
            }
        }
    }
}
