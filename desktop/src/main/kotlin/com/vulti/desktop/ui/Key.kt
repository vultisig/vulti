// Setup with two devices on this computer (docs/APP-UI.md "Adding a vault"):
// the Two devices / Three devices choice, and the emergency key screens that
// follow the setup while the new vault is unlocked: Save your emergency key,
// the picture to hide the picture key in, the key, Check your emergency key.
// The same screens serve Export emergency key; and a scanned key's Emergency
// key form opens the vault with it.
package com.vulti.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.vulti.desktop.core.CHECK_PICTURE_LINE
import com.vulti.desktop.core.CHOOSE_PICTURE_LINE
import com.vulti.desktop.core.HIDING_PICTURE
import com.vulti.desktop.core.CHECK_QR_LINE
import com.vulti.desktop.core.KEY_FORM_LINE
import com.vulti.desktop.core.KEY_QR_WARNING
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.EmergencyImages
import com.vulti.desktop.core.KEY_PASSPHRASE_WARNING
import com.vulti.desktop.core.KEY_PICTURE_WARNING
import com.vulti.desktop.core.Screen
import com.vulti.desktop.core.exportKeyHint
import com.vulti.desktop.core.pictureMadeOn
import com.vulti.desktop.core.madeOnLine
import com.vulti.desktop.core.RECEIVING_PICTURE
import androidx.compose.ui.focus.FocusRequester

/** A two-way choice in a pill, the first segment chosen to start with (Picture / QR code). */
@Composable
fun TwoWay(first: String, second: String, firstChosen: Boolean, onChoose: (Boolean) -> Unit, tag: String) =
    Segments(listOf(first, second), if (firstChosen) 0 else 1, { onChoose(it == 0) }, tag)

/** A choice in a pill: [chosen] is the index of the segment chosen (3 devices / 2 devices / 1 device). Tags "<tag>-1", "<tag>-2", … */
@Composable
fun Segments(labels: List<String>, chosen: Int, onChoose: (Int) -> Unit, tag: String) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = CircleShape, color = colors.surfaceContainerHigh) {
        Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            labels.forEachIndexed { i, label ->
                val selected = chosen == i
                Surface(
                    shape = CircleShape,
                    color = if (selected) colors.secondaryContainer else Color.Transparent,
                    contentColor = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                    modifier = Modifier.clip(CircleShape).selectable(selected = selected, role = Role.Tab) { onChoose(i) }
                        .testTag("$tag-${i + 1}"),
                ) {
                    Box(Modifier.heightIn(min = 38.dp).widthIn(min = if (labels.size > 2) 110.dp else 130.dp).padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center) {
                        Text(label, style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

/**
 * "Save your emergency key": the form of the key (Picture first, or QR code
 * under a passphrase), then Make key. [export] (Export emergency key, with
 * [twoDevices]'s line): Export and Cancel instead. [one]: a one-device
 * vault's "Your QR code" (SPEC.md 6.27), always a QR, with Cancel.
 * Without [pictureOffered] (no picture key here: Add device to a one-device
 * vault) the QR code alone.
 */
@Composable
fun KeyFormScreen(formError: String?, a: DesktopActions, export: Boolean = false, twoDevices: Boolean = true, one: Boolean = false,
                  pictureOffered: Boolean = true) = CenteredPage {
    val choice = !one && (export || pictureOffered)
    var picture by remember(choice) { mutableStateOf(choice) }
    var pass by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    val make = { a.makeEmergencyKey(picture, pass, again) }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Key)
        if (export) Guide("Export emergency key", exportKeyHint(twoDevices))
        else if (one) Guide("Your QR code", com.vulti.desktop.core.ONE_QR_LINE)
        else Guide("Make an emergency key", KEY_FORM_LINE)
    }
    if (choice) TwoWay("Picture", "QR code", picture, { picture = it }, "keyForm")
    Column(Modifier.widthIn(max = 400.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (picture) {
            Warning(KEY_PICTURE_WARNING)
            formError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
        } else {
            CapsuleField(pass, { pass = it }, "Passphrase", Icons.Key, secure = true, tag = "passphrase")
            CapsuleField(again, { again = it }, "Repeat passphrase", Icons.Key, secure = true, error = formError, tag = "passphraseAgain",
                onSubmit = make)
            Warning(KEY_PASSPHRASE_WARNING)
        }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val min = remember { try { uniffi.vulti_ffi.minPassphraseLength().toInt() } catch (e: Throwable) { 8 } }
        Primary(if (export) "Export" else "Make key", make, Modifier.testTag("makeKey"), enabled = picture || (pass.length >= min && pass == again))
        // Setup with two devices: both show the key; saving it on one of them is enough. No Not now.
        if (export || one) Secondary("Cancel", { a.back() })
        else Small("Saved on my other device", { a.keySavedElsewhere() })
    }
}

/**
 * A scanned emergency key, or one read from a picture: its passphrase (a QR
 * only) and the vault's name, then Open (docs/APP-UI.md "Opening with the
 * emergency key").
 */
@Composable
fun OpenKeyScreen(s: Screen.OpenKey, formError: String?, a: DesktopActions) = CenteredPage {
    var pass by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    val first = remember { FocusRequester() }
    val nameFocus = remember { FocusRequester() }
    val valid = (!s.passphrase || pass.isNotBlank()) && name.isNotBlank()
    val open = { if (valid) a.openWithKey(pass, name) }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Key)
        Guide("Emergency key", if (s.passphrase) "Its passphrase, and your vault name" else "Your vault name")
    }
    Column(Modifier.widthIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (s.passphrase) CapsuleField(pass, { pass = it }, "Passphrase", Icons.Key, secure = true, focus = first, tag = "openPassphrase",
            onSubmit = { nameFocus.requestFocus() })
        CapsuleField(name, { name = it }, "Vault name", Icons.Lock, secure = true, focus = if (s.passphrase) nameFocus else first,
            error = formError, tag = "openName", onSubmit = open)
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary("Open", open, Modifier.testTag("openWithKey"), enabled = valid)
        Secondary("Cancel", { a.done() })
    }
    FocusOnShow(first)
}

/**
 * The key: its QR, or the picture it is hidden in (any shape); Save to
 * Files, Choose another picture (the same key; not on a picture another
 * device made and sent here, which says "Made on <device>") and Check key. Save image is
 * the share sheet elsewhere; this computer has none, so its "save as"
 * dialog is Save to Files.
 */
@Composable
fun KeyShownScreen(s: Screen.KeyShown, a: DesktopActions, step: com.vulti.desktop.core.OneStep? = null, unconfirmed: String? = null,
                   waiting: Boolean = false) = CenteredPage {
    val env = LocalEnv.current
    // A one-device vault (SPEC.md 6.27): the QR code, then the picture key, each with Next.
    val one = step != null
    if (one) Guide(if (s.picture != null) "Your picture key" else "Your QR code", if (s.picture != null) com.vulti.desktop.core.ONE_PICTURE_LINE else null)
    // A picture another device made and sent here: where it was made.
    else Guide("Your emergency key", s.madeOn?.let(::madeOnLine))
    // An export one device did not confirm: the key or code is the vault's all the same.
    if (unconfirmed != null) Hint(unconfirmed, Modifier.testTag("keyUnconfirmed"))
    // Clicked, the picture or QR fills the window alone (FullScreenKey); a click closes it.
    var big by remember(s) { mutableStateOf(false) }
    if (s.picture != null) {
        val bitmap = remember(s) { EmergencyImages.image(s.picture, s.width, s.height).toComposeImageBitmap() }
        val ratio = if (s.width > 0 && s.height > 0) s.width.toFloat() / s.height else 1f
        Image(bitmap, contentDescription = "Emergency key picture", Modifier.widthIn(max = 440.dp).heightIn(max = 320.dp).aspectRatio(ratio)
            .clip(RoundedCornerShape(20.dp)).clickable(onClickLabel = "Show full screen") { big = true }.testTag("keyPicture"),
            filterQuality = FilterQuality.Medium)
        if (big) FullScreenKey({ big = false }, ratio) {
            Image(bitmap, contentDescription = "Emergency key picture", Modifier.fillMaxSize(), filterQuality = FilterQuality.High)
        }
        Warning(if (one) com.vulti.desktop.core.ONE_PICTURE_WARNING else KEY_PICTURE_WARNING)
        if (!one) Warning(com.vulti.desktop.core.SAME_KEY_WARNING, Modifier.testTag("sameKey"))
    } else {
        Box(Modifier.widthIn(max = 320.dp).clickable(onClickLabel = "Show full screen") { big = true }.testTag("keyQr")) { QrCard(s.qr ?: "") }
        if (big) FullScreenKey({ big = false }) { QrCard(s.qr ?: "", side = 4000.dp) }
        Warning(if (one) com.vulti.desktop.core.ONE_QR_WARNING else KEY_QR_WARNING)
    }
    // The saves beside each other under the key, then the one way on.
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Small("Save to Files", {
            // A picture another device sent is saved as it came, a JPEG.
            val name = when {
                s.picture == null -> "emergency-key.png"
                s.png?.let { com.vulti.desktop.core.EmergencyImages.isPng(it) } == false -> "picture.jpg"
                else -> "picture.png"
            }
            env.saveFile("Save emergency key", name)?.let(a::saveKeyImage)
        })
        if (s.picture != null && s.another && s.madeOn == null) Small("Choose another picture", { a.chooseAnotherPicture() })
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // A two-device vault's key must be checked: no Not now.
        if (one) Primary("Next", { a.nextKey() }, Modifier.testTag("nextKey"))
        // Not every device has the picture yet: no way on, which would cut it off.
        else if (waiting && s.picture != null) Hint(com.vulti.desktop.core.WAITING_FOR_DEVICES, Modifier.testTag("keyWaiting"))
        else if (s.check) Primary("Check key", { a.checkEmergencyKey() })
        else Primary("Done", { a.done() })
    }
}

/**
 * The picture key's picture, chosen first (docs/APP-UI.md "Export emergency
 * key"): Upload a picture (an image file, or one dropped on the window), or
 * one of the gallery's. Hiding the key takes seconds; a picture that can't
 * hold it is refused with a line, and another can be tried.
 */
@Composable
fun ChoosePictureScreen(s: Screen.ChoosePicture, a: DesktopActions, one: Boolean = false, unconfirmed: String? = null) = CenteredPage {
    val env = LocalEnv.current
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Key)
        Guide(if (one) "Your picture key" else "Your emergency key", CHOOSE_PICTURE_LINE)
        // An export one device did not confirm: the key is the vault's all the same.
        if (unconfirmed != null) Hint(unconfirmed, Modifier.testTag("keyUnconfirmed"))
    }
    if (s.hiding) {
        Column(Modifier.heightIn(min = 120.dp).testTag("hidingPicture"), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
            CircularProgressIndicator()
            Hint(HIDING_PICTURE)
        }
    } else {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Primary("Upload a picture", { env.openFile("Upload a picture", picture = true)?.let(a::hideInPicture); Unit },
                Modifier.testTag("uploadPicture"), icon = Icons.Image)
            s.error?.let {
                Text(it, Modifier.testTag("pictureError"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center)
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Hint("Or pick one")
            Gallery(a)
        }
        if (s.back) Secondary("Back", { a.back() })
        else if (!s.check) Secondary("Cancel", { a.back() })
    }
}

/**
 * The picture was made on another device first (docs/APP-PROTOCOL.md "The
 * picture on every device"): "Picture key made on <device>" ("Receiving the
 * picture" while it may still come; the picture, once here, replaces this),
 * then Check key where this device's run ends with the check, else Done;
 * neither while the picture is still coming.
 */
@Composable
fun PictureMadeScreen(s: Screen.PictureMade, a: DesktopActions) = CenteredPage {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Key)
        Guide(pictureMadeOn(s.by), if (s.receiving) RECEIVING_PICTURE else null)
    }
    if (s.receiving) return@CenteredPage
    if (s.check) Primary("Check key", { a.checkEmergencyKey() }, Modifier.testTag("checkKey"))
    else Primary("Done", { a.done() }, Modifier.testTag("pictureMadeDone"))
}

/** The gallery's pictures, four to a row, each drawn small off the main thread; a click hides the key in it. */
@Composable
private fun Gallery(a: DesktopActions) {
    val count = remember { try { uniffi.vulti_ffi.emergencyGalleryCount().toInt() } catch (e: Throwable) { 0 } }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for (row in (0 until count).chunked(GALLERY_COLUMNS)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (i in row) GalleryTile(i, a)
            }
        }
    }
}

@Composable
private fun GalleryTile(index: Int, a: DesktopActions) {
    val thumb by produceState<ImageBitmap?>(null, index) {
        value = withContext(Dispatchers.Default) {
            try {
                EmergencyImages.image(uniffi.vulti_ffi.emergencyGalleryPicture(index.toUInt(), THUMB_PX.toUInt(), THUMB_PX.toUInt()), THUMB_PX, THUMB_PX)
                    .toComposeImageBitmap()
            } catch (e: Throwable) { null }
        }
    }
    val label = remember(index) {
        try { "${uniffi.vulti_ffi.emergencyGalleryStyle(index.toUInt())} picture ${index + 1}" } catch (e: Throwable) { "Picture ${index + 1}" }
    }
    Box(Modifier.size(96.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
        .clickable(onClickLabel = label) { a.hideInGallery(index) }.semantics { contentDescription = label }.testTag("gallery-$index")) {
        thumb?.let { Image(it, contentDescription = null, Modifier.fillMaxSize(), filterQuality = FilterQuality.Medium) }
    }
}

private const val GALLERY_COLUMNS = 4
/** A gallery thumbnail's side in pixels: twice its 96 dp. */
private const val THUMB_PX = 192

/**
 * The key's picture or QR, clicked (docs/APP-UI.md "Adding a vault"): alone
 * over the whole window on white, in its own shape with a little padding, with no
 * bar or buttons; a click (or Escape) closes it.
 */
@Composable
private fun FullScreenKey(close: () -> Unit, ratio: Float = 1f, content: @Composable () -> Unit) = Popup(
    popupPositionProvider = WholeWindow,
    onDismissRequest = close,
    properties = PopupProperties(focusable = true),
) {
    val tap = remember { MutableInteractionSource() }
    Box(
        Modifier.fillMaxSize().background(Color.White)
            .clickable(interactionSource = tap, indication = null, onClickLabel = "Close") { close() }
            .padding(24.dp).testTag("keyFullScreen"),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.aspectRatio(ratio)) { content() }
    }
}

/** The popup over the whole window, from its top left corner. */
private object WholeWindow : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize) =
        IntOffset.Zero
}

/** "Check your emergency key": the saved key read back from an image (chosen or dropped) or scanned; a QR asks for its passphrase. */
@Composable
fun CheckKeyScreen(s: Screen.CheckKey, formError: String?, a: DesktopActions, step: com.vulti.desktop.core.OneStep? = null) = CenteredPage {
    val env = LocalEnv.current
    val restoring = step == com.vulti.desktop.core.OneStep.RESTORE_QR || step == com.vulti.desktop.core.OneStep.RESTORE_PICTURE
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Key)
        Guide(com.vulti.desktop.core.checkTitle(step), when {
            s.askPassphrase -> "Enter its passphrase"
            step == com.vulti.desktop.core.OneStep.RESTORE_PICTURE -> "Choose or drop its image"
            s.picture -> CHECK_PICTURE_LINE
            else -> CHECK_QR_LINE
        })
    }
    if (s.askPassphrase) {
        var pass by remember { mutableStateOf("") }
        Box(Modifier.widthIn(max = 400.dp)) {
            CapsuleField(pass, { pass = it }, "Passphrase", Icons.Key, secure = true, error = formError, tag = "checkPassphrase",
                onSubmit = { if (pass.isNotEmpty()) a.keyPassphrase(pass) })
        }
        Primary("Check", { a.keyPassphrase(pass) }, enabled = pass.isNotEmpty())
    } else {
        formError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center) }
        val choose = { env.openFile("Choose image", picture = true)?.let(a::keyImage); Unit }
        // The way to read back the kind of key just made comes first, filled.
        if (s.picture) {
            Primary("Choose image", choose, icon = Icons.Image)
            Secondary("Scan", { a.scanForCheck() }, icon = Icons.QrScan)
        } else {
            Primary("Scan", { a.scanForCheck() }, icon = Icons.QrScan)
            Secondary("Choose image", choose, icon = Icons.Image)
        }
    }
    // Restore on a new device: the other key may not be at hand.
    if (restoring) Small("Cancel", { a.back() })
}

/**
 * Unlock, one-device main vault (SPEC.md 6.27): the picture key, chosen as
 * an image file or dropped on the window, then its vault name. The code is
 * the backup: "Lost your key? Use your code" opens Scan.
 */
@Composable
fun KeyOpenScreen(formError: String?, a: DesktopActions) = CenteredPage {
    val env = LocalEnv.current
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Key)
        Guide("Open with your key", com.vulti.desktop.core.OPEN_WITH_KEY_LINE)
        formError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center) }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary("Choose your key", { env.openFile("Choose your key", picture = true)?.let(a::chooseKey); Unit }, Modifier.testTag("chooseKey"),
            icon = Icons.Image)
        Secondary("Cancel", { a.done() })
    }
    Small("Lost your key? Use your code", { a.startScan() }, Modifier.testTag("useCode"), color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Opening with a key found no vault here (docs/APP-UI.md "Restore on a new device"): a one-device vault from a backup and the other key. */
@Composable
fun RestoreOfferScreen(s: Screen.RestoreOffer, a: DesktopActions) = CenteredPage {
    val env = LocalEnv.current
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Lock)
        Guide("No vault here", com.vulti.desktop.core.RESTORE_LINE)
        s.error?.let { Text(it, Modifier.testTag("restoreError"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center) }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary("Choose backup", { env.openFile("Choose backup")?.let(a::restoreChooseBackup); Unit }, Modifier.testTag("chooseBackup"))
        Secondary("Cancel", { a.done() })
    }
}

/** One-device setup, after both keys are checked: the keys open the vault but hold none of it. Saved, or Not now: Add a second device. */
@Composable
fun KeepBackupScreen(state: com.vulti.desktop.core.UiState, a: DesktopActions) = CenteredPage {
    val env = LocalEnv.current
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Lock)
        Guide("Back up your vault", com.vulti.desktop.core.KEEP_BACKUP_LINE)
        val note = if (state.exportBusy) "Working…" else state.exportNote
        note?.let { Hint(it) }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary("Save encrypted backup…", {
            env.saveFile("Save encrypted backup", com.vulti.engine.BackupText.fileName(env.now()))?.let { a.saveBackup(it, false) }; Unit
        }, Modifier.testTag("keepBackup"), enabled = !state.exportBusy)
        Secondary("Not now", { a.backupStepDone() })
    }
}

/** One-device setup, last: Add a second device, or Not now. */
@Composable
fun SecondDeviceScreen(a: DesktopActions) = CenteredPage {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Lock)
        Guide("Add a second device", com.vulti.desktop.core.SECOND_DEVICE_LINE)
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary("Add device", { a.addDevice() }, Modifier.testTag("secondDevice"))
        Secondary("Not now", { a.done() })
    }
}
