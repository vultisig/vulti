// The forms: a login (locked Add and Edit; unlocked "+", Edit, a browser's
// Save), with Generate password and its strength; a card, ID, Wi-Fi network
// (Scan: a join code in a picture; Scan ID and a card's Add photo, with the
// photos kept), note or SSH key; a file (Label, Notes); the one-time code typed in by hand.
package com.vulti.desktop.ui

import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.foundation.clickable
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.MAX_ITEM_PHOTOS
import com.vulti.desktop.core.PHOTOS
import com.vulti.desktop.core.photoJpeg
import com.vulti.desktop.core.photoThumb
import com.vulti.desktop.core.readPicture
import com.vulti.desktop.core.QrCodes
import com.vulti.desktop.core.Screen
import com.vulti.desktop.core.TOO_LARGE
import com.vulti.desktop.core.UiState
import com.vulti.engine.Items
import com.vulti.engine.defaultLabel
import com.vulti.engine.fileSize
import java.nio.file.Path
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.Item
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.parseOtpauth
import uniffi.vulti_ffi.totpFromSecret
import uniffi.vulti_ffi.wifiFromQr
import uniffi.vulti_ffi.idFromBarcode
import uniffi.vulti_ffi.itemPhotos
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import com.vulti.engine.tr
import com.vulti.engine.Words
import com.vulti.engine.trn
import com.vulti.engine.say

/**
 * Add and Edit of a login. Locked ([Screen.AddLocked]): Site, Username,
 * Password, Notes, Save; a locked Edit shows the site fixed and says
 * "Approve at next unlock.". Unlocked ([Screen.Edit]): also Quick access
 * and the one-time code. Cancel at the top left, Save at the top right.
 */
@Composable
fun EntryForm(key: Screen, old: Entry?, locked: Boolean, state: UiState, a: DesktopActions) {
    val lockedForm = key as? Screen.AddLocked
    val editForm = key as? Screen.Edit
    // Site is where the login is: the full login address when there is one.
    val site0 = old?.let { com.vulti.engine.shownPage(it) ?: it.host } ?: lockedForm?.site ?: editForm?.site ?: ""
    val user0 = old?.username ?: lockedForm?.username ?: editForm?.username ?: ""
    val pass0 = old?.password ?: lockedForm?.password ?: editForm?.password ?: ""
    val notes0 = old?.notes ?: lockedForm?.notes ?: ""
    var site by remember(key) { mutableStateOf(site0) }
    var username by remember(key) { mutableStateOf(user0) }
    var password by remember(key) { mutableStateOf(pass0) }
    var notes by remember(key) { mutableStateOf(notes0) }
    var quick by remember(key) { mutableStateOf(old?.quick ?: true) }
    var reveal by remember(key) { mutableStateOf(false) }
    var totp by remember(key) { mutableStateOf(old?.totp ?: editForm?.totp) }
    var addingCode by remember(key) { mutableStateOf(false) }
    // "Scan QR image": a picture of the site's setup QR (a screenshot), read here; a picture without one says so.
    var codeNote by remember(key) { mutableStateOf<String?>(null) }
    val env = LocalEnv.current
    // Two-factor that is not a code here (SPEC.md 6.28): "" for none.
    var factorMethod by remember(key) { mutableStateOf(old?.secondFactor?.method ?: "") }
    var factorDetail by remember(key) { mutableStateOf(old?.secondFactor?.detail ?: "") }
    // The login's label ("" for none).
    var loginLabel by remember(key) { mutableStateOf(old?.label ?: "") }
    // Alternate sites (SPEC.md 6.32), as typed: commas between.
    var altSites by remember(key) { mutableStateOf(old?.let { com.vulti.engine.altSitesText(it) } ?: "") }
    // Locked Edit: username, password and notes; the site stays (another site would be another login).
    val lockedEdit = lockedForm?.edit == true
    // Locked Add with a vault of its own and shared logins: "Save to" My vault or theirs.
    val saveToChoice = if (lockedForm != null && !lockedEdit && state.hasOwnVault) state.sharedBy else null
    var toShared by remember(key) { mutableStateOf(state.saveToShared) }
    val canSave = site.isNotBlank() && (!locked || password.isNotEmpty()) &&
        (!lockedEdit || password != pass0 || username != user0 || notes != notes0)
    val save = {
        if (canSave) {
            if (locked) a.saveLocked(site, username, password, notes, if (saveToChoice != null) toShared else null,
                if (lockedEdit) "" else site)
            else a.saveEntry(editForm?.id, site, username, password, notes, quick, totp, site,
                factorMethod.takeIf { it.isNotEmpty() }?.let { uniffi.vulti_ffi.SecondFactor(it, factorDetail.trim()) }, loginLabel,
                altSites.takeIf { old != null })
        }
    }
    val error = state.formError
    BarPage(
        title = if (old != null || lockedEdit) tr("Edit") else tr("Add"),
        leading = { CloseButton { a.back() } },
        actions = { Small(tr("Save"), save, Modifier.padding(end = 4.dp).testTag("save"), enabled = canSave) },
    ) {
        ScrollBody {
            if (saveToChoice != null) {
                Text(tr("Save to"), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !toShared, onClick = { toShared = false }, label = { Text(tr("My vault")) },
                        modifier = Modifier.testTag("saveto-mine"))
                    FilterChip(selected = toShared, onClick = { toShared = true }, label = { Text(tr("Shared by {0}", saveToChoice)) },
                        modifier = Modifier.testTag("saveto-shared"))
                }
            }
            if (lockedEdit) {
                VCard { InfoRow(tr("Site"), site) }
            } else {
                OutlinedTextField(value = site, onValueChange = { site = it }, label = { Text(tr("Site")) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("site"), isError = error != null && !lockedEdit,
                    supportingText = if (!lockedEdit) error?.let { { Text(it) } } else null)
            }
            OutlinedTextField(value = username, onValueChange = { username = it }, label = { Text(tr("Username")) }, singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("username"))
            OutlinedTextField(
                value = password, onValueChange = { password = it }, label = { Text(tr("Password")) }, singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("password"),
                visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                trailingIcon = {
                    IconButton(onClick = { reveal = !reveal }) {
                        Icon(if (reveal) Icons.VisibilityOff else Icons.Visibility, contentDescription = if (reveal) tr("Hide") else tr("Reveal"))
                    }
                },
                isError = lockedEdit && error != null,
                supportingText = if (lockedEdit) ({ Text(error ?: tr("Approve at next unlock.")) }) else null,
            )
            PasswordGenerator(key, state, a) { password = it; reveal = true }
            OutlinedTextField(value = notes, onValueChange = { notes = it }, label = { Text(tr("Notes")) }, minLines = 3, maxLines = 8,
                modifier = Modifier.fillMaxWidth())
            if (!locked && old != null) {
                OutlinedTextField(value = altSites, onValueChange = { altSites = it }, singleLine = true, label = { Text(tr("Alternate sites")) },
                    supportingText = { Text(tr("Other sites this login also signs in on, with commas between. Filling it on another site adds that site here.")) },
                    modifier = Modifier.fillMaxWidth())
            }
            if (!locked) {
                VCard { SwitchRow(tr("Quick access"), quick) { quick = it } }
                Text(tr("One-time code"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp))
                val code = totp
                if (code != null) {
                    VCard { TotpRow(code, now = LocalEnv.current::now) }
                    // Off (the default): the code shows only with two of the vault's devices (SPEC.md 6.23).
                    VCard { SwitchRow(tr("Code on one device"), code.alone, tag = "codeAlone") { totp = code.copy(alone = it) } }
                    Small(tr("Remove code"), { totp = null }, color = MaterialTheme.colorScheme.error)
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Small(tr("Enter key"), { addingCode = true })
                        Small(tr("Scan QR image"), {
                            codeNote = null
                            env.openFile(tr("Choose the QR image"), picture = true)?.let { file ->
                                val t = com.vulti.desktop.core.QrCodes.decode(file)?.trim()
                                    ?.takeIf { it.lowercase().startsWith("otpauth://") }
                                    ?.let { runCatching { uniffi.vulti_ffi.parseOtpauth(it) }.getOrNull() }
                                if (t != null) totp = t else codeNote = tr("No one-time code QR in that picture")
                            }
                        }, Modifier.testTag("scanCodeImage"))
                    }
                    codeNote?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                }
                Text(tr("Other two-factor"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp))
                androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (listOf("") + uniffi.vulti_ffi.secondFactorMethods()).forEach { m ->
                        FilterChip(selected = factorMethod == m, onClick = { factorMethod = m },
                            label = { Text(if (m.isEmpty()) tr("None") else say(uniffi.vulti_ffi.secondFactorLabel(m))) },
                            modifier = Modifier.testTag("factor-${m.ifEmpty { "none" }}"))
                    }
                }
                if (factorMethod.isNotEmpty()) {
                    val label = when (factorMethod) {
                        "sms" -> tr("Phone number"); "email" -> tr("Email address"); "app" -> tr("Which app"); "key" -> tr("Which key"); else -> tr("How")
                    }
                    OutlinedTextField(value = factorDetail, onValueChange = { factorDetail = it }, label = { Text(label) }, singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("factorDetail"))
                }
                LabelField(loginLabel) { loginLabel = it }
            }
        }
    }
    if (addingCode) TotpKeyDialog(site, username, onDismiss = { addingCode = false }) { t ->
        totp = t
        addingCode = false
        if (site.isBlank() && t.issuer.isNotBlank()) site = t.issuer
        if (username.isBlank() && t.account.isNotBlank()) username = t.account
    }
}

/**
 * Generate password, under the password field: a button, then (once used)
 * the number of words (2 to 5), Numbers and Special character, each change
 * making a new password, and the strength line. The options are kept (the
 * state's `genStyle`), since a site's rules tend to repeat.
 */
@Composable
private fun PasswordGenerator(key: Screen, state: UiState, a: DesktopActions, onPassword: (String) -> Unit) {
    var used by remember(key) { mutableStateOf(false) }
    val style = state.genStyle
    fun make() { a.generatePassword().takeIf { it.isNotEmpty() }?.let { onPassword(it); used = true } }
    fun restyle(s: com.vulti.desktop.core.GenStyle) {
        a.setGenStyle(s)
        // The model takes the style at once; the next password uses it.
        make()
    }
    TextButton(onClick = { make() }, modifier = Modifier.testTag("generate")) { Text(if (used) tr("Generate another") else tr("Generate password")) }
    if (!used) return
    VCard {
        SettingRow(trn(style.words, "{0} words")) {
            Small("−", { if (style.words > 2) restyle(style.copy(words = style.words - 1)) }, enabled = style.words > 2)
            Small("+", { if (style.words < 5) restyle(style.copy(words = style.words + 1)) }, enabled = style.words < 5)
        }
        CardDivider()
        SwitchRow(tr("Numbers"), style.digits) { restyle(style.copy(digits = it)) }
        CardDivider()
        SwitchRow(tr("Special character"), style.special) { restyle(style.copy(special = it)) }
    }
    Hint(style.strengthLine, Modifier.padding(horizontal = 4.dp).testTag("strength"), align = TextAlign.Start)
}

/** A one-time-code setup key typed in, or an otpauth:// link pasted (a site's "can't scan?"). */
@Composable
private fun TotpKeyDialog(issuer: String, account: String, onDismiss: () -> Unit, onAdd: (Totp) -> Unit) {
    var key by remember { mutableStateOf("") }
    var bad by remember { mutableStateOf(false) }
    Confirm(tr("One-time code"), confirm = tr("Add"), destructive = false, confirmEnabled = key.isNotBlank(), onDismiss = onDismiss,
        onConfirm = { parseTotp(key, issuer, account)?.let(onAdd) ?: run { bad = true } },
        body = {
            OutlinedTextField(value = key, onValueChange = { key = it; bad = false }, label = { Text(tr("Setup key or otpauth:// link")) },
                isError = bad, supportingText = if (bad) ({ Text(tr("That isn't a valid setup key.")) }) else null,
                singleLine = true, modifier = Modifier.fillMaxWidth())
        })
}

/** A full otpauth:// link, or a bare base32 setup key (issuer and account fall back to the login's). */
private fun parseTotp(text: String, issuer: String, account: String): Totp? {
    val t = text.trim()
    return try {
        if (t.startsWith("otpauth://", ignoreCase = true)) parseOtpauth(t) else totpFromSecret(t, issuer.trim(), account.trim())
    } catch (e: Throwable) {
        null
    }
}

/**
 * Add a picked file (Label prefilled with its name without the extension;
 * the name and size shown; Notes) or Edit one (Label and Notes only). Over
 * 16 MB the form is not shown, only the line saying so.
 */
@Composable
fun FileForm(key: Screen, old: Entry?, name: String, size: Long, tooLarge: Boolean, formError: String?, a: DesktopActions, locked: Boolean = false) {
    var label by remember(key) { mutableStateOf(old?.file?.label ?: defaultLabel(name)) }
    var notes by remember(key) { mutableStateOf(old?.notes ?: "") }
    val canSave = !tooLarge && label.isNotBlank()
    val save = { if (canSave) a.saveFile(old?.id, label, notes) }
    BarPage(
        title = if (old != null) tr("Edit") else tr("Add"),
        leading = { CloseButton { a.back() } },
        actions = { if (!tooLarge) Small(tr("Save"), save, Modifier.padding(end = 4.dp), enabled = canSave) },
    ) {
        if (tooLarge) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) { Guide(TOO_LARGE, name) }
            return@BarPage
        }
        ScrollBody {
            OutlinedTextField(value = label, onValueChange = { label = it }, label = { Text(tr("Label")) }, singleLine = true,
                modifier = Modifier.fillMaxWidth(), isError = formError != null, supportingText = formError?.let { { Text(it) } })
            VCard {
                InfoRow(tr("File"), name)
                CardDivider()
                InfoRow(tr("Size"), fileSize(size))
            }
            OutlinedTextField(value = notes, onValueChange = { notes = it }, label = { Text(tr("Notes")) }, minLines = 3, maxLines = 8,
                modifier = Modifier.fillMaxWidth(),
                supportingText = if (locked) { { Text(tr("Joins the vault at next unlock")) } } else null)
        }
    }
}

/**
 * Add ("+" with a kind) or Edit an item: a note's Title (other kinds have no
 * name: the row is named from their fields, "ANZ Visa •• 4242"), the kind's
 * fields in order (secrets hidden until revealed; a choice as a menu; a date
 * with the date picker), Notes (a note's Text). Fields this version does not know are kept by the engine.
 */
@Composable
fun ItemForm(key: Screen, old: Entry?, startKind: String, formError: String?, a: DesktopActions, locked: Boolean = false,
             sharedNote: Boolean = false, preset: Map<String, String> = emptyMap()) {
    // A new secret key's tab bar can switch it to SSH key.
    var kindName by remember(key) { mutableStateOf(startKind) }
    val kind = Items.kind(kindName)
    val isNote = kindName == "note"
    var title by remember(key) { mutableStateOf(old?.item?.title ?: "") }
    var notes by remember(key) { mutableStateOf(old?.notes ?: "") }
    // A note's Text is Markdown, styled as it is typed, with the formatting bar (as on its own page).
    var noteValue by remember(key) { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(old?.notes ?: "")) }
    val values = remember(key) {
        mutableStateMapOf<String, String>().apply {
            old?.item?.fields?.let { putAll(it) } ?: putAll(preset)
            remove(PHOTOS) // kept apart, below
            if (old == null && "type" !in this) Items.kind(startKind)?.types?.firstOrNull()?.let { put("type", it) }
        }
    }
    val revealed = remember(key) { mutableStateMapOf<String, Boolean>() }
    var scanNote by remember(key) { mutableStateOf<String?>(null) }
    val env = LocalEnv.current
    // A card's or ID's photos (a locked Add's join the vault with it): those it
    // has (entry ids) and those taken here (cleaned JPEGs, in memory until Save).
    val keepsPhotos = kindName == "card" || kindName == "identity"
    val kept = remember(key) { mutableStateListOf<String>().apply { if (keepsPhotos) old?.item?.let { addAll(itemPhotos(it)) } } }
    val added = remember(key) { mutableStateListOf<ByteArray>() }
    val room = kept.size + added.size < MAX_ITEM_PHOTOS
    var reading by remember(key) { mutableStateOf(false) }
    // The photo the gallery shows (kept first, then those taken here); null when closed.
    var gallery by remember(key) { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    // Only a note keeps a title; saving an older item drops the name it was given.
    val savedTitle = if (kind?.titled == true) title else ""
    val canSave = kind != null && Items.canSave(savedTitle, values, notes) && !reading
    // [locked]: the locked home's Add; Save goes into the main vault's inbox.
    val save = {
        if (canSave) when {
            // A shared note's Edit goes to its owner.
            sharedNote -> a.saveSharedNote(title, notes)
            locked -> a.saveLockedItem(kindName, savedTitle, values.toMap(), notes, if (keepsPhotos) added.toList() else emptyList())
            keepsPhotos -> a.saveItemPhotos(old?.id, kindName, savedTitle, values.toMap(), notes, kept.toList(), added.toList())
            else -> a.saveItem(old?.id, kindName, savedTitle, values.toMap(), notes)
        }
    }
    BarPage(
        title = if (old != null) tr("Edit") else kind?.name?.let(::say) ?: tr("Add"),
        leading = { CloseButton { a.back() } },
        actions = { Small(tr("Save"), save, Modifier.padding(end = 4.dp).testTag("save"), enabled = canSave) },
    ) {
        ScrollBody {
            // Scan ID: a picture of the back of a licence, its barcode read here (no text reader on
            // Windows and Linux). Add photo on a card: the photo is kept, nothing is read.
            if (kindName == "identity" || (kindName == "card" && keepsPhotos)) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val isId = kindName == "identity"
                OutlinedButton(
                    onClick = {
                        scanNote = null
                        env.openFile(tr("Choose image"), picture = true)?.let { file ->
                            reading = true
                            val keep = keepsPhotos && room
                            scope.launch {
                                val scan = withContext(Dispatchers.Default) { if (isId) idInPicture(file, keep) else photoInPicture(file) }
                                reading = false
                                scan.id?.let {
                                    values.putAll(it.fields)
                                }
                                scan.photo?.let { if (kept.size + added.size < MAX_ITEM_PHOTOS) added += it }
                                scanNote = when {
                                    isId -> if (scan.id != null) ID_READ else NO_ID
                                    scan.photo == null -> NOT_A_PICTURE
                                    else -> null
                                }
                            }
                        }
                    },
                    enabled = !reading && (isId || room),
                    modifier = Modifier.fillMaxWidth().testTag(if (isId) "scan-id" else "add-photo"),
                ) {
                    Icon(Icons.Camera, contentDescription = null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (isId) tr("Scan ID") else tr("Add photo"))
                }
                scanNote?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            if (kept.isNotEmpty() || added.isNotEmpty()) PhotosRow {
                kept.toList().forEachIndexed { i, id ->
                    PhotoTile(id, tr("Photo"), load = { photoOf(a, id) }, onRemove = { kept.remove(id) }, tag = "photo-$id",
                        onClick = { gallery = i })
                }
                added.toList().forEachIndexed { i, jpeg ->
                    PhotoTile(jpeg, tr("New photo {0}", i + 1), load = { photoThumb(jpeg, THUMB_PX) }, onRemove = { added.removeAt(i) }, tag = "photo-new-$i",
                        onClick = { gallery = kept.size + i })
                }
            }
            if (kindName == "wifi") Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(
                    onClick = {
                        scanNote = null
                        env.openFile(tr("Choose image"), picture = true)?.let { file ->
                            wifiInPicture(file) { scanNote = it }?.let { net ->
                                values.putAll(net.fields)
                                if (title.isBlank()) title = net.title
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("scan-wifi"),
                ) {
                    Icon(Icons.QrScan, contentDescription = null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(tr("Scan"))
                }
                scanNote?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            SecretTabs(kindName, adding = old == null, values) { kindName = it; revealed.clear() }
            if (kind?.titled == true) OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text(tr("Title")) },
                singleLine = true, modifier = Modifier.fillMaxWidth().testTag("title"),
                isError = formError != null, supportingText = formError?.let { { Text(it) } })
            else formError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            kind?.fields?.forEach { f ->
                val value = values[f.key] ?: ""
                if (f.choices.isNotEmpty()) {
                    ChoiceField(say(f.label), value, f.choices) { values[f.key] = it }
                } else if (f.date) {
                    DateField(say(f.label), value, tag = "field-${f.key}") { values[f.key] = it }
                } else {
                    val shown = !f.secret || revealed[f.key] == true
                    OutlinedTextField(
                        value = value, onValueChange = { values[f.key] = it },
                        label = { Text(say(f.label)) },
                        placeholder = if (f.hint.isEmpty()) null else ({ Text(say(f.hint)) }),
                        singleLine = !f.multiline, minLines = if (f.multiline) 3 else 1, maxLines = if (f.multiline) 12 else 1,
                        modifier = Modifier.fillMaxWidth().testTag("field-${f.key}"),
                        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
                        textStyle = if (f.secret || f.multiline) MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace)
                            else MaterialTheme.typography.bodyLarge,
                        trailingIcon = if (!f.secret) null else ({
                            IconButton(onClick = { revealed[f.key] = !shown }) {
                                Icon(if (shown) Icons.VisibilityOff else Icons.Visibility, contentDescription = if (shown) tr("Hide") else tr("Reveal"))
                            }
                        }),
                    )
                }
            }
            if (isNote) NoteText(noteValue, { noteValue = it; notes = it.text }, a)
            else OutlinedTextField(value = notes, onValueChange = { notes = it }, label = { Text(tr("Notes")) },
                minLines = 3, maxLines = 8, modifier = Modifier.fillMaxWidth().testTag("notes"))
        }
    }
    gallery?.let { start ->
        val keptNow = kept.toList()
        val addedNow = added.toList()
        val count = keptNow.size + addedNow.size
        if (start < count) PhotoGallery(count, start, photoLabels(kindName, count), onClose = { gallery = null }) { i ->
            if (i < keptNow.size) photoFull(a, keptNow[i]) else photoThumb(addedNow[i - keptNow.size], FULL_PX)
        }
    }
}

/**
 * A note's Text in the item form (the locked home's Add, a shared note's
 * Edit): the formatting bar along the top and the note editor, in an
 * outlined box. No Picture: a locked save carries no files.
 */
@Composable
private fun NoteText(value: androidx.compose.ui.text.input.TextFieldValue,
                     onChange: (androidx.compose.ui.text.input.TextFieldValue) -> Unit, a: DesktopActions) {
    val c = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        Text(tr("Text"), style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
        Column(Modifier.fillMaxWidth().border(1.dp, c.outline, RoundedCornerShape(4.dp))) {
            com.vulti.notes.NoteFormatBar(value, onChange, picture = null, Modifier.padding(horizontal = 4.dp).testTag("noteBar"))
            androidx.compose.material3.HorizontalDivider(color = c.outlineVariant)
            com.vulti.notes.NoteEditor(value, onChange, emptyMap(), { a.openSite(it) },
                Modifier.fillMaxWidth().heightIn(min = 144.dp).padding(horizontal = 16.dp, vertical = 12.dp).testTag("notes"),
                linksWhileTyping = true)
        }
    }
}

internal val NOT_WIFI: String get() = tr("That isn't a Wi-Fi code.")
internal val NO_ID: String get() = tr("Couldn't read the ID. Type it in instead.")
internal val ID_READ: String get() = tr("Check the details")
internal val NOT_A_PICTURE: String get() = tr("That file could not be read")

/** What Scan ID or Add photo got from a picture: the ID read from it, and the photo to keep (cleaned). */
internal class PictureScan(val id: Item?, val photo: ByteArray?)

/**
 * Scan ID: the ID in the PDF417 barcode of the picture at [file] (the back
 * of a US or Canadian licence, core idFromBarcode), and, when [keep], the
 * picture as a photo to keep: re-encoded, no metadata. A picture with no
 * barcode that reads still gives its photo.
 */
internal fun idInPicture(file: Path, keep: Boolean): PictureScan {
    val img = readPicture(file) ?: return PictureScan(null, null)
    val id = QrCodes.decodePdf417(img)?.let { idFromBarcode(it) }
    val photo = if (keep) try { photoJpeg(img) } catch (e: Exception) { null } else null
    return PictureScan(id, photo)
}

/** Add photo on a card: the picture at [file] as a photo to keep, nothing read. */
internal fun photoInPicture(file: Path): PictureScan =
    PictureScan(null, readPicture(file)?.let { try { photoJpeg(it) } catch (e: Exception) { null } })

/** A photo file entry's thumbnail, read on the io thread; null when it is not on this computer. */
internal suspend fun photoOf(a: DesktopActions, id: String): java.awt.image.BufferedImage? {
    val bytes = suspendCoroutine<ByteArray?> { c -> a.photoBytes(id) { c.resume(it) } } ?: return null
    return photoThumb(bytes, THUMB_PX)
}

/** "Photos" over a row of thumbnails: a card's or ID's, on its form and its detail. */
@Composable
internal fun PhotosRow(tiles: @Composable () -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Text(tr("Photos"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 4.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { tiles() }
}

/** A photo's thumbnail; [onClick] opens it, [onRemove] (the form) puts a remove button in its corner. */
@Composable
internal fun PhotoTile(key: Any, label: String, load: suspend () -> java.awt.image.BufferedImage?, tag: String,
                       onClick: (() -> Unit)? = null, onRemove: (() -> Unit)? = null) {
    val thumb by produceState<ImageBitmap?>(null, key) {
        value = withContext(Dispatchers.Default) { try { load()?.toComposeImageBitmap() } catch (e: Exception) { null } }
    }
    Box(Modifier.size(THUMB_DP.dp)) {
        Box(Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(if (onClick != null) Modifier.clickable(onClickLabel = tr("Open")) { onClick() } else Modifier)
            .semantics { contentDescription = label }.testTag(tag)) {
            thumb?.let { Image(it, contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, filterQuality = FilterQuality.Medium) }
        }
        if (onRemove != null) Box(Modifier.align(Alignment.TopEnd).padding(2.dp).size(22.dp).clip(CircleShape)
            .background(MaterialTheme.colorScheme.inverseSurface).clickable(onClickLabel = tr("Remove photo")) { onRemove() }
            .testTag("$tag-remove"), contentAlignment = Alignment.Center) {
            Icon(Icons.Close, contentDescription = tr("Remove photo"), Modifier.size(14.dp), tint = MaterialTheme.colorScheme.inverseOnSurface)
        }
    }
}

private const val THUMB_DP = 72
/** A thumbnail's longest side in pixels: twice its size on screen. */
private const val THUMB_PX = 2 * THUMB_DP
/** The gallery's longest side in pixels: enough for a full window, kept in memory only. */
private const val FULL_PX = 2400

/** A photo file entry for the gallery, decrypted into memory (never to disk); null when it is not on this computer. */
internal suspend fun photoFull(a: DesktopActions, id: String): java.awt.image.BufferedImage? {
    val bytes = suspendCoroutine<ByteArray?> { c -> a.photoBytes(id) { c.resume(it) } } ?: return null
    return photoThumb(bytes, FULL_PX)
}

/** The gallery's names for an item's photos: "Front" and "Back" for an ID's two (Scan ID); else none, only the count. */
internal fun photoLabels(kind: String, count: Int): List<String>? =
    if (kind == "identity" && count == 2) listOf(tr("Front"), tr("Back||of a card")) else null

/**
 * An item's photos over the whole window, on dark: the one at [start] fitted,
 * Previous and Next (and the arrow keys) through them in order, "1 of 2" and
 * its label ([labels], when given), Esc or Close to close. [load] gives photo
 * i, in memory only.
 */
@Composable
internal fun PhotoGallery(count: Int, start: Int, labels: List<String>?, onClose: () -> Unit,
                          load: suspend (Int) -> java.awt.image.BufferedImage?) {
    var at by remember { mutableStateOf(start.coerceIn(0, count - 1)) }
    val focus = remember { FocusRequester() }
    // (loaded, picture) for the photo at [at].
    val shown by produceState<Pair<Boolean, ImageBitmap?>>(false to null, at) {
        value = false to null
        value = true to withContext(Dispatchers.Default) { try { load(at)?.toComposeImageBitmap() } catch (e: Exception) { null } }
    }
    // Focus stays on the gallery, so the keys keep working after an arrow is clicked (and disabled at an end).
    fun move(by: Int) { at = (at + by).coerceIn(0, count - 1); try { focus.requestFocus() } catch (_: Exception) {} }
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.92f))
            // Clicks stop here (without merging what it shows into one node).
            .pointerInput(Unit) { detectTapGestures {} }
            .onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (e.key) {
                    Key.Escape -> { onClose(); true }
                    Key.DirectionLeft -> { move(-1); true }
                    Key.DirectionRight -> { move(1); true }
                    else -> false
                }
            }
            .focusRequester(focus).focusable().testTag("gallery"),
    ) {
        val (loaded, bitmap) = shown
        Box(Modifier.fillMaxSize().padding(horizontal = 72.dp, vertical = 64.dp), contentAlignment = Alignment.Center) {
            when {
                bitmap != null -> Image(bitmap, contentDescription = labels?.getOrNull(at) ?: tr("Photo {0}", at + 1),
                    Modifier.fillMaxSize().testTag("gallery-photo-$at"), contentScale = ContentScale.Fit, filterQuality = FilterQuality.Medium)
                loaded -> Text(tr("This photo is not on this device"), color = Color.White.copy(alpha = 0.8f),
                    modifier = Modifier.testTag("gallery-photo-$at"))
            }
        }
        Column(Modifier.align(Alignment.TopCenter).padding(top = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            labels?.getOrNull(at)?.let { Text(it, color = Color.White, style = MaterialTheme.typography.titleMedium) }
            Text(tr("{0} of {1}", at + 1, count), color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("gallery-count"))
        }
        IconButton(onClick = onClose, modifier = Modifier.align(Alignment.TopEnd).padding(8.dp).testTag("gallery-close")) {
            Icon(Icons.Close, contentDescription = tr("Close"), tint = Color.White)
        }
        if (count > 1) {
            IconButton(onClick = { move(-1) }, enabled = at > 0,
                modifier = Modifier.align(Alignment.CenterStart).padding(12.dp).testTag("gallery-previous")) {
                Icon(Icons.ChevronLeft, contentDescription = tr("Previous photo"), Modifier.size(36.dp),
                    tint = Color.White.copy(alpha = if (at > 0) 1f else 0.3f))
            }
            IconButton(onClick = { move(1) }, enabled = at < count - 1,
                modifier = Modifier.align(Alignment.CenterEnd).padding(12.dp).testTag("gallery-next")) {
                Icon(Icons.ChevronRight, contentDescription = tr("Next photo"), Modifier.size(36.dp),
                    tint = Color.White.copy(alpha = if (at < count - 1) 1f else 0.3f))
            }
        }
    }
    FocusOnShow(focus)
}

/** A date as stored (YYYY-MM-DD), or null when [text] is not one. */
private fun storedDate(text: String): LocalDate? =
    if (Regex("\\d{4}-\\d{2}-\\d{2}").matches(text)) try { LocalDate.parse(text) } catch (e: Exception) { null } else null

/** A date field's value for reading: "8 Jul 2031" (other languages: their own order), or the text as it is when it is not a YYYY-MM-DD date. */
internal fun readableDate(text: String): String =
    storedDate(text)?.format(if (Words.language == "en") DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
        else DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM).withLocale(Locale.forLanguageTag(Words.language))) ?: text

/**
 * A date field (an ID's Date of birth, Issued, Expires): the value for
 * reading, not typed into; a click opens the date picker at the value or
 * today, OK stores YYYY-MM-DD and Cancel leaves it. A value has a clear
 * button, since dates are optional.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DateField(label: String, value: String, tag: String, onChange: (String) -> Unit) {
    var picking by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = readableDate(value), onValueChange = {}, readOnly = true, label = { Text(label) }, singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            trailingIcon = if (value.isEmpty()) null else ({
                IconButton(onClick = { onChange("") }, modifier = Modifier.testTag("$tag-clear")) {
                    Icon(Icons.Close, contentDescription = tr("Clear {0}", midSentence(label)))
                }
            }),
        )
        // The whole field opens the picker, but for its clear button.
        Box(Modifier.matchParentSize().padding(top = 8.dp, end = if (value.isEmpty()) 0.dp else 48.dp)
            .clickable(onClickLabel = tr("Choose date")) { picking = true }.testTag(tag))
    }
    if (picking) {
        val zone = ZoneOffset.UTC
        val start = (storedDate(value) ?: LocalDate.now()).atStartOfDay(zone).toInstant().toEpochMilli()
        val picker = rememberDatePickerState(initialSelectedDateMillis = start)
        DatePickerDialog(
            onDismissRequest = { picking = false },
            confirmButton = {
                TextButton(onClick = {
                    picker.selectedDateMillis?.let { onChange(Instant.ofEpochMilli(it).atZone(zone).toLocalDate().toString()) }
                    picking = false
                }, modifier = Modifier.testTag("date-ok")) { Text(tr("OK")) }
            },
            dismissButton = { TextButton(onClick = { picking = false }, modifier = Modifier.testTag("date-cancel")) { Text(tr("Cancel")) } },
        ) { DatePicker(picker) }
    }
}
internal val NO_CODE: String get() = tr("No code in that image")

/**
 * Scan in the Wi-Fi form: the network in the QR code in the picture at
 * [file] (a join-network code, or a phone's "Share Wi-Fi" one, saved or
 * screenshotted), read by the core's wifiFromQr. Null when there is none,
 * and [note] says why; the form is then left as it was.
 */
internal fun wifiInPicture(file: Path, note: (String) -> Unit): Item? {
    val code = QrCodes.decode(file) ?: run { note(NO_CODE); return null }
    return wifiFromQr(code) ?: run { note(NOT_WIFI); null }
}

/** A field with fixed choices (Wi-Fi security): the value, and a menu to pick another. */
@Composable
private fun ChoiceField(label: String, value: String, choices: List<String>, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        VCard(Modifier.clickable { open = true }) { InfoRow(label, value) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            choices.forEach { c ->
                DropdownMenuItem(text = { Text(c) }, onClick = { onPick(c); open = false },
                    trailingIcon = { if (c == value) Icon(Icons.Check, contentDescription = tr("Selected")) })
            }
        }
    }
}

/**
 * A secret key's type as a tab bar (SPEC.md 6.16): Private key (a seed
 * phrase too), API key, and on a new key SSH key, which switches the form's kind
 * (title and notes stay). An SSH key's Edit has none.
 */
@Composable
internal fun SecretTabs(kindName: String, adding: Boolean, values: MutableMap<String, String>, switchKind: (String) -> Unit) {
    val kind = Items.kind(kindName) ?: return
    val group = Items.kind(kind.group) ?: return
    if (group.types.isEmpty() || (!adding && kind.kind != group.kind)) return
    val members = if (adding) Items.kinds.filter { it.group == group.kind && it.kind != group.kind } else emptyList()
    val tabs = group.types + members.map { it.name }
    val selected = if (kind.kind == group.kind) values["type"] ?: group.types.first() else kind.name
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        tabs.forEachIndexed { i, t ->
            SegmentedButton(
                selected = t == selected,
                onClick = {
                    val member = members.firstOrNull { it.name == t }
                    if (member != null) {
                        if (kind.kind != member.kind) { values.clear(); switchKind(member.kind) }
                    } else {
                        if (kind.kind != group.kind) { values.clear(); switchKind(group.kind) }
                        values["type"] = t
                    }
                },
                shape = SegmentedButtonDefaults.itemShape(i, tabs.size),
                icon = {},
                modifier = Modifier.testTag("tab-$t"),
            ) { Text(say(t), maxLines = 1) }
        }
    }
}
