// The forms: a login (locked Add and Edit; unlocked "+", Edit, a browser's
// Save), with Generate password and its strength; a card, ID, Wi-Fi network
// (Scan: a join code in a picture), note or SSH key; a file (Label, Notes); the one-time code typed in by hand.
package com.vulti.desktop.ui

import androidx.compose.foundation.clickable
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.runtime.mutableStateMapOf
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
    val site0 = old?.let { it.loginUrl ?: it.host } ?: lockedForm?.site ?: editForm?.site ?: ""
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
                factorMethod.takeIf { it.isNotEmpty() }?.let { uniffi.vulti_ffi.SecondFactor(it, factorDetail.trim()) }, loginLabel)
        }
    }
    val error = state.formError
    BarPage(
        title = if (old != null || lockedEdit) "Edit" else "Add",
        leading = { CloseButton { a.back() } },
        actions = { Small("Save", save, Modifier.padding(end = 4.dp).testTag("save"), enabled = canSave) },
    ) {
        ScrollBody {
            if (saveToChoice != null) {
                Text("Save to", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !toShared, onClick = { toShared = false }, label = { Text("My vault") },
                        modifier = Modifier.testTag("saveto-mine"))
                    FilterChip(selected = toShared, onClick = { toShared = true }, label = { Text("Shared by $saveToChoice") },
                        modifier = Modifier.testTag("saveto-shared"))
                }
            }
            if (lockedEdit) {
                VCard { InfoRow("Site", site) }
            } else {
                OutlinedTextField(value = site, onValueChange = { site = it }, label = { Text("Site") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("site"), isError = error != null && !lockedEdit,
                    supportingText = if (!lockedEdit) error?.let { { Text(it) } } else null)
            }
            OutlinedTextField(value = username, onValueChange = { username = it }, label = { Text("Username") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("username"))
            OutlinedTextField(
                value = password, onValueChange = { password = it }, label = { Text("Password") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("password"),
                visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                trailingIcon = {
                    IconButton(onClick = { reveal = !reveal }) {
                        Icon(if (reveal) Icons.VisibilityOff else Icons.Visibility, contentDescription = if (reveal) "Hide" else "Reveal")
                    }
                },
                isError = lockedEdit && error != null,
                supportingText = if (lockedEdit) ({ Text(error ?: "Approve at next unlock.") }) else null,
            )
            PasswordGenerator(key, state, a) { password = it; reveal = true }
            OutlinedTextField(value = notes, onValueChange = { notes = it }, label = { Text("Notes") }, minLines = 3, maxLines = 8,
                modifier = Modifier.fillMaxWidth())
            if (!locked) {
                VCard { SwitchRow("Quick access", quick) { quick = it } }
                Text("One-time code", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp))
                val code = totp
                if (code != null) {
                    VCard { TotpRow(code, now = LocalEnv.current::now) }
                    // Off (the default): the code shows only with two of the vault's devices (SPEC.md 6.23).
                    VCard { SwitchRow("Code on one device", code.alone, tag = "codeAlone") { totp = code.copy(alone = it) } }
                    Small("Remove code", { totp = null }, color = MaterialTheme.colorScheme.error)
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Small("Enter key", { addingCode = true })
                        Small("Scan QR image", {
                            codeNote = null
                            env.openFile("Choose the QR image", picture = true)?.let { file ->
                                val t = com.vulti.desktop.core.QrCodes.decode(file)?.trim()
                                    ?.takeIf { it.lowercase().startsWith("otpauth://") }
                                    ?.let { runCatching { uniffi.vulti_ffi.parseOtpauth(it) }.getOrNull() }
                                if (t != null) totp = t else codeNote = "No one-time code QR in that picture"
                            }
                        }, Modifier.testTag("scanCodeImage"))
                    }
                    codeNote?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                }
                Text("Other two-factor", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp))
                androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (listOf("") + uniffi.vulti_ffi.secondFactorMethods()).forEach { m ->
                        FilterChip(selected = factorMethod == m, onClick = { factorMethod = m },
                            label = { Text(if (m.isEmpty()) "None" else uniffi.vulti_ffi.secondFactorLabel(m)) },
                            modifier = Modifier.testTag("factor-${m.ifEmpty { "none" }}"))
                    }
                }
                if (factorMethod.isNotEmpty()) {
                    val label = when (factorMethod) {
                        "sms" -> "Phone number"; "email" -> "Email address"; "app" -> "Which app"; "key" -> "Which key"; else -> "How"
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
    TextButton(onClick = { make() }, modifier = Modifier.testTag("generate")) { Text(if (used) "Generate another" else "Generate password") }
    if (!used) return
    VCard {
        SettingRow("${style.words} words") {
            Small("−", { if (style.words > 2) restyle(style.copy(words = style.words - 1)) }, enabled = style.words > 2)
            Small("+", { if (style.words < 5) restyle(style.copy(words = style.words + 1)) }, enabled = style.words < 5)
        }
        CardDivider()
        SwitchRow("Numbers", style.digits) { restyle(style.copy(digits = it)) }
        CardDivider()
        SwitchRow("Special character", style.special) { restyle(style.copy(special = it)) }
    }
    Hint(style.strengthLine, Modifier.padding(horizontal = 4.dp).testTag("strength"), align = TextAlign.Start)
}

/** A one-time-code setup key typed in, or an otpauth:// link pasted (a site's "can't scan?"). */
@Composable
private fun TotpKeyDialog(issuer: String, account: String, onDismiss: () -> Unit, onAdd: (Totp) -> Unit) {
    var key by remember { mutableStateOf("") }
    var bad by remember { mutableStateOf(false) }
    Confirm("One-time code", confirm = "Add", destructive = false, confirmEnabled = key.isNotBlank(), onDismiss = onDismiss,
        onConfirm = { parseTotp(key, issuer, account)?.let(onAdd) ?: run { bad = true } },
        body = {
            OutlinedTextField(value = key, onValueChange = { key = it; bad = false }, label = { Text("Setup key or otpauth:// link") },
                isError = bad, supportingText = if (bad) ({ Text("That isn't a valid setup key.") }) else null,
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
        title = if (old != null) "Edit" else "Add",
        leading = { CloseButton { a.back() } },
        actions = { if (!tooLarge) Small("Save", save, Modifier.padding(end = 4.dp), enabled = canSave) },
    ) {
        if (tooLarge) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) { Guide(TOO_LARGE, name) }
            return@BarPage
        }
        ScrollBody {
            OutlinedTextField(value = label, onValueChange = { label = it }, label = { Text("Label") }, singleLine = true,
                modifier = Modifier.fillMaxWidth(), isError = formError != null, supportingText = formError?.let { { Text(it) } })
            VCard {
                InfoRow("File", name)
                CardDivider()
                InfoRow("Size", fileSize(size))
            }
            OutlinedTextField(value = notes, onValueChange = { notes = it }, label = { Text("Notes") }, minLines = 3, maxLines = 8,
                modifier = Modifier.fillMaxWidth(),
                supportingText = if (locked) { { Text("Joins the vault at next unlock") } } else null)
        }
    }
}

/**
 * Add ("+" with a kind) or Edit an item: Name (a note's Title), the kind's
 * fields in order (secrets hidden until revealed; a choice as a menu), Notes
 * (a note's Text). Fields this version does not know are kept by the engine.
 */
@Composable
fun ItemForm(key: Screen, old: Entry?, kindName: String, formError: String?, a: DesktopActions, locked: Boolean = false) {
    val kind = Items.kind(kindName)
    val isNote = kindName == "note"
    var title by remember(key) { mutableStateOf(old?.item?.title ?: "") }
    var notes by remember(key) { mutableStateOf(old?.notes ?: "") }
    val values = remember(key) {
        mutableStateMapOf<String, String>().apply {
            old?.item?.fields?.let { putAll(it) }
            kind?.fields?.forEach { f -> if (f.choices.isNotEmpty() && this[f.key] == null) this[f.key] = f.choices.first() }
        }
    }
    val revealed = remember(key) { mutableStateMapOf<String, Boolean>() }
    var scanNote by remember(key) { mutableStateOf<String?>(null) }
    val env = LocalEnv.current
    val canSave = kind != null && Items.canSave(title, values, notes)
    // [locked]: the locked home's Add; Save goes into the main vault's inbox.
    val save = { if (canSave) { if (locked) a.saveLockedItem(kindName, title, values.toMap(), notes) else a.saveItem(old?.id, kindName, title, values.toMap(), notes) } }
    BarPage(
        title = if (old != null) "Edit" else kind?.name ?: "Add",
        leading = { CloseButton { a.back() } },
        actions = { Small("Save", save, Modifier.padding(end = 4.dp).testTag("save"), enabled = canSave) },
    ) {
        ScrollBody {
            if (kindName == "wifi") Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(
                    onClick = {
                        scanNote = null
                        env.openFile("Choose image", picture = true)?.let { file ->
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
                    Text("Scan")
                }
                scanNote?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text(if (isNote) "Title" else "Name") },
                singleLine = true, modifier = Modifier.fillMaxWidth().testTag("title"),
                isError = formError != null, supportingText = formError?.let { { Text(it) } })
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
                        modifier = Modifier.fillMaxWidth().testTag("field-${f.key}"),
                        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
                        textStyle = if (f.secret || f.multiline) MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace)
                            else MaterialTheme.typography.bodyLarge,
                        trailingIcon = if (!f.secret) null else ({
                            IconButton(onClick = { revealed[f.key] = !shown }) {
                                Icon(if (shown) Icons.VisibilityOff else Icons.Visibility, contentDescription = if (shown) "Hide" else "Reveal")
                            }
                        }),
                    )
                }
            }
            OutlinedTextField(value = notes, onValueChange = { notes = it }, label = { Text(if (isNote) "Text" else "Notes") },
                minLines = if (isNote) 6 else 3, maxLines = if (isNote) 20 else 8, modifier = Modifier.fillMaxWidth().testTag("notes"))
        }
    }
}

internal const val NOT_WIFI = "That isn't a Wi-Fi code."
internal const val NO_CODE = "No code in that image"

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
                    trailingIcon = { if (c == value) Icon(Icons.Check, contentDescription = "Selected") })
            }
        }
    }
}
