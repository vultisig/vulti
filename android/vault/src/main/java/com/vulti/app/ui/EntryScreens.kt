// The entry screens of docs/APP-UI.md: the Add / Edit forms, the detail of a
// login, an item or a file, the file preview, and adding a one-time code.
@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.vulti.app.ui

import com.vulti.engine.lastUsedText
import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.vulti.app.ItemDates
import com.vulti.app.Screen
import com.vulti.engine.shownSite
import com.vulti.engine.Items
import com.vulti.engine.defaultLabel
import com.vulti.engine.fileSize
import com.vulti.engine.siteToHost
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.itemPhotos
import uniffi.vulti_ffi.LoginHealth
import uniffi.vulti_ffi.PasswordStyle
import uniffi.vulti_ffi.PastPassword
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.generatePassword
import uniffi.vulti_ffi.openSiteUrl
import uniffi.vulti_ffi.parseOtpauth
import uniffi.vulti_ffi.passwordStrength
import uniffi.vulti_ffi.totpCode
import uniffi.vulti_ffi.totpFromSecret
import uniffi.vulti_ffi.wifiQr

// ----------------------------------------------------------- entry form

/**
 * Add (locked: Site, Username, Password, Notes; unlocked: also Quick
 * access) and Edit. A full-screen form: Cancel at the top left, Save at the
 * top right, so both stay in reach with the keyboard up.
 */
@Composable
internal fun EntryForm(key: Screen, old: Entry?, locked: Boolean, site0: String, user0: String, pass0: String, a: Actions,
                      scanTotp: @Composable ((Totp?) -> Unit) -> Unit = {}, saveToChoice: String? = null) {
    // "Save to": My vault, or the logins <name> shared (their owner gets it). The last choice is kept.
    val savePrefs = LocalContext.current.getSharedPreferences("saveTo", android.content.Context.MODE_PRIVATE)
    var toShared by remember(key) { mutableStateOf(savePrefs.getBoolean("shared", false)) }
    // Site is where the login is: the full login address when there is one (the entry's, or one shared to Vulti).
    var site by rememberSaveable(key) {
        mutableStateOf(old?.let { it.loginUrl ?: it.host }
            ?: ((key as? Screen.AddLocked)?.loginPage ?: (key as? Screen.Edit)?.loginPage)?.takeIf { it.isNotBlank() } ?: site0)
    }
    var username by rememberSaveable(key) { mutableStateOf(old?.username ?: user0) }
    var password by rememberSaveable(key) { mutableStateOf(old?.password ?: pass0) }
    var notes by rememberSaveable(key) { mutableStateOf(old?.notes ?: (key as? Screen.AddLocked)?.notes ?: "") }
    var quick by rememberSaveable(key) { mutableStateOf(old?.quick ?: true) }
    var reveal by rememberSaveable(key) { mutableStateOf(false) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    // The one-time code, if any. Held as its parsed form across recomposition.
    var totp by remember(key) { mutableStateOf(old?.totp ?: (key as? Screen.Edit)?.totp) }
    // Another second factor (SPEC.md 6.28): a text message, an email, a key. "" method: none.
    var factorMethod by rememberSaveable(key) { mutableStateOf(old?.secondFactor?.method ?: "") }
    var factorDetail by rememberSaveable(key) { mutableStateOf(old?.secondFactor?.detail ?: "") }
    // The login's label ("" for none).
    var label by rememberSaveable(key) { mutableStateOf(old?.label ?: "") }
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
                    if (lockedEdit) "" else site) { error = it }
            }
            else a.saveEntry((key as? Screen.Edit)?.id, site, username, password, notes, quick, totp, site,
                factorMethod.takeIf { it.isNotEmpty() }?.let { uniffi.vulti_ffi.SecondFactor(it, factorDetail.trim()) }, label) { error = it }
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
                    // Off (the default): the code shows only with two of your devices (SPEC.md 6.23).
                    ListItem(
                        headlineContent = { Text("Code on one device") },
                        supportingContent = { Text("Show and fill this code on any one of your devices, without a second") },
                        trailingContent = { Switch(checked = code.alone, onCheckedChange = null) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.clip(RoundedCornerShape(12.dp))
                            .selectable(selected = code.alone, role = Role.Switch) { totp = code.copy(alone = !code.alone) },
                    )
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
                SecondFactorFields(factorMethod, factorDetail, { factorMethod = it }, { factorDetail = it })
                LabelField(label) { label = it }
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

/** The form's Label: a menu of No label and the labels (`loginLabels`). */
@Composable
private fun LabelField(label: String, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Text("Label", style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text(uniffi.vulti_ffi.loginLabelName(label), Modifier.weight(1f))
            Icon(Icons.Chevron, contentDescription = null, Modifier.rotate(90f))
        }
        LabelMenu(open, label, { open = false }, onPick)
    }
}

/**
 * No label, the built-in labels, the user's own already in the vault, Other,
 * then "Your own…" to type a new one; the current one ticked (SPEC.md 6.29).
 */
@Composable
private fun LabelMenu(open: Boolean, current: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    var typing by remember { mutableStateOf(false) }
    DropdownMenu(expanded = open, onDismissRequest = onDismiss) {
        val menu = com.vulti.engine.LabelChoices.menu().let { m -> if (current.isEmpty() || m.any { it == current }) m else m + current }
        (listOf("") + menu).forEach { l ->
            DropdownMenuItem(text = { Text(uniffi.vulti_ffi.loginLabelName(l)) }, onClick = { onPick(l); onDismiss() },
                trailingIcon = { if (l == current) Icon(Icons.Check, contentDescription = "Selected") })
        }
        DropdownMenuItem(text = { Text(OWN_LABEL) }, onClick = { onDismiss(); typing = true })
    }
    if (typing) OwnLabelDialog({ typing = false }) { onPick(it); typing = false }
}

/** The menu's last item: a label of the user's own words. */
private const val OWN_LABEL = "Your own…"

/** Typing a label: a built-in's name gives the built-in (`cleanLabel`); at most 24 characters. */
@Composable
private fun OwnLabelDialog(onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    val clean = uniffi.vulti_ffi.cleanLabel(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Label") },
        text = {
            OutlinedTextField(
                value = text, onValueChange = { text = it },
                label = { Text("Your own label") }, singleLine = true,
                isError = clean == null, supportingText = if (clean == null) ({ Text("24 characters at most.") }) else null,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { TextButton(onClick = { clean?.let(onSave) }, enabled = !clean.isNullOrEmpty()) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** The detail's Label row: the label's name; a tap opens the menu, and a pick is saved at once. */
@Composable
private fun LabelRow(label: String, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.fillMaxWidth().clickable { open = true }.padding(start = Gutter, end = 12.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Label", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(2.dp))
                Text(uniffi.vulti_ffi.loginLabelName(label), style = MaterialTheme.typography.bodyLarge)
            }
            Icon(Icons.Chevron, contentDescription = "Change label", Modifier.rotate(90f))
        }
        LabelMenu(open, label, { open = false }, onPick)
    }
}

/**
 * "Other two-factor" (SPEC.md 6.28): how the site asks when it is not a code
 * Vulti holds. A menu (None, Authenticator app, Text message, Email,
 * Security key, Other) and, once one is picked, where it goes.
 */
@Composable
private fun SecondFactorFields(method: String, detail: String, onMethod: (String) -> Unit, onDetail: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Text("Other two-factor", style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text(if (method.isEmpty()) "None" else uniffi.vulti_ffi.secondFactorLabel(method), Modifier.weight(1f))
            Icon(Icons.Chevron, contentDescription = null, Modifier.rotate(90f))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("None") }, onClick = { onMethod(""); open = false })
            uniffi.vulti_ffi.secondFactorMethods().forEach { m ->
                DropdownMenuItem(text = { Text(uniffi.vulti_ffi.secondFactorLabel(m)) }, onClick = { onMethod(m); open = false })
            }
        }
    }
    if (method.isNotEmpty()) OutlinedTextField(
        value = detail, onValueChange = onDetail, singleLine = true, modifier = Modifier.fillMaxWidth(),
        label = { Text(when (method) { "sms" -> "Phone number"; "email" -> "Email address"; "key" -> "Which key"; "app" -> "Which app"; else -> "Details" }) },
    )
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
internal fun TotpRow(totp: Totp, a: Actions? = null, sent: Boolean? = null,
                     /** The receiving device's Show code / Show CVV: the digits large. */
                     large: Boolean = false) {
    // Only this device's piece (SPEC.md 6.23): the code shows on another of
    // the vault's devices, which this Get has just told.
    // A card's CVV (`fixed`, SPEC.md 6.24) shows the same way, as "CVV".
    val label = if (totp.fixed) "CVV" else "One-time code"
    if (totp.piece.toInt() != 0) {
        Column(Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 10.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(2.dp))
            // [sent]: whether another device was there to take this Get's piece.
            Text(when {
                // One device: the vault's other piece is a key, not a device.
                LocalMainOneDevice.current -> "Open the vault with your key to see it"
                sent == true -> "Ready on your other device"
                sent == false -> "Open Vulti on your other device"
                else -> "Sending to your other device…"
            }, style = MaterialTheme.typography.bodyLarge)
        }
        return
    }
    var code by remember(totp) { mutableStateOf("") }
    var remaining by remember(totp) { mutableStateOf(0u) }
    var period by remember(totp) { mutableStateOf(30u) }
    var failed by remember(totp) { mutableStateOf(false) }
    LaunchedEffect(totp) {
        while (true) {
            try {
                val c = totpCode(totp, System.currentTimeMillis().toULong() / 1000u)
                code = c.code; remaining = c.secondsRemaining; period = c.period; failed = false
            } catch (e: Exception) {
                failed = true
            }
            kotlinx.coroutines.delay(1000)
        }
    }
    // Large (Show code's card): room around the digits.
    Row(Modifier.fillMaxWidth().padding(start = if (large) 24.dp else Gutter, end = if (large) 12.dp else 4.dp,
            top = if (large) 20.dp else 10.dp, bottom = if (large) 20.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(2.dp))
            if (failed) {
                Text("Invalid code", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.error)
            } else {
                SelectionContainer {
                    Text(grouped(code), style = if (large) MaterialTheme.typography.displaySmall else MaterialTheme.typography.titleLarge,
                        fontFamily = FontFamily.Monospace)
                }
            }
        }
        if (!failed) {
            // A CVV does not roll over: no countdown.
            if (!totp.fixed) CountdownRing(remaining, period)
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

// ------------------------------------------------------------------ detail

/**
 * The "Shared" switch on an entry's detail (APP-UI.md "Sharing"): for every
 * entry that can be shared. [byKind]: its kind is switched on in Settings,
 * Sharing, so it is shared anyway: on and disabled.
 */
@Composable
internal fun SharedSwitch(id: String, shared: Boolean, byKind: Boolean, a: Actions) {
    RowCard {
        ListItem(
            headlineContent = { Text("Shared") },
            trailingContent = { Switch(checked = shared, onCheckedChange = null, enabled = !byKind) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.selectable(selected = shared, enabled = !byKind, role = Role.Switch) { a.setShared(id, !shared) },
        )
    }
}

/**
 * [inDecoy]: the "Show in decoy" switch; null only when the entry is gone. [decoyFixed]: a
 * retired login while "Use retired logins as decoy" is on (the switch is on and disabled).
 * [shared]: the "Shared" switch; null for a login that can never be shared (only a passkey
 * or a one-time code, or retired). [shareAll]: Logins is switched on, so it is on and disabled.
 */
@Composable
internal fun EntryDetail(e: Entry?, inDecoy: Boolean?, confirmOpen: Boolean, a: Actions,
                        shared: Boolean? = null, shareAll: Boolean = false, decoyFixed: Boolean = false, health: LoginHealth? = null, usedBefore: Long = 0L,
                        stored: List<Entry> = emptyList()) {
    var confirm by remember { mutableStateOf(confirmOpen) }
    // "Remove passkey" asks about this passkey entry, one shown with this login ([stored]).
    var removing by remember { mutableStateOf<Entry?>(null) }
    // A passkey is not edited (its key is the site's).
    val passkey = e?.passkey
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
                Text(shownSite(e.host).ifEmpty { dash }, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
            }
            if (passkey != null) {
                RowCard {
                    ValueRow("Username", e.username, secret = false, a)
                    RowDivider()
                    InfoRow("Passkey", "Sign in to ${passkey.rpId} with Vulti")
                }
            } else if (!(e.username.isEmpty() && e.password.isEmpty())) {
                RowCard {
                    ValueRow("Username", e.username, secret = false, a)
                    RowDivider()
                    ValueRow("Password", e.password, secret = true, a)
                }
            }
            // A passkey for this login, kept as its own entry and shown here (PasskeyFolds).
            stored.forEach { p ->
                val pk = p.passkey ?: return@forEach
                RowCard {
                    InfoRow("Passkey stored", "Sign in to ${pk.rpId} with Vulti")
                    RowDivider()
                    TextButton(onClick = { removing = p }, modifier = Modifier.padding(horizontal = 4.dp),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Remove passkey") }
                }
            }
            e.totp?.let { code ->
                RowCard {
                    TotpRow(code, a)
                }
            }
            // Retired (SPEC.md 6.28): said first, with Restore.
            if (e.retiredAt > 0u) RowCard {
                Row(Modifier.padding(start = Gutter, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Retired " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(e.retiredAt.toLong() * 1000)),
                        Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    TextButton(onClick = { a.restore(e.id) }) { Text("Restore") }
                }
            }
            e.secondFactor?.let { f ->
                RowCard { InfoRow("Other two-factor", listOf(uniffi.vulti_ffi.secondFactorLabel(f.method), f.detail).filter { it.isNotBlank() }.joinToString(" · ")) }
            }
            RowCard { LabelRow(e.label) { a.setLabel(e.id, it) } }
            if (e.password.isNotEmpty()) HealthCard(e, health, a)
            UsageCard(e.id, a)
            // The login page, if the login has one, and Open site: that page, or https://<site>/.
            val open = if (passkey == null || e.password.isNotEmpty()) openSiteUrl(e.host, e.loginUrl) else null
            if (open != null) {
                RowCard {
                    e.loginUrl?.let { InfoRow("Login page", it) }
                    TextButton(onClick = { a.openSite(open) }, modifier = Modifier.padding(horizontal = 4.dp)) { Text("Open site") }
                }
            }
            if (e.notes.isNotEmpty()) {
                RowCard {
                    Column(Modifier.padding(horizontal = Gutter, vertical = 12.dp)) {
                        Text("Notes", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(4.dp))
                        SelectionContainer { Text(e.notes, style = MaterialTheme.typography.bodyLarge) }
                    }
                }
            }
            if (e.passwordHistory.isNotEmpty()) PasswordHistoryCard(e.passwordHistory, a)
            if (inDecoy != null) {
                RowCard {
                    ListItem(
                        headlineContent = { Text("Show in decoy") },
                        trailingContent = { Switch(checked = inDecoy, onCheckedChange = null, enabled = !decoyFixed) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.selectable(selected = inDecoy, enabled = !decoyFixed, role = Role.Switch) { a.setInDecoy(e.id, !inDecoy) },
                    )
                }
            }
            if (shared != null) SharedSwitch(e.id, shared, shareAll, a)
            val used = usedBefore
            if (e.createdAt > 0u || used > 0) {
                val parts = mutableListOf<String>()
                if (e.createdAt > 0u) parts += "Added " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(e.createdAt.toLong() * 1000))
                if (used > 0) parts += "Last used " + lastUsedText(used)
                Text(parts.joinToString(" · "), Modifier.padding(horizontal = Gutter), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(8.dp))
            // Retire (SPEC.md 6.28): the account is gone or unused; it leaves the list, Get and AutoFill.
            if (e.retiredAt == 0uL && passkey == null) OutlinedButton(
                onClick = { a.retire(e.id) },
                modifier = Modifier.align(Alignment.CenterHorizontally).then(PageButton),
            ) { Text("Retire") }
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
    removing?.let { p ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove the passkey?") },
            text = { Text("You can no longer sign in to ${p.passkey?.rpId ?: shownSite(p.host)} with it. The password stays.") },
            confirmButton = { TextButton(onClick = { removing = null; a.deleteQuietly(listOf(p.id)) }) { Text("Remove passkey", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
        )
    }
    if (confirm && e != null) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Delete ${shownSite(e.host)}?") },
            text = if (stored.isEmpty()) null else ({ Text("Its passkey stays in the vault as its own entry.") }),
            confirmButton = {
                TextButton(onClick = { confirm = false; a.delete(e.id) },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}

/**
 * A login's uses (SPEC.md 6.28): "Used 23 times · mostly on Pixel", how
 * many in the last 90 days, and a bar a month for the last 12. Nothing
 * when no use was counted.
 */
@Composable
private fun UsageCard(id: String, a: Actions) {
    val (u, line) = a.usageOf(id) ?: return
    if (u.total == 0u || line == null) return
    RowCard {
        Column(Modifier.padding(horizontal = Gutter, vertical = 12.dp)) {
            Text("Use", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(4.dp))
            Text(line, style = MaterialTheme.typography.bodyLarge)
            Text(if (u.recent == 0u) "None in the last 90 days" else "${u.recent} in the last 90 days",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(10.dp))
            UsageBars(u.months.map { it.toInt() })
        }
    }
}

/** A bar a month, the current month last, scaled to the busiest; months without a use are a thin line. */
@Composable
internal fun UsageBars(months: List<Int>) {
    val top = (months.maxOrNull() ?: 0).coerceAtLeast(1)
    val bar = MaterialTheme.colorScheme.primary
    val empty = MaterialTheme.colorScheme.outlineVariant
    val label = months.joinToString(", ")
    Canvas(Modifier.fillMaxWidth().height(40.dp).semantics { contentDescription = "Uses per month, last 12 months: $label" }) {
        val n = months.size.coerceAtLeast(1)
        val gap = 4.dp.toPx()
        val w = (size.width - gap * (n - 1)) / n
        months.forEachIndexed { i, c ->
            val h = if (c == 0) 2.dp.toPx() else (size.height * c / top).coerceAtLeast(3.dp.toPx())
            drawRect(if (c == 0) empty else bar, topLeft = androidx.compose.ui.geometry.Offset(i * (w + gap), size.height - h),
                size = androidx.compose.ui.geometry.Size(w, h))
        }
    }
}

/**
 * "Password history (N)": the login's earlier passwords, folded away until
 * tapped; each masked until revealed, with Copy, and the date it was replaced.
 */
@Composable
private fun PasswordHistoryCard(history: List<PastPassword>, a: Actions) {
    var open by remember { mutableStateOf(false) }
    RowCard {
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
                RowDivider()
                val date = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(p.replacedAt.toLong() * 1000))
                ValueRow("Replaced $date", p.password, secret = true, a)
            }
        }
    }
}

/** The "+, Take Photo" screen: the camera inside Vulti, and Close. */
@Composable
internal fun CameraScreen(a: Actions, camera: @Composable () -> Unit) {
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
internal fun itemIcon(kind: String): ImageVector = when (kind) {
    "card" -> Icons.CreditCard
    "identity" -> Icons.IdCard
    "wifi" -> Icons.Wifi
    "note" -> Icons.Note
    "ssh" -> Icons.Terminal
    else -> Icons.File
}

/** An item's icon in a tinted circle, like a file's. */
@Composable
internal fun ItemIcon(kind: String) {
    Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.tertiaryContainer), contentAlignment = Alignment.Center) {
        Icon(itemIcon(kind), contentDescription = null, tint = MaterialTheme.colorScheme.onTertiaryContainer, modifier = Modifier.size(22.dp))
    }
}

/** Card numbers, CVV and PIN are typed on the number pad. */
private fun digitsOnly(kind: String, key: String) = kind == "card" && key in setOf("number", "cvv", "pin")

/**
 * Add (from "+" with a kind) or Edit an item: a note's Title (other kinds
 * have no name: the row is named from their fields, "ANZ Visa •• 4242"), the
 * kind's fields in order (secrets hidden until revealed; a choice as a
 * menu), Notes (a note's Text). Unknown fields are kept by the engine.
 * [locked]: the locked home's Add; Save goes into the main vault's inbox.
 * A card or ID: Scan card / Scan ID, and (unlocked) its Photos: [present] the
 * photo entries it has that are on this vault, the photos taken here kept in
 * memory until Save.
 */
@Composable
internal fun ItemForm(key: Screen, old: Entry?, kindName: String, a: Actions, locked: Boolean = false, present: List<String> = emptyList(),
                      sharedNote: Boolean = false) {
    val kind = Items.kind(kindName)
    val isNote = kindName == "note"
    var title by rememberSaveable(key) { mutableStateOf(old?.item?.title ?: "") }
    var notes by rememberSaveable(key) { mutableStateOf(old?.notes ?: "") }
    // A note's Text is Markdown, styled as it is typed, with the format bar (as on its own page).
    var noteValue by rememberSaveable(key, stateSaver = androidx.compose.ui.text.input.TextFieldValue.Saver) {
        mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(old?.notes ?: ""))
    }
    val values = remember(key) {
        mutableStateMapOf<String, String>().apply {
            old?.item?.fields?.let { putAll(it - Items.PHOTOS) }
        }
    }
    val revealed = remember(key) { mutableStateMapOf<String, Boolean>() }
    var error by remember(key) { mutableStateOf<String?>(null) }
    var saving by remember(key) { mutableStateOf(false) }
    val scan = rememberScanCard(key, kindName)
    val keepsPhotos = Items.scans(kindName)
    // Photos: removed ones go at Save; new ones are saved then (a locked Add's join the vault with the item).
    val removed = remember(key) { mutableStateListOf<String>() }
    val pending = remember(key) { mutableStateListOf<ScanPhoto>() }
    val shown = present.filter { it !in removed }
    // The kept photo open full screen (an index into [shown]), or null.
    var gallery by remember(key) { mutableStateOf<Int?>(null) }
    val wifi = rememberWifiForm(key)
    val scanning = scan.scanning || wifi.scanning
    val passwordFocus = remember(key) { FocusRequester() }
    var focusPassword by remember(key) { mutableStateOf(false) }
    // A network from Scan or Use current network into the form; the Name too when it is empty.
    val fill = { fields: Map<String, String>, name: String ->
        values.putAll(fields)
        if (title.isBlank()) title = name
        if (fields["password"].isNullOrEmpty()) focusPassword = true
    }
    // Only a note keeps a title; saving an older item drops the name it was given.
    val savedTitle = if (isNote) title else ""
    val canSave = kind != null && !saving && Items.canSave(savedTitle, values, notes)
    val save = {
        if (canSave) {
            error = null
            // Locked: a cancelled user check does not call back, so Save stays usable.
            saving = !locked
            val failed = { e: String -> error = e; saving = false }
            // A shared note's Edit ([sharedNote]) goes to its owner.
            if (sharedNote) a.saveSharedNote(title, notes, failed)
            else if (locked) a.saveLockedItem(kindName, savedTitle, values.toMap(), notes, failed, if (keepsPhotos) pending.toList() else emptyList())
            else if (keepsPhotos) {
                val keep = old?.item?.let { itemPhotos(it) }.orEmpty().filter { it !in removed }
                a.saveItemWithPhotos(old?.id, kindName, savedTitle, values.toMap(), notes, keep, pending.toList(), failed)
            }
            else a.saveItem(old?.id, kindName, savedTitle, values.toMap(), notes, failed)
        }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (scan.scanning) scan.label else if (wifi.scanning) "Scan" else if (old != null) "Edit" else kind?.name ?: "Add") },
                navigationIcon = {
                    IconButton(onClick = { if (scan.scanning) scan.scanning = false else if (wifi.scanning) wifi.scanning = false else a.back() }) {
                        Icon(Icons.Close, contentDescription = if (scanning) "Close" else "Cancel")
                    }
                },
                actions = {
                    if (!scanning) TextButton(onClick = save, enabled = canSave, modifier = Modifier.padding(end = 4.dp)) {
                        Text("Save", style = MaterialTheme.typography.titleSmall)
                    }
                },
            )
        },
    ) { padding ->
        if (scan.scanning) {
            Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                ScanCardCamera(scan, onFound = { found ->
                    values.putAll(found.fields)
                    if (found.revealNumber) revealed["number"] = true
                }, onPhoto = { photo ->
                    if (keepsPhotos && shown.size + pending.size < Items.MAX_PHOTOS) pending += photo
                })
            }
            return@Scaffold
        }
        if (wifi.scanning) {
            Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                WifiScanCamera(wifi) { code -> wifi.network(code)?.let { fill(it.fields, it.title) } }
            }
            return@Scaffold
        }
        LaunchedEffect(focusPassword) {
            if (focusPassword) { focusPassword = false; runCatching { passwordFocus.requestFocus() } }
        }
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()
                .verticalScroll(rememberScrollState()).padding(horizontal = Gutter, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (Items.scans(kindName)) ScanCardButton(scan)
            if (keepsPhotos) {
                PhotosRow(shown.map { PhotoTile(it, null) } + pending.map { PhotoTile(null, it) }, a,
                    onOpen = { id -> gallery = shown.indexOf(id).takeIf { it >= 0 } }) { t ->
                    t.id?.let { removed += it }
                    t.pending?.let { p -> pending.removeAll { it === p } }
                }
            }
            if (kindName == "wifi") WifiFormButtons(wifi, adding = old == null) { ssid -> fill(mapOf("ssid" to ssid), ssid) }
            if (isNote) OutlinedTextField(
                value = title, onValueChange = { title = it; error = null },
                label = { Text("Title") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                isError = error != null, supportingText = error?.let { { Text(it) } },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
            )
            else error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            kind?.fields?.forEach { f ->
                val value = values[f.key] ?: ""
                if (f.choices.isNotEmpty()) {
                    ChoiceField(f.label, value, f.choices) { values[f.key] = it }
                } else if (f.date) {
                    DateField(f.label, value) { values[f.key] = it }
                } else {
                    val shown = !f.secret || revealed[f.key] == true
                    OutlinedTextField(
                        value = value, onValueChange = { values[f.key] = it },
                        label = { Text(f.label) },
                        placeholder = if (f.hint.isEmpty()) null else ({ Text(f.hint) }),
                        singleLine = !f.multiline, minLines = if (f.multiline) 3 else 1, maxLines = if (f.multiline) 12 else 1,
                        modifier = Modifier.fillMaxWidth()
                            .then(if (kindName == "wifi" && f.key == "password") Modifier.focusRequester(passwordFocus) else Modifier),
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
            if (isNote) NoteText(noteValue, { noteValue = it; notes = it.text }, a)
            else OutlinedTextField(
                value = notes, onValueChange = { notes = it },
                label = { Text("Notes") },
                minLines = 3, maxLines = 8, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            )
        }
    }
    gallery?.let { start -> if (shown.isNotEmpty()) PhotoGallery(shown, start.coerceIn(0, shown.size - 1), a) { gallery = null } }
}

/**
 * A note's Text in the item form (the locked home's Add, a shared note's
 * Edit): the note editor and its format bar, in an outlined box. No
 * Picture: a locked save carries no files.
 */
@Composable
private fun NoteText(value: androidx.compose.ui.text.input.TextFieldValue,
                     onChange: (androidx.compose.ui.text.input.TextFieldValue) -> Unit, a: Actions) {
    val c = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        Text("Text", style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
        Column(Modifier.fillMaxWidth().border(1.dp, c.outline, RoundedCornerShape(4.dp))) {
            com.vulti.notes.NoteEditor(value, onChange, emptyMap(), { a.openSite(it) },
                Modifier.fillMaxWidth().heightIn(min = 144.dp).padding(horizontal = 16.dp, vertical = 12.dp))
            HorizontalDivider(color = c.outlineVariant)
            com.vulti.notes.NoteFormatBar(value, onChange, picture = null, Modifier.padding(horizontal = 4.dp))
        }
    }
}

/**
 * A date field (`ItemField.date`): the stored YYYY-MM-DD shown for reading
 * ("8 Jul 2031"; other text as it is), not typed. Tapping it opens the date
 * picker at the value (or this month); OK stores YYYY-MM-DD, Cancel keeps the
 * value, and the clear button empties it. The picker works in UTC, so no time
 * zone moves the day.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DateField(label: String, value: String, onChange: (String) -> Unit) {
    var picking by remember { mutableStateOf(false) }
    val source = remember { MutableInteractionSource() }
    LaunchedEffect(source) {
        source.interactions.collect { if (it is PressInteraction.Release) picking = true }
    }
    OutlinedTextField(
        value = ItemDates.readable(value), onValueChange = {}, readOnly = true, singleLine = true,
        label = { Text(label) }, interactionSource = source,
        modifier = Modifier.fillMaxWidth().semantics { onClick(label = "Choose date") { picking = true; true } },
        trailingIcon = if (value.isEmpty()) null else ({
            IconButton(onClick = { onChange("") }) { Icon(Icons.Close, contentDescription = "Clear ${label.lowercase()}") }
        }),
    )
    if (picking) {
        val start = ItemDates.toUtcMillis(value)
        val state = rememberDatePickerState(initialSelectedDateMillis = start, initialDisplayedMonthMillis = start ?: ItemDates.todayUtcMillis())
        DatePickerDialog(
            onDismissRequest = { picking = false },
            confirmButton = {
                TextButton(onClick = { state.selectedDateMillis?.let { onChange(ItemDates.fromUtcMillis(it)) }; picking = false },
                    enabled = state.selectedDateMillis != null) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { picking = false }) { Text("Cancel") } },
        ) { DatePicker(state) }
    }
}

/** A field with fixed choices (Wi-Fi security): the value, and a menu to pick another. */
@Composable
private fun ChoiceField(label: String, value: String, choices: List<String>, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        RowCard {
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
 * decoy", "Shared" as on a login (its photos are never shared with it),
 * "Added <date>", Edit and Delete.
 */
@Composable
internal fun ItemDetail(e: Entry, inDecoy: Boolean, confirmOpen: Boolean, a: Actions, usedBefore: Long = 0L,
                        photos: List<String> = emptyList(), shared: Boolean? = null, shareAll: Boolean = false) {
    val item = e.item!!
    val kind = Items.kind(item.kind)
    val title = Items.title(item)
    var confirm by remember { mutableStateOf(confirmOpen) }
    // The photo open full screen (an index into [photos]), or null.
    var gallery by remember(e.id) { mutableStateOf<Int?>(null) }
    val filled = kind?.fields?.filter { !item.fields[it.key].isNullOrEmpty() } ?: emptyList()
    // Fields this version does not know: masked, since it cannot tell whether they are secret.
    val unknown = item.fields.filterKeys { k -> k != Items.PHOTOS && kind?.fields?.none { it.key == k } ?: true }.filterValues { it.isNotEmpty() }.toSortedMap()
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
                RowCard {
                    filled.forEachIndexed { i, f ->
                        if (i > 0) RowDivider()
                        val v = item.fields[f.key] ?: ""
                        val shown = when {
                            f.date -> ItemDates.readable(v)
                            item.kind == "card" && f.key == "number" -> spacedCardNumber(v)
                            else -> v
                        }
                        ValueRow(f.label, v, secret = f.secret, a, shown = shown)
                    }
                }
            }
            if (unknown.isNotEmpty()) {
                RowCard {
                    unknown.entries.forEachIndexed { i, (k, v) ->
                        if (i > 0) RowDivider()
                        ValueRow(k, v, secret = true, a)
                    }
                }
            }
            if (photos.isNotEmpty()) PhotosRow(photos.map { PhotoTile(it, null) }, a,
                onOpen = { id -> gallery = photos.indexOf(id).takeIf { it >= 0 } }, onRemove = null)
            if (item.kind == "wifi" && wifiQr(item) != null) {
                Box(Modifier.align(Alignment.CenterHorizontally)) { WifiActions(item, title) }
            }
            if (e.notes.isNotEmpty()) {
                RowCard {
                    Column(Modifier.padding(horizontal = Gutter, vertical = 12.dp)) {
                        Text(if (item.kind == "note") "Text" else "Notes", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(4.dp))
                        SelectionContainer { Text(e.notes, style = MaterialTheme.typography.bodyLarge) }
                    }
                }
            }
            RowCard {
                ListItem(
                    headlineContent = { Text("Show in decoy") },
                    trailingContent = { Switch(checked = inDecoy, onCheckedChange = null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.selectable(selected = inDecoy, role = Role.Switch) { a.setInDecoy(e.id, !inDecoy) },
                )
            }
            if (shared != null) SharedSwitch(e.id, shared, shareAll, a)
            val used = usedBefore
            if (e.createdAt > 0u || used > 0) {
                val parts = mutableListOf<String>()
                if (e.createdAt > 0u) parts += "Added " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(e.createdAt.toLong() * 1000))
                if (used > 0) parts += "Last used " + lastUsedText(used)
                Text(parts.joinToString(" · "), Modifier.padding(horizontal = Gutter), style = MaterialTheme.typography.bodyMedium,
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
            text = { Text(if (photos.isNotEmpty()) "Deletes it and its photos from all your devices" else "Deletes it from all your devices") },
            confirmButton = {
                TextButton(onClick = { confirm = false; a.delete(e.id) },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
    gallery?.let { start -> if (photos.isNotEmpty()) PhotoGallery(photos, start.coerceIn(0, photos.size - 1), a) { gallery = null } }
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
internal fun FileForm(key: Screen, old: Entry?, name: String, size: Long, tooLarge: Boolean, a: Actions) {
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
            RowCard {
                InfoRow("File", name)
                RowDivider()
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
 * Label, file name, size, notes, a switch "Shared" ([shared]; null for a
 * photo kept with a card or an ID), "Added <date>", and one status line: "On
 * this device", or "Not on this device yet" with its hint and Open / Export
 * disabled. The line follows [here], which changes when the blob arrives.
 */
@Composable
internal fun FileDetail(e: Entry, here: Boolean, note: String?, confirmOpen: Boolean, a: Actions, usedBefore: Long = 0L,
                        shared: Boolean? = null, shareAll: Boolean = false) {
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
            if (here) FilePeekCard(e, a)
            RowCard {
                InfoRow("File", f.name)
                RowDivider()
                InfoRow("Size", fileSize(f.size.toLong()))
            }
            if (e.notes.isNotEmpty()) {
                RowCard {
                    Column(Modifier.padding(horizontal = Gutter, vertical = 12.dp)) {
                        Text("Notes", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(4.dp))
                        SelectionContainer { Text(e.notes, style = MaterialTheme.typography.bodyLarge) }
                    }
                }
            }
            if (shared != null) SharedSwitch(e.id, shared, shareAll, a)
            val used = usedBefore
            if (e.createdAt > 0u || used > 0) {
                val parts = mutableListOf<String>()
                if (e.createdAt > 0u) parts += "Added " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(e.createdAt.toLong() * 1000))
                if (used > 0) parts += "Last used " + lastUsedText(used)
                Text(parts.joinToString(" · "), Modifier.padding(horizontal = Gutter), style = MaterialTheme.typography.bodyMedium,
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

/**
 * A file's preview on its detail: an image, a PDF's first page or a text's
 * first lines, with "Tap to open" under it. A tap opens it, as Open does.
 * Nothing shows for a file it can't preview, or while it is read.
 */
@Composable
private fun FilePeekCard(e: Entry, a: Actions) {
    val f = e.file ?: return
    val px = with(LocalDensity.current) { PEEK_WIDTH.roundToPx() }
    val peek by produceState<FilePeek?>(null, e.id, f.blob) { value = withContext(Dispatchers.IO) { a.filePeek(e.id, px) } }
    val p = peek ?: return
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).clickable(onClickLabel = "Open") { a.openFile(e.id) }
            .semantics(mergeDescendants = true) { contentDescription = "Preview of ${f.label.ifEmpty { f.name }}" },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        when (p) {
            is FilePeek.Picture -> {
                val ratio = p.bitmap.width.toFloat() / p.bitmap.height.coerceAtLeast(1)
                Image(p.bitmap, contentDescription = null,
                    Modifier.heightIn(max = PEEK_HEIGHT).aspectRatio(ratio, matchHeightConstraintsFirst = ratio < 1f).clip(shape)
                        .then(if (p.page) Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape) else Modifier),
                    contentScale = ContentScale.Fit)
            }
            is FilePeek.Text -> Text(p.text,
                Modifier.fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(12.dp),
                style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                maxLines = com.vulti.engine.PEEK_TEXT_LINES + 1, overflow = TextOverflow.Ellipsis)
        }
        Text("Tap to open", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private val PEEK_WIDTH = 360.dp
private val PEEK_HEIGHT = 280.dp

/** Open: an image, a text or a PDF inside Vulti. Back closes it, and the decrypted copy with it. */
@Composable
internal fun PreviewScreen(e: Entry?, preview: FilePreview?, a: Actions, title: String? = null) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title ?: e?.file?.label ?: "", maxLines = 1) },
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

/**
 * A site's "set up two-factor" link (otpauth://): which login the code goes
 * on, or a new login with it. Logins that look like the code's issuer or
 * account come first.
 */
@Composable
internal fun AddCodeScreen(totp: Totp, entries: List<Entry>, a: Actions) {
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
        headlineContent = { Text(shownSite(e.host).ifEmpty { dash }) },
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
    val name = squash(shownSite(e.host).substringBefore('.'))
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
