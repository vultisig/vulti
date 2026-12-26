// Every screen of docs/APP-UI.md in Compose / Material 3, with the same
// structure and words as the iPhone and Mac apps (apple/Shared/UI).
@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.vulti.app.ui

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import android.app.Activity
import android.graphics.Bitmap
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.launch
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.vulti.app.Controller
import com.vulti.app.Screen
import com.vulti.engine.JoinProgress
import com.vulti.engine.fullSite
import com.vulti.engine.isBareName
import java.text.DateFormat
import com.vulti.engine.UnsyncedChange
import com.vulti.engine.UnsyncedList
import com.vulti.engine.newsLabel
import com.vulti.engine.unsyncedLabel
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBar
import androidx.compose.foundation.layout.consumeWindowInsets
import uniffi.vulti_ffi.FoundLogin
import uniffi.vulti_ffi.Totp
import com.vulti.engine.say
import com.vulti.engine.trn
import com.vulti.engine.tr

/**
 * The whole app: one screen at a time, as Controller says. [camera] draws the
 * live preview on the Scan screen.
 */
@Composable
fun VultiApp(
    state: UiState,
    a: Actions,
    scanTotp: @Composable ((Totp?) -> Unit) -> Unit = {},
    /** "+, Take Photo": the in-app camera (MainActivity's PhotoCamera). */
    takePhoto: @Composable () -> Unit = {},
    camera: @Composable (Modifier) -> Unit,
) {
    val homeActs = remember(a) { HomeActs(switch = { a.switchHome() }, add = { a.addAnotherVault(it) }, setColour = { a.setColour(it) }, picked = { a.colourPicked() }) }
    val homeSlide = remember { HomeSlide() }
    // The colour is the app's colour: of the vault in front while locked, of the open vault while unlocked.
    VultiTheme(state.homes.colour) { androidx.compose.runtime.CompositionLocalProvider(LocalMainOneDevice provides state.mainOneDevice, LocalUnopened provides state.homes.unopened, LocalHasWatch provides state.hasWatch,
        LocalHomes provides state.homes, LocalHomeActs provides homeActs, LocalHomeSlide provides homeSlide) {
        ColourPicker()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) { Column(Modifier.fillMaxSize()) {
            // The launch self-check (IdentityCheck): this phone's key is gone or
            // is not the one its other devices pinned. Shown on every screen.
            state.identityProblem?.let { problem ->
                Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .windowInsetsPadding(WindowInsets.statusBars).padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(problem, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center)
                    if (state.identityLost) TextButton(onClick = { a.makeNewIdentity() }) { Text(tr("Make a new key")) }
                }
            }
            Box(Modifier.weight(1f)) {
            // A new screen fades through with a slight zoom; updates to the
            // same screen (progress, results) do not animate here.
            AnimatedContent(
                targetState = state.screen,
                contentKey = ::screenKey,
                transitionSpec = {
                    (fadeIn(tween(260, delayMillis = 60)) + scaleIn(tween(260, delayMillis = 60), initialScale = 0.97f))
                        .togetherWith(fadeOut(tween(120)))
                },
                label = "screen",
            ) { s ->
            when (s) {
                Screen.Scan -> ScanScreen(camera, a)
                Screen.VaultName -> VaultNameScreen(a)
                Screen.KeyOpen -> KeyOpenScreen(a)
                is Screen.NoVault -> NoVaultScreen(s.name, a, state.watchSetup)
                is Screen.Busy -> BusyScreen(s, a, state.join)
                is Screen.ShowCode -> ShowCodeScreen(s.qr, s.title, a, state.join)
                is Screen.ShareCode -> ShareCodeScreen(s.qr, a)
                is Screen.ShareAsk -> ShareAskScreen(s.name, a)
                is Screen.RefreshAsk -> RefreshAskScreen(s.name, a)
                is Screen.Result -> ResultScreen(s, a, state.join)
                is Screen.Sharing -> SharingScreen(s, a)
                is Screen.Home -> if (state.homes.unread) StorageUnread({ a.retryStorage() }, if (state.homes.canSetAside) ({ a.setStorageAside() }) else null) else LockedHome(s, state.hasMain, a, state.sharedBy, state.openDialog == "leave",
                    state.hasOwnVault, state.sharedUpdatedMs, state.unsynced, state.noVault, state.getting, state.news)
                // A sheet that comes from a vault wears that vault's colour, whatever is in front.
                is Screen.CodeAsk -> OfHomePage(s.home) { CodeAskScreen(s, a) }
                is Screen.MemberAsk -> OfHomePage(s.ask.home) { MemberAskScreen(s, a) }
                is Screen.LoginAsk -> OfHomePage(s.ask.home) { LoginAskScreen(s, a) }
                is Screen.LockedLoginAsk -> OfHomePage(s.ask.home) { LockedLoginAskScreen(s, a) }
                is Screen.Inbox -> InboxScreen(s.arrived, s.waiting, state.connections, state.connectionsWaiting, state.inboxRefs, state.sharedBy, s.locked, state.syncedAtMs, a)
                is Screen.AddLocked -> EntryForm(s, null, locked = true, s.site, s.username, s.password, a, scanTotp,
                    // Add on a device with its own vault and shared logins: where to save it.
                    saveToChoice = if (!s.edit && state.hasOwnVault) state.sharedBy else null)
                is Screen.AddItemLocked -> ItemForm(s, null, s.kind, a, locked = true, preset = s.preset)
                is Screen.EditSharedNote -> ItemForm(s, uniffi.vulti_ffi.Entry(s.id, "", "", "", s.text, false, 0uL, 0uL, false,
                    item = uniffi.vulti_ffi.Item("note", s.title, emptyMap(), "")), "note", a, locked = true, sharedNote = true)
                Screen.VaultList -> VaultList(state, a)
                is Screen.Detail -> {
                    val e = state.entries.firstOrNull { it.id == s.id }
                    // The "Shared" switch: for every entry that can be shared; on and disabled while its kind is switched on.
                    val shared = e?.takeIf { state.sharing.canShare(it.id) }?.let { it.id in state.sharedIds }
                    val byKind = e != null && state.sharing.byKind(e.id)
                    if (e?.file != null) FileDetail(e, e.file!!.blob in state.held, s.note, state.openDialog == "delete", a, state.usedBefore[e.id] ?: 0L,
                        shared = shared, shareAll = byKind)
                    else if (e?.item?.kind == "note") NoteScreen(s, e, e.id in state.decoyIds, a, shared = shared == true, shareAll = byKind)
                    else if (e?.item != null) ItemDetail(e, e.id in state.decoyIds, state.openDialog == "delete", a, state.usedBefore[e.id] ?: 0L,
                        photos = presentPhotos(e, state.entries), shared = shared, shareAll = byKind)
                    else EntryDetail(e, e?.let { it.id in state.decoyIds }, state.openDialog == "delete", a,
                        shared = shared, shareAll = byKind, stored = e?.let { state.passkeys.of[it.id] } ?: emptyList(),
                        decoyFixed = state.decoyRetired && e != null && e.retiredAt != 0uL,
                        health = e?.let { x -> state.health?.logins?.firstOrNull { it.id == x.id } },
                        usedBefore = e?.let { state.usedBefore[it.id] } ?: 0L)
                }
                is Screen.Edit -> {
                    val old = s.id?.let { id -> state.entries.firstOrNull { it.id == id } }
                    val f = old?.file
                    val item = old?.item
                    if (f != null) FileForm(s, old, f.name, f.size.toLong(), tooLarge = false, a)
                    else if (item != null) ItemForm(s, old, item.kind, a, present = presentPhotos(old, state.entries))
                    else if (old == null && s.kind == "note") NoteScreen(s, null, false, a)
                    else if (old == null && s.kind != null) ItemForm(s, null, s.kind, a, preset = s.preset)
                    else EntryForm(s, old, locked = false, s.site, s.username, s.password, a, scanTotp)
                }
                is Screen.AddFile -> FileForm(s, null, s.name, s.size, s.tooLarge, a)
                is Screen.Preview -> PreviewScreen(state.entries.firstOrNull { it.id == s.id }, state.preview, a, s.title)
                Screen.Camera -> CameraScreen(a, takePhoto)
                Screen.Pending -> PendingList(state.pending, state.entries, a)
                is Screen.Site -> SitePage(s.host, state, a)
                is Screen.AddCode -> AddCodeScreen(s.totp, state.entries, a)
                Screen.SettingsPage -> SettingsScreen(state, a)
                Screen.SharingPage -> SharingPane(state, a)
                is Screen.SharingKind -> SharingKindList(s.kind, state, a, s.member)
                is Screen.SharingMember -> MemberSharePage(s.member, state, a)
                is Screen.BotAlways -> BotAlwaysList(s.member, state, a)
                is Screen.GrantLogins -> GrantLoginsList(s.member, s.grant, state, a)
                Screen.Health -> HealthScreen(state, a)
                Screen.ExportKey -> ExportKeyScreen(state.minPassphrase, a)
                is Screen.RemoveWatch -> ExportKeyScreen(state.minPassphrase, a, removing = s.name, two = state.twoDevices)
                Screen.AddDeviceChoice -> AddDeviceChoiceScreen(a)
                is Screen.AddWatch -> AddWatchScreen(s.why, a)
                Screen.SpareKey -> SpareKeyScreen(a)
                is Screen.NeedCode -> NeedCodeScreen(s, a)
                Screen.SaveKey -> ExportKeyScreen(state.minPassphrase, a, setup = true, one = state.oneStep != null,
                    offerPicture = state.pictureOffered, watch = state.settingUpWatch)
                Screen.KeepBackup -> KeepBackupScreen(state, a)
                Screen.SecondDevice -> SecondDeviceScreen(a)
                Screen.AddVault -> AddVaultScreen(a, state.watchSetup)
                Screen.RenameVault -> RenameVaultScreen(state.twoDevices, a, state.oneDevice)
                is Screen.CheckKey -> CheckKeyScreen(s.error, state.checkingPicture, a, state.oneStep, state.replacing)
                is Screen.CheckPassphrase -> CheckPassphraseScreen(s.text, a, state.oneStep, state.replacing)
                is Screen.EmergencyKeyCode -> EmergencyKeyScreen(s.qr, state.checkingKey, a, state.oneStep, state.keyUnconfirmed, state.settingUpWatch)
                is Screen.OpenKey -> OpenKeyScreen(s.text, a)
                Screen.ActivityPage -> ActivityScreen(state, a)
                Screen.BackupPage -> BackupScreen(state, a)
                is Screen.HelpPage -> HelpScreen(s.kind, s.topic, a)
                Screen.ImportPage -> ImportScreen(state.importSheet, a)
                Screen.CodeImportPage -> CodeImportScreen(state.codeImport, state.entries, a)
                is Screen.KeyPicture -> KeyPictureScreen(s, state.checkingKey, a, state.oneStep, state.keyUnconfirmed, state.keyWaiting, state.settingUpWatch)
                is Screen.PictureMadeOn -> PictureMadeOnScreen(s.by, s.receiving, state.checkingKey, a)
                is Screen.NoPictureHere -> NoPictureHereScreen(s.hint, a)
                is Screen.OpenPicture -> OpenPictureScreen(a)
                is Screen.RestoreOffer -> RestoreOfferScreen(s.error, a)
            }
            }
            }
        } }
    } }
}

/** Which screen this is, ignoring what it shows (Busy's steps, Home's result). */
private fun screenKey(s: Screen): Any = when (s) {
    is Screen.Detail -> "detail:${s.id}"
    is Screen.Edit -> "edit:${s.id}:${s.kind}"
    is Screen.HelpPage -> "help:${s.kind}:${s.topic}"
    is Screen.SharingKind -> "sharing:${s.kind}:${s.member ?: ""}"
    is Screen.SharingMember -> "sharing-member:${s.member}"
    is Screen.LoginAsk -> "login-ask:${s.ask.id}"
    is Screen.LockedLoginAsk -> "locked-ask:${s.ask.id}"
    else -> s::class
}

// ------------------------------------------------------------------ pieces

internal val Gutter = 16.dp

/** Every full-size button on a page has this width, on every platform. */
private val ButtonWidth = 240.dp
private val ButtonHeight = 56.dp
internal val PageButton = Modifier.width(ButtonWidth).heightIn(min = ButtonHeight)

/** What every page button does under the finger, so no tap is blind: it
 *  shrinks a little while held, on top of the ripple, and a light tick. */
@Composable
internal fun rememberPress(): Pair<MutableInteractionSource, Modifier> {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.95f else 1f, tween(if (pressed) 60 else 180), label = "press")
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(pressed) { if (pressed) haptic.performHapticFeedback(HapticFeedbackType.VirtualKey) }
    return source to Modifier.graphicsLayer { scaleX = scale; scaleY = scale }
}

/** The one prominent button of a screen. */
@Composable
internal fun Primary(text: String, onClick: () -> Unit, icon: ImageVector? = null, enabled: Boolean = true) {
    val (press, shrink) = rememberPress()
    Button(
        onClick = onClick,
        enabled = enabled,
        interactionSource = press, modifier = shrink.then(PageButton),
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
internal fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
}

/** One line saying what to do now, and an optional smaller line of help. */
@Composable
internal fun Guide(title: String?, hint: String? = null) {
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
    Quiet(tr("Cancel"), onClick)
}

/** The way out of a screen (Cancel, Not now): a gold word under the Primary, smaller than it. */
@Composable
private fun Quiet(text: String, onClick: () -> Unit, width: androidx.compose.ui.unit.Dp = ButtonWidth) {
    val (press, shrink) = rememberPress()
    TextButton(onClick = onClick, interactionSource = press, modifier = shrink.then(Modifier.width(width).heightIn(min = 48.dp))) {
        Text(text, style = MaterialTheme.typography.titleSmall)
    }
}

/** The outlined button beside or under a Primary, the same size. */
@Composable
internal fun Secondary(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
                      icon: ImageVector? = null) {
    // A plain word, no outline: an outline would echo the rounded fields and clash with them.
    val (press, shrink) = rememberPress()
    TextButton(onClick = onClick, enabled = enabled, interactionSource = press, modifier = shrink.then(modifier.then(PageButton))) {
        if (icon != null) {
            Icon(icon, contentDescription = null, Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
        }
        Text(text, style = MaterialTheme.typography.titleMedium)
    }
}

/** A word in gold with no outline (the home screen's Scan and Unlock). */
@Composable
internal fun Word(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null) {
    val (press, shrink) = rememberPress()
    TextButton(onClick = onClick, interactionSource = press, modifier = shrink.then(modifier.heightIn(min = 48.dp).widthIn(min = 120.dp))) {
        if (icon != null) {
            Icon(icon, contentDescription = null, Modifier.size(22.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
    }
}

@Composable
internal fun BackArrow(a: Actions) {
    IconButton(onClick = { a.back() }) { Icon(Icons.Back, contentDescription = tr("Back")) }
}

/** The card that groups a form's or a detail's rows. */
@Composable
internal fun RowCard(content: @Composable ColumnScope.() -> Unit) = Card(Modifier.fillMaxWidth(),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh), content = content)

/** The line between two rows of a [RowCard]. */
@Composable
internal fun RowDivider() = HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)

@Composable
private fun StatusIcon(icon: ImageVector, tint: Color) {
    // Pops in: a tick or cross is news.
    val scale = remember(icon) { Animatable(0.5f) }
    LaunchedEffect(icon) { scale.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 380f)) }
    Icon(icon, contentDescription = null, tint = tint,
        modifier = Modifier.size(80.dp).graphicsLayer { scaleX = scale.value; scaleY = scale.value })
}

internal val dash = "—"

/** The second segment of the filter pill and the label on a row. */
internal val DECOY: String get() = tr("decoy")
internal val SHARED: String get() = tr("shared")
internal val WITH_ME: String get() = tr("with me")

// -------------------------------------------------------------- vault name

/**
 * Unlock: which vault? Whatever is typed goes on to biometrics and the code:
 * the vault's name opens the vault, any other name its decoy vault, and
 * no screen, here or later, differs between the two. The field starts empty and nothing may remember what
 * is typed: `remember`, not `rememberSaveable` (no saved instance state), and a
 * password-type keyboard, which does not suggest, correct or learn words.
 */
@Composable
private fun VaultNameScreen(a: Actions) = CenteredPage {
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val go = { if (name.isNotBlank()) a.unlock(name) { error = it } }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Lock)
        Guide(tr("Unlock vault"))
    }
    // Typed as dots, like a password, so nobody looking at the screen reads it.
    SecretField(name, { name = it; error = null }, tr("Vault name"), error, last = true, onGo = go, leadingIcon = Icons.Key)
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Unlock"), go, enabled = name.isNotBlank())
        TextButton(onClick = { a.back() }, modifier = Modifier.width(ButtonWidth).heightIn(min = 48.dp)) {
            Text(tr("Cancel"), style = MaterialTheme.typography.titleSmall)
        }
    }
}

/** A round gold mark at the top of a screen: what the screen is about at a glance. */
@Composable
private fun Badge(icon: ImageVector) {
    Box(Modifier.size(84.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
        contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, Modifier.size(38.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

/**
 * Only on a phone that has no vault at all: with one, every name opens
 * something. After Unlock ([name]): create a vault with that name, which is
 * not shown and is typed once more, unseen, so a slip is caught (APP-UI.md
 * "Vault name"); this device hosts the setup. Without a typed name: Scan.
 */
@Composable
private fun NoVaultScreen(name: String?, a: Actions, watch: Boolean) = CenteredPage {
    if (name == null) {
        Guide(tr("No vault on this device"))
        Primary(tr("Scan"), { a.startScan() }, Icons.QrScan)
        CancelButton { a.back() }
        return@CenteredPage
    }
    var again by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var devices by remember { mutableStateOf<Int?>(null) }
    val chosen = devices
    if (chosen == null) {
        Guide(tr("No vault on this device"), tr("Create one with that name? Choose your setup"))
        SetupChoice(watch) { devices = it }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Secondary(tr("Scan instead"), { a.startScan() }, icon = Icons.QrScan)
            CancelButton { a.back() }
        }
        return@CenteredPage
    }
    val toSetup = { again = ""; error = null; devices = null }
    androidx.activity.compose.BackHandler(onBack = toSetup)
    val same = sameVaultName(name, again)
    val go = { if (same) a.addVault(name, chosen) { error = it } }
    Guide(tr("Type the name again"))
    SetupPictures(chosen)
    SecretField(again, { again = it; error = null }, tr("Vault name again"),
        error ?: if (again.isNotEmpty() && !same) NAMES_DIFFER else null, last = true, onGo = go)
    NameWarning()
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Create vault"), go, enabled = same)
        Quiet(tr("Back"), toSetup)
    }
}

private val NAMES_DIFFER: String get() = tr("Names don't match")

/** Under a new vault's name: it is the only way in. */
@Composable
private fun NameWarning() = Row(verticalAlignment = Alignment.CenterVertically) {
    Icon(Icons.Warning, contentDescription = null, Modifier.size(18.dp), tint = caution)
    Spacer(Modifier.width(8.dp))
    Text(tr("This name can't be recovered"), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, color = caution)
}

/** Two names typed for one vault are the same vault name (as `normalizeVaultName` gives them). */
private fun sameVaultName(x: String, y: String): Boolean =
    y.isNotBlank() && try { uniffi.vulti_ffi.normalizeVaultName(x) == uniffi.vulti_ffi.normalizeVaultName(y) } catch (e: Exception) { false }

// -------------------------------------------------------------------- scan

@Composable
private fun ScanScreen(camera: @Composable (Modifier) -> Unit, a: Actions) {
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
                Text(tr("Point at the Vulti code"), Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center)
            }
            // After a few seconds with no code: a picture emergency key is read from the image, not the camera.
            var slow by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { kotlinx.coroutines.delay(4_000); slow = true }
            if (slow) {
                Surface(shape = RoundedCornerShape(16.dp), color = Color.Black.copy(alpha = 0.6f), contentColor = Color.White) {
                    Text(tr("An emergency key picture can't be scanned. Choose the image instead."),
                        Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                }
            }
            // Choose image on the left; an equal space on the right keeps Cancel centred.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GalleryIcon { a.choosePicture() }
                Button(
                    onClick = { a.cancel() },
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                    modifier = PageButton,
                ) { Text(tr("Cancel"), style = MaterialTheme.typography.titleMedium) }
                Spacer(Modifier.size(56.dp))
            }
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
private fun BusyScreen(s: Screen.Busy, a: Actions, join: JoinProgress? = null) = CenteredPage {
    if (join != null) JoinSteps(join)
    else if (s.done) StatusIcon(Icons.CheckCircle, linkedGreen)
    else CircularProgressIndicator(Modifier.size(56.dp), strokeWidth = 5.dp)
    Guide(s.title, s.hint)
    CancelButton { a.cancel() }
}

@Composable
private fun ShowCodeScreen(qr: String, title: String, a: Actions, join: JoinProgress? = null) = CenteredPage {
    if (join != null) JoinSteps(join)
    Guide(title)
    QrCard(qr)
    CancelButton { a.cancel() }
}

/** Owner: the share QR (APP-UI.md "Sharing", "Share with a phone"). */
@Composable
private fun ShareCodeScreen(qr: String, a: Actions) = CenteredPage {
    Guide(tr("Scan with their device"), tr("Only the first time. After that it updates on its own while both have Vulti open"))
    QrCard(qr)
    // For a device that cannot scan (an agent on a server, docs/REMOTE-AGENT.md): the same code as text.
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Secondary(tr("Copy code"), { a.copy(qr, true) })
        Secondary(tr("Send code…"), { a.sendText(qr) })
    }
    Hint(tr("Keep this open until they answer."))
    CancelButton { a.cancel() }
}

/** Unlock, guest: the host's key changed; it opens the vault only with its own share. */
@Composable
private fun RefreshAskScreen(name: String, a: Actions) = CenteredPage {
    Badge(Icons.Key)
    Guide(tr("{0} will refresh its key", name))
    Hint(tr("Its key changed. It opens the vault only if it holds its part."))
    Primary(tr("Continue"), { a.answerRefresh(true) })
    Secondary(tr("Cancel"), { a.answerRefresh(false) })
}

/** Owner: a new phone scanned the share QR. */
@Composable
private fun ShareAskScreen(name: String, a: Actions) = CenteredPage {
    Guide(tr("Share with {0}?", name))
    Primary(tr("Share"), { a.answerShare(true) })
    Secondary(tr("Don't"), { a.answerShare(false) })
}

@Composable
private fun ResultScreen(s: Screen.Result, a: Actions, join: JoinProgress? = null) = CenteredPage {
    if (s.ok && join != null) JoinSteps(join)
    else if (s.ok) StatusIcon(Icons.CheckCircle, linkedGreen) else StatusIcon(Icons.Cancel, MaterialTheme.colorScheme.error)
    Guide(s.line, s.hint)
    Primary(tr("Done"), { a.home() })
}

/** The picture of shared logins going over, from the scan to its end (ShareGraph): on the phone taking them, or ([Screen.Sharing.sending]) the owner's. */
@Composable
private fun SharingScreen(s: Screen.Sharing, a: Actions) = CenteredPage {
    ShareGraph(s.progress, s.end, s.sending)
    val owner = s.progress.owner
    if (s.sending) {
        Guide(s.line ?: when (s.progress.step) {
            com.vulti.engine.ShareProgress.Step.RECEIVING -> if (s.progress.files) (if (owner == null) tr("Sending files to their phone") else tr("Sending files to {0}", owner))
                else if (owner == null) tr("Sending to their phone") else tr("Sending to {0}", owner)
            else -> if (owner == null) tr("Confirm on their phone") else tr("Confirm on {0}", owner)
        })
        if (s.end == ShareEnd.RUNNING) CancelButton { a.cancel() } else Primary(tr("Done"), { a.home() })
        return@CenteredPage
    }
    Guide(s.line ?: when (s.progress.step) {
        com.vulti.engine.ShareProgress.Step.FINDING -> if (owner == null) tr("Finding their device") else tr("Finding {0}", owner)
        com.vulti.engine.ShareProgress.Step.WAITING -> if (owner == null) tr("Tap Share on their device") else tr("Tap Share on {0}", owner)
        com.vulti.engine.ShareProgress.Step.RECEIVING -> if (s.progress.files) tr("Receiving files") else tr("Getting shared logins")
    })
    when (s.end) {
        ShareEnd.RUNNING -> CancelButton { a.cancel() }
        ShareEnd.DONE -> Primary(tr("Done"), { a.home() })
        ShareEnd.FAILED -> {
            Primary(tr("Try again"), { a.startScan() }, Icons.QrScan)
            Quiet(tr("Done"), { a.home() })
        }
    }
}

// ------------------------------------------------------------- locked home

/** Get and Add belong to the main vault; a phone without one shows only Scan and Unlock. */
@Composable
private fun LockedHome(s: Screen.Home, hasMain: Boolean, a: Actions,
                       sharedBy: String? = null, leaveOpen: Boolean = false, hasOwnVault: Boolean = true, updatedMs: Long = 0,
                       unsynced: Int = 0, noVault: Boolean = false, getting: Boolean = false, news: Int = 0) {
    // How Vulti works: opens by itself the first time, then from the (?).
    HelpOnce(HelpTopic.HowItWorks)
    // Get in use (something typed, a result showing, or the field focused): the grid fades out.
    var usingGet by remember { mutableStateOf(false) }
    val gridAlpha by animateFloatAsState(if (usingGet) 0f else 1f, tween(250), label = "grid")
    Box(Modifier.fillMaxSize()) {
        // A faint gold grid behind everything (as on Apple), edge to edge: under the insets too.
        if (gridAlpha > 0f) Lattice(Modifier.fillMaxSize().graphicsLayer { alpha = gridAlpha })
        // Shared logins are not named here: Get just finds them. A phone whose
        // only logins are shared ones has Leave under each Get result.
        LockedHomeContent(s, hasMain, a, if (hasOwnVault) null else sharedBy, leaveOpen, updatedMs, unsynced, noVault, hasOwnVault, getting, news) { usingGet = it }
        // The version and build, tiny at the foot; it steps aside with the buttons.
        if (!usingGet) Text(appVersion, Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(bottom = 4.dp)
            .semantics { contentDescription = tr("Version {0}", appVersion) },
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f))
        // The Inbox, top left: what arrived, what waits for the vault, and who is connected.
        val two = LocalHomes.current.two
        if (hasMain && !usingGet) InboxButton(unsynced + news.coerceAtLeast(0), a,
            Modifier.align(Alignment.TopStart).safeDrawingPadding().padding(4.dp))
        // The other vault's logo: whole, 64dp, its centre at 75% of the width, centred on the 128dp logo (28dp from the top). Below the Inbox.
        if (two && !usingGet && s.found == null && s.notFound == null) OtherLogo(Modifier.align(Alignment.TopStart).fillMaxWidth().safeDrawingPadding().padding(top = 60.dp))
    }
}

/**
 * The top of the home screen: the logo, the name and what Vulti is for, with How Vulti works beside it.
 * Got it on that help: its (?) is gone, and so is the line beside it.
 */
@Composable
private fun Brand(modifier: Modifier = Modifier) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier) {
        // The logo is the vault's card: the one in front, in its colour; (+) beside it, or a swipe to the other.
        FrontLogo()
        if (!HelpDone.isDone(androidx.compose.ui.platform.LocalContext.current, HelpTopic.HowItWorks)) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("A private vault for passwords, files and 2FA codes"), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f, fill = false))
            HelpButton(HelpTopic.HowItWorks)
        }
    }
}

/** Vulti's logo: the gold shield with its keyhole (as drawn in the help pictures). [paper]: the keyhole. */
@Composable
fun VultiMark(modifier: Modifier = Modifier, paper: Color = MaterialTheme.colorScheme.surface, fill: Color = MaterialTheme.colorScheme.primary) {
    val gold = fill
    androidx.compose.foundation.Canvas(modifier) {
        val k = size.minDimension / 100f
        val ox = (size.width - 100f * k) / 2f
        val oy = (size.height - 100f * k) / 2f
        fun x(v: Float) = ox + v * k
        fun y(v: Float) = oy + v * k
        val shield = androidx.compose.ui.graphics.Path().apply {
            moveTo(x(50f), y(10f)); lineTo(x(84f), y(22f)); lineTo(x(84f), y(46f))
            cubicTo(x(84f), y(68f), x(70f), y(84f), x(50f), y(92f))
            cubicTo(x(30f), y(84f), x(16f), y(68f), x(16f), y(46f))
            lineTo(x(16f), y(22f)); close()
        }
        drawPath(shield, gold)
        drawCircle(paper, radius = 8f * k, center = androidx.compose.ui.geometry.Offset(x(50f), y(48f)))
        val stem = androidx.compose.ui.graphics.Path().apply {
            moveTo(x(46f), y(52f)); lineTo(x(54f), y(52f)); lineTo(x(56.5f), y(68f)); lineTo(x(43.5f), y(68f)); close()
        }
        drawPath(stem, paper)
    }
}

@Composable
private fun LockedHomeContent(s: Screen.Home, hasMain: Boolean, a: Actions,
                              sharedBy: String?, leaveOpen: Boolean, updatedMs: Long = 0, unsynced: Int = 0,
                              noVault: Boolean = false, hasOwnVault: Boolean = true, getting: Boolean = false,
                              news: Int = 0, onUsingGet: (Boolean) -> Unit = {}) {
    if (!hasMain) {
        LaunchedEffect(Unit) { onUsingGet(false) }
        // Laid out as with a vault (the logo 28dp from the top, the buttons at the foot), so nothing moves once one is added.
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = Gutter),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
                Brand(Modifier.widthIn(max = 480.dp).padding(top = 28.dp, bottom = 16.dp))
            }
            Box(Modifier.fillMaxWidth().padding(bottom = 24.dp), contentAlignment = Alignment.Center) {
                // Known to hold no vault: Scan and Add vault. It may hold one: Scan and Unlock
                // (an unknown name in Unlock offers to create that vault).
                UnlockButtons(null, a, addVault = noVault, unlock = !noVault)
            }
        }
        return
    }
    val asked = s.found?.site ?: s.notFound ?: ""
    var site by rememberSaveable(s) { mutableStateOf(asked) }
    val focus = LocalFocusManager.current
    val get = {
        if (site.isNotBlank() && !getting) { focus.clearFocus(); a.get(site) }
    }
    // Get held searches what the decoy vault shows (docs/APP-UI.md "Locked home"), so a Get
    // someone watches answers as the decoy will. The tap its release makes is not a Get too.
    val getPress = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val holdMs = androidx.compose.ui.platform.LocalViewConfiguration.current.longPressTimeoutMillis
    val haptic = LocalHapticFeedback.current
    var held by remember { mutableStateOf(false) }
    val getHeld by androidx.compose.runtime.rememberUpdatedState {
        if (site.isNotBlank() && !getting) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            focus.clearFocus(); a.get(site, decoy = true)
        }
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
    val getTapped = { if (held) held = false else get() }
    // A result belongs to the site it was asked for.
    val current = site.trim().equals(asked, ignoreCase = true)
    // While searching or showing a result the unlock buttons step aside; a
    // tap on empty space ends both and gives them back.
    var searching by remember { mutableStateOf(false) }
    val showingResult = current && (s.found != null || s.notFound != null)
    val usingGet = site.isNotEmpty() || showingResult || searching
    LaunchedEffect(usingGet) { onUsingGet(usingGet) }
    // Back does the same before it leaves the app, and so does closing the keyboard on an empty field.
    androidx.activity.compose.BackHandler(usingGet) { focus.clearFocus(); site = "" }
    val keyboard = WindowInsets.isImeVisible
    var hadKeyboard by remember { mutableStateOf(false) }
    LaunchedEffect(keyboard) {
        if (hadKeyboard && !keyboard && site.isEmpty()) focus.clearFocus()
        hadKeyboard = keyboard
    }
    Column(
        Modifier.fillMaxSize()
            .pointerInput(showingResult) {
                detectTapGestures(onTap = { focus.clearFocus(); if (showingResult) site = "" })
            }
            .safeDrawingPadding().padding(horizontal = Gutter),
    ) {
        // Get and dismiss: the logo and buttons step aside, the result rises in.
        val topPad by animateDpAsState(if (showingResult) 72.dp else 28.dp, tween(320), label = "top")
        val shownFound = s.found?.takeIf { current }
        val shownNone = s.notFound?.takeIf { current }
        // Kept while a result fades out.
        var lastFound by remember { mutableStateOf(shownFound) }
        var lastNone by remember { mutableStateOf(shownNone) }
        if (shownFound != null) lastFound = shownFound
        if (shownNone != null) lastNone = shownNone
        // The Get field stays put; results open below it. Found cards scroll
        // on their own under the field, so the page itself does not scroll then.
        val scrollingFound = shownFound != null
        val foundScroll = rememberScrollState()
        // Scrolling the cards puts the keyboard away.
        LaunchedEffect(foundScroll.isScrollInProgress) { if (foundScroll.isScrollInProgress) focus.clearFocus() }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 480.dp).then(if (scrollingFound) Modifier else Modifier.verticalScroll(rememberScrollState()))
                    .padding(top = topPad, bottom = if (scrollingFound) 0.dp else 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // What Vulti is, while Get isn't in use: searching, only the field and Get stay.
                AnimatedVisibility(!usingGet,
                    enter = fadeIn(tween(320)) + expandVertically(tween(320)),
                    exit = fadeOut(tween(200)) + shrinkVertically(tween(320))) {
                    Brand(Modifier.padding(bottom = 56.dp))
                }
                Row(verticalAlignment = Alignment.Top) {
                    OutlinedTextField(
                        value = site,
                        onValueChange = { site = it },
                        // Get is what the home screen is for: the biggest field and the filled button.
                        modifier = Modifier.weight(1f).heightIn(min = 64.dp).onFocusChanged { searching = it.isFocused },
                        textStyle = MaterialTheme.typography.titleMedium,
                        placeholder = { Text(tr("Site, App or File"), style = MaterialTheme.typography.titleMedium) },
                        leadingIcon = { Icon(Icons.Search, contentDescription = null, Modifier.size(26.dp)) },
                        colors = OutlinedTextFieldDefaults.colors(
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                        ),
                        trailingIcon = if (site.isEmpty()) null else {
                            { IconButton(onClick = { site = "" }) { Icon(Icons.Close, contentDescription = tr("Clear")) } }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(32.dp),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Uri, imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { get() }),
                    )
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.width(androidx.compose.foundation.layout.IntrinsicSize.Max),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        // Greyed while this site's result is showing: it has already been got.
                        Button(onClick = getTapped, enabled = site.isNotBlank() && !showingResult && !getting,
                            interactionSource = getPress,
                            modifier = Modifier.height(64.dp).widthIn(min = 96.dp).fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 26.dp)) {
                            // A spinner in place of the word while the Get runs.
                            Box(contentAlignment = Alignment.Center) {
                                Text(tr("Get"), style = MaterialTheme.typography.titleMedium,
                                    modifier = Modifier.graphicsLayer { alpha = if (getting) 0f else 1f })
                                if (getting) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp,
                                    color = LocalContentColor.current)
                            }
                        }
                        // Add while locked; gone while searching (focused, text typed or a result showing).
                        AnimatedVisibility(!usingGet, enter = fadeIn(tween(250)), exit = fadeOut(tween(200))) {
                            // Filled, Get's size and shape, so the grid doesn't show through it.
                            LockedAddMenu(a, hasOwnVault) { open ->
                                Button(onClick = { focus.clearFocus(); open() },
                                    modifier = Modifier.height(64.dp).fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
                                    Icon(Icons.Add, contentDescription = tr("Add"), Modifier.size(28.dp))
                                }
                            }
                        }
                    }
                    // Kept in place (so the field doesn't widen), faded while Get is in use.
                    val helpAlpha by animateFloatAsState(if (usingGet) 0f else 1f, tween(250), label = "help")
                    val helpGone = HelpDone.isDone(androidx.compose.ui.platform.LocalContext.current, HelpTopic.WhileLocked)
                    Box(Modifier.height(64.dp).then(if (helpGone) Modifier else Modifier.width(48.dp)).graphicsLayer { alpha = helpAlpha },
                        contentAlignment = Alignment.Center) {
                        if (helpAlpha > 0f) HelpButton(HelpTopic.WhileLocked)
                    }
                }
                AnimatedVisibility(shownFound != null,
                    modifier = if (scrollingFound) Modifier.weight(1f, fill = false) else Modifier,
                    enter = fadeIn(tween(320, delayMillis = 80)) + slideInVertically(tween(320, delayMillis = 80)) { it / 8 },
                    exit = fadeOut(tween(180))) {
                  // The cards scroll under the field; a tap between them is not a tap on empty space.
                  Column(
                      (if (scrollingFound) Modifier.verticalScroll(foundScroll) else Modifier)
                          .pointerInput(Unit) { detectTapGestures { } }.padding(bottom = 16.dp),
                      verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    val found = lastFound ?: return@Column
                    // One login: its card. Several: their usernames, each opening its card.
                    var picked by remember(found) { mutableStateOf<Int?>(null) }
                    val one = found.logins.singleOrNull() ?: picked?.let { found.logins.getOrNull(it) }
                    // Back from a login goes to the list.
                    androidx.activity.compose.BackHandler(picked != null && shownFound != null) { picked = null }
                    if (one != null) {
                        if (found.logins.size > 1) {
                            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { picked = null }
                                .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.ChevronLeft, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Text(trn(found.logins.size, "{0} logins"), style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.primary)
                            }
                        }
                        FoundCard(one, a)
                    } else {
                        FoundList(found.logins) { picked = it }
                    }
                    // Only shared logins here: who shared them, and Leave, under what Get found.
                    sharedBy?.let { from -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { SharedByLine(from, leaveOpen, a, updatedMs) } }
                  }
                }
                AnimatedVisibility(shownNone != null,
                    enter = fadeIn(tween(320, delayMillis = 80)) + slideInVertically(tween(320, delayMillis = 80)) { it / 4 },
                    exit = fadeOut(tween(180))) {
                    val none = lastNone ?: ""
                    // Room under the field, two quiet lines, then Add as a word (like Unlock).
                    Column(Modifier.padding(top = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(tr("None found"), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                        if (isBareName(none)) {
                            Hint(tr("Try the full site, e.g. {0}", fullSite(none)), Modifier.padding(top = 4.dp))
                        }
                        Word(tr("Add"), { a.openAddLocked(fullSite(none)) }, Modifier.padding(top = 12.dp), icon = Icons.Add)
                        // Only shared logins here: who shared them, and Leave.
                        sharedBy?.let { from -> Box(Modifier.padding(top = 20.dp)) { SharedByLine(from, leaveOpen, a, updatedMs) } }
                    }
                }
            }
        }
        AnimatedVisibility(!usingGet && !WindowInsets.isImeVisible,
            enter = fadeIn(tween(250)) + slideInVertically(tween(250)) { it / 4 },
            exit = fadeOut(tween(200)) + slideOutVertically(tween(200)) { it / 4 }) {
            Box(Modifier.fillMaxWidth().padding(bottom = 24.dp), contentAlignment = Alignment.Center) {
                // Only shared logins here: Get leads, then Scan and Add vault in place of Unlock.
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    UnlockButtons(s.note, a, addVault = !hasOwnVault, unlock = hasOwnVault, getAbove = true)
                    if (LocalUnopened.current) RemoveUnopened { a.removeUnopened() }
                }
            }
        }
    }
}

/**
 * "Shared by <name> · Updated <time>" and Leave, confirmed: under "with me", and at the foot of How
 * Vulti works on a phone with no vault of its own. [updatedMs]: when the owner's logins last came,
 * by a scan or automatic sync, whether or not anything changed (0: not known, no time shown).
 */
@Composable
internal fun SharedByLine(from: String, openAtStart: Boolean, a: Actions, updatedMs: Long = 0) {
    var confirm by remember { mutableStateOf(openAtStart) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        val updated = if (updatedMs > 0) " · " + tr("Updated {0}", android.text.format.DateUtils.formatSameDayTime(updatedMs, System.currentTimeMillis(),
            java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)) else ""
        Text(tr("Shared by {0}", from) + updated, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        TextButton(onClick = { confirm = true },
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
            Text(tr("Leave"), style = MaterialTheme.typography.labelLarge)
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(tr("Remove the shared logins from this device?")) },
            confirmButton = {
                TextButton(onClick = { confirm = false; a.leave() },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(tr("Leave")) }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(tr("Cancel")) } },
        )
    }
}

/** A fixed value in a form: a small label over the value. */
@Composable
internal fun FixedRow(label: String, value: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(2.dp))
        Text(value.ifEmpty { "—" }, style = MaterialTheme.typography.bodyLarge)
    }
}

/**
 * "<site> 2FA" (SPEC.md 6.23): another device of the vault just did a Get
 * of this login. Show code is this device's approval; the code shows until
 * Done, then is gone. With a code field waiting there: Share (fills it and
 * closes) and Show code; back declines.
 */
@Composable
private fun OfHomePage(home: Int, content: @Composable () -> Unit) =
    OfHome(home) { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) { content() } }

/**
 * Every request another device, member or bot makes of this one: centred, a
 * headline in the vault's colour (with two vaults, that vault's logo before
 * it), who or what under it, the choices if there are any, then the buttons,
 * a Primary with Secondary ones under it.
 */
@Composable
internal fun RequestPage(title: String, detail: String = "", notes: List<String> = emptyList(), home: Int,
                         content: (@Composable ColumnScope.() -> Unit)? = null, buttons: @Composable ColumnScope.() -> Unit) = CenteredPage {
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(32.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val homes = LocalHomes.current
                if (homes.two) HomeLogo(homes.colourOf(home), Modifier.size(22.dp))
                Text(title, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary, textAlign = TextAlign.Center)
            }
            if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center)
            notes.forEach { Hint(it) }
        }
        if (content != null) Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp), content = content)
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp), content = buttons)
    }
}

@Composable
private fun CodeAskScreen(s: Screen.CodeAsk, a: Actions) {
    val code = s.code
    val show = if (s.cvv) tr("Show CVV") else tr("Show code")
    RequestPage(s.host, listOf(s.username, if (s.cvv) "CVV" else "2FA").filter { it.isNotEmpty() }.joinToString(" · "), home = s.home,
        content = if (code == null && !s.failed) null else ({
            if (code != null) Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                TotpRow(code, a, large = true)
            } else Hint(if (s.cvv) tr("No CVV here for this card. It comes after this device's next unlock.")
                else tr("No code here for this login. It comes after this device's next unlock."))
        })) {
        if (s.back && !s.failed) {
            // A code field waits on the other device: Share fills it there and closes; back declines.
            Primary(tr("Share"), { a.shareCode(s.host, s.username) })
            if (code == null) Secondary(show, { a.showCode(s.host, s.username) })
        } else {
            if (code == null && !s.failed) Primary(show, { a.showCode(s.host, s.username) })
            Secondary(tr("Done"), { a.home() })
        }
    }
}

/**
 * A member asks for a shared login's code (SPEC.md 6.30; APP-UI.md "A
 * member's ask"): Share (this device's approval) sends it and closes; back declines.
 */
@Composable
private fun MemberAskScreen(s: Screen.MemberAsk, a: Actions) {
    val ask = s.ask
    val status = s.status
    RequestPage(if (s.second) tr("Share the 2FA code with {0}?", ask.member) else if (ask.agent.isEmpty()) tr("{0} asks for the 2FA code", ask.member)
            else tr("{0}'s agent asks for the 2FA code", ask.member),
        listOf(ask.host, ask.username).filter { it.isNotEmpty() }.joinToString(" · "), home = ask.home,
        content = status?.let { line -> { Hint(line) } }) {
        if (status != null) Secondary(tr("Done"), { a.home() })
        else {
            Primary(tr("Share"), { a.sendAskCode(ask.id) })
            // As back does.
            Secondary(tr("Decline"), { a.declineAsk(ask.id) })
        }
    }
}

/** A file found by Get while locked: its name only. Opening it needs a full unlock. */
/** A login Get found, as a card: its site, then username, password, notes and 2FA code with Copy. */
@Composable
private fun FoundCard(c: FoundLogin, a: Actions) {
    val fileName = c.file
    if (fileName != null) {
        // A file someone shared with this device comes with its key: Open and Save… in place of "Unlock to open".
        val ref = c.fileRef
        if (c.shared && ref != null) SharedFileCard(c, ref, a) else FileCard(c.site, fileName) { a.startUnlock() }
        return
    }
    // A copy from it counts as a use (APP-UI.md "Locked home"): logins of this device's own vault.
    val a = if (c.shared) a else object : Actions by a {
        override fun copy(text: String, secret: Boolean) { a.copy(text, secret); a.usedLogin(c.site, c.username) }
        override fun revealed() = a.usedLogin(c.site, c.username)
    }
    // Shown: a code in pieces goes to the other device now; the card says whether one took it.
    var sent by remember(c) { mutableStateOf<Boolean?>(null) }
    if (!c.shared && (c.totp?.piece?.toInt() ?: 0) != 0) LaunchedEffect(c) { a.pickedLogin(c) { sent = it } }
    c.card?.let { card -> PaymentCard(c, card, a, sent); return }
    c.item?.let { item -> FoundItemCard(c, item, a); return }
    // Taps on a card stay on the card.
    Card(Modifier.fillMaxWidth().pointerInput(Unit) { detectTapGestures { } },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        // A standalone code has no username/password; show only the code.
        val standalone = c.username.isEmpty() && c.password.isEmpty() && c.totp != null
        Row(Modifier.fillMaxWidth().padding(start = Gutter, end = 4.dp, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(c.site, Modifier.weight(1f, fill = false).padding(top = 8.dp),
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            if (c.recent) RecentMark(Modifier.padding(start = 6.dp, top = 8.dp))
            // From the logins someone shared: an Edit goes to them.
            if (c.shared) Box(Modifier.padding(start = 8.dp, top = 8.dp)) { SharedLabel() }
            Spacer(Modifier.weight(1f))
            if (!standalone) {
                TextButton(onClick = { a.editLocked(c) }) {
                    Text(tr("Edit"), style = MaterialTheme.typography.titleSmall)
                }
            }
        }
        if (!standalone) {
            ValueRow(tr("Username"), c.username, secret = false, a)
            RowDivider()
            ValueRow(tr("Password"), c.password, secret = true, a)
            if (c.notes.isNotEmpty()) {
                RowDivider()
                ValueRow(tr("Notes"), c.notes, secret = false, a)
            }
        }
        c.totp?.let { code ->
            if (!standalone) RowDivider()
            TotpRow(code, a, sent = sent)
        }
        // Shared with this device: the login needs a code only its owner has.
        if (c.ownerCode) {
            RowDivider()
            OwnerCodeRow(c, a)
        }
    }
}

/**
 * A payment card Get found (SPEC.md 6.24): its title, then holder, number
 * (masked, with reveal) and expiry with Copy, and its CVV, which shows on
 * another device of the vault ([sent]: whether one took this Get's piece).
 */
@Composable
private fun PaymentCard(c: FoundLogin, card: uniffi.vulti_ffi.FoundCard, a: Actions, sent: Boolean?) {
    Card(Modifier.fillMaxWidth().pointerInput(Unit) { detectTapGestures { } },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Row(Modifier.fillMaxWidth().padding(start = Gutter, end = 4.dp, top = 12.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.CreditCard, contentDescription = null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            Text(c.site, Modifier.padding(start = 8.dp).weight(1f, fill = false),
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            if (c.recent) RecentMark(Modifier.padding(start = 6.dp))
            // A card someone shared with this device: view only, and no CVV row (it has no piece of it).
            if (c.shared) Box(Modifier.padding(start = 8.dp)) { SharedLabel() }
        }
        if (card.holder.isNotEmpty()) {
            ValueRow(tr("Cardholder"), card.holder, secret = false, a)
            RowDivider()
        }
        ValueRow(tr("Number"), card.number, secret = true, a, shown = spacedCardNumber(card.number))
        if (card.expiry.isNotEmpty()) {
            RowDivider()
            ValueRow(tr("Expiry"), card.expiry, secret = false, a)
        }
        c.totp?.let { cvv ->
            RowDivider()
            TotpRow(cvv, a, sent = sent)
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
private fun FoundItemCard(c: FoundLogin, item: uniffi.vulti_ffi.FoundItem, a: Actions) {
    val kind = com.vulti.engine.Items.kind(item.kind)
    Card(Modifier.fillMaxWidth().pointerInput(Unit) { detectTapGestures { } },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Row(Modifier.fillMaxWidth().padding(start = Gutter, end = 4.dp, top = 12.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(itemIcon(item.kind), contentDescription = null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            Text(c.site, Modifier.padding(start = 8.dp).weight(1f, fill = false),
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            if (c.recent) RecentMark(Modifier.padding(start = 6.dp))
            // Shared with this device (SPEC.md 6.11): a note's Edit goes to its owner; the other items are view only.
            if (c.shared) Box(Modifier.padding(start = 8.dp)) { SharedLabel() }
            Spacer(Modifier.weight(1f))
            if (c.shared && item.kind == "note" && c.id.isNotEmpty()) {
                TextButton(onClick = { a.editSharedNote(c) }) { Text(tr("Edit"), style = MaterialTheme.typography.titleSmall) }
            }
        }
        val rows = kind?.fields.orEmpty().mapNotNull { f -> item.fields[f.key]?.takeIf { it.isNotEmpty() }?.let { f to it } }
        rows.forEachIndexed { i, (f, v) ->
            if (i > 0) RowDivider()
            ValueRow(say(f.label), v, secret = f.secret, a, shown = if (v in f.choices) say(v) else v)
        }
        if (c.notes.isNotEmpty()) {
            if (rows.isNotEmpty()) RowDivider()
            ValueRow(if (item.kind == "note") tr("Note") else tr("Notes"), c.notes, secret = false, a)
        }
        // A shared SSH key is its public key only: this device has no vault to unlock for the rest.
        if (item.kind == "ssh" && !c.shared) {
            if (rows.isNotEmpty()) RowDivider()
            Column(Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 10.dp)) {
                Text(tr("Private key"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(2.dp))
                Text(tr("Unlock to see it"), style = MaterialTheme.typography.bodyLarge)
            }
        }
        if (item.kind == "wifi") {
            // Show QR and Join, as on the network's detail.
            val wifi = remember(item) { uniffi.vulti_ffi.Item(item.kind, c.site, item.fields) }
            if (uniffi.vulti_ffi.wifiQr(wifi) != null) {
                if (rows.isNotEmpty()) RowDivider()
                Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                    WifiActions(wifi, c.site)
                }
            }
        }
    }
}

/** A shared login's one-time code, which only its owner has: that it is needed, never a code. */
@Composable
private fun OwnerCodeRow(c: FoundLogin, a: Actions) {
    // Ask for code (SPEC.md 6.30): the owner's devices answer; the code lives here only until it runs out.
    var askId by remember(c.site, c.username) { mutableStateOf<String?>(null) }
    var ask by remember(c.site, c.username) { mutableStateOf<com.vulti.engine.MyAsk?>(null) }
    var nowSec by remember { mutableStateOf(System.currentTimeMillis() / 1000) }
    askId?.let { id ->
        LaunchedEffect(id) {
            while (true) { ask = a.myAsk(id); nowSec = System.currentTimeMillis() / 1000; kotlinx.coroutines.delay(500) }
        }
    }
    val owner = a.sharedByName()
    val current = ask?.current(nowSec)
    Column(Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 10.dp)) {
        Text(tr("One-time code"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(2.dp))
        val state = ask?.state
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
                Text(if (owner.isEmpty()) tr("Asking the owner's devices. Open Vulti on one of them.") else tr("Asking {0}'s devices. Open Vulti on one of them.", owner), style = MaterialTheme.typography.bodyMedium)
            }
            else -> {
                Text(when (state) {
                    com.vulti.engine.MyAsk.State.GIVEN -> tr("Expired.")
                    com.vulti.engine.MyAsk.State.DECLINED -> if (owner.isEmpty()) tr("The owner declined.") else tr("{0} declined.", owner)
                    com.vulti.engine.MyAsk.State.ENDED -> if (owner.isEmpty()) tr("No answer. Ask the owner to open Vulti, then try again.")
                        else tr("No answer. Ask {0} to open Vulti, then try again.", owner)
                    else -> tr("Needed. Only the owner has it")
                }, style = MaterialTheme.typography.bodyLarge)
                TextButton({ askId = a.askOwnerCode(c.site, c.username); ask = askId?.let { a.myAsk(it) } }) { Text(tr("Ask for code")) }
            }
        }
    }
}

/** A list row's line for a shared login that needs the owner's one-time code. */
private val OWNER_CODE_LINE: String get() = tr("Needs a 2FA code from the owner")

/**
 * Several logins Get found: one row each, the username (and the site when
 * they differ); a tap opens its card. Those in Recent are a group of their
 * own, "Recent", with a space before "All" and the rest (APP-UI.md "Recent groups").
 */
@Composable
private fun FoundList(logins: List<FoundLogin>, open: (Int) -> Unit) {
    val sites = logins.map { it.site }.distinct().size > 1
    val recent = logins.indices.filter { logins[it].recent }
    val rest = logins.indices.filter { !logins[it].recent }
    if (recent.isEmpty() || rest.isEmpty()) return FoundCard(logins, logins.indices.toList(), sites, open)
    Column {
        RecentGroupHeader(recent = true)
        FoundCard(logins, recent, sites, open)
        Spacer(Modifier.height(RECENT_GROUP_GAP))
        RecentGroupHeader(recent = false)
        FoundCard(logins, rest, sites, open)
    }
}

@Composable
private fun FoundCard(logins: List<FoundLogin>, shown: List<Int>, sites: Boolean, open: (Int) -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        shown.forEachIndexed { n, i ->
            val c = logins[i]
            if (n > 0) RowDivider()
            val card = c.card
            val item = c.item
            val name = if (card != null || item != null) c.site else c.file ?: c.username.ifEmpty { if (c.totp != null && c.password.isEmpty()) tr("2FA code") else tr("(no username)") }
            Row(Modifier.fillMaxWidth().clickable { open(i) }.padding(start = Gutter, end = 12.dp, top = 14.dp, bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically) {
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
                        if (c.shared) Box(Modifier.padding(start = 8.dp)) { SharedLabel() }
                    }
                    if (item != null) Text(com.vulti.engine.Items.kind(item.kind)?.name?.let(::say) ?: tr("Item"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else if (card != null) Text(tr("Card ending {0}", card.number.filter { it.isDigit() }.takeLast(4)),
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
                    if (c.ownerCode) Text(OWNER_CODE_LINE, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/**
 * A file someone shared with this device (APP-UI.md "Sharing", "A shared
 * file"): its label with the "shared" pill, the file name, its type and
 * size, and Open and Save…, with no unlock and no Edit. Until the file
 * itself has arrived both are disabled under "Not on this device yet"; the
 * line and the buttons change by themselves when it does.
 */
@Composable
private fun SharedFileCard(c: FoundLogin, ref: uniffi.vulti_ffi.FileRef, a: Actions) {
    var here by remember(ref.blob) { mutableStateOf(a.sharedFileHere(ref)) }
    if (!here) LaunchedEffect(ref.blob) {
        while (!here) { kotlinx.coroutines.delay(1_000); here = a.sharedFileHere(ref) }
    }
    var note by remember(ref.blob) { mutableStateOf<String?>(null) }
    Card(Modifier.fillMaxWidth().pointerInput(Unit) { detectTapGestures { } },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Row(Modifier.padding(start = Gutter, end = Gutter, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(c.site, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            Box(Modifier.padding(start = 8.dp)) { SharedLabel() }
        }
        Row(Modifier.padding(horizontal = Gutter, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.File, contentDescription = null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            Column {
                Text(ref.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                Text(com.vulti.engine.fileLine(ref), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        (if (here) note else a.sharedByName().let { owner ->
            if (owner.isEmpty()) tr("Not on this device yet. It arrives when the owner has Vulti open")
            else tr("Not on this device yet. It arrives when {0} has Vulti open", owner)
        })?.let {
            Text(it, Modifier.padding(start = Gutter, end = Gutter, bottom = 10.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        RowDivider()
        Row(Modifier.fillMaxWidth()) {
            TextButton(onClick = { note = null; a.openSharedFile(ref) { note = it } }, enabled = here,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("Open"), style = MaterialTheme.typography.titleSmall) }
            TextButton(onClick = { a.exportSharedFile(ref) }, enabled = here,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("Save…"), style = MaterialTheme.typography.titleSmall) }
        }
    }
}

@Composable
private fun FileCard(label: String, fileName: String, unlock: () -> Unit) {
    Card(Modifier.fillMaxWidth().pointerInput(Unit) { detectTapGestures { } },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Text(label, Modifier.padding(start = Gutter, end = Gutter, top = 12.dp),
            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        Row(Modifier.padding(horizontal = Gutter, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.File, contentDescription = null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            Text(fileName, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
        }
        RowDivider()
        TextButton(onClick = unlock, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Icon(Icons.Lock, contentDescription = null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(tr("Unlock to open"), style = MaterialTheme.typography.titleSmall)
        }
    }
}

/** Scan another device's code (primary), or Unlock to show one for another phone. */
@Composable
private fun UnlockButtons(note: String?, a: Actions, addVault: Boolean = false, unlock: Boolean = true,
                          getAbove: Boolean = false) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        note?.let { Hint(it, Modifier.padding(bottom = 24.dp)) }
        // No vault: Scan (to join one), then Add vault under it, the one filled button.
        // With Get above (shared logins), Get leads and Add vault is a word after Scan.
        val primary = addVault && !unlock && !getAbove
        // Get above is the lead; unlocking is the way to the full list.
        // Plain gold words, no outline: they sit quietly under the search field.
        // A one-device main vault: Unlock (with the picture key) leads; Scan is for the code, the backup.
        val keyFirst = unlock && LocalMainOneDevice.current
        if (keyFirst) Word(tr("Unlock"), { a.startUnlock() }, icon = Icons.Lock)
        Word(tr("Scan"), { a.startScan() }, if (keyFirst) Modifier.padding(top = 4.dp) else Modifier, icon = Icons.QrScan)
        if (primary) Box(Modifier.padding(top = 8.dp)) { Primary(tr("Add vault"), { a.openAddVault() }, Icons.Add) }
        // No vault here (unlock false): nothing to unlock.
        if (unlock && !keyFirst) Word(tr("Unlock"), { a.startUnlock() }, Modifier.padding(top = 4.dp), icon = Icons.Lock)
        // A device with no vault can host a new one (any device can host setup).
        if (addVault && !primary) Word(tr("Add vault"), { a.openAddVault() }, Modifier.padding(top = 4.dp), icon = Icons.Add)
        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            // No vault: the buttons say it all.
            // The explainer goes with the (?): once its Got it is pressed, both are gone for good.
            if (unlock && !HelpDone.isDone(androidx.compose.ui.platform.LocalContext.current, HelpTopic.Unlocking)) Hint(if (LocalHasWatch.current) tr("Unlock with your watch") else if (LocalMainOneDevice.current) tr("Unlock with your key") else tr("Scan a Vulti code, or Unlock to show one"))
            HelpButton(HelpTopic.Unlocking)
        }
    }
}

// -------------------------------------------------------- unsynced changes

/**
 * What the Inbox says under its pending list, one short line each. [own]: something for this
 * phone's own vault is listed or counted; [sharedFrom]: saves for the owner of the shared logins are listed ("": the name is not known).
 */
internal fun pendingLines(oneDevice: Boolean, own: Boolean, sharedFrom: String?): List<String> = buildList {
    if (own) {
        add(tr("Not in your vault on this phone yet."))
        add(if (oneDevice) tr("Open the vault with your key to save them.") else tr("Unlock with one of your other devices to save them."))
    }
    if (sharedFrom != null) {
        add(if (sharedFrom.isEmpty()) tr("Saved for their owner.") else tr("Saved for {0}.", sharedFrom))
        add(if (sharedFrom.isEmpty()) tr("Sent when their owner's device is unlocked nearby, or scan their owner's share code.")
            else tr("Sent when {0}'s device is unlocked nearby, or scan {1}'s share code.", sharedFrom, sharedFrom))
    }
}

/** [quiet]: already in the vault, on another device: nothing waits, so no amber. */
@Composable
internal fun UnsyncedGroup(changes: List<UnsyncedChange>, lines: List<String>, quiet: Boolean = false) {
    Card(Modifier.fillMaxWidth().widthIn(max = 480.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        changes.forEachIndexed { i, c ->
            if (i > 0) HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(c.title ?: tr("Saved change"), style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    if (c.username.isNotEmpty()) {
                        Text(c.username, style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                }
                Column(Modifier.padding(start = 12.dp), horizontalAlignment = Alignment.End) {
                    if (c.site != null) {
                        Text(c.what, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = if (quiet) MaterialTheme.colorScheme.onSurfaceVariant else caution)
                    }
                    if (c.atMs > 0) {
                        // A copy without its note: when it came here, not when it was saved.
                        Text(if (c.kind == "carried") tr("Came {0}", ago(c.atMs)) else ago(c.atMs), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) { lines.forEach { Hint(it) } }
}


/** A labelled value with Copy; a secret is masked until revealed. */
/** A card number as printed on the card: groups of four, Amex 4-6-5. Display only; copies stay digits. */
internal fun spacedCardNumber(number: String): String {
    val d = number.filter(Char::isDigit)
    if (d.length == 15 && (d.startsWith("34") || d.startsWith("37"))) return "${d.substring(0, 4)} ${d.substring(4, 10)} ${d.substring(10)}"
    return d.chunked(4).joinToString(" ")
}

@Composable
internal fun ValueRow(label: String, value: String, secret: Boolean, a: Actions, shown: String = value) {
    var reveal by remember(value) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = Gutter, end = 4.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(2.dp))
            when {
                value.isEmpty() -> Text(dash, style = MaterialTheme.typography.bodyLarge)
                secret && !reveal -> Text("••••••••••", style = MaterialTheme.typography.bodyLarge, fontFamily = FontFamily.Monospace)
                secret -> SelectionContainer { Text(shown, style = MaterialTheme.typography.bodyLarge, fontFamily = FontFamily.Monospace) }
                else -> SelectionContainer { Text(shown, style = MaterialTheme.typography.bodyLarge) }
            }
        }
        if (secret && value.isNotEmpty()) {
            IconButton(onClick = { if (!reveal) a.revealed(); reveal = !reveal }) {
                Icon(if (reveal) Icons.VisibilityOff else Icons.Visibility, contentDescription = if (reveal) tr("Hide") else tr("Reveal"))
            }
        }
        IconButton(onClick = { a.copy(value, secret) }, enabled = value.isNotEmpty()) {
            Icon(Icons.Copy, contentDescription = tr("Copy {0}", inSentence(label)))
        }
    }
}

// ------------------------------------------------------------ emergency key

/**
 * A field typed like a vault name: dots with an eye, a password keyboard that
 * suggests, corrects and learns nothing, and `remember` only.
 */
@Composable
private fun SecretField(value: String, onChange: (String) -> Unit, placeholder: String, error: String? = null,
                        last: Boolean = false, onGo: () -> Unit = {}, leadingIcon: ImageVector? = null) {
    var reveal by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.widthIn(max = 400.dp).fillMaxWidth().heightIn(min = 64.dp),
        textStyle = MaterialTheme.typography.titleMedium,
        placeholder = { Text(placeholder, style = MaterialTheme.typography.titleMedium) },
        leadingIcon = leadingIcon?.let { { Icon(it, contentDescription = null, Modifier.size(24.dp)) } },
        trailingIcon = {
            IconButton(onClick = { reveal = !reveal }) {
                Icon(if (reveal) Icons.VisibilityOff else Icons.Visibility, contentDescription = if (reveal) tr("Hide") else tr("Show"))
            }
        },
        visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
        colors = OutlinedTextFieldDefaults.colors(
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            errorContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
        ),
        shape = RoundedCornerShape(32.dp),
        singleLine = true,
        isError = error != null,
        supportingText = error?.let { { Text(it) } },
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false,
            keyboardType = KeyboardType.Password, imeAction = if (last) ImeAction.Go else ImeAction.Next),
        keyboardActions = KeyboardActions(onGo = { onGo() }),
    )
}

/** What the export form and the picture screen say about the picture. */
val PICTURE_WARNING: String get() = tr("With one of your devices, this picture opens the vault. Keep it off your devices.")
val QR_WARNING: String get() = tr("With its passphrase and one of your devices, this opens the vault. Keep it off your devices.")
val ONE_QR_WARNING: String get() = tr("With its passphrase and this device, this opens the vault. Print it, or keep it on another screen. Not on this device.")
/** In place of Done or Check key until every device has the picture. */
val WAITING_FOR_DEVICES: String get() = tr("Waiting for every device to get this picture")
/** Under the picture when more than one device took part: one picture, the same everywhere. */
val SAME_KEY_WARNING: String get() = tr("Do not proceed unless all devices have the same key displayed here")
val ONE_PICTURE_WARNING: String get() = tr("With this device, this picture opens the vault, with no passphrase. Keep it off this device, somewhere other than the QR code.")

/**
 * Settings, Export emergency key (APP-UI.md "Export emergency key"):
 * Picture (no passphrase) or QR code (the passphrase twice), then Export.
 */
@Composable
private fun ExportKeyScreen(minPassphrase: Int, a: Actions, setup: Boolean = false, one: Boolean = false, offerPicture: Boolean = true,
                            /** Phone + watch + code; and the watch this export leaves out, by name. */
                            watch: Boolean = false, removing: String? = null, two: Boolean = false) = CenteredPage {
    // One device: the QR code first (the picture key follows); no choice. Setup without the
    // picture key here (an older host, or it was made on the other device or its connection closed): the QR code only.
    val choice = !one && (!setup || offerPicture)
    var picture by remember(choice) { mutableStateOf(choice) }
    var pass by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val ready = picture || (pass == repeat && pass.trim().let { it.codePointCount(0, it.length) } >= minPassphrase)
    val go = {
        if (ready) {
            // Setup with two devices: the key is made here, from the share this device holds in memory.
            if (setup) a.makeKey(picture, pass, repeat) { error = it }
            else if (picture) a.exportPicture() else a.exportKey(pass, repeat) { error = it }
        }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(if (picture) Icons.Key else Icons.QrCode)
        Guide(if (one) tr("Your QR code") else if (setup) (if (picture) tr("Make an emergency key") else tr("Make an emergency code")) else if (removing != null) tr("Remove {0}", removing) else tr("Export emergency key"),
            when {
                one && watch -> tr("It opens the vault when your watch can't")
                one -> tr("You'll scan it each time you open the vault")
                setup -> tr("If you lose a device, it gets you back in")
                removing != null -> if (two) tr("Makes a new emergency key. Needs both devices") else tr("Makes a new emergency key. Needs all three devices")
                else -> tr("Replaces the current key. Needs every device")
            })
    }
    if (choice) SingleChoiceSegmentedButtonRow {
        SegmentedButton(selected = picture, onClick = { picture = true }, shape = SegmentedButtonDefaults.itemShape(0, 2)) { Text(tr("Picture")) }
        SegmentedButton(selected = !picture, onClick = { picture = false }, shape = SegmentedButtonDefaults.itemShape(1, 2)) { Text(tr("QR code")) }
    }
    if (picture) KeyWarning(PICTURE_WARNING)
    else Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SecretField(pass, { pass = it; error = null }, tr("Passphrase"), error)
        SecretField(repeat, { repeat = it; error = null }, tr("Repeat passphrase"), last = true, onGo = go)
        KeyWarning(tr("You'll need this passphrase to use the code. It can't be recovered."))
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(if (setup) (if (picture) tr("Make key") else tr("Make code")) else tr("Export"), go, enabled = ready)
        if (one) CancelButton { a.home() }
        else if (setup) {
            // Two devices: both show the key; saving it on one of them is enough. No Not now.
            Quiet(tr("Saved on my other device"), { a.savedOnOtherDevice() })
        } else CancelButton { a.back() }
    }
}

/** The key's picture or QR on its screen: small enough that the screen fits without scrolling. */
private val KeyArt = 220.dp

/** Save image and Save to Files, side by side under the key: gold words with their icons. */
@Composable
private fun KeySaveRow(a: Actions) = Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
    TextButton(onClick = { a.saveKeyImage() }) {
        Icon(Icons.Download, contentDescription = null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp))
        Text(tr("Save image"), style = MaterialTheme.typography.titleSmall)
    }
    TextButton(onClick = { a.saveKeyFile() }) {
        Icon(Icons.Folder, contentDescription = null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp))
        Text(tr("Save to Files"), style = MaterialTheme.typography.titleSmall)
    }
}

/** The emergency key: shown once, after the device locked. */
@Composable
private fun EmergencyKeyScreen(qr: String, checking: Boolean, a: Actions, one: Controller.OneStep? = null, unconfirmed: String? = null, watch: Boolean = false) = CenteredPage {
    Guide(if (one != null) tr("Your QR code") else tr("Your emergency code"))
    // An export one device did not confirm: the code is the vault's all the same.
    if (unconfirmed != null) Hint(unconfirmed)
    var big by remember { mutableStateOf(false) }
    Box(Modifier.size(KeyArt).clickable(onClickLabel = tr("Show full screen")) { big = true }) { QrCard(qr, max = KeyArt) }
    if (big) FullScreenKey({ big = false }) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { QrCard(qr, max = 4000.dp) }
    }
    KeyWarning(if (one != null) ONE_QR_WARNING else QR_WARNING)
    KeySaveRow(a)
    // With a watch the code is all there is to check; the picture is a spare, asked for later.
    if (one != null && watch) Primary(tr("Check code"), { a.checkKey() })
    else if (one != null) Primary(tr("Next"), { a.nextKey() }) else KeyDone(checking, a, code = true)
}

/**
 * The picture key: first the picture it goes in (Upload a picture, or one
 * from the gallery), then that picture with the key hidden in it, shown once,
 * after the device locked: Choose another picture (on the picture), Save
 * image, Save to Files, Done. A picture made on another device and sent
 * here ([Screen.KeyPicture.madeOn]) says "Made on <device>" and has no
 * Choose another picture.
 */
@Composable
private fun KeyPictureScreen(s: Screen.KeyPicture, checking: Boolean, a: Actions, one: Controller.OneStep? = null,
                             unconfirmed: String? = null, waiting: Boolean = false, watch: Boolean = false) = CenteredPage {
    val image = s.image
    val choose = if (s.hiding) null else tr("Choose a picture to hide it in")
    if (one != null) Guide(tr("Your picture key"), if (image == null) choose else tr("Your spare, for when the QR code is lost"))
    else Guide(tr("Your emergency key"), if (image == null) choose else s.madeOn?.let { tr("Made on {0}", it) })
    // An export one device did not confirm: the key is the vault's all the same.
    if (unconfirmed != null) Hint(unconfirmed)
    if (image == null) { PictureChoice(s, checking, a, one); return@CenteredPage }
    var big by remember { mutableStateOf(false) }
    // Any shape: the picture the user chose, at most KeyArt high.
    val ratio = (image.width.toFloat() / image.height).coerceIn(0.5f, 2f)
    Box(Modifier.heightIn(max = KeyArt).widthIn(max = KeyArt * 1.4f).aspectRatio(ratio)) {
        androidx.compose.foundation.Image(
            bitmap = image.asImageBitmap(), contentDescription = null,
            modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp)).clickable(onClickLabel = tr("Show full screen")) { big = true },
        )
        // The same key, in another picture (only where the picture was made).
        if (s.madeOn == null) FilledIconButton(onClick = { a.anotherPicture() }, modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp).size(40.dp)
            .semantics { contentDescription = tr("Choose another picture") }) {
            Icon(Icons.Gallery, contentDescription = null, Modifier.size(20.dp))
        }
    }
    if (big) FullScreenKey({ big = false }) {
        androidx.compose.foundation.Image(image.asImageBitmap(), contentDescription = null, Modifier.fillMaxSize(),
            filterQuality = FilterQuality.High)
    }
    KeyWarning(if (one != null) ONE_PICTURE_WARNING else PICTURE_WARNING)
    if (one == null) KeyWarning(SAME_KEY_WARNING)
    KeySaveRow(a)
    // Not every device has the picture yet: no way on, which would cut it off.
    if (one != null) Primary(if (watch) tr("Check key") else tr("Check both"), { a.checkKey() }) else if (waiting) Hint(WAITING_FOR_DEVICES) else KeyDone(checking, a)
}

/** The gallery's thumbnails, made once: fixed pictures, the same on every device, holding nothing secret. */
private val galleryThumbs = java.util.concurrent.ConcurrentHashMap<Int, androidx.compose.ui.graphics.ImageBitmap>()
private val GalleryTile = 96.dp

/**
 * Choosing the picture the key is hidden in: Upload a picture (the system
 * photo picker), or one of the gallery's. Hiding takes seconds; a picture
 * that can't hold the key is refused with a line, and another can be tried.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PictureChoice(s: Screen.KeyPicture, checking: Boolean, a: Actions, one: Controller.OneStep?) {
    if (s.hiding) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CircularProgressIndicator()
            Hint(tr("Hiding the key in your picture"))
        }
        return
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Primary(tr("Upload a picture"), { a.uploadKeyPicture() }, Icons.Gallery)
        s.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center) }
        Hint(tr("Or pick one"))
        androidx.compose.foundation.layout.FlowRow(
            Modifier.widthIn(max = 560.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val count = remember { try { com.vulti.engine.Emergency.galleryCount } catch (e: Exception) { 0 } }
            for (i in 0 until count) GalleryThumb(i, a)
        }
        // Not checked yet in a two-device vault: no way out but the key.
        if (!checking && one == null) CancelButton { a.home() }
    }
}

@Composable
private fun GalleryThumb(i: Int, a: Actions) {
    val px = with(LocalDensity.current) { GalleryTile.roundToPx() }
    val thumb by androidx.compose.runtime.produceState(galleryThumbs[i], i) {
        if (value == null) value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            try {
                com.vulti.app.PictureCodec.bitmap(com.vulti.engine.Emergency.galleryPicture(i, px, px), px, px).asImageBitmap()
                    .also { galleryThumbs[i] = it }
            } catch (e: Exception) { null }
        }
    }
    val label = remember(i) { try { com.vulti.engine.say(com.vulti.engine.Emergency.galleryStyle(i)) } catch (e: Exception) { "" } }
    Box(
        Modifier.size(GalleryTile).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClickLabel = tr("{0} picture {1}", label, i + 1)) { a.galleryKeyPicture(i) }
            .semantics { contentDescription = tr("{0} picture {1}", label, i + 1) },
    ) {
        thumb?.let { androidx.compose.foundation.Image(it, contentDescription = null, Modifier.fillMaxSize(), filterQuality = FilterQuality.High) }
    }
}

/**
 * Under the key: Done, or in a two-device vault (the key is the only way
 * back if one is lost) Check key, with no Not now.
 */
@Composable
private fun KeyDone(checking: Boolean, a: Actions, code: Boolean = false) = Column(horizontalAlignment = Alignment.CenterHorizontally) {
    KeyDoneButton(checking, a, code)
}

/**
 * The picture key was made on another device ([by]) first (APP-PROTOCOL.md
 * "The picture on every device"): Done, or Check key where this run ends
 * with the check (it reads the saved picture back). [receiving]: "Receiving
 * the picture", and no way on, while the picture may still come; it then
 * replaces this screen.
 */
@Composable
private fun PictureMadeOnScreen(by: String, receiving: Boolean, checking: Boolean, a: Actions) = CenteredPage {
    StatusIcon(Icons.CheckCircle, linkedGreen)
    Guide(tr("Picture key made on {0}", by), if (receiving) tr("Receiving the picture") else null)
    if (!receiving) KeyDone(checking, a)
}

/** A guest whose connection closed before a picture key was made anywhere it knows of: Done. */
@Composable
private fun NoPictureHereScreen(hint: String, a: Actions) = CenteredPage {
    Badge(Icons.Key)
    Guide(tr("No picture was made here"), hint)
    Primary(tr("Done"), { a.home() })
}

@Composable
private fun KeyDoneButton(checking: Boolean, a: Actions, code: Boolean) {
    if (checking) Primary(if (code) tr("Check code") else tr("Check key"), { a.checkKey() })
    else Primary(tr("Done"), { a.home() })
}

/**
 * The key's picture or QR, tapped (APP-UI.md "Adding a vault"): alone,
 * filling the screen on white, square with a little padding, with the
 * status and navigation bars hidden and nothing else; a tap closes it.
 * It may be screenshotted, in release builds too: the point of it is a clean
 * capture of the key. The key screen beneath stays blocked (MainActivity).
 */
@Composable
private fun FullScreenKey(close: () -> Unit, content: @Composable () -> Unit) = androidx.compose.ui.window.Dialog(
    onDismissRequest = close,
    properties = androidx.compose.ui.window.DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
        securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOff,
    ),
) {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
        if (window != null) {
            window.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
            window.setDimAmount(0f)
            val c = androidx.core.view.WindowInsetsControllerCompat(window, view)
            c.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
        onDispose {}
    }
    val tap = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Box(
        Modifier.fillMaxSize().background(Color.White)
            .clickable(interactionSource = tap, indication = null, onClickLabel = tr("Close")) { close() }
            .padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.aspectRatio(1f)) { content() }
    }
}

/** A line that must be read about the key: tinted, with a warning sign. */
@Composable
private fun KeyWarning(text: String) = Row(
    Modifier.widthIn(max = 400.dp).clip(RoundedCornerShape(16.dp)).background(caution.copy(alpha = 0.12f)).padding(horizontal = 16.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Icon(Icons.Warning, contentDescription = null, Modifier.size(20.dp), tint = caution)
    Spacer(Modifier.width(12.dp))
    Text(text, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = caution)
}

/** A chosen picture that holds a key: only the vault name. */
@Composable
private fun OpenPictureScreen(a: Actions) = CenteredPage {
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val ready = name.isNotBlank()
    val go = { if (ready) a.openWithPicture(name) { error = it } }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Key)
        Guide(tr("Emergency key"), tr("Your vault name"))
    }
    SecretField(name, { name = it; error = null }, tr("Vault name"), error, last = true, onGo = go)
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Open"), go, enabled = ready)
        CancelButton { a.home() }
    }
}

/** A scanned emergency key: "Opening with the emergency key". */
@Composable
private fun OpenKeyScreen(text: String, a: Actions) = CenteredPage {
    var pass by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val ready = pass.isNotEmpty() && name.isNotBlank()
    val go = { if (ready) a.openWithKey(text, pass, name) { error = it } }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Key)
        Guide(tr("Emergency key"))
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SecretField(pass, { pass = it }, tr("Passphrase"))
        SecretField(name, { name = it; error = null }, tr("Vault name"), error, last = true, onGo = go)
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Open"), go, enabled = ready)
        CancelButton { a.home() }
    }
}

/** The top of the list while a two-device vault's emergency key was never checked: Export emergency key. */
@Composable
internal fun KeyNotSavedLine(a: Actions) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 8.dp),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Key, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(16.dp))
                Text(tr("Your emergency key is not saved. With two devices it is the only way back if one is lost."),
                    Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            }
            TextButton(onClick = { a.openExportKey() }, modifier = Modifier.align(Alignment.End)) { Text(tr("Export emergency key")) }
        }
    }
}

/**
 * Unlock, one-device main vault (SPEC.md 6.27): the picture key is chosen
 * with the system photo picker and read as Scan's Choose image reads it (an
 * image holding a Vulti QR goes on as a scanned code). The code is the
 * backup: "Lost your key? Use your code" opens Scan.
 */
@Composable
private fun KeyOpenScreen(a: Actions) = CenteredPage {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Key)
        Guide(tr("Open with your key"), tr("Choose the picture key you saved"))
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Choose your key"), { a.choosePicture() })
        CancelButton { a.back() }
        Quiet(tr("Lost your key? Use your code"), { a.startScan() })
    }
}

/**
 * The list's top line, one-device vaults (SPEC.md 6.27, "Reminders"): the
 * vault changed since its last backup, 7 days ago or more ([none]: no backup
 * yet). Back up saves one with its files; Not now hides it until the next unlock.
 */
@Composable
internal fun BackupDueLine(none: Boolean, a: Actions) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 8.dp),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Download, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(16.dp))
                Text(if (none) tr("No backup yet. Your keys don't hold your passwords; a backup does.")
                    else tr("Back up your vault. Your keys don't hold your passwords; a backup does."),
                    Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            }
            Row(Modifier.align(Alignment.End)) {
                TextButton(onClick = { a.backupNotNow() }) { Text(tr("Not now")) }
                TextButton(onClick = { a.saveBackup(true) }) { Text(tr("Back up")) }
            }
        }
    }
}

/**
 * Add vault (APP-UI.md "Adding a vault"): Choose your setup, then the name,
 * typed twice since it is typed unseen and a slip would name a vault nobody
 * knows, and Create vault. This device hosts the setup. The
 * name is typed like a vault name and remembered nowhere.
 */
@Composable
private fun AddVaultScreen(a: Actions, watch: Boolean) = CenteredPage {
    var name by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var devices by remember { mutableStateOf<Int?>(null) }
    val chosen = devices
    // The setup first, on its own, so the name fits above the keyboard.
    if (chosen == null) {
        Guide(tr("Choose your setup"))
        SetupChoice(watch) { devices = it }
        CancelButton { a.home() }
        return@CenteredPage
    }
    val toSetup = { again = ""; error = null; devices = null }
    androidx.activity.compose.BackHandler(onBack = toSetup)
    val same = name.isNotBlank() && sameVaultName(name, again)
    val go = { if (same) a.addVault(name, chosen) { error = it } }
    Guide(tr("Add vault"))
    SetupPictures(chosen)
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SecretField(name, { name = it; error = null }, tr("Vault name"), error)
        SecretField(again, { again = it; error = null }, tr("Vault name again"),
            if (again.isNotEmpty() && !same) NAMES_DIFFER else null, last = true, onGo = go)
        // The slip, if there is one, shows under the field; else the warning.
        if (again.isEmpty() || same) NameWarning()
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Create vault"), go, enabled = same)
        Quiet(tr("Back"), toSetup)
    }
}

/**
 * Rename vault (APP-UI.md "Settings"): the new name typed twice, the
 * warning, Rename. Then biometrics and the codes for the other devices.
 */
@Composable
private fun RenameVaultScreen(two: Boolean, a: Actions, one: Boolean = false) = CenteredPage {
    var name by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val same = name.isNotBlank() && sameVaultName(name, again)
    val go = { if (same) a.renameVault(name, again) { error = it } }
    // One device: only this one, so no "Needs …".
    Guide(tr("Rename vault"), if (one) null else if (two) tr("Needs your other device") else tr("Needs both other devices"))
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SecretField(name, { name = it; error = null }, tr("New name"), error)
        SecretField(again, { again = it; error = null }, tr("New name again"),
            if (again.isNotEmpty() && !same) NAMES_DIFFER else null, last = true, onGo = go)
        if (again.isEmpty() || same) NameWarning()
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Rename"), go, enabled = same)
        CancelButton { a.back() }
    }
}

/** "Check your emergency key": read the saved key back before it is relied on. */
@Composable
private fun CheckKeyScreen(error: String?, picture: Boolean, a: Actions, one: Controller.OneStep? = null, replacing: String? = null) = CenteredPage {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(if (picture || replacing != null) Icons.Key else Icons.QrCode)
        Guide(checkTitle(one, replacing, picture), when {
            one == Controller.OneStep.RESTORE_PICTURE -> tr("Choose its image")
            picture -> tr("Choose the picture you saved")
            else -> tr("Scan the QR you saved, or choose its image")
        })
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center) }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // The way to read back the kind of key just made comes first, filled.
        if (picture) {
            Primary(tr("Choose image"), { a.checkChoosePicture() })
            Secondary(tr("Scan"), { a.checkScan() }, icon = Icons.QrScan)
        } else {
            Primary(tr("Scan"), { a.checkScan() }, Icons.QrScan)
            Secondary(tr("Choose image"), { a.checkChoosePicture() })
        }
        // Restore on a new device: the other key may not be at hand.
        if (one == Controller.OneStep.RESTORE_QR || one == Controller.OneStep.RESTORE_PICTURE) Quiet(tr("Cancel"), { a.cancelRestore() })
        // Replace device: back to the vault, nothing changed.
        if (replacing != null) Quiet(tr("Cancel"), { a.home() })
    }
}

/**
 * Opening with a key found no vault here (APP-UI.md "Restore on a new
 * device"): a one-device vault comes back from a backup and the other key.
 */
@Composable
private fun RestoreOfferScreen(error: String?, a: Actions) = CenteredPage {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Download)
        Guide(tr("No vault here"), tr("Restore it from a backup and your other key"))
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center) }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Choose backup"), { a.restoreChooseBackup() })
        Quiet(tr("Cancel"), { a.cancelRestore() })
    }
}

/** The check screens' title: in one-device setup, which of the code and the key. */
private fun checkTitle(one: Controller.OneStep?, replacing: String? = null, picture: Boolean = false) = when {
    replacing != null -> tr("Replace {0} with your emergency key", replacing)
    else -> checkTitle(one, picture)
}

private fun checkTitle(one: Controller.OneStep?, picture: Boolean) = when (one) {
    Controller.OneStep.CHECK_PICTURE -> tr("Check your picture key")
    Controller.OneStep.RESTORE_PICTURE -> tr("Your picture key")
    Controller.OneStep.RESTORE_QR -> tr("Your QR code")
    null -> if (picture) tr("Check your emergency key") else tr("Check your emergency code")
    else -> tr("Check your QR code")
}

/**
 * One-device setup, after the code and key are checked (APP-UI.md "Adding a vault"):
 * the keys open the vault but hold none of it. Saved, or Not now: Add a second device.
 */
@Composable
private fun KeepBackupScreen(state: UiState, a: Actions) = CenteredPage {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Download)
        Guide(tr("Back up your vault"), tr("Your keys open the vault but hold none of it. If this device is lost, only a backup brings your passwords back."))
        state.exportNote?.let { Hint(it) }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Back up automatically…"), { a.chooseAutoBackup() }, enabled = !state.exportBusy)
        Quiet(tr("Save encrypted backup…"), { if (!state.exportBusy) a.saveBackup(false) })
        Quiet(tr("Not now"), { a.backupStepDone() })
    }
}

/** One-device setup, last: Add a second device, or Not now. */
@Composable
private fun SecondDeviceScreen(a: Actions) = CenteredPage {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Phone)
        Guide(tr("Add a second device"), tr("With a second device, losing one isn't the end, and you won't need a key to open the vault."))
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Add device"), { a.askAddDevice() })
        Quiet(tr("Not now"), { a.home() })
    }
}

/** Add device, with a watch paired that does not help this vault yet. */
@Composable
private fun AddDeviceChoiceScreen(a: Actions) = CenteredPage {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Add)
        Guide(tr("Add device"), tr("A watch helps you unlock and get 2FA codes while it's near. It never gets your passwords."))
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Watch"), { a.addWatch() }, Icons.Watch)
        Secondary(tr("Phone or computer"), { a.addDevice() }, icon = Icons.Phone)
        CancelButton { a.home() }
    }
}

/** Phone + watch + code: the watch is not added yet. */
@Composable
private fun AddWatchScreen(why: String?, a: Actions) = CenteredPage {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Watch)
        Guide(tr("Add your watch"), why ?: tr("Without it, you scan your code each time you open the vault."))
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Try again"), { a.addWatch() })
        Quiet(tr("Not now"), { a.skipWatch() })
    }
}

/**
 * Phone + watch + code: a picture key as a spare. A lost phone's vault comes
 * back from a backup with the code and this picture (SPEC.md 6.27): the
 * watch cannot help a phone it does not know.
 */
@Composable
private fun SpareKeyScreen(a: Actions) = CenteredPage {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Gallery)
        Guide(tr("Make a spare key"), tr("If you lose this phone, you get your vault back with a backup, your code and this picture. Your watch can't do that."))
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(tr("Make a spare key"), { a.makeSpare() })
        Quiet(tr("Not now"), { a.watchSetupDone() })
    }
}

/** A one-device vault's code, when its watch did not answer or cannot do it. */
@Composable
private fun NeedCodeScreen(s: Screen.NeedCode, a: Actions) = CenteredPage {
    val name = s.name
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(if (name != null) Icons.Watch else Icons.QrCode)
        Guide(s.title, s.hint)
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (name != null) {
            Primary(tr("Try again"), { a.unlock(name) {} })
            Secondary(tr("Scan code"), { a.startScan() }, icon = Icons.QrScan)
        } else Primary(tr("Scan code"), { a.startScan() }, Icons.QrScan)
        Quiet(tr("Use a picture key"), { a.openKey() })
        CancelButton { a.home() }
    }
}

/** The check of a QR code: its passphrase. */
@Composable
private fun CheckPassphraseScreen(text: String, a: Actions, one: Controller.OneStep? = null, replacing: String? = null) = CenteredPage {
    var pass by remember { mutableStateOf("") }
    val go = { if (pass.isNotEmpty()) a.checkPassphrase(text, pass) }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(if (replacing != null) Icons.Key else Icons.QrCode)
        Guide(checkTitle(one, replacing), tr("Enter its passphrase"))
    }
    SecretField(pass, { pass = it }, tr("Passphrase"), last = true, onGo = go)
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(if (replacing != null) tr("Continue") else tr("Check"), go, enabled = pass.isNotEmpty())
        CancelButton { a.back() }
    }
}

/**
 * The locked home's "+": every kind, the likeliest first, none needing the unlock. Login and the
 * item kinds open their locked forms; File the system file picker, then the
 * locked save of a shared file (one user check, into the inbox). [items]:
 * this device has its own vault (items and files go there, never to shared
 * logins), so with only shared logins the menu has Login alone.
 */
@Composable
private fun LockedAddMenu(a: Actions, items: Boolean, button: @Composable (open: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        button { open = true }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text(tr("Login")) }, leadingIcon = { Icon(Icons.Key, contentDescription = null) },
                onClick = { open = false; a.openAddLocked("") })
            if (items) {
                val item = { kind: String, preset: Map<String, String> -> open = false; a.openAddItemLocked(kind, preset) }
                ItemAddItems(only = listOf("note", "card"), pick = item)
                DropdownMenuItem(text = { Text(tr("File")) }, leadingIcon = { Icon(Icons.File, contentDescription = null) },
                    onClick = { open = false; a.pickFile() })
                ItemAddItems(except = setOf("note", "card"), pick = item)
            }
        }
    }
}

/** A card's or ID's photos (core `itemPhotos`) whose file entry is in the vault; one that is gone is skipped. */
internal fun presentPhotos(e: uniffi.vulti_ffi.Entry, entries: List<uniffi.vulti_ffi.Entry>): List<String> {
    val ids = e.item?.let { uniffi.vulti_ffi.itemPhotos(it) }.orEmpty()
    if (ids.isEmpty()) return ids
    val files = entries.filter { it.file != null }.mapTo(HashSet()) { it.id }
    return ids.filter { it in files }
}
