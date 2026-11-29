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
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.Help
import com.vulti.desktop.core.LEAVE_CONFIRM
import com.vulti.desktop.core.NAME_WARNING
import com.vulti.desktop.core.REPLACE_HINT
import com.vulti.desktop.core.THREE_DEVICES_HINT
import com.vulti.desktop.core.THREE_DEVICES_LINE
import com.vulti.desktop.core.TWO_DEVICES_HINT
import com.vulti.desktop.core.TWO_DEVICES_LINE
import com.vulti.desktop.core.Screen
import com.vulti.desktop.core.SharedFolder
import com.vulti.desktop.core.UiState
import com.vulti.engine.fullSite
import com.vulti.engine.isBareName
import uniffi.vulti_ffi.FoundLogin

// ------------------------------------------------------------- locked home

/** The top of the home: the logo, the name and what Vulti is for, with How Vulti works beside it. */
@Composable
private fun Brand(a: DesktopActions) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        VultiMark(Modifier.size(64.dp))
        Text("VULTI", style = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.Bold, letterSpacing = 4.sp),
            color = MaterialTheme.colorScheme.onSurface)
        Row(verticalAlignment = Alignment.CenterVertically) {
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
    Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, indication = null) {
        focus.clearFocus()
        if (showingResult) site = ""
    }) {
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = if (showingResult) 40.dp else 36.dp, bottom = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (!showingResult) Brand(a)
                Spacer(Modifier.height(if (showingResult) 0.dp else 28.dp))
                val problem = state.keyProblem
                when {
                    // This computer cannot keep a device key: say why, in place of Get.
                    problem != null -> Box(Modifier.widthIn(max = 480.dp)) { Warning(problem) }
                    state.hasMain -> GetRow(site, { site = it }, get, showingResult, a)
                }
                if (problem == null && state.hasMain) {
                    if (showingResult && s.found != null) {
                        Column(Modifier.widthIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            s.found.logins.forEach { c ->
                                val file = c.file
                                if (file != null) FileCard(c.site, file) { a.startUnlock() } else LoginCard(c, a)
                            }
                        }
                    }
                    if (showingResult && s.notFound != null) {
                        // Room under the field, two quiet lines, then Add as a word (like Unlock).
                        Column(Modifier.padding(top = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("None found", style = MaterialTheme.typography.titleMedium)
                            if (isBareName(s.notFound)) Hint("Try the full site, e.g. ${fullSite(s.notFound)}", Modifier.padding(top = 4.dp))
                            Word("Add", { a.openAddLocked(s.notFound) }, Modifier.padding(top = 10.dp), icon = Icons.Add)
                        }
                    }
                }
            }
            if (!showingResult) {
                Column(Modifier.fillMaxWidth().padding(bottom = 24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    s.note?.let { Hint(it) }
                    ShareLines(state, a)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Word("Unlock", { a.startUnlock() })
                        Word("Scan", { a.startScan() }, icon = Icons.QrScan)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Hint("Needs one of your other devices")
                        HelpButton(Help.UNLOCKING, a)
                    }
                }
            }
        }
    }
}

/** Get: the biggest field and the filled button, since it is what the home is for. */
@Composable
private fun GetRow(site: String, onSite: (String) -> Unit, get: () -> Unit, showingResult: Boolean, a: DesktopActions) {
    Row(Modifier.widthIn(max = 520.dp), verticalAlignment = Alignment.CenterVertically) {
        CapsuleField(site, onSite, "Site, e.g. bank", Icons.Search, Modifier.weight(1f), tag = "get", onSubmit = get,
            trailing = if (site.isEmpty()) null else ({ IconButton(onClick = { onSite("") }) { Icon(Icons.Close, contentDescription = "Clear") } }))
        Spacer(Modifier.width(8.dp))
        // Greyed while this site's result is showing: it has already been got.
        Button(onClick = get, enabled = site.isNotBlank() && !showingResult, modifier = Modifier.height(56.dp)) {
            Text("Get", style = MaterialTheme.typography.titleMedium)
        }
        HelpButton(Help.LOCKED, a)
    }
}

/** One Get result: the site, then username and password (masked, reveal), each with Copy; Edit proposes a change. */
@Composable
private fun LoginCard(c: FoundLogin, a: DesktopActions) {
    VCard(Modifier.clickable(remember { MutableInteractionSource() }, indication = null) {}) {
        // A code saved alone has no username or password; only the code shows.
        val standalone = c.username.isEmpty() && c.password.isEmpty() && c.totp != null
        Row(Modifier.fillMaxWidth().padding(start = Gutter, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(c.site, Modifier.weight(1f, fill = false).padding(top = 8.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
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
 * The home's sharing lines: a member's "Shared by <name>" with a small
 * Leave (confirmed), and the logins other accounts here offer, each with
 * Use and Not now.
 */
@Composable
private fun ShareLines(state: UiState, a: DesktopActions) {
    var leaving by remember { mutableStateOf(false) }
    val env = LocalEnv.current
    state.sharedBy?.let { from ->
        // One line, whether or not anything changed: when the owner's logins last came (a scan or automatic sync).
        val updated = if (state.sharedUpdatedMs > 0) " · Updated ${sameDayTime(state.sharedUpdatedMs, env.now())}" else ""
        Row(verticalAlignment = Alignment.CenterVertically) {
            Hint("Shared by $from$updated", Modifier.testTag("sharedBy"))
            Small("Leave", { leaving = true })
        }
    }
    state.offers.forEach { offer -> OfferCard(offer, a) }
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
    LaunchedEffect(Unit) { try { focus.requestFocus() } catch (_: Exception) {} }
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
    var two by remember { mutableStateOf(true) }
    val same = again.isNotEmpty() && a.matchesTypedName(again)
    Guide("No vault on this computer", "Create one with that name?")
    Column(Modifier.widthIn(max = 400.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CapsuleField(again, { again = it }, "Vault name again", Icons.Key, secure = true, error = formError, focus = focus, tag = "vaultNameAgain",
            onSubmit = { if (same) a.createVault(again, two) })
        if (again.isNotEmpty() && !same) Hint("Not the name you typed before")
    }
    Column(Modifier.widthIn(max = 400.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TwoWay("Two devices", "Three devices", two, { two = it }, "devices")
        Text(if (two) TWO_DEVICES_LINE else THREE_DEVICES_LINE, style = MaterialTheme.typography.bodyMedium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        Hint(if (two) TWO_DEVICES_HINT else THREE_DEVICES_HINT)
        Warning(NAME_WARNING)
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary("Create vault", { a.createVault(again, two) }, enabled = same)
        Secondary("Scan instead", { a.startScan() }, icon = Icons.QrScan)
    }
    Hint(REPLACE_HINT)
    Secondary("Cancel", { a.done() })
    LaunchedEffect(Unit) { try { focus.requestFocus() } catch (_: Exception) {} }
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
        Guide("Hold the code up to the camera", "The code on your other device")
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
    } else {
        Badge(Icons.QrScan)
        Guide("Scan", "The code on your other device")
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Word("Open picture…", { env.openFile("Open picture", picture = true)?.let(a::scanImage) }, icon = Icons.Image)
        Word("Paste", { a.scanClipboard() }, icon = Icons.Paste)
    }
    formError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
    Secondary("Cancel", { a.done() })
}

// ---------------------------------------------------- codes, busy, result

/** A code to scan from this screen: setup's phones, an unlock, Add device, the share code. */
@Composable
fun ShowCodeScreen(s: Screen.ShowCode, a: DesktopActions) = CenteredPage {
    Guide(s.title, s.hint)
    QrCard(s.qr)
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

/** Working: a spinner (a tick when done), the step, Cancel. */
@Composable
fun BusyScreen(s: Screen.Busy, a: DesktopActions) = CenteredPage {
    if (s.done) StatusIcon(Icons.CheckCircle, linkedGreen)
    else CircularProgressIndicator(Modifier.size(52.dp), strokeWidth = 5.dp)
    Guide(s.title, s.hint)
    Secondary("Cancel", { a.done() })
}

/** The end of a flow: a tick or a cross, one line saying what happened, Done. */
@Composable
fun ResultScreen(s: Screen.Result, a: DesktopActions) = CenteredPage {
    if (s.ok) StatusIcon(Icons.CheckCircle, linkedGreen) else StatusIcon(Icons.Cancel, MaterialTheme.colorScheme.error)
    Guide(s.title, s.hint)
    Primary("Done", { a.done() })
}
