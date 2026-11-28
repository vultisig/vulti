// Every screen of docs/APP-UI.md in Compose / Material 3, with the same
// structure and words as the iPhone and Mac apps (apple/Shared/UI).
@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.vulti.app.ui

import android.app.Activity
import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFloatingActionButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.vulti.app.Screen
import com.vulti.app.qrBitmap
import com.vulti.engine.Sort
import com.vulti.engine.fullSite
import com.vulti.engine.isBareName
import com.vulti.engine.updateTarget
import com.vulti.engine.visibleEntries
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.PendingSave
import uniffi.vulti_ffi.SaveResolution
import java.text.DateFormat
import java.util.Date

/**
 * The whole app: one screen at a time, as Controller says. [camera] draws the
 * live preview on the Scan screen.
 */
@Composable
fun VultiApp(state: UiState, a: Actions, camera: @Composable (Modifier) -> Unit) {
    VultiTheme {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            val wifiHint = if (state.onWifi) null else NO_WIFI
            when (val s = state.screen) {
                Screen.Scan -> ScanScreen(wifiHint, camera, a)
                Screen.VaultName -> VaultNameScreen(a)
                is Screen.NoSuchVault -> NoSuchVaultScreen(s.name, wifiHint, a)
                is Screen.Busy -> BusyScreen(s, wifiHint, a)
                is Screen.ShowCode -> ShowCodeScreen(s.qr, wifiHint, a)
                is Screen.Result -> ResultScreen(s, a)
                is Screen.Home -> LockedHome(s, state.hasMain, state.onWifi, a)
                is Screen.AddLocked -> EntryForm(s, null, locked = true, s.site, s.username, s.password, a)
                Screen.VaultList -> VaultList(state, a)
                is Screen.Detail -> EntryDetail(state.entries.firstOrNull { it.id == s.id }, state.openDialog == "delete", a)
                is Screen.Edit -> {
                    val old = s.id?.let { id -> state.entries.firstOrNull { it.id == id } }
                    EntryForm(s, old, locked = false, s.site, s.username, s.password, a)
                }
                Screen.Pending -> PendingList(state.pending, a)
                Screen.SettingsPage -> SettingsScreen(state, a)
            }
        }
    }
}

// ------------------------------------------------------------------ pieces

private val Gutter = 16.dp

/** The one prominent button of a screen. */
@Composable
private fun Primary(text: String, onClick: () -> Unit, icon: ImageVector? = null, enabled: Boolean = true) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.heightIn(min = 56.dp).widthIn(min = 200.dp),
        contentPadding = PaddingValues(horizontal = 32.dp, vertical = 12.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
        }
        Text(text, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
}

/** One line saying what to do now, and an optional smaller line of help. */
@Composable
private fun Guide(title: String?, hint: String? = null) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!title.isNullOrEmpty()) {
            Text(title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() })
        }
        if (!hint.isNullOrEmpty()) Hint(hint)
    }
}

/** A full screen with one centred group: the status screens of setup and unlock. */
@Composable
private fun CenteredPage(content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp),
            content = content,
        )
    }
}

@Composable
private fun CancelButton(onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, modifier = Modifier.heightIn(min = 48.dp).widthIn(min = 140.dp)) { Text("Cancel") }
}

@Composable
private fun BackArrow(a: Actions) {
    IconButton(onClick = { a.back() }) { Icon(Icons.Back, contentDescription = "Back") }
}

@Composable
private fun StatusIcon(icon: ImageVector, tint: Color) {
    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(80.dp))
}

private val dash = "—"

// -------------------------------------------------------------- vault name

/**
 * Unlock: which vault? The field starts empty and nothing may remember what
 * is typed: `remember`, not `rememberSaveable` (no saved instance state), and a
 * password-type keyboard, which does not suggest, correct or learn words.
 */
@Composable
private fun VaultNameScreen(a: Actions) = CenteredPage {
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val go = { if (name.isNotBlank()) a.unlock(name) { error = it } }
    OutlinedTextField(
        value = name,
        onValueChange = { name = it; error = null },
        label = { Text("Vault name") },
        singleLine = true,
        isError = error != null,
        supportingText = error?.let { { Text(it) } },
        modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false,
            keyboardType = KeyboardType.Password, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { go() }),
    )
    Primary("Unlock", go, enabled = name.isNotBlank())
    CancelButton { a.back() }
}

/** The same for a wrong name and for one that was never used. */
@Composable
private fun NoSuchVaultScreen(name: String, wifiHint: String?, a: Actions) = CenteredPage {
    Guide("No vault named $name", wifiHint ?: "Click Add vault on your Mac, then scan it")
    Primary("Scan", { a.startScan() }, Icons.QrScan)
    CancelButton { a.back() }
}

// -------------------------------------------------------------------- scan

@Composable
private fun ScanScreen(wifiHint: String?, camera: @Composable (Modifier) -> Unit, a: Actions) {
    LightSystemBars(false)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        camera(Modifier.fillMaxSize())
        // Where to put the code.
        Box(Modifier.align(Alignment.Center).size(260.dp)
            .border(3.dp, Color.White.copy(alpha = 0.85f), RoundedCornerShape(28.dp)))
        Column(
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(horizontal = 24.dp).padding(bottom = 40.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.6f), contentColor = Color.White) {
                Text(wifiHint ?: "Point at the Vulti code", Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center)
            }
            Button(
                onClick = { a.cancel() },
                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                modifier = Modifier.heightIn(min = 48.dp).widthIn(min = 140.dp),
            ) { Text("Cancel") }
        }
    }
}

/** Status-bar icons light or dark for as long as the caller is shown (the camera is always dark). */
@Composable
private fun LightSystemBars(light: Boolean) {
    val view = LocalView.current
    DisposableEffect(light) {
        val window = (view.context as? Activity)?.window
        val c = window?.let { WindowCompat.getInsetsController(it, view) }
        val before = c?.isAppearanceLightStatusBars
        val beforeNav = c?.isAppearanceLightNavigationBars
        c?.isAppearanceLightStatusBars = light
        c?.isAppearanceLightNavigationBars = light
        onDispose {
            if (before != null) c.isAppearanceLightStatusBars = before
            if (beforeNav != null) c.isAppearanceLightNavigationBars = beforeNav
        }
    }
}

// ------------------------------------------------------------ busy / result

@Composable
private fun BusyScreen(s: Screen.Busy, wifiHint: String?, a: Actions) = CenteredPage {
    if (s.done) StatusIcon(Icons.CheckCircle, linkedGreen)
    else CircularProgressIndicator(Modifier.size(56.dp), strokeWidth = 5.dp)
    Guide(s.title, wifiHint ?: s.hint)
    CancelButton { a.cancel() }
}

@Composable
private fun ShowCodeScreen(qr: String, wifiHint: String?, a: Actions) = CenteredPage {
    Guide("Scan with your other phone", wifiHint)
    QrCard(qr)
    CancelButton { a.cancel() }
}

/** Large, centred, black on a white rounded card in both themes (a light quiet zone for any camera). */
@Composable
private fun QrCard(text: String) {
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val side = minOf(maxWidth, 360.dp)
        val px = with(LocalDensity.current) { (side - 32.dp).roundToPx() }
        val bitmap: Bitmap = remember(text, px) { qrBitmap(text, px) }
        Box(
            Modifier.size(side).clip(RoundedCornerShape(20.dp)).background(Color.White).padding(16.dp)
                .semantics { contentDescription = "Vulti code" },
        ) {
            Image(bitmap.asImageBitmap(), contentDescription = null, Modifier.fillMaxSize(), filterQuality = FilterQuality.None)
        }
    }
}

@Composable
private fun ResultScreen(s: Screen.Result, a: Actions) = CenteredPage {
    if (s.ok) StatusIcon(Icons.CheckCircle, linkedGreen) else StatusIcon(Icons.Cancel, MaterialTheme.colorScheme.error)
    Guide(s.line)
    Primary("Done", { a.home() })
}

// ------------------------------------------------------------- locked home

/** Get and Add belong to the main vault; a phone without one shows only Scan and Unlock. */
@Composable
private fun LockedHome(s: Screen.Home, hasMain: Boolean, onWifi: Boolean, a: Actions) {
    if (!hasMain) {
        CenteredPage { UnlockButtons(null, onWifi, a) }
        return
    }
    val asked = s.found?.site ?: s.notFound ?: ""
    var site by rememberSaveable(s) { mutableStateOf(asked) }
    val focus = LocalFocusManager.current
    val get = {
        if (site.isNotBlank()) { focus.clearFocus(); a.get(site) }
    }
    // A result belongs to the site it was asked for.
    val current = site.trim().equals(asked, ignoreCase = true)
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = Gutter)) {
        // The Get field stays put; results open below it.
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 480.dp).verticalScroll(rememberScrollState()).padding(top = 72.dp, bottom = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = site,
                        onValueChange = { site = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("Site, e.g. bank") },
                        leadingIcon = { Icon(Icons.Search, contentDescription = null) },
                        singleLine = true,
                        shape = RoundedCornerShape(28.dp),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Uri, imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { get() }),
                    )
                    Spacer(Modifier.width(8.dp))
                    FilledTonalButton(onClick = get, enabled = site.isNotBlank(), modifier = Modifier.height(56.dp)) {
                        Text("Get", style = MaterialTheme.typography.titleSmall)
                    }
                }
                val found = s.found
                if (found != null && current) {
                    found.logins.forEach { c ->
                        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                            Text(c.site, Modifier.padding(start = Gutter, end = Gutter, top = 12.dp),
                                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                            ValueRow("Username", c.username, secret = false, a)
                            HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
                            ValueRow("Password", c.password, secret = true, a)
                        }
                    }
                }
                if (s.notFound != null && current) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("None found", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (isBareName(s.notFound)) {
                            Hint("Try the full site, e.g. ${fullSite(s.notFound)}", Modifier.padding(top = 4.dp))
                        }
                        TextButton(onClick = { a.openAddLocked(fullSite(s.notFound)) }) { Text("Add") }
                    }
                }
            }
        }
        // While typing a site the unlock buttons step aside for the keyboard.
        if (!WindowInsets.isImeVisible) {
            Box(Modifier.fillMaxWidth().padding(bottom = 24.dp), contentAlignment = Alignment.Center) {
                UnlockButtons(s.note, onWifi, a)
            }
        }
    }
}

/** Scan another device's code (primary), or Unlock to show one for another phone. */
@Composable
private fun UnlockButtons(note: String?, onWifi: Boolean, a: Actions) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        note?.let { Hint(it, Modifier.padding(bottom = 24.dp)) }
        Primary("Scan", { a.startScan() }, Icons.QrScan)
        OutlinedButton(onClick = { a.startUnlock() }, modifier = Modifier.padding(top = 12.dp).widthIn(min = 220.dp).heightIn(min = 52.dp)) {
            Text("Unlock", style = MaterialTheme.typography.titleMedium)
        }
        Hint(if (onWifi) "Scan a Vulti code, or Unlock to show one" else NO_WIFI, Modifier.padding(top = 12.dp))
    }
}

/** A labelled value with Copy; a secret is masked until revealed. */
@Composable
private fun ValueRow(label: String, value: String, secret: Boolean, a: Actions) {
    var reveal by remember(value) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = Gutter, end = 4.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(2.dp))
            when {
                value.isEmpty() -> Text(dash, style = MaterialTheme.typography.bodyLarge)
                secret && !reveal -> Text("••••••••••", style = MaterialTheme.typography.bodyLarge, fontFamily = FontFamily.Monospace)
                secret -> SelectionContainer { Text(value, style = MaterialTheme.typography.bodyLarge, fontFamily = FontFamily.Monospace) }
                else -> SelectionContainer { Text(value, style = MaterialTheme.typography.bodyLarge) }
            }
        }
        if (secret && value.isNotEmpty()) {
            IconButton(onClick = { reveal = !reveal }) {
                Icon(if (reveal) Icons.VisibilityOff else Icons.Visibility, contentDescription = if (reveal) "Hide" else "Reveal")
            }
        }
        IconButton(onClick = { a.copy(value, secret) }, enabled = value.isNotEmpty()) {
            Icon(Icons.Copy, contentDescription = "Copy ${label.lowercase()}")
        }
    }
}

// ----------------------------------------------------------- entry form

/**
 * Add (locked: Site, Username, Password; unlocked: also Notes and Quick
 * access) and Edit. A full-screen form: Cancel at the top left, Save at the
 * top right, so both stay in reach with the keyboard up.
 */
@Composable
private fun EntryForm(key: Screen, old: Entry?, locked: Boolean, site0: String, user0: String, pass0: String, a: Actions) {
    var site by rememberSaveable(key) { mutableStateOf(old?.host ?: site0) }
    var username by rememberSaveable(key) { mutableStateOf(old?.username ?: user0) }
    var password by rememberSaveable(key) { mutableStateOf(old?.password ?: pass0) }
    var notes by rememberSaveable(key) { mutableStateOf(old?.notes ?: "") }
    var quick by rememberSaveable(key) { mutableStateOf(old?.quick ?: true) }
    var reveal by rememberSaveable(key) { mutableStateOf(false) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    val canSave = site.isNotBlank() && (!locked || password.isNotEmpty())
    val save = {
        if (canSave) {
            error = null
            if (locked) a.saveLocked(site, username, password) { error = it }
            else a.saveEntry((key as? Screen.Edit)?.id, site, username, password, notes, quick) { error = it }
        }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (old != null) "Edit" else "Add") },
                navigationIcon = { IconButton(onClick = { a.back() }) { Icon(Icons.Close, contentDescription = "Cancel") } },
                actions = {
                    TextButton(onClick = save, enabled = canSave, modifier = Modifier.padding(end = 4.dp)) {
                        Text("Save", style = MaterialTheme.typography.titleSmall)
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()
                .verticalScroll(rememberScrollState()).padding(horizontal = Gutter, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val plain = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Next)
            OutlinedTextField(
                value = site, onValueChange = { site = it; error = null },
                label = { Text("Site") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                isError = error != null, supportingText = error?.let { { Text(it) } },
                keyboardOptions = plain.copy(keyboardType = KeyboardType.Uri),
            )
            OutlinedTextField(
                value = username, onValueChange = { username = it },
                label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = plain.copy(keyboardType = KeyboardType.Email),
            )
            OutlinedTextField(
                value = password, onValueChange = { password = it },
                label = { Text("Password") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                trailingIcon = {
                    IconButton(onClick = { reveal = !reveal }) {
                        Icon(if (reveal) Icons.VisibilityOff else Icons.Visibility, contentDescription = if (reveal) "Hide" else "Reveal")
                    }
                },
                keyboardOptions = plain.copy(keyboardType = KeyboardType.Password, imeAction = if (locked) ImeAction.Done else ImeAction.Next),
                keyboardActions = KeyboardActions(onDone = { save() }),
            )
            if (!locked) {
                OutlinedTextField(
                    value = notes, onValueChange = { notes = it },
                    label = { Text("Notes") }, minLines = 3, maxLines = 8, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                )
                ListItem(
                    headlineContent = { Text("Quick access") },
                    trailingContent = { Switch(checked = quick, onCheckedChange = null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clip(RoundedCornerShape(12.dp))
                        .selectable(selected = quick, role = Role.Switch) { quick = !quick },
                )
            }
        }
    }
}

// ------------------------------------------------------------- vault list

@Composable
private fun VaultList(state: UiState, a: Actions) {
    val all = state.entries
    val visible = remember(all, state.query, state.sort) { visibleEntries(all, state.query, state.sort) }
    val empty = state.ready && all.isEmpty()
    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("Vulti") },
                navigationIcon = {
                    TextButton(onClick = { a.lock() }, modifier = Modifier.padding(start = 4.dp)) {
                        Icon(Icons.Lock, contentDescription = null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Lock")
                    }
                },
                actions = {
                    SortMenu(state.sort, state.openDialog == "sort", a)
                    IconButton(onClick = { a.openSettings() }) { Icon(Icons.Settings, contentDescription = "Settings") }
                },
            )
        },
        floatingActionButton = {
            if (state.ready && !empty) {
                FloatingActionButton(onClick = { a.openEdit(null) }) { Icon(Icons.Add, contentDescription = "Add") }
            }
        },
        bottomBar = { LinkStatus(state.linkedTo, state.syncedAtMs) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
            if (!empty) SearchField(state.query, a)
            when {
                !state.ready -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                empty -> EmptyVault(a)
                else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 88.dp)) {
                    if (state.pending.isNotEmpty()) item(key = "pending") { PendingBanner(state.pending.size, a) }
                    items(visible, key = { it.id }) { e -> EntryRow(e) { a.openDetail(e.id) } }
                    if (visible.isEmpty()) item(key = "none") {
                        Text("None found", Modifier.fillMaxWidth().padding(top = 48.dp), textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun SortMenu(sort: Sort, openAtStart: Boolean, a: Actions) {
    var open by remember { mutableStateOf(openAtStart) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Sort, contentDescription = "Sort") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Sort.entries.forEach { s ->
                DropdownMenuItem(
                    text = { Text(s.label) },
                    onClick = { a.setSort(s); open = false },
                    trailingIcon = { if (s == sort) Icon(Icons.Check, contentDescription = "Selected") },
                )
            }
        }
    }
}

/** A pill search field under the app bar. */
@Composable
private fun SearchField(query: String, a: Actions) {
    var text by rememberSaveable { mutableStateOf(query) }
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = CircleShape, color = colors.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 8.dp).height(52.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 16.dp, end = 4.dp)) {
            Icon(Icons.Search, contentDescription = null, tint = colors.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (text.isEmpty()) Text("Search", style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
                BasicTextField(
                    value = text,
                    onValueChange = { text = it; a.setQuery(it) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Search),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Search" },
                )
            }
            if (text.isNotEmpty()) {
                IconButton(onClick = { text = ""; a.setQuery("") }) { Icon(Icons.Close, contentDescription = "Clear search") }
            }
        }
    }
}

@Composable
private fun PendingBanner(count: Int, a: Actions) {
    Surface(
        onClick = { a.openPending() },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 8.dp),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Alert, contentDescription = null, tint = reviewAmber)
            Spacer(Modifier.width(16.dp))
            Text(pendingTitle(count), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Monogram(host: String) {
    Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
        Text(host.firstOrNull()?.uppercase() ?: dash, style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

@Composable
private fun EntryRow(e: Entry, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(e.host.ifEmpty { dash }) },
        supportingContent = if (e.username.isEmpty()) null else ({ Text(e.username) }),
        leadingContent = { Monogram(e.host) },
        modifier = Modifier.clickable(onClick = onClick).padding(horizontal = 4.dp),
    )
}

@Composable
private fun EmptyVault(a: Actions) {
    Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text("No logins yet", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(24.dp))
        LargeFloatingActionButton(onClick = { a.openEdit(null) }) { Icon(Icons.Add, contentDescription = "Add", Modifier.size(36.dp)) }
    }
}

/** Green dot "Linked to <name>" or grey dot "Not linked", and "Synced <time>": small, always there. */
@Composable
private fun LinkStatus(linkedTo: String?, syncedAtMs: Long) {
    val context = LocalContext.current
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(vertical = 8.dp).semantics(mergeDescendants = true) {},
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(if (linkedTo != null) linkedGreen else MaterialTheme.colorScheme.outline))
                Spacer(Modifier.width(6.dp))
                Text(linkedTo?.let { "Linked to $it" } ?: "Not linked", style = MaterialTheme.typography.labelLarge)
            }
            if (syncedAtMs > 0) {
                val time = android.text.format.DateFormat.getTimeFormat(context).format(Date(syncedAtMs))
                Text("Synced $time", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

// ------------------------------------------------------------------ detail

@Composable
private fun EntryDetail(e: Entry?, confirmOpen: Boolean, a: Actions) {
    var confirm by remember { mutableStateOf(confirmOpen) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { BackArrow(a) },
                actions = {
                    if (e != null) TextButton(onClick = { a.openEdit(e.id) }, modifier = Modifier.padding(end = 4.dp)) {
                        Text("Edit", style = MaterialTheme.typography.titleSmall)
                    }
                },
            )
        },
    ) { padding ->
        if (e == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { Hint("Deleted") }
            return@Scaffold
        }
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = Gutter).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp)) {
                Monogram(e.host)
                Spacer(Modifier.width(16.dp))
                Text(e.host.ifEmpty { dash }, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
            }
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                ValueRow("Username", e.username, secret = false, a)
                HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
                ValueRow("Password", e.password, secret = true, a)
            }
            if (e.notes.isNotEmpty()) {
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    Column(Modifier.padding(horizontal = Gutter, vertical = 12.dp)) {
                        Text("Notes", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(4.dp))
                        SelectionContainer { Text(e.notes, style = MaterialTheme.typography.bodyLarge) }
                    }
                }
            }
            if (e.createdAt > 0u) {
                val date = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(e.createdAt.toLong() * 1000))
                Text("Added $date", Modifier.padding(horizontal = Gutter), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { confirm = true },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                modifier = Modifier.align(Alignment.CenterHorizontally).heightIn(min = 48.dp).widthIn(min = 160.dp),
            ) {
                Icon(Icons.Delete, contentDescription = null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Delete")
            }
        }
    }
    if (confirm && e != null) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Delete ${e.host}?") },
            confirmButton = {
                TextButton(onClick = { confirm = false; a.delete(e.id) },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}

// ----------------------------------------------------------------- pending

@Composable
private fun PendingList(pending: List<PendingSave>, a: Actions) {
    Scaffold(topBar = { TopAppBar(title = { Text(pendingTitle(pending.size)) }, navigationIcon = { BackArrow(a) }) }) { padding ->
        if (pending.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { Hint("None") }
            return@Scaffold
        }
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
            contentPadding = PaddingValues(horizontal = Gutter, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(pending, key = { it.record }) { p ->
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    Column(Modifier.padding(16.dp)) {
                        Text(p.host.ifEmpty { dash }, style = MaterialTheme.typography.titleMedium)
                        if (p.username.isNotEmpty()) {
                            Text(p.username, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Spacer(Modifier.height(12.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            updateTarget(p.matches)?.let { target ->
                                FilledTonalButton(onClick = { a.resolve(p, SaveResolution.Update(target)) }) { Text("Update") }
                            }
                            OutlinedButton(onClick = { a.resolve(p, SaveResolution.AddAsNew) }) { Text("Keep both") }
                            TextButton(onClick = { a.resolve(p, SaveResolution.Reject) },
                                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Discard") }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- settings

@Composable
private fun SettingsScreen(state: UiState, a: Actions) {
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
            SectionHeader("This vault")
            ListItem(
                headlineContent = { Text("Name") },
                trailingContent = { Text(state.vaultName ?: "", style = MaterialTheme.typography.bodyLarge) },
                modifier = Modifier.padding(horizontal = 8.dp),
            )
            ListItem(headlineContent = { Text("Device ${state.deviceId ?: "?"} of 3") }, modifier = Modifier.padding(horizontal = 8.dp))
            ListItem(
                headlineContent = { Text("Key storage") },
                trailingContent = { Text(state.keyStorage ?: "", style = MaterialTheme.typography.bodyLarge) },
                modifier = Modifier.padding(horizontal = 8.dp),
            )
            ListItem(
                headlineContent = { Text("Use for Get and Add") },
                trailingContent = { Switch(checked = state.isMain, onCheckedChange = null) },
                modifier = Modifier.selectable(selected = state.isMain, role = Role.Switch) { a.setMain(!state.isMain) }
                    .padding(horizontal = 8.dp),
            )
            Spacer(Modifier.height(32.dp))
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Button(
                    onClick = { deleting = true },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                    modifier = Modifier.heightIn(min = 48.dp).widthIn(min = 200.dp),
                ) { Text("Delete vault") }
                Hint("Your other two devices keep the vault.", Modifier.padding(top = 12.dp))
            }
        }
    }
    if (deleting) DeleteVaultDialog(onDismiss = { deleting = false }, onDelete = { deleting = false; a.deleteVault() })
}

@Composable
private fun SectionHeader(text: String) {
    Text(text, Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

/** Confirm by typing DELETE. */
@Composable
fun DeleteVaultDialog(onDismiss: () -> Unit, onDelete: () -> Unit) {
    var typed by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete vault") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("Your other two devices keep the vault.")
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
fun NoneFoundDialog(onDone: () -> Unit) {
    VultiTheme {
        AlertDialog(
            onDismissRequest = onDone,
            title = { Text("None found") },
            confirmButton = { TextButton(onClick = onDone) { Text("Done") } },
        )
    }
}
