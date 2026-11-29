// Setup with two devices on this computer (docs/APP-UI.md "Adding a vault"):
// the Two devices / Three devices choice, and the emergency key screens that
// follow the setup while the new vault is unlocked: Save your emergency key,
// the key, Check your emergency key.
package com.vulti.desktop.ui

import androidx.compose.foundation.Image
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.vulti.desktop.core.CHECK_KEY_LINE
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.EmergencyImages
import com.vulti.desktop.core.KEY_PASSPHRASE_WARNING
import com.vulti.desktop.core.KEY_PICTURE_LINE
import com.vulti.desktop.core.KEY_PICTURE_WARNING
import com.vulti.desktop.core.KEY_QR_LINE
import com.vulti.desktop.core.KEY_REPLACED_HINT
import com.vulti.desktop.core.Screen

/** A two-way choice in a pill, the first segment chosen to start with (Two devices / Three devices, Picture / QR code). */
@Composable
fun TwoWay(first: String, second: String, firstChosen: Boolean, onChoose: (Boolean) -> Unit, tag: String) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = CircleShape, color = colors.surfaceContainerHigh) {
        Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            for ((label, isFirst) in listOf(first to true, second to false)) {
                val selected = firstChosen == isFirst
                Surface(
                    shape = CircleShape,
                    color = if (selected) colors.secondaryContainer else Color.Transparent,
                    contentColor = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                    modifier = Modifier.clip(CircleShape).selectable(selected = selected, role = Role.Tab) { onChoose(isFirst) }
                        .testTag("$tag-${if (isFirst) 1 else 2}"),
                ) {
                    Box(Modifier.heightIn(min = 38.dp).widthIn(min = 130.dp).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
                        Text(label, style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

/** "Save your emergency key": the form of the key (Picture first, or QR code under a passphrase), then Make key. */
@Composable
fun KeyFormScreen(formError: String?, a: DesktopActions) = CenteredPage {
    var picture by remember { mutableStateOf(true) }
    var pass by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    val make = { a.makeEmergencyKey(picture, pass, again) }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Key)
        Guide("Save your emergency key", "With two devices it is the only way back if one is lost.")
    }
    TwoWay("Picture", "QR code", picture, { picture = it }, "keyForm")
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
        Primary("Make key", make, enabled = picture || (pass.length >= min && pass == again))
        // Two devices: both show the key; saving it on one of them is enough.
        Secondary("Saved on my other device", { a.keySavedElsewhere() })
        Secondary("Not now", { a.done() })
    }
}

/**
 * The key: its QR, or the picture; Save to Files and Check key. Save image
 * is the share sheet elsewhere; this computer has none, so its "save as"
 * dialog is Save to Files.
 */
@Composable
fun KeyShownScreen(s: Screen.KeyShown, a: DesktopActions) = CenteredPage {
    val env = LocalEnv.current
    Guide("Emergency key", if (s.picture != null) KEY_PICTURE_LINE else KEY_QR_LINE)
    if (s.picture != null) {
        val bitmap = remember(s) { EmergencyImages.image(s.picture, s.size).toComposeImageBitmap() }
        Image(bitmap, contentDescription = "Emergency key picture", Modifier.size(320.dp).clip(RoundedCornerShape(20.dp)).testTag("keyPicture"),
            filterQuality = FilterQuality.Medium)
        Warning(KEY_PICTURE_WARNING)
    } else {
        QrCard(s.qr ?: "")
    }
    Hint(KEY_REPLACED_HINT)
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Primary("Check key", { a.checkEmergencyKey() })
        Secondary("Save to Files", {
            env.saveFile("Save emergency key", if (s.picture != null) "picture.png" else "emergency-key.png")?.let(a::saveKeyImage)
        }, icon = Icons.Image)
        if (s.picture != null) Secondary("Another", { a.anotherKeyPicture() })
    }
}

/** "Check your emergency key": the saved key read back from an image (chosen or dropped) or scanned; a QR asks for its passphrase. */
@Composable
fun CheckKeyScreen(s: Screen.CheckKey, formError: String?, a: DesktopActions) = CenteredPage {
    val env = LocalEnv.current
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Badge(Icons.Key)
        Guide("Check your emergency key", CHECK_KEY_LINE)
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
        Primary("Choose image", { env.openFile("Choose image", picture = true)?.let(a::keyImage) }, icon = Icons.Image)
        Secondary("Scan", { a.scanForCheck() }, icon = Icons.QrScan)
    }
    Secondary("Show key again", { a.showKeyAgain() })
}
