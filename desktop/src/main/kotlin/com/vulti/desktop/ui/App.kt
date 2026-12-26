// The whole window: one screen of UiState at a time, and what sits on top of
// it (a help sheet, the import sheet, the error alert, the user check's
// reason). It only draws the state and calls DesktopActions; what needs the
// desktop itself (file dialogs, the camera's frames, the clock) comes in
// through UiEnv, so the screenshots and UI tests draw the same code.
@file:OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)

package com.vulti.desktop.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragData
import androidx.compose.ui.draganddrop.dragData
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.Screen
import com.vulti.desktop.core.UiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.awt.image.BufferedImage
import java.nio.file.Path
import java.nio.file.Paths
import com.vulti.engine.tr

/** What the screens need from the desktop besides the state and the actions. */
interface UiEnv {
    /** The system's open dialog for one file; null when cancelled. [csv]: a password export. [picture]: an image. */
    fun openFile(title: String, csv: Boolean = false, picture: Boolean = false): Path? = null
    /** The system's "save as" dialog, prefilled with [name]; null when cancelled. */
    fun saveFile(title: String, name: String): Path? = null
    /** The system's dialog for a folder (automatic backup); null when cancelled. */
    fun chooseFolder(title: String): Path? = null
    /** The camera's latest frame on the Scan screen. */
    val cameraFrames: StateFlow<BufferedImage?> get() = NoFrames
    /** Now, in ms (the screenshots fix it). */
    fun now(): Long = System.currentTimeMillis()

    companion object {
        val NoFrames: StateFlow<BufferedImage?> = MutableStateFlow(null)
        /** Nothing from the desktop: previews and tests. */
        val None: UiEnv = object : UiEnv {}
    }
}

/** Requests from the menu bar and the shortcuts that a screen carries out (focus the search field). */
class UiBus {
    /** Bumped by Ctrl+F: the list's search field takes the focus. */
    var focusSearch by mutableIntStateOf(0)
}

val LocalEnv = staticCompositionLocalOf<UiEnv> { UiEnv.None }

/** Locked, the main vault is a one-device vault (SPEC.md 6.27): a Get's codes say "Open the vault with your key to see it". */
val LocalMainOneDevice = staticCompositionLocalOf { false }
val LocalBus = staticCompositionLocalOf { UiBus() }
/** Wi-Fi Join: whether this computer can (null: it can't), and the line saying how the last Join went. */
val LocalWifiJoin = androidx.compose.runtime.compositionLocalOf<WifiJoinUi?> { null }
class WifiJoinUi(val line: String?, /** A Join is under way. */ val joining: Boolean = false)

/** "+", File: the picker, then the Add form (or Too large). */
fun pickFileToAdd(env: UiEnv, a: DesktopActions) { env.openFile(tr("Add file"))?.let(a::filePicked) }

/** "+", Import Passwords…: the picker for a CSV, then the import sheet. */
fun pickPasswordsToImport(env: UiEnv, a: DesktopActions) { env.openFile(tr("Import passwords"), csv = true)?.let(a::importPicked) }

/**
 * The window's content. [dark]: the system's light or dark setting.
 * Every input restarts the auto-lock idle time ([DesktopActions.touch]).
 */
@Composable
fun VultiApp(state: UiState, a: DesktopActions, env: UiEnv = UiEnv.None, bus: UiBus = remember { UiBus() }, dark: Boolean = false) {
    val homeActs = remember(a) { HomeActs(switch = { a.switchHome() }, add = { a.addAnotherVault(it) }, setColour = { a.setColour(it) }, picked = { a.colourPicked() }) }
    val homeSlide = remember { HomeSlide() }
    // The colour is the app's colour: of the vault in front while locked, of the open vault while unlocked.
    VultiTheme(dark, state.homes.colour) {
        androidx.compose.runtime.CompositionLocalProvider(LocalEnv provides env, LocalBus provides bus,
            LocalHomes provides state.homes, LocalHomeActs provides homeActs, LocalHomeSlide provides homeSlide,
            LocalMainOneDevice provides state.mainOneDevice,
            LocalWifiJoin provides (if (state.canJoinWifi) WifiJoinUi(state.joinLine, state.joining) else null)) {
            // Files hovering over the window.
            var dropping by remember { androidx.compose.runtime.mutableStateOf(false) }
            Surface(Modifier.fillMaxSize().touches(a).fileDrops(state, a) { dropping = it }, color = MaterialTheme.colorScheme.surface) {
                Box(Modifier.fillMaxSize()) {
                    Screens(state, a)
                    // Locked: a drop is saved now, into the inbox; the window says so while files hover.
                    if (dropping && !state.unlocked && state.screen is Screen.Home && state.hasMain) LockedDropTarget()
                    state.help?.let { HelpSheet(it) { a.closeHelp() } }
                    state.importSheet?.let { ImportSheetView(it, a) }
                    state.codeImportSheet?.let { CodeImportSheetView(it, state.entries, a) }
                    ColourPicker()
                    // A sheet that comes from a vault wears that vault's colour, whatever is in front.
                    state.codeAsk?.let { OfHome(it.home) { CodeAskOverlay(it, a) } }
                    state.agentAsk?.let { AgentAccessSheet(it, a, state.agentMinutes) }
                    state.memberAsk?.let { OfHome(it.ask.home) { MemberAskOverlay(it, a) } }
                    // A bot's ask for logins (SPEC.md 6.33): after the code asks.
                    if (state.memberAsk == null && state.codeAsk == null) state.lockedAsk?.let { OfHome(it.ask.home) { LockedLoginAskOverlay(it, a) } }
                    if (state.memberAsk == null && state.codeAsk == null) state.loginAsk?.let { OfHome(it.ask.home) { LoginAskOverlay(it, a, env.now()) } }
                    state.error?.let { ErrorAlert(it) { a.dismissError() } }
                    state.asking?.let { AskingOverlay(it) }
                }
            }
        }
    }
}

/** Which screen this is, ignoring what it shows (Busy's steps, Home's result): only a new one animates in. */
private fun screenKey(s: Screen): Any = when (s) {
    is Screen.Detail -> "detail:${s.id}"
    is Screen.Edit -> "edit:${s.id}"
    is Screen.Busy, is Screen.Result -> "status"
    is Screen.Docs -> "docs:${s.kind}:${s.topic}"
    else -> s::class
}

@Composable
private fun Screens(state: UiState, a: DesktopActions) {
    // The open letter tile lasts until the vault locks (docs/APP-UI.md "Long lists").
    LaunchedEffect(state.unlocked) { if (!state.unlocked) OpenLetter.letter = null }
    AnimatedContent(
        targetState = state.screen,
        contentKey = ::screenKey,
        transitionSpec = {
            (fadeIn(tween(220, delayMillis = 40)) + scaleIn(tween(220, delayMillis = 40), initialScale = 0.98f))
                .togetherWith(fadeOut(tween(100)))
        },
        label = "screen",
    ) { s ->
        when (s) {
            Screen.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            is Screen.Home -> if (state.homes.unread) StorageUnread({ a.retryStorage() }, if (state.homes.canSetAside) ({ a.setStorageAside() }) else null) else LockedHome(s, state, a)
            is Screen.Inbox -> InboxScreen(s, state, a)
            Screen.VaultName -> VaultNameScreen(state.formError, a)
            Screen.NoVault -> NoVaultScreen(state.formError, a)
            is Screen.Scan -> ScanScreen(s, state.formError, a)
            is Screen.TakePhoto -> TakePhotoScreen(s, a)
            is Screen.ShowCode -> ShowCodeScreen(s, a, state.join)
            is Screen.ShareAsk -> ShareAskScreen(s.name, a)
            is Screen.Busy -> BusyScreen(s, a, state.join)
            is Screen.Result -> ResultScreen(s, a, state.join)
            is Screen.Sharing -> SharingScreen(s, a)
            is Screen.AddLocked -> EntryForm(s, null, locked = true, state, a)
            is Screen.AddItemLocked -> ItemForm(s, null, s.kind, state.formError, a, locked = true, preset = s.preset)
            is Screen.EditSharedNote -> ItemForm(s, uniffi.vulti_ffi.Entry(s.id, "", "", "", s.text, false, 0uL, 0uL, false,
                item = uniffi.vulti_ffi.Item("note", s.title, emptyMap(), "")), "note", state.formError, a, locked = true, sharedNote = true)
            Screen.VaultList -> VaultList(state, a)
            is Screen.Detail -> {
                val e = state.entries.firstOrNull { it.id == s.id }
                when {
                    e?.file != null -> FileDetail(e, e.file!!.blob in state.held, s.note, a, state.usedBefore[e.id] ?: 0L,
                        shared = if (state.sharing.canShare(e.id)) e.id in state.sharedIds else null, byKind = state.sharing.byKind(e.id))
                    e?.item?.kind == "note" -> NoteScreen(s, e, e.id in state.decoyIds, a, shared = e.id in state.sharedIds, byKind = state.sharing.byKind(e.id))
                    e?.item != null -> ItemDetail(e, state, a)
                    else -> EntryDetail(e, state, a)
                }
            }
            is Screen.Edit -> {
                val old = s.id?.let { id -> state.entries.firstOrNull { it.id == id } }
                val f = old?.file
                val itemKind = old?.item?.kind ?: s.kind
                when {
                    f != null -> FileForm(s, old, f.name, f.size.toLong(), tooLarge = false, state.formError, a)
                    itemKind == "note" -> NoteScreen(s, old, old?.let { it.id in state.decoyIds } ?: false, a)
                    itemKind != null -> ItemForm(s, old, itemKind, state.formError, a, preset = s.preset)
                    else -> EntryForm(s, old, locked = false, state, a)
                }
            }
            is Screen.AddFile -> FileForm(s, null, s.name, s.size, s.tooLarge, state.formError, a, locked = s.locked)
            is Screen.Preview -> PreviewScreen(state.entries.firstOrNull { it.id == s.id }, state.preview, a, s.title)
            Screen.Pending -> PendingList(state, a)
            is Screen.Site -> SitePage(s.host, state, a)
            Screen.Settings -> SettingsScreen(state, a)
            Screen.SharingPane -> SharingPaneScreen(state, a)
            is Screen.SharingKind -> SharingKindScreen(s.kind, state, a, s.member)
            is Screen.SharingMember -> SharingMemberScreen(s.member, state, a)
            is Screen.BotAlways -> BotAlwaysScreen(s.member, state, a)
            is Screen.GrantLogins -> GrantLoginsScreen(s.member, s.grant, state, a)
            Screen.Rename -> RenameScreen(state.formError, state.twoDevices, a, state.oneDevice)
            is Screen.AddCode -> AddCodeScreen(s.totp, state.entries, a, state.recent)
            Screen.KeyForm -> KeyFormScreen(state.formError, a, one = state.oneStep != null, pictureOffered = state.keyPictureOffered)
            is Screen.KeyShown -> KeyShownScreen(s, a, state.oneStep, state.keyUnconfirmed, state.keyWaiting)
            is Screen.ChoosePicture -> ChoosePictureScreen(s, a, one = state.oneStep != null, unconfirmed = state.keyUnconfirmed)
            is Screen.PictureMade -> PictureMadeScreen(s, a)
            is Screen.CheckKey -> CheckKeyScreen(s, state.formError, a, state.oneStep)
            Screen.Health -> HealthScreen(state, a)
            Screen.Activity -> ActivityScreen(state, a)
            is Screen.Docs -> DocsScreen(s, state.docs, a)
            Screen.Backup -> BackupScreen(state, a)
            Screen.ExportKey -> KeyFormScreen(state.formError, a, export = true, twoDevices = state.twoDevices)
            is Screen.OpenKey -> OpenKeyScreen(s, state.formError, a)
            Screen.KeyOpen -> KeyOpenScreen(state.formError, a)
            is Screen.RestoreOffer -> RestoreOfferScreen(s, a)
            Screen.KeepBackup -> KeepBackupScreen(state, a)
            Screen.SecondDevice -> SecondDeviceScreen(a)
        }
    }
}

/** Any mouse input (keys come through the window): the vault stays unlocked while someone is at it. */
private fun Modifier.touches(a: DesktopActions): Modifier = pointerInput(a) {
    awaitPointerEventScope {
        while (true) {
            awaitPointerEvent(PointerEventPass.Initial)
            a.touch()
        }
    }
}

/**
 * Files dropped on the window: on the Scan screen a picture holding a code;
 * on Check your emergency key the saved key's image; on the picture key's
 * choice, the picture to hide the key in;
 * unlocked, files for the vault ("+", File, without the picker); locked, on
 * the home screen, files saved into the inbox (an unsynced change). A folder
 * brings the files in it.
 */
private fun Modifier.fileDrops(state: UiState, a: DesktopActions, hovering: (Boolean) -> Unit = {}): Modifier {
    val s = state.screen
    val takes = s is Screen.Scan || (s is Screen.CheckKey && !s.askPassphrase) || (s is Screen.ChoosePicture && !s.hiding) ||
        s == Screen.KeyOpen || s is Screen.RestoreOffer ||
        (state.unlocked && state.ready && (s == Screen.VaultList || s is Screen.Detail)) ||
        (!state.unlocked && s is Screen.Home)
    if (!takes) return this
    val scan = s is Screen.Scan
    val keyCheck = s is Screen.CheckKey
    val choosing = s is Screen.ChoosePicture
    val keyOpen = s == Screen.KeyOpen
    val restoring = s is Screen.RestoreOffer
    return this.then(Modifier.dragAndDropTarget(
        shouldStartDragAndDrop = { e -> e.dragData() is DragData.FilesList },
        target = object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) = hovering(true)
            override fun onExited(event: DragAndDropEvent) = hovering(false)
            override fun onEnded(event: DragAndDropEvent) = hovering(false)
            override fun onDrop(event: DragAndDropEvent): Boolean {
                hovering(false)
                val paths = (event.dragData() as? DragData.FilesList)?.readFiles().orEmpty().mapNotNull { uri ->
                    try { Paths.get(java.net.URI(uri)) } catch (e: Exception) { null }
                }.filter { java.nio.file.Files.isRegularFile(it) || (!scan && !keyCheck && !choosing && !keyOpen && !restoring && java.nio.file.Files.isDirectory(it)) }
                if (paths.isEmpty()) return false
                when {
                    scan -> a.scanImage(paths[0])
                    keyCheck -> a.keyImage(paths[0])
                    choosing -> a.hideInPicture(paths[0])
                    keyOpen -> a.chooseKey(paths[0])
                    restoring -> a.restoreChooseBackup(paths[0])
                    else -> a.filesDropped(paths)
                }
                return true
            }
        },
    ))
}

/** Over the locked home while files are dragged onto the window: where they go and when they join the vault. */
@Composable
private fun LockedDropTarget() {
    val gold = MaterialTheme.colorScheme.primary
    Box(Modifier.fillMaxSize().padding(16.dp)
        .dropFill(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.94f), RoundedCornerShape(20.dp))
        .dropBorder(gold),
        contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Download, null, Modifier.size(56.dp), tint = gold)
            Text(tr("Drop to save in your vault"), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleLarge)
            Text(tr("Joins the vault at next unlock"), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun Modifier.dropFill(c: androidx.compose.ui.graphics.Color, shape: RoundedCornerShape) =
    this.then(Modifier.background(c, shape))

/** A dashed rounded border, like the Mac's drop target. */
private fun Modifier.dropBorder(c: androidx.compose.ui.graphics.Color) = this.then(Modifier.drawBehind {
    drawRoundRect(c, style = androidx.compose.ui.graphics.drawscope.Stroke(3.dp.toPx(),
        pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(10.dp.toPx(), 8.dp.toPx()))),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(20.dp.toPx()))
})

/** The alert: one line and OK. */
@Composable
private fun ErrorAlert(text: String, onDismiss: () -> Unit) = Overlay(onDismiss, width = 380.dp) {
    Text(text, Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 8.dp), style = MaterialTheme.typography.titleMedium)
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
        Small(tr("OK"), onDismiss)
    }
}

/**
 * "site · username · 2FA" (SPEC.md 6.23): another device of the vault did a
 * Get; Show code joins this computer's piece of the code with the one it sent.
 * With a code field waiting there: Share (fills it and closes) and Show code;
 * closing declines.
 */
@Composable
private fun CodeAskOverlay(ask: com.vulti.desktop.core.CodeAskState, a: DesktopActions) =
    Overlay({ if (ask.back && !ask.failed) a.denyCode() else a.dismissCode() }, width = 380.dp) {
    Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 8.dp)) {
        // With two vaults: that vault's logo, small, before the site.
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val homes = LocalHomes.current
            if (homes.two) HomeLogo(homes.colourOf(ask.home), Modifier.size(20.dp))
            Text(ask.host, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
        }
        Text("${ask.username.ifEmpty { DASH }} · ${if (ask.cvv) tr("CVV") else tr("2FA")}", style = MaterialTheme.typography.titleMedium)
    }
    val show = if (ask.cvv) tr("Show CVV") else tr("Show code")
    when {
        ask.code != null -> TotpRow(ask.code, a, large = true)
        ask.failed -> Text(if (ask.cvv) tr("No CVV here for this card. It comes after this computer's next unlock.")
            else tr("No code here for this login. It comes after this computer's next unlock."),
            Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        !ask.back -> Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp)) { Small(show, { a.showCode() }) }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
        if (ask.back && !ask.failed) {
            if (ask.code == null) Small(show, { a.showCode() })
            Small(tr("Share"), { a.shareCode() })
        } else Small(tr("Done"), { a.dismissCode() })
    }
}

/** A member asks for a shared login's code (SPEC.md 6.30): Share sends it and closes; closing declines. */
@Composable
private fun MemberAskOverlay(s: com.vulti.desktop.core.MemberAskState, a: DesktopActions) =
    Overlay({ if (s.status != null) a.dismissMemberAsk() else a.declineAsk() }, width = 400.dp) {
    val ask = s.ask
    Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 8.dp)) {
        Text(if (s.second) tr("Share the 2FA code with {0}?", ask.member)
            else if (ask.agent.isEmpty()) tr("{0} asks for the 2FA code", ask.member)
            else tr("{0}'s agent asks for the 2FA code", ask.member),
            style = MaterialTheme.typography.titleMedium)
        Text(listOf(ask.host, ask.username).filter { it.isNotEmpty() }.joinToString(" · "),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    s.status?.let {
        Text(it, Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
        if (s.status != null) Small(tr("Done"), { a.dismissMemberAsk() }) else Small(tr("Share"), { a.sendAskCode() })
    }
}

/**
 * A user check is open (Windows Hello, polkit): its reason, which polkit's
 * own dialog cannot show. Nothing to press here: the system dialog answers.
 */
@Composable
private fun AskingOverlay(reason: String) {
    Box(Modifier.fillMaxSize().padding(bottom = 32.dp), contentAlignment = Alignment.BottomCenter) {
        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.inverseSurface,
            contentColor = MaterialTheme.colorScheme.inverseOnSurface, shadowElevation = 8.dp) {
            Row(Modifier.padding(horizontal = 22.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.inversePrimary, modifier = Modifier.size(20.dp))
                Text(reason, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            }
        }
    }
}

/**
 * Ctrl+F: the list's search field. From a detail, Settings or the pending
 * saves, back to the list first; a form keeps what is typed and ignores it.
 */
fun search(state: UiState, a: DesktopActions, bus: UiBus) {
    when (state.screen) {
        Screen.VaultList -> {}
        is Screen.Detail, is Screen.Site, is Screen.Preview, Screen.Pending, Screen.Settings, Screen.SharingPane, is Screen.SharingKind, is Screen.SharingMember,
        is Screen.BotAlways, is Screen.GrantLogins, is Screen.AddCode,
        Screen.Health, Screen.Activity, Screen.Backup -> a.done()
        else -> return
    }
    bus.focusSearch++
}

/**
 * Keys the window handles itself (Main passes every unhandled key here): Escape. True: handled.
 * Ctrl+F/N/L/, are the menu bar's accelerators (Main.kt), which is always
 * shown; handling them here too would act twice on one press.
 */
fun shortcut(e: KeyEvent, state: UiState, a: DesktopActions): Boolean {
    if (e.type != KeyEventType.KeyDown || e.key != Key.Escape) return false
    when {
        state.asking != null -> {}
        state.help != null -> a.closeHelp()
        state.importSheet != null -> a.closeImport()
        state.error != null -> a.dismissError()
        else -> a.back()
    }
    return true
}

/** The column a Screen draws when it has nothing to show yet. */
@Composable
fun Waiting(text: String? = null) {
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        CircularProgressIndicator()
        if (text != null) Hint(text, Modifier.padding(top = 16.dp))
    }
}
