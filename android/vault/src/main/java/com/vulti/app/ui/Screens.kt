// Every screen of docs/APP-UI.md in Compose / Material 3, with the same
// structure and words as the iPhone and Mac apps (apple/Shared/UI).
@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.vulti.app.ui

import androidx.compose.animation.AnimatedContent
import com.vulti.engine.JoinProgress
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateDpAsState
import android.app.Activity
import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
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
import androidx.compose.material3.FilterChip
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
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.vulti.app.Screen
import com.vulti.app.qrBitmap
import com.vulti.engine.Items
import com.vulti.engine.Kind
import com.vulti.engine.Sort
import com.vulti.engine.defaultLabel
import com.vulti.engine.siteToHost
import com.vulti.engine.fileLine
import com.vulti.engine.fileSize
import com.vulti.engine.fullSite
import com.vulti.engine.hasFiles
import com.vulti.engine.isBareName
import com.vulti.engine.shownKinds
import com.vulti.engine.updateTarget
import com.vulti.engine.UnsyncedChange
import com.vulti.engine.UnsyncedList
import com.vulti.engine.unsyncedLabel
import com.vulti.engine.visibleEntries
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.LoginHealth
import uniffi.vulti_ffi.PendingSave
import uniffi.vulti_ffi.PastPassword
import androidx.compose.ui.draw.rotate
import uniffi.vulti_ffi.SaveResolution
import uniffi.vulti_ffi.SharedMember
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.PasswordStyle
import uniffi.vulti_ffi.generatePassword
import uniffi.vulti_ffi.normalizeLoginUrl
import uniffi.vulti_ffi.openSiteUrl
import uniffi.vulti_ffi.passwordStrength
import uniffi.vulti_ffi.parseOtpauth
import uniffi.vulti_ffi.totpCode
import uniffi.vulti_ffi.totpFromSecret
import uniffi.vulti_ffi.wifiQr
import uniffi.vulti_ffi.activityMaxShown
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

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
    VultiTheme {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            val wifiHint = if (state.onWifi) null else NO_WIFI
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
                Screen.Scan -> ScanScreen(wifiHint, camera, a)
                Screen.VaultName -> VaultNameScreen(a)
                Screen.NoVault -> NoVaultScreen(wifiHint, a)
                is Screen.Busy -> BusyScreen(s, wifiHint, a, state.join)
                is Screen.ShowCode -> ShowCodeScreen(s.qr, s.title, wifiHint, a, state.join)
                is Screen.ShareCode -> ShareCodeScreen(s.qr, wifiHint, a)
                is Screen.ShareAsk -> ShareAskScreen(s.name, a)
                is Screen.Result -> ResultScreen(s, a, state.join)
                is Screen.Home -> LockedHome(s, state.hasMain, state.onWifi, a, state.sharedBy, state.openDialog == "leave",
                    state.hasOwnVault, state.sharedUpdatedMs, state.unsynced)
                is Screen.Unsynced -> UnsyncedScreen(s.list, state.sharedBy, a)
                is Screen.AddLocked -> EntryForm(s, null, locked = true, s.site, s.username, s.password, a, scanTotp,
                    // Add on a device with its own vault and shared logins: where to save it.
                    saveToChoice = if (!s.edit && state.hasOwnVault) state.sharedBy else null)
                Screen.VaultList -> VaultList(state, a)
                is Screen.Detail -> {
                    val e = state.entries.firstOrNull { it.id == s.id }
                    if (e?.file != null) FileDetail(e, e.file!!.blob in state.held, s.note, state.openDialog == "delete", a)
                    else if (e?.item != null) ItemDetail(e, e.id in state.decoyIds, state.openDialog == "delete", a)
                    else EntryDetail(e, e?.let { it.id in state.decoyIds }, state.openDialog == "delete", a,
                        shared = e?.let { it.id in state.sharedIds }, shareAll = state.shareAll,
                        health = e?.let { x -> state.health?.logins?.firstOrNull { it.id == x.id } })
                }
                is Screen.Edit -> {
                    val old = s.id?.let { id -> state.entries.firstOrNull { it.id == id } }
                    val f = old?.file
                    val item = old?.item
                    if (f != null) FileForm(s, old, f.name, f.size.toLong(), tooLarge = false, a)
                    else if (item != null) ItemForm(s, old, item.kind, a)
                    else if (old == null && s.kind != null) ItemForm(s, null, s.kind, a)
                    else EntryForm(s, old, locked = false, s.site, s.username, s.password, a, scanTotp)
                }
                is Screen.AddFile -> FileForm(s, null, s.name, s.size, s.tooLarge, a)
                is Screen.Preview -> PreviewScreen(state.entries.firstOrNull { it.id == s.id }, state.preview, a)
                Screen.Camera -> CameraScreen(a, takePhoto)
                Screen.Pending -> PendingList(state.pending, state.entries, a)
                is Screen.AddCode -> AddCodeScreen(s.totp, state.entries, a)
                Screen.SettingsPage -> SettingsScreen(state, a)
                Screen.Health -> HealthScreen(state, a)
                Screen.ExportKey -> ExportKeyScreen(state.minPassphrase, a)
                Screen.SaveKey -> ExportKeyScreen(state.minPassphrase, a, setup = true)
                Screen.AddVault -> AddVaultScreen(state.onWifi, a)
                is Screen.CheckKey -> CheckKeyScreen(s.error, a)
                is Screen.CheckPassphrase -> CheckPassphraseScreen(s.text, a)
                is Screen.EmergencyKeyCode -> EmergencyKeyScreen(s.qr, state.checkingKey, a)
                is Screen.OpenKey -> OpenKeyScreen(s.text, a)
                Screen.ActivityPage -> ActivityScreen(state, a)
                is Screen.KeyPicture -> KeyPictureScreen(s.image, state.checkingKey, a)
                is Screen.OpenPicture -> OpenPictureScreen(a)
            }
            }
        }
    }
}

/** Which screen this is, ignoring what it shows (Busy's steps, Home's result). */
private fun screenKey(s: Screen): Any = when (s) {
    is Screen.Detail -> "detail:${s.id}"
    is Screen.Edit -> "edit:${s.id}:${s.kind}"
    else -> s::class
}

// ------------------------------------------------------------------ pieces

private val Gutter = 16.dp

/** Every full-size button on a page has this width, on every platform. */
private val ButtonWidth = 240.dp
private val ButtonHeight = 56.dp
private val PageButton = Modifier.width(ButtonWidth).heightIn(min = ButtonHeight)

/** The one prominent button of a screen. */
@Composable
private fun Primary(text: String, onClick: () -> Unit, icon: ImageVector? = null, enabled: Boolean = true) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = PageButton,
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
    Secondary("Cancel", onClick)
}

/** The outlined button beside or under a Primary, the same size. */
@Composable
private fun Secondary(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
                      icon: ImageVector? = null) {
    // A plain word, no outline: an outline would echo the rounded fields and clash with them.
    TextButton(onClick = onClick, enabled = enabled, modifier = modifier.then(PageButton)) {
        if (icon != null) {
            Icon(icon, contentDescription = null, Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
        }
        Text(text, style = MaterialTheme.typography.titleMedium)
    }
}

/** A word in gold with no outline (the home screen's Scan and Unlock). */
@Composable
private fun Word(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null) {
    TextButton(onClick = onClick, modifier = modifier.heightIn(min = 48.dp).widthIn(min = 120.dp)) {
        if (icon != null) {
            Icon(icon, contentDescription = null, Modifier.size(22.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
    }
}

@Composable
private fun BackArrow(a: Actions) {
    IconButton(onClick = { a.back() }) { Icon(Icons.Back, contentDescription = "Back") }
}

@Composable
private fun StatusIcon(icon: ImageVector, tint: Color) {
    // Pops in: a tick or cross is news.
    val scale = remember(icon) { Animatable(0.5f) }
    LaunchedEffect(icon) { scale.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 380f)) }
    Icon(icon, contentDescription = null, tint = tint,
        modifier = Modifier.size(80.dp).graphicsLayer { scaleX = scale.value; scaleY = scale.value })
}

private val dash = "—"

/** The second segment of the filter pill and the label on a row. */
private const val DECOY = "decoy"
private const val SHARED = "shared"
private const val WITH_ME = "with me"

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
    // Typed as dots, like a password, so nobody looking at the screen reads it.
    var reveal by remember { mutableStateOf(false) }
    val go = { if (name.isNotBlank()) a.unlock(name) { error = it } }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Lock)
        Guide("Unlock vault")
    }
    OutlinedTextField(
        value = name,
        onValueChange = { name = it; error = null },
        modifier = Modifier.widthIn(max = 400.dp).fillMaxWidth().heightIn(min = 64.dp),
        textStyle = MaterialTheme.typography.titleMedium,
        placeholder = { Text("Vault name", style = MaterialTheme.typography.titleMedium) },
        leadingIcon = { Icon(Icons.Key, contentDescription = null, Modifier.size(24.dp)) },
        trailingIcon = {
            IconButton(onClick = { reveal = !reveal }) {
                Icon(if (reveal) Icons.VisibilityOff else Icons.Visibility, contentDescription = if (reveal) "Hide" else "Show")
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
            keyboardType = KeyboardType.Password, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { go() }),
    )
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary("Unlock", go, enabled = name.isNotBlank())
        TextButton(onClick = { a.back() }, modifier = Modifier.width(ButtonWidth).heightIn(min = 48.dp)) {
            Text("Cancel", style = MaterialTheme.typography.titleSmall)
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

/** Only on a phone that has no vault at all: with one, every name opens something. */
@Composable
private fun NoVaultScreen(wifiHint: String?, a: Actions) = CenteredPage {
    Guide("No vault on this device", wifiHint ?: "Create the vault on your other device, then scan it")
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
            // After a few seconds with no code: a picture emergency key is read from the image, not the camera.
            var slow by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { kotlinx.coroutines.delay(4_000); slow = true }
            if (slow) {
                Surface(shape = RoundedCornerShape(16.dp), color = Color.Black.copy(alpha = 0.6f), contentColor = Color.White) {
                    Text("An emergency key picture can't be scanned. Choose the image instead.",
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
                ) { Text("Cancel", style = MaterialTheme.typography.titleMedium) }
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
private fun BusyScreen(s: Screen.Busy, wifiHint: String?, a: Actions, join: JoinProgress? = null) = CenteredPage {
    if (join != null) JoinGraph(join)
    else if (s.done) StatusIcon(Icons.CheckCircle, linkedGreen)
    else CircularProgressIndicator(Modifier.size(56.dp), strokeWidth = 5.dp)
    Guide(s.title, wifiHint ?: s.hint)
    CancelButton { a.cancel() }
}

@Composable
private fun ShowCodeScreen(qr: String, title: String, wifiHint: String?, a: Actions, join: JoinProgress? = null) = CenteredPage {
    if (join != null) JoinGraph(join)
    Guide(title, wifiHint)
    QrCard(qr)
    CancelButton { a.cancel() }
}

/** Owner: the share QR (APP-UI.md "Sharing", "Share with a phone"). */
@Composable
private fun ShareCodeScreen(qr: String, wifiHint: String?, a: Actions) = CenteredPage {
    Guide("Scan with their device", wifiHint ?: "A device that already shares scans it again to update")
    QrCard(qr)
    CancelButton { a.cancel() }
}

/** Owner: a new phone scanned the share QR. */
@Composable
private fun ShareAskScreen(name: String, a: Actions) = CenteredPage {
    Guide("Share with $name?")
    Primary("Share", { a.answerShare(true) })
    Secondary("Don't", { a.answerShare(false) })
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
private fun ResultScreen(s: Screen.Result, a: Actions, join: JoinProgress? = null) = CenteredPage {
    if (s.ok && join != null) JoinGraph(join)
    else if (s.ok) StatusIcon(Icons.CheckCircle, linkedGreen) else StatusIcon(Icons.Cancel, MaterialTheme.colorScheme.error)
    Guide(s.line, s.hint)
    Primary("Done", { a.home() })
}

// ------------------------------------------------------------- locked home

/** Get and Add belong to the main vault; a phone without one shows only Scan and Unlock. */
@Composable
private fun LockedHome(s: Screen.Home, hasMain: Boolean, onWifi: Boolean, a: Actions,
                       sharedBy: String? = null, leaveOpen: Boolean = false, hasOwnVault: Boolean = true, updatedMs: Long = 0,
                       unsynced: Int = 0) {
    // How Vulti works: opens by itself the first time, then from the (?).
    HelpOnce(HelpTopic.HowItWorks)
    Box(Modifier.fillMaxSize()) {
        // Shared logins are not named here: Get just finds them. A phone whose
        // only logins are shared ones has Leave at the foot of How Vulti works.
        LockedHomeContent(s, hasMain, onWifi, a, if (hasOwnVault) null else sharedBy, leaveOpen, updatedMs, unsynced)
    }
}

/** The top of the home screen: the logo, the name and what Vulti is for, with How Vulti works beside it. */
@Composable
private fun Brand(modifier: Modifier = Modifier, leave: (@Composable () -> Unit)? = null) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier) {
        VultiMark(Modifier.size(64.dp))
        Text("VULTI", style = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.Bold, letterSpacing = 4.sp),
            color = MaterialTheme.colorScheme.onSurface)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("A private vault for passwords, files and 2FA codes", style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f, fill = false))
            HelpButton(HelpTopic.HowItWorks, extra = leave)
        }
    }
}

/** Vulti's logo: the gold shield with its keyhole (as drawn in the help pictures). */
@Composable
fun VultiMark(modifier: Modifier = Modifier) {
    val gold = MaterialTheme.colorScheme.primary
    val paper = MaterialTheme.colorScheme.surface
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
private fun LockedHomeContent(s: Screen.Home, hasMain: Boolean, onWifi: Boolean, a: Actions,
                              sharedBy: String?, leaveOpen: Boolean, updatedMs: Long = 0, unsynced: Int = 0) {
    if (!hasMain) {
        CenteredPage { Brand(); UnlockButtons(null, onWifi, a, addVault = true) }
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
    // While searching or showing a result the unlock buttons step aside; a
    // tap on empty space ends both and gives them back.
    var searching by remember { mutableStateOf(false) }
    val showingResult = current && (s.found != null || s.notFound != null)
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
        // The Get field stays put; results open below it.
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 480.dp).verticalScroll(rememberScrollState())
                    .padding(top = topPad, bottom = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // What Vulti is, while nothing else is showing.
                AnimatedVisibility(!showingResult,
                    enter = fadeIn(tween(320)) + expandVertically(tween(320)),
                    exit = fadeOut(tween(200)) + shrinkVertically(tween(320))) {
                    Brand(Modifier.padding(bottom = 56.dp), leave = sharedBy?.let { from -> { SharedByLine(from, leaveOpen, a, updatedMs) } })
                }
                // Saves made while locked that have not joined the vault yet; a tap lists them.
                if (unsynced > 0 && !showingResult) UnsyncedLabel(unsynced, a)
                Row(verticalAlignment = Alignment.Top) {
                    OutlinedTextField(
                        value = site,
                        onValueChange = { site = it },
                        // Get is what the home screen is for: the biggest field and the filled button.
                        modifier = Modifier.weight(1f).heightIn(min = 64.dp).onFocusChanged { searching = it.isFocused },
                        textStyle = MaterialTheme.typography.titleMedium,
                        placeholder = { Text("Site, App or File", style = MaterialTheme.typography.titleMedium) },
                        leadingIcon = { Icon(Icons.Search, contentDescription = null, Modifier.size(26.dp)) },
                        colors = OutlinedTextFieldDefaults.colors(
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                        ),
                        trailingIcon = if (site.isEmpty()) null else {
                            { IconButton(onClick = { site = "" }) { Icon(Icons.Close, contentDescription = "Clear") } }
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
                        Button(onClick = get, enabled = site.isNotBlank() && !showingResult,
                            modifier = Modifier.height(64.dp).widthIn(min = 96.dp).fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 26.dp)) {
                            Text("Get", style = MaterialTheme.typography.titleMedium)
                        }
                        // Add while locked; gone while searching (focused, text typed or a result showing).
                        if (!showingResult && !searching && site.isEmpty()) {
                            TextButton(onClick = { focus.clearFocus(); a.openAddLocked("") },
                                modifier = Modifier.height(44.dp).fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
                                Icon(Icons.Add, contentDescription = "Add", Modifier.size(28.dp))
                            }
                        }
                    }
                    Box(Modifier.height(64.dp), contentAlignment = Alignment.Center) { HelpButton(HelpTopic.WhileLocked) }
                }
                AnimatedVisibility(shownFound != null,
                    enter = fadeIn(tween(320, delayMillis = 80)) + slideInVertically(tween(320, delayMillis = 80)) { it / 8 },
                    exit = fadeOut(tween(180))) {
                  Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    val found = lastFound ?: return@Column
                    found.logins.forEach { c ->
                        val fileName = c.file
                        if (fileName != null) {
                            FileCard(c.site, fileName) { a.startUnlock() }
                            return@forEach
                        }
                        // Taps on a card stay on the card.
                        Card(Modifier.fillMaxWidth().pointerInput(Unit) { detectTapGestures { } },
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                            // A standalone code has no username/password; show only the code.
                            val standalone = c.username.isEmpty() && c.password.isEmpty() && c.totp != null
                            Row(Modifier.fillMaxWidth().padding(start = Gutter, end = 4.dp, top = 4.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(c.site, Modifier.weight(1f, fill = false).padding(top = 8.dp),
                                    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                                // From the logins someone shared: an Edit goes to them.
                                if (c.shared) Box(Modifier.padding(start = 8.dp, top = 8.dp)) { SharedLabel() }
                                Spacer(Modifier.weight(1f))
                                if (!standalone) {
                                    TextButton(onClick = { a.editLocked(c) }) {
                                        Text("Edit", style = MaterialTheme.typography.titleSmall)
                                    }
                                }
                            }
                            if (!standalone) {
                                ValueRow("Username", c.username, secret = false, a)
                                HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
                                ValueRow("Password", c.password, secret = true, a)
                                if (c.notes.isNotEmpty()) {
                                    HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
                                    ValueRow("Notes", c.notes, secret = false, a)
                                }
                            }
                            c.totp?.let { code ->
                                if (!standalone) HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
                                TotpRow(code, a)
                            }
                        }
                    }
                  }
                }
                AnimatedVisibility(shownNone != null,
                    enter = fadeIn(tween(320, delayMillis = 80)) + slideInVertically(tween(320, delayMillis = 80)) { it / 4 },
                    exit = fadeOut(tween(180))) {
                    val none = lastNone ?: ""
                    // Room under the field, two quiet lines, then Add as a word (like Unlock).
                    Column(Modifier.padding(top = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("None found", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                        if (isBareName(none)) {
                            Hint("Try the full site, e.g. ${fullSite(none)}", Modifier.padding(top = 4.dp))
                        }
                        Word("Add", { a.openAddLocked(fullSite(none)) }, Modifier.padding(top = 12.dp), icon = Icons.Add)
                    }
                }
            }
        }
        AnimatedVisibility(!searching && !showingResult && !WindowInsets.isImeVisible,
            enter = fadeIn(tween(250)) + slideInVertically(tween(250)) { it / 4 },
            exit = fadeOut(tween(200)) + slideOutVertically(tween(200)) { it / 4 }) {
            Box(Modifier.fillMaxWidth().padding(bottom = 24.dp), contentAlignment = Alignment.Center) {
                UnlockButtons(s.note, onWifi, a)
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
private fun SharedByLine(from: String, openAtStart: Boolean, a: Actions, updatedMs: Long = 0) {
    var confirm by remember { mutableStateOf(openAtStart) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        val updated = if (updatedMs > 0) " · Updated " + android.text.format.DateUtils.formatSameDayTime(updatedMs, System.currentTimeMillis(),
            java.text.DateFormat.SHORT, java.text.DateFormat.SHORT) else ""
        Text("Shared by $from$updated", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        TextButton(onClick = { confirm = true },
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
            Text("Leave", style = MaterialTheme.typography.labelLarge)
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Remove the shared logins from this device?") },
            confirmButton = {
                TextButton(onClick = { confirm = false; a.leave() },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Leave") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}

/** A fixed value in a form: a small label over the value. */
@Composable
private fun FixedRow(label: String, value: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(2.dp))
        Text(value.ifEmpty { "—" }, style = MaterialTheme.typography.bodyLarge)
    }
}

/** A file found by Get while locked: its name only. Opening it needs a full unlock. */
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
        HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
        TextButton(onClick = unlock, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Icon(Icons.Lock, contentDescription = null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Unlock to open", style = MaterialTheme.typography.titleSmall)
        }
    }
}

/** Scan another device's code (primary), or Unlock to show one for another phone. */
@Composable
private fun UnlockButtons(note: String?, onWifi: Boolean, a: Actions, addVault: Boolean = false) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        note?.let { Hint(it, Modifier.padding(bottom = 24.dp)) }
        // Get above is the lead; unlocking is the way to the full list.
        // Plain gold words, no outline: they sit quietly under the search field.
        Word("Scan", { a.startScan() }, icon = Icons.QrScan)
        Word("Unlock", { a.startUnlock() }, Modifier.padding(top = 4.dp), icon = Icons.Lock)
        // A device with no vault can host a new one (any device can host setup).
        if (addVault) Word("Add vault", { a.openAddVault() }, Modifier.padding(top = 4.dp), icon = Icons.Add)
        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Hint(if (onWifi) "Scan a Vulti code, or Unlock to show one" else NO_WIFI)
            HelpButton(HelpTopic.Unlocking)
        }
    }
}

// -------------------------------------------------------- unsynced changes

/** "3 unsynced changes" above the Get field, only while there are some. A tap asks for the user check and opens the list. */
@Composable
private fun UnsyncedLabel(count: Int, a: Actions) {
    TextButton(onClick = { a.openUnsynced() }, colors = ButtonDefaults.textButtonColors(contentColor = reviewAmber)) {
        Text(unsyncedLabel(count), style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium))
    }
}

/** How this phone's own unsynced changes sync, one short line each, in the order shown. */
private fun unsyncedOwnLines(): List<String> = listOf(
    "Saved on this phone while locked.",
    // Automatic sync first: it needs nothing done here.
    "Open Vulti near your other devices to sync them: when one is unlocked on the same Wi-Fi, they sync by themselves.",
    "Or unlock here with another of your devices.",
)

/** The same for saves to the logins [from] shares with this phone. */
private fun unsyncedSharedLines(from: String): List<String> = listOf(
    "Saved for $from.",
    "Open Vulti near $from's device to send them: when it is unlocked on the same Wi-Fi, they go by themselves.",
    "Or scan $from's share code.",
)

/** The list behind the label: what was saved (never a password), then how it syncs. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UnsyncedScreen(list: UnsyncedList, sharedBy: String?, a: Actions) {
    val own = list.changes.filter { !it.shared }
    val shared = list.changes.filter { it.shared }
    Scaffold(topBar = { TopAppBar(title = { Text("Unsynced changes") }, navigationIcon = { BackArrow(a) }) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = Gutter).padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (own.isNotEmpty()) {
                UnsyncedGroup(own, unsyncedOwnLines())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Word("Unlock", { a.startUnlock() })
                    Word("Scan", { a.startScan() }, icon = Icons.QrScan)
                }
            }
            if (shared.isNotEmpty()) {
                UnsyncedGroup(shared, unsyncedSharedLines(sharedBy ?: "their owner"))
                if (own.isEmpty()) Word("Scan", { a.startScan() }, icon = Icons.QrScan)
            }
            if (list.more > 0) Hint("and ${list.more} more")
        }
    }
}

@Composable
private fun UnsyncedGroup(changes: List<UnsyncedChange>, lines: List<String>) {
    Card(Modifier.fillMaxWidth().widthIn(max = 480.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        changes.forEachIndexed { i, c ->
            if (i > 0) HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(c.site ?: "Saved change", style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    if (c.username.isNotEmpty()) {
                        Text(c.username, style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                }
                Column(Modifier.padding(start = 12.dp), horizontalAlignment = Alignment.End) {
                    if (c.site != null) {
                        Text(c.what, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = reviewAmber)
                    }
                    if (c.atMs > 0) {
                        Text(ago(c.atMs), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) { lines.forEach { Hint(it) } }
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
 * Add (locked: Site, Username, Password, Notes; unlocked: also Quick
 * access) and Edit. A full-screen form: Cancel at the top left, Save at the
 * top right, so both stay in reach with the keyboard up.
 */
@Composable
private fun EntryForm(key: Screen, old: Entry?, locked: Boolean, site0: String, user0: String, pass0: String, a: Actions,
                      scanTotp: @Composable ((Totp?) -> Unit) -> Unit = {}, saveToChoice: String? = null) {
    // "Save to": My vault, or the logins <name> shared (their owner gets it). The last choice is kept.
    val savePrefs = LocalContext.current.getSharedPreferences("saveTo", android.content.Context.MODE_PRIVATE)
    var toShared by remember(key) { mutableStateOf(savePrefs.getBoolean("shared", false)) }
    var site by rememberSaveable(key) { mutableStateOf(old?.host ?: site0) }
    var username by rememberSaveable(key) { mutableStateOf(old?.username ?: user0) }
    var password by rememberSaveable(key) { mutableStateOf(old?.password ?: pass0) }
    var notes by rememberSaveable(key) { mutableStateOf(old?.notes ?: (key as? Screen.AddLocked)?.notes ?: "") }
    // The optional login page, as typed; prefilled from the entry, or from an address shared to Vulti.
    var loginPage by rememberSaveable(key) {
        mutableStateOf(old?.loginUrl ?: (key as? Screen.AddLocked)?.loginPage ?: (key as? Screen.Edit)?.loginPage ?: "")
    }
    var quick by rememberSaveable(key) { mutableStateOf(old?.quick ?: true) }
    var reveal by rememberSaveable(key) { mutableStateOf(false) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    // The one-time code, if any. Held as its parsed form across recomposition.
    var totp by remember(key) { mutableStateOf(old?.totp ?: (key as? Screen.Edit)?.totp) }
    var addingCode by remember(key) { mutableStateOf(false) }
    var scanning by remember(key) { mutableStateOf(false) }
    // Locked Edit: username, password and notes; the site stays (another
    // site would be another login).
    val lockedEdit = locked && (key as? Screen.AddLocked)?.edit == true
    val notes0 = (key as? Screen.AddLocked)?.notes ?: ""
    val canSave = site.isNotBlank() && (!locked || password.isNotEmpty()) &&
        (!lockedEdit || password != pass0 || username != user0 || notes != notes0)
    val save = {
        if (canSave) {
            error = null
            if (locked) {
                if (saveToChoice != null) savePrefs.edit().putBoolean("shared", toShared).apply()
                a.saveLocked(site, username, password, notes, if (saveToChoice != null) toShared else null,
                    if (lockedEdit) "" else loginPage) { error = it }
            }
            else a.saveEntry((key as? Screen.Edit)?.id, site, username, password, notes, quick, totp, loginPage) { error = it }
        }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (old != null || lockedEdit) "Edit" else "Add") },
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
            if (saveToChoice != null) SaveToChoice(saveToChoice, toShared) { toShared = it }
            if (lockedEdit) {
                FixedRow("Site", site)
                OutlinedTextField(
                    value = username, onValueChange = { username = it },
                    label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = plain.copy(keyboardType = KeyboardType.Email),
                )
            } else {
            OutlinedTextField(
                value = site, onValueChange = { site = it; error = null },
                label = { Text("Site") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                isError = error != null, supportingText = error?.let { { Text(it) } },
                keyboardOptions = plain.copy(keyboardType = KeyboardType.Uri),
            )
            // The sign-in address, when it is not simply the site. Says so when what is typed is not kept.
            val pageKept = loginPage.isBlank() || siteToHost(site)?.let { normalizeLoginUrl(loginPage, it) } != null
            OutlinedTextField(
                value = loginPage, onValueChange = { loginPage = it },
                label = { Text("Login page (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                supportingText = if (pageKept) null else {
                    { Text("Not kept: it needs an address with a page, such as https://accounts.example.com/signin.") }
                },
                keyboardOptions = plain.copy(keyboardType = KeyboardType.Uri),
            )
            OutlinedTextField(
                value = username, onValueChange = { username = it },
                label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = plain.copy(keyboardType = KeyboardType.Email),
            )
            }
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
                keyboardOptions = plain.copy(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onDone = { save() }),
                isError = lockedEdit && error != null,
                supportingText = if (lockedEdit) { { Text(error ?: "Approve at next unlock.") } } else null,
            )
            PasswordGenerator(key) { password = it; reveal = true }
            run {
                OutlinedTextField(
                    value = notes, onValueChange = { notes = it },
                    label = { Text("Notes") }, minLines = 3, maxLines = 8, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                )
            }
            if (!locked) {
                ListItem(
                    headlineContent = { Text("Quick access") },
                    trailingContent = { Switch(checked = quick, onCheckedChange = null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clip(RoundedCornerShape(12.dp))
                        .selectable(selected = quick, role = Role.Switch) { quick = !quick },
                )
                Text("One-time code", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                val code = totp
                if (code != null) {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                        TotpRow(code)
                    }
                    TextButton(onClick = { totp = null }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                        Text("Remove code")
                    }
                } else if (scanning) {
                    Box(Modifier.fillMaxWidth().height(260.dp).clip(RoundedCornerShape(12.dp))) {
                        scanTotp { t ->
                            scanning = false
                            if (t != null) {
                                totp = t
                                if (site.isBlank() && t.issuer.isNotBlank()) site = t.issuer
                                if (username.isBlank() && t.account.isNotBlank()) username = t.account
                            }
                        }
                    }
                    TextButton(onClick = { scanning = false }) { Text("Cancel scan") }
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { scanning = true }, modifier = Modifier.weight(1f)) { Text("Scan QR") }
                        TextButton(onClick = { addingCode = true }, modifier = Modifier.weight(1f)) { Text("Enter key") }
                    }
                }
            }
        }
    }
    if (addingCode) {
        TotpKeyDialog(issuer = site, account = username, onDismiss = { addingCode = false }) { t ->
            totp = t
            addingCode = false
            if (site.isBlank() && t.issuer.isNotBlank()) site = t.issuer
            if (username.isBlank() && t.account.isNotBlank()) username = t.account
        }
    }
}

/**
 * Enter a one-time-code setup key by hand, or paste an otpauth:// link (what
 * a site shows under "can't scan?"). Issuer and account default to the entry.
 */
@Composable
private fun TotpKeyDialog(issuer: String, account: String, onDismiss: () -> Unit, onAdd: (Totp) -> Unit) {
    var key by remember { mutableStateOf("") }
    var bad by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("One-time code") },
        text = {
            OutlinedTextField(
                value = key, onValueChange = { key = it; bad = false },
                label = { Text("Setup key or otpauth:// link") },
                isError = bad, supportingText = if (bad) ({ Text("That isn't a valid setup key.") }) else null,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = {
                val t = parseTotp(key, issuer, account)
                if (t != null) onAdd(t) else bad = true
            }, enabled = key.isNotBlank()) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** A full otpauth:// link, or a bare base32 setup key (issuer/account fall back to the entry's). */
private fun parseTotp(text: String, issuer: String, account: String): Totp? {
    val t = text.trim()
    return try {
        if (t.startsWith("otpauth://", ignoreCase = true)) parseOtpauth(t)
        else totpFromSecret(t, issuer.trim(), account.trim())
    } catch (e: Exception) {
        null
    }
}

/**
 * A live one-time code: grouped digits, a countdown ring that rolls the code
 * over each period, and a copy button. Shows an error if the secret is bad.
 */
@Composable
private fun TotpRow(totp: Totp, a: Actions? = null) {
    var code by remember(totp) { mutableStateOf("") }
    var remaining by remember(totp) { mutableStateOf(0u) }
    var period by remember(totp) { mutableStateOf(30u) }
    var failed by remember(totp) { mutableStateOf(false) }
    LaunchedEffect(totp) {
        while (true) {
            try {
                val c = totpCode(totp, System.currentTimeMillis().toULong() / 1000u)
                code = c.code; remaining = c.secondsRemaining.toUInt(); period = c.period; failed = false
            } catch (e: Exception) {
                failed = true
            }
            kotlinx.coroutines.delay(1000)
        }
    }
    Row(Modifier.fillMaxWidth().padding(start = Gutter, end = 4.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("One-time code", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(2.dp))
            if (failed) {
                Text("Invalid code", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.error)
            } else {
                SelectionContainer {
                    Text(grouped(code), style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace)
                }
            }
        }
        if (!failed) {
            CountdownRing(remaining, period)
            if (a != null) {
                Spacer(Modifier.width(4.dp))
                IconButton(onClick = { a.copy(code, true) }, enabled = code.isNotEmpty()) {
                    Icon(Icons.Copy, contentDescription = "Copy code")
                }
            }
        }
    }
}

/** A shrinking ring with the seconds left, red in the last five seconds. */
@Composable
private fun CountdownRing(remaining: UInt, period: UInt) {
    val frac = if (period == 0u) 0f else remaining.toFloat() / period.toFloat()
    val color = if (remaining <= 5u) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.outlineVariant
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(32.dp)) {
        Canvas(Modifier.size(28.dp)) {
            val stroke = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
            drawArc(track, -90f, 360f, false, style = stroke)
            drawArc(color, -90f, 360f * frac, false, style = stroke)
        }
        Text("$remaining", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** "123 456" / "1234 5678"; left as-is for other lengths. */
private fun grouped(s: String): String =
    if (s.length == 6 || s.length == 8) "${s.substring(0, s.length / 2)} ${s.substring(s.length / 2)}" else s

// ------------------------------------------------------------- vault list

@Composable
private fun VaultList(state: UiState, a: Actions) {
    val all = state.entries
    // The filter is there only while the vault holds a file; without one it is All.
    val withFiles = remember(all) { hasFiles(all) }
    val kind = if (withFiles) state.kind else Kind.ALL
    val only = when {
        state.decoyOnly -> state.decoyIds
        state.sharedOnly -> state.sharedIds
        else -> null
    }
    val visible = remember(all, state.query, state.sort, kind, only) { visibleEntries(all, state.query, state.sort, kind, only) }
    val empty = state.ready && all.isEmpty()
    // Filling in browsers: once, after the first unlock on this device.
    HelpOnce(HelpTopic.Autofill)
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
                    if (withFiles) KindMenu(kind, shownKinds(all, kind).associateWith { k -> all.count { k.matches(it) && (only == null || it.id in only) } },
                        state.openDialog == "filter", a)
                    SortMenu(state.sort, state.openDialog == "sort", a)
                    IconButton(onClick = { a.openSettings() }) { Icon(Icons.Settings, contentDescription = "Settings") }
                },
            )
        },
        floatingActionButton = {
            if (state.ready && !empty) {
                AddMenu(state.openDialog == "add", a) { open -> FloatingActionButton(onClick = open) { Icon(Icons.Add, contentDescription = "Add") } }
            }
        },
        bottomBar = { LinkStatus(state.linkedTo, state.syncedAtMs) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
            if (state.openedWithKey) OpenedWithKeyLine(a)
            else if (state.keyNotSaved) KeyNotSavedLine(a)
            val withMe = state.sharedBy != null
            if (state.ready && (!empty || withMe)) DecoyPill(state.vaultName ?: "", state.decoyOnly, state.sharedOnly,
                if (withMe) state.withMeOnly else null, a)
            if (!empty || (withMe && state.withMeOnly)) SearchField(state.query, a)
            when {
                !state.ready -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                withMe && state.withMeOnly -> SharedWithMe(state, a)
                empty -> EmptyVault(state.openDialog == "add", a)
                else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 88.dp)) {
                    if (state.pending.isNotEmpty()) item(key = "pending") { PendingBanner(state.pending.size, a) }
                    // The shared filter is where sharing is run from: the share code and who gets what, above its list.
                    if (state.sharedOnly) item(key = "sharing") {
                        Column {
                            ShowShareCode(a)
                            SectionHeader("Shared with")
                            MemberRows(state.members, state.sharedDigest)
                            HorizontalDivider(Modifier.padding(top = 8.dp))
                        }
                    }
                    if (!state.decoyOnly && !state.sharedOnly) state.health?.let { h -> if (h.checked > 0u) item(key = "health") { HealthBanner(h, a) } }
                    items(visible, key = { it.id }) { e ->
                        // null: no label and no menu (a file). Items go in the decoy but are never shared.
                        val inDecoy = if (e.file == null) e.id in state.decoyIds else null
                        EntryRow(e, inDecoy, state.openDialog == "row" && e.id == visible.firstOrNull()?.id,
                            onToggle = { on -> a.setInDecoy(e.id, on) },
                            shared = if (e.file == null && e.item == null) e.id in state.sharedIds else null, shareAll = state.shareAll,
                            onShare = { on -> a.setShared(e.id, on) }) { a.openDetail(e.id) }
                    }
                    if (visible.isEmpty()) item(key = "none") {
                        Text("None found", Modifier.fillMaxWidth().padding(top = 48.dp), textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

/**
 * The filter pill at the top of the list: `<vault name as typed>` shows
 * everything, `shared` only what other people get, `decoy` only what is
 * marked for the decoy. Search and sort apply within each.
 */
@Composable
private fun DecoyPill(vaultName: String, decoyOnly: Boolean, sharedOnly: Boolean, withMe: Boolean?, a: Actions) {
    val current = if (withMe == true) 3 else if (decoyOnly) 2 else if (sharedOnly) 1 else 0
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(top = 4.dp).padding(horizontal = if (withMe != null) 12.dp else 0.dp),
        horizontalArrangement = if (withMe != null) Arrangement.Start else Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically) {
        if (withMe == null) Spacer(Modifier.width(48.dp))
        Surface(shape = CircleShape, color = colors.surfaceContainerHigh, modifier = Modifier.weight(1f, fill = false)) {
            Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                for ((label, value) in listOf(vaultName to 0, SHARED to 1, DECOY to 2)) {
                    val selected = current == value
                    Surface(
                        shape = CircleShape,
                        color = if (selected) colors.secondaryContainer else Color.Transparent,
                        contentColor = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                        modifier = Modifier.clip(CircleShape)
                            .selectable(selected = selected, role = Role.Tab) {
                                when (value) {
                                    0 -> { a.setDecoyOnly(false); a.setSharedOnly(false); a.setWithMeOnly(false) }
                                    1 -> a.setSharedOnly(true)
                                    else -> a.setDecoyOnly(true)
                                }
                            },
                    ) {
                        // With "with me" beside them the segments fit a narrow phone: the name gives way first.
                        val narrow = withMe != null
                        Box(Modifier.heightIn(min = 40.dp).widthIn(min = if (narrow) 56.dp else 72.dp, max = if (narrow) 110.dp else 140.dp)
                            .padding(horizontal = if (narrow) 8.dp else 12.dp),
                            contentAlignment = Alignment.Center) {
                            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        // The shared segment has its own help; the others the decoy's.
        // Each pill's own help: the vault, sharing, or the decoy.
        val topic = when (current) { 0 -> HelpTopic.Vault; 2 -> HelpTopic.Decoy; else -> HelpTopic.Sharing }
        key(topic) { HelpButton(topic) }
        // Someone else's logins: apart from this vault's, at the right end.
        if (withMe != null) {
            Spacer(Modifier.weight(0.01f).widthIn(min = 4.dp))
            val on = current == 3
            Surface(
                shape = CircleShape,
                color = if (on) colors.primary else Color.Transparent,
                contentColor = if (on) colors.onPrimary else colors.primary,
                border = BorderStroke(1.dp, colors.primary),
                modifier = Modifier.clip(CircleShape).selectable(selected = on, role = Role.Tab) { a.setWithMeOnly(!on) },
            ) {
                Box(Modifier.heightIn(min = 36.dp).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                    Text(WITH_ME, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
            }
        }
    }
}

/** "with me": the sites someone shared with this phone, names only; who and Leave under them. */
@Composable
private fun SharedWithMe(state: UiState, a: Actions) {
    val from = state.sharedBy ?: return
    val q = state.query.trim().lowercase()
    val sites = state.sharedSites?.filter { q.isEmpty() || it.contains(q) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        when {
            state.sharedSitesMissing -> item { Hint("Scan $from's code again to see them", Modifier.padding(Gutter)) }
            sites == null -> item {
                Box(Modifier.fillMaxWidth().padding(top = 48.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
            sites.isEmpty() -> item {
                Text(if (q.isEmpty()) "Nothing shared yet" else "None found", Modifier.fillMaxWidth().padding(top = 48.dp),
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            else -> items(sites, key = { it }) { site ->
                ListItem(headlineContent = { Text(site) })
            }
        }
        item { Box(Modifier.padding(horizontal = 8.dp, vertical = 8.dp)) { SharedByLine(from, state.openDialog == "leave", a, state.sharedUpdatedMs) } }
    }
}

/**
 * Add's "Save to" on a device with its own vault and logins [from] shared
 * with it: My vault, or theirs (they get it when they next connect).
 */
@Composable
private fun SaveToChoice(from: String, toShared: Boolean, set: (Boolean) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Save to", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !toShared, onClick = { set(false) }, label = { Text("My vault") })
            FilterChip(selected = toShared, onClick = { set(true) }, label = { Text("Shared by $from") })
        }
    }
}

/** The small "shared" pill on a row that other people get. */
@Composable
private fun SharedLabel() = RowLabel(SHARED, linkedGreen)

/** The small "decoy" pill on a row that is in the decoy. */
@Composable
private fun DecoyLabel() = RowLabel(DECOY, decoyRed)

/** A small tinted pill on a row: green "shared", red "decoy" (the same on Apple). */
@Composable
private fun RowLabel(text: String, color: Color) {
    Surface(shape = CircleShape, color = color.copy(alpha = 0.15f), contentColor = color) {
        Text(text, Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold))
    }
}

/** "+": Login, File, or an item kind. [button] opens the menu. */
@Composable
private fun AddMenu(openAtStart: Boolean, a: Actions, button: @Composable (open: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(openAtStart) }
    Box {
        button { open = true }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Login") }, leadingIcon = { Icon(Icons.Key, contentDescription = null) },
                onClick = { open = false; a.openEdit(null) })
            DropdownMenuItem(text = { Text("File") }, leadingIcon = { Icon(Icons.File, contentDescription = null) },
                onClick = { open = false; a.pickFile() })
            DropdownMenuItem(text = { Text("Take Photo") }, leadingIcon = { Icon(Icons.File, contentDescription = null) },
                onClick = { open = false; a.takePhoto() })
            DropdownMenuItem(text = { Text("Choose from Photos") }, leadingIcon = { Icon(Icons.File, contentDescription = null) },
                onClick = { open = false; a.pickPhotos() })
            Items.kinds.forEach { k ->
                DropdownMenuItem(text = { Text(k.name) }, leadingIcon = { Icon(itemIcon(k.kind), contentDescription = null) },
                    onClick = { open = false; a.openNewItem(k.kind) })
            }
        }
    }
}

/** All / Logins / Files, beside the sort menu. Its button names the current choice. */
@Composable
private fun KindMenu(kind: Kind, counts: Map<Kind, Int>, openAtStart: Boolean, a: Actions) {
    var open by remember { mutableStateOf(openAtStart) }
    Box {
        TextButton(onClick = { open = true }, modifier = Modifier.semantics { contentDescription = "Show ${kind.label}" }) {
            Text(kind.label, style = MaterialTheme.typography.titleSmall)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            counts.keys.forEach { k ->
                DropdownMenuItem(
                    // What each option would show (the decoy segment applies; the search does not).
                    text = { Text("${k.label} (${counts[k] ?: 0})") },
                    onClick = { a.setKind(k); open = false },
                    trailingIcon = { if (k == kind) Icon(Icons.Check, contentDescription = "Selected") },
                )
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

/** A file's icon: a document instead of the login's monogram. */
@Composable
private fun FileIcon() {
    Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
        Icon(Icons.File, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(22.dp))
    }
}

/**
 * [inDecoy]: whether a login is marked "Show in decoy"; null for a file,
 * which cannot be. [shared]: whether other people get it; null for a file.
 * A long press on a login opens its quick actions: Add to decoy / Remove
 * from decoy, and Share / Stop sharing (disabled while [shareAll]).
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun EntryRow(e: Entry, inDecoy: Boolean?, menuOpen: Boolean, onToggle: (Boolean) -> Unit,
                     shared: Boolean? = null, shareAll: Boolean = false, onShare: (Boolean) -> Unit = {}, onClick: () -> Unit) {
    // A passkey is never shared: it stays on this vault's devices.
    @Suppress("NAME_SHADOWING") val shared = if (e.passkey != null) null else shared
    val line = loginLine(e)
    val f = e.file
    if (f != null) {
        // The label, and under it the type and size: "PDF · 1.2 MB".
        ListItem(
            headlineContent = { Text(f.label.ifEmpty { dash }) },
            supportingContent = { Text(fileLine(f)) },
            leadingContent = { FileIcon() },
            modifier = Modifier.clickable(onClick = onClick).padding(horizontal = 4.dp),
        )
        return
    }
    val item = e.item
    if (item != null && inDecoy != null) {
        // The title, the kind under it, and the decoy pill; a long press for Add to / Remove from decoy.
        var menu by remember { mutableStateOf(menuOpen) }
        val action = if (inDecoy) "Remove from decoy" else "Add to decoy"
        Box {
            ListItem(
                headlineContent = { Text(Items.title(item)) },
                supportingContent = { Text(Items.subtitle(item)) },
                leadingContent = { ItemIcon(item.kind) },
                trailingContent = if (inDecoy) ({ DecoyLabel() }) else null,
                modifier = Modifier
                    .combinedClickable(onClick = onClick, onLongClick = { menu = true }, onLongClickLabel = action)
                    .padding(horizontal = 4.dp),
            )
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text(action) }, onClick = { menu = false; onToggle(!inDecoy) })
            }
        }
        return
    }
    if (inDecoy == null) {
        ListItem(
            headlineContent = { Text(e.host.ifEmpty { dash }) },
            supportingContent = line?.let { { Text(it) } },
            leadingContent = { Monogram(e.host) },
            modifier = Modifier.clickable(onClick = onClick).padding(horizontal = 4.dp),
        )
        return
    }
    var menu by remember { mutableStateOf(menuOpen) }
    val action = if (inDecoy) "Remove from decoy" else "Add to decoy"
    Box {
        ListItem(
            headlineContent = { Text(e.host.ifEmpty { dash }) },
            supportingContent = line?.let { { Text(it) } },
            leadingContent = { Monogram(e.host) },
            trailingContent = if (inDecoy || shared == true) ({
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (shared == true) SharedLabel()
                    if (inDecoy) DecoyLabel()
                }
            }) else null,
            modifier = Modifier
                .combinedClickable(onClick = onClick, onLongClick = { menu = true }, onLongClickLabel = action)
                .padding(horizontal = 4.dp),
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(action) }, onClick = { menu = false; onToggle(!inDecoy) })
            if (shared != null) {
                DropdownMenuItem(text = { Text(if (shared) "Stop sharing" else "Share") }, enabled = !shareAll,
                    onClick = { menu = false; onShare(!shared) })
            }
        }
    }
}

/** Under a site in the list: its username, and "Passkey" for a passkey's own entry. */
private fun loginLine(e: Entry): String? = when {
    e.passkey != null -> listOf(e.username, "Passkey").filter { it.isNotEmpty() }.joinToString(" · ")
    e.username.isEmpty() -> null
    else -> e.username
}

@Composable
private fun EmptyVault(menuOpen: Boolean, a: Actions) {
    Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text("Nothing here yet", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(24.dp))
        AddMenu(menuOpen, a) { open ->
            LargeFloatingActionButton(onClick = open) { Icon(Icons.Add, contentDescription = "Add", Modifier.size(36.dp)) }
        }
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

/** [inDecoy]: the "Show in decoy" switch; null only when the entry is gone. */
@Composable
private fun EntryDetail(e: Entry?, inDecoy: Boolean?, confirmOpen: Boolean, a: Actions,
                        shared: Boolean? = null, shareAll: Boolean = false, health: LoginHealth? = null) {
    var confirm by remember { mutableStateOf(confirmOpen) }
    // A passkey is not edited (its key is the site's) and never shared.
    val passkey = e?.passkey
    @Suppress("NAME_SHADOWING") val shared = if (passkey != null) null else shared
    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { BackArrow(a) },
                actions = {
                    if (e != null && passkey == null) TextButton(onClick = { a.openEdit(e.id) }, modifier = Modifier.padding(end = 4.dp)) {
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
            if (passkey != null) {
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    ValueRow("Username", e.username, secret = false, a)
                    HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
                    InfoRow("Passkey", "Sign in to ${passkey.rpId} with Vulti")
                }
            } else if (!(e.username.isEmpty() && e.password.isEmpty())) {
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    ValueRow("Username", e.username, secret = false, a)
                    HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
                    ValueRow("Password", e.password, secret = true, a)
                }
            }
            e.totp?.let { code ->
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    TotpRow(code, a)
                }
            }
            if (e.password.isNotEmpty()) HealthCard(e, health, a)
            // The login page, if the login has one, and Open site: that page, or https://<site>/.
            val open = if (passkey == null || e.password.isNotEmpty()) openSiteUrl(e.host, e.loginUrl) else null
            if (open != null) {
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    e.loginUrl?.let { InfoRow("Login page", it) }
                    TextButton(onClick = { a.openSite(open) }, modifier = Modifier.padding(horizontal = 4.dp)) { Text("Open site") }
                }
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
            if (e.passwordHistory.isNotEmpty()) PasswordHistoryCard(e.passwordHistory, a)
            if (inDecoy != null) {
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    ListItem(
                        headlineContent = { Text("Show in decoy") },
                        trailingContent = { Switch(checked = inDecoy, onCheckedChange = null) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.selectable(selected = inDecoy, role = Role.Switch) { a.setInDecoy(e.id, !inDecoy) },
                    )
                }
            }
            if (shared != null) {
                // Disabled while "Share all logins" is on.
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    ListItem(
                        headlineContent = { Text("Shared") },
                        trailingContent = { Switch(checked = shared, onCheckedChange = null, enabled = !shareAll) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.selectable(selected = shared, enabled = !shareAll, role = Role.Switch) { a.setShared(e.id, !shared) },
                    )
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
                modifier = Modifier.align(Alignment.CenterHorizontally).then(PageButton),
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

/**
 * "Password history (N)": the login's earlier passwords, folded away until
 * tapped; each masked until revealed, with Copy, and the date it was replaced.
 */
@Composable
private fun PasswordHistoryCard(history: List<PastPassword>, a: Actions) {
    var open by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        ListItem(
            headlineContent = { Text("Password history (${history.size})") },
            supportingContent = { Text("Earlier passwords. Only the current one is filled, shared or shown in the decoy.") },
            trailingContent = {
                Icon(Icons.Chevron, contentDescription = if (open) "Hide" else "Show",
                    Modifier.rotate(if (open) 90f else 0f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.clickable { open = !open },
        )
        if (open) {
            history.forEach { p ->
                HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
                val date = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(p.replacedAt.toLong() * 1000))
                ValueRow("Replaced $date", p.password, secret = true, a)
            }
        }
    }
}

/** The "+, Take Photo" screen: the camera inside Vulti, and Close. */
@Composable
private fun CameraScreen(a: Actions, camera: @Composable () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Take Photo") },
                navigationIcon = { IconButton(onClick = { a.back() }) { Icon(Icons.Close, contentDescription = "Close") } },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) { camera() }
    }
}

// ------------------------------------------------------------------- items

/** The row's, the menu's and the detail's icon for an item kind. */
private fun itemIcon(kind: String): ImageVector = when (kind) {
    "card" -> Icons.CreditCard
    "identity" -> Icons.IdCard
    "wifi" -> Icons.Wifi
    "note" -> Icons.Note
    "ssh" -> Icons.Terminal
    else -> Icons.File
}

/** An item's icon in a tinted circle, like a file's. */
@Composable
private fun ItemIcon(kind: String) {
    Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.tertiaryContainer), contentAlignment = Alignment.Center) {
        Icon(itemIcon(kind), contentDescription = null, tint = MaterialTheme.colorScheme.onTertiaryContainer, modifier = Modifier.size(22.dp))
    }
}

/** Card numbers, CVV and PIN are typed on the number pad. */
private fun digitsOnly(kind: String, key: String) = kind == "card" && key in setOf("number", "cvv", "pin")

/**
 * Add (from "+" with a kind) or Edit an item: Name (a note's Title), the
 * kind's fields in order (secrets hidden until revealed; a choice as a
 * menu), Notes (a note's Text). Unknown fields are kept by the engine.
 */
@Composable
private fun ItemForm(key: Screen, old: Entry?, kindName: String, a: Actions) {
    val kind = Items.kind(kindName)
    val isNote = kindName == "note"
    var title by rememberSaveable(key) { mutableStateOf(old?.item?.title ?: "") }
    var notes by rememberSaveable(key) { mutableStateOf(old?.notes ?: "") }
    val values = remember(key) {
        mutableStateMapOf<String, String>().apply {
            old?.item?.fields?.let { putAll(it) }
            kind?.fields?.forEach { f -> if (f.choices.isNotEmpty() && this[f.key] == null) this[f.key] = f.choices.first() }
        }
    }
    val revealed = remember(key) { mutableStateMapOf<String, Boolean>() }
    var error by remember(key) { mutableStateOf<String?>(null) }
    var saving by remember(key) { mutableStateOf(false) }
    val canSave = kind != null && !saving && Items.canSave(title, values, notes)
    val save = {
        if (canSave) {
            error = null
            saving = true
            a.saveItem(old?.id, kindName, title, values.toMap(), notes) { error = it; saving = false }
        }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (old != null) "Edit" else kind?.name ?: "Add") },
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
            OutlinedTextField(
                value = title, onValueChange = { title = it; error = null },
                label = { Text(if (isNote) "Title" else "Name") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                isError = error != null, supportingText = error?.let { { Text(it) } },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
            )
            kind?.fields?.forEach { f ->
                val value = values[f.key] ?: ""
                if (f.choices.isNotEmpty()) {
                    ChoiceField(f.label, value, f.choices) { values[f.key] = it }
                } else {
                    val shown = !f.secret || revealed[f.key] == true
                    OutlinedTextField(
                        value = value, onValueChange = { values[f.key] = it },
                        label = { Text(f.label) },
                        placeholder = if (f.hint.isEmpty()) null else ({ Text(f.hint) }),
                        singleLine = !f.multiline, minLines = if (f.multiline) 3 else 1, maxLines = if (f.multiline) 12 else 1,
                        modifier = Modifier.fillMaxWidth(),
                        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
                        textStyle = if (f.secret || f.multiline) MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace)
                            else MaterialTheme.typography.bodyLarge,
                        trailingIcon = if (!f.secret) null else ({
                            IconButton(onClick = { revealed[f.key] = !shown }) {
                                Icon(if (shown) Icons.VisibilityOff else Icons.Visibility, contentDescription = if (shown) "Hide" else "Reveal")
                            }
                        }),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false,
                            keyboardType = when {
                                digitsOnly(kindName, f.key) -> KeyboardType.NumberPassword
                                f.secret && !f.multiline -> KeyboardType.Password
                                else -> KeyboardType.Text
                            },
                            imeAction = if (f.multiline) ImeAction.Default else ImeAction.Next,
                        ),
                    )
                }
            }
            OutlinedTextField(
                value = notes, onValueChange = { notes = it },
                label = { Text(if (isNote) "Text" else "Notes") },
                minLines = if (isNote) 6 else 3, maxLines = if (isNote) 20 else 8, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            )
        }
    }
}

/** A field with fixed choices (Wi-Fi security): the value, and a menu to pick another. */
@Composable
private fun ChoiceField(label: String, value: String, choices: List<String>, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
            ListItem(
                headlineContent = { Text(value.ifEmpty { dash }) },
                overlineContent = { Text(label) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable { open = true },
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            choices.forEach { c ->
                DropdownMenuItem(text = { Text(c) }, onClick = { onPick(c); open = false },
                    trailingIcon = { if (c == value) Icon(Icons.Check, contentDescription = "Selected") })
            }
        }
    }
}

/**
 * An item's detail: its fields (secrets masked, with Reveal and Copy; a key
 * in full once revealed), Show QR for a Wi-Fi network, notes, "Show in
 * decoy", "Added <date>", Edit and Delete. Items are never shared.
 */
@Composable
private fun ItemDetail(e: Entry, inDecoy: Boolean, confirmOpen: Boolean, a: Actions) {
    val item = e.item!!
    val kind = Items.kind(item.kind)
    val title = Items.title(item)
    var confirm by remember { mutableStateOf(confirmOpen) }
    var qr by remember { mutableStateOf(false) }
    val filled = kind?.fields?.filter { !item.fields[it.key].isNullOrEmpty() } ?: emptyList()
    // Fields this version does not know: masked, since it cannot tell whether they are secret.
    val unknown = item.fields.filterKeys { k -> kind?.fields?.none { it.key == k } ?: true }.filterValues { it.isNotEmpty() }.toSortedMap()
    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { BackArrow(a) },
                actions = {
                    if (kind != null) TextButton(onClick = { a.openEdit(e.id) }, modifier = Modifier.padding(end = 4.dp)) {
                        Text("Edit", style = MaterialTheme.typography.titleSmall)
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = Gutter).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp)) {
                ItemIcon(item.kind)
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
                    Text(Items.subtitle(item), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (filled.isNotEmpty()) {
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    filled.forEachIndexed { i, f ->
                        if (i > 0) HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
                        ValueRow(f.label, item.fields[f.key] ?: "", secret = f.secret, a)
                    }
                }
            }
            if (unknown.isNotEmpty()) {
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    unknown.entries.forEachIndexed { i, (k, v) ->
                        if (i > 0) HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
                        ValueRow(k, v, secret = true, a)
                    }
                }
            }
            if (item.kind == "wifi" && wifiQr(item) != null) {
                OutlinedButton(onClick = { qr = true }, modifier = Modifier.align(Alignment.CenterHorizontally).then(PageButton)) {
                    Icon(Icons.QrScan, contentDescription = null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Show QR")
                }
            }
            if (e.notes.isNotEmpty()) {
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    Column(Modifier.padding(horizontal = Gutter, vertical = 12.dp)) {
                        Text(if (item.kind == "note") "Text" else "Notes", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(4.dp))
                        SelectionContainer { Text(e.notes, style = MaterialTheme.typography.bodyLarge) }
                    }
                }
            }
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                ListItem(
                    headlineContent = { Text("Show in decoy") },
                    trailingContent = { Switch(checked = inDecoy, onCheckedChange = null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.selectable(selected = inDecoy, role = Role.Switch) { a.setInDecoy(e.id, !inDecoy) },
                )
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
                modifier = Modifier.align(Alignment.CenterHorizontally).then(PageButton),
            ) {
                Icon(Icons.Delete, contentDescription = null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Delete")
            }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Delete $title?") },
            text = { Text("Deletes it from all your devices") },
            confirmButton = {
                TextButton(onClick = { confirm = false; a.delete(e.id) },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
    if (qr) {
        // The standard join code: it carries the password in the clear to whoever sees the screen.
        AlertDialog(
            onDismissRequest = { qr = false },
            title = { Text(item.fields["ssid"] ?: title) },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    wifiQr(item)?.let { QrCard(it) }
                    Text("Scan with the camera to join", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = { TextButton(onClick = { qr = false }) { Text("Done") } },
        )
    }
}

// ------------------------------------------------------------------- files

/** A labelled value that is not edited or copied (a file's name and size). */
@Composable
private fun InfoRow(label: String, value: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 10.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(2.dp))
        Text(value.ifEmpty { dash }, style = MaterialTheme.typography.bodyLarge)
    }
}

/**
 * Add a picked file (Label prefilled with the file's name without its
 * extension; the name and size shown, not editable; Notes) or Edit one (Label
 * and Notes only). Over 16 MB the form is not shown, only the line saying so.
 */
@Composable
private fun FileForm(key: Screen, old: Entry?, name: String, size: Long, tooLarge: Boolean, a: Actions) {
    var label by rememberSaveable(key) { mutableStateOf(old?.file?.label ?: defaultLabel(name)) }
    var notes by rememberSaveable(key) { mutableStateOf(old?.notes ?: "") }
    var error by remember(key) { mutableStateOf<String?>(null) }
    var saving by remember(key) { mutableStateOf(false) }
    val canSave = !tooLarge && label.isNotBlank() && !saving
    val save = {
        if (canSave) {
            error = null
            saving = true
            a.saveFile(old?.id, label, notes) { error = it; saving = false }
        }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (old != null) "Edit" else "Add") },
                navigationIcon = { IconButton(onClick = { a.back() }) { Icon(Icons.Close, contentDescription = "Cancel") } },
                actions = {
                    if (!tooLarge) TextButton(onClick = save, enabled = canSave, modifier = Modifier.padding(end = 4.dp)) {
                        Text("Save", style = MaterialTheme.typography.titleSmall)
                    }
                },
            )
        },
    ) { padding ->
        if (tooLarge) {
            Box(Modifier.fillMaxSize().padding(padding).padding(24.dp), contentAlignment = Alignment.Center) {
                Guide(TOO_LARGE, name)
            }
            return@Scaffold
        }
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()
                .verticalScroll(rememberScrollState()).padding(horizontal = Gutter, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                value = label, onValueChange = { label = it; error = null },
                label = { Text("Label") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                isError = error != null, supportingText = error?.let { { Text(it) } },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
            )
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                InfoRow("File", name)
                HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
                InfoRow("Size", fileSize(size))
            }
            OutlinedTextField(
                value = notes, onValueChange = { notes = it },
                label = { Text("Notes") }, minLines = 3, maxLines = 8, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            )
        }
    }
}

/**
 * Label, file name, size, notes, "Added <date>", and one status line: "On this
 * device", or "Not on this device yet" with its hint and Open / Export
 * disabled. The line follows [here], which changes when the blob arrives.
 */
@Composable
private fun FileDetail(e: Entry, here: Boolean, note: String?, confirmOpen: Boolean, a: Actions) {
    val f = e.file!!
    var confirm by remember { mutableStateOf(confirmOpen) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { BackArrow(a) },
                actions = {
                    TextButton(onClick = { a.openEdit(e.id) }, modifier = Modifier.padding(end = 4.dp)) {
                        Text("Edit", style = MaterialTheme.typography.titleSmall)
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = Gutter).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp)) {
                FileIcon()
                Spacer(Modifier.width(16.dp))
                Text(f.label.ifEmpty { dash }, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
            }
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                InfoRow("File", f.name)
                HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)
                InfoRow("Size", fileSize(f.size.toLong()))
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
            // The status line.
            Column(Modifier.padding(horizontal = Gutter).semantics(mergeDescendants = true) {}) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(if (here) linkedGreen else MaterialTheme.colorScheme.outline))
                    Spacer(Modifier.width(8.dp))
                    Text(if (here) "On this device" else "Not on this device yet", style = MaterialTheme.typography.bodyLarge)
                }
                if (!here) Text("Unlock with a device that has it", Modifier.padding(start = 16.dp, top = 2.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Primary("Open", { a.openFile(e.id) }, enabled = here)
                Secondary("Export", { a.exportFile(e.id) }, enabled = here)
                note?.let { Hint(it) }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { confirm = true },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                modifier = Modifier.align(Alignment.CenterHorizontally).then(PageButton),
            ) {
                Icon(Icons.Delete, contentDescription = null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Delete")
            }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Delete ${f.label}?") },
            text = { Text("Deletes it from all your devices") },
            confirmButton = {
                TextButton(onClick = { confirm = false; a.delete(e.id) },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}

/** Open: an image, a text or a PDF inside Vulti. Back closes it, and the decrypted copy with it. */
@Composable
private fun PreviewScreen(e: Entry?, preview: FilePreview?, a: Actions) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(e?.file?.label ?: "", maxLines = 1) },
                navigationIcon = { IconButton(onClick = { a.back() }) { Icon(Icons.Close, contentDescription = "Close") } },
            )
        },
    ) { padding ->
        val body = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
        when (preview) {
            null -> Box(body, contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            is FilePreview.Image -> Image(preview.bitmap, contentDescription = e?.file?.label, modifier = body.padding(8.dp),
                contentScale = ContentScale.Fit)
            is FilePreview.Text -> SelectionContainer(body) {
                Text(preview.text, Modifier.verticalScroll(rememberScrollState()).padding(Gutter),
                    style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
            }
            is FilePreview.Pdf -> BoxWithConstraints(body.background(MaterialTheme.colorScheme.surfaceContainerHighest)) {
                val widthPx = with(LocalDensity.current) { (maxWidth - 16.dp).roundToPx() }
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(preview.pageCount) { i -> PdfPage(preview, i, widthPx) }
                }
            }
        }
    }
}

@Composable
private fun PdfPage(pdf: FilePreview.Pdf, page: Int, widthPx: Int) {
    val bitmap by produceState<Bitmap?>(null, pdf, page, widthPx) {
        value = withContext(Dispatchers.Default) { try { pdf.render(page, widthPx) } catch (e: Exception) { null } }
    }
    val b = bitmap
    if (b == null) {
        Box(Modifier.fillMaxWidth().height(400.dp).background(Color.White), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
    } else {
        Image(b.asImageBitmap(), contentDescription = "Page ${page + 1}", modifier = Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth)
    }
}

// ----------------------------------------------------------------- pending

@Composable
private fun PendingList(pending: List<PendingSave>, entries: List<Entry>, a: Actions) {
    // Nothing left to review: back to the list.
    LaunchedEffect(pending.isEmpty()) { if (pending.isEmpty()) a.back() }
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
                // Resolved rows slide away; the rest close the gap.
                Card(Modifier.fillMaxWidth().animateItem(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    Column(Modifier.padding(16.dp)) {
                        Text(p.host.ifEmpty { dash }, style = MaterialTheme.typography.titleMedium)
                        pendingChanges(p, entries.firstOrNull { it.id == updateTarget(p.matches) }).forEach { line ->
                            Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3)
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

/** What a held save shows: for a locked Edit, what it changes in the login it matches. */
private fun pendingChanges(p: PendingSave, current: Entry?): List<String> {
    if (current == null || p.editOf == null) return listOfNotNull(p.username.ifEmpty { null })
    val lines = mutableListOf(if (current.username == p.username) p.username else "${current.username} → ${p.username}")
    if (current.password != p.password) lines += "New password"
    if (current.notes != p.notes) lines += if (p.notes.isEmpty()) "Notes removed" else "Notes: ${p.notes}"
    return lines.filter { it.isNotEmpty() }
}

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
            // On this phone only, not in the vault: the daily reminder about locked saves not synced yet.
            ListItem(
                headlineContent = { Text("Remind me about unsynced passwords") },
                trailingContent = { Switch(checked = state.remindUnsynced, onCheckedChange = null) },
                modifier = Modifier.selectable(selected = state.remindUnsynced, role = Role.Switch) { a.setRemindUnsynced(!state.remindUnsynced) }.padding(horizontal = 8.dp),
            )
            SectionHeader("AutoFill")
            AutofillRow()
            BreachCheckRow(state.breachCheck, a)
            SharingSection(state, a)
            SectionHeader("This vault")
            ListItem(
                headlineContent = { Text("Name") },
                trailingContent = { Text(state.vaultName ?: "", style = MaterialTheme.typography.bodyLarge) },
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
                supportingContent = { Text("Replaces a lost device. Needs your other device and the new one, on this Wi-Fi. The lost device can no longer unlock the vault.") },
                trailingContent = { HelpButton(HelpTopic.NewDevice) },
                modifier = Modifier.clickable(role = Role.Button) { a.addDevice() }.padding(horizontal = 8.dp),
            )
            ExportSection(state, a)
            ListItem(
                headlineContent = { Text("Export emergency key", color = MaterialTheme.colorScheme.primary) },
                supportingContent = { Text(if (state.twoDevices) "For when one of your devices is lost. Needs both devices, on this Wi-Fi."
                    else "For when two of your devices are lost. Needs all three devices, on this Wi-Fi.") },
                modifier = Modifier.clickable(role = Role.Button) { a.openExportKey() }.padding(horizontal = 8.dp),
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
        }
    }
    if (deleting) DeleteVaultDialog(onDismiss = { deleting = false }, onDelete = { deleting = false; a.deleteVault() })
}

/** Settings, Activity (APP-UI.md "Activity"): what happened with the vault on each device, newest first. */
@Composable
private fun ActivityScreen(state: UiState, a: Actions) {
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

/** Settings, Sharing (APP-UI.md "Sharing"): the same in the decoy vault, on what the decoy holds. */
@Composable
private fun SharingSection(state: UiState, a: Actions) {
    var removing by remember { mutableStateOf(if (state.openDialog == "remove-member") state.members.firstOrNull() else null) }
    SectionHeader("Sharing")
    ListItem(
        headlineContent = { Text("Share all logins") },
        trailingContent = { Switch(checked = state.shareAll, onCheckedChange = null) },
        modifier = Modifier.selectable(selected = state.shareAll, role = Role.Switch) { a.setShareAll(!state.shareAll) }.padding(horizontal = 8.dp),
    )
    // One list: what is shared, who gets it, and how to add someone.
    MemberRows(state.members, state.sharedDigest) { m -> removing = m }
    ShowShareCode(a)
    Text("They can look up, update and add to what you share. They can't unlock or see anything else.",
        Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    removing?.let { m ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Stop sharing with ${m.name}?") },
            text = { Text("They keep what they already have. Change those passwords if it matters.") },
            confirmButton = {
                TextButton(onClick = { removing = null; a.removeMember(m.id) },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
        )
    }
}

/** "2 hours ago", "yesterday": the words Settings uses for every past time (device syncs, members). */
private fun ago(ms: Long): String =
    android.text.format.DateUtils.getRelativeTimeSpanString(ms, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS)
        .toString().replaceFirstChar { it.lowercase() }

/**
 * "Shared with": one row per phone or Mac account, its name and then
 * "Phone · Up to date · Last connected 2 hours ago". [remove]: Settings'
 * Remove on each row (null on the shared filter). Nobody: "Not shared with anyone yet".
 */
@Composable
private fun MemberRows(members: List<SharedMember>, digest: String, remove: ((SharedMember) -> Unit)? = null) {
    if (members.isEmpty()) {
        Text(NOT_SHARED_YET, Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    members.forEach { m ->
        ListItem(
            headlineContent = { Text(m.name) },
            supportingContent = { Text(memberLine(m, digest, ::ago)) },
            trailingContent = remove?.let { r -> {
                TextButton(onClick = { r(m) },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Remove") }
            } },
            modifier = Modifier.padding(horizontal = 8.dp),
        )
    }
}

/** Show share code: the share QR, then "Share with <name>?" for a new phone (Controller.startShareHost). */
@Composable
private fun ShowShareCode(a: Actions) {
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
fun NoneFoundDialog(onDone: () -> Unit, title: String = "None found") {
    VultiTheme {
        AlertDialog(
            onDismissRequest = onDone,
            title = { Text(title) },
            confirmButton = { TextButton(onClick = onDone) { Text("Done") } },
        )
    }
}

/**
 * A site's "set up two-factor" link (otpauth://): which login the code goes
 * on, or a new login with it. Logins that look like the code's issuer or
 * account come first.
 */
@Composable
private fun AddCodeScreen(totp: Totp, entries: List<Entry>, a: Actions) {
    var query by rememberSaveable { mutableStateOf("") }
    val logins = remember(entries) { entries.filter { it.file == null && !it.deleted }.sortedBy { it.host } }
    val suggested = remember(logins, totp) { logins.filter { codeLooksLike(it, totp) } }
    val others = remember(logins, suggested, query) {
        val q = query.trim().lowercase()
        val ids = suggested.map { it.id }.toSet()
        logins.filter { it.id !in ids && (q.isEmpty() || q in it.host.lowercase() || q in it.username.lowercase()) }.take(200)
    }
    Scaffold(topBar = {
        TopAppBar(title = { Text("Add code to") },
            navigationIcon = { IconButton(onClick = { a.back() }) { Icon(Icons.Close, contentDescription = "Cancel") } })
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
            contentPadding = PaddingValues(bottom = 24.dp)) {
            item(key = "code") {
                SectionHeader("One-time code")
                if (totp.issuer.isNotEmpty()) ListItem(headlineContent = { Text("For") },
                    trailingContent = { Text(totp.issuer, style = MaterialTheme.typography.bodyLarge) },
                    modifier = Modifier.padding(horizontal = 8.dp))
                if (totp.account.isNotEmpty()) ListItem(headlineContent = { Text("Account") },
                    trailingContent = { Text(totp.account, style = MaterialTheme.typography.bodyLarge) },
                    modifier = Modifier.padding(horizontal = 8.dp))
                TextButton(onClick = { a.newLoginWithCode(totp) }, modifier = Modifier.padding(horizontal = 16.dp)) {
                    Icon(Icons.Add, contentDescription = null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("New login with this code")
                }
            }
            if (suggested.isNotEmpty()) {
                item(key = "suggested") { SectionHeader("Suggested") }
                items(suggested, key = { "s" + it.id }) { e -> CodeTargetRow(e) { a.addCode(e.id, totp) } }
            }
            item(key = "all") {
                SectionHeader("All logins")
                OutlinedTextField(value = query, onValueChange = { query = it }, singleLine = true,
                    placeholder = { Text("Search") }, leadingIcon = { Icon(Icons.Search, contentDescription = null) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 4.dp))
            }
            items(others, key = { "o" + it.id }) { e -> CodeTargetRow(e) { a.addCode(e.id, totp) } }
        }
    }
}

@Composable
private fun CodeTargetRow(e: Entry, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(e.host.ifEmpty { dash }) },
        supportingContent = if (e.username.isEmpty()) null else { { Text(e.username) } },
        trailingContent = if (e.totp == null) null else {
            { Text("Replaces its code", style = MaterialTheme.typography.labelMedium, color = reviewAmber) }
        },
        modifier = Modifier.clickable(onClick = onClick).padding(horizontal = 8.dp),
    )
}

/** Same site name as the code's issuer, or (with no issuer) the same account. */
private fun codeLooksLike(e: Entry, t: Totp): Boolean {
    fun squash(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
    val issuer = squash(t.issuer)
    val name = squash(e.host.substringBefore('.'))
    if (issuer.isNotEmpty() && name.isNotEmpty() && (name in issuer || issuer in name)) return true
    return issuer.isEmpty() && t.account.isNotEmpty() && e.username.equals(t.account, ignoreCase = true)
}

/// Generate password, under the password field: a button, then (once used)
/// the number of words, Numbers and Special character. The options are kept
/// between forms, since a site's rules tend to repeat.
@Composable
private fun PasswordGenerator(key: Screen, onPassword: (String) -> Unit) {
    val prefs = LocalContext.current.getSharedPreferences("generator", android.content.Context.MODE_PRIVATE)
    var used by rememberSaveable(key) { mutableStateOf(false) }
    var words by remember { mutableStateOf(prefs.getInt("words", 3).coerceIn(2, 5)) }
    var digits by remember { mutableStateOf(prefs.getBoolean("digits", true)) }
    var special by remember { mutableStateOf(prefs.getBoolean("special", true)) }
    val style = PasswordStyle(words.toUByte(), digits, special)
    fun make(s: PasswordStyle = style) {
        runCatching { generatePassword(s) }.onSuccess { onPassword(it); used = true }
        prefs.edit().putInt("words", s.words.toInt()).putBoolean("digits", s.digits).putBoolean("special", s.special).apply()
    }
    TextButton(onClick = { make() }) { Text(if (used) "Generate another" else "Generate password") }
    if (!used) return
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text("$words words", modifier = Modifier.weight(1f))
        TextButton(onClick = { if (words > 2) { words--; make(PasswordStyle(words.toUByte(), digits, special)) } }, enabled = words > 2) { Text("−") }
        TextButton(onClick = { if (words < 5) { words++; make(PasswordStyle(words.toUByte(), digits, special)) } }, enabled = words < 5) { Text("+") }
    }
    for ((label, on, set) in listOf<Triple<String, Boolean, (Boolean) -> Unit>>(
        Triple("Numbers", digits) { digits = it; make(PasswordStyle(words.toUByte(), it, special)) },
        Triple("Special character", special) { special = it; make(PasswordStyle(words.toUByte(), digits, it)) },
    )) {
        ListItem(
            headlineContent = { Text(label) },
            trailingContent = { Switch(checked = on, onCheckedChange = null) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.clip(RoundedCornerShape(12.dp)).selectable(selected = on, role = Role.Switch) { set(!on) },
        )
    }
    Text(passwordStrength(style) + " Turn off what a site does not allow; add a word to make up for it.",
         style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

// ------------------------------------------------------------ emergency key

/**
 * A field typed like a vault name: dots with an eye, a password keyboard that
 * suggests, corrects and learns nothing, and `remember` only.
 */
@Composable
private fun SecretField(value: String, onChange: (String) -> Unit, placeholder: String, error: String? = null,
                        last: Boolean = false, onGo: () -> Unit = {}) {
    var reveal by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.widthIn(max = 400.dp).fillMaxWidth().heightIn(min = 64.dp),
        textStyle = MaterialTheme.typography.titleMedium,
        placeholder = { Text(placeholder, style = MaterialTheme.typography.titleMedium) },
        trailingIcon = {
            IconButton(onClick = { reveal = !reveal }) {
                Icon(if (reveal) Icons.VisibilityOff else Icons.Visibility, contentDescription = if (reveal) "Hide" else "Show")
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
const val PICTURE_WARNING = "Anyone who has this picture and one of your devices can open the vault. Keep it off your devices."

/**
 * Settings, Export emergency key (APP-UI.md "Export emergency key"):
 * Picture (no passphrase) or QR code (the passphrase twice), then Export.
 */
@Composable
private fun ExportKeyScreen(minPassphrase: Int, a: Actions, setup: Boolean = false) = CenteredPage {
    var picture by remember { mutableStateOf(true) }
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
        Badge(Icons.Key)
        Guide(if (setup) "Save your emergency key" else "Export emergency key",
            if (picture) PICTURE_WARNING
            else "You need this passphrase to use the key. It cannot be shown or recovered. Do not use the vault's name.")
    }
    SingleChoiceSegmentedButtonRow {
        SegmentedButton(selected = picture, onClick = { picture = true }, shape = SegmentedButtonDefaults.itemShape(0, 2)) { Text("Picture") }
        SegmentedButton(selected = !picture, onClick = { picture = false }, shape = SegmentedButtonDefaults.itemShape(1, 2)) { Text("QR code") }
    }
    if (!picture) Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SecretField(pass, { pass = it; error = null }, "Passphrase", error)
        SecretField(repeat, { repeat = it; error = null }, "Repeat passphrase", last = true, onGo = go)
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary(if (setup) "Make key" else "Export", go, enabled = ready)
        if (setup) Secondary("Not now", { a.home() }) else CancelButton { a.back() }
    }
}

/** The emergency key: shown once, after the device locked. */
@Composable
private fun EmergencyKeyScreen(qr: String, checking: Boolean, a: Actions) = CenteredPage {
    Guide("Emergency key",
        "Keep it away from your devices: print it, or keep the picture somewhere safe. The key, its passphrase and any one of your devices open the vault.")
    QrCard(qr)
    Hint("Exporting again or adding a device replaces this key.")
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // Two devices: the key is the only way back if one is lost, so the screens end with the check.
        if (checking) Primary("Check key", { a.checkKey() }) else Primary("Done", { a.home() })
        Row {
            Secondary("Save image", { a.saveKeyImage() })
            Secondary("Save to Files", { a.saveKeyFile() })
        }
    }
}

/** The emergency key as a picture: shown once, after the device locked. */
@Composable
private fun KeyPictureScreen(image: android.graphics.Bitmap, checking: Boolean, a: Actions) = CenteredPage {
    Guide("Emergency key", "This picture is the key. With any one of your devices it opens the vault, with no passphrase.")
    androidx.compose.foundation.Image(
        bitmap = image.asImageBitmap(), contentDescription = null,
        modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(8.dp)),
    )
    Hint(PICTURE_WARNING)
    Hint("Exporting again or adding a device replaces this key.")
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (checking) Primary("Check key", { a.checkKey() }) else Primary("Done", { a.home() })
        Row {
            Secondary("Another", { a.anotherPicture() })
            Secondary("Save image", { a.saveKeyImage() })
        }
        Secondary("Save to Files", { a.saveKeyFile() })
    }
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
        Guide("Emergency key", "Your vault name")
    }
    SecretField(name, { name = it; error = null }, "Vault name", error, last = true, onGo = go)
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary("Open", go, enabled = ready)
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
        Guide("Emergency key")
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SecretField(pass, { pass = it }, "Passphrase")
        SecretField(name, { name = it; error = null }, "Vault name", error, last = true, onGo = go)
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary("Open", go, enabled = ready)
        CancelButton { a.home() }
    }
}

/** The top of the list after "Opening with the emergency key": no link, and Add device. */
@Composable
private fun OpenedWithKeyLine(a: Actions) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 8.dp),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Key, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(16.dp))
            Text("Opened with your emergency key", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            TextButton(onClick = { a.addDevice() }) { Text("Add device") }
        }
    }
}

/** The top of the list while a two-device vault's emergency key was never checked: Export emergency key. */
@Composable
private fun KeyNotSavedLine(a: Actions) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 8.dp),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Key, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(16.dp))
                Text("Your emergency key is not saved. With two devices it is the only way back if one is lost.",
                    Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            }
            TextButton(onClick = { a.openExportKey() }, modifier = Modifier.align(Alignment.End)) { Text("Export emergency key") }
        }
    }
}

/**
 * Add vault (APP-UI.md "Adding a vault"): the name, Two devices (first) or
 * Three devices, Create vault. This device hosts the setup. The name is typed
 * like a vault name and remembered nowhere.
 */
@Composable
private fun AddVaultScreen(onWifi: Boolean, a: Actions) = CenteredPage {
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var two by remember { mutableStateOf(true) }
    val go = { if (name.isNotBlank()) a.addVault(name, if (two) 2 else 3) { error = it } }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Add)
        Guide("Add vault", "Do not forget this name. It is the only way into the vault and cannot be shown or recovered.")
    }
    SecretField(name, { name = it; error = null }, "Vault name", error, last = true, onGo = go)
    SingleChoiceSegmentedButtonRow {
        SegmentedButton(selected = two, onClick = { two = true }, shape = SegmentedButtonDefaults.itemShape(0, 2)) { Text("Two devices") }
        SegmentedButton(selected = !two, onClick = { two = false }, shape = SegmentedButtonDefaults.itemShape(1, 2)) { Text("Three devices") }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (two) "This device and one other. You also save an emergency key: with either device it gets you back in."
            else "This device and two others. Any two open the vault. An emergency key is optional.",
            style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
        Hint(when {
            !onWifi -> NO_WIFI
            two -> "Have your other device ready, on this Wi-Fi"
            else -> "Have 2 other devices ready, on this Wi-Fi"
        })
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary("Create vault", go, enabled = name.isNotBlank())
        CancelButton { a.home() }
    }
}

/** "Check your emergency key": read the saved key back before it is relied on. */
@Composable
private fun CheckKeyScreen(error: String?, a: Actions) = CenteredPage {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Key)
        Guide("Check your emergency key", "Choose the picture you saved, or scan the QR, to make sure it opens the vault.")
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center) }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary("Choose image", { a.checkChoosePicture() })
        Secondary("Scan", { a.checkScan() }, icon = Icons.QrScan)
        Secondary("Show key again", { a.showKeyAgain() })
        TextButton(onClick = { a.home() }, modifier = Modifier.width(ButtonWidth).heightIn(min = 48.dp)) {
            Text("Not now", style = MaterialTheme.typography.titleSmall)
        }
    }
}

/** The check of a QR key: its passphrase. */
@Composable
private fun CheckPassphraseScreen(text: String, a: Actions) = CenteredPage {
    var pass by remember { mutableStateOf("") }
    val go = { if (pass.isNotEmpty()) a.checkPassphrase(text, pass) }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Key)
        Guide("Check your emergency key")
    }
    SecretField(pass, { pass = it }, "Passphrase", last = true, onGo = go)
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary("Check", go, enabled = pass.isNotEmpty())
        CancelButton { a.back() }
    }
}
